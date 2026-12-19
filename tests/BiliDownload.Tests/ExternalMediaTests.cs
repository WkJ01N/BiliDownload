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

    private sealed class UnexpectedBiliRequests : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            throw new InvalidOperationException("External media must not route through BiliClient.");
    }
}
