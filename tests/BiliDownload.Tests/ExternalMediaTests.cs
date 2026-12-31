using System.Text;
using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class ExternalMediaTests
{
    private const string Note = "https://www.xiaohongshu.com/explore/65abcdefabcdefabcdef1234";

    [Theory]
    [InlineData("http://m.soundcloud.com/singer/one-track/?utm_source=share", "https://soundcloud.com/singer/one-track", BridgePlatform.SoundCloud)]
    [InlineData("https://on.soundcloud.com/ABCde123", "https://on.soundcloud.com/ABCde123", BridgePlatform.SoundCloud)]
    [InlineData("https://www.douyin.com/video/7563114321900000000?share=1", "https://www.douyin.com/video/7563114321900000000", BridgePlatform.Douyin)]
    [InlineData("https://v.douyin.com/X_t19/", "https://v.douyin.com/X_t19", BridgePlatform.Douyin)]
    [InlineData("https://xiaohongshu.com/discovery/item/65ABCDEFABCDEFABCDEF1234?track=1", Note, BridgePlatform.Xiaohongshu)]
    [InlineData("https://xhslink.com/a/qvDcOTX/?share=1", "https://xhslink.com/a/qvDcOTX", BridgePlatform.Xiaohongshu)]
    public void LinksRecognizeCanonicalPlatform(string input, string canonical, BridgePlatform platform)
    {
        var uri = Assert.Single(LinkParser.ExtractSupported($"分享 {input}。"));
        var link = Assert.IsType<ExternalMediaLink>(ExternalMediaLink.Parse(uri));
        Assert.Equal(canonical, link.Canonical);
        Assert.Equal(platform, link.Platform);
        Assert.Equal(platform == BridgePlatform.SoundCloud, link.AudioOnly);
        Assert.Equal([canonical], ClipboardPolicy.Links(input));
    }

    [Theory]
    [InlineData("https://soundcloud.com.evil.example/singer/track")]
    [InlineData("https://other.soundcloud.com/singer/track")]
    [InlineData("https://singer:password@soundcloud.com/singer/track")]
    [InlineData("https://www.douyin.com:8080/video/7563114321900000000")]
    [InlineData("https://www.douyin.com/user/123")]
    [InlineData("https://www.xiaohongshu.com/explore/not-a-hex-id")]
    [InlineData("https://xhslink.com/a/subpath/token")]
    public void RejectsUnrelatedAndCredentialedLinks(string input)
    {
        Assert.Null(ExternalMediaLink.Parse(input));
        Assert.Empty(LinkParser.ExtractSupported(input));
    }

    [Fact]
    public async Task SignedNoteDeduplicatesAndBackupOmitsShareContext()
    {
        var input = Note + "?utm_source=discard&xsec_token=bounded_share_context%3D%3D#fragment";
        var expected = Note + "?xsec_token=bounded_share_context==";
        Assert.Equal([expected], ClipboardPolicy.Links(Note + "\n" + input));
        using var text = new MemoryStream(Encoding.UTF8.GetBytes(Note + "\n" + input));
        Assert.Equal([expected], await PortableLinkImport.ReadAsync(text));
        Assert.Equal(Note, ExternalMediaLink.Parse(input)!.Canonical);
        Assert.Equal(expected, ExternalMediaLink.Parse(input + "&xsec_token=another")!.SourceUrl); // Fragment does not introduce a token.
        Assert.Null(ExternalMediaLink.Parse(Note + "?xsec_token=first&xsec_token=second")!.SourceUrl);
        Assert.Null(ExternalMediaLink.Parse(Note + "?xsec_token=%00")!.SourceUrl);

        using var json = JsonDocument.Parse($$"""{"id":"65abcdefabcdefabcdef1234","title":"作品","url":"{{Note}}"}""");
        var item = MediaRouter.ExternalItem(json.RootElement, ExternalMediaLink.Parse(input)!);
        Assert.Equal(expected, item.ExternalSourceUrl);
        Assert.Equal(Note, item.CanonicalPageUrl());
        Assert.True(item.UsesBridge);
        var task = new DownloadTaskData(Guid.NewGuid(), item, 720, "local-path");
        Assert.Equal(QueuePlatform.Xiaohongshu, QueueFilter.PlatformOf(task));
        Assert.True(new QueueFilter("作品", QueuePlatform.Xiaohongshu).Matches(task));

        var restored = JsonSerializer.Deserialize<DownloadTaskData>(JsonSerializer.Serialize(task));
        Assert.Equal(item, restored!.Item);
        var backup = PortableBackup.Create(new("local-path"), [task]);
        Assert.Equal([Note], backup.PendingLinks);
        await using var output = new MemoryStream();
        await backup.WriteAsync(output);
        Assert.DoesNotContain("xsec_token", Encoding.UTF8.GetString(output.ToArray()));
    }

    [Fact]
    public void BridgeSoundCloudMetadataSuppliesTagsAndNaming()
    {
        using var fixture = JsonDocument.Parse("""
            {"id":"123456","title":"Sky","url":"https://soundcloud.com/singer/track","cover":"https://i1.sndcdn.com/art.jpg",
             "artist":"Singer","album":"Album","trackTitle":"Track title",
             "variants":[{"format":"http_mp3","codec":"MP3","bitrate":128,"mixed":false,"container":"mp3"}]}
            """);
        var item = MediaRouter.ExternalItem(fixture.RootElement, ExternalMediaLink.Parse("https://on.soundcloud.com/ABCdef")!);
        var track = Assert.Single(AudioMedia.YoutubeTracks(fixture.RootElement));
        Assert.Equal("soundcloud:123456", item.Id);
        Assert.Equal("https://soundcloud.com/singer/track", item.CanonicalPageUrl());
        Assert.Null(item.YoutubeId);
        Assert.True(item.Music);
        Assert.Equal(new("Track title", "Singer", "Album", "https://i1.sndcdn.com/art.jpg"), item.SourceTags);
        Assert.Equal(item.SourceTags, track.Tags);
        Assert.Equal("Singer - Sky.mp3", FileNaming.Render(item, extension: track.Extension));
        Assert.Equal("SoundCloud - Album - MP3 128k.mp3", FileNaming.Render(item, "{platform} - {album} - {quality}",
            extension: track.Extension, audio: new(track)));
        Assert.Equal(QueuePlatform.SoundCloud, QueueFilter.PlatformOf(new(Guid.NewGuid(), item, 0, "local-path")));
    }

    [Fact]
    public async Task RouterUsesBridgeAndReturnsLocalizedErrors()
    {
        using var bili = new BiliClient(new UnexpectedBiliRequests());
        var calls = 0;
        var engine = new YoutubeEngine(() => { calls++; return null; }, "", () => throw new InvalidOperationException("unexpected session"));
        var router = new MediaRouter(bili, engine, () => false);
        var failure = await Assert.ThrowsAsync<BiliException>(() => router.ResolveAsync("https://v.douyin.com/publicShare/"));
        Assert.Equal(BiliErrorKind.YoutubeComponent, failure.Kind);
        Assert.Contains("抖音", failure.Message);
        Assert.Equal(1, calls);
        Assert.Contains("要求登录或验证", YoutubeEngine.ExternalFailure(BridgePlatform.Xiaohongshu, "PlatformLogin").Message);
        Assert.Contains("抖音 风控", YoutubeEngine.ExternalFailure(BridgePlatform.Douyin, "PlatformRestricted").Message);
    }

    [Fact]
    public async Task RouterCarriesSignedSourceAndExpectedIdIntoVideoFetch()
    {
        using var bili = new BiliClient(new UnexpectedBiliRequests());
        var requests = new List<(JsonElement Request, string? Work)>();
        using var inspection = JsonDocument.Parse($$"""
            {"id":"65abcdefabcdefabcdef1234","title":"作品","url":"{{Note}}","artist":"作者",
             "variants":[{"format":"avc1","height":720,"bytes":5432100}]}
            """);
        using var fetched = JsonDocument.Parse("""{"audio":false,"height":720,"format":"avc1"}""");
        var router = new MediaRouter(bili, () => false, (request, _, work, _, _) =>
        {
            var json = JsonSerializer.SerializeToElement(request);
            requests.Add((json, work));
            return Task.FromResult((json.Str("op") == "fetch" ? fetched : inspection).RootElement.Clone());
        });
        var source = Note + "?xsec_token=context=";
        var catalog = Assert.Single(await router.ResolveAsync(Note + "?xsec_token=context%3D&tracking=discard"));
        var item = Assert.Single(catalog.Items);
        Assert.Equal("作者", item.PartTitle);
        Assert.Equal(item.Id, catalog.TargetItemId);
        Assert.Equal(720, Assert.Single(catalog.InitialVariants!).Height);
        var task = new DownloadTaskData(Guid.NewGuid(), item, 720, "local-directory", FormatId: "avc1");
        var download = await router.FetchAsync(task, "mock-work", _ => {}, CancellationToken.None);
        Assert.Equal(Path.Combine("mock-work", "video.track"), Assert.Single(download.Video));
        Assert.Equal(720, download.Quality);
        Assert.Null(download.Audio);

        Assert.Equal(2, requests.Count);
        Assert.All(requests, request =>
        {
            Assert.Equal("xiaohongshu", request.Request.Str("platform"));
            Assert.Equal(source, request.Request.Str("url"));
            Assert.Equal("video", request.Request.Str("mode"));
        });
        Assert.Equal(JsonValueKind.Null, requests[0].Request.GetProperty("id").ValueKind);
        Assert.Equal("fetch", requests[1].Request.Str("op"));
        Assert.Equal("65abcdefabcdefabcdef1234", requests[1].Request.Str("id"));
        Assert.Equal("avc1", requests[1].Request.Str("format"));
        Assert.Equal(720, requests[1].Request.Num("height"));
        Assert.Equal("mock-work", requests[1].Work);
    }

    [Fact]
    public void PreviousTaskModelsStillDeserialize()
    {
        var youtube = JsonSerializer.Deserialize<MediaItem>("""{"Id":"yt:123","Title":"Title","YoutubeId":"dQw4w9WgXcQ","Music":false}""")!;
        Assert.Null(youtube.ExternalPlatform);
        Assert.Null(youtube.ExternalSourceUrl);
        Assert.True(youtube.UsesBridge);
        Assert.Equal("https://www.youtube.com/watch?v=dQw4w9WgXcQ", youtube.CanonicalPageUrl());
    }

    [Fact]
    public void ExternalCookiesEnforcePerPlatformDomainIsolation()
    {
        var mixed = string.Join('\n', [
            "# Netscape HTTP Cookie File",
            ".youtube.com\tTRUE\t/\tTRUE\t0\tSID\tyt-secret",
            ".douyin.com\tTRUE\t/\tTRUE\t0\tsessionid\tdy-secret",
            ".xiaohongshu.com\tTRUE\t/\tTRUE\t0\tweb_session\txhs-secret",
            ".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\tig-secret",
        ]);
        var dy = YoutubeCookies.FilterExternal(BridgePlatform.Douyin, mixed);
        Assert.Contains("dy-secret", dy);
        Assert.DoesNotContain("yt-secret", dy);
        Assert.DoesNotContain("xhs-secret", dy);
        Assert.DoesNotContain("ig-secret", dy);

        var xhs = YoutubeCookies.FilterExternal(BridgePlatform.Xiaohongshu, mixed);
        Assert.Contains("xhs-secret", xhs);
        Assert.DoesNotContain("dy-secret", xhs);

        var ig = YoutubeCookies.FilterExternal(BridgePlatform.Instagram, mixed);
        Assert.Contains("ig-secret", ig);
        Assert.DoesNotContain("dy-secret", ig);

        Assert.Throws<BiliException>(() => YoutubeCookies.FilterExternal(BridgePlatform.Vimeo, mixed));

        var browser = new[]
        {
            new BrowserCookie(".douyin.com", "/", true, true, 0, "ttwid", "guest-ttwid"),
            new BrowserCookie(".douyin.com", "/", true, true, 0, "s_v_web_id", "guest-sv"),
            new BrowserCookie(".douyin.com", "/", true, false, 0, "passport_csrf_token", "guest-csrf-123456"),
        };
        Assert.False(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Douyin, browser));
        Assert.Throws<BiliException>(() => YoutubeCookies.FromExternalBrowserCookies(BridgePlatform.Douyin, browser));

        var authedBrowser = browser.Append(new BrowserCookie(".douyin.com", "/", true, true, 0, "sessionid", "dy-session-token-123")).ToArray();
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Douyin, authedBrowser));
        var authedNetscape = YoutubeCookies.FromExternalBrowserCookies(BridgePlatform.Douyin, authedBrowser);
        Assert.Contains("dy-session-token-123", authedNetscape);

        Assert.Throws<BiliException>(() => YoutubeCookies.FromExternalBrowserCookies(BridgePlatform.Instagram, browser));
    }

    [Fact]
    public void BandcampIsRecognizedAsAudioOnlyExternalPlatform()
    {
        var link = ExternalMediaLink.Parse("https://c418.bandcamp.com/track/sweden?from=copy");
        Assert.NotNull(link);
        Assert.Equal(BridgePlatform.Bandcamp, link!.Platform);
        Assert.True(link.AudioOnly);
        Assert.Equal("https://c418.bandcamp.com/track/sweden", link.Canonical);

        var album = ExternalMediaLink.Parse("https://c418.bandcamp.com/album/minecraft-volume-alpha");
        Assert.NotNull(album);
        Assert.Equal(BridgePlatform.Bandcamp, album!.Platform);
        Assert.True(album.AudioOnly);
    }

    [Fact]
    public void PixivAndGalleryLinksAndCookiesAreSupported()
    {
        var art = ExternalMediaLink.Parse("https://www.pixiv.net/en/artworks/123456789?ref=share");
        Assert.NotNull(art);
        Assert.Equal(BridgePlatform.Pixiv, art!.Platform);
        Assert.Equal("https://www.pixiv.net/artworks/123456789", art.Canonical);
        Assert.True(ExternalMediaLink.SupportsLoginSession(BridgePlatform.Pixiv));

        var legacy = ExternalMediaLink.Parse("https://www.pixiv.net/member_illust.php?mode=medium&illust_id=987654");
        Assert.Equal("https://www.pixiv.net/artworks/987654", legacy?.Canonical);

        var douyinNote = ExternalMediaLink.Parse("https://www.douyin.com/note/7359099606373231908");
        Assert.Equal(BridgePlatform.Douyin, douyinNote?.Platform);

        var tiktokPhoto = ExternalMediaLink.Parse("https://www.tiktok.com/@creator/photo/7359099606373231909");
        Assert.Equal(BridgePlatform.TikTok, tiktokPhoto?.Platform);

        var scSet = ExternalMediaLink.Parse("https://soundcloud.com/artist/sets/album-1");
        Assert.Equal(BridgePlatform.SoundCloud, scSet?.Platform);

        var pixivCookies = YoutubeCookies.FilterExternal(BridgePlatform.Pixiv,
            "# Netscape HTTP Cookie File\n.pixiv.net\tTRUE\t/\tTRUE\t0\tPHPSESSID\t123_abc\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tbad\n");
        Assert.Contains("123_abc", pixivCookies);
        Assert.DoesNotContain("bad", pixivCookies);
    }

    [Fact]
    public void Mp4FrameRateProbeReadsExactStandardAndNon30FrameRates()
    {
        static byte[] Box(string type, byte[] content)
        {
            var buf = new byte[8 + content.Length];
            System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(buf, (uint)buf.Length);
            System.Text.Encoding.ASCII.GetBytes(type, buf.AsSpan(4, 4));
            content.CopyTo(buf, 8);
            return buf;
        }
        static byte[] Concat(params byte[][] parts)
        {
            var total = parts.Sum(p => p.Length);
            var outBuf = new byte[total];
            var offset = 0;
            foreach (var p in parts) { p.CopyTo(outBuf, offset); offset += p.Length; }
            return outBuf;
        }
        static MemoryStream BuildMp4(uint timescale, uint sampleCount, uint sampleDelta)
        {
            var mdhd = new byte[24];
            System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(mdhd.AsSpan(12, 4), timescale);
            var hdlr = new byte[16];
            System.Text.Encoding.ASCII.GetBytes("vide", hdlr.AsSpan(8, 4));
            var stts = new byte[16];
            System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(stts.AsSpan(4, 4), 1);
            System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(stts.AsSpan(8, 4), sampleCount);
            System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(stts.AsSpan(12, 4), sampleDelta);
            var moov = Box("moov", Box("trak", Box("mdia", Concat(
                Box("mdhd", mdhd),
                Box("hdlr", hdlr),
                Box("minf", Box("stbl", Box("stts", stts)))))));
            return new MemoryStream(moov);
        }

        Assert.True(Mp4FrameRateProbe.TryReadVideoFrameRate(BuildMp4(24000, 1200, 1001), out var n23, out var d23));
        Assert.Equal((24000u, 1001u), (n23, d23));

        Assert.True(Mp4FrameRateProbe.TryReadVideoFrameRate(BuildMp4(60000, 3600, 1000), out var n60, out var d60));
        Assert.Equal((60u, 1u), (n60, d60));

        Assert.True(Mp4FrameRateProbe.TryReadVideoFrameRate(BuildMp4(24000, 240, 1000), out var n24, out var d24));
        Assert.Equal((24u, 1u), (n24, d24));
    }

    [Fact]
    public void OsuAndFiveAdditionalLoginPlatformsValidateAuthCookiesAndParseUsernames()
    {
        var osuParsed = ExternalMediaLink.Parse(new Uri("https://osu.ppy.sh/beatmapsets/1234567#osu/2567890"));
        Assert.NotNull(osuParsed);
        Assert.Equal(BridgePlatform.Osu, osuParsed!.Platform);
        Assert.Equal("https://osu.ppy.sh/beatmapsets/1234567", osuParsed.Canonical);

        foreach (var p in new[] { BridgePlatform.Osu, BridgePlatform.NicoNico, BridgePlatform.Facebook, BridgePlatform.TikTok, BridgePlatform.Twitch })
            Assert.True(ExternalMediaLink.SupportsLoginSession(p));

        var osuCookies = YoutubeCookies.FilterExternal(BridgePlatform.Osu,
            "# Netscape HTTP Cookie File\nosu.ppy.sh\tFALSE\t/\tTRUE\t0\tosu_session\t" + new string('a', 32) + "\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tforeign\n");
        Assert.Contains("osu_session", osuCookies);
        Assert.DoesNotContain("foreign", osuCookies);

        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.NicoNico,
            [new BrowserCookie(".nicovideo.jp", "/", true, true, 0, "user_session", "user_session_12345_abcdef123456")]));
        Assert.False(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.NicoNico,
            [new BrowserCookie(".nicovideo.jp", "/", true, true, 0, "user_session", "guest")]));
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Facebook,
            [new BrowserCookie(".facebook.com", "/", true, false, 0, "c_user", "100012345678")]));
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.TikTok,
            [new BrowserCookie(".tiktok.com", "/", true, true, 0, "sessionid", "abcdef1234567890")]));
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Twitch,
            [new BrowserCookie(".twitch.tv", "/", true, true, 0, "auth-token", "tok1234567890")]));

        Assert.Equal("peppy", PlatformProfileProbe.ParseOsuHomeHtmlUsername("""<script id="json-current-user" type="application/json">{"id":2,"username":"peppy"}</script>"""));
        Assert.Equal("cookiezi", PlatformProfileProbe.ParseOsuHomeHtmlUsername("""<div data-current-user="{&quot;username&quot;:&quot;cookiezi&quot;}"></div>"""));
        Assert.Equal("mrekk", PlatformProfileProbe.ParseOsuHomeHtmlUsername("""<html><head><title>mrekk · player info | osu!</title></head></html>"""));
        Assert.Equal("nico_tester", PlatformProfileProbe.ParseNicoNicoAccountUsername("""{"data":{"user":{"nickname":"nico_tester"}}}"""));
        Assert.Equal("@shroud", PlatformProfileProbe.ParseTwitchUserCookie("""{"displayName":"Shroud","login":"shroud"}""", null));
        Assert.Equal("fallback_user", PlatformProfileProbe.ParseTwitchUserCookie(null, "fallback_user"));

        Assert.Equal("@elonmusk", PlatformProfileProbe.ParseXAccountUsername("""{"name":"Elon Musk","screen_name":"elonmusk"}"""));
        Assert.Equal("@alice", PlatformProfileProbe.NormalizeXUsername("Alice (@alice)"));
        Assert.Null(PlatformProfileProbe.CleanUsername("错误"));
        Assert.Null(PlatformProfileProbe.CleanUsername("Error"));
        Assert.Equal("Jane Doe", PlatformProfileProbe.ParseFacebookHtmlUsername("""["CurrentUserInitialData",[],{"USER_ID":"1000123","NAME":"Jane Doe","SHORT_NAME":"Jane"},270]"""));
        Assert.Null(PlatformProfileProbe.ParseFacebookHtmlUsername("""["CurrentUserInitialData",[],{"USER_ID":"0","NAME":"Guest"},270]"""));
        Assert.Equal("Insta User (@ig_demo)", PlatformProfileProbe.ParseInstagramAccountUsername("""{"form_data":{"first_name":"Insta User","username":"ig_demo"}}"""));
        Assert.Equal("@ig_polaris", PlatformProfileProbe.ParseInstagramHtmlUsername("""["PolarisViewer",[],{"data":{"username":"ig_polaris","full_name":""}},1]"""));
        Assert.Null(PlatformProfileProbe.ParseDouyinAccountUsername("""{"error_code":0,"data":{"is_login":false,"screen_name":"guest"}}"""));
        Assert.Equal("测试作者", PlatformProfileProbe.ParseDouyinHtmlUsername("""<html><title>测试作者的抖音 - 抖音</title></html>"""));
        Assert.Equal("@yt_demo", PlatformProfileProbe.ParseYoutubeHtmlUsername("""{"channelHandle":{"runs":[{"text":"@yt_demo"}]}}"""));
        Assert.Equal("Selected Channel", PlatformProfileProbe.ParseYoutubeAccountMenuUsername(
            ")]}'\n" + """{"items":[{"accountItemRenderer":{"accountName":{"simpleText":"Other"},"isSelected":false}},{"accountItemRenderer":{"accountName":{"simpleText":"Selected Channel"},"isSelected":true}}]}"""));
        Assert.Equal("@yt_mobile", PlatformProfileProbe.ParseYoutubeHtmlUsername("""{"metadataParts":[{"text":{"content":"@yt_mobile"}}]}"""));
        Assert.Equal("My YT Page", PlatformProfileProbe.ParseYoutubeHtmlUsername("""{"pageHeaderViewModel":{"avatar":{"a":1},"title":{"dynamicTextViewModel":{"text":{"content":"My YT Page"}}}}}"""));
        Assert.Equal("osu_nested", PlatformProfileProbe.ParseOsuHomeHtmlUsername("""<div data-initial-data="{&quot;user&quot;:{&quot;username&quot;:&quot;osu_nested&quot;}}"></div>"""));
        Assert.Equal("WhiteCat", PlatformProfileProbe.ParseOsuHomeHtmlUsername("""<html><head><title>WhiteCat · 玩家信息 | osu!</title></head></html>"""));
        Assert.Equal("vaxei", PlatformProfileProbe.ParseOsuHomeHtmlUsername("""<meta property="og:title" content="vaxei · player info" />"""));
        Assert.Equal("4504101", PlatformProfileProbe.ExtractOsuUserIdFromHtml("""<a href="https://osu.ppy.sh/users/4504101" class="nav2__avatar js-current-user-avatar"></a>"""));
        Assert.Equal("7562902", PlatformProfileProbe.ExtractOsuUserIdFromUrl(new Uri("https://osu.ppy.sh/users/7562902/osu")));
        var osuHomeScript = """<script>var currentUser = {"avatar_url":"https://a.ppy.sh/123456","country":{"code":"CN","name":"China"},"cover":{"custom_url":null,"url":"https://assets.ppy.sh/cover.jpg"},"id":123456,"is_active":true,"kudosu":{"total":0,"available":0},"username":"Cookiezi_CN"};</script>""";
        Assert.Equal("Cookiezi_CN", PlatformProfileProbe.ParseOsuHomeHtmlUsername(osuHomeScript));
        Assert.Equal("123456", PlatformProfileProbe.ExtractOsuUserIdFromHtml(osuHomeScript));
    }

    [Fact]
    public void MainstreamPlatformsParseExtendedLinkFormsAndContext()
    {
        // Douyin: modal_id, slides, iesdouyin/m.douyin direct paste
        var dyModal = ExternalMediaLink.Parse("https://www.douyin.com/discover?modal_id=7563114321900000000");
        Assert.Equal(BridgePlatform.Douyin, dyModal?.Platform);
        Assert.Equal("https://www.douyin.com/video/7563114321900000000", dyModal?.Canonical);

        var dySlides = ExternalMediaLink.Parse("https://www.douyin.com/slides/7563114321900000000");
        Assert.Equal("https://www.douyin.com/note/7563114321900000000", dySlides?.Canonical);

        var dyIes = ExternalMediaLink.Parse("https://www.iesdouyin.com/share/video/7563114321900000000/");
        Assert.Equal("https://www.douyin.com/video/7563114321900000000", dyIes?.Canonical);
        Assert.Single(LinkParser.ExtractSupported("分享 https://www.iesdouyin.com/share/video/7563114321900000000/"));

        // Xiaohongshu: user profile note, xhslink/e, xsec_token + xsec_source preserved
        var xhsProfile = ExternalMediaLink.Parse("https://www.xiaohongshu.com/user/profile/5f1234560000000001001234/65abcdefabcdefabcdef1234?xsec_token=Tok_1&xsec_source=pc_user");
        Assert.Equal(Note, xhsProfile?.Canonical);
        Assert.Equal(Note + "?xsec_token=Tok_1&xsec_source=pc_user", xhsProfile?.SourceUrl);
        Assert.Equal("https://xhslink.com/e/AbCdEf", ExternalMediaLink.Parse("https://xhslink.com/e/AbCdEf")?.Canonical);

        // NicoNico: m.nicovideo.jp, numeric watch, mylist, series
        Assert.Equal("https://www.nicovideo.jp/watch/12345678", ExternalMediaLink.Parse("https://m.nicovideo.jp/watch/12345678")?.Canonical);
        Assert.Equal("https://www.nicovideo.jp/mylist/555666", ExternalMediaLink.Parse("https://www.nicovideo.jp/user/99/mylist/555666")?.Canonical);
        Assert.Equal("https://www.nicovideo.jp/series/777888", ExternalMediaLink.Parse("https://www.nicovideo.jp/series/777888")?.Canonical);

        // Reddit: sh.reddit.com, /u/ & /user/, v.redd.it, i.redd.it
        Assert.Equal("https://www.reddit.com/user/alice/comments/1abc2de", ExternalMediaLink.Parse("https://sh.reddit.com/u/alice/comments/1abc2de/title/")?.Canonical);
        Assert.Equal("https://v.redd.it/xyz123456", ExternalMediaLink.Parse("https://v.redd.it/xyz123456")?.Canonical);
        Assert.Equal("https://i.redd.it/abc12345.png", ExternalMediaLink.Parse("https://i.redd.it/abc12345.png")?.Canonical);

        // Pixiv: touch.pixiv.net, /zh-cn/artworks/, /i/<id>
        Assert.Equal("https://www.pixiv.net/artworks/12345678", ExternalMediaLink.Parse("https://touch.pixiv.net/zh-cn/artworks/12345678")?.Canonical);
        Assert.Equal("https://www.pixiv.net/artworks/87654321", ExternalMediaLink.Parse("https://www.pixiv.net/i/87654321")?.Canonical);
    }

    [Fact]
    public void RedditAndBandcampSessionsDrmCopyAndNativeUgoiraGifEncoderWork()
    {
        Assert.True(ExternalMediaLink.SupportsLoginSession(BridgePlatform.Reddit));
        Assert.True(ExternalMediaLink.SupportsLoginSession(BridgePlatform.Bandcamp));

        var redditCookies = YoutubeCookies.FilterExternal(BridgePlatform.Reddit,
            "# Netscape HTTP Cookie File\n.reddit.com\tTRUE\t/\tTRUE\t0\treddit_session\t123456,2026-01-01,abcdef123456\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tforeign\n");
        Assert.Contains("123456,2026-01-01,abcdef123456", redditCookies);
        Assert.DoesNotContain("foreign", redditCookies);
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Reddit,
            [new BrowserCookie(".reddit.com", "/", true, true, 0, "reddit_session", "123456,2026-01-01,abcdef123456")]));
        // Anonymous Reddit guest token_v2 (logged_in=false or sub=t2_0) must NOT be treated as logged in
        var guestJwtPayload = Convert.ToBase64String(System.Text.Encoding.UTF8.GetBytes("""{"sub":"t2_0","logged_in":false,"loid":"0001"}""")).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        var authJwtPayload = Convert.ToBase64String(System.Text.Encoding.UTF8.GetBytes("""{"sub":"t2_abc123","logged_in":true}""")).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        Assert.False(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Reddit,
            [new BrowserCookie(".reddit.com", "/", true, true, 0, "token_v2", $"eyJhbGciOiJIUzI1NiJ9.{guestJwtPayload}.sig")]));
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Reddit,
            [new BrowserCookie(".reddit.com", "/", true, true, 0, "token_v2", $"eyJhbGciOiJIUzI1NiJ9.{authJwtPayload}.sig")]));
        // Bandcamp strict login requires identity cookie; human-verification cookies are accepted via webViewConfirmedLogin
        Assert.False(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Bandcamp,
            [new BrowserCookie(".bandcamp.com", "/", true, true, 0, "client_id", "guest_client_1234")]));
        Assert.True(YoutubeCookies.HasExternalAuthCookies(BridgePlatform.Bandcamp,
            [new BrowserCookie(".bandcamp.com", "/", true, true, 0, "identity", "7%09token_123456")]));
        var bcVerify = YoutubeCookies.FromExternalBrowserCookies(BridgePlatform.Bandcamp,
            [new BrowserCookie(".bandcamp.com", "/", true, true, 0, "_fs_token", "verified_token_1234")],
            webViewConfirmedLogin: true);
        Assert.Contains("_fs_token", bcVerify);
        Assert.Equal(BiliErrorKind.BandcampVerify, YoutubeEngine.ExternalFailure(BridgePlatform.Bandcamp, "PlatformRestricted").Kind);
        Assert.Equal("u/spez", PlatformProfileProbe.ParseRedditMeJsonUsername("""{"name":"spez","id":"123"}"""));
        Assert.Equal("c418fan", PlatformProfileProbe.ParseBandcampCollectionSummaryUsername("""{"collection_summary":{"username":"c418fan","url":"https://bandcamp.com/c418fan"}}"""));
        Assert.Contains("token=<redacted>", AppDiagnosticsLog.Sanitize("auth token=secret123 ok"));

        var drmError = YoutubeEngine.ExternalFailure(BridgePlatform.Vimeo, "Protected");
        Assert.Contains("DRM", drmError.Message);
        Assert.Contains("录屏", drmError.Message);

        // Native Ugoira concat parsing (ignores ffmpeg trailing duplicate frame)
        var tmpDir = Path.Combine(Path.GetTempPath(), "bili-ugoira-test-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(tmpDir);
        try
        {
            var concatPath = Path.Combine(tmpDir, "ugoira_concat.txt");
            File.WriteAllText(concatPath, "file 'f0.jpg'\nduration 0.0400\nfile 'f1.jpg'\nduration 0.0800\nfile 'f1.jpg'\n");
            var specs = UgoiraGifEncoder.ParseConcatFile(concatPath);
            Assert.Equal(2, specs.Count);
            Assert.Equal(40, specs[0].DelayMs);
            Assert.Equal(80, specs[1].DelayMs);
        }
        finally { Directory.Delete(tmpDir, recursive: true); }

        // Native Ugoira GIF89a encoding across multiple frames with rich colors (>512 LZW codes)
        var w = 48;
        var h = 48;
        var frame1 = new byte[w * h * 4];
        var frame2 = new byte[w * h * 4];
        for (var y = 0; y < h; y++)
        {
            for (var x = 0; x < w; x++)
            {
                var off = (y * w + x) * 4;
                frame1[off] = (byte)(x * 5);
                frame1[off + 1] = (byte)(y * 5);
                frame1[off + 2] = (byte)((x + y) * 2);
                frame1[off + 3] = 255;

                frame2[off] = (byte)(255 - x * 5);
                frame2[off + 1] = (byte)(y * 5);
                frame2[off + 2] = (byte)((x * 3 + y) % 255);
                frame2[off + 3] = 255;
            }
        }
        using var gifStream = new MemoryStream();
        UgoiraGifEncoder.EncodeRgbaFrames(
            [new UgoiraRgbaFrame(w, h, frame1, 40), new UgoiraRgbaFrame(w, h, frame2, 80)],
            gifStream);
        var bytes = gifStream.ToArray();
        Assert.True(bytes.Length > 1600);
        Assert.Equal("GIF89a", System.Text.Encoding.ASCII.GetString(bytes, 0, 6));
        Assert.Equal((byte)0x3B, bytes[^1]);
        Assert.Contains("NETSCAPE2.0", System.Text.Encoding.ASCII.GetString(bytes, 0, 40));
    }

    private sealed class UnexpectedBiliRequests : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            throw new InvalidOperationException("External media must not route through BiliClient.");
    }
}
