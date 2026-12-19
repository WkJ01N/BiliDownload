using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class GoldenContractTests
{
    private static JsonNode Load(string name) =>
        JsonNode.Parse(File.ReadAllBytes(Path.Combine(AppContext.BaseDirectory, "golden", name + ".json")))!;

    private static string Text(JsonNode row, string key) => row[key]!.GetValue<string>();
    private static IEnumerable<JsonNode> Cases(JsonNode rows) => rows.AsArray().Select(row => row!);
    private static string[] Strings(JsonNode values) => values.Deserialize<string[]>()!;
    private static MemoryStream StreamOf(JsonNode document) => new(JsonSerializer.SerializeToUtf8Bytes(document));

    private static readonly JsonNode Links = Load("links");
    private static readonly JsonNode Backup = Load("backup");
    private static JsonNode Document(int version) =>
        Cases(Backup["documents"]!).Single(row => row["schemaVersion"]!.GetValue<int>() == version);

    public static TheoryData<string> LinkIds => new(Cases(Links).Select(row => Text(row, "id")));
    public static TheoryData<string> InvalidBackupIds => new(Cases(Backup["invalid"]!).Select(row => Text(row, "id")));

    [Theory, MemberData(nameof(LinkIds))]
    public async Task ClipboardAndTextImport(string id)
    {
        var row = Cases(Links).Single(row => Text(row, "id") == id);
        var text = Text(row, "input");
        Assert.Equal(Strings(row["expected"]!), ClipboardPolicy.Links(text));
        using var input = new MemoryStream(Encoding.UTF8.GetBytes(text));
        Assert.Equal(Strings(row["imported"] ?? row["expected"]!), await PortableLinkImport.ReadAsync(input));
        if (row["public"] is { } canonical)
            Assert.Equal(canonical.GetValue<string>(), ExternalMediaLink.Parse(new Uri(text))!.Canonical);
    }

    private static MediaItem Media(JsonNode data)
    {
        var song = data["netease"]?.ToString();
        var artist = data["artist"]?.ToString() ?? "";
        var album = data["album"]?.ToString() ?? "";
        var title = Text(data, "title");
        return new(song == null ? "sample" : "ne:" + song, title, data["part"]?.ToString() ?? "", "", MediaKind.Video,
            0, data["bvid"]?.ToString() ?? "", 0, 0, data["index"]?.GetValue<int>() ?? 1, "",
            PartCount: data["partCount"]?.GetValue<int>() ?? 1, YoutubeId: data["youtube"]?.ToString(),
            PlaylistId: data["playlist"]?.ToString(), CollectionTitle: data["collection"]?.ToString(),
            X: data["post"] is { } post ? new(post.ToString(), Text(data, "handle"), "2", "image", ".png") : null,
            Netease: song == null ? null : new(song, artist, album, "", 0, 0, 0),
            SourceTags: song == null && artist != "" ? new(title, artist, album) : null,
            ExternalPlatform: data["bridge"] is { } platform ? Enum.Parse<BridgePlatform>(platform.ToString(), true) : null);
    }

    [Fact]
    public void FileNamesAndTemplates()
    {
        var naming = Load("naming");
        Assert.Equal(Strings(naming["variables"]!), FileNaming.Variables);
        foreach (var row in Cases(naming["normalize"]!))
            Assert.Equal(Text(row, "expected"), FileNaming.Normalize(Text(row, "input"), Text(row, "extension")));
        foreach (var row in Cases(naming["render"]!))
            Assert.Equal(Text(row, "expected"), FileNaming.Render(Media(row["item"]!), Text(row, "template"),
                row["custom"]?.ToString(), Text(row, "extension"), row["quality"]?.GetValue<int>()));
        foreach (var template in Strings(naming["invalidTemplates"]!))
            Assert.Throws<BiliException>(() => FileNaming.Validate(template));
    }

    private static DownloadTaskData TaskRow(string state, string url = "") =>
        new(Guid.NewGuid(), new("sample", "fixture", "", "", MediaKind.Video, 0, "", 0, 0, 1, url),
            80, "fixture-private", Enum.Parse<DownloadState>(state), Progress: 42, FilePath: "fixture-private/track.mp4");

    [Fact]
    public void QueueTransitionMatrix()
    {
        var queue = Load("queue");
        var restart = queue["restart"]!.AsObject();
        var actions = Cases(queue["actions"]!).ToArray();
        Assert.Equal(Enum.GetNames<DownloadState>().Order(), restart.Select(pair => pair.Key).Order());
        Assert.Equal(Enum.GetNames<QueueBatchAction>().Order(), actions.Select(row => Text(row, "id")).Order());
        foreach (var (state, restored) in restart)
        {
            var task = TaskRow(state);
            var recovered = DownloadQueue.RestoreTask(task);
            Assert.Equal(restored!.ToString(), recovered.State.ToString());
            Assert.Equal(task.Progress, recovered.Progress);
            Assert.Equal(task.FilePath, recovered.FilePath);
            foreach (var (target, allowed) in queue["stops"]!.AsObject())
            {
                var stopped = DownloadQueue.UserTransition(task, Enum.Parse<DownloadState>(target));
                Assert.Equal(Strings(allowed!).Contains(state) ? target : null, stopped?.State.ToString());
                if (stopped != null) Assert.Equal(task.Progress, stopped.Progress);
            }
            foreach (var row in actions)
            {
                var action = Enum.Parse<QueueBatchAction>(Text(row, "id"));
                var accepted = QueueBatch.CanApply(task, action);
                Assert.True(accepted == Strings(row["from"]!).Contains(state), $"{action} / {state}");
                if (accepted) Assert.Equal(row["to"]?.ToString(), QueueBatch.TargetState(action)?.ToString());
            }
        }
    }

    [Fact]
    public void AudioHeaderBoundaries()
    {
        var audio = Load("audio");
        foreach (var row in Cases(audio["signatures"]!))
        {
            var head = Convert.FromHexString(Text(row, "head"));
            Assert.True(Text(row, "id") switch
            {
                "ncm" => NcmDecoder.IsNcm(head),
                "kwm" or "kwm-zero" => KwmDecoder.IsKwm(head),
                "xm" => XmDecoder.IsXm(head),
                "kgm" or "vpr" => KgmDecoder.HasMagic(head),
                _ => throw new InvalidDataException(Text(row, "id"))
            });
            for (var n = 0; n < head.Length; n++)
                Assert.False(EncryptedAudio.IsEncrypted("probe.bin", head.AsSpan(0, n)), $"{row["id"]} prefix {n}");
            Assert.True(EncryptedAudio.IsEncrypted("probe.bin", head), Text(row, "id"));
            Assert.True(EncryptedAudio.IsEncrypted("probe.bin", [..head, 0, 1]));
            head[0] ^= 1;
            Assert.False(EncryptedAudio.IsEncrypted("probe.bin", head));
        }
        foreach (var row in Cases(audio["routing"]!))
            Assert.Equal(row["expected"]!.GetValue<bool>(), EncryptedAudio.IsEncrypted(Text(row, "file"),
                Convert.FromHexString(Text(row, "head"))));
    }

    private static async Task AssertDocumentAsync(JsonNode expected, PortableBackup backup)
    {
        using var output = new MemoryStream();
        await backup.WriteAsync(output);
        var actual = JsonNode.Parse(output.ToArray());
        Assert.True(JsonNode.DeepEquals(expected, actual), $"Expected {expected}, got {actual}");
    }

    [Theory, InlineData(1), InlineData(2)]
    public async Task BackupRoundTrip(int version)
    {
        var expected = Document(version);
        using var input = StreamOf(expected);
        var backup = await PortableBackup.ReadAsync(input);
        Assert.Equal(Strings(expected["links"]!["pending"]!), backup.PendingLinks);
        Assert.Equal(Strings(expected["links"]!["completed"]!), backup.CompletedLinks);
        await AssertDocumentAsync(expected, backup);
    }

    [Theory, MemberData(nameof(InvalidBackupIds))]
    public async Task RejectInvalidBackup(string id)
    {
        var row = Cases(Backup["invalid"]!).Single(row => Text(row, "id") == id);
        var document = Document(row["base"]!.GetValue<int>()).DeepClone();
        var path = Text(row, "path").Split('.');
        var parent = document;
        foreach (var segment in path[..^1]) parent = parent[segment]!;
        if (row.AsObject().ContainsKey("value")) parent[path[^1]] = row["value"]?.DeepClone();
        else Assert.True(parent.AsObject().Remove(path[^1]));
        using var input = StreamOf(document);
        await Assert.ThrowsAsync<InvalidDataException>(() => PortableBackup.ReadAsync(input));
    }

    [Fact]
    public async Task ExportOnlyPortableFieldsAndPublicLinks()
    {
        var expected = Document(2);
        var raw = expected.DeepClone();
        raw["links"] = Backup["importLinks"]!.DeepClone();
        using var input = StreamOf(raw);
        var imported = await PortableBackup.ReadAsync(input);
        await AssertDocumentAsync(expected, imported);
        var settings = imported.ApplyTo(new("fixture-private", LastParsedInput: "fixture-private"));
        var rows = Cases(Backup["exportTasks"]!).Select((row, index) =>
            TaskRow(Text(row, "state"), Text(row, "url")) with { CreatedAt = DateTimeOffset.UnixEpoch.AddSeconds(-index) }).ToArray();
        foreach (var template in Strings(Backup["unsafeTemplates"]!))
            await AssertDocumentAsync(expected, PortableBackup.Create(settings with { FileNameTemplate = template }, rows));
    }
}
