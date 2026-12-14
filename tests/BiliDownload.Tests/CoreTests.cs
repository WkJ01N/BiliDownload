using BiliDownload.Core;
using Microsoft.Data.Sqlite;
using System.Net;
using System.Net.Http.Headers;
using System.Text.Json;
using Xunit;

namespace BiliDownload.Tests;

public sealed class CoreTests
{
    [Theory]
    [InlineData("【视频】 https://b23.tv/abcd。", "b23.tv")]
    [InlineData("【觉醒了前世记忆-哔哩哔哩】 https://bili2233.cn/gM621C5", "bili2233.cn")]
    [InlineData("分享 https://bili22.cn/abc", "bili22.cn")]
    [InlineData("分享 https://bili23.cn/abc", "bili23.cn")]
    [InlineData("分享 https://bili33.cn/abc", "bili33.cn")]
    [InlineData("分享 https://acg.tv/av123", "acg.tv")]
    [InlineData("https://www.bilibili.com/video/BV1xx411c7mD?p=2", "www.bilibili.com")]
    [InlineData("BV1xx411c7mD", "www.bilibili.com")]
    public void ExtractsShareText(string text, string host) => Assert.Equal(host, Assert.Single(LinkParser.Extract(text)).Host);
    [Theory]
    [InlineData("https://bilibili.com.attacker.test/video/BV1xx411c7mD")]
    [InlineData("https://bili2233.cn.attacker.test/gM621C5")]
    [InlineData("https://b23.tv:1234/x")]
    [InlineData("https://bili2233.cn:1234/gM621C5")]
    [InlineData("https://example.com")]
    [InlineData("不是链接")]
    public void RejectsUnsupportedLinks(string text) => Assert.Empty(LinkParser.Extract(text));
    [Fact] public void DeduplicatesLinks() => Assert.Single(LinkParser.Extract("https://b23.tv/a https://b23.tv/a"));
    [Fact] public void SanitizesNames() => Assert.Equal("a_b_c_", LinkParser.SafeName("a/b:c?."));
    [Fact] public void WbiMatchesPublishedVector()
    {
        var values = new Dictionary<string, string> { ["foo"] = "114", ["bar"] = "514", ["zab"] = "1919810" };
        Assert.Equal("bar=514&foo=114&wts=1702204169&zab=1919810&w_rid=8f6f2b5b3d485fe1886cec6a0be8c5d4",
            WbiSigner.Sign(values, "7cd084941338484aae1ad9425b84077c", "4932caff0ff746eab6f01bf08b70ac45", 1702204169));
    }
    [Fact] public void FiltersOutIncompatibleCodecs()
    {
        using var doc = JsonDocument.Parse("""{"dash":{"video":[{"id":80,"height":1080,"codecid":7},{"id":120,"height":2160,"codecid":12}]}}""");
        Assert.Equal(80, Assert.Single(BiliClient.Variants(doc.RootElement)).Quality);
    }
    [Fact] public void RejectsMissingVideo()
    {
        using var doc = JsonDocument.Parse("{}"); Assert.Throws<BiliException>(() => BiliClient.Variants(doc.RootElement));
    }
    [Fact] public async Task StoreRoundTripsTasks()
    {
        var directory = Temp();
        try
        {
            var store = new TaskStore(directory); var item = TaskItem(directory);
            await store.SaveAsync(item); await store.SaveAsync(item with { State = DownloadState.Paused });
            Assert.Equal(DownloadState.Paused, Assert.Single(store.Load()).State);
        }
        finally { Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools(); Directory.Delete(directory, true); }
    }

    [Fact]
    public async Task StoreKeepsPreUpgradeTasksInTheExistingDatabase()
    {
        var directory = Temp();
        var id = Guid.NewGuid();
        try
        {
            var database = new SqliteConnectionStringBuilder { DataSource = Path.Combine(directory, "tasks.db") };
            using (var fixture = new SqliteConnection(database.ToString()))
            {
                fixture.Open();
                using var insert = fixture.CreateCommand();
                insert.CommandText = """
                    CREATE TABLE tasks (id TEXT PRIMARY KEY, data TEXT NOT NULL);
                    INSERT INTO tasks (id, data) VALUES ($id, $data);
                    """;
                insert.Parameters.AddWithValue("$id", id.ToString());
                insert.Parameters.AddWithValue("$data", $$"""
                    {
                      "Id": "{{id}}",
                      "Item": {
                        "Id": "ne:42", "Title": "旧版歌曲", "PartTitle": "旧版歌手", "Cover": "",
                        "Kind": 0, "Aid": 0, "Bvid": "", "Cid": 0, "EpisodeId": 0, "Index": 1,
                        "PageUrl": "https://music.163.com/song?id=42", "PartCount": 1,
                        "Netease": {"SongId": "42", "Artist": "旧版歌手", "Album": "旧版专辑", "CoverUrl": "", "DurationMs": 60000, "MaxBitrate": 320000, "Fee": 0}
                      },
                      "Quality": 320, "Directory": "D:/Music", "State": 4, "Progress": 100,
                      "Message": "下载完成", "FilePath": "D:/Music/旧版歌曲.mp3",
                      "CreatedAt": "2024-03-21T02:00:00+00:00", "FinalFileName": "旧版歌曲.mp3"
                    }
                    """);
                insert.ExecuteNonQuery();
            }

            var store = new TaskStore(directory);
            var legacy = Assert.Single(store.Load());
            Assert.Equal(id, legacy.Id);
            Assert.Equal(DownloadState.Completed, legacy.State);
            Assert.Equal("D:/Music/旧版歌曲.mp3", legacy.FilePath);
            Assert.Equal("旧版歌手", legacy.Item.Netease?.Artist);
            Assert.Null(legacy.Item.CollectionTitle);
            Assert.Null(legacy.Item.SourceTags);
            Assert.Null(legacy.Item.ExternalPlatform);
            Assert.Null(legacy.Item.ExternalSourceUrl);
            Assert.Null(legacy.Transfer);

            var updated = legacy with { Message = "已完成", Item = legacy.Item with { CollectionTitle = "合集" } };
            await store.SaveAsync(updated);
            Assert.Equal(updated, Assert.Single(new TaskStore(directory).Load()));
        }
        finally { SqliteConnection.ClearAllPools(); Directory.Delete(directory, true); }
    }

    [Fact]
    public void SettingsKeepPreUpgradePreferencesAndSupplyNewDefaults()
    {
        var legacy = JsonSerializer.Deserialize<AppSettings>("""
            {"DownloadDirectory":"D:/Videos","Theme":"Dark","MonitorClipboard":false,
             "FileNameTemplate":"{title}-{index}","LastParsedInput":"av123","ClipboardBehaviorVersion":1}
            """)!;

        Assert.Equal("D:/Videos", legacy.DownloadDirectory);
        Assert.Equal("Dark", legacy.Theme);
        Assert.False(legacy.MonitorClipboard);
        Assert.Equal("{title}-{index}", legacy.FileNameTemplate);
        Assert.Equal("av123", legacy.LastParsedInput);
        Assert.Equal(2, legacy.ConcurrentDownloads);
        Assert.Equal(0, legacy.TaskSpeedLimitKbPerSecond);
        Assert.Equal(NetworkSettings.Default, legacy.EffectiveNetwork);
        Assert.Equal(BiliDanmakuFormat.Disabled, legacy.BiliDanmaku);
        Assert.False(legacy.AutoCollectionDirectory);
        Assert.False(legacy.SaveNeteaseLyrics);
        Assert.False(legacy.EmbedNeteaseLyrics);
        Assert.False(legacy.DownloadVideoSubtitles);
    }
    [Fact] public async Task DownloaderRestartsWhenRangeIgnored()
    {
        var dir = Temp(); var file = Path.Combine(dir, "video.part");
        try
        {
            await File.WriteAllTextAsync(file, "OLD");
            await File.WriteAllTextAsync(file + ".json", """{"Key":"v","ETag":"\"abc\"","Modified":null,"Total":6}""");
            using var downloader = new MediaDownloader(new Handler(request => {
                Assert.Equal(3, request.Headers.Range!.Ranges.Single().From);
                return new(HttpStatusCode.OK) { Content = new StringContent("NEW123") };
            }));
            await downloader.DownloadPartAsync(new("v", "https://cdn.example/video", []), file, _ => { }, default);
            Assert.Equal("NEW123", await File.ReadAllTextAsync(file));
        }
        finally { Directory.Delete(dir, true); }
    }
    [Fact] public async Task DownloaderAppendsValidatedRange()
    {
        var dir = Temp(); var file = Path.Combine(dir, "video.part");
        try
        {
            await File.WriteAllTextAsync(file, "ABC");
            await File.WriteAllTextAsync(file + ".json", """{"Key":"v","ETag":"\"abc\"","Modified":null,"Total":6}""");
            using var downloader = new MediaDownloader(new Handler(request => {
                Assert.Equal("\"abc\"", request.Headers.IfRange!.EntityTag!.Tag);
                var response = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = new StringContent("DEF") };
                response.Content.Headers.ContentRange = new ContentRangeHeaderValue(3, 5, 6); return response;
            }));
            await downloader.DownloadPartAsync(new("v", "https://cdn.example/video", []), file, _ => { }, default);
            Assert.Equal("ABCDEF", await File.ReadAllTextAsync(file));
        }
        finally { Directory.Delete(dir, true); }
    }
    [Fact] public async Task DownloaderRejectsIncorrectRange()
    {
        var dir = Temp();
        try
        {
            using var downloader = new MediaDownloader(new Handler(_ => {
                var response = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = new StringContent("X") };
                response.Content.Headers.ContentRange = new ContentRangeHeaderValue(4, 4, 5); return response;
            }));
            var error = await Assert.ThrowsAsync<MediaTransferException>(() => downloader.DownloadPartAsync(
                new("v", "https://cdn.example/video", []), Path.Combine(dir, "v"), _ => { }, default));
            Assert.Contains("断点范围", error.Message);
        }
        finally { Directory.Delete(dir, true); }
    }
    private static string Temp() { var path = Path.Combine(Path.GetTempPath(), "bilidownload-tests-" + Guid.NewGuid()); Directory.CreateDirectory(path); return path; }
    private static DownloadTaskData TaskItem(string directory) => new(Guid.NewGuid(), new("video:1", "测试", "P1", "", MediaKind.Video, 1, "BV1xx411c7mD", 1, 0, 1, "https://www.bilibili.com"), 80, directory);
    private sealed class Handler(Func<HttpRequestMessage, HttpResponseMessage> respond) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) => Task.FromResult(respond(request));
    }
}
