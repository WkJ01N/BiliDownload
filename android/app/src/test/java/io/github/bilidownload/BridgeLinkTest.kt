package io.github.bilidownload

import com.google.gson.Gson
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BridgeLinkTest {
    private val noteId = "675aba98240000000601dede"
    private val noteUrl = "https://www.xiaohongshu.com/explore/$noteId"

    @Test fun shareLinksUseOnlyVerifiedHostsAndMediaPaths() {
        val mappings = listOf(
            "https://m.soundcloud.com/example-user/test-track?utm_source=copy" to "https://soundcloud.com/example-user/test-track",
            "https://on.soundcloud.com/Ab_CD-0/" to "https://on.soundcloud.com/Ab_CD-0",
            "https://v.douyin.com/abc12/?region=CN" to "https://v.douyin.com/abc12",
            "http://douyin.com/video/7359099606373231907" to "https://www.douyin.com/video/7359099606373231907",
            "https://www.xiaohongshu.com/discovery/item/${noteId.uppercase()}" to noteUrl,
            "https://www.xhslink.com/a/bCdEfG?token=private" to "https://xhslink.com/a/bCdEfG",
        )
        for ((input, canonical) in mappings) {
            assertEquals(canonical, BridgeLink.parse(input)?.url)
            assertEquals(listOf(canonical), Links.supported("分享 $input"))
        }
        for (unsupported in listOf(
            "https://soundcloud.com.example.org/user/track", "https://soundcloud.com/only-user",
            "https://bad.soundcloud.com/user/track", "https://user:pass@www.douyin.com/video/123",
            "https://www.douyin.com:444/video/123", "https://www.douyin.com/user/123",
            "https://www.xiaohongshu.com/explore/123", "https://soundcloud.com/user/%2e%2e",
        )) {
            assertNull(BridgeLink.parse(unsupported))
            assertEquals(emptyList<String>(), Links.supported(unsupported))
        }
    }

    @Test fun noteAccessContextStaysLocalAndIsRetainedForFetch() {
        val signed = "$noteUrl?xsec_token=good_token%3D%3D&tracking=hidden"
        val link = requireNotNull(BridgeLink.parse(signed))
        assertEquals(noteUrl, link.url)
        val requestUrl = "$noteUrl?xsec_token=good_token=="
        assertEquals(listOf(requestUrl), Links.supported("$signed $noteUrl"))
        assertEquals(listOf(requestUrl), PortableBackup.readText("$noteUrl\n$signed".byteInputStream()))
        assertEquals(noteUrl, BridgeLink.parse("$signed&xsec_token=alternate")?.requestUrl)
        assertEquals(noteUrl, BridgeLink.parse("$noteUrl?xsec_token=bad%20token")?.requestUrl)
        val info = JSONObject().put("id", noteId).put("title", "笔记").put("url", "$noteUrl?tracking=off")
        val item = bridgeItem(info, link)
        val request = BridgeLink.requestFor(item, "fetch")
        assertEquals(noteId, request.getString("id"))
        assertEquals("xiaohongshu", request.getString("platform"))
        assertEquals(requestUrl, request.getString("url"))
        assertFalse(request.has("cookies"))
        assertEquals(noteUrl, item.canonicalUrl())
        assertEquals(noteUrl, PortableLinks.fromItem(item))
        assertEquals(noteUrl, PortableLinks.canonical(signed))

        val short = requireNotNull(BridgeLink.parse("https://xhslink.com/a/abc"))
        assertEquals(short.url, BridgeLink.requestFor(bridgeItem(info, short), "fetch").getString("url"))
    }

    @Test fun soundCloudInspectFixtureProvidesAudioTagsAndFileNaming() {
        val link = requireNotNull(BridgeLink.parse("https://on.soundcloud.com/abc"))
        val info = JSONObject("""
            {"id":"42","title":"Demo: Track","trackTitle":"Demo: Track","artist":"Singer","album":"Album",
             "cover":"https://i1.sndcdn.com/artworks-test.jpg","url":"https://soundcloud.com/singer/demo",
             "variants":[{"format":"http_mp3","codec":"MP3","bitrate":128,"mixed":false,"bytes":4096,"container":"mp3"}]}
        """.trimIndent())
        val item = bridgeItem(info, link)
        val audio = AudioOutput(AudioMedia.youtube(info).single())
        assertEquals(QueuePlatform.SoundCloud, QueuePlatform.of(item))
        assertTrue(item.music && item.usesBridge && item.requiresMediaComponent)
        assertEquals(MusicTags("Demo: Track", "Singer", "Album", "https://i1.sndcdn.com/artworks-test.jpg"), audio.track.tags)
        assertEquals(".mp3", audio.extension)
        assertFalse(audio.needsProcessor)
        assertEquals("Singer - Demo_ Track.mp3", FileNaming.render(item, extension = audio.extension, audio = audio))
        assertEquals("SoundCloud - Singer - Album.mp3", FileNaming.render(item, "{platform} - {artist} - {album}", extension = audio.extension, audio = audio))
        assertEquals("https://soundcloud.com/singer/demo", BridgeLink.requestFor(item, "fetch").getString("url"))
    }

    @Test fun bridgeErrorsAndLegacyTasksRemainPlatformSpecific() {
        assertTrue(bridgeError(BridgePlatform.Douyin, "PlatformLogin").message.orEmpty().contains("抖音 要求登录或验证"))
        assertTrue(bridgeError(BridgePlatform.Xiaohongshu, "PlatformRestricted").message.orEmpty().contains("小红书 风控暂时限制"))
        val old = Gson().fromJson("""{"id":"task","quality":80,"item":{"id":"video:1"}}""", DownloadEntry::class.java)
        assertNull(old.item.externalPlatform)
        assertNull(old.item.externalSourceUrl)
        assertFalse(old.item.usesBridge)
        assertEquals(QueuePlatform.Bilibili, QueuePlatform.of(old.item))
    }

    @Test fun externalCookieFilterIsolatesDomainsPerPlatform() {
        val mixed = listOf(
            "# Netscape HTTP Cookie File",
            ".youtube.com\tTRUE\t/\tTRUE\t0\tSID\tyt-secret",
            ".douyin.com\tTRUE\t/\tTRUE\t0\tsessionid\tdy-secret",
            ".xiaohongshu.com\tTRUE\t/\tTRUE\t0\tweb_session\txhs-secret",
            ".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\tig-secret",
        ).joinToString("\n")

        val dy = YoutubeCookies.filterExternal(BridgePlatform.Douyin, mixed)
        assertTrue("dy-secret" in dy)
        assertFalse("yt-secret" in dy)
        assertFalse("xhs-secret" in dy)
        assertFalse("ig-secret" in dy)

        val xhs = YoutubeCookies.filterExternal(BridgePlatform.Xiaohongshu, mixed)
        assertTrue("xhs-secret" in xhs)
        assertFalse("dy-secret" in xhs)

        val ig = YoutubeCookies.filterExternal(BridgePlatform.Instagram, mixed)
        assertTrue("ig-secret" in ig)
        assertFalse("dy-secret" in ig)

        assertFalse(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Douyin, listOf("ttwid=guest1; s_v_web_id=guest2; passport_csrf_token=csrf12345678")))
        assertTrue(runCatching {
            YoutubeCookies.fromExternalWebViewCookies(
                BridgePlatform.Douyin,
                listOf("douyin.com" to "ttwid=guest1; s_v_web_id=guest2"),
            )
        }.isFailure)
        val authedDouyin = YoutubeCookies.fromExternalWebViewCookies(
            BridgePlatform.Douyin,
            listOf("douyin.com" to "ttwid=guest1; sessionid=dy_session_12345678"),
        )
        assertTrue("dy_session_12345678" in authedDouyin)
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Instagram, listOf("sessionid=1234567890%3Atoken")))
    }

    @Test fun newPlatformsParseCanonicalUrlsAndBandcampDefaultsToAudio() {
        val cases = listOf(
            "https://www.tiktok.com/@creator/video/7359099606373231907?k=1" to BridgePlatform.TikTok,
            "https://vm.tiktok.com/ZM8abc123/" to BridgePlatform.TikTok,
            "https://www.instagram.com/reels/C8AbCdEfGh1/" to BridgePlatform.Instagram,
            "https://www.twitch.tv/videos/2145678901" to BridgePlatform.Twitch,
            "https://clips.twitch.tv/AwkwardHelplessSalamanderSwiftRage" to BridgePlatform.Twitch,
            "https://nico.ms/sm9" to BridgePlatform.NicoNico,
            "https://old.reddit.com/r/videos/comments/1abc2de/title/" to BridgePlatform.Reddit,
            "https://player.vimeo.com/video/76979871" to BridgePlatform.Vimeo,
            "https://fb.watch/abCD1234ef/" to BridgePlatform.Facebook,
            "https://c418.bandcamp.com/track/sweden" to BridgePlatform.Bandcamp,
            "https://c418.bandcamp.com/album/minecraft-volume-alpha" to BridgePlatform.Bandcamp,
            "https://soundcloud.com/artist/sets/album-1" to BridgePlatform.SoundCloud,
            "https://www.douyin.com/note/7359099606373231908" to BridgePlatform.Douyin,
            "https://www.tiktok.com/@creator/photo/7359099606373231909" to BridgePlatform.TikTok,
            "https://www.pixiv.net/en/artworks/123456789" to BridgePlatform.Pixiv,
            "https://www.pixiv.net/member_illust.php?mode=medium&illust_id=123456789" to BridgePlatform.Pixiv,
        )
        for ((url, expectedPlatform) in cases) {
            val parsed = requireNotNull(BridgeLink.parse(url)) { "Failed to parse $url" }
            assertEquals(expectedPlatform, parsed.platform)
        }
        assertTrue(BridgePlatform.Bandcamp.audioOnly)
        assertTrue(BridgePlatform.Pixiv.supportsLoginSession)
        assertFalse(BridgePlatform.TikTok.audioOnly)

        val pixivCookies = YoutubeCookies.filterExternal(
            BridgePlatform.Pixiv,
            "# Netscape HTTP Cookie File\n.pixiv.net\tTRUE\t/\tTRUE\t0\tPHPSESSID\tpixiv-secret\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tforeign\n",
        )
        assertTrue("pixiv-secret" in pixivCookies)
        assertFalse("foreign" in pixivCookies)

        val osu = BridgeLink.parse("https://osu.ppy.sh/beatmapsets/1234567#osu/2567890")
        assertEquals(BridgePlatform.Osu, osu?.platform)
        assertEquals("https://osu.ppy.sh/beatmapsets/1234567", osu?.url)
        for (p in listOf(BridgePlatform.Osu, BridgePlatform.NicoNico, BridgePlatform.Facebook, BridgePlatform.TikTok, BridgePlatform.Twitch)) {
            assertTrue(p.supportsLoginSession)
        }
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Osu, listOf("osu_session=${"a".repeat(32)}")))
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.NicoNico, listOf("user_session=user_session_99_abcdef1234")))
        assertFalse(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.NicoNico, listOf("user_session=guest")))
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Facebook, listOf("c_user=100012345")))
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.TikTok, listOf("sessionid=abcdef1234567890")))
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Twitch, listOf("auth-token=tok1234567890")))

        assertEquals("peppy", PlatformProfileProbe.parseOsuHomeHtmlUsername("""<script id="json-current-user" type="application/json">{"id":2,"username":"peppy"}</script>"""))
        assertEquals("cookiezi", PlatformProfileProbe.parseOsuHomeHtmlUsername("""<div data-current-user="{&quot;username&quot;:&quot;cookiezi&quot;}"></div>"""))
        assertEquals("mrekk", PlatformProfileProbe.parseOsuHomeHtmlUsername("""<html><head><title>mrekk · player info | osu!</title></head></html>"""))
        assertEquals("nico_tester", PlatformProfileProbe.parseNicoNicoAccountUsername("""{"data":{"user":{"nickname":"nico_tester"}}}"""))
        assertEquals("@shroud", PlatformProfileProbe.parseTwitchUserCookie("""{"displayName":"Shroud","login":"shroud"}""", null))
        assertEquals("fallback_user", PlatformProfileProbe.parseTwitchUserCookie(null, "fallback_user"))

        assertEquals("@elonmusk", PlatformProfileProbe.parseXAccountUsername("""{"name":"Elon Musk","screen_name":"elonmusk"}"""))
        assertEquals("@alice", PlatformProfileProbe.normalizeXUsername("Alice (@alice)"))
        assertEquals(null, PlatformProfileProbe.cleanUsername("错误"))
        assertEquals(null, PlatformProfileProbe.cleanUsername("Error"))
        assertEquals("Jane Doe", PlatformProfileProbe.parseFacebookHtmlUsername("""["CurrentUserInitialData",[],{"USER_ID":"1000123","NAME":"Jane Doe","SHORT_NAME":"Jane"},270]"""))
        assertEquals(null, PlatformProfileProbe.parseFacebookHtmlUsername("""["CurrentUserInitialData",[],{"USER_ID":"0","NAME":"Guest"},270]"""))
        assertEquals("Insta User (@ig_demo)", PlatformProfileProbe.parseInstagramAccountUsername("""{"form_data":{"first_name":"Insta User","username":"ig_demo"}}"""))
        assertEquals("@ig_polaris", PlatformProfileProbe.parseInstagramHtmlUsername("""["PolarisViewer",[],{"data":{"username":"ig_polaris","full_name":""}},1]"""))
        assertEquals(null, PlatformProfileProbe.parseDouyinAccountUsername("""{"error_code":0,"data":{"is_login":false,"screen_name":"guest"}}"""))
        assertEquals("测试作者", PlatformProfileProbe.parseDouyinHtmlUsername("""<html><title>测试作者的抖音 - 抖音</title></html>"""))
        assertEquals("@yt_demo", PlatformProfileProbe.parseYoutubeHtmlUsername("""{"channelHandle":{"runs":[{"text":"@yt_demo"}]}}"""))
        assertEquals(
            "Selected Channel",
            PlatformProfileProbe.parseYoutubeAccountMenuUsername(
                ")]}'\n" + """{"items":[{"accountItemRenderer":{"accountName":{"simpleText":"Other"},"isSelected":false}},{"accountItemRenderer":{"accountName":{"simpleText":"Selected Channel"},"isSelected":true}}]}""",
            ),
        )
        assertEquals("@yt_mobile", PlatformProfileProbe.parseYoutubeHtmlUsername("""{"metadataParts":[{"text":{"content":"@yt_mobile"}}]}"""))
        assertEquals("My YT Page", PlatformProfileProbe.parseYoutubeHtmlUsername("""{"pageHeaderViewModel":{"avatar":{"a":1},"title":{"dynamicTextViewModel":{"text":{"content":"My YT Page"}}}}}"""))
        assertEquals("osu_nested", PlatformProfileProbe.parseOsuHomeHtmlUsername("""<div data-initial-data="{&quot;user&quot;:{&quot;username&quot;:&quot;osu_nested&quot;}}"></div>"""))
        assertEquals("WhiteCat", PlatformProfileProbe.parseOsuHomeHtmlUsername("""<html><head><title>WhiteCat · 玩家信息 | osu!</title></head></html>"""))
        assertEquals("vaxei", PlatformProfileProbe.parseOsuHomeHtmlUsername("""<meta property="og:title" content="vaxei · player info" />"""))
        assertEquals("4504101", PlatformProfileProbe.extractOsuUserIdFromHtml("""<a href="https://osu.ppy.sh/users/4504101" class="nav2__avatar js-current-user-avatar"></a>"""))
        assertEquals("7562902", PlatformProfileProbe.extractOsuUserIdFromUrl("https://osu.ppy.sh/users/7562902/osu"))
        val osuHomeScript = """<script>var currentUser = {"avatar_url":"https://a.ppy.sh/123456","country":{"code":"CN","name":"China"},"cover":{"custom_url":null,"url":"https://assets.ppy.sh/cover.jpg"},"id":123456,"is_active":true,"kudosu":{"total":0,"available":0},"username":"Cookiezi_CN"};</script>"""
        assertEquals("Cookiezi_CN", PlatformProfileProbe.parseOsuHomeHtmlUsername(osuHomeScript))
        assertEquals("123456", PlatformProfileProbe.extractOsuUserIdFromHtml(osuHomeScript))
    }

    @Test fun mainstreamPlatformsParseExtendedLinksAndContext() {
        // Douyin
        assertEquals("https://www.douyin.com/video/7359099606373231907", BridgeLink.parse("https://www.douyin.com/discover?modal_id=7359099606373231907")?.url)
        assertEquals("https://www.douyin.com/note/7359099606373231907", BridgeLink.parse("https://www.douyin.com/slides/7359099606373231907")?.url)
        assertEquals("https://www.douyin.com/video/7359099606373231907", BridgeLink.parse("https://www.iesdouyin.com/share/video/7359099606373231907/")?.url)
        assertEquals(listOf("https://www.douyin.com/video/7359099606373231907"), Links.supported("分享 https://www.iesdouyin.com/share/video/7359099606373231907/"))

        // Xiaohongshu
        val xhsProfile = BridgeLink.parse("https://www.xiaohongshu.com/user/profile/5f1234560000000001001234/$noteId?xsec_token=Tok_1&xsec_source=pc_user")
        assertEquals(noteUrl, xhsProfile?.url)
        assertEquals("$noteUrl?xsec_token=Tok_1&xsec_source=pc_user", xhsProfile?.requestUrl)
        assertEquals("https://xhslink.com/e/AbCdEf", BridgeLink.parse("https://xhslink.com/e/AbCdEf")?.url)

        // NicoNico
        assertEquals("https://www.nicovideo.jp/watch/12345678", BridgeLink.parse("https://m.nicovideo.jp/watch/12345678")?.url)
        assertEquals("https://www.nicovideo.jp/mylist/555666", BridgeLink.parse("https://www.nicovideo.jp/user/99/mylist/555666")?.url)
        assertEquals("https://www.nicovideo.jp/series/777888", BridgeLink.parse("https://www.nicovideo.jp/series/777888")?.url)

        // Reddit
        assertEquals("https://www.reddit.com/user/alice/comments/1abc2de", BridgeLink.parse("https://sh.reddit.com/u/alice/comments/1abc2de/title/")?.url)
        assertEquals("https://v.redd.it/xyz123456", BridgeLink.parse("https://v.redd.it/xyz123456")?.url)
        assertEquals("https://i.redd.it/abc12345.png", BridgeLink.parse("https://i.redd.it/abc12345.png")?.url)

        // Pixiv
        assertEquals("https://www.pixiv.net/artworks/12345678", BridgeLink.parse("https://touch.pixiv.net/zh-cn/artworks/12345678")?.url)
        assertEquals("https://www.pixiv.net/artworks/87654321", BridgeLink.parse("https://www.pixiv.net/i/87654321")?.url)
    }

    @Test fun redditBandcampSessionsDrmCopyCoverRefererAndNativeUgoiraGifEncoderWork() {
        assertTrue(BridgePlatform.Reddit.supportsLoginSession)
        assertTrue(BridgePlatform.Bandcamp.supportsLoginSession)
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Reddit, listOf("reddit_session=123456,2026-01-01,abcdef123456")))
        val guestPayload = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"sub":"t2_0","logged_in":false,"loid":"0001"}""".toByteArray(Charsets.UTF_8))
        val authPayload = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"sub":"t2_abc123","logged_in":true}""".toByteArray(Charsets.UTF_8))
        assertFalse(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Reddit, listOf("token_v2=eyJhbGciOiJIUzI1NiJ9.$guestPayload.sig")))
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Reddit, listOf("token_v2=eyJhbGciOiJIUzI1NiJ9.$authPayload.sig")))
        assertFalse(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Bandcamp, listOf("client_id=guest_client_1234")))
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Bandcamp, listOf("identity=7%09token_123456")))
        val bcVerify = YoutubeCookies.fromExternalWebViewCookies(
            BridgePlatform.Bandcamp,
            listOf("bandcamp.com" to "_fs_token=verified_token_1234"),
            webViewConfirmedLogin = true,
        )
        assertTrue("_fs_token" in bcVerify)
        assertEquals(BiliErrorKind.BandcampVerify, bridgeError(BridgePlatform.Bandcamp, "PlatformRestricted").kind)
        assertEquals("u/spez", PlatformProfileProbe.parseRedditMeJsonUsername("""{"name":"spez","id":"123"}"""))
        assertEquals("c418fan", PlatformProfileProbe.parseBandcampCollectionSummaryUsername("""{"collection_summary":{"username":"c418fan","url":"https://bandcamp.com/c418fan"}}"""))
        assertTrue("token=<redacted>" in AppDiagnosticsLog.sanitize("auth token=secret123 ok"))

        val drmMsg = bridgeError(BridgePlatform.Vimeo, "Protected").message.orEmpty()
        assertTrue("DRM" in drmMsg && "录屏" in drmMsg)

        assertEquals("https://www.pixiv.net/", externalCoverReferer("i.pximg.net"))
        assertEquals("https://www.xiaohongshu.com/", externalCoverReferer("sns-webpic-qc.xhscdn.com"))
        assertEquals(null, externalCoverReferer("i0.hdslb.com"))

        // Concat parsing skips ffmpeg's trailing duplicate frame
        val tmpDir = kotlin.io.path.createTempDirectory("bili-ugoira-kt-").toFile()
        try {
            val concat = java.io.File(tmpDir, "ugoira_concat.txt")
            concat.writeText("file 'f0.jpg'\nduration 0.0400\nfile 'f1.jpg'\nduration 0.0800\nfile 'f1.jpg'\n")
            val specs = UgoiraGifEncoder.parseConcatFile(concat)
            assertEquals(2, specs.size)
            assertEquals(40, specs[0].delayMs)
            assertEquals(80, specs[1].delayMs)
        } finally {
            tmpDir.deleteRecursively()
        }

        // Pure-Kotlin GIF89a encoder with >512 LZW codes
        val w = 48
        val h = 48
        val f1 = IntArray(w * h)
        val f2 = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                f1[y * w + x] = (0xFF shl 24) or ((x * 5) shl 16) or ((y * 5) shl 8) or ((x + y) * 2)
                f2[y * w + x] = (0xFF shl 24) or ((255 - x * 5) shl 16) or ((y * 5) shl 8) or ((x * 3 + y) % 255)
            }
        }
        val out = java.io.ByteArrayOutputStream()
        UgoiraGifEncoder.encodeRgbaFrames(
            listOf(UgoiraRgbaFrame(w, h, f1, 40), UgoiraRgbaFrame(w, h, f2, 80)),
            out,
        )
        val bytes = out.toByteArray()
        assertTrue(bytes.size > 1600)
        assertEquals("GIF89a", String(bytes, 0, 6, Charsets.US_ASCII))
        assertEquals(0x3B.toByte(), bytes.last())
        assertTrue("NETSCAPE2.0" in String(bytes, 0, 40, Charsets.US_ASCII))
    }
}
