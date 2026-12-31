import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch
from urllib.request import proxy_bypass

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "youtube"))
import bridge

def track(fmt, vcodec, acodec, size, **extra):
    base = dict(format_id=fmt, ext="mp4", url="https://media.example/v?lmt=123&clen=200",
                protocol="https", vcodec=vcodec, acodec=acodec, filesize=size, height=1080, width=1920)
    return dict(base, **extra)

class EngineTests(unittest.TestCase):
    def setUp(self):
        self.video = track("137", "avc1.2", "none", 200)
        self.audio = track("140", "none", "mp4a.40.2", 20)
        self.info = dict(id="jNQXAC9IVRw", title="Example", formats=[self.video, self.audio], duration=12)

    def test_sizes_and_format_filter(self):
        self.info["formats"].extend([dict(self.video, format_id="bad", has_drm=True, fps=100), dict(self.video, vcodec="av01")])
        self.assertEqual(bridge.compatible(self.info)[0][0], {"height":1080,"bytes":220,"format":"137+140"})
        del self.audio["filesize"]
        self.assertIsNone(bridge.compatible(self.info)[0][0]["bytes"])
        self.audio["tbr"] = 10
        self.assertEqual(bridge.compatible(self.info)[0][0]["bytes"], 15200)

    def test_shorts_and_missing_audio(self):
        self.info["formats"] = [dict(self.video, width=720, height=1280)]
        self.assertEqual(bridge.compatible(self.info), [])
        self.info["formats"][0]["acodec"] = "mp4a.40.2"
        self.assertEqual(bridge.compatible(self.info)[0][0]["height"], 720)

    def test_playlist_pages_preserve_positions(self):
        rows = [dict(self.info, playlist_index=i) for i in range(41, 82)]
        rows[2] = None
        page = bridge.playlist_page({"entries":rows}, 41)
        self.assertEqual(page["next"], 81)
        self.assertEqual([i["index"] for i in page["items"]][:4], [41,42,44,45])
        self.assertEqual(bridge.playlist_page({"entries":rows[-1:]},81)["next"], 0)

    def call(self, side_effect, cookies="session"):
        module = MagicMock()
        client = module.YoutubeDL.return_value.__enter__.return_value
        client.extract_info.side_effect = side_effect
        with patch.object(bridge, "ydl_module", module, create=True):
            result = bridge.execute({"op":"inspect","id":"jNQXAC9IVRw","cookies":cookies}, "qjs", Path.cwd())
        return result, client

    def test_public_stays_anonymous(self):
        _, client = self.call([self.info])
        client.cookiejar.load.assert_not_called()

    def test_proxy_option_reaches_youtube_client(self):
        for value, expected in [(None, None), ("", ""), ("HTTP://localhost/", "http://localhost:80"),
                                ("http://user:secret@localhost:8080", "http://user:secret@localhost:8080"),
                                ("socks5://user:pass@127.0.0.1:1080", "socks5h://user:pass@127.0.0.1:1080"),
                                ("socks5://[::1]:1081", "socks5h://[::1]:1081"),
                                ("socks5h://[::1]:1081", "socks5h://[::1]:1081")]:
            with self.subTest(value=value):
                module = MagicMock()
                module.YoutubeDL.return_value.__enter__.return_value.extract_info.return_value = self.info
                request = dict(op="inspect", id=self.info["id"], preferIpv4=True, connectTimeout=25, retryCount=4)
                if value is not None:
                    request["proxy"] = value
                with patch.object(bridge, "ydl_module", module, create=True):
                    bridge.execute(request, "", Path.cwd())
                options = module.YoutubeDL.call_args.args[0]
                self.assertEqual(options["source_address"], "0.0.0.0")
                self.assertEqual(options["socket_timeout"], 25)
                self.assertEqual(options["retries"], 4)
                if value is None:
                    self.assertNotIn("proxy", options)
                else:
                    self.assertEqual(options["proxy"], expected)

    def test_proxy_rejects_malformed_addresses(self):
        invalid = ["http://:secret@localhost:80", "http://a@b@localhost:80", "http://localhost/%40secret",
                   "http://localhost:", "socks5://localhost:65536", "http://localhost:0", "https://localhost",
                   "http://localhost?", " http://localhost", "http://localhost\n:80", "http://[::1]extra:80", [], 1, False]
        for value in invalid:
            with self.subTest(value=value), self.assertRaisesRegex(bridge.EngineError, "^InvalidProxy$"):
                bridge.execute(dict(op="inspect", id=self.info["id"], proxy=value), "", Path.cwd())

    def test_explicit_http_proxy_overrides_and_restores_system_bypass(self):
        request = dict(op="inspect", id=self.info["id"], proxy="http://localhost:8080")
        with patch.dict(os.environ, {"no_proxy": "www.youtube.com"}):
            self.assertTrue(proxy_bypass("www.youtube.com"))
            with patch.object(bridge, "execute_request") as execute_request:
                def inspect_proxy(*args):
                    self.assertFalse(proxy_bypass("www.youtube.com"))
                    raise bridge.EngineError("Network")
                execute_request.side_effect = inspect_proxy
                with self.assertRaisesRegex(bridge.EngineError, "^Network$"):
                    bridge.execute(request, "", Path.cwd())
            self.assertTrue(proxy_bypass("www.youtube.com"))

    def test_caption_order_prefers_chinese_english_then_original(self):
        def caption(language):
            return [{"ext": "json3", "url": f"https://www.youtube.com/api/timedtext?lang=ja&tlang={language}"}]

        native = [{"ext": "json3", "url": "https://www.youtube.com/api/timedtext?lang=ja"}]
        info = dict(automatic_captions={"fr": caption("fr"), "ja-orig": native,
                                       "en-US": caption("en-US"), "zh-Hans": caption("zh-Hans")})
        self.assertEqual(bridge.subtitle_candidates(info), caption("zh-Hans") + caption("en-US") + native)

    def test_transfer_paces_bytes_and_picks_up_a_live_limit_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            control_file = work / bridge.RATE_CONTROL_FILE
            clock = 0.0
            reports = []
            def sleep(seconds):
                nonlocal clock
                clock += seconds
            limiter = bridge.TransferControl(work, 1, lambda **row: reports.append(row), lambda: clock, sleep)
            limiter.remaining = 2048
            limiter.consume(1024)
            self.assertGreaterEqual(clock, 1)
            self.assertLess(clock, 1.1)
            control_file.write_text("0", encoding="ascii")
            clock += .11
            released_at = clock
            limiter.consume(1024)
            limiter.flush(force=True)
        self.assertEqual(clock, released_at)
        self.assertEqual(sum(event["transferBytes"] for event in reports), 2048)
        self.assertEqual(reports[-1]["remainingBytes"], 0)

    def test_attached_transfer_counts_new_bytes_across_restarts_and_fragments(self):
        class Downloader:
            def best_block_size(self, elapsed, size): return size * 2
            def _prepare_frag_download(self, ctx): ctx["dl"] = Downloader()

        with tempfile.TemporaryDirectory() as tmp:
            reports = []
            control = bridge.TransferControl(Path(tmp), 0, lambda **row: reports.append(row))
            downloader = Downloader()
            control.attach(downloader)
            downloader.slow_down(1, None, 500)
            downloader.slow_down(1, None, 1000)
            downloader.slow_down(2, None, 100)
            ctx = {}
            downloader._prepare_frag_download(ctx)
            ctx["dl"].slow_down(3, None, 250)
            control.flush(force=True)
        self.assertEqual(sum(event["transferBytes"] for event in reports), 1350)
        self.assertTrue(all(event["remainingBytes"] is None for event in reports))

    def test_subtitles_request_downloads_and_normalizes_captions(self):
        module = MagicMock()
        client = module.YoutubeDL.return_value.__enter__.return_value
        url = "https://www.youtube.com/api/timedtext?lang=zh-Hans"
        client.extract_info.return_value = dict(self.info, subtitles={"zh-Hans": [{"ext": "json3", "url": url}]})
        caption = {"events": [{"tStartMs": 55, "dDurationMs": 1945,
                               "segs": [{"utf8": "中文"}, {"utf8": "字幕"}]},
                              {"tStartMs": 2000, "segs": [{"utf8": "discard"}]}]}
        client.urlopen.return_value.__enter__.return_value = io.BytesIO(json.dumps(caption).encode())
        with patch.object(bridge, "ydl_module", module, create=True):
            result = bridge.execute(dict(op="subtitles", id=self.info["id"]), "qjs", Path.cwd())
        self.assertEqual(result, {"body": [{"from": 0.055, "to": 2.0, "content": "中文字幕"}]})
        module.networking.Request.assert_called_once_with(url, headers=None)

    def test_membership_retries_once_with_session(self):
        result, client = self.call([Exception("Join this channel to get access"), self.info])
        self.assertEqual(result["variants"][0]["format"], "137+140")
        self.assertEqual(client.extract_info.call_count, 2)
        client.cookiejar.load.assert_called_once()
    def test_guest_member_and_expired(self):
        with self.assertRaisesRegex(bridge.EngineError, "SessionRequired"):
            self.call([Exception("Join this channel")], cookies=None)
        with self.assertRaisesRegex(bridge.EngineError, "Membership"):
            self.call([Exception("members-only"), Exception("members-only")])
        with self.assertRaisesRegex(bridge.EngineError, "SessionExpired"):
            self.call([Exception("Sign in"), Exception("Sign in")])
    def test_restriction_and_drm(self):
        for message, code in [("HTTP 429: Sign in to confirm you're not a bot", "Restricted"),
                              ("Confirm you're not a robot", "Restricted"), ("DRM protected", "Protected"),
                              ("This live event will begin in 2 hours", "Live")]:
            with self.assertRaisesRegex(bridge.EngineError, code):
                self.call([Exception(message)])

    def test_explicit_verification_uses_existing_session_once(self):
        challenge = Exception("Sign in to confirm you're not a bot")
        with self.assertRaisesRegex(bridge.EngineError, "VerifyAccount"):
            self.call([challenge], cookies=None)
        _, client = self.call([challenge, self.info])
        client.cookiejar.load.assert_called_once()
        self.assertEqual(client.extract_info.call_count, 2)
        with self.assertRaisesRegex(bridge.EngineError, "VerifyAccount"):
            self.call([challenge, challenge])

    def test_replay_inspects_and_fetches_selected_tracks(self):
        module = MagicMock()
        client = module.YoutubeDL.return_value.__enter__.return_value
        vid = "N2rr3OXrR8s"
        client.extract_info.return_value = dict(self.info, id=vid, live_status="was_live")
        with patch.object(bridge, "ydl_module", module, create=True), patch.object(bridge, "fetch_tracks") as fetch:
            for mode, formats in [("video", ["137", "140"]), ("audio", ["140"])]:
                with self.subTest(mode=mode):
                    request = dict(op="inspect", id=vid, mode=mode)
                    result = bridge.execute(request, "qjs", Path.cwd())
                    self.assertEqual(result["id"], vid)
                    variant, = result["variants"]
                    self.assertEqual(variant["format"], "+".join(formats))
                    bridge.execute(dict(request, op="fetch", **variant), "qjs", Path.cwd())
                    client.extract_info.assert_called_with("https://www.youtube.com/watch?v=" + vid, download=False)
                    selected, = fetch.call_args.args[2]
                    self.assertEqual([track["format_id"] for track in selected[1]], formats)

    def test_unpublished_replay_cannot_start_download(self):
        module = MagicMock()
        client = module.YoutubeDL.return_value.__enter__.return_value
        with patch.object(bridge, "ydl_module", module, create=True), patch.object(bridge, "fetch_tracks") as fetch:
            for status, code in [("is_live", "Live"), ("is_upcoming", "Live"), ("post_live", "ReplayProcessing")]:
                client.extract_info.return_value = dict(self.info, live_status=status)
                for op in ("inspect", "fetch"):
                    with self.subTest(status=status, op=op), self.assertRaisesRegex(bridge.EngineError, code):
                        bridge.execute(dict(op=op, id=self.info["id"]), "qjs", Path.cwd())
            fetch.assert_not_called()

    def test_refresh_identity(self):
        self.assertEqual(bridge.checkpoint(self.info, self.video), bridge.checkpoint(self.info, dict(self.video,url=self.video["url"]+"&expire=42")))
        self.assertNotEqual(bridge.checkpoint(self.info, self.video), bridge.checkpoint(self.info, self.audio))
        self.assertIsNone(bridge.checkpoint(self.info, dict(self.video, url="https://media.example/v")))

    def test_resume_only_for_the_same_representation(self):
        choices = bridge.compatible(self.info)
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            kept = []
            class Downloader:
                def __init__(self, *args): pass
                def add_progress_hook(self, hook): pass
                def download(self, name, data):
                    kept.append(Path(name + ".part").exists())
                    Path(name).write_bytes(b"x" * data["filesize"])
                    return True, True
            module = MagicMock()
            module.downloader.get_suitable_downloader.return_value = Downloader
            request = {"height":1080, "format":"137+140"}
            with patch.object(bridge, "ydl_module", module, create=True):
                bridge.fetch_tracks(MagicMock(), self.info, choices, request, work, lambda **_: None)
                (work / "video.track").rename(work / "video.track.part")
                (work / "audio.track").rename(work / "audio.track.part")
                self.audio["url"] += "&unused=1"
                self.video["url"] = self.video["url"].replace("lmt=123", "lmt=456")
                bridge.fetch_tracks(MagicMock(), self.info, choices, request, work, lambda **_: None)
        self.assertEqual(kept, [False, False, False, True])

    def test_audio_priority_language_quality_and_mixed_cost(self):
        flac = dict(self.audio, format_id="lossless", acodec="flac", language="en", language_preference=1)
        dub = dict(flac, format_id="dub", language="fr", language_preference=-1, abr=1000)
        mux = dict(self.video, acodec="mp4a", abr=128)
        rows = bridge.audio_choices(dict(self.info, formats=[dub, self.audio, flac, mux, dict(flac,has_drm=True)]))
        self.assertEqual([r["format"] for r, _ in rows], ["lossless", "140", "dub"])
        self.assertTrue(all(not row["mixed"] for row, _ in rows))
        mixed = bridge.audio_choices(dict(self.info, formats=[mux]))[0][0]
        self.assertTrue(mixed["mixed"])
        self.assertEqual(mixed["bytes"], 200)
        self.assertEqual(mixed["audioBytes"], 192000)

    def test_audio_session_uses_music_origin_and_no_private_urls(self):
        module = MagicMock()
        client = module.YoutubeDL.return_value.__enter__.return_value
        client.extract_info.return_value = dict(self.info, artist="Artist",album="Album")
        with patch.object(bridge,"ydl_module",module,create=True):
            data = bridge.execute({"op":"inspect","id":self.info["id"],"mode":"audio","music":True,"cookies":"own"},"qjs",Path.cwd())
        client.cookiejar.load.assert_called_once()
        self.assertIn("music.youtube.com",client.extract_info.call_args.args[0])
        self.assertEqual(data["album"], "Album")
        self.assertNotIn("media.example",str(data))

    def test_audio_fetch_is_one_exact_track(self):
        visited = []
        class Downloader:
            def __init__(self,*args): pass
            def add_progress_hook(self,hook): pass
            def download(self,name,data):
                visited.append(data["format_id"]); Path(name).write_bytes(b"x"*data["filesize"]); return True,True
        module = MagicMock()
        module.downloader.get_suitable_downloader.return_value = Downloader
        choices = bridge.audio_choices(self.info)
        with tempfile.TemporaryDirectory() as temp, patch.object(bridge,"ydl_module",module,create=True):
            path = Path(temp)
            request = dict(mode="audio",format="140",mixed=False)
            bridge.fetch_tracks(MagicMock(),self.info,choices,request,path,lambda **k: None)
            self.assertTrue((path/"audio.track").exists())
            self.assertFalse((path/"video.track").exists())
            for stale in [dict(request,format="gone"),dict(request,mixed=True)]:
                with self.assertRaisesRegex(bridge.EngineError,"TrackChanged"):
                    bridge.fetch_tracks(MagicMock(),self.info,choices,stale,path,lambda **k: None)
        self.assertEqual(visited,["140"])

    def test_mixed_prefers_smaller_picture_for_identical_audio(self):
        base = dict(self.video,acodec="mp4a",abr=128)
        high = dict(base,format_id="large",filesize=50000,quality=12)
        small = dict(base,format_id="small",filesize=3000,quality=1)
        self.assertEqual(bridge.audio_choices(dict(self.info,formats=[small,high]))[0][0]["format"],"small")
        self.assertEqual(bridge.byte_size({"abr":128,"vcodec":"none"},10),160000)

    def test_wrong_video_identity_never_reuses_requested_task(self):
        with self.assertRaisesRegex(bridge.EngineError, "^TrackChanged$"):
            self.call([dict(self.info, id="AAAAAAAAAAA")])

    def test_malformed_formats_do_not_hide_good_choices(self):
        self.assertEqual(bridge.compatible({"formats": None}), [])
        self.assertEqual(bridge.compatible({"formats": 5}), [])
        self.info["formats"][:0] = [None, {}, dict(self.video, format_id=None),
                                    dict(self.audio, url="https://localhost/media"),
                                    dict(self.video, height=float("inf")), dict(self.audio, acodec=5)]
        self.assertEqual([c["format"] for c, _ in bridge.compatible(self.info)], ["137+140"])
        self.assertEqual([c["format"] for c, _ in bridge.audio_choices(self.info)], ["140"])

    def test_bad_subtitle_tracks_and_out_of_range_events_are_skipped(self):
        good = {"ext": "json3", "data": "{}"}
        self.assertEqual(bridge.subtitle_candidates({"language": 42, "subtitles": {
            "fr": [dict(good, url=[]), good]}}), [good])
        bad = {"ext": "json3", "url": "https://127.0.0.1/s"}
        self.assertEqual(bridge.subtitle_candidates({"subtitles": {"en": None, "zh": [None, bad, good]}}), [good])
        self.assertEqual(bridge.subtitle_cues({"events": [
            {"tStartMs": 10**400, "dDurationMs": 1, "segs": [{"utf8": "bad"}]},
            {"tStartMs": 0, "dDurationMs": 1, "segs": 4}]}), [])

    def test_completed_direct_track_must_have_its_exact_length(self):
        module = MagicMock()
        downloader = module.downloader.get_suitable_downloader.return_value.return_value
        def download(name, data):
            Path(name).write_bytes(b"short")
            return True, True
        downloader.download.side_effect = download
        with tempfile.TemporaryDirectory() as temp, patch.object(bridge, "ydl_module", module, create=True):
            with self.assertRaisesRegex(bridge.EngineError, "Network"):
                bridge.fetch_tracks(MagicMock(), self.info, bridge.compatible(self.info),
                                    {"height": 1080}, Path(temp), lambda **_: None)
            self.assertFalse((Path(temp) / "video.track").exists())
        self.assertIsNone(bridge.exact_size(dict(self.video, protocol="m3u8_native")))
        self.assertIsNone(bridge.exact_size(dict(self.video, filesize=None, url="https://media.example/?clen=broken")))

    def test_dual_track_progress_is_weighted_by_bytes_not_equal_halves(self):
        video = track("137", "avc1.2", "none", 2000)
        audio = track("140", "none", "mp4a.40.2", 100)
        info = dict(self.info, formats=[video, audio])
        choices = bridge.compatible(info)
        reports = []

        class FakeDownloader:
            def __init__(self, *args):
                self.hooks = []
            def add_progress_hook(self, hook):
                self.hooks.append(hook)
            def download(self, name, data):
                size = data["filesize"]
                for h in self.hooks:
                    h({"status": "downloading", "downloaded_bytes": size // 2, "total_bytes": size})
                    h({"status": "finished", "downloaded_bytes": size, "total_bytes": size})
                Path(name).write_bytes(b"x" * size)
                return True, True

        module = MagicMock()
        module.downloader.get_suitable_downloader.return_value = FakeDownloader
        with tempfile.TemporaryDirectory() as temp, patch.object(bridge, "ydl_module", module, create=True):
            bridge.fetch_tracks(MagicMock(), info, choices, {"height": 1080, "format": "137+140"},
                                Path(temp), lambda **row: reports.append(row.get("progress")))
        values = [p for p in reports if p is not None]
        self.assertTrue(all(a <= b for a, b in zip(values, values[1:])), f"non-monotonic: {values}")
        # After video (2000 bytes) finishes out of 2100 total, progress must be ~0.952, not 0.5.
        self.assertTrue(any(0.94 <= v <= 0.96 for v in values), f"expected ~0.952 after video, got {values}")
        self.assertAlmostEqual(values[-1], 1.0, places=6)

    def test_weighted_track_progress_handles_unknown_sizes_without_50_50_split(self):
        # Video size known, audio size unknown: video gets ~92% share.
        p_video_done = bridge.weighted_track_progress([1000, None], [0, 0], 0, 1000, 1000, True)
        self.assertGreater(p_video_done, 0.90)
        self.assertLess(p_video_done, 0.95)
        # Neither size known: 92% / 8% fallback for video + audio.
        p_unknown = bridge.weighted_track_progress([None, None], [0, 0], 0, 0, 0, True)
        self.assertAlmostEqual(p_unknown, 0.92, places=3)
        p_end = bridge.weighted_track_progress([None, None], [1000, 0], 1, 0, 0, True, previous=p_unknown)
        self.assertEqual(p_end, 1.0)

    def test_youtube_unlocks_4k_av1_vp9_while_preferring_h264_at_same_height(self):
        avc_1080 = track("137", "avc1.640028", "none", 200, width=1920, height=1080, tbr=4000)
        av1_1080 = track("399", "av01.0.08M.08", "none", 150, width=1920, height=1080, tbr=3000)
        vp9_1440 = track("271", "vp09.00.51.08", "none", 400, width=2560, height=1440, tbr=9000)
        av1_2160 = track("401", "av01.0.12M.08", "none", 900, width=3840, height=2160, tbr=18000)
        info = dict(self.info, formats=[av1_1080, avc_1080, vp9_1440, av1_2160, self.audio])
        variants = [(c["height"], c["format"]) for c, _ in bridge.compatible(info)]
        self.assertEqual(variants, [(1080, "137+140"), (1440, "271+140"), (2160, "401+140")])

    def test_youtube_prefers_original_audio_over_auto_dubbed_track(self):
        orig = dict(self.audio, format_id="140-orig", format_note="Japanese original, medium", language="ja", abr=128)
        dub = dict(self.audio, format_id="140-dub", format_note="English (auto-dubbed), high", language="en", abr=256)
        info = dict(self.info, formats=[self.video, dub, orig])
        self.assertEqual(bridge.compatible(info)[0][0]["format"], "137+140-orig")

    def test_subtitles_fall_back_to_webvtt_when_json3_is_absent(self):
        module = MagicMock()
        client = module.YoutubeDL.return_value.__enter__.return_value
        url = "https://www.youtube.com/api/timedtext?lang=en&fmt=vtt"
        client.extract_info.return_value = dict(self.info, subtitles={"en": [{"ext": "vtt", "url": url}]})
        vtt_body = (
            "WEBVTT\n\n"
            "00:00:01.250 --> 00:00:03.500 align:start\n"
            "<c>Hello</c> world\n\n"
            "00:00:04.000 --> 00:00:05.000\n"
            "Second line\n"
        )
        client.urlopen.return_value.__enter__.return_value = io.BytesIO(vtt_body.encode("utf-8"))
        with patch.object(bridge, "ydl_module", module, create=True):
            result = bridge.execute(dict(op="subtitles", id=self.info["id"]), "qjs", Path.cwd())
        self.assertEqual(result, {"body": [
            {"from": 1.25, "to": 3.5, "content": "Hello world"},
            {"from": 4.0, "to": 5.0, "content": "Second line"},
        ]})
