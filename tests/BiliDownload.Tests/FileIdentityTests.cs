using BiliDownload.Core;
using Microsoft.Data.Sqlite;
using Xunit;

namespace BiliDownload.Tests;

public sealed class FileIdentityTests : IDisposable
{
    private static readonly MediaItem Document = new("x:701:markdown", "Post", "正文", "", MediaKind.Video, 0,
        "", 0, 0, 1, "", X: new("701", "alice", "markdown", "markdown", ".md", Markdown: "post"));
    private readonly DirectoryInfo root = Directory.CreateTempSubdirectory();
    private readonly BiliClient client = new();
    private readonly TaskStore store;

    public FileIdentityTests() => store = new TaskStore(root.FullName);

    private DownloadQueue OpenQueue() => new(client, store, Path.Combine(root.FullName, "cache"),
        () => throw new InvalidOperationException("Markdown requires no media tools."));

    public void Dispose()
    {
        client.Dispose();
        SqliteConnection.ClearAllPools();
        root.Delete(recursive: true);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task PublishedIdentitySurvivesRestartAndProtectsReplacement(bool replace)
    {
        await using (var queue = OpenQueue())
        {
            var completed = new TaskCompletionSource<DownloadTaskData>(TaskCreationOptions.RunContinuationsAsynchronously);
            queue.TaskCompleted += task => completed.TrySetResult(task);
            await queue.AddAsync([Document], 0, root.FullName);
            var done = await completed.Task.WaitAsync(TimeSpan.FromSeconds(10));
            var identity = Assert.IsType<FileIdentity>(done.FileIdentity);
            Assert.Equal(4, identity.Length);
            Assert.Equal(File.GetLastWriteTimeUtc(done.FilePath!), identity.LastWriteTimeUtc);
            Assert.Equal(identity, Assert.Single(store.Load()).FileIdentity);
        }

        await using var reopened = OpenQueue();
        var saved = Assert.Single(reopened.Snapshot());
        var path = saved.FilePath!;
        if (replace)
        {
            File.Move(path, path + ".original");
            await File.WriteAllTextAsync(path, "replacement");
            var error = await Assert.ThrowsAsync<BiliException>(() => reopened.RemoveAsync(saved.Id, deleteFile: true));
            Assert.Contains("文件已被替换或移动，已仅移除记录并保留本地文件", error.Message);
            Assert.Equal("replacement", await File.ReadAllTextAsync(path));
        }
        else
        {
            Assert.True(await reopened.RemoveCompletedAsync(saved, deleteFile: true));
            Assert.False(File.Exists(path));
        }
        Assert.Empty(reopened.Snapshot());
        Assert.Empty(store.Load());
    }

    [Fact]
    public async Task WindowsFileIdDetectsReplacementEvenWithIdenticalSizeAndTimestamp()
    {
        if (!OperatingSystem.IsWindows()) return;
        var path = Path.Combine(root.FullName, "post.md");
        await File.WriteAllTextAsync(path, "old");
        var original = FileIdentity.Capture(path);
        Assert.NotNull(original.VolumeSerialNumber);
        Assert.NotNull(original.FileId);
        await store.SaveAsync(new(Guid.NewGuid(), Document, 0, root.FullName, DownloadState.Completed,
            FilePath: path, FileIdentity: original));
        File.Move(path, path + ".original");
        await File.WriteAllTextAsync(path, "new");
        File.SetLastWriteTimeUtc(path, original.LastWriteTimeUtc);
        var replacement = FileIdentity.Capture(path);
        Assert.Equal(original.Length, replacement.Length);
        Assert.Equal(original.LastWriteTimeUtc, replacement.LastWriteTimeUtc);
        Assert.NotEqual(original.FileId, replacement.FileId);

        await using var queue = OpenQueue();
        var record = Assert.Single(queue.Snapshot());
        var error = await Assert.ThrowsAsync<BiliException>(() => queue.RemoveCompletedAsync(record, deleteFile: true));
        Assert.Contains("文件已被替换或移动", error.Message);
        Assert.Equal("new", await File.ReadAllTextAsync(path));
        Assert.Empty(queue.Snapshot());
        Assert.Empty(store.Load());
    }

    [Fact]
    public async Task LegacyRecordCannotDeleteAnotherCompletedRecordsFile()
    {
        var path = Path.Combine(root.FullName, "post.md");
        await File.WriteAllTextAsync(path, "keep");
        var legacy = new DownloadTaskData(Guid.NewGuid(), Document, 0, root.FullName, DownloadState.Completed,
            FilePath: Path.Combine(root.FullName, ".", "post.md"));
        var current = legacy with { Id = Guid.NewGuid(), FilePath = path, FileIdentity = FileIdentity.Capture(path) };
        await store.SaveBatchAsync([legacy, current]);
        await using var queue = OpenQueue();
        await Assert.ThrowsAsync<BiliException>(() => queue.RemoveAsync(legacy.Id, deleteFile: true));
        Assert.Equal("keep", await File.ReadAllTextAsync(path));
        Assert.Equal(current.Id, Assert.Single(queue.Snapshot()).Id);
        Assert.Equal(current.Id, Assert.Single(store.Load()).Id);
    }

    [Fact]
    public void MovedOutputIsReportedWithoutFollowingTheFile()
    {
        var path = Path.Combine(root.FullName, "post.md");
        File.WriteAllText(path, "post");
        var original = FileIdentity.Capture(path);
        File.Move(path, path + ".moved");
        var error = Assert.Throws<BiliException>(() => CompletedFile.Delete(path, original));
        Assert.Contains("文件已被替换或移动", error.Message);
        Assert.Equal("post", File.ReadAllText(path + ".moved"));
        CompletedFile.Delete(path, null);
    }

    [Fact]
    public void ChangedTimestampAlonePreventsDeletion()
    {
        var path = Path.Combine(root.FullName, "post.md");
        File.WriteAllText(path, "post");
        var original = FileIdentity.Capture(path);
        File.SetLastWriteTimeUtc(path, original.LastWriteTimeUtc.AddMinutes(1));
        Assert.Throws<BiliException>(() => CompletedFile.Delete(path, original));
        Assert.Equal("post", File.ReadAllText(path));
    }
}
