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
            ("soundcloud", "https://soundcloud.com/only-performer"),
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

    def test_platform_cookies_are_domain_scoped_and_loaded_only_for_matching_site(self):
        mixed_cookies = "\n".join([
            "# Netscape HTTP Cookie File",
            ".youtube.com\tTRUE\t/\tTRUE\t0\tSID\tforeign-yt",
            ".douyin.com\tTRUE\t/\tTRUE\t0\tsessionid\tdy-secret",
            ".xiaohongshu.com\tTRUE\t/\tTRUE\t0\tweb_session\txhs-secret",
            ".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\tig-secret",
        ])
        self.client.extract_info.return_value = dict(id=DOUYIN_ID, title="Video", formats=[stream("play")])
        self.call("douyin", f"https://www.douyin.com/video/{DOUYIN_ID}", platformCookies=mixed_cookies)
        self.client.cookiejar.load.assert_called_once()
        loaded = self.client.cookiejar.load.call_args.args[0].getvalue()
        self.assertIn("dy-secret", loaded)
        self.assertNotIn("foreign-yt", loaded)
        self.assertNotIn("xhs-secret", loaded)
        self.assertNotIn("ig-secret", loaded)

        # Non-cookie platforms ignore platformCookies completely.
        self.client.cookiejar.load.reset_mock()
        self.client.extract_info.return_value = dict(id="sm9", title="Nico", formats=[stream("h264")])
        self.call("niconico", "https://www.nicovideo.jp/watch/sm9", platformCookies=mixed_cookies)
        self.client.cookiejar.load.assert_not_called()

    def test_external_platforms_accept_hevc_fallback_and_prefer_avc(self):
        avc = stream("avc720", vcodec="avc1.64001f", height=720, width=1280)
        hevc_720 = stream("hevc720", vcodec="hvc1.1.6.L93", height=720, width=1280)
        hevc_1080 = stream("hevc1080", vcodec="hev1.1.6.L120", height=1080, width=1920)
        self.client.extract_info.return_value = dict(
            id="7359099606373231907", title="TikTok", formats=[hevc_720, avc, hevc_1080])
        result = self.call("tiktok", "https://www.tiktok.com/@creator/video/7359099606373231907")
        self.assertEqual([(v["height"], v["format"]) for v in result["variants"]], [(720, "avc720"), (1080, "hevc1080")])

    def test_bandcamp_defaults_to_audio_only(self):
        audio = stream("mp3-128", vcodec="none", acodec="mp3", ext="mp3", abr=128)
        self.client.extract_info.return_value = dict(
            id="123456", title="Sweden", artist="C418", album="Minecraft",
            thumbnail="https://f4.bcbits.com/img/a123456_10.jpg?tracking=1",
            formats=[audio], duration=215)
        result = self.call("bandcamp", "https://c418.bandcamp.com/track/sweden")
        self.assertEqual(result["cover"], "https://f4.bcbits.com/img/a123456_10.jpg")
        self.assertEqual(result["videoVariants"], [])
        self.assertEqual(result["variants"][0]["format"], "mp3-128")

    def test_pixiv_multi_page_and_ugoira_concat(self):
        import io, json, zipfile
        illust_json = json.dumps({
            "error": False,
            "body": {
                "illustTitle": "Ark Artwork",
                "userName": "ArtistA",
                "illustType": 0,
                "urls": {"regular": "https://i.pximg.net/img-master/img/1_p0.jpg"},
            },
        }).encode("utf-8")
        pages_json = json.dumps({
            "error": False,
            "body": [
                {"urls": {"original": "https://i.pximg.net/img-original/img/1_p0.png", "regular": "https://i.pximg.net/img-master/img/1_p0.jpg"}},
                {"urls": {"original": "https://i.pximg.net/img-original/img/1_p1.jpg", "regular": "https://i.pximg.net/img-master/img/1_p1.jpg"}},
            ],
        }).encode("utf-8")
        with patch.object(bridge, "_platform_http_bytes", side_effect=[illust_json, pages_json]):
            res = self.call("pixiv", "https://www.pixiv.net/artworks/123456")
        self.assertEqual(res["kind"], "collection")
        self.assertEqual(len(res["items"]), 2)
        self.assertEqual([(i["attachment"], i["mediaType"], i["extension"]) for i in res["items"]],
                         [("p1", "image", ".png"), ("p2", "image", ".jpg")])

        # Verify Ugoira ZIP extraction builds exact per-frame concat script and blocks path traversal.
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            zpath = work / "ugoira.zip"
            with zipfile.ZipFile(zpath, "w") as zf:
                zf.writestr("000000.jpg", b"\xff\xd8\xff\xe0frame0")
                zf.writestr("000001.jpg", b"\xff\xd8\xff\xe0frame1")
                zf.writestr("../escape.jpg", b"evil")
            frames = [{"file": "000000.jpg", "delay": 40}, {"file": "000001.jpg", "delay": 80}]
            concat = bridge._extract_ugoira_concat(zpath, frames, work)
            text = concat.read_text(encoding="utf-8")
            self.assertIn("file 'ugoira_frames/000000.jpg'", text)
            self.assertIn("duration 0.0400", text)
            self.assertIn("duration 0.0800", text)
            self.assertFalse((work / "escape.jpg").exists())

    def test_bandcamp_album_expands_all_tracks_into_collection(self):
        track1 = dict(id="101", title="Key", track="Key", artist="C418", album="Alpha",
                      webpage_url="https://c418.bandcamp.com/track/key",
                      thumbnail="https://f4.bcbits.com/img/a1.jpg",
                      formats=[stream("mp3-128", vcodec="none", acodec="mp3", ext="mp3", abr=128)])
        track2 = dict(id="102", title="Sweden", track="Sweden", artist="C418", album="Alpha",
                      webpage_url="https://c418.bandcamp.com/track/sweden",
                      thumbnail="https://f4.bcbits.com/img/a1.jpg",
                      formats=[stream("mp3-128", vcodec="none", acodec="mp3", ext="mp3", abr=128)])
        self.client.extract_info.return_value = dict(
            _type="playlist", id="alpha", title="Alpha", artist="C418",
            thumbnail="https://f4.bcbits.com/img/a1.jpg", entries=[track1, track2])
        res = self.call("bandcamp", "https://c418.bandcamp.com/album/alpha")
        self.assertEqual(res["kind"], "collection")
        self.assertEqual([i["title"] for i in res["items"]], ["Key", "Sweden"])
        self.assertTrue(all(i["mediaType"] == "audio" for i in res["items"]))

    def test_xiaohongshu_image_note_falls_back_to_page_gallery_parser(self):
        import json
        self.client.extract_info.side_effect = Exception("No video formats found")
        state = {"note": {"noteDetailMap": {XHS_ID: {"note": {
            "title": "旅行图集",
            "user": {"nickname": "博主"},
            "imageList": [
                {"urlDefault": "https://sns-webpic-qc.xhscdn.com/a.jpg", "livePhoto": True,
                 "stream": {"h264": [{"masterUrl": "https://sns-video-bd.xhscdn.com/live1.mp4"}]}},
                {"urlDefault": "https://sns-webpic-qc.xhscdn.com/b.png"},
            ],
        }}}}}
        html_bytes = f"<script>window.__INITIAL_STATE__={json.dumps(state)}</script>".encode("utf-8")
        with patch.object(bridge, "_platform_http_bytes", return_value=html_bytes):
            res = self.call("xiaohongshu", f"https://www.xiaohongshu.com/explore/{XHS_ID}")
        self.assertEqual(res["kind"], "collection")
        self.assertEqual([(i["attachment"], i["mediaType"]) for i in res["items"]],
                         [("img-1", "image"), ("live-1", "video"), ("img-2", "image")])

    def test_osu_resolve_and_fetch_extracts_all_beatmapset_assets(self):
        import io
        import json
        import tempfile
        import zipfile

        payload = {
            "id": 1234567,
            "artist": "Camellia",
            "title": "GHOST",
            "creator": "Dank",
            "video": True,
            "covers": {"cover@2x": "https://assets.ppy.sh/beatmaps/1234567/covers/cover@2x.jpg"},
        }
        html_bytes = (
            '<script id="json-beatmapset" type="application/json">'
            + json.dumps(payload)
            + "</script>"
        ).encode("utf-8")
        with patch.object(bridge, "_platform_http_bytes", return_value=html_bytes):
            res = self.call("osu", "https://osu.ppy.sh/beatmapsets/1234567#osu/2567890")
        self.assertEqual(res["kind"], "collection")
        self.assertEqual(res["id"], "1234567")
        attachments = [(i["attachment"], i["mediaType"], i["extension"]) for i in res["items"]]
        self.assertEqual(
            attachments,
            [
                ("osz", "file", ".osz"),
                ("osz-novideo", "file", ".osz"),
                ("audio", "file", ".mp3"),
                ("video", "file", ".mp4"),
                ("bg", "image", ".jpg"),
                ("cover", "image", ".jpg"),
            ],
        )

        # Build a synthetic .osz archive containing .osu metadata + audio + video + background
        osu_text = (
            "osu file format v14\n"
            "[General]\nAudioFilename: song.ogg\n"
            "[Events]\n"
            '0,0,"bg_art.png",0,0\n'
            'Video,0,"story_mv.mp4"\n'
        )
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as zf:
            zf.writestr("Camellia - GHOST (Dank) [Insane].osu", osu_text)
            zf.writestr("song.ogg", b"OggS" + b"\x00" * 64)
            zf.writestr("story_mv.mp4", b"\x00\x00\x00\x18ftypmp42" + b"\x00" * 64)
            zf.writestr("bg_art.png", b"\x89PNG\r\n\x1a\n" + b"\x00" * 64)
        osz_bytes = buf.getvalue()

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            osz_file = tmp_path / "sample.osz"
            osz_file.write_bytes(osz_bytes)
            with zipfile.ZipFile(osz_file, "r") as zf:
                audio_name, bg_name, video_name = bridge._parse_osu_assets_from_osz(zf)
            self.assertEqual(audio_name, "song.ogg")
            self.assertEqual(bg_name, "bg_art.png")
            self.assertEqual(video_name, "story_mv.mp4")

            def fake_download(set_id, no_video, dest_path, proxy, report, transfer, platform_cookies):
                dest_path.write_bytes(osz_bytes)
                return len(osz_bytes)

            with patch.object(bridge, "_platform_http_bytes", return_value=html_bytes), \
                    patch.object(bridge, "_download_osu_archive", side_effect=fake_download):
                audio_res = bridge.execute(
                    {"op": "fetch", "platform": "osu", "url": "https://osu.ppy.sh/beatmapsets/1234567", "attachment": "audio"},
                    "",
                    tmp_path,
                )
                self.assertEqual(audio_res["extension"], ".ogg")
                self.assertTrue((tmp_path / audio_res["file"]).read_bytes().startswith(b"OggS"))

                video_res = bridge.execute(
                    {"op": "fetch", "platform": "osu", "url": "https://osu.ppy.sh/beatmapsets/1234567", "attachment": "video"},
                    "",
                    tmp_path,
                )
                self.assertEqual(video_res["extension"], ".mp4")
                self.assertIn(b"ftyp", (tmp_path / video_res["file"]).read_bytes())

                bg_res = bridge.execute(
                    {"op": "fetch", "platform": "osu", "url": "https://osu.ppy.sh/beatmapsets/1234567", "attachment": "bg"},
                    "",
                    tmp_path,
                )
                self.assertEqual(bg_res["extension"], ".png")
                self.assertTrue((tmp_path / bg_res["file"]).read_bytes().startswith(b"\x89PNG"))

        for site in ("osu", "niconico", "facebook", "tiktok", "twitch"):
            self.assertIn(site, bridge.PLATFORM_COOKIE_DOMAINS)
