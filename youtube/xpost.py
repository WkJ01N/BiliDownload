"""X post lookup using the packaged Twitter extractor's first-party transport."""
import base64
import errno
import hashlib
import io
import ipaddress
import json
import math
import os
import re
import socket
import time
from contextlib import contextmanager, redirect_stderr
from email.utils import parsedate_to_datetime
from http.client import HTTPException, HTTPSConnection
from pathlib import Path
from tempfile import NamedTemporaryFile
from threading import RLock
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qsl, quote, unquote, urlencode, urljoin, urlsplit, urlunsplit
from urllib.request import HTTPSHandler, HTTPRedirectHandler, ProxyHandler, Request, build_opener, getproxies, proxy_bypass


X_ERRORS = frozenset({
    "InvalidLink", "InvalidProxy", "SessionRequired", "SessionExpired", "Forbidden", "Deleted",
    "Unavailable", "Restricted", "Network", "Storage", "TrackChanged", "NoFormat",
})


def transfer_error(error):
    if (error.errno in (errno.ENOSPC, errno.EROFS, getattr(errno, "EDQUOT", -1))
            or getattr(error, "winerror", None) in (39, 112)):
        return "Storage"
    return "Network"


class XError(Exception):
    def __init__(self, code):
        super().__init__(code if type(code) is str and code in X_ERRORS else "Unavailable")


POST_ID = re.compile(r"[1-9][0-9]{0,19}")
PHOTO_TYPES = {"jpg": "image/jpeg", "png": "image/png", "webp": "image/webp"}


def cdn(url, host):
    if host not in ("pbs.twimg.com", "video.twimg.com") or not isinstance(url, str):
        return False
    if re.search(r"[\x00-\x20\x7f\\]", url):
        return False
    try:
        parts = urlsplit(url)
        return parts.scheme == "https" and parts.netloc.lower() in (host, host + ":443") and bool(parts.path)
    except ValueError:
        return False


def x_error(error, signed):
    if isinstance(error, XError):
        code = str(error)
        return code if code in X_ERRORS else "Unavailable"
    cause = getattr(error, "cause", None) or error
    code = getattr(cause, "status", None) or getattr(cause, "code", None)
    if code == 429:
        return "Restricted"
    if code == 401:
        return "SessionExpired" if signed else "SessionRequired"
    if code == 403:
        return "Forbidden" if signed else "SessionRequired"
    if code in (404, 410):
        return "Unavailable"
    message = str(error).lower()
    if any(word in message for word in ("rate limit", "rate-limit", "too many requests")):
        return "Restricted"
    if any(word in message for word in ("authenticat", "log in", "login", "sign in")):
        return "SessionExpired" if signed else "SessionRequired"
    if isinstance(cause, (URLError, OSError)) or code or any(word in message for word in (
            "network", "connection", "timed out", "certificate verify", "unable to download")):
        return "Network"
    return "Unavailable"


def read_tweet(ydl, post_id):
    from yt_dlp.extractor.twitter import TwitterIE
    ie = TwitterIE(ydl)
    data = ie._call_graphql_api(ie._GRAPHQL_ENDPOINT, post_id)
    return (data.get("tweetResult") or {}).get("result") or {}


def load_session(ydl, cookies):
    try:
        ydl.cookiejar.load(io.StringIO(cookies), ignore_expires=False)
    except (ValueError, OSError, AssertionError):
        raise XError("SessionExpired") from None
    for cookie in list(ydl.cookiejar):
        if cookie.domain.lstrip(".").lower() not in ("x.com", "twitter.com"):
            ydl.cookiejar.clear(cookie.domain, cookie.path, cookie.name)
    if not any(cookie.name == "auth_token" for cookie in ydl.cookiejar):
        raise XError("SessionExpired")


def _object(value):
    return value if isinstance(value, dict) else {}


def _rows(value):
    return value if isinstance(value, list) else []


def visible(result, signed):
    result = _object(result)
    if result.get("__typename") == "TweetWithVisibilityResults":
        result = _object(result.get("tweet"))
    if _object(result.get("legacy")):
        return result
    reason = str(result.get("reason") or "").lower()
    notice = str(_object(_object(result.get("tombstone")).get("text")).get("text") or "").lower()
    if reason in ("nsfwloggedout", "nsfwviewerhasnostatedage", "protected") or any(
            word in notice for word in ("protected", "authorized", "authorised", "sign in", "log in")):
        raise XError("Forbidden" if signed else "SessionRequired")
    if "deleted" in reason or "deleted" in notice:
        raise XError("Deleted")
    raise XError("Unavailable")


def photo_source(media):
    url = media.get("media_url_https") or ""
    if not cdn(url, "pbs.twimg.com"):
        return None
    parts = urlsplit(url)
    query = dict(parse_qsl(parts.query))
    path = re.sub(r":(?:small|medium|large|orig)$", "", parts.path)
    extension = (query.get("format") or path.rsplit(".", 1)[-1]).lower()
    if extension == "jpeg":
        extension = "jpg"
    if extension not in PHOTO_TYPES:
        return None
    query["name"] = "orig"
    return "." + extension, urlunsplit(parts._replace(path=path, query=urlencode(query), fragment=""))


def _positive_int(value):
    return value if type(value) is int and 0 < value <= 2**31 - 1 else 0


def video_sources(media):
    video = _object(media.get("video_info"))
    original = _object(media.get("original_info"))
    largest = _object(_object(media.get("sizes")).get("large"))
    rows = [row for row in _rows(video.get("variants")) if isinstance(row, dict) and row.get("content_type") == "video/mp4"
            and cdn(row.get("url"), "video.twimg.com")]
    by_height = {}
    for row in rows:
        path = urlsplit(row["url"]).path
        dimensions = re.search(r"/(\d{1,5})x(\d{1,5})/", path)
        width = int(dimensions[1]) if dimensions else row.get("width")
        height = int(dimensions[2]) if dimensions else row.get("height")
        if not (width and height) and len(rows) == 1:
            width = original.get("width") or largest.get("w")
            height = original.get("height") or largest.get("h")
        short_edge = min(_positive_int(width), _positive_int(height))
        if not short_edge:
            continue
        bitrate = _positive_int(row.get("bitrate")) or _positive_int(row.get("bit_rate"))
        if short_edge in by_height and bitrate <= by_height[short_edge][0]:
            continue
        duration_ms = _positive_int(video.get("duration_millis"))
        size = round(bitrate * duration_ms / 8000) if bitrate and duration_ms else None
        choice = {"height": short_edge, "bytes": size, "format": f"mp4-{width}x{height}-{bitrate}"}
        by_height[short_edge] = bitrate, choice, row["url"]
    return [(variant, source) for _, variant, source in (by_height[h] for h in sorted(by_height))]


def _clean_tweet_text(text, has_media):
    if not isinstance(text, str):
        return ""
    if not has_media:
        return text
    # Strip trailing self-referencing t.co media shortlink appended by legacy full_text.
    return re.sub(r"(?:\s+https://t\.co/[A-Za-z0-9]{4,32})+\s*$", "", text).rstrip()


def _syndication_token(post_id):
    val = (int(post_id) / 1e15) * math.pi
    return re.sub(r"(0+|\.)", "", format(val, ".20f"))[:12] or "1"


def fetch_syndication_tweet(post_id, proxy=None):
    """Public first-party X embed endpoint fallback when unauthenticated GraphQL guest lookup fails."""
    token = _syndication_token(post_id)
    url = f"https://cdn.syndication.twimg.com/tweet-result?id={post_id}&lang=en&token={token}"
    opener = https_opener("cdn.syndication.twimg.com", proxy, HTTPRedirectHandler())
    req = Request(url, headers={
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept": "application/json",
    })
    with opener.open(req, timeout=10) as resp:
        if getattr(resp, "status", 200) != 200:
            raise XError("Unavailable")
        raw = resp.read(2 * 1024 * 1024)
    payload = json.loads(raw.decode("utf-8", errors="replace"))
    if not isinstance(payload, dict) or not payload.get("id_str"):
        raise XError("Unavailable")
    user = _object(payload.get("user"))
    media_rows = []
    for idx, detail in enumerate(_rows(payload.get("mediaDetails")), 1):
        if not isinstance(detail, dict):
            continue
        mtype = detail.get("type")
        if mtype not in ("photo", "video", "animated_gif"):
            continue
        row = {
            "type": mtype,
            "id_str": str(detail.get("id_str") or detail.get("media_key") or idx),
            "media_key": detail.get("media_key"),
            "media_url_https": detail.get("media_url_https") or "",
            "original_info": _object(detail.get("original_info")),
            "sizes": _object(detail.get("sizes")),
            "video_info": _object(detail.get("video_info")),
        }
        media_rows.append(row)
    quoted = _object(payload.get("quoted_tweet"))
    return {
        "__typename": "Tweet",
        "rest_id": str(payload.get("id_str") or post_id),
        "core": {
            "user_results": {
                "result": {
                    "core": {
                        "name": user.get("name") or "",
                        "screen_name": user.get("screen_name") or "",
                    }
                }
            }
        },
        "legacy": {
            "id_str": str(payload.get("id_str") or post_id),
            "full_text": payload.get("text") or "",
            "created_at": payload.get("created_at") or "",
            "quoted_status_id_str": str(quoted.get("id_str") or ""),
            "extended_entities": {"media": media_rows},
        },
    }


def post_info(result, requested, signed):
    root = visible(result, signed)
    if root["legacy"].get("retweeted_status_result"):
        root = visible(_object(root["legacy"]["retweeted_status_result"]).get("result"), signed)
    legacy = root["legacy"]
    post_id = str(root.get("rest_id") or legacy.get("id_str") or requested)
    if not POST_ID.fullmatch(post_id):
        raise XError("Unavailable")
    users = _object(_object(root.get("core")).get("user_results"))
    author = _object(users.get("result"))
    person = {**_object(author.get("legacy")), **_object(author.get("core"))}
    notes = _object(_object(root.get("note_tweet")).get("note_tweet_results"))
    note = _object(notes.get("result"))
    article = _object(_object(root.get("article")).get("article_results"))
    article_res = _object(article.get("result"))
    raw_body = note.get("text") or article_res.get("title") or legacy.get("full_text") or legacy.get("text") or ""
    entities = _object(legacy.get("extended_entities")) or _object(legacy.get("entities"))
    media_rows = _rows(entities.get("media"))
    body = _clean_tweet_text(raw_body, bool(media_rows)) if not note.get("text") else raw_body
    created = legacy.get("created_at") if isinstance(legacy.get("created_at"), str) else ""
    try:
        created = parsedate_to_datetime(created).isoformat()
    except (ValueError, TypeError, OverflowError):
        # Syndication API returns ISO-8601 directly (e.g. 2024-01-01T12:00:00.000Z).
        if not re.fullmatch(r"\d{4}-\d{2}-\d{2}T[0-9:.+-]+Z?", created):
            created = ""
    quote = str(legacy.get("quoted_status_id_str") or "")
    data = {"id": post_id, "author": person.get("name") or "", "handle": person.get("screen_name") or "",
            "text": body, "createdAt": created, "url": "https://x.com/i/status/" + post_id,
            "truncated": bool(not note.get("text") and (legacy.get("truncated") or root.get("note_tweet") or root.get("article"))),
            "items": []}
    if POST_ID.fullmatch(quote):
        data["quotedUrl"] = "https://x.com/i/status/" + quote
    sources = {}
    for index, media in enumerate(media_rows, 1):
        if not isinstance(media, dict) or not isinstance(media.get("type"), str):
            continue
        kind = {"photo": "image", "video": "video", "animated_gif": "gif"}.get(media.get("type"))
        if not kind:
            continue
        key = str(media.get("media_key") or media.get("id_str") or media.get("id") or "")
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,96}", key):
            preview = media.get("media_url_https")
            if not cdn(preview, "pbs.twimg.com"):
                continue
            path = urlsplit(preview).path
            key = hashlib.sha256(path.encode()).hexdigest()[:24]
        item = {"id": key, "index": index, "kind": kind, "variants": [], "extension": ".mp4"}
        available = _object(media.get("ext_media_availability")).get("status") in (None, "Available")
        if kind == "image":
            photo = photo_source(media) if available else None
            if not photo:
                continue
            item["extension"], sources[key] = photo
        else:
            sources[key] = video_sources(media) if available else []
            item["variants"] = [variant for variant, _ in sources[key]]
            video = _object(media.get("video_info"))
            item["audio"] = bool(sources[key]) and kind == "video" and video.get("has_audio", True)
            item["duration"] = _positive_int(video.get("duration_millis")) / 1000
        data["items"].append(item)
    if not data["items"] and not body:
        raise XError("Unavailable")
    return data, sources


class CdnRedirects(HTTPRedirectHandler):
    def __init__(self, host):
        self.host = host

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not cdn(newurl, self.host):
            raise XError("Network")
        # Never copy Cookie, Authorization, Referer or proxy credentials to a new hop.
        return Request(newurl, headers={"Accept-Encoding": "identity"})

    def http_error_302(self, req, fp, code, msg, headers):
        # Close redirects without buffering an unbounded response body. Check Location
        # before urljoin can silently normalize control characters in a malformed URL.
        fp.close()
        location = headers.get("Location", "")
        hops = getattr(req, "_cdn_hops", 0)
        if hops >= 5 or not location or re.search(r"[\x00-\x20\x7f\\]", location):
            raise XError("Network")
        try:
            target = urljoin(req.full_url, location)
        except ValueError:
            raise XError("Network") from None
        redirect = self.redirect_request(req, fp, code, msg, headers, target)
        redirect._cdn_hops = hops + 1
        return self.parent.open(redirect, timeout=req.timeout)

    http_error_301 = http_error_303 = http_error_307 = http_error_308 = http_error_302


PROXY_HOST_LABEL = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
PROXY_KEYS = ("https", "http", "all")
_PROXY_LOCK = RLock()


def _valid_percent_encoding(value):
    index = 0
    while (pos := value.find("%", index)) != -1:
        if pos + 2 >= len(value) or not all(c in "0123456789abcdefABCDEF" for c in value[pos + 1:pos + 3]):
            return False
        index = pos + 3
    return True


def normalize_proxy(value):
    """Shared with bridge.py. None selects the system, an empty string forces direct access."""
    if value is None or value == "":
        return value
    if not isinstance(value, str) or len(value) > 512 or any(
            not 32 < ord(char) < 127 or char in "?#\\" for char in value):
        raise XError("InvalidProxy")
    try:
        uri = urlsplit(value)
        host = uri.hostname
        if uri.scheme not in ("http", "socks5", "socks5h") or not host or uri.path not in ("", "/"):
            raise ValueError
        host_port = uri.netloc.rsplit("@", 1)[-1]
        if "%" in host_port or "@" in host_port:
            raise ValueError
        userinfo = ""
        if "@" in uri.netloc:
            raw_info = uri.netloc.rsplit("@", 1)[0]
            if not raw_info or "@" in raw_info:
                raise ValueError
            raw_user, sep, raw_pass = raw_info.partition(":")
            if not raw_user or not _valid_percent_encoding(raw_user) or not _valid_percent_encoding(raw_pass):
                raise ValueError
            user = unquote(raw_user)
            password = unquote(raw_pass)
            if not user or any(ord(c) < 32 or ord(c) == 127 for c in user + password):
                raise ValueError
            userinfo = quote(user, safe="") + (":" + quote(password, safe="") if sep and password else "") + "@"
        if host_port.startswith("["):
            ipaddress.IPv6Address(host)
            if not re.fullmatch(r"\[[^\]]+\](?::[0-9]+)?", host_port):
                raise ValueError
        elif len(host) > 253 or not all(PROXY_HOST_LABEL.fullmatch(label) for label in host.removesuffix(".").split(".")):
            raise ValueError
        elif re.fullmatch(r"[0-9.]+", host):
            ipaddress.IPv4Address(host)
        if host_port.endswith(":") or uri.port == 0:
            raise ValueError
    except ValueError:
        raise XError("InvalidProxy") from None
    port = uri.port or (80 if uri.scheme == "http" else 1080)
    endpoint = f"[{host}]" if ":" in host else host
    scheme = "http" if uri.scheme == "http" else "socks5h"
    return f"{scheme}://{userinfo}{endpoint}:{port}"


@contextmanager
def proxy_environment(proxy):
    """Keep yt-dlp, urllib and child processes on the same route for one worker request."""
    with _PROXY_LOCK:
        if proxy is None:
            system = getproxies()
            routes = {key: normalize_proxy(system[key]) for key in PROXY_KEYS if system.get(key)}
            if not routes:
                yield
                return
            routes.setdefault("https", routes.get("http") or routes.get("all"))
            routes.setdefault("http", routes.get("all"))
            bypass = system.get("no")
        else:
            proxy = normalize_proxy(proxy)
            routes = dict.fromkeys(PROXY_KEYS, proxy)
            # A nonempty bypass list prevents urllib from falling back to the Windows registry.
            bypass = "localhost.invalid" if proxy else "*"
        keys = {key + "_proxy" for key in (*PROXY_KEYS, "no")}
        previous = {key: value for key, value in os.environ.items() if key.lower() in keys}
        try:
            for key in previous:
                del os.environ[key]
            for name, value in {**routes, "no": bypass}.items():
                if value:
                    os.environ[name + "_proxy"] = os.environ[name.upper() + "_PROXY"] = value
            yield
        finally:
            for key in list(os.environ):
                if key.lower() in keys:
                    del os.environ[key]
            os.environ.update(previous)


class CdnProxy(HTTPSHandler):
    def __init__(self, proxy):
        super().__init__()
        self.proxy = normalize_proxy(proxy)
        if not self.proxy:
            raise XError("InvalidProxy")

    def https_open(self, request):
        endpoint = urlsplit(self.proxy)
        if endpoint.scheme == "http":
            host = f"[{endpoint.hostname}]" if ":" in (endpoint.hostname or "") else endpoint.hostname
            host_port = f"{host}:{endpoint.port}"
            request.set_proxy(host_port, "http")
            if endpoint.username is not None:
                user = unquote(endpoint.username)
                password = unquote(endpoint.password or "")
                token = base64.b64encode(f"{user}:{password}".encode("utf-8")).decode("ascii")
                request.add_unredirected_header("Proxy-Authorization", f"Basic {token}")
            return super().https_open(request)
        from yt_dlp.networking._urllib import make_socks_conn_class
        connection = make_socks_conn_class(HTTPSConnection, self.proxy)
        return self.do_open(connection, request, context=self._context)


@contextmanager
def prefer_ipv4_context(enabled):
    if not enabled:
        yield
        return
    original = socket.getaddrinfo
    def ipv4_first(host, port, family=0, type=0, proto=0, flags=0):
        infos = original(host, port, family, type, proto, flags)
        if family == 0:
            infos.sort(key=lambda item: 0 if item[0] == socket.AF_INET else 1)
        return infos
    with _PROXY_LOCK:
        socket.getaddrinfo = ipv4_first
        try:
            yield
        finally:
            socket.getaddrinfo = original


def cdn_opener(host, proxy):
    return https_opener(host, proxy, CdnRedirects(host))


def https_opener(host, proxy, redirects):
    if proxy is None:
        system = getproxies()
        proxy = normalize_proxy(next((system[key] for key in PROXY_KEYS if system.get(key)), ""))
        if proxy_bypass(host):
            proxy = ""
    if proxy == "":
        return build_opener(redirects, ProxyHandler({}))
    return build_opener(redirects, ProxyHandler({}), CdnProxy(proxy))


class _ShortResponse(Exception):
    pass


def _copy_attachment(response, output, url, host, extension, report, transfer):
    final_url = response.geturl() if hasattr(response, "geturl") else getattr(response, "url", url)
    if not cdn(final_url, host) or getattr(response, "status", 200) != 200:
        raise XError("Network")
    headers = response.headers
    mime = PHOTO_TYPES.get(extension[1:], "video/mp4")
    if headers.get_content_type() not in (mime, "application/octet-stream"):
        raise XError("Network")
    # A full GET must have one unambiguous size for the original media, not a range.
    lengths = headers.get_all("Content-Length", [])
    if ("Content-Range" in headers or "Transfer-Encoding" in headers or
            headers.get("Content-Encoding", "identity").lower() != "identity" or
            len(lengths) != 1 or not re.fullmatch(r"[0-9]+", lengths[0].strip())):
        raise XError("Network")
    length = int(lengths[0])
    if length == 0:
        raise _ShortResponse()
    if transfer:
        transfer.remaining = length
        transfer.flush(force=True)
    size = 0
    last = 0
    prefix = b""
    while block := response.read(transfer.read_size(64 * 1024) if transfer else 256 * 1024):
        if size + len(block) > length:
            raise XError("Network")
        if size < 12:
            prefix += block[:12 - size]
            if len(prefix) == min(12, length) and not media_signature(prefix, extension):
                raise XError("Network")
        if transfer:
            transfer.consume(len(block))
        if output.write(block) != len(block):
            raise XError("Network")
        size += len(block)
        if size < length and time.monotonic() - last >= .5:
            report(progress=size / length)
            last = time.monotonic()
    if size != length:
        raise _ShortResponse()
    return size


def _fetch_attachment(opener, url, host, extension, work, report, transfer):
    for attempt in range(3):
        if attempt:
            time.sleep(.25 * attempt)
        part = None
        try:
            # Each attempt owns its staging file, even if an older process is still exiting.
            with NamedTemporaryFile(dir=work, prefix="x.track.", suffix=".part", delete=False) as output:
                part = Path(output.name)
                request = Request(url, headers={"Accept-Encoding": "identity"})
                with opener.open(request, timeout=15) as response:
                    size = _copy_attachment(response, output, url, host, extension, report, transfer)
            if part.stat().st_size != size:
                raise XError("Network")
            part.replace(work / "x.track")
            return size
        except HTTPError as error:
            error.close()
            if error.code == 429:
                raise XError("Restricted") from None
            if error.code not in (408, 500, 502, 503, 504):
                raise XError("Network") from None
        except (_ShortResponse, HTTPException, URLError, ConnectionError, TimeoutError):
            pass
        finally:
            if part is not None:
                part.unlink(missing_ok=True)
    raise XError("Network")


def download(url, extension, work, report, transfer=None, proxy=None):
    host = "video.twimg.com" if extension == ".mp4" else "pbs.twimg.com"
    if not cdn(url, host):
        raise XError("Network")
    try:
        with open(os.devnull, "w", encoding="utf-8") as sink, redirect_stderr(sink):
            opener = cdn_opener(host, proxy)
            size = _fetch_attachment(opener, url, host, extension, work, report, transfer)
        if transfer:
            transfer.flush(force=True)
        report(progress=1.0)
        return {"extension": extension, "bytes": size}
    except XError as error:
        code = x_error(error, False)
    except OSError as error:
        code = transfer_error(error)
    except Exception:
        code = "Network"
    raise XError(code) from None


def media_signature(block, extension):
    if extension == ".mp4":
        return block[4:8] == b"ftyp"
    if extension == ".jpg":
        return block.startswith(b"\xff\xd8\xff")
    if extension == ".png":
        return block.startswith(b"\x89PNG\r\n\x1a\n")
    return extension == ".webp" and block.startswith(b"RIFF") and block[8:12] == b"WEBP"


def execute_x(request, work, client_factory, logger, report, transfer=None, proxy=None):
    try:
        proxy = normalize_proxy(request.get("proxy") if proxy is None else proxy)
        with proxy_environment(proxy), open(os.devnull, "w", encoding="utf-8") as sink, redirect_stderr(sink):
            return _execute_x(request, work, client_factory, logger, report, transfer, proxy)
    except (Exception, SystemExit) as error:
        kind = x_error(error, False)
    raise XError(kind) from None


def _execute_x(request, work, client_factory, logger, report, transfer, proxy):
    op, post_id = request.get("op"), request.get("id")
    if op not in ("inspect", "fetch") or not isinstance(post_id, str) or not POST_ID.fullmatch(post_id):
        raise XError("InvalidLink")
    cookies = request.get("cookies")
    options = {"quiet": True, "no_warnings": True, "logger": logger, "cachedir": False,
               "socket_timeout": 12, "extractor_retries": 0}
    if proxy is not None:
        options["proxy"] = proxy
    for signed in ([False, True] if cookies else [False]):
        try:
            with client_factory(options) as ydl:
                if signed:
                    load_session(ydl, cookies)
                raw_tweet = read_tweet(ydl, post_id)
                data, sources = post_info(raw_tweet, post_id, signed)
            break
        except Exception as error:
            kind = x_error(error, signed)
            if kind in ("SessionRequired", "Unavailable") and cookies and not signed:
                continue
            # Only fall back to public syndication when guest GraphQL failed due to transport/rate-limit
            # rather than an explicit TweetUnavailable tombstone (Protected / Deleted).
            if not signed and not cookies and not isinstance(error, XError) and kind in ("Unavailable", "Restricted", "SessionRequired"):
                try:
                    syn_tweet = fetch_syndication_tweet(post_id, proxy)
                    data, sources = post_info(syn_tweet, post_id, False)
                    break
                except Exception:
                    pass
            raise XError(kind) from None
    if op == "inspect":
        return data
    item = next((i for i in data["items"] if i["id"] == request.get("attachment")), None)
    if not item:
        raise XError("TrackChanged")
    source = sources[item["id"]]
    if item["kind"] != "image":
        requested_format = request.get("format")
        cap = request.get("height") or (None if requested_format else 1080)
        options = source if item["kind"] == "gif" or cap is None else [
            (variant, url) for variant, url in source if variant["height"] <= cap
        ]
        if not options:
            raise XError("NoFormat")
        if requested_format:
            source = next((url for v, url in options if v["format"] == requested_format), None)
            if not source:
                raise XError("TrackChanged")
        else:
            source = options[-1][1]
    return download(source, item["extension"], Path(work), report, transfer, proxy)
