using BiliDownload.Core;
using Microsoft.Data.Sqlite;
using Xunit;

namespace BiliDownload.Tests;

public sealed class DownloadQueuePersistenceTests : IDisposable
{
    private static readonly TimeSpan Timeout = TimeSpan.FromSeconds(10);
    private readonly DirectoryInfo root = Directory.CreateTempSubdirectory("bili-queue-db-");
    private readonly BiliClient media = new();
    private readonly TaskStore store;

    public DownloadQueuePersistenceTests() => store = new TaskStore(root.FullName);

    private DownloadQueue CreateQueue(INeteaseService? netease = null) =>
        new(media, store, Path.Combine(root.FullName, "cache"), () => "", netease);

    private static MediaItem Document(string id) => new(id, id, "", "", MediaKind.Video, 0, "", 0, 0, 1, "",
        X: new("1", "test", id, "markdown", ".md", Markdown: "test"));

    private static MediaItem Song => new("ne:1", "song", "", "", MediaKind.Video, 0, "", 0, 0, 1, "",
        Netease: new("1", "", "", "", 0, 0, 0));

    private void Execute(string sql)
    {
        using var db = new SqliteConnection(new SqliteConnectionStringBuilder
            { DataSource = Path.Combine(root.FullName, "tasks.db") }.ToString());
        db.Open();
        using var command = db.CreateCommand();
        command.CommandText = sql;
        command.ExecuteNonQuery();
    }

    [Fact]
    public async Task CorruptRowDoesNotHideValidTasksOnEitherSideAtStartup()
    {
        var before = new DownloadTaskData(Guid.NewGuid(), Document("before"), 0, root.FullName, DownloadState.Completed);
        var after = before with { Id = Guid.NewGuid(), Item = Document("after") };
        await store.SaveAsync(before);
        Execute($"""
            INSERT INTO tasks(id,data) VALUES ('{Guid.NewGuid()}', 'invalid JSON'), (NULL, 'null'), ('{Guid.NewGuid()}', 'null');
            INSERT INTO tasks(id,data) SELECT '{Guid.NewGuid()}', data FROM tasks WHERE id = '{before.Id}';
            """);
        await store.SaveAsync(after);

        await using var queue = CreateQueue();
        Assert.Equal(new[] { before.Id, after.Id }.Order(), queue.Snapshot().Select(t => t.Id).Order());
    }

    [Fact]
    public async Task RejectedInsertLeavesNoTaskAndDoesNotPreventRetry()
    {
        Execute("CREATE TRIGGER reject_insert BEFORE INSERT ON tasks BEGIN SELECT RAISE(ABORT, 'write failed'); END");
        await using var queue = CreateQueue();
        var item = Document("retry");
        await Assert.ThrowsAsync<SqliteException>(() => queue.EnqueueAsync([item], 0, root.FullName));
        Assert.Empty(queue.Snapshot());
        Assert.Empty(store.Load());

        Execute("DROP TRIGGER reject_insert");
        Assert.Equal(1, await queue.EnqueueAsync([item], 0, root.FullName));
        Assert.Equal(Assert.Single(queue.Snapshot()).Id, Assert.Single(store.Load()).Id);
    }

    [Fact]
    public async Task BlockedSqliteWriteDoesNotBlockReadersOrPublishPendingAdmissions()
    {
        using var release = new ManualResetEventSlim(true);
        await using var queue = CreateQueue(new BlockingCancellation(release));
        using var db = new SqliteConnection(new SqliteConnectionStringBuilder
            { DataSource = Path.Combine(root.FullName, "tasks.db") }.ToString());
        db.Open();
        using var transaction = db.BeginTransaction(deferred: false);
        var returned = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var first = Task.Run(() =>
        {
            var admission = queue.EnqueueAsync([Song], 320, root.FullName);
            returned.SetResult();
            return admission;
        });
        Task<int> second;
        try
        {
            await returned.Task.WaitAsync(Timeout);
            second = queue.EnqueueAsync([Song], 320, root.FullName);
            Assert.Empty(await Task.Run(queue.Snapshot).WaitAsync(Timeout));
            Assert.False(first.IsCompleted);
            Assert.False(second.IsCompleted);
        }
        finally { transaction.Rollback(); }
        Assert.Equal(1, await first.WaitAsync(Timeout));
        Assert.Equal(0, await second.WaitAsync(Timeout));
        Assert.Equal(Assert.Single(queue.Snapshot()).Id, Assert.Single(store.Load()).Id);
    }

    [Fact]
    public async Task RepeatedUpdateFailuresIncludingSavingFailedStateDoNotExhaustWorkers()
    {
        Execute("""
            CREATE TRIGGER reject_update BEFORE UPDATE ON tasks
            WHEN json_extract(NEW.data, '$.Item.Id') LIKE 'broken-%'
            BEGIN SELECT RAISE(ABORT, 'write failed'); END
            """);
        await using var queue = CreateQueue();
        queue.UpdateLimits(1, 0);
        var completed = new TaskCompletionSource<DownloadTaskData>(TaskCreationOptions.RunContinuationsAsynchronously);
        queue.TaskCompleted += task => completed.TrySetResult(task);
        var broken = Enumerable.Range(1, 8).Select(i => Document($"broken-{i}"));
        await queue.AddAsync(broken.Append(Document("healthy")), 0, root.FullName);

        var healthy = await completed.Task.WaitAsync(Timeout);
        Assert.Equal("healthy", healthy.Item.Id);
        Assert.Equal(healthy, store.Load().Single(t => t.Id == healthy.Id));
        Assert.Equal(8, queue.Snapshot().Count(t => t.State == DownloadState.Failed));
    }

    [Theory]
    [InlineData("remove")]
    [InlineData("clear")]
    [InlineData("redownload")]
    public async Task DisposeWaitsForInFlightCommandAndRejectsNewCommands(string action)
    {
        var task = new DownloadTaskData(Guid.NewGuid(), Song, 320, root.FullName, DownloadState.Completed);
        await store.SaveAsync(task);
        using var release = new ManualResetEventSlim();
        await using var queue = CreateQueue(new BlockingCancellation(release));
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        queue.Changed += () =>
        {
            entered.TrySetResult();
            release.Wait(Timeout);
        };

        var command = Task.Run(() => action switch
        {
            "clear" => queue.ApplyBatchAsync(QueueBatchAction.ClearCompleted),
            "redownload" => queue.RedownloadCompletedAsync(task.Id),
            _ => queue.RemoveAsync(task.Id)
        });
        Task first, second;
        try
        {
            await entered.Task.WaitAsync(Timeout);
            first = queue.DisposeAsync().AsTask();
            second = queue.DisposeAsync().AsTask();
            await Assert.ThrowsAsync<ObjectDisposedException>(() => queue.AddAsync([Document("late")], 0, root.FullName));
            Assert.False(first.IsCompleted);
            Assert.False(second.IsCompleted);
        }
        finally { release.Set(); }
        await Task.WhenAll(first, second, command).WaitAsync(Timeout);
        if (action == "redownload")
            Assert.Equal(DownloadState.Paused, Assert.Single(store.Load()).State);
        else Assert.Empty(store.Load());
    }

    [Fact]
    public async Task ProgressTicksReadOnlyWorkersUntilATaskChangesState()
    {
        var service = new MeasuredSong();
        await using var queue = CreateQueue(service);
        var empty = queue.Snapshot(out var emptyRevision);
        Assert.Empty(empty);
        await queue.AddAsync([Song], 320, root.FullName);
        var report = await service.Started.Task.WaitAsync(Timeout);
        Assert.False(queue.TryReadProgress(emptyRevision, []));
        var rows = queue.Snapshot(out var revision).ToArray();
        var original = Assert.Single(rows);
        for (var step = 1; step <= 100; step++) report(step / 100d);
        Assert.True(queue.TryReadProgress(revision, rows));
        Assert.Equal(100, rows[0].Progress);
        Assert.NotSame(original, rows[0]);
        await queue.SetStateAsync(original.Id, DownloadState.Paused).WaitAsync(Timeout);
        report(0.1);
        Assert.False(queue.TryReadProgress(revision, rows));
        Assert.Equal(DownloadState.Paused, Assert.Single(queue.Snapshot()).State);
        await queue.RemoveAsync(original.Id);
        Assert.False(queue.TryReadProgress(revision, rows));
    }

    private sealed class MeasuredSong : INeteaseService
    {
        public TaskCompletionSource<Action<double>> Started { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public async Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string workDirectory,
            Action<double>? progress, CancellationToken ct = default)
        {
            Started.TrySetResult(progress!);
            await Task.Delay(System.Threading.Timeout.Infinite, ct);
            throw new InvalidOperationException();
        }
    }

    [Fact]
    public async Task RapidResumeWaitsForOldExecutionAndIgnoresItsLateFailure()
    {
        var service = new DelayedExit();
        await using var queue = CreateQueue(service);
        await queue.AddAsync([Song], 320, root.FullName);
        await service.Started.Task.WaitAsync(Timeout);
        var id = Assert.Single(queue.Snapshot()).Id;
        try
        {
            await queue.SetStateAsync(id, DownloadState.Paused).WaitAsync(Timeout);
            await queue.SetStateAsync(id, DownloadState.Queued).WaitAsync(Timeout);
            // A second worker can run independent work while the first execution unwinds.
            var other = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            queue.TaskCompleted += _ => other.TrySetResult();
            await queue.AddAsync([Document("unrelated")], 0, root.FullName);
            await other.Task.WaitAsync(Timeout);
            Assert.False(service.Resumed.Task.IsCompleted);
            Assert.Equal(DownloadState.Queued, store.Load().Single(t => t.Id == id).State);
        }
        finally { service.Exit.TrySetResult(); }
        await service.Resumed.Task.WaitAsync(Timeout);
        Assert.Equal(DownloadState.Downloading, store.Load().Single(t => t.Id == id).State);
        await queue.RemoveAsync(id).WaitAsync(Timeout);
        Assert.DoesNotContain(store.Load(), t => t.Id == id);
    }

    private sealed class DelayedExit : INeteaseService
    {
        public TaskCompletionSource Started { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Exit { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Resumed { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public async Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string workDirectory,
            Action<double>? progress, CancellationToken ct = default)
        {
            if (Started.TrySetResult())
            {
                await Exit.Task.WaitAsync(Timeout);
                throw new BiliException("Old revision failed after cancellation.");
            }
            Resumed.TrySetResult();
            await Task.Delay(System.Threading.Timeout.Infinite, ct);
            throw new InvalidOperationException();
        }
    }

    [Theory]
    [InlineData("pause")]
    [InlineData("batch")]
    [InlineData("remove")]
    [InlineData("cancel")]
    public async Task CancellationCallbacksDoNotBlockSnapshot(string action)
    {
        using var release = new ManualResetEventSlim();
        var service = new BlockingCancellation(release);
        await using var queue = CreateQueue(service);
        await queue.AddAsync([Song], 320, root.FullName);
        await service.Started.Task.WaitAsync(Timeout);
        var id = Assert.Single(queue.Snapshot()).Id;
        var change = Task.Run(() => action switch
        {
            "pause" => queue.SetStateAsync(id, DownloadState.Paused),
            "cancel" => queue.SetStateAsync(id, DownloadState.Canceled),
            "batch" => queue.ApplyBatchAsync(QueueBatchAction.PauseAll),
            _ => queue.RemoveAsync(id)
        });
        try
        {
            await service.Canceling.Task.WaitAsync(Timeout);
            var snapshot = await Task.Run(queue.Snapshot).WaitAsync(TimeSpan.FromSeconds(3));
            if (action == "remove") Assert.Empty(snapshot);
            else if (action == "cancel")
            {
                Assert.Equal(DownloadState.Canceled, Assert.Single(snapshot).State);
                await queue.SetStateAsync(id, DownloadState.Paused).WaitAsync(Timeout);
                await queue.SetStateAsync(id, DownloadState.Queued).WaitAsync(Timeout);
                Assert.Equal(DownloadState.Canceled, Assert.Single(queue.Snapshot()).State);
            }
            else Assert.Equal(DownloadState.Paused, Assert.Single(snapshot).State);
        }
        finally { release.Set(); }
        await change.WaitAsync(Timeout);
        Assert.Equal(queue.Snapshot(), store.Load());
    }

    private sealed class BlockingCancellation(ManualResetEventSlim release) : INeteaseService
    {
        public TaskCompletionSource Started { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Canceling { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public async Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string workDirectory,
            Action<double>? progress, CancellationToken ct = default)
        {
            var canceled = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            using var registration = ct.Register(() =>
            {
                Canceling.TrySetResult();
                release.Wait(Timeout);
                canceled.TrySetResult();
            });
            Started.TrySetResult();
            await canceled.Task;
            throw new OperationCanceledException(ct);
        }
    }

    public void Dispose()
    {
        media.Dispose();
        SqliteConnection.ClearAllPools();
        root.Delete(recursive: true);
    }
}
