using System.Text;
using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class PortableBackupTests
{
    [Theory]
    [InlineData(@"C:\Users\canary\{title}")]
    [InlineData("/home/canary/{name}")]
    [InlineData("SESSDATA=canary {name}")]
    [InlineData("MUSIC_A=canary {name}")]
    [InlineData("SAPISID=canary {name}")]
    [InlineData("ct0=canary {name}")]
    [InlineData("{artist} xsec_token=canary")]
    [InlineData("Authorization: Bearer canary")]
    public async Task ExportDoesNotCopyPrivateLiteralsFromTemplates(string template)
    {
        var settings = new AppSettings("local", FileNameTemplate: template);
        foreach (var v2 in new[] { true, false })
        {
            using var stream = new MemoryStream();
            var task = new DownloadTaskData(Guid.NewGuid(), Item("https://www.xiaohongshu.com/explore/6411cf99000000001300b6d9?xsec_token=canary"), 80, "local");
            await PortableBackup.Create(settings, [task], v2).WriteAsync(stream);
            var json = Encoding.UTF8.GetString(stream.ToArray());
            Assert.DoesNotContain("canary", json);
            Assert.Equal(FileNaming.DefaultTemplate, (await ReadBackupAsync(json)).ApplyTo(settings).FileNameTemplate);
        }
    }

    [Fact]
    public async Task ExportKeepsNewestDistinctLinksInEachGroupAndRemainsImportable()
    {
        DownloadTaskData TaskFor(int id, DownloadState state, int seconds) => new(Guid.NewGuid(),
            Item($"https://music.163.com/song?id={id}"), 128, "local",
            State: state, CreatedAt: DateTimeOffset.UnixEpoch.AddSeconds(seconds));

        var tasks = Enumerable.Range(1, 1002).SelectMany(id => new[]
        {
            TaskFor(id, DownloadState.Paused, id),
            TaskFor(id + 2000, DownloadState.Completed, id)
        }).Append(TaskFor(1001, DownloadState.Failed, 1003)).Append(TaskFor(2001, DownloadState.Canceled, 1004));
        var backup = PortableBackup.Create(new("local"), tasks);
        using var stream = new MemoryStream();
        await backup.WriteAsync(stream);
        stream.Position = 0;
        var restored = await PortableBackup.ReadAsync(stream);

        Assert.Equal(1000, restored.PendingLinks.Count);
        Assert.Equal(1000, restored.CompletedLinks.Count);
        Assert.Equal("https://music.163.com/song?id=1001", restored.PendingLinks[0]);
        Assert.Equal("https://music.163.com/song?id=1002", restored.PendingLinks[1]);
        Assert.Equal("https://music.163.com/song?id=3", restored.PendingLinks[^1]);
        Assert.Equal("https://music.163.com/song?id=3002", restored.CompletedLinks[0]);
        Assert.Equal("https://music.163.com/song?id=2003", restored.CompletedLinks[^1]);
    }

    // The same version 1 fixture is read by the Android tests.
    private const string Fixture = """
        {
          "schemaVersion": 1,
          "settings": {
            "theme": "Dark",
            "accentColor": "Jade",
            "listDensity": "Compact",
            "fileNameTemplate": "{artist} - {name}",
            "network": { "mode": "Custom", "proxyAddress": "http://proxy.example:8080", "neteaseRealIp": "114.114.114.114" },
            "downloads": {
              "expandRelatedItems": true,
              "autoCollectionDirectory": true,
              "xSortByType": true,
              "saveNeteaseLyrics": true,
              "embedNeteaseLyrics": true,
              "downloadVideoSubtitles": true,
              "biliDanmaku": "Ass",
              "concurrentDownloads": 3,
              "taskSpeedLimitKbPerSecond": 512
            }
          },
          "links": {
            "pending": ["https://www.bilibili.com/video/BV1xx411c7mD?p=2", "https://music.163.com/song?id=42"],
            "completed": ["https://x.com/i/status/123/photo/2", "https://music.youtube.com/watch?v=dQw4w9WgXcQ"]
          }
        }
        """;

    [Fact]
    public async Task SharedFixtureRoundTripsAndKeepsDeviceSettings()
    {
        var imported = await ReadBackupAsync(Fixture);
        var original = new AppSettings(@"C:\LocalMusic", FfmpegPath: @"C:\LocalTools\ffmpeg.exe",
            MonitorClipboard: false, LastParsedInput: "private clipboard", AutoStartOnBoot: true,
            AutoJumpToQueueOnDownload: true, AutoJumpToCompletedOnFinish: true, ShowSettingDescriptions: false,
            ShowHomeQuickFab: false, ShortcutParse: "Alt+F9");
        var settings = imported.ApplyTo(original);
        Assert.Equal(original with
        {
            Theme = "Dark", AccentColor = "Jade", ListDensity = "Compact", FileNameTemplate = "{artist} - {name}",
            Network = new(ProxyMode.Custom, "http://proxy.example:8080", "114.114.114.114"),
            ExpandRelatedItems = true, AutoCollectionDirectory = true, XSortByType = true,
            SaveNeteaseLyrics = true, EmbedNeteaseLyrics = true, DownloadVideoSubtitles = true,
            BiliDanmaku = BiliDanmakuFormat.Ass, ConcurrentDownloads = 3, TaskSpeedLimitKbPerSecond = 512
        }, settings);
        Assert.Equal(["https://www.bilibili.com/video/BV1xx411c7mD?p=2", "https://music.163.com/song?id=42"], imported.PendingLinks);
        Assert.Equal(["https://x.com/i/status/123/photo/2", "https://music.youtube.com/watch?v=dQw4w9WgXcQ"], imported.CompletedLinks);

        using var stream = new MemoryStream();
        await imported.WriteAsync(stream);
        stream.Position = 0;
        var roundTrip = await PortableBackup.ReadAsync(stream);
        Assert.Equal(settings, roundTrip.ApplyTo(original));
        Assert.Equal(imported.PendingLinks.ToArray(), roundTrip.PendingLinks);
        Assert.Equal(imported.CompletedLinks.ToArray(), roundTrip.CompletedLinks);
    }

    [Fact]
    public async Task DefaultExportUpgradesV1AndExplicitV1PreservesReceivingDevicePreferences()
    {
        var local = new AppSettings("source", AutoJumpToQueueOnDownload: true, ShowHomeQuickFab: false);
        var legacy = await ReadBackupAsync(Fixture.Replace("\"Ass\"", "\"BurnMp4\""));
        var source = legacy.ApplyTo(local);
        var tasks = legacy.PendingLinks.Select(link => new DownloadTaskData(Guid.NewGuid(), Item(link), 80, "local"))
            .Concat(legacy.CompletedLinks.Select(link => new DownloadTaskData(Guid.NewGuid(), Item(link), 80, "local",
                State: DownloadState.Completed))).ToArray();

        using var v2 = new MemoryStream();
        await PortableBackup.Create(source, tasks).WriteAsync(v2);
        using var explicitV2 = new MemoryStream();
        await PortableBackup.Create(source, tasks, includeUiPreferences: true).WriteAsync(explicitV2);
        Assert.Equal(explicitV2.ToArray(), v2.ToArray());
        using var json = JsonDocument.Parse(v2.ToArray());
        Assert.Equal(2, json.RootElement.GetProperty("schemaVersion").GetInt32());
        v2.Position = 0;
        var transferred = await PortableBackup.ReadAsync(v2);
        var target = new AppSettings("target", AutoJumpToCompletedOnFinish: true, ShowSettingDescriptions: false);
        Assert.Equal(source with { DownloadDirectory = "target" }, transferred.ApplyTo(target));

        using var v1 = new MemoryStream();
        await PortableBackup.Create(transferred.ApplyTo(target), tasks, includeUiPreferences: false).WriteAsync(v1);
        v1.Position = 0;
        var restored = await PortableBackup.ReadAsync(v1);
        Assert.Equal(legacy.ApplyTo(target), restored.ApplyTo(target));
        Assert.Equal(legacy.PendingLinks, restored.PendingLinks);
        Assert.Equal(legacy.CompletedLinks, restored.CompletedLinks);
        Assert.Equal(BiliDanmakuFormat.BurnMp4, restored.ApplyTo(target).BiliDanmaku);
    }

    [Fact]
    public async Task OptionalUiBackupTransfersBooleansWithoutExportingDesktopShortcuts()
    {
        var source = new AppSettings("source", AutoJumpToQueueOnDownload: true, AutoJumpToCompletedOnFinish: true,
            ShowSettingDescriptions: false, ShowHomeQuickFab: false, ShortcutPasteAndParse: "Alt+F8",
            ShortcutParse: "Alt+F9", ShortcutDownload: "Alt+F10");
        var target = new AppSettings("target", ShortcutPasteAndParse: "Ctrl+F8", ShortcutParse: "Ctrl+F9", ShortcutDownload: "Ctrl+F10");

        using var stream = new MemoryStream();
        await PortableBackup.Create(source, [], includeUiPreferences: true).WriteAsync(stream);
        var json = Encoding.UTF8.GetString(stream.ToArray());
        using var document = JsonDocument.Parse(json);
        Assert.Equal(2, document.RootElement.GetProperty("schemaVersion").GetInt32());
        var ui = document.RootElement.GetProperty("settings").GetProperty("ui");
        Assert.True(ui.GetProperty("autoJumpToQueueOnDownload").GetBoolean());
        Assert.True(ui.GetProperty("autoJumpToCompletedOnFinish").GetBoolean());
        Assert.False(ui.GetProperty("showSettingDescriptions").GetBoolean());
        Assert.False(ui.GetProperty("showHomeQuickFab").GetBoolean());
        Assert.DoesNotContain("shortcut", json, StringComparison.OrdinalIgnoreCase);

        var restored = (await ReadBackupAsync(json)).ApplyTo(target);
        Assert.True(restored.AutoJumpToQueueOnDownload);
        Assert.True(restored.AutoJumpToCompletedOnFinish);
        Assert.False(restored.ShowSettingDescriptions);
        Assert.False(restored.ShowHomeQuickFab);
        Assert.Equal(target.ShortcutPasteAndParse, restored.ShortcutPasteAndParse);
        Assert.Equal(target.ShortcutParse, restored.ShortcutParse);
        Assert.Equal(target.ShortcutDownload, restored.ShortcutDownload);

        await Assert.ThrowsAsync<InvalidDataException>(() => ReadBackupAsync(json.Replace("\"schemaVersion\": 2", "\"schemaVersion\": 1")));
        await Assert.ThrowsAsync<InvalidDataException>(() => ReadBackupAsync(json.Replace("\"showHomeQuickFab\": false", "\"showHomeQuickFab\": 1")));
    }

    [Fact]
    public async Task AllUiPreferencesRoundTripIndependentlyOnlyInVersionTwo()
    {
        for (var flags = 0; flags < 16; flags++)
        {
            var source = new AppSettings("source",
                AutoJumpToQueueOnDownload: (flags & 1) != 0, AutoJumpToCompletedOnFinish: (flags & 2) != 0,
                ShowSettingDescriptions: (flags & 4) != 0, ShowHomeQuickFab: (flags & 8) != 0);
            var target = new AppSettings("target",
                AutoJumpToQueueOnDownload: !source.AutoJumpToQueueOnDownload,
                AutoJumpToCompletedOnFinish: !source.AutoJumpToCompletedOnFinish,
                ShowSettingDescriptions: !source.ShowSettingDescriptions, ShowHomeQuickFab: !source.ShowHomeQuickFab);
            foreach (var includeUi in new[] { false, true })
            {
                var backup = PortableBackup.Create(source, [], includeUiPreferences: includeUi);
                using var stream = new MemoryStream();
                await backup.WriteAsync(stream);
                using var json = JsonDocument.Parse(stream.ToArray());
                Assert.Equal(includeUi ? 2 : 1, json.RootElement.GetProperty("schemaVersion").GetInt32());
                Assert.Equal(includeUi, json.RootElement.GetProperty("settings").TryGetProperty("ui", out var ui));
                if (includeUi)
                {
                    Assert.Equal(source.AutoJumpToQueueOnDownload, ui.GetProperty("autoJumpToQueueOnDownload").GetBoolean());
                    Assert.Equal(source.AutoJumpToCompletedOnFinish, ui.GetProperty("autoJumpToCompletedOnFinish").GetBoolean());
                    Assert.Equal(source.ShowSettingDescriptions, ui.GetProperty("showSettingDescriptions").GetBoolean());
                    Assert.Equal(source.ShowHomeQuickFab, ui.GetProperty("showHomeQuickFab").GetBoolean());
                }
                stream.Position = 0;
                var restored = (await PortableBackup.ReadAsync(stream)).ApplyTo(target);
                var expected = includeUi ? source : target;
                Assert.Equal(expected with { DownloadDirectory = "target", Network = source.EffectiveNetwork }, restored);
            }
        }
    }

    [Theory]
    [InlineData("autoJumpToQueueOnDownload")]
    [InlineData("autoJumpToCompletedOnFinish")]
    [InlineData("showSettingDescriptions")]
    [InlineData("showHomeQuickFab")]
    public async Task IncompleteVersionTwoPreferencesAreRejected(string missing)
    {
        using var stream = new MemoryStream();
        await PortableBackup.Create(new("source"), [], includeUiPreferences: true).WriteAsync(stream);
        var json = System.Text.Json.Nodes.JsonNode.Parse(stream.ToArray())!;
        Assert.True(json["settings"]!["ui"]!.AsObject().Remove(missing));
        await Assert.ThrowsAsync<InvalidDataException>(() => ReadBackupAsync(json.ToJsonString()));
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task DanmakuModesMatchBothSchemasAndRoundTripByName(bool includeUi)
    {
        using var schema = JsonDocument.Parse(await File.ReadAllTextAsync(Path.Combine(AppContext.BaseDirectory, "portable-backup.schema.json")));
        var modes = schema.RootElement.GetProperty("$defs").GetProperty("downloads").GetProperty("properties")
            .GetProperty("biliDanmaku").GetProperty("enum").EnumerateArray().Select(value => value.GetString());
        Assert.Equal(Enum.GetNames<BiliDanmakuFormat>(), modes);

        foreach (var mode in Enum.GetValues<BiliDanmakuFormat>())
        {
            var settings = new AppSettings("downloads", BiliDanmaku: mode);
            using var stream = new MemoryStream();
            await PortableBackup.Create(settings, [], includeUiPreferences: includeUi).WriteAsync(stream);
            stream.Position = 0;
            using var exported = await JsonDocument.ParseAsync(stream);
            Assert.Equal(includeUi ? 2 : 1, exported.RootElement.GetProperty("schemaVersion").GetInt32());
            Assert.Equal(mode.ToString(), exported.RootElement.GetProperty("settings").GetProperty("downloads").GetProperty("biliDanmaku").GetString());
            stream.Position = 0;
            Assert.Equal(mode, (await PortableBackup.ReadAsync(stream)).ApplyTo(new("other")).BiliDanmaku);
        }
    }

    [Fact]
    public async Task ExportContainsOnlyPortableSettingsAndPublicSourceIds()
    {
        const string secret = "private-value-for-redaction";
        var settings = new AppSettings("directory-" + secret, FfmpegPath: "tool-" + secret, LastParsedInput: "clipboard-" + secret,
            Network: new(ProxyMode.Custom, $"http://user:{secret}@proxy.example:8080", "114.114.114.114"));
        var redirectWithTracking = Item("https://youtu.be/dQw4w9WgXcQ?token=" + secret);
        var attachment = Item("https://x.com/person/status/123?auth=" + secret) with
        {
            Index = 2, X = new("123", secret, secret, "image", ".png", Text: secret)
        };
        var signedMedia = Item("https://cdn.example/download.mp3?key=" + secret);
        var credentials = Item($"https://user:{secret}@music.163.com/song?id=42");
        var canceled = Item("https://music.163.com/song?id=88");
        var pending = new DownloadTaskData(Guid.NewGuid(), redirectWithTracking with { Title = secret, Cover = secret }, secret.Length, secret,
            State: DownloadState.Failed, Message: secret, FilePath: secret, OutputFileName: secret);
        var backup = PortableBackup.Create(settings, [pending, pending, pending with { Item = credentials }, pending with { Item = signedMedia },
            pending with { Item = canceled, State = DownloadState.Canceled }, pending with { Item = attachment, State = DownloadState.Completed }]);

        using var stream = new MemoryStream();
        await backup.WriteAsync(stream);
        var json = Encoding.UTF8.GetString(stream.ToArray());
        Assert.DoesNotContain(secret, json, StringComparison.Ordinal);
        using var parsed = JsonDocument.Parse(json);
        var properties = parsed.RootElement.GetProperty("settings").EnumerateObject().Select(property => property.Name);
        Assert.Equal(["theme", "accentColor", "listDensity", "fileNameTemplate", "network", "downloads", "ui"], properties);
        Assert.Equal(["https://www.youtube.com/watch?v=dQw4w9WgXcQ"], backup.PendingLinks);
        Assert.Equal(["https://x.com/i/status/123/photo/2"], backup.CompletedLinks);
        Assert.Equal(new NetworkSettings(ProxyMode.System, "", "114.114.114.114"), backup.ApplyTo(settings).Network);
        Assert.Equal(backup.PendingLinks.ToArray(), (await ReadBackupAsync(json)).PendingLinks);
    }

    [Theory]
    [InlineData("\"schemaVersion\": 1", "\"schemaVersion\": 2")]
    [InlineData("\"schemaVersion\": 1", "\"schemaVersion\": 1.0")]
    [InlineData("\"schemaVersion\": 1", "\"schemaVersion\": 1, \"schemaVersion\": 1")]
    [InlineData("\"theme\": \"Dark\",", "")]
    [InlineData("\"theme\": \"Dark\"", "\"theme\": null")]
    [InlineData("\"settings\": {", "\"settings\": {\"cookies\": \"hidden\",")]
    [InlineData("\"listDensity\": \"Compact\"", "\"listDensity\": \"Dense\"")]
    [InlineData("\"fileNameTemplate\": \"{artist} - {name}\"", "\"fileNameTemplate\": \"\\uD800\"")]
    [InlineData("{artist} - {name}", "{unknown}")]
    [InlineData("{artist} - {name}", "")]
    [InlineData("http://proxy.example:8080", "http://user:secret@proxy.example:8080")]
    [InlineData("\"concurrentDownloads\": 3", "\"concurrentDownloads\": 7")]
    [InlineData("\"taskSpeedLimitKbPerSecond\": 512", "\"taskSpeedLimitKbPerSecond\": \"512\"")]
    [InlineData("https://music.163.com/song?id=42", "file:///C:/secret.mp3")]
    [InlineData("https://music.163.com/song?id=42", "https://name:password@music.163.com/song?id=42")]
    [InlineData("\"https://music.163.com/song?id=42\"", "null")]
    public async Task InvalidManifestIsRejected(string original, string replacement) =>
        await Assert.ThrowsAsync<InvalidDataException>(() => ReadBackupAsync(Fixture.Replace(original, replacement, StringComparison.Ordinal)));

    [Fact]
    public async Task BadOrOversizedDocumentsAreRejected()
    {
        await Assert.ThrowsAsync<InvalidDataException>(() => ReadBackupAsync(Fixture[..^1]));
        await Assert.ThrowsAsync<InvalidDataException>(() => ReadBackupAsync(Fixture + " null"));
        using var oversized = new MemoryStream(new byte[5 * 1024 * 1024 + 1]);
        await Assert.ThrowsAsync<InvalidDataException>(() => PortableBackup.ReadAsync(oversized));

        var links = string.Join(',', Enumerable.Repeat("\"https://music.163.com/song?id=42\"", 1001));
        var duplicateArray = Fixture.Replace("\"https://music.163.com/song?id=42\"", links, StringComparison.Ordinal);
        await Assert.ThrowsAsync<InvalidDataException>(() => ReadBackupAsync(duplicateArray));
    }

    [Fact]
    public async Task TextImportFiltersCommentsAndKeepsAllDistinctSupportedLinksInOrder()
    {
        const string text = """
            # https://www.bilibili.com/video/av123

            BV1xx411c7mD
            同一视频 https://m.bilibili.com/video/BV1xx411c7mD/?p=1&token=tracking
            分P https://www.bilibili.com/video/BV1xx411c7mD?p=2 网易云 https://music.163.com/#/song?id=42&userid=123
            https://twitter.com/author/status/123/photo/2?s=20 https://youtu.be/dQw4w9WgXcQ?t=50
            https://space.bilibili.com/11/favlist?fid=31 https://www.bilibili.com/medialist/detail/ml31
            https://b23.tv/aB123/?share_medium=copy https://163cn.tv/zX456
            https://www.bilibili.com/video/av42.html https://www.bilibili.com/bangumi/play/ep123.html
            https://live.bilibili.com/123 https://example.org/invalid https://user:pass@music.163.com/song?id=99
            """;
        using var input = new MemoryStream(Encoding.UTF8.GetBytes(text));
        Assert.Equal([
            "https://www.bilibili.com/video/BV1xx411c7mD", "https://www.bilibili.com/video/BV1xx411c7mD?p=2",
            "https://music.163.com/song?id=42", "https://x.com/i/status/123/photo/2",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "https://www.bilibili.com/medialist/detail/ml31",
            "https://b23.tv/aB123", "https://163cn.tv/zX456",
            "https://www.bilibili.com/video/av42", "https://www.bilibili.com/bangumi/play/ep123"
        ], await PortableLinkImport.ReadAsync(input));
    }

    [Fact]
    public async Task TextImportHandlesBomErrorsAndBatchLimits()
    {
        using var bom = new MemoryStream(Encoding.BigEndianUnicode.GetPreamble().Concat(
            Encoding.BigEndianUnicode.GetBytes("# 中文\r\nhttps://t.co/ABC\r\n")).ToArray());
        Assert.Equal(["https://t.co/ABC"], await PortableLinkImport.ReadAsync(bom));

        using var empty = new MemoryStream(Encoding.UTF8.GetBytes("# https://t.co/ABC\n\n"));
        Assert.Empty(await PortableLinkImport.ReadAsync(empty));
        using var invalid = new MemoryStream([0xef, 0xbb, 0xbf, 0xff]);
        await Assert.ThrowsAsync<InvalidDataException>(() => PortableLinkImport.ReadAsync(invalid));
        using var oversized = new MemoryStream(new byte[1024 * 1024 + 1]);
        await Assert.ThrowsAsync<InvalidDataException>(() => PortableLinkImport.ReadAsync(oversized));

        var links = Enumerable.Range(1, 101).Select(id => $"https://music.163.com/song?id={id}").ToArray();
        using var exact = new MemoryStream(Encoding.UTF8.GetBytes(string.Join('\n', links.Take(100).Concat(links.Take(100)))));
        Assert.Equal(100, (await PortableLinkImport.ReadAsync(exact)).Count);
        using var exceeded = new MemoryStream(Encoding.UTF8.GetBytes(string.Join('\n', links)));
        await Assert.ThrowsAsync<InvalidDataException>(() => PortableLinkImport.ReadAsync(exceeded));
    }

    private static MediaItem Item(string url) => new("legacy-id", "", "", "", MediaKind.Video, 0, "", 0, 0, 1, url);

    private static async Task<PortableBackup> ReadBackupAsync(string json)
    {
        using var stream = new MemoryStream(Encoding.UTF8.GetBytes(json));
        return await PortableBackup.ReadAsync(stream);
    }
}
