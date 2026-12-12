using BiliDownload.Core;
using System.Net;
using System.Text.Json;
using System.Text;
using Xunit;

namespace BiliDownload.Tests;
public class FileNamingTests {
    private static MediaItem Item(int count = 1, int index = 1, string part = "标题") => new("video:123", "标题", part, "", MediaKind.Video, 1, "BV1xx411c7mD", 123, 0, index, "", count);
    [Fact] public void DefaultsUseFullCatalogCount() {
        Assert.Equal("标题.mp4", FileNaming.Render(Item()));
        Assert.Equal("标题 P2 第二部分.mp4", FileNaming.Render(Item(3, 2, "第二部分")));
        Assert.Equal("标题 P1.mp4", FileNaming.Render(Item(3)));
        Assert.Equal("标题 P4 第四集.mp4", FileNaming.Render(Item(12, 4, "第四集") with { Kind = MediaKind.Bangumi }));
    }
    [Fact] public void TemplatesAndOverrides() {
        Assert.Equal("BV1xx411c7mD-2-第二部分.mp4", FileNaming.Render(Item(3,2,"第二部分"), "{bvid}-{index}-{part}"));
        Assert.Equal("我的视频.mp4", FileNaming.Render(Item(), "{title}", "我的视频.MP4"));
        Assert.Equal("{title}.mp4", FileNaming.Render(Item() with { Title = "{title}" }));
    }
    [Theory] [InlineData("")] [InlineData("{unknown}")] [InlineData("{title")] [InlineData("title}")]
    public void RejectsInvalidTemplates(string template) => Assert.Throws<BiliException>(() => FileNaming.Validate(template));
    [Theory] [InlineData("CON", "_CON.mp4")] [InlineData("a/b:c?. ", "a_b_c_.mp4")] [InlineData("...", "video.mp4")]
    public void CleansNames(string name, string expected) => Assert.Equal(expected, FileNaming.Normalize(name));

    [Fact]
    public void NewVariablesUseSelectedFormatAndSourceTags()
    {
        const string template = "{artist}-{album}-{platform}-{quality}-{title}";
        var netease = Item() with { Netease = new("12", "歌/手", "专:辑", "", 0, 0, 0), Music = true };
        Assert.Equal("歌_手-专_辑-网易云-无损-标题.flac",
            FileNaming.Render(netease, template, extension: ".flac", quality: 999));
        Assert.Equal("--B 站-1080p-标题.mp4", FileNaming.Render(Item(), template, quality: 80));

        var youtube = Item() with { YoutubeId = "jNQXAC9IVRw", SourceTags = new("备用标题", "备用歌手", "备用专辑") };
        Assert.Equal("备用歌手-备用专辑-YouTube-720p-标题.mp4", FileNaming.Render(youtube, template, quality: 720));
        var audio = new AudioOutput(new("track", "AAC", 160, "", 2, 0, false, null, null,
            new MusicTags("标题", "选择的歌手")), 320);
        Assert.Equal("选择的歌手-备用专辑-YouTube-MP3 320k-标题.mp3",
            FileNaming.Render(youtube, template, extension: audio.Extension, audio: audio));
        Assert.Equal("AAC 160k", FileNaming.QualityLabel(youtube, null, audio with { Mp3Kbps = 0 }));
        Assert.Equal("自定义名.mp3", FileNaming.Render(youtube, template, "自定义名", ".mp3", 720, audio));
    }

    [Fact]
    public void CollectionFoldersUseOneSafeUnicodeSegment()
    {
        Assert.Null(FileNaming.CollectionDirectoryName(Item()));
        Assert.Equal("标题", FileNaming.CollectionDirectoryName(Item(2)));
        Assert.Null(FileNaming.CollectionDirectoryName(Item(3) with { Kind = MediaKind.Bangumi }));
        var netease = Item(3) with { Netease = new("12", "歌手", "专辑", "", 0, 0, 0) };
        Assert.Equal("专辑", FileNaming.CollectionDirectoryName(netease with { PlaylistId = "ne:album:2" }));
        Assert.Null(FileNaming.CollectionDirectoryName(netease with { PlaylistId = "ne:artist:3", CollectionTitle = "歌手" }));
        Assert.Null(FileNaming.CollectionDirectoryName(netease with { PlaylistId = "ne:playlist:4" }));
        Assert.Null(FileNaming.CollectionDirectoryName(Item() with { CollectionTitle = "X", X = new("1", "x", "2", "image", ".jpg") }));
        Assert.Null(FileNaming.CollectionDirectoryName(Item() with { CollectionTitle = " .. . " }));
        Assert.Equal("收藏", FileNaming.CollectionDirectoryName(Item() with { CollectionTitle = " ..　. 收藏 " }));
        Assert.Equal("_AUX .mp3", FileNaming.CollectionDirectoryName(Item() with { CollectionTitle = "AUX .mp3" }));
        Assert.Equal("歌单_第一部分_", FileNaming.CollectionDirectoryName(Item() with { CollectionTitle = " 歌单/第一部分\t. " }));

        var name = FileNaming.CollectionDirectoryName(Item() with { CollectionTitle = string.Concat(Enumerable.Repeat("中😀", 100)) });
        Assert.NotNull(name);
        Assert.InRange(Encoding.UTF8.GetByteCount(name), 237, 240);
        Assert.DoesNotContain("�", name);
        var device = FileNaming.CollectionDirectoryName(Item() with { CollectionTitle = "CON." + new string('中', 79) });
        Assert.StartsWith("_CON.", device);
        Assert.InRange(Encoding.UTF8.GetByteCount(device!), 238, 240);
    }

    [Fact]
    public async Task NeteaseResolvesCollectionTitlesForPlaylistsAndAlbums()
    {
        using var client = new NeteaseClient(new CollectionHandler());
        var playlist = Assert.Single(await client.ResolveAsync("https://music.163.com/playlist?id=1"));
        var album = Assert.Single(await client.ResolveAsync("https://music.163.com/album?id=2"));
        var artist = Assert.Single(await client.ResolveAsync("https://music.163.com/artist?id=3"));
        Assert.Equal("有标题的歌单", Assert.Single(playlist.Items).CollectionTitle);
        Assert.Equal("有标题的专辑", Assert.Single(album.Items).CollectionTitle);
        Assert.Null(Assert.Single(artist.Items).CollectionTitle);
    }

    private sealed class CollectionHandler : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var body = request.RequestUri?.AbsolutePath switch
            {
                "/api/v6/playlist/detail" => """{"code":200,"playlist":{"name":"有标题的歌单","tracks":[{"id":11,"name":"曲目一"}]}}""",
                "/weapi/v1/album/2" => """{"code":200,"album":{"name":"有标题的专辑"},"songs":[{"id":12,"name":"曲目二"}]}""",
                "/api/artist/top/song" => """{"code":200,"artist":{"name":"歌手"},"songs":[{"id":13,"name":"曲目三"}]}""",
                _ => throw new InvalidOperationException(request.RequestUri?.AbsolutePath)
            };
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(body) });
        }
    }

    [Fact] public void PreservesUnicode() {
        var name = FileNaming.Normalize(string.Concat(Enumerable.Repeat("中😀", 80)));
        Assert.Equal(100, name[..^4].EnumerateRunes().Count());
        Assert.DoesNotContain("�", name);
    }
    [Fact] public async Task ParallelPublicationNeverOverwrites() {
        var dir = Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString()); Directory.CreateDirectory(dir);
        try {
            File.WriteAllText(Path.Combine(dir, "视频.mp4"), "original");
            var paths = await Task.WhenAll(Enumerable.Range(0,8).Select(i => Task.Run(() => {
                var staging = Path.Combine(dir, i + ".tmp"); File.WriteAllText(staging, i.ToString());
                return FileNaming.MoveUnique(staging, dir, "视频.mp4");
            })));
            Assert.Equal(8, paths.Distinct().Count());
            Assert.Equal("original", File.ReadAllText(Path.Combine(dir,"视频.mp4")));
            Assert.True(File.Exists(Path.Combine(dir,"视频 (8).mp4")));
        } finally { Directory.Delete(dir, true); }
    }
    [Fact]
    public void LongNamesLeaveRoomForBothNumberedConflictsAndTheLongestExtension()
    {
        var root = Directory.CreateTempSubdirectory("bili-budget-");
        try
        {
            var directory = Path.Combine(root.FullName, new string('d', 209 - root.FullName.Length));
            Directory.CreateDirectory(directory);
            var stem = string.Concat(Enumerable.Repeat("乐😀", 50));
            const string extra = ".zh-Hans.srt";
            var budget = 259 - directory.Length - 1 - extra.Length;
            string Clip(int length) => char.IsHighSurrogate(stem[length - 1]) ? stem[..(length - 1)] : stem[..length];
            for (var i = 0; i < 99; i++)
            {
                var suffix = i == 0 ? "" : $" ({i})";
                var name = Clip(budget - suffix.Length) + suffix + (i % 2 == 0 ? extra : ".mp4");
                File.WriteAllText(Path.Combine(directory, name), "existing");
            }
            var staging = Path.Combine(root.FullName, "staging.tmp");
            File.WriteAllText(staging, "data");
            var relative = Path.GetRelativePath(Environment.CurrentDirectory, directory) + Path.DirectorySeparatorChar;
            var path = Path.GetFullPath(FileNaming.MoveUnique(staging, relative, stem + ".mp4", [extra, ".ass"]));
            Assert.Equal(Clip(budget - 5) + " (99).mp4", Path.GetFileName(path));
            Assert.DoesNotContain("�", path);
            Assert.True(Path.ChangeExtension(path, extra).Length < 260);
            Assert.Equal("data", File.ReadAllText(path));
            Assert.Equal(100, Directory.GetFiles(directory).Length);
        }
        finally { root.Delete(true); }
    }

    [Fact]
    public void ClippingProtectsReservedNamesAndRejectsDirectoriesWithNoUsableStem()
    {
        var root = Directory.CreateTempSubdirectory("bili-budget-");
        try
        {
            var directory = Path.Combine(root.FullName, new string('d', 250 - root.FullName.Length - 1));
            Directory.CreateDirectory(directory);
            var staging = Path.Combine(root.FullName, "staging.tmp");
            File.WriteAllText(staging, "data");
            var path = FileNaming.MoveUnique(staging, directory, "CONcert.flac", [".lrc"]);
            Assert.Equal("_CO.flac", Path.GetFileName(path));
            Assert.Equal(259, path.Length);
            File.WriteAllText(staging, "new");
            var error = Assert.Throws<BiliException>(() =>
                FileNaming.MoveUnique(staging, directory, "file.mp4", [".long.srt"]));
            Assert.Contains("路径过长", error.Message);
            Assert.Equal("new", File.ReadAllText(staging));
        }
        finally { root.Delete(true); }
    }

    [Fact]
    public void MoveUniqueSkipsDirectoriesAndExistingSidecars()
    {
        var directory = Directory.CreateTempSubdirectory("bili-file-names-");
        try
        {
            var existingDirectory = directory.CreateSubdirectory("视频.mp4").FullName;
            var existingSubtitle = Path.Combine(directory.FullName, "视频 (1).srt");
            var staging = Path.Combine(directory.FullName, "staging.tmp");
            File.WriteAllText(existingSubtitle, "已有字幕");
            File.WriteAllText(staging, "视频数据");

            var actualPath = FileNaming.MoveUnique(staging, directory.FullName, "视频.mp4", [".srt"]);

            Assert.Equal(Path.Combine(directory.FullName, "视频 (2).mp4"), actualPath);
            Assert.Equal("视频数据", File.ReadAllText(actualPath));
            Assert.Equal("已有字幕", File.ReadAllText(existingSubtitle));
            Assert.True(Directory.Exists(existingDirectory));
        }
        finally { directory.Delete(true); }
    }

    [Fact] public async Task TaskSnapshotAndOldRecordsRemainCompatible() {
        var dir = Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString());
        try {
            var store = new TaskStore(dir);
            var item = Item(2) with { CollectionTitle = "合集", SourceTags = new("标题", "歌手", "专辑") };
            var task = new DownloadTaskData(Guid.NewGuid(), item, 80, dir, State: DownloadState.Paused, OutputFileName: "自定义.mp4");
            await store.SaveAsync(task); Assert.Equal(task, Assert.Single(store.Load()));
            var json = System.Text.Json.Nodes.JsonNode.Parse(JsonSerializer.Serialize(task))!.AsObject();
            json.Remove("OutputFileName"); json.Remove("FinalFileName");
            json["Item"]!.AsObject().Remove("CollectionTitle");
            json["Item"]!.AsObject().Remove("SourceTags");
            var legacy = json.Deserialize<DownloadTaskData>()!;
            Assert.Null(legacy.OutputFileName);
            Assert.Null(legacy.Item.CollectionTitle);
            Assert.Null(legacy.Item.SourceTags);
            Assert.Equal("标题 P1.mp4", FileNaming.Render(legacy.Item));
            var settings = JsonSerializer.Deserialize<AppSettings>("{\"DownloadDirectory\":\"C:/Videos\"}");
            Assert.Equal(FileNaming.DefaultTemplate, settings!.FileNameTemplate);
            Assert.False(settings.AutoCollectionDirectory);
            Assert.True(JsonSerializer.Deserialize<AppSettings>(JsonSerializer.Serialize(settings with { AutoCollectionDirectory = true }))!.AutoCollectionDirectory);
        } finally { Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools(); Directory.Delete(dir, true); }
    }
}
