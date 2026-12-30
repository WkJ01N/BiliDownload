import errno
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import MagicMock, patch
from urllib.request import getproxies

SCRIPTS = Path(__file__).resolve().parents[2] / "youtube"
sys.path.insert(0, str(SCRIPTS))
import bridge
import xpost


VIDEO = "jNQXAC9IVRw"
PRIVATE = ("Cookie: auth_token=COOKIE_CANARY; Authorization: Bearer AUTH_CANARY "
           "https://video.twimg.com/private?sig=SIGNED_CANARY&expires=123 "
           r"C:\Users\PATH_CANARY\session.dat /home/POSIX_CANARY/session")
TITLE = "测试 🎶 – Звук"


class ErrorBoundaryTests(unittest.TestCase):
    def test_only_classified_codes_can_cross_the_protocol(self):
        for error in (bridge.EngineError(PRIVATE), xpost.XError(PRIVATE)):
            self.assertNotIn("CANARY", repr(error))
            self.assertNotIn("CANARY", str(error))
        self.assertEqual(bridge.platform_error(bridge.EngineError(PRIVATE)), "Engine")
        self.assertEqual(xpost.x_error(xpost.XError(PRIVATE), True), "Unavailable")
        output = io.StringIO()
        with redirect_stdout(output):
            bridge.emit(error=PRIVATE, details=PRIVATE)
        self.assertEqual(json.loads(output.getvalue()), {"error": "Engine"})

    def test_failed_lookups_do_not_return_or_print_private_data(self):
        def fail(*args, **kwargs):
            print(PRIVATE, file=sys.stderr)
            raise RuntimeError("network " + PRIVATE)

        for request in (dict(op="inspect", id=VIDEO), dict(op="inspect", platform="x", id="123"),
                        dict(op="inspect", platform="soundcloud", url="https://soundcloud.com/artist/track")):
            module = MagicMock()
            module.YoutubeDL.return_value.__enter__.return_value.extract_info.side_effect = fail
            errors = io.StringIO()
            with self.subTest(request=request), patch.object(bridge, "ydl_module", module, create=True), \
                    patch.object(xpost, "read_tweet", side_effect=fail), redirect_stderr(errors):
                with self.assertRaises(bridge.EngineError) as caught:
                    bridge.execute(dict(request, proxy="", cookies=PRIVATE), PRIVATE, Path.cwd())
                self.assertEqual(str(caught.exception), "Network")
                self.assertIsNone(caught.exception.__context__)
                self.assertEqual(errors.getvalue(), "")

    def test_direct_x_request_scrubs_unexpected_errors(self):
        factory = MagicMock()
        factory.side_effect = OSError(PRIVATE)
        with self.assertRaisesRegex(xpost.XError, "^Network$") as caught:
            xpost.execute_x(dict(op="inspect", id="123", proxy=""), Path.cwd(), factory, None, None)
        self.assertIsNone(caught.exception.__context__)

    def test_full_disk_discards_uncommitted_marker_and_reports_only_storage(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            fmt = dict(url="https://cdn.invalid/file", format_id="18", protocol="https")
            choices = [({"height": 360, "format": "18"}, [fmt])]
            with patch.object(Path, "replace", side_effect=OSError(errno.ENOSPC, PRIVATE)):
                with self.assertRaisesRegex(bridge.EngineError, "^Storage$") as failure:
                    bridge.fetch_tracks(None, {"id": VIDEO}, choices, {"height": 360}, work, None)
            self.assertIsNone(failure.exception.__context__)
            self.assertEqual(list(work.iterdir()), [])
            with patch.object(xpost, "cdn_opener", side_effect=OSError(errno.ENOSPC, PRIVATE)):
                with self.assertRaisesRegex(xpost.XError, "^Storage$") as failure:
                    xpost.download("https://pbs.twimg.com/img.jpg", ".jpg", work, None)
            self.assertIsNone(failure.exception.__context__)

    def test_file_and_cdn_errors_never_expose_a_local_path_or_signature(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            fmt = dict(url="https://cdn.invalid/file?sig=SIGNED_CANARY", format_id="18", protocol="https")
            choices = [({"height": 360, "format": "18"}, [fmt])]
            with patch.object(Path, "replace", side_effect=OSError(PRIVATE)):
                with self.assertRaisesRegex(bridge.EngineError, "^Network$") as failure:
                    bridge.fetch_tracks(None, {"id": VIDEO}, choices, {"height": 360}, work, None)
                self.assertNotIn(temp, repr(failure.exception))
            errors = io.StringIO()

            def fail(*args, **kwargs):
                print(PRIVATE, file=sys.stderr)
                raise OSError(PRIVATE)

            with patch.object(xpost, "cdn_opener", side_effect=fail), redirect_stderr(errors):
                with self.assertRaisesRegex(xpost.XError, "^Network$") as failure:
                    xpost.download("https://pbs.twimg.com/img.jpg?sig=SIGNED_CANARY", ".jpg", work, None)
                self.assertIsNone(failure.exception.__context__)
                self.assertEqual(errors.getvalue(), "")


class ProcessTests(unittest.TestCase):
    # Exercise the actual JSON-lines entry point without network access or an installed yt-dlp.
    EXTRACTOR = r'''
import os
import sys

secret = os.environ["FAKE_SECRET"]
print(secret, file=sys.stderr)
print(secret)
os.write(2, secret.encode("utf-8"))

class YoutubeDL:
    def __init__(self, options):
        self.options = options

    def __enter__(self):
        return self

    def __exit__(self, *args):
        pass

    def extract_info(self, url, download):
        assert sys.stdout.encoding.lower() == sys.stderr.encoding.lower() == "utf-8"
        print(os.environ["FAKE_TITLE"], file=sys.stderr)
        print(secret, file=sys.__stderr__)
        os.write(1, secret.encode("utf-8"))
        self.options["logger"].error(secret)
        if url.endswith("AAAAAAAAAAA"):
            raise RuntimeError("network " + secret)
        if url.endswith("BBBBBBBBBBB"):
            raise SystemExit(secret)
        return dict(id="jNQXAC9IVRw", title=os.environ["FAKE_TITLE"], formats=[
            dict(format_id="18", ext="mp4", protocol="https", url="https://media.invalid/?sig=SIGNED_CANARY",
                 acodec="mp4a", vcodec="avc1", width=640, height=360, filesize=12)])
'''

    def run_bridge(self, requests, worker=False, import_failure=False):
        with tempfile.TemporaryDirectory() as temp:
            source = self.EXTRACTOR if not import_failure else "import os\nraise RuntimeError(os.environ['FAKE_SECRET'])"
            Path(temp, "yt_dlp.py").write_text(source, encoding="utf-8")
            args = [sys.executable, "-B", "-X", "utf8=0", str(SCRIPTS / "bridge.py"), temp, "qjs"]
            if worker:
                args.append("--worker")
            payload = "".join(json.dumps(req, ensure_ascii=False) + "\n" for req in requests)
            env = dict(os.environ, PYTHONIOENCODING="gbk:strict", BILIDOWNLOAD_TEST_DIAGNOSTICS="1",
                       FAKE_SECRET=PRIVATE, FAKE_TITLE=TITLE)
            completed = subprocess.run(args, input=payload.encode("utf-8"), capture_output=True,
                                       env=env, cwd=temp, timeout=15, check=True)
            self.assertEqual(completed.stderr, b"")
            self.assertNotIn(b"CANARY", completed.stdout)
            self.assertNotIn(temp.encode("utf-8"), completed.stdout)
            return [json.loads(line) for line in completed.stdout.decode("utf-8").splitlines()]

    def test_single_request_and_import_failure_suppress_diagnostics(self):
        request = dict(op="inspect", id="AAAAAAAAAAA", proxy="", cookies=PRIVATE)
        self.assertEqual(self.run_bridge([request]), [{"error": "Network"}])
        self.assertEqual(self.run_bridge([request], import_failure=True), [{"error": "Engine"}])
        success, = self.run_bridge([dict(request, id=VIDEO)])
        self.assertEqual(success["result"]["title"], TITLE)

    def test_worker_survives_errors_and_returns_unicode_titles_under_gbk(self):
        requests = [dict(op="inspect", id=value, proxy="", cookies=PRIVATE)
                    for value in ("AAAAAAAAAAA", "BBBBBBBBBBB", VIDEO)]
        requests.insert(0, dict(op="inspect", id=VIDEO, start=PRIVATE, proxy=""))
        rows = self.run_bridge(requests + [{"op": "shutdown"}], worker=True)
        self.assertEqual(rows[:-1], [{"ready": True}, {"error": "Engine"}, {"error": "Network"}, {"error": "Engine"}])
        self.assertEqual(rows[-1]["result"]["title"], TITLE)


class ProxyTests(unittest.TestCase):
    def test_empty_proxy_ignores_inherited_settings_and_restores_after_failure(self):
        values = dict(HTTPS_PROXY="http://user:COOKIE_CANARY@bad.example", http_proxy="http://system:8888",
                      ALL_PROXY="socks5://localhost:1080", NO_PROXY="youtube.com")
        with patch.dict(os.environ, values, clear=True):
            before = dict(os.environ)

            def inspect(*args):
                self.assertEqual(args[-1], "")
                self.assertEqual(getproxies(), {"no": "*"})
                raise RuntimeError(PRIVATE)

            with patch.object(bridge, "execute_request", side_effect=inspect):
                with self.assertRaisesRegex(bridge.EngineError, "^Engine$"):
                    bridge.execute(dict(proxy=""), "", Path.cwd())
            self.assertEqual(dict(os.environ), before)

    def test_explicit_proxy_overrides_all_environment_routes(self):
        with patch.dict(os.environ, {"no_proxy": "*", "ALL_PROXY": "http://old:8888"}, clear=True):
            before = dict(os.environ)
            for option, address in [("SOCKS5://[::1]", "socks5h://[::1]:1080"),
                                    ("http://localhost", "http://localhost:80")]:
                with self.subTest(option=option), patch.object(bridge, "execute_request", side_effect=lambda *_: getproxies()):
                    routes = bridge.execute(dict(proxy=option), "", Path.cwd())
                    self.assertEqual({routes[key] for key in ("http", "https", "all")}, {address})
                    self.assertNotEqual(routes.get("no"), "*")
                self.assertEqual(dict(os.environ), before)

    def test_inherited_route_matches_x_and_yt_dlp_and_honors_bypass(self):
        for key in ("HTTP_PROXY", "ALL_PROXY", "https_proxy"):
            with self.subTest(key=key), patch.dict(os.environ, {key: "socks5://localhost:1081"}, clear=True):
                with xpost.proxy_environment(None):
                    self.assertEqual(getproxies()["https"], "socks5h://localhost:1081")
                    opener = xpost.cdn_opener("pbs.twimg.com", None)
                    handler, = [h for h in opener.handlers if isinstance(h, xpost.CdnProxy)]
                    self.assertEqual(handler.proxy, "socks5h://localhost:1081")
                    os.environ["no_proxy"] = "pbs.twimg.com"
                    direct = xpost.cdn_opener("pbs.twimg.com", None)
                    self.assertFalse(any(isinstance(h, xpost.CdnProxy) for h in direct.handlers))

    def test_rejects_invalid_explicit_and_inherited_routes_before_extraction(self):
        for value in ("http://:COOKIE_CANARY@host", "http://bad@COOKIE_CANARY@host", "http://300.2.3.4", "socks4://localhost",
                      "http://localhost:/", "http://localhost:99999", "http://host/path", "http://host#fragment"):
            with self.subTest(value=value), patch.object(bridge, "execute_request") as execute:
                with self.assertRaisesRegex(bridge.EngineError, "^InvalidProxy$"):
                    bridge.execute({"proxy": value}, "", Path.cwd())
                with patch.dict(os.environ, {"HTTPS_PROXY": value}, clear=True):
                    with self.assertRaisesRegex(bridge.EngineError, "^InvalidProxy$"):
                        bridge.execute({}, "", Path.cwd())
                execute.assert_not_called()
                with self.assertRaisesRegex(xpost.XError, "^InvalidProxy$"):
                    xpost.cdn_opener("pbs.twimg.com", value)
                client = MagicMock()
                with self.assertRaisesRegex(xpost.XError, "^InvalidProxy$"):
                    xpost.execute_x(dict(op="inspect", id="123", proxy=value), Path.cwd(), client, None, None)
                client.assert_not_called()
