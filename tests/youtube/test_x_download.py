import io
import sys
import tempfile
import unittest
from email.message import Message
from http.client import IncompleteRead
from pathlib import Path
from unittest.mock import patch
from urllib.request import HTTPHandler, HTTPSHandler
from urllib.response import addinfourl

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "youtube"))
import xpost


SOURCE = "https://pbs.twimg.com/media/test.jpg?sig=FAKE_SIGNATURE"
JPEG = b"\xff\xd8\xff" + bytes(range(60))


def response(payload=JPEG, *, code=200, url=SOURCE, length="auto", location=None):
    headers = Message()
    headers["Content-Type"] = "image/jpeg"
    if length is not None:
        headers["Content-Length"] = str(len(payload) if length == "auto" else length)
    if location is not None:
        headers["Location"] = location
    reply = addinfourl(io.BytesIO(payload), headers, url, code)
    reply.msg = "test response"
    return reply


class XAttachmentDownloadTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.work = Path(folder.name)
        self.track = self.work / "x.track"
        self.track.write_bytes(b"previous")
        self.progress = []
        self.http = self.enterContext(patch.object(HTTPHandler, "http_open", side_effect=AssertionError))
        self.https = self.enterContext(patch.object(HTTPSHandler, "https_open"))
        self.enterContext(patch.object(xpost.time, "sleep"))

    def download(self, url=SOURCE):
        return xpost.download(url, ".jpg", self.work, lambda **event: self.progress.append(event), proxy="")

    def expect_failure(self, error="Network"):
        with self.assertRaisesRegex(xpost.XError, f"^{error}$"):
            self.download()
        self.assertEqual(self.track.read_bytes(), b"previous")
        self.assertEqual(list(self.work.glob("*.part")), [])
        self.assertNotIn({"progress": 1.0}, self.progress)
        self.http.assert_not_called()

    def test_restarts_after_short_response_and_early_disconnect(self):
        self.https.side_effect = [
            response(JPEG[:-2], length=len(JPEG)),
            IncompleteRead(JPEG[:3]),
            response(),
        ]
        self.assertEqual(self.download(), {"bytes": len(JPEG), "extension": ".jpg"})
        self.assertEqual(self.track.read_bytes(), JPEG)
        self.assertEqual(list(self.work.glob("*.part")), [])
        self.assertEqual(self.https.call_count, 3)
        self.assertEqual(self.progress.count({"progress": 1.0}), 1)

    def test_empty_or_truncated_responses_never_replace_previous_track(self):
        for body, length in ((b"", 0), (b"", len(JPEG)), (JPEG[:-1], len(JPEG))):
            with self.subTest(length=length, received=len(body)):
                self.https.reset_mock()
                self.https.side_effect = lambda request: response(body, length=length)
                self.expect_failure()
                self.assertEqual(self.https.call_count, 3)

    def test_rejects_ambiguous_lengths_partial_responses_and_wrong_final_hosts(self):
        duplicate = response()
        duplicate.headers["Content-Length"] = str(len(JPEG))
        partial = response()
        partial.headers["Content-Range"] = f"bytes 0-{len(JPEG) - 1}/1337"
        for reply in (duplicate, partial, response(code=206), response(length=1), response(length=None),
                      response(length="-1"), response(length="1_0"), response(url="https://example.com/test.jpg")):
            with self.subTest(headers=str(reply.headers), code=reply.code):
                self.https.reset_mock()
                self.https.side_effect = [reply]
                self.expect_failure()
                self.assertEqual(self.https.call_count, 1)

    def test_staging_file_size_checked_before_publish(self):
        original_stat = Path.stat

        def truncate(part, *args, **kwargs):
            if part.suffix == ".part":
                part.write_bytes(JPEG[:3])
            return original_stat(part, *args, **kwargs)

        self.https.side_effect = [response()]
        with patch.object(Path, "stat", truncate):
            self.expect_failure()

    def test_redirects_checked_at_every_hop_before_open(self):
        for malicious in ("http://pbs.twimg.com/unsafe", "//other.example/a.jpg", "file:///private",
                          "https://pbs.twimg.com@other.example/p", "https://pbs.twimg.com:99/p",
                          "https://video.twimg.com/p", "https://pbs.twimg.com.evil.test/p",
                          "https://pb\ts.twimg.com/p"):
            with self.subTest(location=malicious):
                self.https.reset_mock()
                self.https.side_effect = [response(code=302, location="/valid"), response(code=307, location=malicious)]
                self.expect_failure()
                self.assertEqual(self.https.call_count, 2)
                self.assertEqual(self.https.call_args.args[0].full_url, "https://pbs.twimg.com/valid")

    def test_redirect_rebuilds_request_without_sensitive_headers(self):
        def server(request):
            if request.full_url == SOURCE:
                request.add_header("Cookie", "auth_token=FAKE_COOKIE")
                request.add_header("Authorization", "Bearer FAKE_AUTH")
                request.add_header("Referer", SOURCE)
                request.add_unredirected_header("Proxy-Authorization", "FAKE_PROXY_AUTH")
                return response(code=308, location="https://pbs.twimg.com:443/safe")
            return response(url=request.full_url)

        self.https.side_effect = server
        self.download()
        self.assertEqual(self.https.call_count, 2)
        redirected = self.https.call_args.args[0]
        self.assertEqual(redirected.full_url, "https://pbs.twimg.com:443/safe")
        self.assertNotIn("FAKE_", str(redirected.header_items()))

    def test_redirect_loop_is_bounded_and_never_retried(self):
        self.https.side_effect = lambda request: response(code=303, location="/loop")
        self.expect_failure()
        self.assertEqual(self.https.call_count, 6)

    def test_rate_limit_is_reported_without_retries(self):
        self.https.side_effect = [response(code=429)]
        self.expect_failure("Restricted")
        self.assertEqual(self.https.call_count, 1)
