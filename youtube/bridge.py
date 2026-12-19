"""JSON-lines interface shared by the optional Windows and Android engines.

stdin carries one request. stdout only carries public metadata, progress, or
a classified error. Signed media URLs and account cookies stay in the process.
"""
import io
import ipaddress
import json
import math
import os
import re
import sys
import time
from contextlib import redirect_stderr
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlencode, urljoin, urlsplit
from urllib.request import HTTPRedirectHandler, Request


def _protocol_stream():
    # Keep the host pipe private. Warnings, native writes and child processes must
    # never put untrusted text on either the JSON channel or the diagnostic pipe.
    output = os.fdopen(os.dup(sys.stdout.fileno()), "w", encoding="utf-8",
                       errors="backslashreplace", newline="\n")
    with open(os.devnull, "wb") as sink:
        for stream in (sys.stdout, sys.stderr):
            if stream is not None:
                stream.reconfigure(encoding="utf-8", errors="backslashreplace")
                os.dup2(sink.fileno(), stream.fileno())
    return output


_OUTPUT = _protocol_stream() if __name__ == "__main__" else None

# The isolated Windows interpreter omits the installed script directory.
_SCRIPT_DIR = str(Path(__file__).resolve().parent)
if _SCRIPT_DIR not in sys.path:
    sys.path.append(_SCRIPT_DIR)
import xpost


ERROR_CODES = xpost.X_ERRORS | {
    "Engine", "Live", "Membership", "NoAudio", "PlatformLogin", "PlatformRestricted",
    "PlatformUnavailable", "Protected", "ReplayProcessing", "VerifyAccount",
}


def public_error(code):
    return code if type(code) is str and code in ERROR_CODES else "Engine"


class EngineError(Exception):
    def __init__(self, code):
        super().__init__(public_error(code))


VIDEO = re.compile(r"[\w-]{11}", re.ASCII)
PLAYLIST = re.compile(r"[\w-]{2,128}", re.ASCII)
PAGE_SIZE = 40
RATE_CONTROL_FILE = ".bilidownload-rate"
PLATFORMS = ("soundcloud", "douyin", "xiaohongshu")
SHORT_HOSTS = {"soundcloud": "on.soundcloud.com", "douyin": "v.douyin.com", "xiaohongshu": "xhslink.com"}
SHARE_CODE = re.compile(r"[A-Za-z0-9_-]{1,64}")
PLATFORM_MEDIA_ID = re.compile(r"[A-Za-z0-9_-]{1,128}")
XHS_SHARE_TOKEN = re.compile(r"[A-Za-z0-9_-]{1,512}={0,2}")


class TransferControl:
    """Apply the host's per-task cap and report newly transferred bytes."""

    def __init__(self, work, initial_limit, report, clock=time.monotonic, sleep=time.sleep):
        self.path = work / RATE_CONTROL_FILE
        self.limit = max(0, initial_limit) * 1024
        self.report = report
        self.clock = clock
        self.sleep = sleep
        self.checked_at = -math.inf
        self.reported_at = -math.inf
        self.bucket_time = clock()
        self.bucket_rate = 0
        self.tokens = 0.0
        self.unreported = 0
        self.remaining = None

    def rate(self, now):
        if now - self.checked_at >= .1:
            self.checked_at = now
            try:
                value = int(self.path.read_text(encoding="ascii"))
                if 0 <= value <= 2**31 - 1:
                    self.limit = value * 1024
            except (OSError, ValueError):
                # The host can be writing a new value. Keep the last valid cap.
                pass
        return self.limit

    def read_size(self, capacity):
        rate = self.rate(self.clock())
        return min(capacity, max(256, rate // 4)) if rate else capacity

    def flush(self, force=False):
        now = self.clock()
        if force or self.unreported and now - self.reported_at >= .5:
            self.report(transferBytes=self.unreported, remainingBytes=self.remaining)
            self.reported_at = now
            self.unreported = 0

    def consume(self, size):
        while size > 0:
            now = self.clock()
            rate = self.rate(now)
            if rate != self.bucket_rate:
                self.bucket_rate = rate
                self.tokens = 0
                self.bucket_time = now
            if rate:
                self.tokens = min(rate / 4, self.tokens + (now - self.bucket_time) * rate)
                self.bucket_time = now
                accepted = min(size, int(self.tokens))
                self.tokens -= accepted
            else:
                accepted = size
            size -= accepted
            self.unreported += accepted
            if self.remaining is not None:
                self.remaining = max(0, self.remaining - accepted)
            self.flush()
            if size:
                self.sleep(max(.001, min(.1, size / rate)))

    def attach(self, downloader):
        # yt-dlp calls slow_down for each native HTTP block, excluding resumed bytes.
        previous_start = None
        previous_count = 0
        best_block_size = downloader.best_block_size

        def pace(start, _now, byte_counter):
            nonlocal previous_start, previous_count
            delta = byte_counter - previous_count if start == previous_start and byte_counter >= previous_count else byte_counter
            previous_start, previous_count = start, byte_counter
            self.consume(max(0, delta))

        def block_size(elapsed, size):
            return self.read_size(min(64 * 1024, best_block_size(elapsed, size)))

        downloader.slow_down = pace
        downloader.best_block_size = block_size
        if prepare_fragments := getattr(downloader, "_prepare_frag_download", None):
            def prepare(ctx):
                prepare_fragments(ctx)
                self.attach(ctx["dl"])
            downloader._prepare_frag_download = prepare


def transfer_control(request, work, report):
    initial_limit = request.get("taskSpeedLimitKbPerSecond")
    return TransferControl(work, initial_limit, report) if isinstance(initial_limit, int) else None


def emit(**data):
    if "error" in data:
        data = {"error": public_error(data["error"])}
    # Library callers may supply a non-UTF-8 text stream. JSON escapes are lossless there.
    print(json.dumps(data, ensure_ascii=_OUTPUT is None, allow_nan=False), file=_OUTPUT or sys.stdout, flush=True)


class QuietLogger:
    invalid_session = False

    def warning(self, msg):
        if "cookies are no longer valid" in msg.lower():
            self.invalid_session = True

    def debug(self, msg):
        pass

    error = debug


def classify(message, authenticated):
    text = message.lower()
    if "drm" in text or "digital rights" in text:
        return "Protected"
    if any(term in text for term in ("429", "too many requests", "rate-limit")):
        return "Restricted"
    if "not a bot" in text or "not a robot" in text:
        return "VerifyAccount" if "sign in" in text or "log in" in text else "Restricted"
    if "this live event will begin" in text or "this live event will start" in text:
        return "Live"
    if any(term in text for term in ("members-only", "members only", "join this channel", "membership level", "members of this channel")):
        return "Membership" if authenticated else "SessionRequired"
    if any(term in text for term in ("login", "log in", "sign in", "private video", "cookies are no longer valid")):
        return "SessionExpired" if authenticated else "SessionRequired"
    if any(term in text for term in ("timed out", "network", "connection", "resolve host", "certificate verify", "proxy", "403")):
        return "Network"
    return "Unavailable"


def number(value):
    return value if type(value) in (float, int) and -2**60 < value < 2**60 else 0


def media_url(url):
    if not isinstance(url, str) or re.search(r"[\x00-\x20\x7f\\]", url):
        return False
    try:
        uri = urlsplit(url)
        host = (uri.hostname or "").rstrip(".")
        if (uri.scheme != "https" or uri.username is not None or uri.port not in (None, 443)
                or not host or uri.netloc.endswith(":") or "%" in host):
            return False
    except ValueError:
        return False
    try:
        return ipaddress.ip_address(host).is_global
    except ValueError:
        return ("." in host and not host.endswith((".localhost", ".local", ".internal"))
                and not re.fullmatch(r"(?:0x[0-9a-f]+|\d+)(?:\.(?:0x[0-9a-f]+|\d+))*", host))


def formats_of(info):
    formats = info.get("formats")
    if not isinstance(formats, (list, tuple)):
        return
    for fmt in formats:
        if isinstance(fmt, dict):
            yield fmt


def byte_size(fmt, duration):
    for key in ("filesize", "filesize_approx"):
        if number(fmt.get(key)) > 0:
            return int(fmt[key])
    bitrate = number(fmt.get("tbr")) or (number(fmt.get("abr")) if fmt.get("vcodec") == "none" else 0)
    estimate = bitrate * number(duration) * 125
    return math.ceil(estimate) if 0 < estimate < 2**60 else None


def watermarked(fmt):
    notes = str(fmt.get("format_note") or "").lower().split(",")
    return fmt.get("has_watermark") or any(note.strip() == "watermarked" for note in notes)


def compatible(info, platform=None):
    """One shareable AVC/AAC combination per resolution (short edge for Shorts)."""
    formats = [f for f in formats_of(info) if not f.get("has_drm") and media_protocol(f, platform)]
    aac = ("mp4a", "aac") if platform else ("mp4a",)
    tracks = [f for f in formats if f.get("vcodec") == "none" and (f.get("acodec") or "").startswith(aac)]
    audio = max(tracks, key=lambda f: (number(f.get("language_preference")), number(f.get("abr")) or number(f.get("tbr"))), default=None)
    by_height = {}
    for video in formats:
        if video.get("ext") != "mp4" or not (video.get("vcodec") or "").startswith(("avc", "h264")):
            continue
        separate = video.get("acodec") == "none"
        if separate and not audio or not separate and not (video.get("acodec") or "").startswith(aac):
            continue
        height = int(min(number(video.get("height")), number(video.get("width") or video.get("height"))))
        if not 0 < height <= 2**31 - 1:
            continue
        parts = [video, audio] if separate else [video]
        sizes = [byte_size(f, info.get("duration")) for f in parts]
        choice = {"height": height, "bytes": sum(sizes) if all(sizes) else None,
                  "format": "+".join(f["format_id"] for f in parts)}
        score = (not watermarked(video) if platform else True, video.get("protocol") == "https", number(video.get("fps")), number(video.get("tbr")))
        if height not in by_height or score > by_height[height][0]:
            by_height[height] = (score, choice, parts)
    choices = [by_height[h] for h in sorted(by_height)]
    if platform and any(score[0] for score, _, _ in choices):
        choices = [candidate for candidate in choices if candidate[0][0]]
    return [(choice, parts) for _, choice, parts in choices]


def media_protocol(fmt, platform):
    if (not isinstance(fmt.get("format_id"), str) or not fmt["format_id"] or not media_url(fmt.get("url"))
            or not all(isinstance(fmt.get(field) or "", str) for field in ("vcodec", "acodec"))):
        return False
    protocol = fmt.get("protocol")
    return protocol in ("https", "http_dash_segments", "m3u8", "m3u8_native") or (
        platform is not None and protocol == "http" and fmt["url"].startswith("https://"))


def audio_choices(info, platform=None):
    """Return selectable source tracks, best first, with no private URLs in metadata."""
    rows = []
    for order, fmt in enumerate(formats_of(info)):
        if fmt.get("has_drm") or not fmt.get("url") or not media_protocol(fmt, platform):
            continue
        if platform == "soundcloud" and (fmt.get("format_id") or "").endswith("_preview"):
            continue
        name = (fmt.get("acodec") or "").lower()
        codec = next((label for prefix, label in (("mp4a", "AAC"), ("aac", "AAC"), ("opus", "Opus"),
                     ("flac", "FLAC"), ("ec-3", "E-AC-3"), ("eac3", "E-AC-3"), ("mp3", "MP3"))
                     if name.startswith(prefix)), None)
        if not codec:
            continue
        mixed = fmt.get("vcodec") != "none"
        rate = number(fmt.get("abr")) or (number(fmt.get("tbr")) if not mixed else 0)
        duration = number(info.get("duration"))
        size = byte_size(fmt, duration)
        drc = bool(fmt.get("dynamic_range_compression")) or "drc" in (str(fmt.get("format_id")) + " " + str(fmt.get("format_note"))).lower()
        row = {"container": fmt.get("ext") or "", "drc": drc, "format": fmt["format_id"], "codec": codec, "bitrate": round(rate or 0),
               "language": fmt.get("language") or "", "channels": fmt.get("audio_channels") or 0,
               "duration": duration, "mixed": mixed, "bytes": size,
               "audioBytes": round(rate * duration * 125) if mixed and rate and duration else None if mixed else size}
        grade = 0 if mixed else number(fmt.get("quality"))
        rank = (number(fmt.get("language_preference")), codec == "FLAC", grade, not drc, order)
        rows.append((rank, row, [fmt]))
    if platform and any(not watermarked(r[2][0]) for r in rows):
        rows = [r for r in rows if not watermarked(r[2][0])]
    independent = [r for r in rows if not r[1]["mixed"]]
    available = independent or rows
    # Compare bitrates inside a codec. Across codecs follow the extractor's quality order.
    codec_order = {}
    for rank, row, _ in available:
        key = (rank[:-1], row["codec"])
        codec_order[key] = max(codec_order.get(key, -1), rank[-1])
    def score(entry):
        rank, row, _ = entry
        if row["mixed"]:
            return (*rank[:-1], row["bitrate"], -(row["bytes"] or float("inf")), rank[-1])
        return (*rank[:-1], codec_order[(rank[:-1], row["codec"])], row["bitrate"], rank[-1])
    return [(r, tracks) for _, r, tracks in sorted(available, key=score, reverse=True)]


def entry(info, index=1):
    return {"id": info["id"], "title": info.get("title") or info["id"], "index": index,
            "artist": info.get("artist") or "", "album": info.get("album") or "", "trackTitle": info.get("track") or "",
            "cover": "https://i.ytimg.com/vi/" + info["id"] + "/mqdefault.jpg"}


def playlist_page(info, start):
    rows = list(info.get("entries") or [])
    entries = []
    for i, row in enumerate(rows[:PAGE_SIZE], start):
        if not isinstance(row, dict) or not isinstance(row.get("id"), str) or not VIDEO.fullmatch(row["id"]):
            continue
        if row.get("title") in ("[Private video]", "[Deleted video]"):
            continue
        entries.append(entry(row, row.get("playlist_index") or i))
    return {"title": info.get("title", ""), "items": entries,
            "next": start + PAGE_SIZE if len(rows) > PAGE_SIZE else 0}


def exact_size(fmt):
    # HLS/DASH byte estimates are not the size of the assembled file.
    if fmt.get("protocol") != "https":
        return None
    size = fmt.get("filesize") or parse_qs(urlsplit(fmt["url"]).query).get("clen", [None])[0]
    if type(size) is str and re.fullmatch(r"[0-9]{1,19}", size):
        size = int(size)
    return size if type(size) is int and 0 < size < 2**63 else None


def checkpoint(info, fmt):
    query = parse_qs(urlsplit(fmt["url"]).query)
    modified = query.get("lmt", [None])[0] or fmt.get("last_modified")
    size = exact_size(fmt)
    if not modified or not size:
        return None
    return [info["id"], fmt["format_id"], str(modified), str(size)]


def fetch_tracks(ydl, info, choices, request, work, report, tags=None):
    try:
        return _fetch_tracks(ydl, info, choices, request, work, report, tags)
    except OSError as error:
        # Filesystem exceptions include both full paths when an atomic rename fails.
        code = xpost.transfer_error(error)
    raise EngineError(code) from None


def _fetch_tracks(ydl, info, choices, request, work, report, tags):
    audio_only = request.get("mode") == "audio"
    if audio_only:
        selected = next((c for c in choices if c[0]["format"] == request.get("format")
                         and c[0]["mixed"] == request.get("mixed", False)), None)
        if not selected:
            raise EngineError("TrackChanged")
        choice, formats = selected
    else:
        candidates = [c for c in choices if c[0]["height"] <= request["height"]]
        if not candidates:
            raise EngineError("NoFormat")
        choice, formats = next((c for c in candidates if c[0]["format"] == request.get("format")), candidates[-1])
    transfer = transfer_control(request, work, report)
    sizes = [byte_size(fmt, info.get("duration")) for fmt in formats]
    for index, fmt in enumerate(formats):
        # Both filenames are fixed. A changed or unverifiable stream starts
        # fresh even when the old signed URL happened to use the same itag.
        track = work / ("audio.track" if index or audio_only else "video.track")
        marker = track.with_suffix(".checkpoint")
        identity = checkpoint(info, fmt)
        try:
            previous = json.loads(marker.read_text()) if marker.is_file() else None
        except (OSError, ValueError):
            previous = None
        if not identity or identity != previous:
            for old in work.glob(track.name + "*"):
                if old.is_file():
                    old.unlink()
        exact = exact_size(fmt)
        part = track.with_name(track.name + ".part")
        if identity:
            if track.is_file() and track.stat().st_size != exact:
                track.unlink()
            if part.is_file() and part.stat().st_size > exact:
                part.unlink()
        staging = marker.with_suffix(".new")
        try:
            staging.write_text(json.dumps(identity))
            staging.replace(marker)
        finally:
            staging.unlink(missing_ok=True)
        last = 0.0
        future = sizes[index + 1:]
        future_bytes = sum(future) if all(future) else None
        expected = sizes[index]
        if transfer:
            resumed = next((p.stat().st_size for p in (track, part) if p.is_file()), 0)
            transfer.remaining = max(0, expected - resumed) + future_bytes if expected and future_bytes is not None else None
            transfer.flush(force=True)

        def progress(status):
            nonlocal last
            finished = status.get("status") == "finished"
            total = status.get("total_bytes") or status.get("total_bytes_estimate") or expected or 0
            downloaded = status.get("downloaded_bytes") or (total if finished else 0)
            if transfer:
                transfer.remaining = max(0, total - downloaded) + future_bytes if total and future_bytes is not None else None
                transfer.flush(force=finished)
            if time.monotonic() - last < .5 and not finished:
                return
            last = time.monotonic()
            fraction = 1 if finished else min(1, downloaded / total) if total else 0
            report(progress=(index + fraction) / len(formats))

        # yt-dlp's downloader owns HTTPS chunking and HLS/DASH fragments.
        # Operate on exactly one selected track, without running postprocessors.
        data = {k: v for k, v in info.items() if k not in ("requested_formats", "requested_downloads")}
        data.update(fmt)
        downloader_cls = ydl_module.downloader.get_suitable_downloader(data, ydl.params)
        downloader = downloader_cls(ydl, ydl.params)
        if transfer:
            transfer.attach(downloader)
        downloader.add_progress_hook(progress)
        ok, _ = downloader.download(str(track), data)
        if not ok or not track.is_file():
            raise EngineError("Network")
        size = track.stat().st_size
        if not size or (exact is not None and size != exact):
            track.unlink()
            raise EngineError("Network")
    return {"audio": audio_only or len(formats) == 2, "format": choice["format"], "height": choice.get("height", 0),
            "tags": tags if tags is not None else entry(info)}


def subtitle_candidates(info):
    def base(tag):
        return tag.lower().replace('_', '-').split('-', 1)[0] if isinstance(tag, str) else ""

    original = base(info.get("language") or "")
    candidates = []
    for automatic, field in enumerate(("subtitles", "automatic_captions")):
        tracks = info.get(field)
        if not isinstance(tracks, dict):
            continue
        for language, formats in tracks.items():
            if not isinstance(language, str) or not isinstance(formats, list):
                continue
            for track in formats:
                if not isinstance(track, dict) or track.get("ext") != "json3":
                    continue
                if track.get("url") is not None and not media_url(track["url"]):
                    continue
                if not track.get("data") and not track.get("url"):
                    continue
                code = base(language)
                translated = "tlang" in parse_qs(urlsplit(track.get("url") or "").query)
                if code in ("zh", "cmn", "yue"):
                    preference = 0
                elif code == "en":
                    preference = 1
                elif language.endswith("-orig") or (code == original and not translated):
                    preference = 2
                elif not translated:
                    preference = 3
                else:
                    continue
                candidates.append(((preference, translated, automatic), track))
    return [track for _, track in sorted(candidates, key=lambda candidate: candidate[0])]


def subtitle_cues(data):
    body = []
    for event in data.get("events") or []:
        if not isinstance(event, dict):
            continue
        start = event.get("tStartMs")
        duration = event.get("dDurationMs")
        if (type(start) is not int or type(duration) is not int or start < 0 or duration <= 0
                or start + duration > 2**53 or not isinstance(event.get("segs"), list)):
            continue
        text = ''.join(segment["utf8"] for segment in event.get("segs") or []
                       if isinstance(segment, dict) and isinstance(segment.get("utf8"), str))
        if text.strip():
            body.append({"from": start / 1000, "to": (start + duration) / 1000, "content": text})
    return body


def fetch_subtitles(ydl, info):
    limit = 4 * 1024 * 1024
    attempted = set()
    for track in subtitle_candidates(info):
        url = track.get("url")
        if url and url in attempted:
            continue
        attempted.add(url)
        try:
            data = track.get("data")
            if not data:
                request = ydl_module.networking.Request(url, headers=track.get("http_headers"))
                with ydl.urlopen(request) as response:
                    data = response.read(limit + 1)
            if len(data) > limit:
                continue
            body = subtitle_cues(json.loads(data))
            if body:
                return body
        except (ValueError, TypeError, AttributeError, RecursionError, OSError, ydl_module.networking.exceptions.RequestError):
            continue
    return []


def proxy_option(request):
    try:
        return xpost.normalize_proxy(request.get("proxy"))
    except xpost.XError:
        raise EngineError("InvalidProxy") from None


def platform_url(platform, value, from_share=False):
    """Return a public address, a request address, and whether it is a short link."""
    if not isinstance(value, str) or len(value) > 2048 or any(c.isspace() or ord(c) < 32 or c == "\\" for c in value):
        return None
    try:
        uri = urlsplit(value)
        host = uri.hostname
        if uri.scheme not in ("http", "https") or uri.username is not None or not host:
            return None
        if uri.port not in (None, 80 if uri.scheme == "http" else 443) or uri.netloc.endswith(":"):
            return None
    except ValueError:
        return None
    path = uri.path.removesuffix("/")
    if host == SHORT_HOSTS[platform]:
        if platform == "xiaohongshu" and len(path) > 3 and path[0] == "/" and path[1] in ("a", "o", "m", "n") and path[2] == "/":
            token = path[3:]
        else:
            token = path[1:]
        if SHARE_CODE.fullmatch(token):
            public = f"https://{host}{path}"
            return public, public, True
        return None
    if platform == "soundcloud" and host in ("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com"):
        if re.fullmatch(r"/[A-Za-z0-9_-]{1,128}/[A-Za-z0-9_-]{1,128}", path):
            public = "https://soundcloud.com" + path
            return public, public, False
    if platform == "douyin":
        routes = ("/video/",) if host in ("douyin.com", "www.douyin.com") else ()
        if from_share and host in ("iesdouyin.com", "www.iesdouyin.com", "m.douyin.com"):
            routes = ("/share/video/", "/video/")
        for route in routes:
            if match := re.fullmatch(route + r"([1-9][0-9]{0,19})", path):
                public = "https://www.douyin.com/video/" + match[1]
                return public, public, False
    if platform == "xiaohongshu" and host in ("xiaohongshu.com", "www.xiaohongshu.com"):
        if match := re.fullmatch(r"(/(?:explore|discovery/item)/)([A-Fa-f0-9]{24})", path):
            note_id = match[2].lower()
            public = "https://www.xiaohongshu.com/explore/" + note_id
            tokens = parse_qs(uri.query, keep_blank_values=True).get("xsec_token", [])
            source = "https://www.xiaohongshu.com" + match[1] + note_id
            if len(tokens) == 1 and XHS_SHARE_TOKEN.fullmatch(tokens[0]):
                source += "?" + urlencode({"xsec_token": tokens[0]}, safe="=")
            return public, source, False
    return None


class ShareRedirects(HTTPRedirectHandler):
    # Expose each redirect without requesting Location or reading the response body.
    def http_error_302(self, req, fp, code, msg, headers):
        return fp

    http_error_301 = http_error_303 = http_error_307 = http_error_308 = http_error_302


def platform_source(platform, source, proxy):
    if not source[2]:
        return source
    opener = xpost.https_opener(SHORT_HOSTS[platform], proxy, ShareRedirects())
    for method in ("HEAD", "GET"):
        current = source[1]
        seen = set()
        for _ in range(5):
            if current in seen:
                break
            seen.add(current)
            try:
                request = Request(current, headers={"User-Agent": "Mozilla/5.0"}, method=method)
                with opener.open(request, timeout=12) as response:
                    if response.status not in (301, 302, 303, 307, 308):
                        break
                    location = response.headers.get("Location")
            except HTTPError as exc:
                exc.close()
                if method == "HEAD" and exc.code in (400, 403, 405, 501):
                    break
                raise
            if not location or re.search(r"[\x00-\x20\x7f\\]", location):
                raise EngineError("PlatformUnavailable")
            target = urljoin(current, location)
            resolved = platform_url(platform, target, from_share=True)
            if not resolved:
                if any(term in target.lower() for term in ("/login", "/website-login")):
                    raise EngineError("PlatformLogin")
                raise EngineError("PlatformUnavailable")
            if not resolved[2]:
                return resolved
            current = resolved[1]
    raise EngineError("PlatformUnavailable")


def platform_cover(platform, value):
    domains = {"soundcloud": ("sndcdn.com",), "douyin": ("douyinpic.com", "douyincdn.com", "byteimg.com", "amemv.com"),
               "xiaohongshu": ("xhscdn.com", "xiaohongshu.com")}
    if not isinstance(value, str) or any(c.isspace() or ord(c) < 32 or c == "\\" for c in value):
        return ""
    try:
        uri = urlsplit(value)
        host = uri.hostname or ""
        if uri.scheme in ("http", "https") and uri.username is None and uri.port in (None, 80, 443) and uri.path and any(
                host == parent or host.endswith("." + parent) for parent in domains[platform]):
            query = ("?" + uri.query) if (platform != "soundcloud" and uri.query) else ""
            return "https://" + host + uri.path + query
    except ValueError:
        pass
    return ""


def platform_entry(info, platform, public):
    artists = info.get("artists") or []
    names = ", ".join(artist for artist in artists if isinstance(artist, str) and artist) if isinstance(artists, list) else ""
    artist = info.get("artist") or names or info.get("uploader") or info.get("channel") or ""
    cover = platform_cover(platform, info.get("thumbnail"))
    thumbnails = info.get("thumbnails")
    if not cover and isinstance(thumbnails, list):
        cover = next((url for thumbnail in reversed(thumbnails)
                      if isinstance(thumbnail, dict) and (url := platform_cover(platform, thumbnail.get("url")))), "")
    identifier = str(info.get("id") or "")
    if not PLATFORM_MEDIA_ID.fullmatch(identifier):
        raise EngineError("PlatformUnavailable")
    return {"id": identifier, "title": info.get("title") or identifier, "index": 1, "artist": artist,
            "album": info.get("album") or "", "trackTitle": info.get("track") or "", "cover": cover,
            "thumbnail": cover, "url": public}


def platform_error(exc):
    if isinstance(exc, EngineError):
        return public_error(str(exc))
    cause = getattr(exc, "cause", None) or exc
    status = getattr(cause, "status", None) or getattr(cause, "code", None)
    message = str(exc).lower()
    match = re.search(r"\b(?:http error|http|status(?: code)?)\s*:?\s*(\d{3})\b", message)
    if status is None and match:
        status = int(match[1])
    if status in (403, 412, 429) or any(word in message for word in (
            "too many requests", "rate limit", "rate-limit", "fresh cookies", "captcha", "not a bot", "risk control", "ip address is blocked",
            "风控", "频繁", "验证码")):
        return "PlatformRestricted"
    if status == 401 or any(word in message for word in (
            "authenticat", "login", "log in", "sign in", "private video", "need cookies", "登录")):
        return "PlatformLogin"
    kind = classify(message, False)
    return kind if kind in ("Protected", "Network") else "PlatformUnavailable"


def execute_platform(request, work, proxy):
    platform = request["platform"]
    operation = request.get("op")
    source = platform_url(platform, request.get("url"))
    if operation not in ("inspect", "fetch", "subtitles") or source is None:
        raise EngineError("InvalidLink")
    audio_only = request.get("mode", "audio" if platform == "soundcloud" else "video") == "audio"
    opts = {"quiet": True, "no_warnings": True, "logger": QuietLogger(), "noplaylist": True, "extract_flat": "in_playlist",
            "cachedir": request.get("cacheDir") or os.environ.get("YT_DLP_CACHE_DIR") or False,
            "socket_timeout": 12, "retries": 2, "extractor_retries": 0, "fragment_retries": 2,
            "skip_unavailable_fragments": False, "fixup": "never", "hls_prefer_native": True}
    if proxy is not None:
        opts["proxy"] = proxy
    if operation == "subtitles":
        opts.update(writesubtitles=True, writeautomaticsub=True, socket_timeout=8, retries=0)
    try:
        with ydl_module.YoutubeDL(opts) as ydl:
            public, url, _ = platform_source(platform, source, proxy)
            info = ydl.extract_info(url, download=False)
            if not isinstance(info, dict) or not info or info.get("_type") in ("playlist", "multi_video"):
                raise EngineError("PlatformUnavailable")
            item = platform_entry(info, platform, public)
            if request.get("id") is not None and request["id"] != item["id"]:
                raise EngineError("TrackChanged")
            if operation == "subtitles":
                return {"body": fetch_subtitles(ydl, info)}
            videos = compatible(info, platform)
            audio = audio_choices(info, platform)
            choices = audio if audio_only else videos
            if operation == "inspect" and (videos or audio):
                extra = {"videoVariants": [row for row, _ in videos]} if audio_only else {"audioVariants": [row for row, _ in audio]}
                return dict(item, variants=[row for row, _ in choices], **extra)
            if not choices:
                if info.get("availability") in ("subscriber_only", "needs_auth", "private", "premium_only"):
                    raise EngineError("PlatformLogin")
                if any(fmt.get("has_drm") for fmt in formats_of(info)):
                    raise EngineError("Protected")
                raise EngineError("NoAudio" if audio_only else "NoFormat")
            return fetch_tracks(ydl, info, choices, dict(request, mode="audio" if audio_only else "video"), work, emit, tags=item)
    except Exception as exc:
        raise EngineError(platform_error(exc)) from None


def execute(request, qjs, work, state=None):
    try:
        proxy = proxy_option(request)
        if request.get("platform") == "x":
            # The X entry point shares its environment across the lookup and CDN requests.
            transfer = transfer_control(request, work, emit) if request.get("op") == "fetch" else None
            return xpost.execute_x(request, work, ydl_module.YoutubeDL, QuietLogger(), emit, transfer, proxy=proxy)
        with xpost.proxy_environment(proxy), open(os.devnull, "w", encoding="utf-8") as sink, redirect_stderr(sink):
            return execute_request(request, qjs, work, state, proxy)
    except (EngineError, xpost.XError) as error:
        code = public_error(str(error))
    except (Exception, SystemExit):
        code = "Engine"
    # Do not retain the original exception (which may include cookies or paths).
    raise EngineError(code) from None


def execute_request(request, qjs, work, state, proxy):
    if request.get("platform") in PLATFORMS:
        return execute_platform(request, work, proxy)
    operation = request["op"]
    identifier = request["id"]
    listing = operation == "playlist"
    if operation not in ("playlist", "inspect", "fetch", "subtitles") or not (PLAYLIST if listing else VIDEO).fullmatch(identifier):
        raise EngineError("InvalidLink")
    url = ("https://www.youtube.com/playlist?list=" if listing else "https://www.youtube.com/watch?v=") + identifier
    if request.get("music"):
        url = url.replace("www.youtube.com", "music.youtube.com")
    audio_only = request.get("mode") == "audio"
    start = max(1, int(request.get("start", 1)))
    cache_dir = request.get("cacheDir") or os.environ.get("YT_DLP_CACHE_DIR") or False
    opts = {"quiet": True, "no_warnings": True, "logger": QuietLogger(), "cachedir": cache_dir,
            "socket_timeout": 12, "retries": 2, "extractor_retries": 1, "fragment_retries": 2,
            "skip_unavailable_fragments": False, "fixup": "never", "hls_prefer_native": True,
            "js_runtimes": {"quickjs": {"path": qjs}}, "remote_components": set(),
            "extract_flat": "in_playlist", "playlist_items": f"{start}:{start + PAGE_SIZE}",
            "noplaylist": not listing}
    if proxy is not None:
        opts["proxy"] = proxy
    if operation == "subtitles":
        opts.update(writesubtitles=True, writeautomaticsub=True, socket_timeout=8, retries=0)
    cookies = request.get("cookies")
    cookie_key = hash(cookies) if cookies else None
    if state is not None and state.get("cookie_key") != cookie_key:
        state["cookie_key"] = cookie_key
        state["prefer_auth"] = False
    prefer_auth = bool(state and state.get("prefer_auth"))
    attempts = (True,) if (audio_only or prefer_auth) and cookies else (False, True)
    for authenticated in attempts:
        try:
            with ydl_module.YoutubeDL(opts) as ydl:
                if authenticated:
                    ydl.cookiejar.load(io.StringIO(cookies), ignore_expires=False)
                info = ydl.extract_info(url, download=False)
                if authenticated and opts["logger"].invalid_session:
                    raise EngineError("SessionExpired")
                if not isinstance(info, dict):
                    raise EngineError("Unavailable")
                if listing:
                    return playlist_page(info, start)
                if info.get("id") != identifier:
                    raise EngineError("TrackChanged")
                if info.get("live_status") == "post_live":
                    raise EngineError("ReplayProcessing")
                if info.get("live_status") in ("is_live", "is_upcoming"):
                    raise EngineError("Live")
                if operation == "subtitles":
                    body = fetch_subtitles(ydl, info)
                    if not body and cookies and not authenticated:
                        continue
                    return {"body": body}
                choices = audio_choices(info) if audio_only else compatible(info)
                if operation == "inspect" and not audio_only and not choices:
                    audio_list = audio_choices(info)
                    if audio_list:
                        return dict(entry(info), variants=[], audioVariants=[c for c, _ in audio_list])
                if not choices:
                    if info.get("availability") in ("subscriber_only", "needs_auth", "private"):
                        raise EngineError("Membership" if authenticated else "SessionRequired")
                    if any(f.get("has_drm") for f in formats_of(info)):
                        raise EngineError("Protected")
                    raise EngineError("NoAudio" if audio_only else "NoFormat")
                if operation == "inspect":
                    extra = ({"videoVariants": [c for c, _ in compatible(info)]} if audio_only
                             else {"audioVariants": [c for c, _ in audio_choices(info)]})
                    return dict(entry(info), variants=[choice for choice, _ in choices], **extra)
                return fetch_tracks(ydl, info, choices, request, work, emit)
        except Exception as exc:
            kind = str(exc) if isinstance(exc, EngineError) else classify(str(exc), authenticated)
            if authenticated and opts["logger"].invalid_session and kind in ("Membership", "SessionRequired", "VerifyAccount"):
                kind = "SessionExpired"
            if kind in ("SessionRequired", "VerifyAccount") and cookies and not authenticated:
                if state is not None:
                    state["prefer_auth"] = True
                continue
            raise EngineError(kind) from None


def run_worker(qjs):
    worker_state = {"cookie_key": None, "prefer_auth": False}
    emit(ready=True)
    while True:
        raw = sys.stdin.buffer.readline(512 * 1024)
        if not raw:
            break
        try:
            request = json.loads(raw)
            if request.get("op") == "shutdown":
                break
            emit(result=execute(request, qjs, Path.cwd(), worker_state))
        except EngineError as error:
            emit(error=str(error))
        except (Exception, SystemExit):
            emit(error="Engine")


if __name__ == "__main__":
    try:
        sys.path.insert(0, sys.argv[1])  # The pinned yt-dlp zipapp, including EJS.
        import yt_dlp as ydl_module
        if len(sys.argv) >= 4 and sys.argv[3] == "--worker":
            run_worker(sys.argv[2])
        else:
            request = json.loads(sys.stdin.buffer.readline(512 * 1024))
            emit(result=execute(request, sys.argv[2], Path.cwd()))
    except EngineError as error:
        emit(error=str(error))
    except (Exception, SystemExit):
        emit(error="Engine")
