import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "youtube"))
import bridge


DOUYIN_ID = "6961737553342991651"
XHS_ID = "6411cf99000000001300b6d9"


def stream(format_id, **fields):
    return dict({"format_id": format_id, "url": "https://cdn.example/media?signature=private", "protocol": "https",
                 "ext": "mp4", "vcodec": "h264", "acodec": "aac", "width": 720, "height": 1280, "filesize": 243}, **fields)


class PlatformTests(unittest.TestCase):
    def setUp(self):
        self.module = MagicMock()
        self.client = self.module.YoutubeDL.return_value.__enter__.return_value
        opener = patch.object(bridge.xpost, "https_opener")
        self.open = opener.start().return_value.open
        self.addCleanup(opener.stop)
        self.response = self.open.return_value.__enter__.return_value
        self.response.status = 302
        self.response.headers = {}
        module = patch.object(bridge, "ydl_module", self.module, create=True)
        module.start()
        self.addCleanup(module.stop)

    def call(self, platform, url, op="inspect", **options):
        return bridge.execute(dict(op=op, platform=platform, url=url, **options), "", Path.cwd())

    def test_links_reject_credentials_other_sites_and_wrong_paths(self):
        for platform, url in [
            ("soundcloud", "https://soundcloud.com.example/performer/track"),
            ("soundcloud", "https://alice:private@soundcloud.com/performer/track"),
            ("soundcloud", "https://soundcloud.com:8080/performer/track"),
            ("soundcloud", "https://soundcloud.com/performer/sets/album"),
            ("douyin", "https://v.douyin.com/share/other"),
            ("douyin", "https://www.douyin.com/video/invalid"),
            ("douyin", "https://douyin.com\\@www.douyin.com/video/" + DOUYIN_ID),
            ("xiaohongshu", "https://www.xiaohongshu.com/explore/abcd"),
            ("xiaohongshu", "file:///explore/" + XHS_ID),
        ]:
            with self.subTest(platform=platform, url=url), self.assertRaisesRegex(bridge.EngineError, r"^InvalidLink$"):
                self.call(platform, url)
        self.module.YoutubeDL.assert_not_called()

    def test_soundcloud_defaults_to_full_audio_with_public_tags(self):
        audio = stream("http_mp3_0_1", protocol="http", vcodec="none", acodec="mp3", ext="mp3", abr=128)
        self.client.extract_info.return_value = dict(id="42", title="Track Page", track="Track Title", artists=["First", "Second"],
            album="Album", thumbnails=[{"url": "http://i1.sndcdn.com/artworks-large.jpg?tracking=private"}],
            formats=[audio, dict(audio, format_id="http_mp3_0_1_preview")], duration=180)
        result = self.call("soundcloud", "http://www.soundcloud.com:80/artist/track/?in=tracking", cookies="unrelated-session",
                           proxy="socks5://localhost:1080")
        self.client.extract_info.assert_called_once_with("https://soundcloud.com/artist/track", download=False)
        self.client.cookiejar.load.assert_not_called()
        self.assertEqual(self.module.YoutubeDL.call_args.args[0]["proxy"], "socks5h://localhost:1080")
        self.assertEqual(result["url"], "https://soundcloud.com/artist/track")
        self.assertEqual(result["artist"], "First, Second")
        self.assertEqual(result["album"], "Album")
        self.assertEqual(result["trackTitle"], "Track Title")
        self.assertEqual(result["cover"], "https://i1.sndcdn.com/artworks-large.jpg")
        self.assertEqual(result["videoVariants"], [])
        self.assertEqual([(row["format"], row["codec"]) for row in result["variants"]], [("http_mp3_0_1", "MP3")])
        self.assertNotIn("private", str(result))

    def test_douyin_short_expands_and_prefers_clean_video(self):
        self.response.headers["Location"] = f"https://www.iesdouyin.com/share/video/{DOUYIN_ID}/?tracking=private"
        self.client.extract_info.return_value = dict(id=DOUYIN_ID, title="Video", formats=[stream("play"),
            stream("download", height=1920, width=1080, format_note="watermarked", fps=60)])
        result = self.call("douyin", "https://v.douyin.com/Short-Code/?secret=ignored")
        url = f"https://www.douyin.com/video/{DOUYIN_ID}"
        self.open.assert_called_once()
        request = self.open.call_args.args[0]
        self.assertEqual((request.full_url, request.get_method()), ("https://v.douyin.com/Short-Code", "HEAD"))
        self.client.extract_info.assert_called_once_with(url, download=False)
        self.assertEqual(result["url"], url)
        self.assertEqual(result["variants"], [{"height": 720, "bytes": 243, "format": "play"}])
        self.assertEqual(result["audioVariants"][0]["format"], "play")

    def test_douyin_falls_back_if_no_clean_copy_is_offered(self):
        self.client.extract_info.return_value = dict(id=DOUYIN_ID, formats=[stream("download", format_note="watermarked")])
        result = self.call("douyin", f"https://www.douyin.com/video/{DOUYIN_ID}")
        self.assertEqual(result["variants"][0]["format"], "download")

    def test_xiaohongshu_signed_share_uses_only_permitted_token(self):
        target = f"https://www.xiaohongshu.com/discovery/item/{XHS_ID}"
        self.response.headers["Location"] = target + "?xsec_token=Allowed-token_123%3D&cookie=private"
        self.client.extract_info.return_value = dict(id=XHS_ID, title="Note", formats=[stream("h264-normal"),
            stream("direct", width=None, height=None, vcodec=None, acodec=None)])
        result = self.call("xiaohongshu", "https://xhslink.com/a/ShareCode", cookies="unrelated-session")
        self.client.extract_info.assert_called_once_with(target + "?xsec_token=Allowed-token_123=", download=False)
        self.client.cookiejar.load.assert_not_called()
        self.assertEqual(result["url"], f"https://www.xiaohongshu.com/explore/{XHS_ID}")
        self.assertNotIn("Allowed-token", str(result))
        self.assertEqual(result["variants"][0]["format"], "h264-normal")

    def test_xiaohongshu_drops_duplicate_or_invalid_share_token(self):
        url = f"https://www.xiaohongshu.com/explore/{XHS_ID}"
        for query in ("?xsec_token=First&xsec_token=Second", "?xsec_token=%0d%0aPrivate"):
            with self.subTest(query=query):
                self.assertEqual(bridge.platform_url("xiaohongshu", url + query), (url, url, False))

    def test_unrecognized_short_redirect_does_not_call_media_extractor(self):
        self.response.headers["Location"] = f"https://other.example/video/{DOUYIN_ID}"
        with self.assertRaisesRegex(bridge.EngineError, r"^PlatformUnavailable$"):
            self.call("douyin", "https://v.douyin.com/shareCode")
        self.client.extract_info.assert_not_called()
        self.open.assert_called_once()

    def test_each_short_link_hop_is_checked_before_open(self):
        first = MagicMock()
        first.__enter__.return_value.status = 307
        first.__enter__.return_value.headers = {"Location": "/second/"}
        self.response.headers["Location"] = "https://localhost/private"
        self.open.side_effect = [first, self.open.return_value]
        with self.assertRaisesRegex(bridge.EngineError, "^PlatformUnavailable$"):
            self.call("douyin", "https://v.douyin.com/first")
        self.assertEqual([call.args[0].full_url for call in self.open.call_args_list],
                         ["https://v.douyin.com/first", "https://v.douyin.com/second"])
        self.client.extract_info.assert_not_called()
        self.client.urlopen.assert_not_called()

    def test_rejects_mismatched_short_redirect_for_existing_task(self):
        self.response.headers["Location"] = f"https://www.douyin.com/video/{DOUYIN_ID}"
        self.client.extract_info.return_value = dict(id=DOUYIN_ID, formats=[stream("play")])
        for op in ("inspect", "fetch", "subtitles"):
            with self.subTest(op=op), self.assertRaisesRegex(bridge.EngineError, r"^TrackChanged$"):
                self.call("douyin", "https://v.douyin.com/shareCode", op=op, id="1", height=720, format="play")

    def test_guest_auth_and_risk_errors_never_retry_with_foreign_session(self):
        url = f"https://www.douyin.com/video/{DOUYIN_ID}"
        for message, code in [("Log in to view this video", "PlatformLogin"), ("HTTP Error 429", "PlatformRestricted"),
                              ("Fresh cookies (not necessarily logged in) are needed", "PlatformRestricted"),
                              ("HTTP Error 403: simulated block", "PlatformRestricted"),
                              ("The connection timed out", "Network"), ("This item has been removed", "PlatformUnavailable")]:
            self.client.extract_info.reset_mock(side_effect=True)
            self.client.extract_info.side_effect = Exception(message)
            with self.subTest(message=message), self.assertRaisesRegex(bridge.EngineError, f"^{code}$"):
                self.call("douyin", url, cookies="unrelated-session")
            self.client.extract_info.assert_called_once_with(url, download=False)
        self.client.cookiejar.load.assert_not_called()

    def test_audio_fetch_uses_existing_track_artifact_and_tag_payload(self):
        class Downloader:
            def __init__(self, *args): pass
            def add_progress_hook(self, hook): pass
            def download(self, name, data):
                Path(name).write_bytes(data["format_id"].encode())
                return True, True

        self.module.downloader.get_suitable_downloader.return_value = Downloader
        self.client.extract_info.return_value = dict(id="42", title="Track", uploader="Performer",
            thumbnail="https://i1.sndcdn.com/cover.jpg", formats=[stream("audio", vcodec="none", acodec="mp3", ext="mp3", filesize=5)])
        source = "https://soundcloud.com/performer/track"
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            result = bridge.execute(dict(op="fetch", platform="soundcloud", url=source, format="audio"), "", work)
            self.assertEqual((work / "audio.track").read_bytes(), b"audio")
            self.assertFalse((work / "video.track").exists())
        self.assertEqual(result["tags"]["artist"], "Performer")
        self.assertEqual(result["tags"]["url"], source)
        self.assertEqual(result["tags"]["cover"], "https://i1.sndcdn.com/cover.jpg")

    def test_douyin_and_xhs_cover_preserves_signed_query_and_extra_short_routes(self):
        self.assertEqual(
            bridge.platform_cover("douyin", "http://p3-sign.douyinpic.com/img.jpeg?x-expires=123&x-signature=abc"),
            "https://p3-sign.douyinpic.com/img.jpeg?x-expires=123&x-signature=abc",
        )
        self.assertEqual(
            bridge.platform_url("xiaohongshu", "https://xhslink.com/o/ShareCode"),
            ("https://xhslink.com/o/ShareCode", "https://xhslink.com/o/ShareCode", True),
        )
        self.assertEqual(
            bridge.platform_url("douyin", f"https://m.douyin.com/share/video/{DOUYIN_ID}", from_share=True),
            (f"https://www.douyin.com/video/{DOUYIN_ID}", f"https://www.douyin.com/video/{DOUYIN_ID}", False),
        )
        self.assertEqual(
            bridge.platform_url("xiaohongshu", f"https://xiaohongshu.com/explore/{XHS_ID}"),
            (f"https://www.xiaohongshu.com/explore/{XHS_ID}", f"https://www.xiaohongshu.com/explore/{XHS_ID}", False),
        )

    def test_short_link_falls_back_to_get_on_403_head(self):
        self.response.headers["Location"] = f"https://www.douyin.com/video/{DOUYIN_ID}"
        context = MagicMock()
        context.__enter__.return_value = self.response
        self.open.side_effect = [bridge.HTTPError("https://v.douyin.com/", 403, "Forbidden", {}, None), context]
        self.client.extract_info.return_value = dict(id=DOUYIN_ID, title="Video", formats=[stream("play")])
        result = self.call("douyin", "https://v.douyin.com/Short403")
        self.assertEqual(result["url"], f"https://www.douyin.com/video/{DOUYIN_ID}")
        self.assertEqual([call.args[0].get_method() for call in self.open.call_args_list], ["HEAD", "GET"])
