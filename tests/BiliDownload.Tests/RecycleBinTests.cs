using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public class RecycleBinTests
{
    private sealed class BlockedMedia : IMediaService
    {
        public Task<IReadOnlyList<MediaCatalog>> ResolveAsync(string input, CancellationToken ct = default) => throw new NotSupportedException();
        public Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct = default) => throw new NotSupportedException();
        public async Task<DownloadPlan> GetPlanAsync(MediaItem item, int quality, CancellationToken ct = default)
        {
            await Task.Delay(Timeout.Infinite, ct);
            throw new NotSupportedException();
        }
    }

    private static MediaItem SampleItem(string id, string title = "标题") =>
        new(id, title, "", "", MediaKind.Video, 1, "BV1xx411c7mD", 1, 0, 1, "https://www.bilibili.com/video/BV1xx411c7mD");

    [Fact]
    public void PolicyNormalizesDaysAndComputesExpirationAndRemaining()
    {
        Assert.Equal(0, RecycleBinPolicy.NormalizeAutoDeleteDays(-5));
        Assert.Equal(0, RecycleBinPolicy.NormalizeAutoDeleteDays(0));
        Assert.Equal(1, RecycleBinPolicy.NormalizeAutoDeleteDays(1));
        Assert.Equal(3650, RecycleBinPolicy.NormalizeAutoDeleteDays(9999));

        var now = new DateTimeOffset(2026, 12, 24, 12, 0, 0, TimeSpan.Zero);
        Assert.False(RecycleBinPolicy.IsExpired(now.AddDays(-100), 0, now));
        Assert.Null(RecycleBinPolicy.RemainingDays(now.AddDays(-1), 0, now));

        Assert.False(RecycleBinPolicy.IsExpired(now.AddDays(-6), 7, now));
        Assert.Equal(1, RecycleBinPolicy.RemainingDays(now.AddDays(-6), 7, now));
        Assert.True(RecycleBinPolicy.IsExpired(now.AddDays(-7), 7, now));
        Assert.Equal(0, RecycleBinPolicy.RemainingDays(now.AddDays(-8), 7, now));
    }

    [Fact]
    public async Task RemoveAndRestoreRecycleBinPreservesFilesAndHandlesPermanentDelete()
    {
        var dir = Directory.CreateTempSubdirectory();
        try
        {
            var root = dir.FullName;
            var store = new TaskStore(Path.Combine(root, "data"));
            var keepFile = Path.Combine(root, "keep.mp4");
            var permFile = Path.Combine(root, "perm.mp4");
            await File.WriteAllTextAsync(keepFile, "keep");
            await File.WriteAllTextAsync(permFile, "perm");

            var keepTask = new DownloadTaskData(Guid.NewGuid(), SampleItem("video:1", "保留视频"), 80, root,
                DownloadState.Completed, 100, FilePath: keepFile, CreatedAt: DateTimeOffset.UtcNow);
            var permTask = new DownloadTaskData(Guid.NewGuid(), SampleItem("video:2", "永久删除视频"), 80, root,
                DownloadState.Completed, 100, FilePath: permFile, CreatedAt: DateTimeOffset.UtcNow.AddMinutes(-1));
            await store.SaveAsync(keepTask);
            await store.SaveAsync(permTask);

            await using var queue = new DownloadQueue(new BlockedMedia(), store, Path.Combine(root, "cache"), () => "missing-ffmpeg");

            // Default remove moves completed record into recycle bin and preserves file.
            Assert.True(await queue.RemoveCompletedAsync(keepTask, deleteFile: false, moveToRecycleBin: true));
            Assert.Single(queue.RecycleBinSnapshot());
            Assert.True(File.Exists(keepFile));

            // Permanent delete skips recycle bin and optionally removes local file.
            Assert.True(await queue.RemoveCompletedAsync(permTask, deleteFile: true, moveToRecycleBin: false));
            Assert.Single(queue.RecycleBinSnapshot());
            Assert.False(File.Exists(permFile));

            // Restore returns record to Completed list.
            Assert.Equal(1, await queue.RestoreFromRecycleBinAsync([keepTask.Id]));
            Assert.Empty(queue.RecycleBinSnapshot());
            Assert.Single(queue.Snapshot(), t => t.Id == keepTask.Id && t.State == DownloadState.Completed);
            Assert.True(File.Exists(keepFile));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task ClearCompletedCanDeleteFilesAndMoveToRecycleBinOrSkipIt()
    {
        var dir = Directory.CreateTempSubdirectory();
        try
        {
            var root = dir.FullName;
            var store = new TaskStore(Path.Combine(root, "data"));
            var file1 = Path.Combine(root, "a.mp4");
            var file2 = Path.Combine(root, "b.mp4");
            await File.WriteAllTextAsync(file1, "a");
            await File.WriteAllTextAsync(file2, "b");

            var task1 = new DownloadTaskData(Guid.NewGuid(), SampleItem("video:a", "A"), 80, root,
                DownloadState.Completed, 100, FilePath: file1, CreatedAt: DateTimeOffset.UtcNow);
            var task2 = new DownloadTaskData(Guid.NewGuid(), SampleItem("video:b", "B"), 80, root,
                DownloadState.Completed, 100, FilePath: file2, CreatedAt: DateTimeOffset.UtcNow.AddMinutes(-1));
            await store.SaveAsync(task1);
            await store.SaveAsync(task2);

            await using var queue = new DownloadQueue(new BlockedMedia(), store, Path.Combine(root, "cache"), () => "missing-ffmpeg");
            var result = await queue.ClearCompletedDetailedAsync([task1, task2], deleteFiles: true, moveToRecycleBin: true);
            Assert.Equal(2, result.Removed);
            Assert.Equal(0, result.FileFailures);
            Assert.Empty(queue.Snapshot());
            Assert.Equal(2, queue.RecycleBinSnapshot().Count);
            Assert.False(File.Exists(file1));
            Assert.False(File.Exists(file2));

            var clearBin = await queue.ClearRecycleBinAsync(deleteFiles: false);
            Assert.Equal(2, clearBin.Removed);
            Assert.Empty(queue.RecycleBinSnapshot());
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task AutoPurgeRemovesExpiredRecordsWithoutDeletingLocalFiles()
    {
        var dir = Directory.CreateTempSubdirectory();
        try
        {
            var root = dir.FullName;
            var store = new TaskStore(Path.Combine(root, "data"));
            var fileOld = Path.Combine(root, "old.mp4");
            var fileNew = Path.Combine(root, "new.mp4");
            await File.WriteAllTextAsync(fileOld, "old");
            await File.WriteAllTextAsync(fileNew, "new");

            var now = DateTimeOffset.UtcNow;
            var oldTask = new DownloadTaskData(Guid.NewGuid(), SampleItem("video:old", "旧记录"), 80, root,
                DownloadState.Completed, 100, FilePath: fileOld, CreatedAt: now.AddDays(-20));
            var newTask = new DownloadTaskData(Guid.NewGuid(), SampleItem("video:new", "新记录"), 80, root,
                DownloadState.Completed, 100, FilePath: fileNew, CreatedAt: now.AddDays(-2));
            await store.MoveToRecycleBinAsync([
                new RecycledTaskData(oldTask, now.AddDays(-10)),
                new RecycledTaskData(newTask, now.AddDays(-2)),
            ]);

            await using var queue = new DownloadQueue(new BlockedMedia(), store, Path.Combine(root, "cache"), () => "missing-ffmpeg");
            Assert.Equal(2, queue.RecycleBinSnapshot().Count);

            var purged = await queue.PurgeExpiredRecycleBinAsync(retentionDays: 7, now: now);
            Assert.Equal(1, purged);
            Assert.Single(queue.RecycleBinSnapshot(), item => item.Task.Id == newTask.Id);
            // Auto purge must never silently delete local media files.
            Assert.True(File.Exists(fileOld));
            Assert.True(File.Exists(fileNew));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task BatchRedownloadQueuesSelectedMissingCompletedTasks()
    {
        var dir = Directory.CreateTempSubdirectory();
        try
        {
            var root = dir.FullName;
            var store = new TaskStore(Path.Combine(root, "data"));
            var t1 = new DownloadTaskData(Guid.NewGuid(), SampleItem("video:m1", "缺失1"), 80, root,
                DownloadState.Completed, 100, FilePath: Path.Combine(root, "m1.mp4"), CreatedAt: DateTimeOffset.UtcNow);
            var t2 = new DownloadTaskData(Guid.NewGuid(), SampleItem("video:m2", "缺失2"), 80, root,
                DownloadState.Completed, 100, FilePath: Path.Combine(root, "m2.mp4"), CreatedAt: DateTimeOffset.UtcNow.AddSeconds(-1));
            await store.SaveAsync(t1);
            await store.SaveAsync(t2);

            await using var queue = new DownloadQueue(new BlockedMedia(), store, Path.Combine(root, "cache"), () => "missing-ffmpeg");
            var added = await queue.RedownloadCompletedBatchAsync([t1.Id, t2.Id]);
            Assert.Equal(2, added);
            Assert.All(queue.Snapshot(), task => Assert.NotEqual(DownloadState.Completed, task.State));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            dir.Delete(recursive: true);
        }
    }
}
