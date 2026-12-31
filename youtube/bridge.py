"""JSON-lines interface shared by the optional Windows and Android engines.

stdin carries one request. stdout only carries public metadata, progress, or
a classified error. Signed media URLs and account cookies stay in the process.
"""
import html
import io
import ipaddress
import json
import math
import os
import re
import shutil
import sys
import time
import zipfile
from contextlib import redirect_stderr
from http.cookiejar import MozillaCookieJar
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import parse_qs, unquote, urlencode, urljoin, urlsplit
from urllib.request import HTTPCookieProcessor, HTTPRedirectHandler, Request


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
PLATFORMS = (
    "soundcloud", "douyin", "xiaohongshu",
    "tiktok", "instagram", "twitch", "niconico", "reddit", "vimeo", "facebook", "bandcamp", "pixiv", "osu",
)
AUDIO_ONLY_PLATFORMS = ("soundcloud", "bandcamp")
SHORT_HOSTS = {
    "soundcloud": ("on.soundcloud.com",),
    "douyin": ("v.douyin.com",),
    "xiaohongshu": ("xhslink.com", "www.xhslink.com"),
    "tiktok": ("vm.tiktok.com", "vt.tiktok.com", "tiktok.com", "www.tiktok.com"),
    "reddit": ("reddit.com", "www.reddit.com", "old.reddit.com", "m.reddit.com", "sh.reddit.com", "v.redd.it"),
    "facebook": ("fb.watch", "facebook.com", "www.facebook.com", "m.facebook.com", "web.facebook.com"),
}
PLATFORM_COOKIE_DOMAINS = {
    "douyin": ("douyin.com", "iesdouyin.com"),
    "xiaohongshu": ("xiaohongshu.com",),
    "instagram": ("instagram.com",),
    "pixiv": ("pixiv.net",),
    "osu": ("osu.ppy.sh", "ppy.sh"),
    "niconico": ("nicovideo.jp",),
    "facebook": ("facebook.com",),
    "tiktok": ("tiktok.com",),
    "twitch": ("twitch.tv",),
    "reddit": ("reddit.com",),
    "bandcamp": ("bandcamp.com",),
}
SHARE_CODE = re.compile(r"[A-Za-z0-9_-]{1,64}")
PLATFORM_MEDIA_ID = re.compile(r"[A-Za-z0-9_-]{1,128}")
XHS_SHARE_TOKEN = re.compile(r"[A-Za-z0-9_-]{1,512}={0,2}")
XHS_SHARE_SOURCE = re.compile(r"[A-Za-z0-9_-]{1,64}")
BANDCAMP_SUBDOMAIN = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")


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


def _audio_original_rank(fmt):
    note = str(fmt.get("format_note") or "").lower()
    lang = str(fmt.get("language") or "").lower()
    fid = str(fmt.get("format_id") or "").lower()
    # Prefer creator original audio over YouTube AI auto-dubbed tracks.
    is_dub = "dub" in note or "auto-dubbed" in note or ("drc" not in fid and "-dub" in fid)
    is_orig = "original" in note or lang.endswith("-orig")
    return (1 if is_orig else 0, 0 if is_dub else 1, number(fmt.get("language_preference")),
            number(fmt.get("abr")) or number(fmt.get("tbr")))


def _infer_progressive_height(fmt):
    label = f"{fmt.get('format_id') or ''} {fmt.get('format_note') or ''}".lower()
    if any(tok in label for tok in ("2160", "4k")):
        return 2160
    if any(tok in label for tok in ("1440", "2k")):
        return 1440
    if any(tok in label for tok in ("1080", "fhd")):
        return 1080
    if any(tok in label for tok in ("720", "hd")):
        return 720
    if "480" in label:
        return 480
    if any(tok in label for tok in ("360", "sd")):
        return 360
    return 720


def compatible(info, platform=None):
    """Best shareable video + AAC combination per resolution.
    Prefers H.264 MP4 when available at a height; allows HEVC and unknown-codec progressive MP4
    on external platforms (e.g. Facebook sd/hd), AV1/VP9 MP4 on YouTube (unlocking 2K/4K/8K),
    and HLS TS/M3U8 on NicoNico, Twitch, and Vimeo.
    """
    formats = [f for f in formats_of(info) if not f.get("has_drm") and media_protocol(f, platform)]
    aac = ("mp4a", "aac") if platform else ("mp4a",)
    tracks = [f for f in formats if f.get("vcodec") == "none" and (f.get("acodec") or "").startswith(aac)]
    audio = max(tracks, key=_audio_original_rank, default=None)
    by_height = {}
    for video in formats:
        ext = (video.get("ext") or "").lower()
        protocol = video.get("protocol") or ""
        is_hls = protocol in ("m3u8", "m3u8_native")
        allowed_ext = ext == "mp4" or (platform in ("niconico", "twitch", "vimeo") and is_hls and ext in ("mpegts", "ts", "m3u8", "mov"))
        if not allowed_ext:
            continue
        vcodec = (video.get("vcodec") or "").lower()
        acodec = (video.get("acodec") or "").lower()
        is_avc = vcodec.startswith(("avc", "h264"))
        is_hevc = platform is not None and vcodec.startswith(("hev1", "hvc1", "hevc", "h265"))
        is_modern_yt = platform is None and vcodec.startswith(("av01", "vp09", "vp9"))
        is_unknown_progressive = (
            platform is not None and ext == "mp4"
            and vcodec in ("", "unknown") and acodec in ("", "unknown")
        )
        if not (is_avc or is_hevc or is_modern_yt or is_unknown_progressive):
            continue
        separate = acodec == "none"
        if separate and not audio:
            continue
        if not separate and not is_unknown_progressive and not acodec.startswith(aac):
            continue
        height = int(min(number(video.get("height")), number(video.get("width") or video.get("height"))))
        if height <= 0 and is_unknown_progressive:
            height = _infer_progressive_height(video)
        if not 0 < height <= 2**31 - 1:
            continue
        parts = [video, audio] if separate else [video]
        sizes = [byte_size(f, info.get("duration")) for f in parts]
        choice = {"height": height, "bytes": sum(sizes) if all(sizes) else None,
                  "format": "+".join(f["format_id"] for f in parts)}
        codec_rank = 3 if is_avc else (2 if is_hevc else 1)
        score = (not watermarked(video) if platform else True, codec_rank, protocol == "https", number(video.get("fps")), number(video.get("tbr")))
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
            if platform is not None and (fmt.get("ext") or "").lower() == "mp4" and name in ("", "unknown") and (fmt.get("vcodec") or "").lower() in ("", "unknown"):
                codec = "AAC"
            else:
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


def weighted_track_progress(known_sizes, completed_bytes, index, downloaded, total, finished, audio_only=False, previous=0.0):
    count = len(known_sizes)
    if count <= 0:
        return max(0.0, min(1.0, previous))
    if count == 1:
        frac = 1.0 if finished else (min(1.0, downloaded / total) if total else 0.0)
        return max(previous, min(1.0, frac))

    effective_sizes = list(known_sizes)
    current_size = max(total or 0, downloaded or 0)
    if current_size > 0:
        effective_sizes[index] = current_size

    if all(s and s > 0 for s in effective_sizes):
        sum_total = sum(effective_sizes)
        done = sum(completed_bytes[:index]) + (effective_sizes[index] if finished else min(downloaded or 0, effective_sizes[index]))
        raw = done / sum_total if sum_total > 0 else 0.0
    elif count == 2 and not audio_only:
        # Video + audio: video typically accounts for ~92% of bytes.
        v_size, a_size = effective_sizes[0], effective_sizes[1]
        if v_size and v_size > 0 and not (a_size and a_size > 0):
            est_sizes = [v_size, max(1, int(v_size * 0.08 / 0.92))]
            done = (completed_bytes[0] if index > 0 else (v_size if finished else min(downloaded or 0, v_size)))
            if index == 1:
                done += est_sizes[1] if finished else min(downloaded or 0, est_sizes[1])
            raw = done / sum(est_sizes)
        elif a_size and a_size > 0 and not (v_size and v_size > 0):
            est_sizes = [max(1, int(a_size * 0.92 / 0.08)), a_size]
            if index == 0:
                v_frac = 1.0 if finished else (min(1.0, downloaded / total) if total else 0.0)
                done = est_sizes[0] * v_frac
            else:
                done = (completed_bytes[0] if completed_bytes[0] > 0 else est_sizes[0]) + (
                    a_size if finished else min(downloaded or 0, a_size))
                est_sizes[0] = completed_bytes[0] if completed_bytes[0] > 0 else est_sizes[0]
            raw = done / sum(est_sizes)
        else:
            weights = (0.92, 0.08)
            frac = 1.0 if finished else (min(1.0, downloaded / total) if total else 0.0)
            raw = (weights[0] if index > 0 else 0.0) + weights[index] * frac
    else:
        frac = 1.0 if finished else (min(1.0, downloaded / total) if total else 0.0)
        raw = (index + frac) / count

    if finished and index == count - 1:
        return 1.0
    return max(previous, min(1.0, raw))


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
    known_sizes = [byte_size(fmt, info.get("duration")) for fmt in formats]
    completed_bytes = [0] * len(formats)
    high_water = 0.0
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
        future = known_sizes[index + 1:]
        future_bytes = sum(future) if all(future) else None
        expected = known_sizes[index]
        if transfer:
            resumed = next((p.stat().st_size for p in (track, part) if p.is_file()), 0)
            transfer.remaining = max(0, expected - resumed) + future_bytes if expected and future_bytes is not None else None
            transfer.flush(force=True)

        def progress(status):
            nonlocal last, high_water
            finished = status.get("status") == "finished"
            total = status.get("total_bytes") or status.get("total_bytes_estimate") or known_sizes[index] or 0
            downloaded = status.get("downloaded_bytes") or (total if finished else 0)
            if total > 0:
                known_sizes[index] = max(total, downloaded)
            if transfer:
                transfer.remaining = max(0, total - downloaded) + future_bytes if total and future_bytes is not None else None
                transfer.flush(force=finished)
            if time.monotonic() - last < .1 and not finished:
                return
            last = time.monotonic()
            high_water = weighted_track_progress(
                known_sizes, completed_bytes, index, downloaded, total, finished,
                audio_only=audio_only, previous=high_water,
            )
            report(progress=high_water)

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
        completed_bytes[index] = size
        known_sizes[index] = size
        high_water = weighted_track_progress(
            known_sizes, completed_bytes, index, size, size, True,
            audio_only=audio_only, previous=high_water,
        )
        report(progress=high_water)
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
                ext = track.get("ext") if isinstance(track, dict) else None
                if not isinstance(track, dict) or ext not in ("json3", "vtt"):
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
                fmt_rank = 0 if ext == "json3" else 1
                candidates.append(((preference, translated, automatic, fmt_rank), track))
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


def _parse_vtt_ts(raw):
    parts = raw.strip().split(":")
    try:
        if len(parts) == 3:
            return int(parts[0]) * 3600 + int(parts[1]) * 60 + float(parts[2].replace(",", "."))
        if len(parts) == 2:
            return int(parts[0]) * 60 + float(parts[1].replace(",", "."))
    except ValueError:
        return None
    return None


def vtt_cues(text):
    body = []
    lines = text.splitlines()
    i = 0
    while i < len(lines):
        line = lines[i].strip()
        if "-->" in line:
            left, _, right = line.partition("-->")
            start = _parse_vtt_ts(left)
            end = _parse_vtt_ts(right.strip().split(" ", 1)[0])
            i += 1
            cue_lines = []
            while i < len(lines) and lines[i].strip():
                cleaned = re.sub(r"<[^>]+>", "", lines[i]).strip()
                if cleaned:
                    cue_lines.append(html.unescape(cleaned))
                i += 1
            if start is not None and end is not None and end > start and cue_lines:
                content = "\n".join(cue_lines)
                if not body or body[-1]["content"] != content or abs(body[-1]["to"] - start) > 0.2:
                    body.append({"from": start, "to": end, "content": content})
        else:
            i += 1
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
            if track.get("ext") == "vtt":
                text = data.decode("utf-8", errors="replace") if isinstance(data, (bytes, bytearray)) else str(data)
                body = vtt_cues(text)
            else:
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
    if platform == "soundcloud":
        if host == "on.soundcloud.com" and SHARE_CODE.fullmatch(path[1:]):
            public = f"https://on.soundcloud.com{path}"
            return public, public, True
        if host in ("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com"):
            if re.fullmatch(r"/[A-Za-z0-9_-]{1,128}/sets/[A-Za-z0-9_-]{1,128}", path):
                public = "https://soundcloud.com" + path
                return public, public, False
            if re.fullmatch(r"/[A-Za-z0-9_-]{1,128}/[A-Za-z0-9_-]{1,128}", path):
                public = "https://soundcloud.com" + path
                return public, public, False
        return None
    if platform == "douyin":
        if host == "v.douyin.com" and SHARE_CODE.fullmatch(path[1:]):
            public = f"https://v.douyin.com{path}"
            return public, public, True
        if host in ("douyin.com", "www.douyin.com"):
            for route, kind in (("/video/", "video"), ("/note/", "note"), ("/slides/", "note")):
                if match := re.fullmatch(route + r"([1-9][0-9]{0,19})", path):
                    public = f"https://www.douyin.com/{kind}/{match[1]}"
                    return public, public, False
            modal_ids = parse_qs(uri.query, keep_blank_values=True).get("modal_id", [])
            if len(modal_ids) == 1 and re.fullmatch(r"[1-9][0-9]{0,19}", modal_ids[0]):
                public = f"https://www.douyin.com/video/{modal_ids[0]}"
                return public, public, False
            return None
        if host in ("iesdouyin.com", "www.iesdouyin.com", "m.douyin.com"):
            for route, kind in (("/share/video/", "video"), ("/video/", "video"),
                                ("/share/note/", "note"), ("/note/", "note"),
                                ("/share/slides/", "note"), ("/slides/", "note")):
                if match := re.fullmatch(route + r"([1-9][0-9]{0,19})", path):
                    public = f"https://www.douyin.com/{kind}/{match[1]}"
                    return public, public, False
        return None
    if platform == "xiaohongshu":
        if host in ("xhslink.com", "www.xhslink.com"):
            token = path[3:] if len(path) > 3 and path[0] == "/" and path[1] in ("a", "o", "m", "n", "e") and path[2] == "/" else path[1:]
            if SHARE_CODE.fullmatch(token):
                public = f"https://xhslink.com{path}"
                return public, public, True
            return None
        if host in ("xiaohongshu.com", "www.xiaohongshu.com"):
            note_id = None
            source_prefix = "/explore/"
            if match := re.fullmatch(r"(/(?:explore|discovery/item)/)([A-Fa-f0-9]{24})", path):
                source_prefix = match[1]
                note_id = match[2].lower()
            elif match := re.fullmatch(r"/user/profile/[A-Za-z0-9]{12,64}/([A-Fa-f0-9]{24})", path):
                source_prefix = "/explore/"
                note_id = match[1].lower()
            if note_id:
                public = "https://www.xiaohongshu.com/explore/" + note_id
                qs = parse_qs(uri.query, keep_blank_values=True)
                tokens = qs.get("xsec_token", [])
                sources = qs.get("xsec_source", [])
                source = "https://www.xiaohongshu.com" + source_prefix + note_id
                if len(tokens) == 1 and XHS_SHARE_TOKEN.fullmatch(tokens[0]):
                    params = [("xsec_token", tokens[0])]
                    if len(sources) == 1 and XHS_SHARE_SOURCE.fullmatch(sources[0]):
                        params.append(("xsec_source", sources[0]))
                    source += "?" + urlencode(params, safe="=")
                return public, source, False
        return None
    if platform == "tiktok":
        if host in ("vm.tiktok.com", "vt.tiktok.com") and SHARE_CODE.fullmatch(path[1:]):
            public = f"https://{host}{path}"
            return public, public, True
        if host in ("tiktok.com", "www.tiktok.com", "m.tiktok.com"):
            if match := re.fullmatch(r"/t/([A-Za-z0-9_-]{1,64})", path):
                public = "https://www.tiktok.com/t/" + match[1]
                return public, public, True
            if match := re.fullmatch(r"/@([A-Za-z0-9_.-]{1,64})/(video|photo)/([1-9][0-9]{0,19})", path):
                public = f"https://www.tiktok.com/@{match[1]}/{match[2]}/{match[3]}"
                return public, public, False
            if match := re.fullmatch(r"/(video|v|photo)/([1-9][0-9]{0,19})(?:\.html)?", path):
                kind = "photo" if match[1] == "photo" else "video"
                public = f"https://www.tiktok.com/{kind}/{match[2]}"
                return public, public, False
        return None
    if platform == "instagram":
        if host in ("instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am"):
            if match := re.fullmatch(r"(?:/[A-Za-z0-9_.]{1,64})?/(reel|reels|p|tv)/([A-Za-z0-9_-]{5,64})", path):
                kind = "reel" if match[1] == "reels" else match[1]
                public = f"https://www.instagram.com/{kind}/{match[2]}"
                return public, public, False
        return None
    if platform == "twitch":
        if host == "clips.twitch.tv":
            if match := re.fullmatch(r"/([A-Za-z0-9_-]{5,128})", path):
                public = "https://clips.twitch.tv/" + match[1]
                return public, public, False
            return None
        if host in ("twitch.tv", "www.twitch.tv", "m.twitch.tv"):
            if match := re.fullmatch(r"/videos/([1-9][0-9]{0,19})", path):
                public = "https://www.twitch.tv/videos/" + match[1]
                return public, public, False
            if match := re.fullmatch(r"/([A-Za-z0-9_]{1,64})/clip/([A-Za-z0-9_-]{5,128})", path):
                public = f"https://www.twitch.tv/{match[1]}/clip/{match[2]}"
                return public, public, False
        return None
    if platform == "niconico":
        if host in ("nicovideo.jp", "www.nicovideo.jp", "sp.nicovideo.jp", "m.nicovideo.jp"):
            if match := re.fullmatch(r"/watch/((?:sm|nm|so)?[1-9][0-9]{0,15})", path):
                public = "https://www.nicovideo.jp/watch/" + match[1]
                return public, public, False
            if match := re.fullmatch(r"(?:/user/[1-9][0-9]{0,15})?/mylist/([1-9][0-9]{0,15})", path):
                public = "https://www.nicovideo.jp/mylist/" + match[1]
                return public, public, False
            if match := re.fullmatch(r"/series/([1-9][0-9]{0,15})", path):
                public = "https://www.nicovideo.jp/series/" + match[1]
                return public, public, False
        if host == "nico.ms":
            if match := re.fullmatch(r"/((?:sm|nm|so)[1-9][0-9]{0,15})", path):
                public = "https://www.nicovideo.jp/watch/" + match[1]
                return public, public, False
        return None
    if platform == "reddit":
        if host == "v.redd.it":
            if match := re.fullmatch(r"/([A-Za-z0-9]{6,20})", path):
                public = "https://v.redd.it/" + match[1]
                return public, public, True
            return None
        if host == "i.redd.it":
            if match := re.fullmatch(r"/([A-Za-z0-9_-]{4,32}\.(?:jpg|jpeg|png|gif|webp))", path, re.I):
                public = "https://i.redd.it/" + match[1]
                return public, public, False
            return None
        if host == "redd.it":
            if match := re.fullmatch(r"/([A-Za-z0-9]{4,16})", path):
                public = "https://www.reddit.com/comments/" + match[1]
                return public, public, False
            return None
        if host in ("reddit.com", "www.reddit.com", "old.reddit.com", "m.reddit.com", "np.reddit.com", "sh.reddit.com"):
            if match := re.fullmatch(r"/r/([A-Za-z0-9_]{1,64})/s/([A-Za-z0-9_-]{4,64})", path):
                public = f"https://www.reddit.com/r/{match[1]}/s/{match[2]}"
                return public, public, True
            if match := re.fullmatch(r"/(?:r|user|u)/([A-Za-z0-9_-]{1,64})/comments/([A-Za-z0-9]{4,16})(?:/[^/]{1,128})?", path):
                prefix = "r" if path.startswith("/r/") else "user"
                public = f"https://www.reddit.com/{prefix}/{match[1]}/comments/{match[2]}"
                return public, public, False
            if match := re.fullmatch(r"/comments/([A-Za-z0-9]{4,16})(?:/[^/]{1,128})?", path):
                public = "https://www.reddit.com/comments/" + match[1]
                return public, public, False
        return None
    if platform == "vimeo":
        if host in ("vimeo.com", "www.vimeo.com"):
            if match := re.fullmatch(r"/(?:channels/[A-Za-z0-9_-]{1,64}/)?([1-9][0-9]{0,15})", path):
                public = "https://vimeo.com/" + match[1]
                return public, public, False
        if host == "player.vimeo.com":
            if match := re.fullmatch(r"/video/([1-9][0-9]{0,15})", path):
                public = "https://vimeo.com/" + match[1]
                return public, public, False
        return None
    if platform == "facebook":
        if host == "fb.watch":
            if match := re.fullmatch(r"/([A-Za-z0-9_-]{4,64})", path):
                public = "https://fb.watch/" + match[1]
                return public, public, True
            return None
        if host in ("facebook.com", "www.facebook.com", "m.facebook.com", "web.facebook.com"):
            if match := re.fullmatch(r"/share/([vr])/([A-Za-z0-9_-]{4,64})", path):
                public = f"https://www.facebook.com/share/{match[1]}/{match[2]}"
                return public, public, True
            if match := re.fullmatch(r"/reel/([1-9][0-9]{4,24})", path):
                public = "https://www.facebook.com/reel/" + match[1]
                return public, public, False
            if match := re.fullmatch(r"(?:/[A-Za-z0-9_.-]{1,100})?/videos/([1-9][0-9]{4,24})", path):
                public = "https://www.facebook.com/watch/?v=" + match[1]
                return public, public, False
            if path == "/watch":
                ids = parse_qs(uri.query, keep_blank_values=True).get("v", [])
                if len(ids) == 1 and re.fullmatch(r"[1-9][0-9]{4,24}", ids[0]):
                    public = "https://www.facebook.com/watch/?v=" + ids[0]
                    return public, public, False
        return None
    if platform == "bandcamp":
        if host.endswith(".bandcamp.com"):
            sub = host[:-len(".bandcamp.com")]
            if BANDCAMP_SUBDOMAIN.fullmatch(sub) and (match := re.fullmatch(r"/(track|album)/([A-Za-z0-9_-]{1,128})", path)):
                public = f"https://{sub}.bandcamp.com/{match[1]}/{match[2]}"
                return public, public, False
        return None
    if platform == "pixiv":
        if host in ("pixiv.net", "www.pixiv.net", "touch.pixiv.net"):
            if match := re.fullmatch(r"(?:/[a-z]{2}(?:-[a-z]{2})?)?/artworks/([1-9][0-9]{0,15})", path, re.I):
                public = "https://www.pixiv.net/artworks/" + match[1]
                return public, public, False
            if match := re.fullmatch(r"/i/([1-9][0-9]{0,15})", path):
                public = "https://www.pixiv.net/artworks/" + match[1]
                return public, public, False
            if path == "/member_illust.php":
                ids = parse_qs(uri.query, keep_blank_values=True).get("illust_id", [])
                if len(ids) == 1 and re.fullmatch(r"[1-9][0-9]{0,15}", ids[0]):
                    public = "https://www.pixiv.net/artworks/" + ids[0]
                    return public, public, False
        return None
    if platform == "osu":
        if host in ("osu.ppy.sh", "old.ppy.sh"):
            if match := re.fullmatch(r"/(?:beatmapsets|s)/([1-9][0-9]{0,15})", path):
                public = "https://osu.ppy.sh/beatmapsets/" + match[1]
                return public, public, False
            if match := re.fullmatch(r"/(?:beatmaps|b)/([1-9][0-9]{0,15})", path):
                public = "https://osu.ppy.sh/beatmaps/" + match[1]
                return public, public, False
        return None
    return None


class ShareRedirects(HTTPRedirectHandler):
    # Expose each redirect without requesting Location or reading the response body.
    def http_error_302(self, req, fp, code, msg, headers):
        return fp

    http_error_301 = http_error_303 = http_error_307 = http_error_308 = http_error_302


def platform_source(platform, source, proxy):
    if not source[2]:
        return source
    opener = xpost.https_opener(urlsplit(source[1]).hostname or "", proxy, ShareRedirects())
    for method in ("HEAD", "GET"):
        current = source[1]
        seen = set()
        for _ in range(5):
            if current in seen:
                break
            seen.add(current)
            try:
                req_headers = {"User-Agent": "Mozilla/5.0"}
                if method == "GET" and platform == "douyin":
                    req_headers = {
                        "User-Agent": "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
                        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Accept-Language": "zh-CN,zh;q=0.9",
                    }
                request = Request(current, headers=req_headers, method=method)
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
                if method == "HEAD" and platform == "douyin" and urlsplit(target).hostname in ("www.douyin.com", "douyin.com", "m.douyin.com", "www.iesdouyin.com"):
                    break
                if any(term in target.lower() for term in ("/login", "/website-login")):
                    raise EngineError("PlatformLogin")
                raise EngineError("PlatformUnavailable")
            if not resolved[2]:
                return resolved
            current = resolved[1]
    raise EngineError("PlatformUnavailable")


def platform_cover(platform, value):
    domains = {
        "soundcloud": ("sndcdn.com",),
        "douyin": ("douyinpic.com", "douyincdn.com", "byteimg.com", "amemv.com"),
        "xiaohongshu": ("xhscdn.com", "xiaohongshu.com"),
        "tiktok": ("tiktokcdn.com", "tiktokcdn-us.com", "tiktokcdn-eu.com", "tiktokv.com", "muscdn.com", "byteimg.com"),
        "instagram": ("cdninstagram.com", "fbcdn.net"),
        "twitch": ("jtvnw.net", "twitchcdn.net"),
        "niconico": ("nimg.jp", "nicovideo.jp"),
        "reddit": ("redd.it", "redditmedia.com", "redditstatic.com"),
        "vimeo": ("vimeocdn.com",),
        "facebook": ("fbcdn.net", "fbsbx.com"),
        "bandcamp": ("bcbits.com",),
        "pixiv": ("pximg.net",),
        "osu": ("ppy.sh",),
    }
    if not isinstance(value, str) or any(c.isspace() or ord(c) < 32 or c == "\\" for c in value):
        return ""
    try:
        uri = urlsplit(value)
        host = uri.hostname or ""
        if uri.scheme in ("http", "https") and uri.username is None and uri.port in (None, 80, 443) and uri.path and any(
                host == parent or host.endswith("." + parent) for parent in domains[platform]):
            query = ("?" + uri.query) if (platform not in ("soundcloud", "bandcamp", "pixiv") and uri.query) else ""
            return "https://" + host + uri.path + query
    except ValueError:
        pass
    return ""


PLATFORM_MEDIA_DOMAINS = {
    "douyin": ("douyinpic.com", "douyincdn.com", "byteimg.com", "amemv.com", "douyinvod.com", "zjcdn.com", "ibytedtos.com", "snssdk.com", "bytedance.com"),
    "xiaohongshu": ("xhscdn.com", "xiaohongshu.com"),
    "tiktok": ("tiktokcdn.com", "tiktokcdn-us.com", "tiktokcdn-eu.com", "tiktokv.com", "muscdn.com", "byteimg.com", "ibyteimg.com"),
    "instagram": ("cdninstagram.com", "fbcdn.net"),
    "reddit": ("redd.it", "redditmedia.com", "redditstatic.com"),
    "pixiv": ("pximg.net",),
    "facebook": ("fbcdn.net", "fbsbx.com"),
    "osu": ("ppy.sh", "catboy.best", "nerinyan.moe"),
}

PLATFORM_REFERERS = {
    "douyin": "https://www.douyin.com/",
    "xiaohongshu": "https://www.xiaohongshu.com/",
    "tiktok": "https://www.tiktok.com/",
    "instagram": "https://www.instagram.com/",
    "reddit": "https://www.reddit.com/",
    "pixiv": "https://www.pixiv.net/",
    "facebook": "https://www.facebook.com/",
    "osu": "https://osu.ppy.sh/",
}


def _host_in_domains(url, allowed_domains):
    if not media_url(url):
        return False
    host = (urlsplit(url).hostname or "").lower()
    return any(host == d or host.endswith("." + d) for d in allowed_domains)


def _sniff_extension(head, fallback=".jpg"):
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png"
    if head.startswith(b"\xff\xd8\xff"):
        return ".jpg"
    if head.startswith((b"GIF87a", b"GIF89a")):
        return ".gif"
    if len(head) >= 12 and head[:4] == b"RIFF" and head[8:12] == b"WEBP":
        return ".webp"
    if len(head) >= 12 and head[4:8] == b"ftyp":
        return ".mp4"
    if head.startswith(b"ID3") or (len(head) >= 2 and head[0] == 0xFF and (head[1] & 0xE0) == 0xE0):
        return ".mp3"
    if head.startswith(b"OggS"):
        return ".ogg"
    if head.startswith(b"fLaC"):
        return ".flac"
    return fallback


def _url_extension(url, fallback=".jpg"):
    path = (urlsplit(url).path or "").lower()
    for ext in (".png", ".jpg", ".jpeg", ".webp", ".gif", ".mp4", ".m4a", ".mp3", ".opus", ".flac"):
        if path.endswith(ext):
            return ".jpg" if ext == ".jpeg" else ext
    return fallback


def _cookie_jar_from_text(cookie_text, now=None):
    jar = MozillaCookieJar()
    if not cookie_text:
        return jar
    current = time.time() if now is None else now
    kept = ["# Netscape HTTP Cookie File"]
    for raw_line in cookie_text.splitlines():
        line = raw_line.rstrip("\r")
        stripped = line.strip()
        if not stripped or (stripped.startswith("#") and not stripped.startswith("#HttpOnly_")):
            continue
        body = line[len("#HttpOnly_"):] if line.startswith("#HttpOnly_") else line
        cols = body.split("\t")
        if len(cols) != 7:
            continue
        exp_raw = cols[4].strip()
        if exp_raw:
            try:
                exp_val = float(exp_raw)
            except ValueError:
                continue
            if exp_val > 0 and exp_val <= current:
                continue
            if exp_val == 0:
                cols[4] = ""
        kept.append("\t".join(cols))
    jar._really_load(io.StringIO("\n".join(kept) + "\n"), "<memory>", ignore_discard=True, ignore_expires=True)
    return jar


def _extract_cookie_value(cookie_text, cookie_name):
    if not cookie_text or not cookie_name:
        return None
    for raw_line in cookie_text.splitlines():
        line = raw_line.rstrip("\r")
        if line.startswith("#HttpOnly_"):
            line = line[len("#HttpOnly_"):]
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) == 7 and cols[5] == cookie_name and cols[6]:
            return cols[6]
    return None


def _platform_http_bytes(url, platform, proxy, platform_cookies=None, extra_headers=None, limit=8 * 1024 * 1024, timeout=15):
    host = urlsplit(url).hostname or ""
    jar = _cookie_jar_from_text(platform_cookies)
    opener = xpost.https_opener(host, proxy, HTTPCookieProcessor(jar))
    headers = {
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept": "*/*",
    }
    if ref := PLATFORM_REFERERS.get(platform):
        headers["Referer"] = ref
    if extra_headers:
        headers.update(extra_headers)
    req = Request(url, headers=headers)
    with opener.open(req, timeout=timeout) as resp:
        data = resp.read(limit + 1)
        if len(data) > limit:
            raise EngineError("PlatformUnavailable")
        return data


def _download_direct_media(url, platform, dest_path, proxy, report, transfer=None, platform_cookies=None, fallback_ext=".jpg"):
    allowed = PLATFORM_MEDIA_DOMAINS.get(platform, ())
    if not _host_in_domains(url, allowed):
        raise EngineError("PlatformUnavailable")
    host = urlsplit(url).hostname or ""
    jar = _cookie_jar_from_text(platform_cookies)
    opener = xpost.https_opener(host, proxy, HTTPCookieProcessor(jar))
    headers = {
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
    }
    if ref := PLATFORM_REFERERS.get(platform):
        headers["Referer"] = ref
    req = Request(url, headers=headers)
    staging = dest_path.with_name(dest_path.name + ".part")
    for attempt in range(3):
        if attempt:
            time.sleep(0.4 * attempt)
        total = None
        downloaded = 0
        head = b""
        last_emit = 0.0
        try:
            with opener.open(req, timeout=25) as resp:
                cl = resp.headers.get("Content-Length")
                if cl and cl.strip().isdigit():
                    total = int(cl.strip())
                    if transfer:
                        transfer.remaining = total
                        transfer.flush(force=True)
                with open(staging, "wb") as out:
                    while True:
                        chunk = resp.read(65536)
                        if not chunk:
                            break
                        if len(head) < 16:
                            head += chunk[:16 - len(head)]
                        out.write(chunk)
                        downloaded += len(chunk)
                        if transfer:
                            transfer.remaining = max(0, total - downloaded) if total is not None else None
                            transfer.consume(len(chunk))
                        now = time.monotonic()
                        if now - last_emit >= 0.25:
                            last_emit = now
                            report(progress=min(1.0, downloaded / total) if total else 0.5)
            if downloaded == 0 or (total is not None and downloaded != total):
                raise EngineError("Network")
            staging.replace(dest_path)
            report(progress=1.0)
            return _sniff_extension(head, fallback_ext), downloaded
        except HTTPError as err:
            err.close()
            if err.code in (408, 429, 500, 502, 503, 504) and attempt < 2:
                continue
            if err.code in (401, 403):
                raise EngineError("PlatformLogin" if platform == "pixiv" else "PlatformRestricted") from None
            raise EngineError("Network") from None
        except EngineError:
            if attempt < 2:
                continue
            raise
        except Exception:
            if attempt < 2:
                continue
            raise EngineError("Network") from None
        finally:
            staging.unlink(missing_ok=True)
    raise EngineError("Network")


def _pixiv_resolve(url, proxy, platform_cookies):
    match = re.search(r"/artworks/([1-9][0-9]{0,15})", url)
    if not match:
        raise EngineError("InvalidLink")
    illust_id = match[1]
    raw = _platform_http_bytes(
        f"https://www.pixiv.net/ajax/illust/{illust_id}", "pixiv", proxy, platform_cookies,
        extra_headers={
            "Accept": "application/json",
            "Accept-Language": "zh-CN,zh;q=0.9,ja;q=0.8",
            "X-Requested-With": "XMLHttpRequest",
        },
    )
    payload = json.loads(raw.decode("utf-8", errors="replace"))
    if payload.get("error"):
        msg = str(payload.get("message") or "").lower()
        if any(k in msg for k in ("login", "登录", "ログイン", "r-18", "restrict", "limit")):
            raise EngineError("PlatformLogin")
        raise EngineError("PlatformUnavailable")
    body = payload.get("body")
    if not isinstance(body, dict):
        raise EngineError("PlatformUnavailable")
    title = str(body.get("illustTitle") or body.get("title") or illust_id)
    artist = str(body.get("userName") or "")
    illust_type = int(body.get("illustType") or 0)
    public = f"https://www.pixiv.net/artworks/{illust_id}"
    cover = platform_cover("pixiv", (body.get("urls") or {}).get("regular") or (body.get("urls") or {}).get("original") or "")
    if illust_type == 2:
        meta_raw = _platform_http_bytes(
            f"https://www.pixiv.net/ajax/illust/{illust_id}/ugoira_meta", "pixiv", proxy, platform_cookies,
            extra_headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"},
        )
        meta = (json.loads(meta_raw.decode("utf-8", errors="replace")) or {}).get("body") or {}
        zip_url = meta.get("originalSrc") or meta.get("src") or ""
        frames = meta.get("frames") or []
        if not _host_in_domains(zip_url, PLATFORM_MEDIA_DOMAINS["pixiv"]) or not isinstance(frames, list) or not frames:
            raise EngineError("PlatformUnavailable")
        item = {
            "id": illust_id, "index": 1, "title": title, "partTitle": "动图 (Ugoira)",
            "artist": artist, "album": "", "trackTitle": title, "cover": cover, "thumbnail": cover,
            "url": public, "mediaType": "ugoira", "extension": ".gif", "attachment": "ugoira",
            "_zipUrl": zip_url, "_frames": frames,
        }
        return {"kind": "collection", "id": illust_id, "title": title, "artist": artist, "cover": cover, "url": public, "items": [item]}

    pages_raw = _platform_http_bytes(
        f"https://www.pixiv.net/ajax/illust/{illust_id}/pages", "pixiv", proxy, platform_cookies,
        extra_headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"},
    )
    pages_payload = json.loads(pages_raw.decode("utf-8", errors="replace"))
    pages = pages_payload.get("body") if isinstance(pages_payload, dict) else None
    if not isinstance(pages, list) or not pages:
        orig = (body.get("urls") or {}).get("original") or ""
        if not orig:
            raise EngineError("PlatformLogin" if int(body.get("xRestrict") or 0) > 0 else "PlatformUnavailable")
        pages = [{"urls": body.get("urls") or {}}]

    items = []
    multi = len(pages) > 1
    for idx, page in enumerate(pages, 1):
        urls = page.get("urls") if isinstance(page, dict) else None
        if not isinstance(urls, dict):
            continue
        orig = urls.get("original") or urls.get("regular") or ""
        if not _host_in_domains(orig, PLATFORM_MEDIA_DOMAINS["pixiv"]):
            continue
        page_cover = platform_cover("pixiv", urls.get("regular") or orig)
        ext = _url_extension(orig, ".png")
        items.append({
            "id": f"{illust_id}_p{idx}" if multi else illust_id,
            "index": idx,
            "title": title,
            "partTitle": f"P{idx}" if multi else "",
            "artist": artist,
            "album": "",
            "trackTitle": title,
            "cover": page_cover or cover,
            "thumbnail": page_cover or cover,
            "url": public,
            "mediaType": "image",
            "extension": ext,
            "attachment": f"p{idx}",
            "_mediaUrl": orig,
        })
    if not items:
        raise EngineError("PlatformLogin" if int(body.get("xRestrict") or 0) > 0 else "PlatformUnavailable")
    return {"kind": "collection", "id": illust_id, "title": title, "artist": artist, "cover": cover or items[0]["cover"], "url": public, "items": items}


def _extract_ugoira_concat(zip_path, frames, work):
    frames_dir = work / "ugoira_frames"
    frames_dir.mkdir(parents=True, exist_ok=True)
    safe_map = {}
    total_extracted = 0
    with zipfile.ZipFile(zip_path, "r") as zf:
        infos = zf.infolist()
        if not infos or len(infos) > 2000:
            raise EngineError("PlatformUnavailable")
        for info in infos:
            name = info.filename
            if info.is_dir() or "/" in name or "\\" in name or ".." in name or not re.fullmatch(r"[A-Za-z0-9_.-]{1,64}", name):
                continue
            total_extracted += info.file_size
            if total_extracted > 256 * 1024 * 1024:
                raise EngineError("PlatformUnavailable")
            out_file = frames_dir / name
            with zf.open(info, "r") as src, open(out_file, "wb") as dst:
                dst.write(src.read())
            safe_map[name] = out_file

    lines = ["ffconcat version 1.0"]
    last_rel = None
    for frame in frames:
        if not isinstance(frame, dict):
            continue
        fname = str(frame.get("file") or "")
        delay_ms = max(10, min(10000, int(frame.get("delay") or 50)))
        if fname not in safe_map:
            continue
        rel = f"ugoira_frames/{fname}"
        lines.append(f"file '{rel}'")
        lines.append(f"duration {delay_ms / 1000.0:.4f}")
        last_rel = rel
    if not last_rel:
        raise EngineError("PlatformUnavailable")
    # Repeat final frame per FFmpeg concat demuxer specification so final duration is honored.
    lines.append(f"file '{last_rel}'")
    concat_path = work / "ugoira_concat.txt"
    concat_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return concat_path


def _extract_json_after(text, marker):
    idx = text.find(marker)
    if idx < 0:
        return None
    start = text.find("{", idx + len(marker))
    if start < 0:
        return None
    depth = 0
    in_str = False
    esc = False
    for pos in range(start, len(text)):
        ch = text[pos]
        if in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
        else:
            if ch == '"':
                in_str = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    raw = text[start:pos + 1]
                    raw = re.sub(r":\s*undefined\b", ": null", raw)
                    try:
                        return json.loads(raw)
                    except ValueError:
                        return None
    return None


def _xiaohongshu_page_collection(url, public, proxy, platform_cookies):
    match = re.search(r"/([a-fA-F0-9]{24})", public)
    if not match:
        return None
    note_id = match[1].lower()
    raw = _platform_http_bytes(url, "xiaohongshu", proxy, platform_cookies).decode("utf-8", errors="replace")
    state = _extract_json_after(raw, "window.__INITIAL_STATE__=")
    if not isinstance(state, dict):
        if any(k in raw for k in ("captcha", "登录", "website-login")):
            raise EngineError("PlatformLogin")
        return None
    detail_map = ((state.get("note") or {}).get("noteDetailMap") or {})
    entry_box = detail_map.get(note_id) or next(iter(detail_map.values()), None)
    note = entry_box.get("note") if isinstance(entry_box, dict) else None
    if not isinstance(note, dict):
        return None
    title = str(note.get("title") or note.get("desc") or note_id).strip().splitlines()[0][:120] or note_id
    artist = str(((note.get("user") or {}).get("nickname")) or "")
    items = []

    # Video stream if present: prefer watermark-free originVideoKey first, then best h264/h265 stream.
    video_obj = note.get("video") if isinstance(note.get("video"), dict) else {}
    origin_key = str(((video_obj.get("consumer") or {}).get("originVideoKey")) or "").strip().lstrip("/")
    video_candidates = []
    if origin_key and not any(c.isspace() or c in "?#\\" for c in origin_key):
        video_candidates.append((10_000_000_000, f"https://sns-video-bd.xhscdn.com/{origin_key}"))
    video_media = (video_obj.get("media") or {}).get("stream") or {}
    for codec_key, bonus in (("h264", 1_000_000), ("h265", 0)):
        slist = video_media.get(codec_key) or []
        if isinstance(slist, list):
            for s in slist:
                if not isinstance(s, dict):
                    continue
                murl = str(s.get("masterUrl") or "").replace("http://", "https://", 1)
                if murl:
                    score = bonus + int(number(s.get("videoBitrate")) or number(s.get("avgBitrate")) or 0)
                    video_candidates.append((score, murl))
    video_candidates.sort(key=lambda pair: pair[0], reverse=True)
    for _, vurl in video_candidates:
        if _host_in_domains(vurl, PLATFORM_MEDIA_DOMAINS["xiaohongshu"]):
            items.append({
                "id": f"{note_id}_v1", "index": len(items) + 1, "title": title, "partTitle": "视频（无水印）" if origin_key and origin_key in vurl else "视频",
                "artist": artist, "album": "", "trackTitle": title, "cover": "", "thumbnail": "",
                "url": public, "mediaType": "video", "extension": ".mp4", "attachment": "vid-1", "_mediaUrl": vurl,
            })
            break

    # Gallery images + LivePhoto videos (prefer WB_DFT / highest quality watermark-free image).
    image_list = note.get("imageList") or []
    for i, img in enumerate(image_list, 1):
        if not isinstance(img, dict):
            continue
        info_list = img.get("infoList") or []
        best_url = ""
        if isinstance(info_list, list):
            for info_item in info_list:
                if isinstance(info_item, dict) and info_item.get("imageScene") == "WB_DFT" and info_item.get("url"):
                    best_url = str(info_item["url"])
                    break
            if not best_url:
                for info_item in reversed(info_list):
                    if isinstance(info_item, dict) and info_item.get("url"):
                        best_url = str(info_item["url"])
                        break
        best_url = (best_url or str(img.get("urlDefault") or img.get("urlPre") or "")).replace("http://", "https://", 1)
        if _host_in_domains(best_url, PLATFORM_MEDIA_DOMAINS["xiaohongshu"]):
            cov = platform_cover("xiaohongshu", best_url)
            items.append({
                "id": f"{note_id}_img{i}", "index": len(items) + 1, "title": title, "partTitle": f"图 {i}",
                "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                "url": public, "mediaType": "image", "extension": _url_extension(best_url, ".jpg"),
                "attachment": f"img-{i}", "_mediaUrl": best_url,
            })
        if img.get("livePhoto"):
            live_streams = (img.get("stream") or {}).get("h264") or []
            if isinstance(live_streams, list) and live_streams:
                lurl = str(live_streams[0].get("masterUrl") or "").replace("http://", "https://", 1)
                if _host_in_domains(lurl, PLATFORM_MEDIA_DOMAINS["xiaohongshu"]):
                    items.append({
                        "id": f"{note_id}_live{i}", "index": len(items) + 1, "title": title, "partTitle": f"实况 {i}",
                        "artist": artist, "album": "", "trackTitle": title, "cover": platform_cover("xiaohongshu", best_url),
                        "thumbnail": platform_cover("xiaohongshu", best_url),
                        "url": public, "mediaType": "video", "extension": ".mp4",
                        "attachment": f"live-{i}", "_mediaUrl": lurl,
                    })

    if not items:
        return None
    cover = next((it["cover"] for it in items if it.get("cover")), "")
    if items[0]["mediaType"] == "video" and not items[0]["cover"]:
        items[0]["cover"] = cover
        items[0]["thumbnail"] = cover
    return {"kind": "collection", "id": note_id, "title": title, "artist": artist, "cover": cover, "url": public, "items": items}


def _douyin_extract_page_json(raw):
    data = (
        _extract_json_after(raw, "window._ROUTER_DATA =")
        or _extract_json_after(raw, "window._ROUTER_DATA=")
        or _extract_json_after(raw, "window.__INITIAL_STATE__=")
        or _extract_json_after(raw, "window.__INITIAL_STATE__ =")
    )
    if data is None:
        m = re.search(r'<script id="RENDER_DATA"[^>]*>([^<]+)</script>', raw)
        if m:
            try:
                data = json.loads(unquote(m.group(1)))
            except ValueError:
                data = None
    return data if isinstance(data, dict) else None


def _douyin_clean_play_url(raw_url):
    if not isinstance(raw_url, str) or not raw_url:
        return ""
    cleaned = raw_url.replace("http://", "https://", 1).replace("/playwm/", "/play/")
    return cleaned if _host_in_domains(cleaned, PLATFORM_MEDIA_DOMAINS["douyin"]) else ""


def _douyin_page_collection(url, public, proxy, platform_cookies):
    match = re.search(r"/(?:video|note)/([1-9][0-9]{0,19})", public)
    if not match:
        return None
    aweme_id = match[1]
    data = None
    mobile_hdr = {
        "User-Agent": "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "zh-CN,zh;q=0.9",
        "Referer": "https://www.iesdouyin.com/",
        "Sec-Fetch-Dest": "document",
        "Sec-Fetch-Mode": "navigate",
    }
    candidates = [
        (url, {"Accept": "text/html,application/xhtml+xml", "Accept-Language": "zh-CN,zh;q=0.9"}),
        (f"https://www.iesdouyin.com/share/video/{aweme_id}/", mobile_hdr),
        (f"https://m.douyin.com/share/video/{aweme_id}/", mobile_hdr),
        (f"https://www.iesdouyin.com/share/note/{aweme_id}/", mobile_hdr),
    ]
    for page_url, extra_hdr in candidates:
        try:
            raw = _platform_http_bytes(page_url, "douyin", proxy, platform_cookies, extra_headers=extra_hdr).decode("utf-8", errors="replace")
            data = _douyin_extract_page_json(raw)
            if data is not None:
                break
        except Exception:
            continue
    if not isinstance(data, dict):
        return None

    def find_detail(obj):
        if isinstance(obj, dict):
            if "aweme_detail" in obj and isinstance(obj["aweme_detail"], dict):
                return obj["aweme_detail"]
            if "item_list" in obj and isinstance(obj["item_list"], list) and obj["item_list"] and isinstance(obj["item_list"][0], dict):
                return obj["item_list"][0]
            if ("images" in obj and isinstance(obj.get("images"), list) and obj.get("images")) or (
                    "video" in obj and isinstance(obj.get("video"), dict) and "play_addr" in obj["video"]):
                return obj
            for v in obj.values():
                found = find_detail(v)
                if found is not None:
                    return found
        elif isinstance(obj, list):
            for v in obj:
                found = find_detail(v)
                if found is not None:
                    return found
        return None

    detail = find_detail(data)
    if not isinstance(detail, dict):
        return None
    title = str(detail.get("desc") or aweme_id).strip().splitlines()[0][:120] or aweme_id
    artist = str(((detail.get("author") or {}).get("nickname")) or "")
    items = []
    images = detail.get("images") or []
    if isinstance(images, list) and images:
        for i, img in enumerate(images, 1):
            if not isinstance(img, dict):
                continue
            urls = img.get("url_list") or img.get("urlList") or []
            chosen = next((str(u).replace("http://", "https://", 1) for u in urls if isinstance(u, str) and not u.endswith(".heic") and _host_in_domains(str(u).replace("http://", "https://", 1), PLATFORM_MEDIA_DOMAINS["douyin"])), "")
            if not chosen:
                chosen = next((str(u).replace("http://", "https://", 1) for u in urls if isinstance(u, str) and _host_in_domains(str(u).replace("http://", "https://", 1), PLATFORM_MEDIA_DOMAINS["douyin"])), "")
            if chosen:
                cov = platform_cover("douyin", chosen)
                items.append({
                    "id": f"{aweme_id}_img{i}", "index": len(items) + 1, "title": title, "partTitle": f"图 {i}",
                    "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                    "url": public, "mediaType": "image", "extension": _url_extension(chosen, ".webp"),
                    "attachment": f"img-{i}", "_mediaUrl": chosen,
                })
            live_video = (img.get("video") or {}).get("play_addr") or {}
            live_urls = live_video.get("url_list") or []
            live_url = next((_douyin_clean_play_url(u) for u in live_urls if _douyin_clean_play_url(u)), "")
            if live_url:
                items.append({
                    "id": f"{aweme_id}_live{i}", "index": len(items) + 1, "title": title, "partTitle": f"实况 {i}",
                    "artist": artist, "album": "", "trackTitle": title, "cover": platform_cover("douyin", chosen),
                    "thumbnail": platform_cover("douyin", chosen),
                    "url": public, "mediaType": "video", "extension": ".mp4",
                    "attachment": f"live-{i}", "_mediaUrl": live_url,
                })
    else:
        # Regular Douyin video fallback: extract highest quality watermark-free stream (playwm -> play).
        video = detail.get("video") if isinstance(detail.get("video"), dict) else {}
        cover_urls = ((video.get("origin_cover") or {}).get("url_list") or (video.get("cover") or {}).get("url_list") or [])
        vid_cover = next((platform_cover("douyin", u) for u in cover_urls if platform_cover("douyin", u)), "")
        best_vid = ""
        bit_rates = video.get("bit_rate") if isinstance(video.get("bit_rate"), list) else []
        scored_streams = []
        for br in bit_rates:
            if not isinstance(br, dict):
                continue
            p_addr = br.get("play_addr") if isinstance(br.get("play_addr"), dict) else {}
            u = next((_douyin_clean_play_url(x) for x in (p_addr.get("url_list") or []) if _douyin_clean_play_url(x)), "")
            if u:
                is_h264 = not bool(br.get("is_h265"))
                scored_streams.append((number(p_addr.get("height")), is_h264, number(br.get("bit_rate")), u))
        if scored_streams:
            scored_streams.sort(reverse=True)
            best_vid = scored_streams[0][3]
        if not best_vid:
            play_urls = ((video.get("play_addr") or {}).get("url_list") or [])
            best_vid = next((_douyin_clean_play_url(u) for u in play_urls if _douyin_clean_play_url(u)), "")
        if best_vid:
            items.append({
                "id": f"{aweme_id}_v1", "index": 1, "title": title, "partTitle": "无水印视频",
                "artist": artist, "album": "", "trackTitle": title, "cover": vid_cover, "thumbnail": vid_cover,
                "url": public, "mediaType": "video", "extension": ".mp4",
                "attachment": "vid-1", "_mediaUrl": best_vid,
            })

    music = detail.get("music") or {}
    music_urls = (music.get("play_url") or {}).get("url_list") or []
    bgm_url = next((str(u).replace("http://", "https://", 1) for u in music_urls if isinstance(u, str) and _host_in_domains(str(u).replace("http://", "https://", 1), PLATFORM_MEDIA_DOMAINS["douyin"])), "")
    if bgm_url and items:
        cov = items[0]["cover"] if items else ""
        items.append({
            "id": f"{aweme_id}_bgm", "index": len(items) + 1, "title": str(music.get("title") or title),
            "partTitle": "背景音乐", "artist": str(music.get("author") or artist), "album": "",
            "trackTitle": str(music.get("title") or title), "cover": cov, "thumbnail": cov,
            "url": public, "mediaType": "audio", "extension": _url_extension(bgm_url, ".mp3"),
            "attachment": "bgm", "_mediaUrl": bgm_url,
        })
    if not items:
        return None
    cover = next((it["cover"] for it in items if it.get("cover")), "")
    return {"kind": "collection", "id": aweme_id, "title": title, "artist": artist, "cover": cover, "url": public, "items": items}


def _tiktok_page_collection(url, public, proxy):
    match = re.search(r"/(?:photo|video)/([1-9][0-9]{0,19})", public)
    if not match:
        return None
    item_id = match[1]
    raw = _platform_http_bytes(url, "tiktok", proxy).decode("utf-8", errors="replace")
    m = re.search(r'<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__"[^>]*>([^<]+)</script>', raw)
    if not m:
        return None
    try:
        data = json.loads(m.group(1))
    except ValueError:
        return None
    struct = ((((data.get("__DEFAULT_SCOPE__") or {}).get("webapp.video-detail") or {}).get("itemInfo") or {}).get("itemStruct"))
    if not isinstance(struct, dict):
        return None
    images = ((struct.get("imagePost") or {}).get("images")) or []
    if not isinstance(images, list) or not images:
        return None
    title = str(struct.get("desc") or item_id).strip().splitlines()[0][:120] or item_id
    artist = str(((struct.get("author") or {}).get("nickname")) or "")
    items = []
    for i, img in enumerate(images, 1):
        urls = ((img.get("imageURL") or {}).get("urlList")) if isinstance(img, dict) else []
        chosen = next((str(u).replace("http://", "https://", 1) for u in (urls or []) if isinstance(u, str) and _host_in_domains(str(u).replace("http://", "https://", 1), PLATFORM_MEDIA_DOMAINS["tiktok"])), "")
        if chosen:
            cov = platform_cover("tiktok", chosen)
            items.append({
                "id": f"{item_id}_img{i}", "index": len(items) + 1, "title": title, "partTitle": f"图 {i}",
                "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                "url": public, "mediaType": "image", "extension": _url_extension(chosen, ".jpg"),
                "attachment": f"img-{i}", "_mediaUrl": chosen,
            })
    bgm = str(((struct.get("music") or {}).get("playUrl")) or "").replace("http://", "https://", 1)
    if bgm and _host_in_domains(bgm, PLATFORM_MEDIA_DOMAINS["tiktok"]):
        cov = items[0]["cover"] if items else ""
        items.append({
            "id": f"{item_id}_bgm", "index": len(items) + 1, "title": str((struct.get("music") or {}).get("title") or title),
            "partTitle": "背景音乐", "artist": str((struct.get("music") or {}).get("authorName") or artist), "album": "",
            "trackTitle": str((struct.get("music") or {}).get("title") or title), "cover": cov, "thumbnail": cov,
            "url": public, "mediaType": "audio", "extension": _url_extension(bgm, ".mp3"),
            "attachment": "bgm", "_mediaUrl": bgm,
        })
    if not items:
        return None
    cover = next((it["cover"] for it in items if it.get("cover")), "")
    return {"kind": "collection", "id": item_id, "title": title, "artist": artist, "cover": cover, "url": public, "items": items}


def _instagram_shortcode_to_media_id(shortcode):
    alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    media_id = 0
    for ch in shortcode:
        idx = alphabet.find(ch)
        if idx < 0:
            return None
        media_id = media_id * 64 + idx
    return str(media_id) if media_id > 0 else None


def _cookie_value_from_text(cookie_text, name):
    if not isinstance(cookie_text, str) or not cookie_text:
        return ""
    for line in cookie_text.splitlines():
        row = line.rstrip("\r")
        if row.startswith("#HttpOnly_"):
            row = row[10:]
        elif row.startswith("#") or not row:
            continue
        fields = row.split("\t")
        if len(fields) == 7 and fields[5] == name and fields[6]:
            return fields[6]
    return ""


def _instagram_page_collection(url, public, proxy, platform_cookies):
    match = re.search(r"/(?:reel|p|tv)/([A-Za-z0-9_-]{5,64})", public)
    if not match:
        return None
    shortcode = match[1]
    media = None
    csrf = _cookie_value_from_text(platform_cookies, "csrftoken")
    base_ig_headers = {"Accept": "application/json", "X-IG-App-ID": "936619743392459"}
    if csrf:
        base_ig_headers["X-CSRFToken"] = csrf

    # 1. Standard JSON endpoint & authenticated mobile media info endpoint
    api_candidates = [
        (f"https://www.instagram.com/p/{shortcode}/?__a=1&__d=dis", base_ig_headers),
    ]
    if platform_cookies:
        media_id = _instagram_shortcode_to_media_id(shortcode)
        if media_id:
            mobile_headers = dict(base_ig_headers)
            mobile_headers["User-Agent"] = "Instagram 317.0.0.34.109 Android (33/13; 420dpi; 1080x2400; Google; Pixel 7; panther; gs201; en_US; 564222481)"
            api_candidates.append((f"https://i.instagram.com/api/v1/media/{media_id}/info/", mobile_headers))
    for api_url, headers in api_candidates:
        try:
            raw = _platform_http_bytes(api_url, "instagram", proxy, platform_cookies, extra_headers=headers).decode("utf-8", errors="replace")
            data = json.loads(raw)
        except Exception:
            continue
        if isinstance(data, dict):
            items_arr = data.get("items")
            if isinstance(items_arr, list) and items_arr and isinstance(items_arr[0], dict):
                media = items_arr[0]
                break
            elif isinstance((data.get("graphql") or {}).get("shortcode_media"), dict):
                media = data["graphql"]["shortcode_media"]
                break

    # 2. Logged-in web HTML / public embed fallback
    if not isinstance(media, dict):
        html_targets = [f"https://www.instagram.com/p/{shortcode}/embed/captioned/"]
        if platform_cookies:
            html_targets.insert(0, f"https://www.instagram.com/p/{shortcode}/")
        for page_url in html_targets:
            try:
                page_html = _platform_http_bytes(
                    page_url, "instagram", proxy, platform_cookies,
                    extra_headers={"Accept": "text/html,application/xhtml+xml"},
                ).decode("utf-8", errors="replace")
                for marker in ('"xdt_shortcode_media":', '"gql_data":', '"shortcode_media":'):
                    gql = _extract_json_after(page_html, marker)
                    if isinstance(gql, dict):
                        media = gql.get("shortcode_media") if isinstance(gql.get("shortcode_media"), dict) else gql
                        break
                if isinstance(media, dict):
                    break
                img_match = re.search(r'<img[^>]+class="[^"]*EmbeddedMediaImage[^"]*"[^>]+src="([^"]+)"', page_html)
                if img_match:
                    img_url = html.unescape(img_match.group(1))
                    if _host_in_domains(img_url, PLATFORM_MEDIA_DOMAINS["instagram"]):
                        cov = platform_cover("instagram", img_url)
                        return {
                            "kind": "collection", "id": shortcode, "title": shortcode, "artist": "",
                            "cover": cov, "url": public,
                            "items": [{
                                "id": f"{shortcode}_img1", "index": 1, "title": shortcode, "partTitle": "",
                                "artist": "", "album": "", "trackTitle": shortcode, "cover": cov, "thumbnail": cov,
                                "url": public, "mediaType": "image", "extension": _url_extension(img_url, ".jpg"),
                                "attachment": "img-1", "_mediaUrl": img_url,
                            }],
                        }
            except Exception:
                continue

    if not isinstance(media, dict):
        return None

    title = str(((media.get("caption") or {}).get("text")) or shortcode).strip().splitlines()[0][:120] or shortcode
    artist = str(((media.get("user") or {}).get("username")) or ((media.get("owner") or {}).get("username")) or "")
    slides = media.get("carousel_media") or [((e or {}).get("node") or {}) for e in ((media.get("edge_sidecar_to_children") or {}).get("edges") or [])]
    if not slides:
        slides = [media]

    items = []
    for i, slide in enumerate(slides, 1):
        if not isinstance(slide, dict):
            continue
        vid_versions = slide.get("video_versions") or []
        vurl = str(vid_versions[0].get("url") if vid_versions and isinstance(vid_versions[0], dict) else slide.get("video_url") or "")
        img_candidates = ((slide.get("image_versions2") or {}).get("candidates")) or []
        iurl = str(img_candidates[0].get("url") if img_candidates and isinstance(img_candidates[0], dict) else slide.get("display_url") or "")
        cov = platform_cover("instagram", iurl)
        if vurl and _host_in_domains(vurl, PLATFORM_MEDIA_DOMAINS["instagram"]):
            items.append({
                "id": f"{shortcode}_v{i}", "index": len(items) + 1, "title": title, "partTitle": f"视频 {i}" if len(slides) > 1 else "",
                "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                "url": public, "mediaType": "video", "extension": ".mp4",
                "attachment": f"vid-{i}", "_mediaUrl": vurl,
            })
        elif iurl and _host_in_domains(iurl, PLATFORM_MEDIA_DOMAINS["instagram"]):
            items.append({
                "id": f"{shortcode}_img{i}", "index": len(items) + 1, "title": title, "partTitle": f"图 {i}" if len(slides) > 1 else "",
                "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                "url": public, "mediaType": "image", "extension": _url_extension(iurl, ".jpg"),
                "attachment": f"img-{i}", "_mediaUrl": iurl,
            })
    if not items:
        return None
    cover = next((it["cover"] for it in items if it.get("cover")), "")
    return {"kind": "collection", "id": shortcode, "title": title, "artist": artist, "cover": cover, "url": public, "items": items}


def _reddit_fetch_post_json(post_id, proxy, platform_cookies=None):
    """Fetch Reddit post JSON via logged-in OAuth API first, then old/www JSON endpoints."""
    browser_ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    app_ua = "BiliDownload/0.6 (+https://github.com/WkJ01N/BiliDownload)"
    attempts = []
    token_v2 = _extract_cookie_value(platform_cookies, "token_v2")
    if token_v2 and not any(ord(c) < 32 or ord(c) == 127 for c in token_v2):
        attempts.append((
            f"https://oauth.reddit.com/comments/{post_id}?raw_json=1",
            {"User-Agent": browser_ua, "Accept": "application/json", "Authorization": f"Bearer {token_v2}"},
        ))
    attempts.extend([
        (f"https://old.reddit.com/comments/{post_id}.json?raw_json=1", {"User-Agent": browser_ua, "Accept": "application/json"}),
        (f"https://www.reddit.com/comments/{post_id}.json?raw_json=1", {"User-Agent": browser_ua, "Accept": "application/json"}),
        (f"https://old.reddit.com/comments/{post_id}.json?raw_json=1", {"User-Agent": app_ua, "Accept": "application/json"}),
    ])
    saw_restricted = False
    for endpoint, headers in attempts:
        try:
            raw = _platform_http_bytes(endpoint, "reddit", proxy, platform_cookies, extra_headers=headers).decode("utf-8", errors="replace")
            parsed = json.loads(raw)
            if isinstance(parsed, list) and parsed:
                return parsed, False
            if isinstance(parsed, dict) and parsed.get("error") in (403, 429):
                saw_restricted = True
        except HTTPError as exc:
            if exc.code in (403, 429):
                saw_restricted = True
            continue
        except ValueError:
            lower = raw.lower() if "raw" in locals() else ""
            if any(k in lower for k in ("whoa there, pardner", "blocked by network security", "you've been blocked", "client challenge")):
                saw_restricted = True
            continue
        except Exception:
            continue
    return None, saw_restricted


def _reddit_video_info(post, public, proxy, platform_cookies=None):
    """Build a yt-dlp-compatible video info dict from Reddit post JSON when yt-dlp's .json call is blocked."""
    media_post = post
    crossposts = post.get("crosspost_parent_list")
    if isinstance(crossposts, list) and crossposts and isinstance(crossposts[0], dict):
        if not post.get("is_gallery") and not post.get("is_video"):
            media_post = crossposts[0]
    rvideo = ((media_post.get("secure_media") or {}).get("reddit_video")
              or (media_post.get("media") or {}).get("reddit_video") or {})
    if not isinstance(rvideo, dict) or not rvideo:
        return None
    hls_url = html.unescape(str(rvideo.get("hls_url") or ""))
    fallback_vid = html.unescape(str(rvideo.get("fallback_url") or ""))
    formats = []
    if hls_url and _host_in_domains(hls_url, PLATFORM_MEDIA_DOMAINS["reddit"]):
        try:
            m3u8_text = _platform_http_bytes(
                hls_url, "reddit", proxy, platform_cookies,
                extra_headers={"Accept": "application/vnd.apple.mpegurl,*/*"},
                limit=512 * 1024,
            ).decode("utf-8", errors="replace")
            audio_uri = None
            lines = [ln.strip() for ln in m3u8_text.splitlines() if ln.strip()]
            for ln in lines:
                if ln.startswith("#EXT-X-MEDIA:") and "TYPE=AUDIO" in ln:
                    m_uri = re.search(r'URI="([^"]+)"', ln)
                    if m_uri:
                        cand = urljoin(hls_url, m_uri.group(1))
                        if _host_in_domains(cand, PLATFORM_MEDIA_DOMAINS["reddit"]):
                            audio_uri = cand
            if audio_uri:
                formats.append({
                    "format_id": "hls-audio",
                    "url": audio_uri,
                    "ext": "mp4",
                    "protocol": "m3u8_native",
                    "vcodec": "none",
                    "acodec": "mp4a.40.2",
                    "abr": 128,
                })
            for idx, ln in enumerate(lines):
                if not ln.startswith("#EXT-X-STREAM-INF:"):
                    continue
                if idx + 1 >= len(lines) or lines[idx + 1].startswith("#"):
                    continue
                variant_url = urljoin(hls_url, lines[idx + 1])
                if not _host_in_domains(variant_url, PLATFORM_MEDIA_DOMAINS["reddit"]):
                    continue
                m_res = re.search(r"RESOLUTION=(\d+)x(\d+)", ln)
                w = int(m_res.group(1)) if m_res else int(rvideo.get("width") or 0)
                h = int(m_res.group(2)) if m_res else int(rvideo.get("height") or 720)
                m_bw = re.search(r"BANDWIDTH=(\d+)", ln)
                tbr = int(m_bw.group(1)) // 1000 if m_bw else 0
                has_audio_group = "AUDIO=" in ln and audio_uri is not None
                formats.append({
                    "format_id": f"hls-{h}p-{idx}",
                    "url": variant_url,
                    "ext": "mp4",
                    "protocol": "m3u8_native",
                    "vcodec": "avc1.64001f",
                    "acodec": "none" if has_audio_group else "mp4a.40.2",
                    "width": w,
                    "height": h,
                    "tbr": tbr,
                })
        except Exception:
            pass
    if not formats:
        return None
    post_id = str(post.get("id") or "reddit")
    title = str(post.get("title") or post_id).strip()[:120] or post_id
    artist = str(post.get("author") or "")
    thumb = ""
    preview_imgs = ((media_post.get("preview") or {}).get("images") or [])
    if isinstance(preview_imgs, list) and preview_imgs and isinstance(preview_imgs[0], dict):
        thumb = html.unescape(str(((preview_imgs[0].get("source") or {}).get("url")) or ""))
    if not thumb:
        thumb = html.unescape(str(media_post.get("thumbnail") or ""))
    return {
        "id": post_id,
        "title": title,
        "uploader": artist,
        "artist": artist,
        "duration": rvideo.get("duration") or 0,
        "thumbnail": thumb,
        "formats": formats,
        "webpage_url": public,
    }


def _reddit_json_collection(public, proxy, platform_cookies=None):
    # Direct i.redd.it image/gif link needs no JSON round-trip.
    if public.startswith("https://i.redd.it/"):
        fname = public.rsplit("/", 1)[-1]
        ext = _url_extension(public, ".jpg")
        cov = platform_cover("reddit", public)
        return {
            "kind": "collection", "id": fname.rsplit(".", 1)[0], "title": fname, "artist": "",
            "cover": cov, "url": public,
            "items": [{
                "id": fname.rsplit(".", 1)[0] + "_img1", "index": 1, "title": fname, "partTitle": "",
                "artist": "", "album": "", "trackTitle": fname, "cover": cov, "thumbnail": cov,
                "url": public, "mediaType": "image", "extension": ext, "attachment": "img-1", "_mediaUrl": public,
            }],
        }

    match = re.search(r"/comments/([A-Za-z0-9]{4,16})", public)
    if not match:
        return None
    post_id = match[1]
    data, _ = _reddit_fetch_post_json(post_id, proxy, platform_cookies)
    if not isinstance(data, list) or not data:
        return None
    post = ((((data[0].get("data") or {}).get("children") or [{}])[0]).get("data"))
    if not isinstance(post, dict):
        return None
    title = str(post.get("title") or post_id).strip()[:120] or post_id
    artist = str(post.get("author") or "")
    # Unwrap crosspost parent when the wrapper post holds no direct media.
    media_post = post
    crossposts = post.get("crosspost_parent_list")
    if isinstance(crossposts, list) and crossposts and isinstance(crossposts[0], dict):
        if not post.get("is_gallery") and not post.get("is_video"):
            media_post = crossposts[0]

    items = []
    if media_post.get("is_gallery") and isinstance(media_post.get("gallery_data"), dict) and isinstance(media_post.get("media_metadata"), dict):
        meta = media_post["media_metadata"]
        for i, entry in enumerate((media_post["gallery_data"].get("items") or []), 1):
            mid = entry.get("media_id") if isinstance(entry, dict) else None
            info = meta.get(mid) if mid else None
            src = (info.get("s") or {}) if isinstance(info, dict) else {}
            mp4_url = html.unescape(str(src.get("mp4") or ""))
            gif_url = html.unescape(str(src.get("gif") or ""))
            img_url = html.unescape(str(src.get("u") or ""))
            if mp4_url and _host_in_domains(mp4_url, PLATFORM_MEDIA_DOMAINS["reddit"]):
                cov = platform_cover("reddit", img_url or gif_url)
                items.append({
                    "id": f"{post_id}_vid{i}", "index": len(items) + 1, "title": title, "partTitle": f"动图 {i}",
                    "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                    "url": public, "mediaType": "video", "extension": ".mp4",
                    "attachment": f"vid-{i}", "_mediaUrl": mp4_url,
                })
            else:
                iurl = gif_url or img_url
                if iurl and _host_in_domains(iurl, PLATFORM_MEDIA_DOMAINS["reddit"]):
                    cov = platform_cover("reddit", iurl)
                    items.append({
                        "id": f"{post_id}_img{i}", "index": len(items) + 1, "title": title, "partTitle": f"图 {i}",
                        "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                        "url": public, "mediaType": "image", "extension": _url_extension(iurl, ".gif" if gif_url else ".jpg"),
                        "attachment": f"img-{i}", "_mediaUrl": iurl,
                    })
    else:
        direct = html.unescape(str(media_post.get("url_overridden_by_dest") or media_post.get("url") or ""))
        if direct and _host_in_domains(direct, PLATFORM_MEDIA_DOMAINS["reddit"]) and _url_extension(direct, "") in (".jpg", ".png", ".webp", ".gif"):
            cov = platform_cover("reddit", direct)
            items.append({
                "id": f"{post_id}_img1", "index": 1, "title": title, "partTitle": "",
                "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                "url": public, "mediaType": "image", "extension": _url_extension(direct, ".jpg"),
                "attachment": "img-1", "_mediaUrl": direct,
            })
        else:
            rvideo = ((media_post.get("secure_media") or {}).get("reddit_video")
                      or (media_post.get("media") or {}).get("reddit_video") or {})
            fallback_vid = html.unescape(str(rvideo.get("fallback_url") or ""))
            if fallback_vid and _host_in_domains(fallback_vid, PLATFORM_MEDIA_DOMAINS["reddit"]):
                thumb = html.unescape(str(media_post.get("thumbnail") or ""))
                cov = platform_cover("reddit", thumb)
                items.append({
                    "id": f"{post_id}_v1", "index": 1, "title": title, "partTitle": "视频",
                    "artist": artist, "album": "", "trackTitle": title, "cover": cov, "thumbnail": cov,
                    "url": public, "mediaType": "video", "extension": ".mp4",
                    "attachment": "vid-1", "_mediaUrl": fallback_vid,
                })
    if not items:
        return None
    cover = next((it["cover"] for it in items if it.get("cover")), "")
    return {"kind": "collection", "id": post_id, "title": title, "artist": artist, "cover": cover, "url": public, "items": items}


def _strip_internal_fields(collection):
    public_items = []
    for item in collection["items"]:
        public_items.append({k: v for k, v in item.items() if not k.startswith("_")})
    return {
        "kind": "collection",
        "id": collection["id"],
        "title": collection["title"],
        "artist": collection.get("artist") or "",
        "cover": collection.get("cover") or "",
        "url": collection["url"],
        "items": public_items,
    }


def _try_page_collection(platform, url, public, proxy, platform_cookies):
    try:
        if platform == "xiaohongshu":
            return _xiaohongshu_page_collection(url, public, proxy, platform_cookies)
        if platform == "douyin":
            return _douyin_page_collection(url, public, proxy, platform_cookies)
        if platform == "tiktok":
            return _tiktok_page_collection(url, public, proxy)
        if platform == "instagram":
            return _instagram_page_collection(url, public, proxy, platform_cookies)
        if platform == "reddit":
            return _reddit_json_collection(public, proxy, platform_cookies)
    except EngineError:
        raise
    except Exception:
        return None
    return None


def _execute_collection_fetch(collection, platform, request, work, proxy, platform_cookies):
    attachment = request.get("attachment")
    target = next((it for it in collection["items"] if it.get("attachment") == attachment), None)
    if target is None and len(collection["items"]) == 1:
        target = collection["items"][0]
    if target is None:
        raise EngineError("TrackChanged")
    transfer = transfer_control(request, work, emit)
    if target.get("mediaType") == "ugoira":
        zip_path = work / "ugoira.zip"
        try:
            _, zip_bytes = _download_direct_media(
                target["_zipUrl"], "pixiv", zip_path, proxy, emit, transfer, platform_cookies, fallback_ext=".zip",
            )
            concat_path = _extract_ugoira_concat(zip_path, target["_frames"], work)
            return {"file": concat_path.name, "ugoira": True, "extension": ".gif", "bytes": zip_bytes}
        finally:
            zip_path.unlink(missing_ok=True)
    media_url_str = target.get("_mediaUrl")
    if not media_url_str:
        raise EngineError("PlatformUnavailable")
    media_type = target.get("mediaType") or "image"
    dest_name = "audio.track" if media_type == "audio" else ("video.track" if media_type == "video" else "media.track")
    ext, size = _download_direct_media(
        media_url_str, platform, work / dest_name, proxy, emit, transfer, platform_cookies,
        fallback_ext=target.get("extension") or ".jpg",
    )
    if media_type == "video":
        return {"audio": False, "format": target.get("attachment") or "direct", "height": 0, "file": dest_name, "extension": ext, "bytes": size}
    if media_type == "audio":
        return {"audio": True, "format": target.get("attachment") or "bgm", "height": 0, "file": dest_name, "extension": ext, "bytes": size}
    return {"file": dest_name, "extension": ext, "bytes": size}


def _playlist_entries_to_collection(info, platform, public, audio_only):
    entries = [e for e in (info.get("entries") or []) if isinstance(e, dict)]
    if not entries:
        return None
    title = str(info.get("title") or info.get("id") or platform)
    artist = str(info.get("artist") or info.get("uploader") or "")
    cover = platform_cover(platform, info.get("thumbnail"))
    items = []
    for idx, row in enumerate(entries[:100], 1):
        entry_id = str(row.get("id") or f"{idx}")
        if not PLATFORM_MEDIA_ID.fullmatch(entry_id):
            entry_id = f"item_{idx}"
        entry_url = row.get("webpage_url") or row.get("url") or ""
        parsed = platform_url(platform, entry_url) if isinstance(entry_url, str) else None
        item_url = parsed[0] if parsed else public
        entry_cover = platform_cover(platform, row.get("thumbnail")) or cover
        entry_title = str(row.get("track") or row.get("title") or f"{title} #{idx}")
        entry_artist = str(row.get("artist") or row.get("uploader") or artist)
        entry_album = str(row.get("album") or (title if audio_only else ""))
        vids = compatible(row, platform)
        auds = audio_choices(row, platform)
        is_audio = audio_only or (not vids and bool(auds))
        item = {
            "id": entry_id,
            "index": idx,
            "title": entry_title if audio_only else title,
            "partTitle": "" if audio_only else (str(row.get("title") or f"第 {idx} 项")),
            "artist": entry_artist,
            "album": entry_album,
            "trackTitle": entry_title,
            "cover": entry_cover,
            "thumbnail": entry_cover,
            "url": item_url,
            "mediaType": "audio" if is_audio else "video",
            "extension": ".m4a" if is_audio else ".mp4",
            "attachment": f"entry-{idx}",
            "variants": [r for r, _ in (auds if is_audio else vids)],
            "audioVariants": [r for r, _ in auds] if not is_audio else [],
        }
        items.append(item)
    return {"kind": "collection", "id": str(info.get("id") or "collection"), "title": title, "artist": artist, "cover": cover or (items[0]["cover"] if items else ""), "url": public, "items": items}


def filter_platform_cookies(platform, raw_cookies):
    allowed = PLATFORM_COOKIE_DOMAINS.get(platform)
    if not allowed or not isinstance(raw_cookies, str) or not raw_cookies.strip():
        return None
    rows = []
    for line in raw_cookies.splitlines():
        row = line.rstrip("\r")
        data = row[10:] if row.startswith("#HttpOnly_") else row
        fields = data.split("\t")
        if len(fields) != 7 or any(any(ord(ch) < 32 or ord(ch) == 127 for ch in f) for f in fields):
            continue
        host = fields[0].lstrip(".").lower()
        if not any(host == d or host.endswith("." + d) for d in allowed):
            continue
        if fields[1] not in ("TRUE", "FALSE") or fields[3] not in ("TRUE", "FALSE") or not fields[2].startswith("/"):
            continue
        if not fields[5] or not fields[6]:
            continue
        fields[0] = ("." + host) if fields[1] == "TRUE" else host
        rows.append("\t".join(fields))
    if not rows:
        return None
    return "# Netscape HTTP Cookie File\n" + "\n".join(rows) + "\n"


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


def _vimeo_player_config_info(public, proxy, platform_cookies):
    """Fallback to Vimeo's public player config JSON when yt-dlp's OAuth client fails."""
    match = re.search(r"/([1-9][0-9]{0,15})(?:$|[/?#])", public)
    if not match:
        return None
    vid = match[1]
    raw = _platform_http_bytes(
        f"https://player.vimeo.com/video/{vid}/config",
        "vimeo", proxy, platform_cookies,
        extra_headers={"Accept": "application/json", "Referer": "https://vimeo.com/"},
    ).decode("utf-8", errors="replace")
    cfg = json.loads(raw)
    if not isinstance(cfg, dict):
        return None
    video = cfg.get("video") or {}
    files = (cfg.get("request") or {}).get("files") or {}
    formats = []

    for idx, prog in enumerate(files.get("progressive") or [], 1):
        if not isinstance(prog, dict):
            continue
        purl = str(prog.get("url") or "")
        if not media_url(purl):
            continue
        h = _positive_int(prog.get("height"))
        w = _positive_int(prog.get("width"))
        formats.append({
            "format_id": f"prog-{h or idx}p",
            "url": purl,
            "protocol": "https",
            "ext": "mp4",
            "vcodec": "avc1",
            "acodec": "mp4a.40.2",
            "width": w,
            "height": h,
            "fps": prog.get("fps") or 0,
            "tbr": prog.get("bitrate") or 0,
        })

    hls = files.get("hls") or {}
    cdns = hls.get("cdns") or {}
    default_cdn = hls.get("default_cdn")
    cdn_order = []
    if default_cdn and default_cdn in cdns:
        cdn_order.append(default_cdn)
    cdn_order.extend(k for k in cdns.keys() if k != default_cdn)
    saw_drm = False
    for cdn_name in cdn_order:
        cdn_obj = cdns.get(cdn_name) or {}
        candidate_urls = [cdn_obj.get("url"), cdn_obj.get("avc_url"), cdn_obj.get("fallback_url")]
        picked_master = ""
        for cand in candidate_urls:
            if not isinstance(cand, str) or not media_url(cand):
                continue
            if "/drm/" in cand.lower():
                saw_drm = True
                continue
            picked_master = cand
            break
        if not picked_master:
            continue
        try:
            m3u8 = _platform_http_bytes(
                picked_master, "vimeo", proxy, platform_cookies,
                extra_headers={"Accept": "*/*", "Referer": "https://player.vimeo.com/"},
            ).decode("utf-8", errors="replace")
            if "method=sample-aes" in m3u8.lower() or "skd://drm" in m3u8.lower():
                saw_drm = True
                continue
            lines = [line.strip() for line in m3u8.splitlines() if line.strip()]
            audio_idx = 0
            video_idx = 0
            cdn_formats = []
            for idx, line in enumerate(lines):
                if line.startswith("#EXT-X-MEDIA:") and "TYPE=AUDIO" in line:
                    uri_m = re.search(r'URI="([^"]+)"', line)
                    if not uri_m:
                        continue
                    aurl = urljoin(picked_master, uri_m.group(1))
                    if not media_url(aurl):
                        continue
                    if "/drm/" in aurl.lower():
                        saw_drm = True
                        continue
                    audio_idx += 1
                    gid_m = re.search(r'GROUP-ID="([^"]+)"', line)
                    lang_m = re.search(r'LANGUAGE="([^"]+)"', line)
                    abr = 192 if gid_m and "high" in gid_m.group(1).lower() else 128
                    cdn_formats.append({
                        "format_id": f"hls-audio-{audio_idx}",
                        "url": aurl,
                        "protocol": "m3u8_native",
                        "ext": "m4a",
                        "vcodec": "none",
                        "acodec": "mp4a.40.2",
                        "abr": abr,
                        "language": lang_m.group(1) if lang_m else "",
                        "http_headers": {"Referer": "https://player.vimeo.com/"},
                    })
                elif line.startswith("#EXT-X-STREAM-INF:") and idx + 1 < len(lines) and not lines[idx + 1].startswith("#"):
                    vurl = urljoin(picked_master, lines[idx + 1])
                    if not media_url(vurl):
                        continue
                    if "/drm/" in vurl.lower():
                        saw_drm = True
                        continue
                    res_m = re.search(r"RESOLUTION=(\d+)x(\d+)", line)
                    bw_m = re.search(r"(?:AVERAGE-)?BANDWIDTH=(\d+)", line)
                    fps_m = re.search(r"FRAME-RATE=([0-9.]+)", line)
                    codecs_m = re.search(r'CODECS="([^"]+)"', line)
                    has_audio_group = "AUDIO=" in line
                    w = int(res_m.group(1)) if res_m else 0
                    h = int(res_m.group(2)) if res_m else 0
                    if h <= 0:
                        continue
                    video_idx += 1
                    codecs_str = (codecs_m.group(1) if codecs_m else "").lower()
                    vcodec = "avc1"
                    if "hev1" in codecs_str or "hvc1" in codecs_str:
                        vcodec = "hvc1"
                    acodec = "none" if has_audio_group else "mp4a.40.2"
                    cdn_formats.append({
                        "format_id": f"hls-{h}p-{video_idx}",
                        "url": vurl,
                        "protocol": "m3u8_native",
                        "ext": "mp4",
                        "vcodec": vcodec,
                        "acodec": acodec,
                        "width": w,
                        "height": h,
                        "fps": float(fps_m.group(1)) if fps_m else 0,
                        "tbr": round(int(bw_m.group(1)) / 1000) if bw_m else 0,
                        "http_headers": {"Referer": "https://player.vimeo.com/"},
                    })
            if cdn_formats:
                formats.extend(cdn_formats)
                break
        except Exception:
            continue

    if not formats:
        if saw_drm:
            raise EngineError("Protected")
        return None
    thumbs = video.get("thumbs") if isinstance(video.get("thumbs"), dict) else {}
    thumb_url = thumbs.get("1280") or thumbs.get("base") or thumbs.get("640") or next(iter(thumbs.values()), "")
    return {
        "id": str(video.get("id") or vid),
        "title": str(video.get("title") or vid),
        "uploader": str(((video.get("owner") or {}).get("name")) or ""),
        "duration": video.get("duration") or 0,
        "thumbnail": thumb_url,
        "formats": formats,
    }


def _positive_int(value):
    return value if type(value) is int and 0 < value <= 2**31 - 1 else 0


def platform_error(exc, platform=None, has_cookies=False):
    if isinstance(exc, EngineError):
        return public_error(str(exc))
    cause = getattr(exc, "cause", None) or exc
    status = getattr(cause, "status", None) or getattr(cause, "code", None)
    message = str(exc).lower()
    match = re.search(r"\b(?:http error|http|status(?: code)?)\s*:?\s*(\d{3})\b", message)
    if status is None and match:
        status = int(match[1])
    # Instagram / gated platforms that return "rate-limit reached or login required" or "no video in this post"
    # should guide the user to login/session refresh rather than generic unavailable errors.
    if platform == "instagram" and any(
            word in message for word in ("login required", "log in", "sign in", "there is no video in this post", "empty media response", "requested content is not available")):
        return "PlatformLogin" if not has_cookies else "PlatformRestricted"
    if platform == "bandcamp" and any(
            word in message for word in (
                "unable to extract", "tralbum", "_fs-ch-", "bot", "challenge",
                "impersonate", "failed to parse", "doesn't contain any tracks",
            )):
        return "PlatformRestricted"
    if not has_cookies and platform in PLATFORM_COOKIE_DOMAINS and any(
            word in message for word in ("login required", "log in", "sign in")):
        return "PlatformLogin"
    if status in (403, 412, 429) or any(word in message for word in (
            "too many requests", "rate limit", "rate-limit", "fresh cookies", "captcha", "not a bot", "risk control",
            "ip address is blocked", "your ip address is unable to access", "unable to access the reddit api",
            "blocked by network security", "whoa there, pardner", "you've been blocked",
            "geo-restricted", "not available in your country", "region", "unable to extract tralbum data", "_fs-ch-", "风控", "频繁", "验证码")):
        return "PlatformRestricted"
    if status == 401 or any(word in message for word in (
            "authenticat", "login", "log in", "sign in", "private video", "need cookies", "premium", "channel member", "dアニメ", "登录")):
        return "PlatformLogin"
    kind = classify(message, False)
    return kind if kind in ("Protected", "Network") else "PlatformUnavailable"


def _parse_osu_json_from_html(page_html):
    match = re.search(r'<script[^>]+id=["\']json-beatmapset["\'][^>]*>(.*?)</script>', page_html, re.S | re.I)
    if not match:
        return None
    try:
        data = json.loads(html.unescape(match.group(1)).strip())
        return data if isinstance(data, dict) else None
    except ValueError:
        return None


def _osu_resolve(url, proxy, platform_cookies):
    set_match = re.search(r"/beatmapsets/([1-9][0-9]{0,15})", url)
    map_match = re.search(r"/beatmaps/([1-9][0-9]{0,15})", url)
    info = None
    set_id = set_match[1] if set_match else None
    if set_id is None and map_match:
        bid = map_match[1]
        try:
            page = _platform_http_bytes(
                f"https://osu.ppy.sh/beatmaps/{bid}", "osu", proxy, platform_cookies,
                extra_headers={"Accept": "text/html,application/xhtml+xml"},
            ).decode("utf-8", errors="replace")
            info = _parse_osu_json_from_html(page)
            if isinstance(info, dict) and info.get("id"):
                set_id = str(info["id"])
        except Exception:
            info = None
        if set_id is None:
            try:
                raw = _platform_http_bytes(
                    f"https://catboy.best/api/v2/b/{bid}", "osu", proxy,
                    extra_headers={"Accept": "application/json"},
                ).decode("utf-8", errors="replace")
                bdata = json.loads(raw)
                if isinstance(bdata, dict) and bdata.get("beatmapset_id"):
                    set_id = str(bdata["beatmapset_id"])
            except Exception:
                pass
    if not set_id or not re.fullmatch(r"[1-9][0-9]{0,15}", str(set_id)):
        raise EngineError("InvalidLink")
    public = f"https://osu.ppy.sh/beatmapsets/{set_id}"
    if info is None:
        try:
            page = _platform_http_bytes(
                public, "osu", proxy, platform_cookies,
                extra_headers={"Accept": "text/html,application/xhtml+xml"},
            ).decode("utf-8", errors="replace")
            info = _parse_osu_json_from_html(page)
        except Exception:
            info = None
    if info is None:
        try:
            raw = _platform_http_bytes(
                f"https://catboy.best/api/v2/s/{set_id}", "osu", proxy,
                extra_headers={"Accept": "application/json"},
            ).decode("utf-8", errors="replace")
            parsed = json.loads(raw)
            if isinstance(parsed, dict) and parsed.get("id"):
                info = parsed
        except Exception:
            info = None
    if not isinstance(info, dict):
        raise EngineError("PlatformUnavailable")

    title = str(info.get("title_unicode") or info.get("title") or f"Beatmapset {set_id}").strip()
    artist = str(info.get("artist_unicode") or info.get("artist") or info.get("creator") or "").strip()
    creator = str(info.get("creator") or "").strip()
    display_title = f"{artist} - {title}" if artist and title and not title.lower().startswith(artist.lower()) else (title or f"Beatmapset {set_id}")
    covers = info.get("covers") if isinstance(info.get("covers"), dict) else {}
    raw_cover = covers.get("raw") or covers.get("cover@2x") or covers.get("cover") or f"https://assets.ppy.sh/beatmaps/{set_id}/covers/cover@2x.jpg"
    cover_url = platform_cover("osu", raw_cover) or f"https://assets.ppy.sh/beatmaps/{set_id}/covers/cover@2x.jpg"
    full_cover_url = platform_cover("osu", covers.get("raw") or covers.get("cover@2x") or cover_url) or cover_url
    has_video = bool(info.get("video"))

    items = []
    def add_item(attachment, part_title, media_type, ext, extra=None):
        row = {
            "id": f"osu_{set_id}_{attachment}",
            "index": len(items) + 1,
            "title": display_title,
            "partTitle": part_title,
            "artist": artist or creator,
            "album": f"osu! #{set_id}",
            "trackTitle": title,
            "cover": cover_url,
            "thumbnail": cover_url,
            "url": public,
            "mediaType": media_type,
            "extension": ext,
            "attachment": attachment,
            "_setId": str(set_id),
            "_coverUrl": full_cover_url,
        }
        if extra:
            row.update(extra)
        items.append(row)

    add_item("osz", "谱面文件（含视频）" if has_video else "谱面文件", "file", ".osz")
    if has_video:
        add_item("osz-novideo", "谱面文件（无视频）", "file", ".osz")
    add_item("audio", "谱面音乐", "audio", ".mp3")
    if has_video:
        add_item("video", "谱面背景视频", "video", ".mp4")
    add_item("bg", "谱面背景原图", "image", ".jpg")
    add_item("cover", "谱面封面", "image", ".jpg", {"_mediaUrl": full_cover_url})
    return {
        "kind": "collection",
        "id": str(set_id),
        "title": display_title,
        "artist": artist or creator,
        "cover": cover_url,
        "url": public,
        "items": items,
    }


def _parse_osu_assets_from_osz(zf):
    """Parse .osu beatmap metadata inside an .osz archive to find AudioFilename, background image, and video."""
    audio_name = None
    bg_name = None
    video_name = None
    names = zf.namelist()
    by_lower = {n.replace("\\", "/").lstrip("/").lower(): n for n in names if not n.endswith("/")}
    for name in names:
        if not name.lower().endswith(".osu"):
            continue
        try:
            text = zf.read(name).decode("utf-8", errors="replace")
        except Exception:
            continue
        in_events = False
        for raw_line in text.splitlines():
            line = raw_line.strip()
            if not line or line.startswith("//"):
                continue
            if line.startswith("[") and line.endswith("]"):
                in_events = line.lower() == "[events]"
                continue
            if audio_name is None and line.lower().startswith("audiofilename:"):
                cand = line.split(":", 1)[1].strip().replace("\\", "/").lstrip("/")
                if cand and cand.lower() in by_lower:
                    audio_name = by_lower[cand.lower()]
            if in_events:
                if bg_name is None and (line.startswith("0,0,") or line.startswith("0, 0,")):
                    m = re.search(r'"([^"]+)"', line)
                    if m:
                        cand = m.group(1).strip().replace("\\", "/").lstrip("/")
                        if cand.lower() in by_lower:
                            bg_name = by_lower[cand.lower()]
                if video_name is None and (line.lower().startswith("video,") or line.startswith("1,")):
                    m = re.search(r'"([^"]+)"', line)
                    if m:
                        cand = m.group(1).strip().replace("\\", "/").lstrip("/")
                        if cand.lower() in by_lower:
                            video_name = by_lower[cand.lower()]
        if audio_name and bg_name and video_name:
            break

    def largest_by_ext(exts):
        cands = [zf.getinfo(n) for n in names if not n.endswith("/") and Path(n).suffix.lower() in exts]
        return max(cands, key=lambda i: i.file_size).filename if cands else None

    if audio_name is None:
        audio_name = largest_by_ext({".mp3", ".ogg", ".wav", ".flac", ".m4a"})
    if bg_name is None:
        bg_name = largest_by_ext({".jpg", ".jpeg", ".png", ".webp"})
    if video_name is None:
        video_name = largest_by_ext({".mp4", ".avi", ".flv", ".mkv", ".webm", ".mov"})
    return audio_name, bg_name, video_name


def _download_osu_archive(set_id, no_video, dest_path, proxy, report, transfer, platform_cookies):
    candidates = []
    if platform_cookies:
        official = f"https://osu.ppy.sh/beatmapsets/{set_id}/download" + ("?noVideo=1" if no_video else "")
        candidates.append((official, platform_cookies))
    candidates.append((f"https://catboy.best/d/{set_id}" + ("n" if no_video else ""), None))
    candidates.append((f"https://api.nerinyan.moe/d/{set_id}" + ("?nv=1" if no_video else ""), None))

    saw_login_wall = False
    for cand_url, cand_cookies in candidates:
        try:
            dest_path.unlink(missing_ok=True)
            _, size = _download_direct_media(
                cand_url, "osu", dest_path, proxy, report, transfer, cand_cookies, fallback_ext=".osz",
            )
            if size < 64:
                continue
            with open(dest_path, "rb") as f:
                magic = f.read(4)
            if magic == b"PK\x03\x04":
                return size
            saw_login_wall = True
        except EngineError as err:
            if str(err) == "PlatformLogin":
                saw_login_wall = True
        except Exception:
            continue
    dest_path.unlink(missing_ok=True)
    raise EngineError("PlatformLogin" if (saw_login_wall or not platform_cookies) else "PlatformUnavailable")


def _extract_osz_entry(zf, member_name, dest_path):
    info = zf.getinfo(member_name)
    if info.file_size > 1024 * 1024 * 1024:
        raise EngineError("PlatformUnavailable")
    with zf.open(info, "r") as src, open(dest_path, "wb") as dst:
        shutil.copyfileobj(src, dst, length=256 * 1024)
    ext = Path(member_name).suffix.lower() or ".bin"
    if ext == ".jpeg":
        ext = ".jpg"
    return ext, dest_path.stat().st_size


def _execute_osu_fetch(collection, request, work, proxy, platform_cookies):
    attachment = request.get("attachment") or "osz"
    target = next((it for it in collection["items"] if it.get("attachment") == attachment), None)
    if target is None:
        raise EngineError("TrackChanged")
    transfer = transfer_control(request, work, emit)
    if attachment == "cover":
        ext, size = _download_direct_media(
            target["_coverUrl"], "osu", work / "media.track", proxy, emit, transfer, platform_cookies, fallback_ext=".jpg",
        )
        return {"file": "media.track", "extension": ext, "bytes": size}

    set_id = target["_setId"]
    no_video = attachment in ("osz-novideo", "audio", "bg")
    osz_path = work / "beatmapset.osz"
    size = _download_osu_archive(set_id, no_video, osz_path, proxy, emit, transfer, platform_cookies)
    if attachment in ("osz", "osz-novideo"):
        return {"file": osz_path.name, "extension": ".osz", "bytes": size}

    try:
        with zipfile.ZipFile(osz_path, "r") as zf:
            audio_name, bg_name, video_name = _parse_osu_assets_from_osz(zf)
            if attachment == "audio":
                if not audio_name:
                    raise EngineError("NoAudio")
                ext, out_size = _extract_osz_entry(zf, audio_name, work / "media.track")
                return {"file": "media.track", "extension": ext, "bytes": out_size}
            if attachment == "video":
                if not video_name:
                    raise EngineError("NoFormat")
                ext, out_size = _extract_osz_entry(zf, video_name, work / "media.track")
                return {"file": "media.track", "extension": ext, "bytes": out_size}
            if attachment == "bg":
                if bg_name:
                    ext, out_size = _extract_osz_entry(zf, bg_name, work / "media.track")
                    return {"file": "media.track", "extension": ext, "bytes": out_size}
                ext, out_size = _download_direct_media(
                    target["_coverUrl"], "osu", work / "media.track", proxy, emit, transfer, platform_cookies, fallback_ext=".jpg",
                )
                return {"file": "media.track", "extension": ext, "bytes": out_size}
            raise EngineError("TrackChanged")
    finally:
        osz_path.unlink(missing_ok=True)


def _load_cookies_into_jar(cookiejar, netscape_text, now=None):
    """Load Netscape cookies into yt-dlp's cookiejar while preserving expires=0 session cookies."""
    if not netscape_text:
        return
    current = time.time() if now is None else now
    kept = []
    for raw_line in netscape_text.splitlines():
        line = raw_line.rstrip("\r")
        stripped = line.strip()
        if not stripped or (stripped.startswith("#") and not stripped.startswith("#HttpOnly_")):
            kept.append(line)
            continue
        body = line[len("#HttpOnly_"):] if line.startswith("#HttpOnly_") else line
        cols = body.split("\t")
        if len(cols) == 7:
            exp_raw = cols[4].strip()
            if exp_raw:
                try:
                    exp_val = float(exp_raw)
                except ValueError:
                    continue
                if exp_val > 0 and exp_val <= current:
                    continue
        kept.append(line)
    cookiejar.load(io.StringIO("\n".join(kept) + "\n"), ignore_discard=True, ignore_expires=True)


def _bandcamp_parse_tralbum(tralbum, public):
    if not isinstance(tralbum, dict):
        return None
    current = tralbum.get("current") or {}
    artist = str(tralbum.get("artist") or "").strip()
    album_title = str(current.get("title") or "").strip()
    art_id = tralbum.get("art_id") or current.get("art_id")
    cover = f"https://f4.bcbits.com/img/a{art_id}_10.jpg" if art_id else ""
    tracks = [t for t in (tralbum.get("trackinfo") or []) if isinstance(t, dict)]
    if not tracks:
        return None

    def to_info(tr, idx):
        files = tr.get("file") or {}
        if not isinstance(files, dict):
            return None
        formats = []
        for fmt_key, stream_url in files.items():
            if not isinstance(stream_url, str) or not _host_in_domains(stream_url, ("bcbits.com", "bandcamp.com")):
                continue
            ext = "mp3" if "mp3" in fmt_key.lower() else "m4a"
            abr = 128
            m_abr = re.search(r"(\d{2,3})", fmt_key)
            if m_abr:
                abr = int(m_abr.group(1))
            formats.append({
                "format_id": str(fmt_key),
                "url": stream_url,
                "ext": ext,
                "vcodec": "none",
                "acodec": "mp3" if ext == "mp3" else "aac",
                "abr": abr,
                "protocol": "https",
            })
        if not formats:
            return None
        tid = str(tr.get("track_id") or tr.get("id") or f"bc-{idx}")
        t_title = str(tr.get("title") or album_title or tid).strip()
        t_artist = str(tr.get("artist") or artist).strip()
        return {
            "id": tid,
            "title": t_title,
            "track": t_title,
            "artist": t_artist,
            "uploader": t_artist,
            "album": album_title,
            "duration": tr.get("duration") or 0,
            "thumbnail": cover,
            "formats": formats,
            "webpage_url": public,
        }

    built = [entry for idx, tr in enumerate(tracks, 1) if (entry := to_info(tr, idx)) is not None]
    if not built:
        return None
    if len(built) == 1:
        return built[0]
    return {
        "_type": "playlist",
        "id": str(tralbum.get("id") or "album"),
        "title": album_title or artist or "Bandcamp Album",
        "uploader": artist,
        "thumbnail": cover,
        "entries": built,
    }


def _bandcamp_page_info(public, proxy, platform_cookies, verified_tralbum_json=None):
    """Fallback HTML parser for Bandcamp track/album pages using data-tralbum JSON."""
    if isinstance(verified_tralbum_json, str) and verified_tralbum_json.strip():
        try:
            parsed = json.loads(verified_tralbum_json)
            built = _bandcamp_parse_tralbum(parsed, public)
            if built is not None:
                return built
        except Exception:
            pass
    extra_headers = {
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
        "Referer": "https://bandcamp.com/",
    }
    try:
        raw_bytes = _platform_http_bytes(
            public,
            "bandcamp",
            proxy,
            platform_cookies,
            extra_headers=extra_headers,
            limit=4 * 1024 * 1024,
        )
    except HTTPError as exc:
        if exc.code in (403, 429):
            raise EngineError("PlatformRestricted") from None
        return None
    except Exception:
        return None
    text = raw_bytes.decode("utf-8", errors="ignore")
    lower = text.lower()
    if "/_fs-ch-" in lower or "client challenge" in lower or ("fastly" in lower and "data-tralbum" not in lower):
        raise EngineError("PlatformRestricted")
    m = re.search(r'data-tralbum=(["\'])(.*?)\1', text, re.S | re.I)
    if not m:
        return None
    try:
        tralbum = json.loads(html.unescape(m.group(2)))
    except Exception:
        return None
    return _bandcamp_parse_tralbum(tralbum, public)


def execute_platform(request, work, proxy):
    platform = request["platform"]
    operation = request.get("op")
    source = platform_url(platform, request.get("url"))
    if operation not in ("inspect", "fetch", "subtitles") or source is None:
        raise EngineError("InvalidLink")
    audio_only = request.get("mode", "audio" if platform in AUDIO_ONLY_PLATFORMS else "video") == "audio"
    platform_cookies = filter_platform_cookies(platform, request.get("platformCookies"))
    attachment = request.get("attachment")
    if platform == "osu":
        if operation == "subtitles":
            return {"body": []}
        try:
            collection = _osu_resolve(source[1], proxy, platform_cookies)
            if operation == "inspect":
                return _strip_internal_fields(collection)
            return _execute_osu_fetch(collection, request, work, proxy, platform_cookies)
        except Exception as exc:
            raise EngineError(platform_error(exc)) from None
    if platform == "pixiv":
        if operation == "subtitles":
            return {"body": []}
        try:
            collection = _pixiv_resolve(source[1], proxy, platform_cookies)
            if operation == "inspect":
                return _strip_internal_fields(collection)
            return _execute_collection_fetch(collection, "pixiv", request, work, proxy, platform_cookies)
        except Exception as exc:
            raise EngineError(platform_error(exc)) from None

    is_direct_attachment = isinstance(attachment, str) and (
        attachment.startswith(("img-", "live-", "vid-", "p")) or attachment in ("bgm", "ugoira")
    )
    is_slideshow_url = (
        (platform == "douyin" and "/note/" in source[0]) or
        (platform == "tiktok" and "/photo/" in source[0]) or
        (platform == "reddit" and source[0].startswith("https://i.redd.it/"))
    )
    if is_direct_attachment or is_slideshow_url:
        try:
            public, url, _ = platform_source(platform, source, proxy)
            collection = _try_page_collection(platform, url, public, proxy, platform_cookies)
            if collection is not None:
                if operation == "inspect":
                    return _strip_internal_fields(collection)
                if operation == "fetch":
                    return _execute_collection_fetch(collection, platform, request, work, proxy, platform_cookies)
        except Exception as exc:
            if is_direct_attachment:
                raise EngineError(platform_error(exc)) from None

    is_collection_url = (
        (platform == "bandcamp" and "/album/" in source[0]) or
        (platform == "soundcloud" and "/sets/" in source[0]) or
        (platform == "instagram" and "/p/" in source[0]) or
        (platform == "niconico" and ("/mylist/" in source[0] or "/series/" in source[0]))
    )
    timeout_sec = _request_timeout(request, default=12)
    retries = _request_retries(request, default=2)
    prefer_ipv4 = bool(request.get("preferIpv4"))
    opts = {"quiet": True, "no_warnings": True, "logger": QuietLogger(), "noplaylist": not is_collection_url,
            "extract_flat": False if is_collection_url else "in_playlist",
            "cachedir": request.get("cacheDir") or os.environ.get("YT_DLP_CACHE_DIR") or False,
            "socket_timeout": timeout_sec, "retries": retries, "extractor_retries": 0, "fragment_retries": retries,
            "skip_unavailable_fragments": False, "fixup": "never", "hls_prefer_native": True}
    if prefer_ipv4:
        opts["source_address"] = "0.0.0.0"
    if proxy is not None:
        opts["proxy"] = proxy
    if operation == "subtitles":
        opts.update(writesubtitles=True, writeautomaticsub=True, socket_timeout=min(timeout_sec, 8), retries=0)
    try:
        with ydl_module.YoutubeDL(opts) as ydl:
            if platform_cookies:
                _load_cookies_into_jar(ydl.cookiejar, platform_cookies)
            public, url, _ = platform_source(platform, source, proxy)
            try:
                info = ydl.extract_info(url, download=False)
            except Exception as ydl_exc:
                # Fallback to Vimeo player config JSON when yt-dlp's OAuth client fails (e.g. 401).
                if platform == "vimeo" and operation in ("inspect", "fetch"):
                    try:
                        vimeo_info = _vimeo_player_config_info(public, proxy, platform_cookies)
                    except EngineError:
                        raise
                    except Exception:
                        vimeo_info = None
                    if vimeo_info is not None:
                        info = vimeo_info
                    else:
                        raise ydl_exc
                elif platform == "bandcamp" and operation in ("inspect", "fetch"):
                    try:
                        bc_info = _bandcamp_page_info(
                            public,
                            proxy,
                            platform_cookies,
                            verified_tralbum_json=request.get("verifiedTralbum"),
                        )
                    except EngineError:
                        raise
                    except Exception:
                        bc_info = None
                    if bc_info is not None:
                        info = bc_info
                    else:
                        raise ydl_exc
                elif platform == "reddit" and operation in ("inspect", "fetch"):
                    # Try authenticated OAuth / old.reddit JSON for both video and image/gallery posts.
                    match = re.search(r"/comments/([A-Za-z0-9]{4,16})", public)
                    reddit_info = None
                    saw_restricted = False
                    if match:
                        data, saw_restricted = _reddit_fetch_post_json(match[1], proxy, platform_cookies)
                        if isinstance(data, list) and data:
                            post = ((((data[0].get("data") or {}).get("children") or [{}])[0]).get("data"))
                            if isinstance(post, dict):
                                reddit_info = _reddit_video_info(post, public, proxy, platform_cookies)
                    if reddit_info is not None:
                        info = reddit_info
                    else:
                        collection = _try_page_collection(platform, url, public, proxy, platform_cookies)
                        if collection is not None:
                            return _strip_internal_fields(collection) if operation == "inspect" else _execute_collection_fetch(collection, platform, request, work, proxy, platform_cookies)
                        if saw_restricted:
                            raise EngineError("PlatformRestricted")
                        raise ydl_exc
                # Fallback to page/gallery parser for photo/slideshow posts unsupported by yt-dlp.
                elif operation in ("inspect", "fetch") and platform in ("xiaohongshu", "douyin", "tiktok", "instagram"):
                    collection = _try_page_collection(platform, url, public, proxy, platform_cookies)
                    if collection is not None:
                        return _strip_internal_fields(collection) if operation == "inspect" else _execute_collection_fetch(collection, platform, request, work, proxy, platform_cookies)
                    raise ydl_exc
                else:
                    raise ydl_exc
            if not isinstance(info, dict) or not info:
                raise EngineError("PlatformUnavailable")
            if info.get("_type") in ("playlist", "multi_video"):
                entries = [e for e in (info.get("entries") or []) if isinstance(e, dict)]
                if not entries:
                    if operation == "inspect" and platform in ("xiaohongshu", "douyin", "tiktok", "instagram", "reddit"):
                        collection = _try_page_collection(platform, url, public, proxy, platform_cookies)
                        if collection is not None:
                            return _strip_internal_fields(collection)
                    raise EngineError("PlatformUnavailable")
                has_entry_attachment = isinstance(attachment, str) and attachment.startswith("entry-") and attachment[6:].isdigit()
                if operation == "inspect" and not has_entry_attachment:
                    # Instagram carousels can mix videos and images; prefer full page collection if available.
                    if platform == "instagram":
                        page_col = _try_page_collection(platform, url, public, proxy, platform_cookies)
                        if page_col is not None and len(page_col["items"]) >= len(entries):
                            return _strip_internal_fields(page_col)
                    return _playlist_entries_to_collection(info, platform, public, audio_only)
                # Inspect or fetch a specific entry from a multi-entry playlist/carousel
                entry_idx = int(attachment[6:]) if has_entry_attachment else 1
                if not (1 <= entry_idx <= len(entries)):
                    raise EngineError("TrackChanged")
                info = entries[entry_idx - 1]
                if info.get("_type") == "url" and info.get("url"):
                    info = ydl.extract_info(info["url"], download=False)
                    if not isinstance(info, dict):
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
                if operation == "inspect" and platform in ("xiaohongshu", "douyin", "tiktok", "instagram", "reddit"):
                    collection = _try_page_collection(platform, url, public, proxy, platform_cookies)
                    if collection is not None:
                        return _strip_internal_fields(collection)
                if info.get("availability") in ("subscriber_only", "needs_auth", "private", "premium_only"):
                    raise EngineError("PlatformLogin")
                if any(fmt.get("has_drm") for fmt in formats_of(info)):
                    raise EngineError("Protected")
                raise EngineError("NoAudio" if audio_only else "NoFormat")
            return fetch_tracks(ydl, info, choices, dict(request, mode="audio" if audio_only else "video"), work, emit, tags=item)
    except Exception as exc:
        raise EngineError(platform_error(exc, platform=platform, has_cookies=bool(platform_cookies))) from None


def _request_timeout(request, default=12):
    raw = request.get("connectTimeout")
    if isinstance(raw, int) and not isinstance(raw, bool):
        return max(1, min(600, raw))
    return default


def _request_retries(request, default=2):
    raw = request.get("retryCount")
    if isinstance(raw, int) and not isinstance(raw, bool):
        return max(0, min(50, raw))
    return default


def execute(request, qjs, work, state=None):
    try:
        proxy = proxy_option(request)
        prefer_ipv4 = bool(request.get("preferIpv4"))
        if request.get("platform") == "x":
            # The X entry point shares its environment across the lookup and CDN requests.
            transfer = transfer_control(request, work, emit) if request.get("op") == "fetch" else None
            with xpost.prefer_ipv4_context(prefer_ipv4):
                return xpost.execute_x(request, work, ydl_module.YoutubeDL, QuietLogger(), emit, transfer, proxy=proxy)
        with xpost.proxy_environment(proxy), xpost.prefer_ipv4_context(prefer_ipv4), open(os.devnull, "w", encoding="utf-8") as sink, redirect_stderr(sink):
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
    timeout_sec = _request_timeout(request, default=12)
    retries = _request_retries(request, default=2)
    prefer_ipv4 = bool(request.get("preferIpv4"))
    opts = {"quiet": True, "no_warnings": True, "logger": QuietLogger(), "cachedir": cache_dir,
            "socket_timeout": timeout_sec, "retries": retries, "extractor_retries": min(retries, 1), "fragment_retries": retries,
            "skip_unavailable_fragments": False, "fixup": "never", "hls_prefer_native": True,
            "js_runtimes": {"quickjs": {"path": qjs}}, "remote_components": set(),
            "extract_flat": "in_playlist", "playlist_items": f"{start}:{start + PAGE_SIZE}",
            "noplaylist": not listing}
    if prefer_ipv4:
        opts["source_address"] = "0.0.0.0"
    if proxy is not None:
        opts["proxy"] = proxy
    if operation == "subtitles":
        opts.update(writesubtitles=True, writeautomaticsub=True, socket_timeout=min(timeout_sec, 8), retries=0)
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
                    _load_cookies_into_jar(ydl.cookiejar, cookies)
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
