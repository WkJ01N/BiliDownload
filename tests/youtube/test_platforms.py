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
                ("audio", "audio", ".mp3"),
                ("video", "video", ".mp4"),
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

        for site in ("osu", "niconico", "facebook", "tiktok", "twitch", "reddit", "bandcamp"):
            self.assertIn(site, bridge.PLATFORM_COOKIE_DOMAINS)

    def test_douyin_extended_urls_and_watermark_free_video_fallback(self):
        import json
        self.assertEqual(
            bridge.platform_url("douyin", f"https://www.douyin.com/discover?modal_id={DOUYIN_ID}"),
            (f"https://www.douyin.com/video/{DOUYIN_ID}", f"https://www.douyin.com/video/{DOUYIN_ID}", False),
        )
        self.assertEqual(
            bridge.platform_url("douyin", f"https://www.douyin.com/slides/{DOUYIN_ID}"),
            (f"https://www.douyin.com/note/{DOUYIN_ID}", f"https://www.douyin.com/note/{DOUYIN_ID}", False),
        )
        self.assertEqual(
            bridge.platform_url("douyin", f"https://www.iesdouyin.com/share/video/{DOUYIN_ID}/"),
            (f"https://www.douyin.com/video/{DOUYIN_ID}", f"https://www.douyin.com/video/{DOUYIN_ID}", False),
        )

        # When yt-dlp fails on a regular Douyin video, mobile share fallback strips playwm -> play.
        self.client.extract_info.side_effect = Exception("Fresh cookies are needed")
        router_data = {
            "loaderData": {
                "video_(id)/page": {
                    "videoInfoRes": {
                        "item_list": [{
                            "aweme_id": DOUYIN_ID,
                            "desc": "无水印测试视频",
                            "author": {"nickname": "测试号"},
                            "video": {
                                "cover": {"url_list": ["https://p3-sign.douyinpic.com/cover.jpeg"]},
                                "play_addr": {"url_list": ["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=abc123&ratio=1080p"]},
                            },
                        }]
                    }
                }
            }
        }
        mobile_html = f"<script>window._ROUTER_DATA = {json.dumps(router_data)}</script>".encode("utf-8")
        with patch.object(bridge, "_platform_http_bytes", side_effect=[b"<html>no video</html>", mobile_html]):
            res = self.call("douyin", f"https://www.douyin.com/video/{DOUYIN_ID}")
        self.assertEqual(res["kind"], "collection")
        self.assertEqual(res["title"], "无水印测试视频")
        self.assertEqual([(i["attachment"], i["mediaType"], i["extension"]) for i in res["items"]],
                         [("vid-1", "video", ".mp4")])

    def test_xiaohongshu_profile_url_xsec_source_and_origin_video_key(self):
        import json
        profile = f"https://www.xiaohongshu.com/user/profile/5f1234560000000001001234/{XHS_ID}?xsec_token=Tok_1&xsec_source=pc_user"
        public, req_url, is_short = bridge.platform_url("xiaohongshu", profile)
        self.assertEqual(public, f"https://www.xiaohongshu.com/explore/{XHS_ID}")
        self.assertEqual(req_url, f"https://www.xiaohongshu.com/explore/{XHS_ID}?xsec_token=Tok_1&xsec_source=pc_user")
        self.assertFalse(is_short)
        self.assertEqual(
            bridge.platform_url("xiaohongshu", "https://xhslink.com/e/AbCdEf"),
            ("https://xhslink.com/e/AbCdEf", "https://xhslink.com/e/AbCdEf", True),
        )

        # Verify originVideoKey watermark-free MP4 priority when yt-dlp fails.
        self.client.extract_info.side_effect = Exception("No video formats found")
        state = {"note": {"noteDetailMap": {XHS_ID: {"note": {
            "title": "原画视频笔记",
            "user": {"nickname": "小红书作者"},
            "video": {"consumer": {"originVideoKey": "stream/110/258/clean_origin.mp4"}},
            "imageList": [
                {"infoList": [
                    {"imageScene": "WB_PRV", "url": "https://sns-webpic-qc.xhscdn.com/preview.jpg"},
                    {"imageScene": "WB_DFT", "url": "https://sns-webpic-qc.xhscdn.com/original_clean.jpg"},
                ]},
            ],
        }}}}}
        html_bytes = f"<script>window.__INITIAL_STATE__={json.dumps(state)}</script>".encode("utf-8")
        with patch.object(bridge, "_platform_http_bytes", return_value=html_bytes):
            res = self.call("xiaohongshu", f"https://www.xiaohongshu.com/explore/{XHS_ID}")
        self.assertEqual(res["kind"], "collection")
        self.assertEqual([(i["attachment"], i["mediaType"], i["extension"]) for i in res["items"]],
                         [("vid-1", "video", ".mp4"), ("img-1", "image", ".jpg")])
        # Also confirm originVideoKey and WB_DFT clean URLs were resolved internally.
        with patch.object(bridge, "_platform_http_bytes", return_value=html_bytes):
            raw_col = bridge._xiaohongshu_page_collection(
                f"https://www.xiaohongshu.com/explore/{XHS_ID}",
                f"https://www.xiaohongshu.com/explore/{XHS_ID}",
                None, None,
            )
        self.assertIn("clean_origin.mp4", raw_col["items"][0]["_mediaUrl"])
        self.assertIn("original_clean.jpg", raw_col["items"][1]["_mediaUrl"])

    def test_niconico_extended_urls_hls_ts_and_error_classification(self):
        self.assertEqual(
            bridge.platform_url("niconico", "https://m.nicovideo.jp/watch/12345678"),
            ("https://www.nicovideo.jp/watch/12345678", "https://www.nicovideo.jp/watch/12345678", False),
        )
        self.assertEqual(
            bridge.platform_url("niconico", "https://www.nicovideo.jp/user/999/mylist/555666"),
            ("https://www.nicovideo.jp/mylist/555666", "https://www.nicovideo.jp/mylist/555666", False),
        )
        self.assertEqual(
            bridge.platform_url("niconico", "https://www.nicovideo.jp/series/777888"),
            ("https://www.nicovideo.jp/series/777888", "https://www.nicovideo.jp/series/777888", False),
        )
        # Verify mylist URL disables noplaylist and expands playlist entries into a collection.
        entry = dict(id="sm9", title="Item 1", webpage_url="https://www.nicovideo.jp/watch/sm9",
                     formats=[stream("h264", width=1280, height=720)])
        self.client.extract_info.return_value = dict(_type="playlist", id="555666", title="My List", entries=[entry])
        mylist_res = self.call("niconico", "https://www.nicovideo.jp/mylist/555666")
        self.assertEqual(mylist_res["kind"], "collection")
        self.assertFalse(self.module.YoutubeDL.call_args.args[0]["noplaylist"])

        # NicoNico HLS mpegts stream should be accepted by compatible().
        hls_video = stream("domand-1080p", protocol="m3u8_native", ext="mpegts", vcodec="avc1.640028", acodec="none", width=1920, height=1080)
        hls_audio = stream("domand-audio", protocol="m3u8_native", ext="m4a", vcodec="none", acodec="mp4a.40.2", abr=192)
        choices = bridge.compatible(dict(id="sm9", title="Nico", formats=[hls_video, hls_audio]), "niconico")
        self.assertEqual(choices[0][0]["format"], "domand-1080p+domand-audio")

        self.assertEqual(bridge.platform_error(Exception("This video is for premium members only")), "PlatformLogin")
        self.assertEqual(bridge.platform_error(Exception("Video is geo-restricted in your region")), "PlatformRestricted")

    def test_reddit_extended_urls_direct_image_crosspost_and_video_fallback(self):
        import json
        self.assertEqual(
            bridge.platform_url("reddit", "https://sh.reddit.com/u/alice/comments/1abc2de/my_post/"),
            ("https://www.reddit.com/user/alice/comments/1abc2de", "https://www.reddit.com/user/alice/comments/1abc2de", False),
        )
        self.assertEqual(
            bridge.platform_url("reddit", "https://v.redd.it/xyz123456"),
            ("https://v.redd.it/xyz123456", "https://v.redd.it/xyz123456", True),
        )
        self.assertEqual(
            bridge.platform_url("reddit", "https://i.redd.it/abc12345.png"),
            ("https://i.redd.it/abc12345.png", "https://i.redd.it/abc12345.png", False),
        )

        # Direct i.redd.it image inspect returns single-item collection without calling yt-dlp.
        direct = self.call("reddit", "https://i.redd.it/abc12345.png")
        self.assertEqual(direct["kind"], "collection")
        self.assertEqual([(i["attachment"], i["mediaType"], i["extension"]) for i in direct["items"]],
                         [("img-1", "image", ".png")])

        # Crosspost containing a gallery MP4 + video fallback when yt-dlp fails.
        self.client.extract_info.side_effect = Exception("No video formats found")
        listing = [{"data": {"children": [{"data": {
            "id": "1abc2de",
            "title": "Crossposted Clip",
            "author": "poster",
            "crosspost_parent_list": [{
                "id": "orig999",
                "is_video": True,
                "secure_media": {"reddit_video": {"fallback_url": "https://v.redd.it/xyz123456/DASH_720.mp4"}},
            }],
        }}]}}]
        with patch.object(bridge, "_platform_http_bytes", return_value=json.dumps(listing).encode("utf-8")):
            res = self.call("reddit", "https://www.reddit.com/r/videos/comments/1abc2de/crosspost")
        self.assertEqual(res["kind"], "collection")
        self.assertEqual([(i["attachment"], i["mediaType"], i["extension"]) for i in res["items"]],
                         [("vid-1", "video", ".mp4")])

    def test_pixiv_extended_urls_and_direct_media_retry(self):
        self.assertEqual(
            bridge.platform_url("pixiv", "https://touch.pixiv.net/zh-cn/artworks/12345678"),
            ("https://www.pixiv.net/artworks/12345678", "https://www.pixiv.net/artworks/12345678", False),
        )
        self.assertEqual(
            bridge.platform_url("pixiv", "https://www.pixiv.net/i/87654321"),
            ("https://www.pixiv.net/artworks/87654321", "https://www.pixiv.net/artworks/87654321", False),
        )

        # Verify _download_direct_media retries once on transient HTTP 503 and succeeds on attempt 2.
        import io
        png_bytes = b"\x89PNG\r\n\x1a\n" + b"\x00" * 32
        ok_resp = MagicMock()
        ok_resp.headers = {"Content-Length": str(len(png_bytes))}
        ok_resp.read.side_effect = [png_bytes, b""]
        ok_ctx = MagicMock()
        ok_ctx.__enter__.return_value = ok_resp

        fake_opener = MagicMock()
        fake_opener.open.side_effect = [
            bridge.HTTPError("https://i.pximg.net/img-original/1.png", 503, "Service Unavailable", {}, None),
            ok_ctx,
        ]
        with tempfile.TemporaryDirectory() as tmp, \
                patch.object(bridge.xpost, "https_opener", return_value=fake_opener), \
                patch.object(bridge.time, "sleep"):
            dest = Path(tmp) / "pixiv.track"
            ext, total = bridge._download_direct_media(
                "https://i.pximg.net/img-original/1.png", "pixiv", dest, None,
                lambda **_: None, None, None,
            )
            self.assertEqual((ext, total), (".png", len(png_bytes)))
            self.assertEqual(dest.read_bytes(), png_bytes)
            self.assertEqual(fake_opener.open.call_count, 2)

    def test_facebook_unknown_codec_progressive_mp4_is_accepted(self):
        sd = dict(format_id="sd", url="https://video.xx.fbcdn.net/v/sd.mp4", protocol="https", ext="mp4", vcodec=None, acodec=None, width=None, height=None)
        hd = dict(format_id="hd", url="https://video.xx.fbcdn.net/v/hd.mp4", protocol="https", ext="mp4", vcodec=None, acodec=None, width=None, height=None)
        self.client.extract_info.return_value = dict(id="10153231379946729", title="FB Video", formats=[sd, hd], duration=45)
        res = self.call("facebook", "https://www.facebook.com/watch/?v=10153231379946729")
        self.assertEqual([(v["height"], v["format"]) for v in res["variants"]], [(360, "sd"), (720, "hd")])
        self.assertTrue(len(res["audioVariants"]) >= 1)

    def test_vimeo_falls_back_to_player_config_on_oauth_401(self):
        import json
        self.client.extract_info.side_effect = Exception("Failed to fetch macos OAuth token: HTTP Error 401")
        cfg = {
            "video": {"id": 76979871, "title": "Vimeo Demo", "duration": 62, "owner": {"name": "Vimeo"}, "thumbs": {"640": "https://i.vimeocdn.com/video/1.jpg"}},
            "request": {"files": {"progressive": [
                {"url": "https://vod-progressive.akamaized.net/720.mp4", "width": 1280, "height": 720, "fps": 30, "bitrate": 2500},
            ], "hls": {"default_cdn": "ak", "cdns": {"ak": {"url": "https://vod-adaptive-ak.vimeocdn.com/master.m3u8"}}}}},
        }
        m3u8 = (
            "#EXTM3U\n"
            '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio-high",LANGUAGE="en",URI="audio.m3u8"\n'
            '#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,FRAME-RATE=30,CODECS="avc1.640028",AUDIO="audio-high"\n'
            "video1080.m3u8\n"
        ).encode("utf-8")
        with patch.object(bridge, "_platform_http_bytes", side_effect=[json.dumps(cfg).encode("utf-8"), m3u8]):
            res = self.call("vimeo", "https://vimeo.com/76979871")
        self.assertEqual(res["title"], "Vimeo Demo")
        self.assertEqual([v["height"] for v in res["variants"]], [720, 1080])

    def test_instagram_unauthed_login_and_bandcamp_bot_shield_errors(self):
        self.assertEqual(
            bridge.platform_error(Exception("Requested content is not available, rate-limit reached or login required"), platform="instagram", has_cookies=False),
            "PlatformLogin",
        )
        self.assertEqual(
            bridge.platform_error(Exception("There is no video in this post"), platform="instagram", has_cookies=True),
            "PlatformRestricted",
        )
        self.assertEqual(
            bridge.platform_error(Exception("Unable to extract tralbum data"), platform="bandcamp", has_cookies=False),
            "PlatformRestricted",
        )
        self.assertEqual(
            bridge.platform_error(Exception("Unable to extract track data"), platform="bandcamp", has_cookies=True),
            "PlatformRestricted",
        )

    def test_vimeo_drm_only_player_config_reports_protected_at_inspect(self):
        import json
        self.client.extract_info.side_effect = Exception("Failed to fetch macos OAuth token: HTTP Error 401")
        cfg = {
            "video": {"id": 76979871, "title": "DRM Video", "duration": 62},
            "request": {"files": {"progressive": [], "hls": {"default_cdn": "ak", "cdns": {
                "ak": {"url": "https://vod-adaptive-ak.vimeocdn.com/v2/playlist/drm/cbcs/playlist.m3u8"}
            }}}},
        }
        with patch.object(bridge, "_platform_http_bytes", return_value=json.dumps(cfg).encode("utf-8")):
            with self.assertRaisesRegex(bridge.EngineError, "^Protected$"):
                self.call("vimeo", "https://vimeo.com/76979871")

    def test_douyin_head_root_redirect_retries_with_mobile_get(self):
        root_resp = MagicMock()
        root_resp.__enter__.return_value.status = 302
        root_resp.__enter__.return_value.headers = {"Location": "https://www.douyin.com"}
        ok_resp = MagicMock()
        ok_resp.__enter__.return_value.status = 302
        ok_resp.__enter__.return_value.headers = {"Location": f"https://www.iesdouyin.com/share/video/{DOUYIN_ID}/"}
        self.open.side_effect = [root_resp, ok_resp]
        self.client.extract_info.return_value = dict(id=DOUYIN_ID, title="Video", formats=[stream("play")])
        res = self.call("douyin", "https://v.douyin.com/RootRetry")
        self.assertEqual(res["url"], f"https://www.douyin.com/video/{DOUYIN_ID}")
        self.assertEqual([c.args[0].get_method() for c in self.open.call_args_list], ["HEAD", "GET"])

    def test_load_cookies_into_jar_preserves_session_cookies_and_drops_expired(self):
        import yt_dlp.cookies as ydl_cookies
        cj = ydl_cookies.YoutubeDLCookieJar()
        netscape = (
            "# Netscape HTTP Cookie File\n"
            ".bandcamp.com\tTRUE\t/\tTRUE\t0\tidentity\tbc_session_val\n"
            ".bandcamp.com\tTRUE\t/\tTRUE\t1000\told_expired\tdrop_me\n"
            ".bandcamp.com\tTRUE\t/\tTRUE\t9999999999\tfuture_ok\tkeep_me\n"
        )
        bridge._load_cookies_into_jar(cj, netscape, now=1_700_000_000)
        names = {c.name: c.value for c in cj}
        self.assertEqual(names.get("identity"), "bc_session_val")
        self.assertEqual(names.get("future_ok"), "keep_me")
        self.assertNotIn("old_expired", names)

    def test_bandcamp_page_info_extracts_tralbum_and_detects_fastly_challenge(self):
        import json
        from unittest import mock
        tralbum_json = json.dumps({
            "artist": "C418",
            "art_id": 12345,
            "current": {"title": "Sweden"},
            "trackinfo": [{
                "track_id": 999,
                "title": "Sweden",
                "duration": 215.5,
                "file": {"mp3-128": "https://t4.bcbits.com/stream/abc/mp3-128/999"},
            }],
        }).replace('"', "&quot;")
        page_html = f'<html><script data-tralbum="{tralbum_json}"></script></html>'.encode("utf-8")
        with mock.patch.object(bridge, "_platform_http_bytes", return_value=page_html):
            info = bridge._bandcamp_page_info("https://c418.bandcamp.com/track/sweden", "", "")
        self.assertIsNotNone(info)
        self.assertEqual(info["title"], "Sweden")
        self.assertEqual(info["artist"], "C418")
        self.assertEqual(len(info["formats"]), 1)

        challenge_html = b"<html><head><title>Client Challenge</title><script src='/_fs-ch-123/script.js'></script></head></html>"
        with mock.patch.object(bridge, "_platform_http_bytes", return_value=challenge_html) as http_mock:
            with self.assertRaises(bridge.EngineError) as ctx:
                bridge._bandcamp_page_info("https://c418.bandcamp.com/track/sweden", "", "")
        self.assertEqual(str(ctx.exception), "PlatformRestricted")
        self.assertIn("limit", http_mock.call_args.kwargs)
        self.assertNotIn("max_bytes", http_mock.call_args.kwargs)

    def test_cookie_jar_from_text_preserves_session_and_httponly_cookies(self):
        netscape = (
            "# Netscape HTTP Cookie File\n"
            "#HttpOnly_.reddit.com\tTRUE\t/\tTRUE\t0\ttoken_v2\tjwt_secret\n"
            ".bandcamp.com\tTRUE\t/\tTRUE\t0\tidentity\tbc_val\n"
            ".bandcamp.com\tTRUE\t/\tTRUE\t1000\told_expired\tdrop_me\n"
            ".bandcamp.com\tTRUE\t/\tTRUE\t9999999999\tfuture_ok\tkeep_me\n"
        )
        jar = bridge._cookie_jar_from_text(netscape, now=1_700_000_000)
        names = {c.name: (c.value, c.expires) for c in jar}
        self.assertEqual(names.get("token_v2"), ("jwt_secret", None))
        self.assertEqual(names.get("identity"), ("bc_val", None))
        self.assertEqual(names.get("future_ok")[0], "keep_me")
        self.assertNotIn("old_expired", names)
        self.assertEqual(bridge._extract_cookie_value(netscape, "token_v2"), "jwt_secret")

    def test_bandcamp_impersonate_error_and_verified_tralbum_fallback(self):
        import json
        self.assertEqual(
            bridge.platform_error(Exception("Impersonate target 'chrome' is not available"), platform="bandcamp", has_cookies=True),
            "PlatformRestricted",
        )
        self.client.extract_info.side_effect = Exception("Impersonate target 'chrome' is not available")
        tralbum_json = json.dumps({
            "artist": "C418",
            "art_id": 12345,
            "current": {"title": "Minecraft - Volume Alpha"},
            "trackinfo": [{
                "track_id": 890894942,
                "title": "Sweden",
                "duration": 215.5,
                "file": {"mp3-128": "https://t4.bcbits.com/stream/abc/mp3-128/890894942"},
            }],
        })
        res = self.call("bandcamp", "https://c418.bandcamp.com/track/sweden", verifiedTralbum=tralbum_json)
        self.assertEqual(res["title"], "Sweden")
        self.assertEqual(res["artist"], "C418")
        self.assertEqual(res["variants"][0]["format"], "mp3-128")

    def test_reddit_api_ip_block_classification_and_oauth_video_fallback(self):
        import json
        self.assertEqual(
            bridge.platform_error(Exception("[Reddit] abc123: Your IP address is unable to access the Reddit API"), platform="reddit", has_cookies=True),
            "PlatformRestricted",
        )
        self.client.extract_info.side_effect = Exception("[Reddit] abc123: Your IP address is unable to access the Reddit API")
        post_json = json.dumps([{
            "data": {
                "children": [{
                    "data": {
                        "id": "abc123",
                        "title": "Cool Reddit Clip",
                        "author": "op_user",
                        "is_video": True,
                        "thumbnail": "https://b.thumbs.redditmedia.com/thumb.jpg",
                        "secure_media": {
                            "reddit_video": {
                                "fallback_url": "https://v.redd.it/xyz999/DASH_720.mp4?source=fallback",
                                "hls_url": "https://v.redd.it/xyz999/HLSPlaylist.m3u8",
                                "width": 1280,
                                "height": 720,
                                "duration": 18,
                            },
                        },
                    },
                }],
            },
        }]).encode("utf-8")
        m3u8 = (
            "#EXTM3U\n"
            '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",URI="HLS_AUDIO_160_K.m3u8"\n'
            '#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720,AUDIO="audio"\n'
            "HLS_720.m3u8\n"
        ).encode("utf-8")
        reddit_cookies = "# Netscape HTTP Cookie File\n.reddit.com\tTRUE\t/\tTRUE\t0\ttoken_v2\tmy_jwt_token\n"
        with patch.object(bridge, "_platform_http_bytes", side_effect=[post_json, m3u8]) as http_mock:
            res = self.call("reddit", "https://www.reddit.com/r/videos/comments/abc123/cool/", platformCookies=reddit_cookies)
        self.assertEqual(res["title"], "Cool Reddit Clip")
        self.assertEqual(res["artist"], "op_user")
        self.assertEqual([v["height"] for v in res["variants"]], [720])
        first_call_url = http_mock.call_args_list[0].args[0]
        first_call_headers = http_mock.call_args_list[0].kwargs["extra_headers"]
        self.assertTrue(first_call_url.startswith("https://oauth.reddit.com/comments/abc123"))
        self.assertEqual(first_call_headers.get("Authorization"), "Bearer my_jwt_token")
