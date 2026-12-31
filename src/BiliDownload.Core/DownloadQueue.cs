using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading.Channels;

namespace BiliDownload.Core;

public sealed class DownloadQueue : IAsyncDisposable
{
    private readonly IMediaService media;
    private readonly TaskStore store;
    private readonly Func<string> ffmpeg;
    private readonly INeteaseService? netease;
    private readonly Func<AppSettings>? settings;
    private readonly MediaDownloader downloader;
    private readonly IDanmakuMuxer danmakuMuxer;
    private readonly IVideoCompressor videoCompressor;
    private readonly Func<string, CancellationToken, Task> checkFfmpeg;
    private readonly Func<string, IReadOnlyList<string>, string?, string, CancellationToken, Task>? customMergeVideo;
    private Task MergeVideoAsync(string executable, IReadOnlyList<string> videos, string? audio, string output,
        CancellationToken ct, Func<double, Task>? onProgress = null) =>
        customMergeVideo != null
            ? customMergeVideo(executable, videos, audio, output, ct)
            : MediaDownloader.MergeAsync(executable, videos, audio, output, ct, onProgress);
    private readonly HttpClient? coverRequests;
    private readonly string cache;
    private readonly object sync = new();
    // Guarded by sync. Only Report may change a row without invalidating its position and state.
    private long structureRevision;
    private sealed class TaskContext(DownloadTaskData data)
    {
        public DownloadTaskData Data = data;
        public int Revision;
        public Execution? Running;
        public bool Restart;
        public bool Unsaved;
    }

    private sealed class Execution
    {
        private readonly CancellationTokenSource stop = new();
        private Task? cancellation;
        public CancellationToken Token => stop.Token;
        public readonly TaskCompletionSource Finished = new(TaskCreationOptions.RunContinuationsAsynchronously);

        // Pause, removal and shutdown can all request cancellation of the same execution.
        // Share the first callback drain, and never dispose the source while it is in use.
        public async Task CancelAsync()
        {
            var done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            if (Interlocked.CompareExchange(ref cancellation, done.Task, null) is { } pending)
            {
                await pending.ConfigureAwait(false);
                return;
            }
            try { await stop.CancelAsync().ConfigureAwait(false); }
            catch (AggregateException ex) { Trace.TraceError("Download cancellation callback failed: {0}", ex); }
            finally { done.TrySetResult(); }
        }

        public async Task FinishAsync()
        {
            if (Interlocked.CompareExchange(ref cancellation, Task.CompletedTask, null) is { } pending)
                await pending.ConfigureAwait(false);
            stop.Dispose();
            Finished.TrySetResult();
        }
    }

    private readonly Dictionary<Guid, TaskContext> tasks = new();
    private readonly Dictionary<Guid, RecycledTaskData> recycleBin = new();
    private readonly HashSet<Guid> waitingForAttachments = new();
    private readonly Channel<(Guid Id, int Revision)> channel = Channel.CreateUnbounded<(Guid, int)>();
    private readonly Channel<Func<Task>> commits = Channel.CreateUnbounded<Func<Task>>(new() { SingleReader = true });
    private readonly Task writer;
    private readonly CancellationTokenSource shutdown = new();
    private readonly TaskCompletionSource commandsFinished = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private int commands;
    private Task? disposal;
    private TaskCompletionSource workerCapacity = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private int concurrentDownloads = 2;
    private int taskSpeedLimitKbPerSecond;
    private int activeWorkers;
    private readonly Task[] workers;
    public event Action? Changed;
    public event Action? RecycleBinChanged;
    /// <summary>Raised on a queue worker after a completed download has been published and saved.</summary>
    public event Action<DownloadTaskData>? TaskCompleted;

    public DownloadQueue(IMediaService media, TaskStore store, string cache, Func<string> ffmpeg, INeteaseService? netease = null,
        Func<AppSettings>? settings = null, DanmakuMuxer? danmakuMuxer = null, IVideoCompressor? videoCompressor = null)
        : this(media, store, cache, ffmpeg, netease, settings, (IDanmakuMuxer)(danmakuMuxer ?? new DanmakuMuxer()), videoCompressor: videoCompressor) { }

    internal DownloadQueue(IMediaService media, TaskStore store, string cache, Func<string> ffmpeg, INeteaseService? netease,
        Func<AppSettings>? settings, IDanmakuMuxer danmakuMuxer, MediaDownloader? downloader = null,
        Func<string, IReadOnlyList<string>, string?, string, CancellationToken, Task>? mergeVideo = null,
        Func<string, CancellationToken, Task>? checkFfmpeg = null,
        IVideoCompressor? videoCompressor = null)
    {
        this.media = media; this.store = store; this.cache = cache; this.ffmpeg = ffmpeg; this.netease = netease;
        this.settings = settings;
        Func<NetworkSettings>? network = settings == null ? null : () => settings().EffectiveNetwork;
        this.downloader = downloader ?? new(network: network);
        this.danmakuMuxer = danmakuMuxer;
        this.videoCompressor = videoCompressor ?? new VideoCompressor();
        this.checkFfmpeg = checkFfmpeg ?? MediaDownloader.CheckFfmpegAsync;
        this.customMergeVideo = mergeVideo;
        coverRequests = network == null ? null : AudioExporter.CreateCoverClient(network);
        if (settings?.Invoke() is { } initial)
            UpdateLimits(initial.ConcurrentDownloads, initial.TaskSpeedLimitKbPerSecond);
        foreach (var item in store.Load())
        {
            tasks[item.Id] = new(RestoreTask(item));
        }
        var initialRetention = RecycleBinPolicy.NormalizeAutoDeleteDays(settings?.Invoke().RecycleBinAutoDeleteDays ?? 0);
        var now = DateTimeOffset.UtcNow;
        foreach (var recycled in store.LoadRecycleBin())
        {
            if (RecycleBinPolicy.IsExpired(recycled.DeletedAt, initialRetention, now)) continue;
            recycleBin[recycled.Task.Id] = recycled;
        }
        writer = Task.Run(async () =>
        {
            await foreach (var commit in commits.Reader.ReadAllAsync()) await commit();
        });
        if (initialRetention > 0)
        {
            var cutoff = now.AddDays(-initialRetention);
            _ = commits.Writer.TryWrite(() => store.PurgeExpiredRecycleBinAsync(cutoff));
        }
        workers = Enumerable.Range(0, 4).Select(_ => Task.Run(WorkerAsync)).ToArray();
    }

    private DownloadTaskData[] CaptureTasks()
    {
        lock (sync) return tasks.Values.Select(t => t.Data).ToArray();
    }

    internal static DownloadTaskData RestoreTask(DownloadTaskData item) =>
        item.State is DownloadState.Completed or DownloadState.Canceled or DownloadState.Failed ? item :
            item with { State = DownloadState.Paused, Message = "上次下载已暂停，可继续" };

    public IReadOnlyList<DownloadTaskData> Snapshot() => Snapshot(out _);

    public IReadOnlyList<DownloadTaskData> Snapshot(out long revision)
    {
        DownloadTaskData[] captured;
        lock (sync)
        {
            revision = structureRevision;
            captured = tasks.Values.Select(t => t.Data).ToArray();
        }
        return captured.OrderByDescending(t => t.CreatedAt).ToArray();
    }

    // A UI tick can reuse its ordering and filter membership and read only the running workers.
    public bool TryReadProgress(long revision, Span<DownloadTaskData> running)
    {
        lock (sync)
        {
            if (revision != structureRevision) return false;
            foreach (ref var row in running)
            {
                if (!tasks.TryGetValue(row.Id, out var context) || context.Data.State != row.State ||
                    row.State is not (DownloadState.Downloading or DownloadState.Merging)) return false;
                row = context.Data;
            }
            return true;
        }
    }

    // Only this FIFO consumer changes durable state. It validates revisions before doing
    // I/O and publishes committed results under sync. Progress samples need no disk write.
    private Task<T> CommitAsync<T>(Func<Task<T>> action)
    {
        var done = new TaskCompletionSource<T>(TaskCreationOptions.RunContinuationsAsynchronously);
        if (!commits.Writer.TryWrite(async () =>
        {
            try { done.TrySetResult(await action()); }
            catch (Exception ex) { done.TrySetException(ex); }
        })) throw new ObjectDisposedException(nameof(DownloadQueue));
        return done.Task;
    }

    private void Schedule(TaskContext context)
    {
        if (!channel.Writer.TryWrite((context.Data.Id, context.Revision)))
            throw new ObjectDisposedException(nameof(DownloadQueue));
    }

    private Command EnterCommand()
    {
        lock (sync)
        {
            ObjectDisposedException.ThrowIf(disposal != null, this);
            commands++;
            return new(this);
        }
    }

    private readonly struct Command(DownloadQueue queue) : IDisposable
    {
        public void Dispose()
        {
            lock (queue.sync)
                if (--queue.commands == 0 && queue.disposal != null) queue.commandsFinished.TrySetResult();
        }
    }

    public void UpdateLimits(int concurrentDownloads, int taskSpeedLimitKbPerSecond)
    {
        var count = AppSettings.NormalizeConcurrentDownloads(concurrentDownloads);
        lock (sync)
        {
            Volatile.Write(ref this.taskSpeedLimitKbPerSecond, AppSettings.NormalizeTaskSpeedLimit(taskSpeedLimitKbPerSecond));
            if (this.concurrentDownloads == count) return;
            this.concurrentDownloads = count;
            SignalWorkerCapacity();
        }
    }

    // Called under sync after the active count or its limit changes.
    private void SignalWorkerCapacity()
    {
        var previous = workerCapacity;
        workerCapacity = new(TaskCreationOptions.RunContinuationsAsynchronously);
        previous.TrySetResult();
    }

    private async Task<(Guid Id, int Revision)?> ReadNextAsync()
    {
        while (await channel.Reader.WaitToReadAsync(shutdown.Token))
        {
            Task capacity;
            lock (sync)
            {
                if (activeWorkers < concurrentDownloads)
                {
                    if (!channel.Reader.TryRead(out var next)) continue;
                    activeWorkers++;
                    return next;
                }
                capacity = workerCapacity.Task;
            }
            await capacity.WaitAsync(shutdown.Token);
        }
        return null;
    }

    public Task AddAsync(IEnumerable<MediaItem> items, int quality, string directory, IReadOnlyDictionary<string, string>? fileNames = null, string? formatId = null, AudioOutput? audio = null, bool allowCompletedDuplicate = false,
        string? fileNameTemplate = null, BiliDanmakuFormat? danmakuFormatOverride = null, bool? danmakuShowBvidIntroOverride = null,
        bool? danmakuIncludeRegularOverride = null, bool? danmakuIncludeAdvancedOverride = null,
        VideoCompressionPreset? videoCompression = null) =>
        EnqueueAsync(items, quality, directory, fileNames, formatId, audio, allowCompletedDuplicate, fileNameTemplate,
            danmakuFormatOverride, danmakuShowBvidIntroOverride, danmakuIncludeRegularOverride, danmakuIncludeAdvancedOverride,
            videoCompression);

    public async Task<int> EnqueueAsync(IEnumerable<MediaItem> items, int quality, string directory, IReadOnlyDictionary<string, string>? fileNames = null, string? formatId = null, AudioOutput? audio = null, bool allowCompletedDuplicate = false,
        string? fileNameTemplate = null, BiliDanmakuFormat? danmakuFormatOverride = null, bool? danmakuShowBvidIntroOverride = null,
        bool? danmakuIncludeRegularOverride = null, bool? danmakuIncludeAdvancedOverride = null,
        VideoCompressionPreset? videoCompression = null)
    {
        using var command = EnterCommand();
        var preferences = settings?.Invoke();
        var groupCollections = preferences?.AutoCollectionDirectory == true;
        var added = 0;
        foreach (var item in items)
        {
            var output = audio;
            if (output == null && item.IsExternalAudioItem && item.ExternalAttachment != "bgm")
            {
                var ep = item.ExternalPlatform!.Value;
                if (media is not MediaRouter router) throw YoutubeEngine.ExternalFailure(ep, "Engine");
                var track = (await router.AudioAsync(item, shutdown.Token)).FirstOrDefault() ??
                    throw YoutubeEngine.ExternalFailure(ep, "NoAudio");
                output = new(track);
            }
            var destination = groupCollections ? FileNaming.CollectionDirectory(directory, item) : directory;
            var fileName = fileNames != null && fileNames.TryGetValue(item.Id, out var name)
                ? FileNaming.Normalize(name, output?.Extension ?? item.ItemExtension()) : null;
            var queuedTemplate = item.Netease == null ? null : fileNameTemplate ??
                (fileName != null ? null : preferences?.FileNameTemplate ?? FileNaming.DefaultTemplate);
            var data = new DownloadTaskData(Guid.NewGuid(), item, quality, destination, CreatedAt: DateTimeOffset.UtcNow,
                OutputFileName: fileName, FormatId: formatId, AudioOutput: output, OutputFileNameTemplate: queuedTemplate,
                DanmakuFormatOverride: danmakuFormatOverride,
                DanmakuShowBvidIntroOverride: danmakuShowBvidIntroOverride,
                DanmakuIncludeRegularOverride: danmakuIncludeRegularOverride,
                DanmakuIncludeAdvancedOverride: danmakuIncludeAdvancedOverride,
                VideoCompression: videoCompression is > VideoCompressionPreset.None ? videoCompression : null);
            if (await CommitAsync(async () =>
            {
                lock (sync)
                    if (tasks.Values.Any(t => SameDownload(t.Data, item, quality, output) &&
                        (IsActive(t.Data) || !allowCompletedDuplicate && t.Data.State == DownloadState.Completed))) return false;
                await store.SaveAsync(data);
                lock (sync)
                {
                    var context = new TaskContext(data);
                    tasks.Add(data.Id, context);
                    structureRevision++;
                    Schedule(context);
                }
                return true;
            }).ConfigureAwait(false)) added++;
        }
        NotifyChanged();
        return added;
    }

    public async Task<bool> RedownloadCompletedAsync(Guid id)
    {
        using var command = EnterCommand();
        var changed = await CommitAsync(async () =>
        {
            DownloadTaskData old;
            lock (sync)
            {
                if (!tasks.TryGetValue(id, out var context) || context.Data.State != DownloadState.Completed) return false;
                old = context.Data;
                if (tasks.Values.Any(t => IsActive(t.Data) && SameDownload(t.Data, old.Item, old.Quality, old.AudioOutput)))
                    return false;
            }
            var data = InState(old, DownloadState.Queued) with
            {
                CreatedAt = DateTimeOffset.UtcNow,
                Progress = 0,
                FilePath = null,
                FileIdentity = null,
                OutputFileName = old.FinalFileName ?? old.OutputFileName,
                OutputFileNameTemplate = null,
                FinalFileName = null,
            };
            await store.SaveAsync(data);
            lock (sync) ChangeStateLocked(data);
            return true;
        }).ConfigureAwait(false);
        if (changed) NotifyChanged();
        return changed;
    }

    public async Task<int> RedownloadCompletedBatchAsync(IEnumerable<Guid> ids)
    {
        var targets = ids.Distinct().ToArray();
        if (targets.Length == 0) return 0;
        using var command = EnterCommand();
        var added = await CommitAsync(async () =>
        {
            var updated = new List<DownloadTaskData>(targets.Length);
            lock (sync)
            {
                var queuedInBatch = new List<DownloadTaskData>();
                foreach (var id in targets)
                {
                    if (!tasks.TryGetValue(id, out var context) || context.Data.State != DownloadState.Completed) continue;
                    var old = context.Data;
                    if (tasks.Values.Any(t => IsActive(t.Data) && SameDownload(t.Data, old.Item, old.Quality, old.AudioOutput)))
                        continue;
                    if (queuedInBatch.Any(t => SameDownload(t, old.Item, old.Quality, old.AudioOutput)))
                        continue;
                    var next = InState(old, DownloadState.Queued) with
                    {
                        CreatedAt = DateTimeOffset.UtcNow,
                        Progress = 0,
                        FilePath = null,
                        FileIdentity = null,
                        OutputFileName = old.FinalFileName ?? old.OutputFileName,
                        OutputFileNameTemplate = null,
                        FinalFileName = null,
                    };
                    queuedInBatch.Add(next);
                    updated.Add(next);
                }
            }
            if (updated.Count == 0) return 0;
            await store.SaveBatchAsync(updated).ConfigureAwait(false);
            lock (sync)
            {
                foreach (var item in updated) ChangeStateLocked(item);
            }
            return updated.Count;
        }).ConfigureAwait(false);
        if (added > 0) NotifyChanged();
        return added;
    }

    public IReadOnlyList<RecycledTaskData> RecycleBinSnapshot()
    {
        lock (sync) return recycleBin.Values.OrderByDescending(item => item.DeletedAt).ToArray();
    }

    private static bool IsActive(DownloadTaskData task) =>
        task.State is DownloadState.Queued or DownloadState.Downloading or DownloadState.Merging or DownloadState.Paused;

    private static bool SameDownload(DownloadTaskData task, MediaItem item, int quality, AudioOutput? audio)
    {
        if (task.Quality != quality) return false;
        // NetEase replaces the provisional track after a downgrade. The requested quality
        // and encoder rate survive that replacement, including in older persisted tasks.
        if (item.Netease != null || task.Item.Netease != null)
            return item.Netease is { SongId.Length: > 0 } song && song.SongId == task.Item.Netease?.SongId &&
                (task.AudioOutput?.Mp3Kbps ?? 0) == (audio?.Mp3Kbps ?? 0);
        return task.Item.X?.OutputExtension == item.X?.OutputExtension &&
            (task.Item.YoutubeId ?? task.Item.Id) == (item.YoutubeId ?? item.Id) &&
            task.AudioOutput?.Track.Id == audio?.Track.Id && task.AudioOutput?.Mp3Kbps == audio?.Mp3Kbps;
    }

    internal static DownloadTaskData? UserTransition(DownloadTaskData task, DownloadState state)
    {
        if (task.State is DownloadState.Completed or DownloadState.Canceled) return null;
        // A queued pause click may arrive after the worker reported a failure.
        if (state == DownloadState.Paused && !QueueBatch.CanApply(task, QueueBatchAction.PauseAll)) return null;
        if (state == DownloadState.Queued && task.State is not (DownloadState.Paused or DownloadState.Failed)) return null;
        return InState(task, state);
    }

    public async Task SetStateAsync(Guid id, DownloadState state)
    {
        using var command = EnterCommand();
        var result = await CommitAsync<(bool Changed, Execution? Running)>(async () =>
        {
            DownloadTaskData old;
            lock (sync)
            {
                if (!tasks.TryGetValue(id, out var context)) return default;
                old = context.Data;
            }
            var data = UserTransition(old, state);
            if (data == null) return default;
            await store.SaveAsync(data);
            lock (sync) return (true, ChangeStateLocked(data));
        }).ConfigureAwait(false);
        if (!result.Changed) return;
        if (result.Running != null) await result.Running.CancelAsync().ConfigureAwait(false);
        NotifyChanged();
        if (state == DownloadState.Canceled)
        {
            if (result.Running != null) await result.Running.Finished.Task.ConfigureAwait(false);
            DeleteCache(id);
        }
    }

    public Task<int> ApplyBatchAsync(QueueBatchAction action) => ApplyBatchAsync(action, null);

    public Task<int> ClearCompletedAsync(IEnumerable<DownloadTaskData> expected) =>
        ClearCompletedAsync(expected, moveToRecycleBin: true);

    public async Task<int> ClearCompletedAsync(IEnumerable<DownloadTaskData> expected, bool moveToRecycleBin) =>
        (await ClearCompletedDetailedAsync(expected, deleteFiles: false, moveToRecycleBin).ConfigureAwait(false)).Removed;

    public async Task<CompletedRemovalResult> ClearCompletedDetailedAsync(
        IEnumerable<DownloadTaskData> expected,
        bool deleteFiles = false,
        bool moveToRecycleBin = true,
        DeleteVideoFileScope deleteScope = DeleteVideoFileScope.Both)
    {
        using var command = EnterCommand();
        var confirmed = expected.DistinctBy(task => task.Id).ToDictionary(task => task.Id);
        if (confirmed.Count == 0) return default;
        var result = await CommitAsync<(int Removed, int FileFailures, bool Recycled, Guid[] Ids)>(async () =>
        {
            var eligible = CaptureTasks().Where(task =>
                task.State == DownloadState.Completed &&
                confirmed.TryGetValue(task.Id, out var previous) &&
                SameCompletedRecord(task, previous))
                .OrderBy(task => task.CreatedAt).ToArray();
            if (eligible.Length == 0) return (Removed: 0, FileFailures: 0, Recycled: false, Ids: Array.Empty<Guid>());
            var deletedAt = DateTimeOffset.UtcNow;
            var recycledItems = moveToRecycleBin
                ? eligible.Select((task, idx) => new RecycledTaskData(task, deletedAt.AddMilliseconds(idx))).ToArray()
                : [];
            if (moveToRecycleBin)
                await store.MoveToRecycleBinAsync(recycledItems).ConfigureAwait(false);
            else
                await store.DeleteBatchAsync(eligible.Select(task => task.Id).ToArray()).ConfigureAwait(false);

            lock (sync)
            {
                foreach (var task in eligible) DetachTaskLocked(task.Id);
                foreach (var item in recycledItems) recycleBin[item.Task.Id] = item;
            }
            var fileFailures = 0;
            if (deleteFiles)
            {
                var deletedPaths = new HashSet<string>(OperatingSystem.IsWindows() ? StringComparer.OrdinalIgnoreCase : StringComparer.Ordinal);
                foreach (var task in eligible)
                {
                    fileFailures += DeleteOutputsForTask(task, deleteScope, deletedPaths, checkRecycleBin: false);
                }
            }
            return (eligible.Length, fileFailures, moveToRecycleBin, eligible.Select(task => task.Id).ToArray());
        }).ConfigureAwait(false);
        if (result.Removed == 0) return default;
        NotifyChanged();
        if (result.Recycled) NotifyRecycleBinChanged();
        foreach (var id in result.Ids) DeleteCache(id);
        return new CompletedRemovalResult(result.Removed, result.FileFailures);
    }

    private async Task<int> ApplyBatchAsync(QueueBatchAction action, IEnumerable<DownloadTaskData>? selected)
    {
        using var command = EnterCommand();
        var expected = selected?.DistinctBy(task => task.Id).ToDictionary(task => task.Id);
        var target = QueueBatch.TargetState(action);
        var affected = await CommitAsync(async () =>
        {
            var eligible = CaptureTasks().Where(task => QueueBatch.CanApply(task, action) && (expected == null ||
                expected.TryGetValue(task.Id, out var previous) && SameCompletedRecord(task, previous)))
                .OrderBy(task => task.CreatedAt).ToArray();
            var changes = new List<(Guid Id, Execution? Running)>(eligible.Length);
            if (eligible.Length == 0) return changes;
            if (target == null)
            {
                await store.DeleteBatchAsync(eligible.Select(task => task.Id).ToArray());
                lock (sync)
                    foreach (var task in eligible) changes.Add((task.Id, DetachTaskLocked(task.Id)));
            }
            else
            {
                var updated = eligible.Select(task => InState(task, target.Value)).ToArray();
                await store.SaveBatchAsync(updated);
                lock (sync)
                    foreach (var task in updated) changes.Add((task.Id, ChangeStateLocked(task)));
            }
            return changes;
        }).ConfigureAwait(false);

        if (affected.Count == 0) return 0;
        await Task.WhenAll(affected.Select(change => change.Running).OfType<Execution>()
            .Select(running => running.CancelAsync())).ConfigureAwait(false);
        NotifyChanged();
        if (target == null)
        {
            foreach (var (id, running) in affected)
            {
                if (running != null) await running.Finished.Task.ConfigureAwait(false);
                DeleteCache(id);
            }
        }
        return affected.Count;
    }

    private static DownloadTaskData InState(DownloadTaskData task, DownloadState state) => task with
    {
        State = state,
        Transfer = null,
        FailureKind = null,
        Extras = null,
        Message = state switch { DownloadState.Paused => "已暂停", DownloadState.Canceled => "已取消", _ => "等待下载" }
    };

    private Execution? ChangeStateLocked(DownloadTaskData task)
    {
        structureRevision++;
        var context = tasks[task.Id];
        context.Revision++;
        context.Data = task;
        context.Restart = context.Unsaved = false;
        waitingForAttachments.Remove(task.Id);
        if (task.State == DownloadState.Queued) Schedule(context);
        else WakeDocuments(task.Id);
        return context.Running;
    }

    private Execution? DetachTaskLocked(Guid id)
    {
        structureRevision++;
        tasks.Remove(id, out var context);
        waitingForAttachments.Remove(id);
        WakeDocuments(id);
        return context!.Running;
    }

    private void WakeDocuments(Guid attachment)
    {
        foreach (var id in waitingForAttachments.ToArray())
        {
            var context = tasks[id];
            if (context.Data.Item.X?.Related?.Contains(attachment.ToString()) != true) continue;
            waitingForAttachments.Remove(id);
            Schedule(context);
        }
    }

    private void NotifyChanged()
    {
        if (Changed is not { } handlers) return;
        foreach (Action handler in handlers.GetInvocationList())
        {
            try { handler(); }
            catch (Exception ex) { Trace.TraceError("Queue listener failed ({0}).", ex.GetType().Name); }
        }
    }

    private void NotifyRecycleBinChanged()
    {
        if (RecycleBinChanged is not { } handlers) return;
        foreach (Action handler in handlers.GetInvocationList())
        {
            try { handler(); }
            catch (Exception ex) { Trace.TraceError("Recycle bin listener failed ({0}).", ex.GetType().Name); }
        }
    }

    private async Task UpdateAsync(Guid id, int revision, Func<DownloadTaskData, DownloadTaskData> update)
    {
        var completed = false;
        var data = await CommitAsync<DownloadTaskData?>(async () =>
        {
            DownloadTaskData previous;
            lock (sync)
            {
                if (!tasks.TryGetValue(id, out var context) || context.Revision != revision) return null;
                previous = context.Data;
            }
            // File publication is ordered with pause and remove, but never holds sync.
            var next = update(previous);
            if (next.State != DownloadState.Downloading && next.Transfer != null) next = next with { Transfer = null };
            var saved = false;
            try
            {
                await store.SaveAsync(next);
                saved = true;
            }
            catch (Exception ex) when (next.State is DownloadState.Completed or DownloadState.Failed)
            {
                // Never lose a published path or leave a workerless Queued task on a second write failure.
                Trace.TraceError("Could not persist terminal download state ({0}).", ex.GetType().Name);
                next = next with { Message = next.Message + "（任务记录保存失败）" };
            }
            lock (sync)
            {
                var context = tasks[id];
                context.Data = next;
                structureRevision++;
                context.Unsaved = !saved;
                if (next.State is DownloadState.Completed or DownloadState.Failed) WakeDocuments(id);
            }
            completed = saved && next.State == DownloadState.Completed;
            return next;
        }).ConfigureAwait(false);
        if (data == null) return;
        NotifyChanged();
        if (completed && TaskCompleted is { } handlers)
        {
            foreach (Action<DownloadTaskData> handler in handlers.GetInvocationList())
            {
                try { handler(data); }
                catch (Exception ex) { Trace.TraceError("Download completion listener failed ({0}).", ex.GetType().Name); }
            }
        }
    }

    private void Report(Guid id, int revision, Func<DownloadTaskData, DownloadTaskData> update)
    {
        lock (sync)
        {
            if (!tasks.TryGetValue(id, out var context) || context.Revision != revision ||
                context.Data.State is not (DownloadState.Downloading or DownloadState.Merging)) return;
            var data = update(context.Data);
            if (data == context.Data) return;
            context.Data = data;
        }
        NotifyChanged();
    }

    private async Task WorkerAsync()
    {
        try
        {
            while (await ReadNextAsync() is { } next)
            {
                try { await ExecuteAsync(next.Id, next.Revision); }
                catch (Exception ex)
                {
                    Trace.TraceError("Download worker failed for {0} ({1}).", next.Id, ex.GetType().Name);
                }
                finally
                {
                    lock (sync)
                    {
                        activeWorkers--;
                        SignalWorkerCapacity();
                    }
                }
            }
        }
        catch (OperationCanceledException) when (shutdown.IsCancellationRequested) { }
    }

    private async Task ExecuteAsync(Guid id, int revision)
    {
        Execution execution;
        DownloadTaskData item;
        lock (sync)
        {
            if (!tasks.TryGetValue(id, out var context) || context.Revision != revision ||
                context.Data.State != DownloadState.Queued || shutdown.IsCancellationRequested) return;
            if (context.Running != null)
            {
                // Defer a rapid resume until the old worker relinquishes this task's cache.
                context.Restart = true;
                return;
            }
            item = context.Data;
            if (item.Item.X?.Related is { Length: > 0 } dependencies && dependencies.Any(key =>
                Guid.TryParse(key, out var dependency) && tasks.TryGetValue(dependency, out var task) &&
                task.Data.State is DownloadState.Downloading or DownloadState.Merging or DownloadState.Queued))
            {
                waitingForAttachments.Add(id);
                return;
            }
            execution = context.Running = new();
        }
        try
        {
            await DownloadAsync(item, revision, execution.Token);
        }
        catch (Exception ex) when (execution.Token.IsCancellationRequested && IsNetworkFailure(ex)) { }
        catch (Exception ex)
        {
            await UpdateAsync(id, revision, t => t with
            {
                State = DownloadState.Failed,
                Message = FailureMessage(ex),
                FailureKind = (ex as BiliException)?.Kind,
            });
        }
        finally
        {
            await execution.FinishAsync();
            lock (sync)
            {
                if (tasks.TryGetValue(id, out var context))
                {
                    context.Running = null;
                    if (context.Restart)
                    {
                        context.Restart = false;
                        Schedule(context);
                    }
                }
            }
        }
    }

    private async Task DownloadAsync(DownloadTaskData item, int revision, CancellationToken ct)
    {
        var id = item.Id;
        using var tickerStop = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var transfer = new DownloadTransfer(() => Volatile.Read(ref taskSpeedLimitKbPerSecond),
            sample => Report(id, revision, t => t.State == DownloadState.Downloading ? t with { Transfer = sample } : t));
        var ticker = transfer.RunTickerAsync(tickerStop.Token);
        string? danmakuOutput = null;
        try
        {
            var downloadSettings = settings?.Invoke();
            var isBiliVideo = !item.Item.UsesBridge && item.Item.Netease == null && item.Item.X == null && item.AudioOutput == null;
            var danmakuFormat = isBiliVideo
                ? item.DanmakuFormatOverride ?? downloadSettings?.BiliDanmaku ?? BiliDanmakuFormat.Disabled
                : BiliDanmakuFormat.Disabled;
            var baseDanmakuStyle = downloadSettings?.EffectiveDanmakuStyle ?? DanmakuStyleSettings.Default;
            var danmakuStyle = baseDanmakuStyle with
            {
                ShowSourceBvidIntro = item.DanmakuShowBvidIntroOverride ?? baseDanmakuStyle.ShowSourceBvidIntro,
                IncludeRegularDanmaku = item.DanmakuIncludeRegularOverride ?? baseDanmakuStyle.IncludeRegularDanmaku,
                IncludeAdvancedDanmaku = item.DanmakuIncludeAdvancedOverride ?? baseDanmakuStyle.IncludeAdvancedDanmaku,
            };
            var wantBvidIntroOnly = isBiliVideo && danmakuFormat == BiliDanmakuFormat.Disabled &&
                item.DanmakuShowBvidIntroOverride == true && !string.IsNullOrWhiteSpace(item.Item.Bvid);
            var effectiveDanmakuFormat = wantBvidIntroOnly ? BiliDanmakuFormat.BurnMp4 : danmakuFormat;
            var inVideoDanmaku = effectiveDanmakuFormat is BiliDanmakuFormat.EmbedMkv or BiliDanmakuFormat.BurnMp4;
            var downloadProgressLimit = inVideoDanmaku && !wantBvidIntroOnly ? 98 : 100;
            var related = item.Item.X?.Related ?? [];
            var executable = (item.Item.X != null && item.AudioOutput == null && !item.Item.X.ExportGif) || item.Item.IsExternalImage || item.Item.IsExternalFile ? "" : ffmpeg();
            if (item.AudioOutput is { } output) await AudioExporter.CheckAsync(executable, output, ct);
            else if (item.Item.X?.ExportGif == true || (item.Item.IsExternalUgoira && UgoiraGifEncoder.DefaultFrameDecoder == null))
                await AudioExporter.CheckGifAsync(executable, ct);
            else if (inVideoDanmaku)
            {
                await danmakuMuxer.CheckCapabilitiesAsync(executable, effectiveDanmakuFormat, ct);
                if (effectiveDanmakuFormat == BiliDanmakuFormat.BurnMp4 && danmakuMuxer.HasNativeGpuBurn)
                    await checkFfmpeg(executable, ct);
            }
            else if (item.Item.X == null && item.Item.Netease == null)
                await checkFfmpeg(executable, ct);
            Directory.CreateDirectory(item.Directory);
            var work = Path.Combine(cache, id.ToString("N")); Directory.CreateDirectory(work);
            await UpdateAsync(id, revision, t => t with { State = DownloadState.Downloading, Message = "获取媒体源" });
            var actualQuality = item.Quality;
            IReadOnlyList<string> videoFiles = []; string? audioFile = null;
            string? externalDirectFile = null; string? externalDirectExt = null;
            var temporary = Path.Combine(work, "merged" + (item.AudioOutput?.Extension ?? item.Item.ItemExtension()));
            if (item.Item.X is {} x) {
                if (x.Kind == "markdown") {
                    var markdown = x.Markdown ?? throw new BiliException("帖子正文不可用，请重新解析。");
                    var linked = Snapshot().Where(t => related.Contains(t.Id.ToString()) && t.State == DownloadState.Completed &&
                        t.Directory == item.Directory && t.FilePath != null && File.Exists(t.FilePath)).OrderBy(t => t.Item.Index);
                    foreach (var t in linked) {
                        var name = Path.GetFileName(t.FilePath!);
                        var title = name.Replace("\\","\\\\").Replace("[","\\[").Replace("]","\\]");
                        var embed = t.Item.X?.Kind == "image" || t.Item.X?.ExportGif == true ? "!" : "";
                        markdown += $"\n{embed}[{title}]({Uri.EscapeDataString(name)})\n";
                    }
                    await File.WriteAllTextAsync(temporary, markdown, ct);
                } else {
                    if (media is not MediaRouter router) throw YoutubeEngine.XFailure("Engine");
                    var file = await router.FetchXAsync(item,work, fraction => Report(id,revision,t => t with {
                        Progress = Math.Clamp(fraction, 0, 1) * 100, Message = "正在下载 X 附件" }), ct, transfer);
                    if (item.AudioOutput != null) videoFiles = [file];
                    else if (x.ExportGif) {
                        await UpdateAsync(id,revision,t => t with { State = DownloadState.Merging, Progress = 2, Message = "转换 GIF" });
                        var gifTracker = new FfmpegProgressTracker(frac =>
                        {
                            var pct = (int)Math.Round(Math.Clamp(frac, 0, 1) * 100);
                            Report(id, revision, t => t with
                            {
                                Progress = Math.Max(t.Progress, 2 + Math.Clamp(frac, 0, 1) * 93),
                                Message = $"转换 GIF ({pct}%)"
                            });
                            return Task.CompletedTask;
                        });
                        await MediaDownloader.RunWithDiagnosticsAsync(executable, ["-hide_banner","-loglevel","info","-nostdin","-y","-protocol_whitelist","file","-i",file,
                            "-filter_complex","fps=15,scale='min(480,iw)':-2:flags=lanczos,split[v][p];[p]palettegen[pal];[v][pal]paletteuse","-loop","0",
                            "-nostats","-progress","pipe:1",temporary],ct,
                            onOutputLine: gifTracker.ReportAsync, onDiagnosticLine: gifTracker.ReadDiagnostic);
                        Report(id, revision, t => t with { Progress = Math.Max(t.Progress, 96), Message = "正在保存文件…" });
                    } else temporary = file;
                }
            }
            else if (item.Item.UsesBridge)
            {
                if (media is not MediaRouter router)
                    throw (item.Item.ExternalPlatform is { } source ? YoutubeEngine.ExternalFailure(source, "Engine") :
                        new BiliException("请安装 YouTube 下载组件。", BiliErrorKind.YoutubeComponent));
                var label = item.Item.ExternalPlatform is { } platform ? ExternalMediaLink.Label(platform) : "YouTube";
                var fetchMessage = item.Item.IsExternalImage ? $"正在下载 {label} 图片"
                    : item.Item.IsExternalUgoira ? $"正在下载 {label} 动图帧包"
                    : item.Item.IsExternalFile ? $"正在下载 {label} 文件"
                    : item.AudioOutput != null || item.Item.IsExternalAudioItem ? $"正在下载 {label} 音轨"
                    : $"正在下载 {label} 视频";
                var tracks = await router.FetchAsync(item, work, fraction => Report(id, revision, t => t with {
                    Progress = Math.Clamp(fraction, 0, 1) * 100, Message = fetchMessage }), ct, transfer);
                if (tracks.IsUgoira && tracks.DirectFile != null)
                {
                    await UpdateAsync(id, revision, t => t with { State = DownloadState.Merging, Progress = 2, Message = "合成动图 GIF" });
                    temporary = Path.Combine(work, "ugoira.gif");
                    var canUseFfmpegUgoira = !string.IsNullOrWhiteSpace(executable) &&
                        await AudioExporter.Supports(executable, "-decoders", "mjpeg", ct) &&
                        await AudioExporter.Supports(executable, "-encoders", "gif", ct) &&
                        await AudioExporter.Supports(executable, "-filters", "palettegen", ct) &&
                        await AudioExporter.Supports(executable, "-filters", "paletteuse", ct);
                    if (canUseFfmpegUgoira)
                    {
                        var ugoiraTracker = new FfmpegProgressTracker(frac =>
                        {
                            var pct = (int)Math.Round(Math.Clamp(frac, 0, 1) * 100);
                            Report(id, revision, t => t with { Progress = Math.Max(t.Progress, 2 + Math.Clamp(frac, 0, 1) * 93), Message = $"合成动图 GIF ({pct}%)" });
                            return Task.CompletedTask;
                        });
                        await MediaDownloader.RunWithDiagnosticsAsync(executable,
                            ["-hide_banner", "-loglevel", "info", "-nostdin", "-y", "-protocol_whitelist", "file",
                             "-f", "concat", "-safe", "0", "-i", tracks.DirectFile,
                             "-filter_complex", "split[a][b];[a]palettegen=stats_mode=diff[p];[b][p]paletteuse=dither=bayer",
                             "-loop", "0", "-nostats", "-progress", "pipe:1", temporary],
                            ct, workingDirectory: work, onOutputLine: ugoiraTracker.ReportAsync, onDiagnosticLine: ugoiraTracker.ReadDiagnostic);
                    }
                    else if (UgoiraGifEncoder.DefaultFrameDecoder is { } frameDecoder)
                    {
                        await UgoiraGifEncoder.EncodeFromConcatAsync(tracks.DirectFile, temporary, frameDecoder, frac =>
                        {
                            var pct = (int)Math.Round(Math.Clamp(frac, 0, 1) * 100);
                            Report(id, revision, t => t with { Progress = Math.Max(t.Progress, 2 + Math.Clamp(frac, 0, 1) * 93), Message = $"合成动图 GIF ({pct}%)" });
                        }, ct);
                    }
                    else
                    {
                        throw new BiliException("导出动图 GIF 需要完整版 FFmpeg，请在设置中安装后重试。", BiliErrorKind.AudioComponent);
                    }
                    externalDirectFile = temporary;
                    externalDirectExt = ".gif";
                    Report(id, revision, t => t with { Progress = Math.Max(t.Progress, 96), Message = "正在保存文件…" });
                }
                else if (tracks.DirectFile != null)
                {
                    externalDirectFile = tracks.DirectFile;
                    externalDirectExt = tracks.DirectExtension ?? item.Item.ExternalExtension ?? ".jpg";
                    temporary = externalDirectFile;
                }
                else
                {
                    videoFiles = tracks.Video; audioFile = tracks.Audio; actualQuality = tracks.Quality;
                    await UpdateAsync(id, revision, t => t with { FormatId = tracks.Format });
                }
            }
            else if (item.Item.Netease != null)
            {
                if (netease == null) throw new BiliException("请安装网易云音乐下载组件。", BiliErrorKind.NeteaseSession);
                var requestedOutput = item.AudioOutput ?? new AudioOutput(NeteaseQuality.TrackFor(item.Item, item.Quality), 0);
                var song = await netease.FetchSongAsync(item.Item, item.Quality, work, fraction => Report(id, revision, t => t with {
                    Progress = Math.Clamp(fraction, 0, 1) * 100, Message = "正在下载网易云音频" }), ct, transfer);
                videoFiles = [song.Path]; audioFile = null;
                actualQuality = song.Quality > 0 ? song.Quality : NeteaseQuality.ActualCode(
                    song.Track.Id[(song.Track.Id.LastIndexOf('-') + 1)..], song.Track.Bitrate, song.Track.Codec, item.Quality);
                item = item with { AudioOutput = new AudioOutput(song.Track, requestedOutput.Mp3Kbps), FormatId = null };
                temporary = Path.Combine(work, "merged" + item.AudioOutput.Extension);
                if (item.AudioOutput is { } finalOutput &&
                    (finalOutput.Mp3Kbps > 0 || !song.Path.EndsWith(finalOutput.Extension, StringComparison.OrdinalIgnoreCase)))
                    await AudioExporter.CheckAsync(executable, finalOutput, ct);
                await UpdateAsync(id, revision, t => t with { AudioOutput = item.AudioOutput });
            }
            else
            for (var attempt = 0; attempt < 3; attempt++)
            {
                try
                {
                    var plan = await GetBiliPlanAsync(item, ct);
                    actualQuality = plan.Variant.Quality;
                    var parts = plan.Video.Concat(plan.Audio is { } a ? [a] : []).ToArray();
                    var files = new string[parts.Length];
                    var downloadedVideos = new List<string>(plan.Video.Count);
                    audioFile = null;
                    var threadsPerTask = AppSettings.NormalizeDownloadThreads(downloadSettings?.DownloadThreadsPerTask ?? 4);
                    var partReceived = new long[parts.Length];
                    var partTotal = new long[parts.Length];
                    var partFraction = new double[parts.Length];
                    double compositeHighWater = 0;
                    long lastReportMs = 0;
                    var progressGate = new object();

                    void ReportComposite(bool force)
                    {
                        var now = Environment.TickCount64;
                        lock (progressGate)
                        {
                            if (!force && now - lastReportMs < 80) return;
                            lastReportMs = now;
                            var combined = DownloadProgressMath.ComputeComposite(
                                partReceived,
                                partTotal,
                                partFraction,
                                plan.Video.Count,
                                plan.Variant.EstimatedBytes,
                                compositeHighWater);
                            compositeHighWater = combined;
                            Report(id, revision, t => t with
                            {
                                Progress = Math.Max(t.Progress, combined * downloadProgressLimit),
                                Message = $"正在下载  {plan.Variant.Label}"
                            });
                        }
                    }

                    async Task DownloadOnePartAsync(int index)
                    {
                        var part = parts[index];
                        var file = Path.Combine(work, LinkParser.SafeName(part.Key) + ".part");
                        files[index] = file;
                        var partThreads = index < plan.Video.Count ? threadsPerTask : Math.Min(threadsPerTask, 2);
                        await downloader.DownloadPartAsync(
                            part,
                            file,
                            fraction =>
                            {
                                lock (progressGate) partFraction[index] = Math.Clamp(fraction, 0, 1);
                                ReportComposite(fraction >= 1);
                            },
                            ct,
                            transfer,
                            plan.Variant.EstimatedBytes,
                            parts.Length > 1,
                            maxSegments: partThreads,
                            onBytes: (recv, tot) =>
                            {
                                lock (progressGate)
                                {
                                    partReceived[index] = recv;
                                    if (tot is > 0) partTotal[index] = tot.Value;
                                }
                            });
                    }

                    if (plan.Video.Count == 1 && plan.Audio != null)
                    {
                        // Download DASH video and audio streams in parallel.
                        await Task.WhenAll(DownloadOnePartAsync(0), DownloadOnePartAsync(1));
                    }
                    else
                    {
                        for (var p = 0; p < parts.Length; p++) await DownloadOnePartAsync(p);
                    }
                    for (var p = 0; p < parts.Length; p++)
                    {
                        if (p < plan.Video.Count) downloadedVideos.Add(files[p]);
                        else audioFile = files[p];
                    }
                    videoFiles = downloadedVideos;
                    break;
                }
                catch (Exception ex) when (attempt < 2 && !ct.IsCancellationRequested && IsNetworkFailure(ex))
                {
                    await UpdateAsync(id, revision, t => t with { Message = "连接中断，重新获取地址后重试" });
                    await Task.Delay(TimeSpan.FromSeconds(2 << attempt), ct);
                }
            }
            ct.ThrowIfCancellationRequested();
            IReadOnlyList<DanmakuComment>? fetchedComments = null;
            OptionalContent<byte[]> inVideoComments = default;
            if (inVideoDanmaku)
            {
                if (wantBvidIntroOnly)
                {
                    var onlyIntro = DanmakuLayoutEngine.WithSourceBvidIntro([], item.Item.Bvid, danmakuStyle with { ShowSourceBvidIntro = true });
                    fetchedComments = onlyIntro;
                    var styledPlaced = DanmakuLayoutEngine.Layout(onlyIntro, 1280, 720, danmakuStyle);
                    var styledAssBytes = styledPlaced.Count > 0
                        ? System.Text.Encoding.UTF8.GetBytes(DanmakuLayoutEngine.ToStyledAss(styledPlaced, 1280, 720, danmakuStyle))
                        : null;
                    inVideoComments = new(styledAssBytes, DownloadExtraStatus.NotRequested);
                    Report(id, revision, t => t with { Progress = 100, Message = "下载完成" });
                }
                else
                {
                    Report(id, revision, t => t with { Progress = Math.Max(t.Progress, 98), Message = "正在拉取全片 B 站弹幕…" });
                    var segResult = await FetchOptionalAsync(token => media.GetDanmakuCommentsAsync(item.Item, danmakuStyle.IncludeAdvancedDanmaku, token), ct);
                    if (segResult.Content is { Count: > 0 } segList)
                    {
                        var withIntro = DanmakuLayoutEngine.WithSourceBvidIntro(segList, item.Item.Bvid, danmakuStyle);
                        fetchedComments = withIntro;
                        var styledPlaced = DanmakuLayoutEngine.Layout(withIntro, 1280, 720, danmakuStyle);
                        var styledAssBytes = styledPlaced.Count > 0
                            ? System.Text.Encoding.UTF8.GetBytes(DanmakuLayoutEngine.ToStyledAss(styledPlaced, 1280, 720, danmakuStyle))
                            : null;
                        inVideoComments = new(styledAssBytes, segResult.Missing);
                    }
                    else
                    {
                        inVideoComments = await FetchOptionalAsync(token => media.GetDanmakuAsync(item.Item, BiliDanmakuFormat.Ass, token), ct);
                    }
                    Report(id, revision, t => t with { Progress = 100, Message = "下载完成" });
                }
            }
            var danmakuAss = inVideoComments.Content;
            var hasDanmaku = danmakuAss is { Length: > 0 } || fetchedComments is { Count: > 0 };
            var burnDanmaku = hasDanmaku && effectiveDanmakuFormat == BiliDanmakuFormat.BurnMp4;
            if (externalDirectFile == null && (item.Item.X == null || item.AudioOutput != null))
                await UpdateAsync(id, revision, t => t with
                {
                    State = DownloadState.Merging, Progress = burnDanmaku ? 1 : 2,
                    Message = burnDanmaku ? "合并音视频准备烧录弹幕…" : item.AudioOutput == null
                        ? (hasDanmaku ? "正在封装弹幕…" : "合并音视频")
                        : "处理音频"
                });
            if (externalDirectFile != null) { }
            else if (item.AudioOutput is { } export)
                await AudioExporter.ExportAsync(executable, videoFiles, export, item.Item, temporary, ct, coverRequests,
                    onProgress: (frac, msg) =>
                    {
                        Report(id, revision, t => t with
                        {
                            Progress = Math.Max(t.Progress, Math.Clamp(frac, 0, 1) * 100),
                            Message = msg
                        });
                        return Task.CompletedTask;
                    });
            else if (hasDanmaku)
            {
                if (effectiveDanmakuFormat == BiliDanmakuFormat.EmbedMkv) temporary = Path.ChangeExtension(temporary, ".mkv");
                danmakuOutput = temporary;
                Func<double?, bool, Task> progress = burnDanmaku
                    ? (fraction, hardware) =>
                    {
                        Report(id, revision, t => t with
                        {
                            Progress = fraction is { } value ? Math.Max(t.Progress, 5 + Math.Clamp(value, 0, 1) * 92) : Math.Max(t.Progress, 5),
                            Message = fraction is { } pct
                                ? (hardware
                                    ? $"正在 GPU 硬件烧录弹幕 ({(int)Math.Round(Math.Clamp(pct, 0, 1) * 100)}%)…"
                                    : $"正在烧录弹幕 ({(int)Math.Round(Math.Clamp(pct, 0, 1) * 100)}%)…")
                                : (hardware ? "正在 GPU 硬件烧录弹幕…" : "正在烧录弹幕…")
                        });
                        return Task.CompletedTask;
                    }
                    : (fraction, _) =>
                    {
                        if (fraction is { } value)
                        {
                            var pct = (int)Math.Round(Math.Clamp(value, 0, 1) * 100);
                            Report(id, revision, t => t with
                            {
                                Progress = Math.Max(t.Progress, 2 + Math.Clamp(value, 0, 1) * 92),
                                Message = $"正在封装弹幕 ({pct}%)…"
                            });
                        }
                        return Task.CompletedTask;
                    };

                var burnedNatively = false;
                if (burnDanmaku && danmakuMuxer.HasNativeGpuBurn && fetchedComments is { Count: > 0 })
                {
                    var preMerged = Path.Combine(work, "pre-danmaku-merged.mp4");
                    try
                    {
                        await MergeVideoAsync(executable, videoFiles, audioFile, preMerged, ct, onProgress: frac =>
                        {
                            Report(id, revision, t => t with
                            {
                                Progress = Math.Max(t.Progress, 1 + Math.Clamp(frac, 0, 1) * 4),
                                Message = "合并音视频准备烧录弹幕…"
                            });
                            return Task.CompletedTask;
                        });
                        Report(id, revision, t => t with { Progress = Math.Max(t.Progress, 5), Message = "正在 GPU 硬件烧录弹幕…" });
                        burnedNatively = await danmakuMuxer.TryNativeBurnAsync(preMerged, temporary, fetchedComments, danmakuStyle, progress, ct);
                    }
                    catch (OperationCanceledException) { throw; }
                    catch (Exception)
                    {
                        DeleteOptionalStaging(temporary);
                        burnedNatively = false;
                    }
                    finally
                    {
                        DeleteOptionalStaging(preMerged);
                    }
                }
                if (!burnedNatively)
                {
                    if (danmakuAss is not { Length: > 0 })
                        throw new BiliException("未能生成可用的弹幕数据，请重试。");
                    await danmakuMuxer.MuxAsync(executable, effectiveDanmakuFormat, videoFiles, audioFile, danmakuAss, work, temporary, progress, ct);
                }
            }
            else if (item.Item.X == null)
            {
                await MergeVideoAsync(executable, videoFiles, audioFile, temporary, ct, onProgress: frac =>
                {
                    var pct = (int)Math.Round(Math.Clamp(frac, 0, 1) * 100);
                    Report(id, revision, t => t with
                    {
                        Progress = Math.Max(t.Progress, 2 + Math.Clamp(frac, 0, 1) * 63),
                        Message = $"合并音视频 ({pct}%)"
                    });
                    return Task.CompletedTask;
                });
            }
            ct.ThrowIfCancellationRequested();
            string? compressionNote = null;
            var compressionPreset = item.VideoCompression ?? VideoCompressionPreset.None;
            var shouldCompressVideo = compressionPreset > VideoCompressionPreset.None &&
                item.AudioOutput == null &&
                externalDirectFile == null &&
                (item.Item.X == null || item.Item.X.Kind == "video") &&
                item.Item.Netease == null &&
                File.Exists(temporary) &&
                VideoCompressionPolicy.IsVideoExtension(temporary) &&
                !Path.GetExtension(temporary).Equals(".mkv", StringComparison.OrdinalIgnoreCase);
            if (shouldCompressVideo)
            {
                var compressedTemp = Path.Combine(work, "compressed.mp4");
                await UpdateAsync(id, revision, t => t with
                {
                    State = DownloadState.Merging,
                    Progress = Math.Max(t.Progress, 66),
                    Message = "正在分析并智能压缩视频…",
                });
                try
                {
                    var compressOutcome = await videoCompressor.CompressAsync(
                        temporary,
                        compressedTemp,
                        executable,
                        new VideoCompressionOptions(compressionPreset, PreferHevc: true, ReplaceOriginal: false),
                        progress: (frac, stage) =>
                        {
                            var mapped = frac is { } f ? 66.0 + Math.Clamp(f, 0, 1) * 30.0 : 66.0;
                            Report(id, revision, t => t with
                            {
                                Progress = Math.Max(t.Progress, mapped),
                                Message = stage,
                            });
                            return Task.CompletedTask;
                        },
                        ct: ct);
                    if (compressOutcome.Compressed && File.Exists(compressedTemp))
                    {
                        temporary = compressedTemp;
                        compressionNote = $"已压缩（节省 {compressOutcome.SavedPercent:F0}%）";
                    }
                    else
                    {
                        DeleteOptionalStaging(compressedTemp);
                        compressionNote = "原视频已紧凑，保留原画质";
                    }
                }
                catch (OperationCanceledException)
                {
                    DeleteOptionalStaging(compressedTemp);
                    throw;
                }
                catch (Exception)
                {
                    DeleteOptionalStaging(compressedTemp);
                    compressionNote = "跳过压缩，已保留原视频";
                }
            }
            ct.ThrowIfCancellationRequested();
            var publishStart = shouldCompressVideo ? 96.5 : burnDanmaku ? 97.0 : (hasDanmaku || item.AudioOutput != null) ? 94.0 : 65.0;
            if (externalDirectFile == null && (item.Item.X == null || item.AudioOutput != null))
                Report(id, revision, t => t with { Progress = Math.Max(t.Progress, publishStart), Message = "正在保存文件…" });
            var externalExt = externalDirectExt ?? item.AudioOutput?.Extension ?? item.Item.ExternalExtension ?? ".mp4";
            var filename = item.Item.Netease != null
                ? NeteaseFileName(item, actualQuality, downloadSettings?.FileNameTemplate)
                : item.OutputFileName != null && externalDirectExt != null
                    ? Path.ChangeExtension(item.OutputFileName, externalDirectExt)
                : item.OutputFileName ?? (item.Item.ExternalPlatform != null ? FileNaming.Render(item.Item,
                    downloadSettings?.FileNameTemplate ?? FileNaming.DefaultTemplate, extension: externalExt,
                    quality: actualQuality, audio: item.AudioOutput)
                    : item.Item.X is {} post ? FileNaming.Render(item.Item,extension: item.AudioOutput?.Extension ?? post.OutputExtension) : (LinkParser.SafeName($"{item.Item.Title} P{item.Item.Index} {item.Item.PartTitle}") +
                    $" [{item.Item.Id.Replace(':', '-')}-{actualQuality}].mp4"));
            if (isBiliVideo)
            {
                var extension = Path.GetExtension(temporary);
                var previousExtension = Path.GetExtension(filename);
                filename = previousExtension.Equals(".mp4", StringComparison.OrdinalIgnoreCase) ||
                    previousExtension.Equals(".mkv", StringComparison.OrdinalIgnoreCase)
                    ? Path.ChangeExtension(filename, extension) : FileNaming.Normalize(filename, extension);
            }
            var extras = await GetDownloadExtrasAsync(item, downloadSettings, inVideoComments, ct);
            Action<double>? publishProgress = externalDirectFile == null && (item.Item.X == null || item.AudioOutput != null)
                ? frac => Report(id, revision, t => t with
                {
                    Progress = Math.Max(t.Progress, publishStart + Math.Clamp(frac, 0, 1) * (99.5 - publishStart)),
                    Message = "正在保存文件…"
                })
                : null;
            await PublishAsync(item, revision, temporary, filename, extras, ct, publishProgress, compressionNote);
            ct.ThrowIfCancellationRequested();
            // Only this task's generated cache is removed; user output is never deleted.
            try { Directory.Delete(work, true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
        }
        finally
        {
            if (danmakuOutput != null) DeleteOptionalStaging(danmakuOutput);
            tickerStop.Cancel();
            try { await ticker; }
            catch (OperationCanceledException) when (tickerStop.IsCancellationRequested) { }
        }
    }

    private async Task<DownloadPlan> GetBiliPlanAsync(DownloadTaskData task, CancellationToken ct)
    {
        try
        {
            return task.AudioOutput is { } audio
                ? await (media as IAudioPlanSource ?? throw new BiliException("当前来源未提供音轨。")).AudioPlanAsync(task.Item, audio, ct)
                : await media.GetPlanAsync(task.Item, task.Quality, ct);
        }
        catch (HttpRequestException ex) when (ex.StatusCode == HttpStatusCode.PreconditionFailed)
        {
            ct.ThrowIfCancellationRequested();
            throw new BiliException("B 站暂时限制了当前请求，请稍后重试。", BiliErrorKind.RequestRestricted, httpStatus: 412);
        }
        catch (IOException ex) when (ex is not MediaTransferException)
        {
            ct.ThrowIfCancellationRequested();
            throw new MediaTransferException("获取媒体地址时网络连接中断，请重试。", ex);
        }
    }

    private static bool IsNetworkFailure(Exception ex) => ex is HttpRequestException or MediaTransferException or HttpIOException
        or SocketException or OperationCanceledException or BiliClient.RequestTimeoutException
        or IOException { InnerException: SocketException or HttpRequestException or HttpIOException };

    private static string FailureMessage(Exception ex) => ex switch
    {
        BiliException or MediaTransferException => ex.Message,
        OperationCanceledException => "网络请求超时，请重试。",
        HttpRequestException { StatusCode: { } status } => $"网络请求失败（HTTP {(int)status}），请重试。",
        HttpRequestException => "网络请求失败，可稍后重试。",
        _ when IsNetworkFailure(ex) => "下载连接中断，请重试。",
        IOException or UnauthorizedAccessException => "本地文件写入失败，请检查存储空间和目录权限。",
        _ => "下载失败，请重试或检查源视频是否仍可播放。",
    };

    private readonly record struct OptionalContent<T>(T? Content, DownloadExtraStatus Missing) where T : class
    {
        public DownloadExtraStatus Result(bool published) => Content == null ? Missing :
            published ? DownloadExtraStatus.Saved : DownloadExtraStatus.Failed;
    }

    private sealed record DownloadExtras(OptionalContent<string> LyricsFile = default,
        OptionalContent<string> EmbeddedLyrics = default, OptionalContent<string> Subtitles = default,
        OptionalContent<byte[]> Danmaku = default, string? DanmakuExtension = null)
    {
        public IEnumerable<(string Extension, byte[] Content)> Sidecars()
        {
            if (LyricsFile.Content is { } lyrics) yield return (".lrc", Encoding.UTF8.GetBytes(lyrics));
            if (Subtitles.Content is { } subtitles) yield return (".srt", Encoding.UTF8.GetBytes(subtitles));
            if (DanmakuExtension != null && Danmaku.Content is { } comments) yield return (DanmakuExtension, comments);
        }

        public DownloadExtraResults? Results(bool embedded, IReadOnlyCollection<string> published)
        {
            if (LyricsFile == default && EmbeddedLyrics == default && Subtitles == default && Danmaku == default) return null;
            // An in-video track has no separate extension. Its mux has already succeeded at publication.
            return new(LyricsFile.Result(published.Contains(".lrc")), EmbeddedLyrics.Result(embedded),
                Subtitles.Result(published.Contains(".srt")), Danmaku.Result(DanmakuExtension == null || published.Contains(DanmakuExtension)));
        }
    }

    private static string NeteaseFileName(DownloadTaskData task, int actualQuality, string? legacyTemplate)
    {
        var extension = task.AudioOutput?.Extension ?? ".mp3";
        var template = task.OutputFileNameTemplate;
        var preset = task.OutputFileName;
        if (string.IsNullOrEmpty(preset) || (actualQuality != task.Quality &&
            template?.Contains("{quality}", StringComparison.Ordinal) == true))
            return FileNaming.Render(task.Item, template ?? legacyTemplate ?? FileNaming.DefaultTemplate,
                extension: extension, quality: actualQuality, audio: task.AudioOutput);
        return preset.EndsWith(extension, StringComparison.OrdinalIgnoreCase) ? preset : Path.ChangeExtension(preset, extension);
    }

    private async Task<DownloadExtras> GetDownloadExtrasAsync(DownloadTaskData item, AppSettings? preferences,
        OptionalContent<byte[]> inVideoComments, CancellationToken ct)
    {
        if (preferences == null) return new();
        if (item.Item.Netease is { } song && netease != null && (preferences.SaveNeteaseLyrics || preferences.EmbedNeteaseLyrics))
        {
            var lyrics = await FetchOptionalAsync(token => netease.GetLyricsAsync(song.SongId, token), ct);
            return new(LyricsFile: preferences.SaveNeteaseLyrics ? lyrics : default,
                EmbeddedLyrics: preferences.EmbedNeteaseLyrics ? lyrics : default);
        }
        if (item.AudioOutput != null || item.Item.Netease != null || item.Item.X != null) return new();

        var subtitles = preferences.DownloadVideoSubtitles
            ? FetchOptionalAsync(token => media.GetSubtitlesAsync(item.Item, token), ct)
            : Task.FromResult(default(OptionalContent<string>));
        var format = item.DanmakuFormatOverride ?? preferences.BiliDanmaku;
        var externalDanmaku = !item.Item.UsesBridge && format is BiliDanmakuFormat.Xml or BiliDanmakuFormat.Ass;
        var baseStyle = preferences.EffectiveDanmakuStyle;
        var effectiveStyle = baseStyle with
        {
            ShowSourceBvidIntro = item.DanmakuShowBvidIntroOverride ?? baseStyle.ShowSourceBvidIntro,
            IncludeRegularDanmaku = item.DanmakuIncludeRegularOverride ?? baseStyle.IncludeRegularDanmaku,
            IncludeAdvancedDanmaku = item.DanmakuIncludeAdvancedOverride ?? baseStyle.IncludeAdvancedDanmaku,
        };
        var danmaku = externalDanmaku
            ? FetchOptionalAsync(async token =>
            {
                if (format == BiliDanmakuFormat.Ass)
                {
                    var comments = await media.GetDanmakuCommentsAsync(item.Item, effectiveStyle.IncludeAdvancedDanmaku, token);
                    if (comments is { Count: > 0 })
                    {
                        var withIntro = DanmakuLayoutEngine.WithSourceBvidIntro(comments, item.Item.Bvid, effectiveStyle);
                        var placed = DanmakuLayoutEngine.Layout(withIntro, 1280, 720, effectiveStyle);
                        if (placed.Count > 0)
                            return System.Text.Encoding.UTF8.GetBytes(DanmakuLayoutEngine.ToStyledAss(placed, 1280, 720, effectiveStyle));
                    }
                }
                return await media.GetDanmakuAsync(item.Item, format, token);
            }, ct)
            : Task.FromResult(inVideoComments);
        await Task.WhenAll(subtitles, danmaku);
        return new(Subtitles: await subtitles, Danmaku: await danmaku,
            DanmakuExtension: !externalDanmaku ? null : format == BiliDanmakuFormat.Xml ? ".xml" : ".ass");
    }

    private static async Task<OptionalContent<T>> FetchOptionalAsync<T>(Func<CancellationToken, Task<T?>> fetch, CancellationToken ct) where T : class
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(TimeSpan.FromSeconds(30));
        try
        {
            var content = await fetch(timeout.Token);
            ct.ThrowIfCancellationRequested();
            return content is null or byte[] { Length: 0 } || content is string text && string.IsNullOrWhiteSpace(text)
                ? new(null, DownloadExtraStatus.Unavailable) : new(content, default);
        }
        catch (Exception)
        {
            ct.ThrowIfCancellationRequested();
            return new(null, DownloadExtraStatus.Failed);
        }
    }

    private async Task PublishAsync(DownloadTaskData item, int revision, string temporary, string filename,
        DownloadExtras extras, CancellationToken ct, Action<double>? onStageProgress = null, string? completionNote = null)
    {
        var lyrics = extras.EmbeddedLyrics.Content;
        var staged = new Dictionary<string, string>();
        string? staging = null;
        try
        {
            staging = await StageOutputAsync(temporary, item.Directory, lyrics != null, ct, onStageProgress);
            // Restore the untouched export if the optional tag write leaves an incomplete staging file.
            var embedded = lyrics != null && AudioExporter.TryEmbedLyrics(staging, lyrics, ct);
            if (lyrics != null && !embedded)
            {
                DeleteOptionalStaging(staging);
                staging = null;
                staging = await StageOutputAsync(temporary, item.Directory, false, ct, onStageProgress);
            }
            foreach (var (extension, content) in extras.Sidecars())
            {
                try
                {
                    using var input = new MemoryStream(content, writable: false);
                    staged.Add(extension, await StageAsync(input, item.Directory, "", ct));
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { ct.ThrowIfCancellationRequested(); }
            }
            await UpdateAsync(item.Id, revision, t =>
            {
                ct.ThrowIfCancellationRequested();
                var (destination, identity) = FileIdentity.Publish(staging, item.Directory, filename, staged.Keys);
                staging = null;
                var published = new List<string>();
                foreach (var (extension, file) in staged)
                {
                    try
                    {
                        File.Move(file, Path.ChangeExtension(destination, extension));
                        published.Add(extension);
                    }
                    catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
                }
                foreach (var extension in published) staged.Remove(extension);
                var results = extras.Results(embedded, published);
                long? finalSize = null;
                try { finalSize = new FileInfo(destination).Length; } catch { }
                var baseMessage = results?.HasFailure == true ? "下载完成，部分附加内容保存失败。" : "下载完成";
                var finalMessage = string.IsNullOrWhiteSpace(completionNote) ? baseMessage : $"{baseMessage} · {completionNote}";
                return t with { State = DownloadState.Completed, Progress = 100, Extras = results,
                    Message = finalMessage,
                    FilePath = destination, FinalFileName = Path.GetFileName(destination), FileIdentity = identity,
                    FileSizeBytes = finalSize };
            });
        }
        finally
        {
            foreach (var file in staged.Values) DeleteOptionalStaging(file);
            if (staging != null) DeleteOptionalStaging(staging);
        }
    }

    private static async Task<string> StageOutputAsync(string output, string directory, bool keepExtension, CancellationToken ct,
        Action<double>? onProgress = null)
    {
        await using var source = File.OpenRead(output);
        return await StageAsync(source, directory, keepExtension ? Path.GetExtension(output) : "", ct, onProgress);
    }

    private static async Task<string> StageAsync(Stream source, string directory, string extension, CancellationToken ct,
        Action<double>? onProgress = null)
    {
        // Same-directory staging keeps the final rename atomic, even on a different volume from the cache.
        var target = FileNaming.CreateStagingFile(directory, extension);
        try
        {
            await using (target)
            {
                if (onProgress == null || !source.CanSeek || source.Length <= 0)
                {
                    await source.CopyToAsync(target, ct);
                }
                else
                {
                    var total = source.Length;
                    var buffer = new byte[256 * 1024];
                    long copied = 0;
                    long lastReportMs = 0;
                    int read;
                    while ((read = await source.ReadAsync(buffer, ct)) > 0)
                    {
                        await target.WriteAsync(buffer.AsMemory(0, read), ct);
                        copied += read;
                        var now = Environment.TickCount64;
                        if (now - lastReportMs >= 80 || copied >= total)
                        {
                            lastReportMs = now;
                            onProgress(Math.Clamp((double)copied / total, 0, 1));
                        }
                    }
                }
            }
            return target.Name;
        }
        catch
        {
            DeleteOptionalStaging(target.Name);
            throw;
        }
    }

    private static void DeleteOptionalStaging(string file)
    {
        try { File.Delete(file); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
    }

    public Task RemoveAsync(Guid id) => RemoveAsync(id, false);
    public Task RemoveAsync(Guid id, bool deleteFile) => RemoveTaskAsync(id, deleteFile, null, moveToRecycleBin: false);

    public Task<bool> RemoveCompletedAsync(
        DownloadTaskData expected,
        bool deleteFile,
        bool moveToRecycleBin = true,
        DeleteVideoFileScope deleteScope = DeleteVideoFileScope.Both) =>
        expected.State == DownloadState.Completed
            ? RemoveTaskAsync(expected.Id, deleteFile, expected, moveToRecycleBin, deleteScope)
            : Task.FromResult(false);

    private async Task<bool> RemoveTaskAsync(
        Guid id,
        bool deleteFile,
        DownloadTaskData? expectedCompleted,
        bool moveToRecycleBin,
        DeleteVideoFileScope deleteScope = DeleteVideoFileScope.Both)
    {
        using var command = EnterCommand();
        BiliException? error = null;
        var result = await CommitAsync<(bool Removed, bool Recycled, Execution? Running)>(async () =>
        {
            DownloadTaskData removed;
            lock (sync)
            {
                if (!tasks.TryGetValue(id, out var context)) return default;
                removed = context.Data;
                if (expectedCompleted != null && !SameCompletedRecord(removed, expectedCompleted)) return default;
            }
            var recycle = moveToRecycleBin && removed.State == DownloadState.Completed;
            RecycledTaskData? recycledItem = recycle ? new RecycledTaskData(removed, DateTimeOffset.UtcNow) : null;
            if (recycledItem != null)
                await store.MoveToRecycleBinAsync([recycledItem]).ConfigureAwait(false);
            else
                await store.DeleteAsync(id).ConfigureAwait(false);
            Execution? running;
            lock (sync)
            {
                running = DetachTaskLocked(id);
                if (recycledItem != null) recycleBin[recycledItem.Task.Id] = recycledItem;
            }
            if (deleteFile && removed.State == DownloadState.Completed)
            {
                // Keep the shared-path check and deletion ordered with new publications.
                try { DeleteOutput(removed, deleteScope); }
                catch (BiliException ex) { error = ex; }
            }
            return (true, recycle, running);
        }).ConfigureAwait(false);
        if (!result.Removed) return false;
        if (result.Running != null) await result.Running.CancelAsync().ConfigureAwait(false);
        NotifyChanged();
        if (result.Recycled) NotifyRecycleBinChanged();
        if (result.Running != null) await result.Running.Finished.Task.ConfigureAwait(false);
        DeleteCache(id);
        if (error != null) throw error;
        return true;
    }

    public async Task<int> RestoreFromRecycleBinAsync(IEnumerable<Guid> ids)
    {
        var targets = ids.Distinct().ToArray();
        if (targets.Length == 0) return 0;
        using var command = EnterCommand();
        var count = await CommitAsync(async () =>
        {
            var pairs = new List<(Guid RecycledId, DownloadTaskData Restored)>(targets.Length);
            lock (sync)
            {
                var usedIds = tasks.Keys.ToHashSet();
                foreach (var id in targets)
                {
                    if (!recycleBin.TryGetValue(id, out var recycled)) continue;
                    var restoredId = usedIds.Add(recycled.Task.Id) ? recycled.Task.Id : Guid.NewGuid();
                    while (restoredId != recycled.Task.Id && !usedIds.Add(restoredId)) restoredId = Guid.NewGuid();
                    var restored = recycled.Task with { Id = restoredId, State = DownloadState.Completed, Transfer = null };
                    pairs.Add((id, restored));
                }
            }
            if (pairs.Count == 0) return 0;
            await store.RestoreFromRecycleBinAsync(pairs).ConfigureAwait(false);
            lock (sync)
            {
                structureRevision++;
                foreach (var (recycledId, restored) in pairs)
                {
                    recycleBin.Remove(recycledId);
                    tasks[restored.Id] = new TaskContext(restored);
                }
            }
            return pairs.Count;
        }).ConfigureAwait(false);
        if (count > 0)
        {
            NotifyChanged();
            NotifyRecycleBinChanged();
        }
        return count;
    }

    public async Task<CompletedRemovalResult> DeleteFromRecycleBinAsync(
        IEnumerable<Guid> ids,
        bool deleteFiles = false,
        DeleteVideoFileScope deleteScope = DeleteVideoFileScope.Both)
    {
        var targets = ids.Distinct().ToArray();
        if (targets.Length == 0) return default;
        using var command = EnterCommand();
        var result = await CommitAsync<CompletedRemovalResult>(async () =>
        {
            RecycledTaskData[] found;
            lock (sync)
                found = targets.Select(id => recycleBin.TryGetValue(id, out var item) ? item : null).OfType<RecycledTaskData>().ToArray();
            if (found.Length == 0) return default(CompletedRemovalResult);
            await store.DeleteFromRecycleBinAsync(found.Select(item => item.Task.Id).ToArray()).ConfigureAwait(false);
            lock (sync)
                foreach (var item in found) recycleBin.Remove(item.Task.Id);
            var fileFailures = deleteFiles ? DeleteRecycledOutputFiles(found, deleteScope) : 0;
            return new CompletedRemovalResult(found.Length, fileFailures);
        }).ConfigureAwait(false);
        if (result.Removed > 0) NotifyRecycleBinChanged();
        return result;
    }

    public async Task<CompletedRemovalResult> ClearRecycleBinAsync(
        bool deleteFiles = false,
        DeleteVideoFileScope deleteScope = DeleteVideoFileScope.Both)
    {
        using var command = EnterCommand();
        var result = await CommitAsync<CompletedRemovalResult>(async () =>
        {
            RecycledTaskData[] all;
            lock (sync) all = recycleBin.Values.ToArray();
            if (all.Length == 0) return default(CompletedRemovalResult);
            await store.ClearRecycleBinAsync().ConfigureAwait(false);
            lock (sync) recycleBin.Clear();
            var fileFailures = deleteFiles ? DeleteRecycledOutputFiles(all, deleteScope) : 0;
            return new CompletedRemovalResult(all.Length, fileFailures);
        }).ConfigureAwait(false);
        if (result.Removed > 0) NotifyRecycleBinChanged();
        return result;
    }

    public async Task<int> PurgeExpiredRecycleBinAsync(int retentionDays, DateTimeOffset? now = null)
    {
        var days = RecycleBinPolicy.NormalizeAutoDeleteDays(retentionDays);
        if (days <= 0) return 0;
        var current = now ?? DateTimeOffset.UtcNow;
        using var command = EnterCommand();
        var removed = await CommitAsync(async () =>
        {
            Guid[] expired;
            lock (sync)
                expired = recycleBin.Values.Where(item => RecycleBinPolicy.IsExpired(item.DeletedAt, days, current))
                    .Select(item => item.Task.Id).ToArray();
            if (expired.Length == 0) return 0;
            await store.DeleteFromRecycleBinAsync(expired).ConfigureAwait(false);
            lock (sync)
                foreach (var id in expired) recycleBin.Remove(id);
            return expired.Length;
        }).ConfigureAwait(false);
        if (removed > 0) NotifyRecycleBinChanged();
        return removed;
    }

    private int DeleteRecycledOutputFiles(IReadOnlyList<RecycledTaskData> items, DeleteVideoFileScope deleteScope)
    {
        var comparer = OperatingSystem.IsWindows() ? StringComparer.OrdinalIgnoreCase : StringComparer.Ordinal;
        var deletedPaths = new HashSet<string>(comparer);
        var failures = 0;
        foreach (var item in items)
        {
            failures += DeleteOutputsForTask(item.Task, deleteScope, deletedPaths, checkRecycleBin: true);
        }
        return failures;
    }

    private int DeleteOutputsForTask(
        DownloadTaskData task,
        DeleteVideoFileScope deleteScope,
        HashSet<string> deletedPaths,
        bool checkRecycleBin)
    {
        var failures = 0;
        var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
        var wantOriginal = deleteScope != DeleteVideoFileScope.DanmakuOnly;
        var wantDanmaku = deleteScope != DeleteVideoFileScope.OriginalOnly;

        if (wantOriginal && !string.IsNullOrWhiteSpace(task.FilePath))
        {
            try
            {
                var fullPath = Path.GetFullPath(task.FilePath);
                if (deletedPaths.Add(fullPath))
                {
                    EnsureFileNotReferenced(fullPath, comparison, checkRecycleBin);
                    CompletedFile.Delete(fullPath, task.FileIdentity);
                }
            }
            catch (Exception ex) when (ex is BiliException or IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
            {
                failures++;
            }
        }
        if (wantDanmaku)
        {
            var dmPath = CompletedFile.ResolveDanmakuPath(task);
            if (!string.IsNullOrWhiteSpace(dmPath))
            {
                try
                {
                    var fullDmPath = Path.GetFullPath(dmPath);
                    if (deletedPaths.Add(fullDmPath))
                    {
                        EnsureFileNotReferenced(fullDmPath, comparison, checkRecycleBin);
                        CompletedFile.Delete(fullDmPath, expected: null);
                    }
                }
                catch (Exception ex) when (ex is BiliException or IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
                {
                    failures++;
                }
            }
        }
        return failures;
    }

    private void EnsureFileNotReferenced(string fullPath, StringComparison comparison, bool checkRecycleBin, Guid? ignoreTaskId = null)
    {
        if (CaptureTasks().Any(other => other.Id != ignoreTaskId && other.State == DownloadState.Completed && (
            (!string.IsNullOrWhiteSpace(other.FilePath) && string.Equals(Path.GetFullPath(other.FilePath), fullPath, comparison)) ||
            (!string.IsNullOrWhiteSpace(other.DanmakuFilePath) && string.Equals(Path.GetFullPath(other.DanmakuFilePath), fullPath, comparison)))))
            throw new BiliException("其他已完成记录仍在使用该文件，已仅移除记录并保留本地文件。");
        if (checkRecycleBin)
        {
            lock (sync)
            {
                if (recycleBin.Values.Any(other =>
                    (!string.IsNullOrWhiteSpace(other.Task.FilePath) && string.Equals(Path.GetFullPath(other.Task.FilePath), fullPath, comparison)) ||
                    (!string.IsNullOrWhiteSpace(other.Task.DanmakuFilePath) && string.Equals(Path.GetFullPath(other.Task.DanmakuFilePath), fullPath, comparison))))
                    throw new BiliException("回收站内其他记录仍在使用该文件。");
            }
        }
    }

    public async Task<CompletedRemovalResult> DeleteCompletedFilesOnlyAsync(
        IEnumerable<DownloadTaskData> expected,
        DeleteVideoFileScope deleteScope = DeleteVideoFileScope.Both)
    {
        using var command = EnterCommand();
        var confirmed = expected.DistinctBy(task => task.Id).ToDictionary(task => task.Id);
        if (confirmed.Count == 0) return default;
        var result = await CommitAsync<CompletedRemovalResult>(async () =>
        {
            var eligible = CaptureTasks().Where(task =>
                task.State == DownloadState.Completed &&
                confirmed.TryGetValue(task.Id, out var previous) &&
                SameCompletedRecord(task, previous)).ToArray();
            if (eligible.Length == 0) return default;

            var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
            var comparer = OperatingSystem.IsWindows() ? StringComparer.OrdinalIgnoreCase : StringComparer.Ordinal;
            var deletedPaths = new HashSet<string>(comparer);
            var deletedFiles = 0;
            var failures = 0;
            var updates = new List<DownloadTaskData>();

            foreach (var task in eligible)
            {
                var dmPath = CompletedFile.ResolveDanmakuPath(task);
                var hasDistinctDm = !string.IsNullOrWhiteSpace(dmPath)
                    && !string.Equals(dmPath, task.FilePath, comparison)
                    && File.Exists(dmPath);
                var wantOrig = deleteScope != DeleteVideoFileScope.DanmakuOnly && !string.IsNullOrWhiteSpace(task.FilePath);
                var wantDm = deleteScope != DeleteVideoFileScope.OriginalOnly && hasDistinctDm;

                var deletedOrig = false;
                var deletedDm = false;

                if (wantOrig)
                {
                    try
                    {
                        var fullPath = Path.GetFullPath(task.FilePath!);
                        if (deletedPaths.Add(fullPath))
                        {
                            EnsureFileNotReferenced(fullPath, comparison, checkRecycleBin: true, ignoreTaskId: task.Id);
                            CompletedFile.Delete(fullPath, task.FileIdentity);
                            deletedFiles++;
                        }
                        deletedOrig = true;
                    }
                    catch (Exception ex) when (ex is BiliException or IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
                    {
                        failures++;
                    }
                }

                if (wantDm)
                {
                    try
                    {
                        var fullDm = Path.GetFullPath(dmPath!);
                        if (deletedPaths.Add(fullDm))
                        {
                            EnsureFileNotReferenced(fullDm, comparison, checkRecycleBin: true, ignoreTaskId: task.Id);
                            CompletedFile.Delete(fullDm, expected: null);
                            deletedFiles++;
                        }
                        deletedDm = true;
                    }
                    catch (Exception ex) when (ex is BiliException or IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
                    {
                        failures++;
                    }
                }

                DownloadTaskData updated = task;
                if (deletedOrig && !deletedDm && hasDistinctDm)
                {
                    var dmLen = new FileInfo(dmPath!).Length;
                    updated = task with
                    {
                        FilePath = dmPath,
                        FinalFileName = Path.GetFileName(dmPath),
                        FileSizeBytes = dmLen > 0 ? dmLen : task.DanmakuFileSizeBytes,
                        FileIdentity = FileIdentity.Capture(dmPath!),
                        DanmakuFilePath = null,
                        DanmakuFileSizeBytes = null,
                    };
                }
                else if (deletedDm)
                {
                    updated = task with
                    {
                        DanmakuFilePath = null,
                        DanmakuFileSizeBytes = null,
                    };
                }
                if (updated != task) updates.Add(updated);
            }

            foreach (var updated in updates)
                await store.SaveAsync(updated).ConfigureAwait(false);
            if (updates.Count > 0)
            {
                lock (sync)
                {
                    foreach (var updated in updates)
                    {
                        if (tasks.TryGetValue(updated.Id, out var ctx) && ctx.Data.State == DownloadState.Completed)
                            ctx.Data = updated;
                    }
                }
            }
            return new CompletedRemovalResult(deletedFiles, failures);
        }).ConfigureAwait(false);
        if (result.Removed > 0) NotifyChanged();
        return result;
    }

    private void DeleteOutput(DownloadTaskData removed, DeleteVideoFileScope deleteScope = DeleteVideoFileScope.Both)
    {
        var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
        BiliException? firstError = null;
        if (deleteScope != DeleteVideoFileScope.DanmakuOnly && !string.IsNullOrWhiteSpace(removed.FilePath))
        {
            try
            {
                var path = Path.GetFullPath(removed.FilePath);
                EnsureFileNotReferenced(path, comparison, checkRecycleBin: false);
                CompletedFile.Delete(path, removed.FileIdentity);
            }
            catch (BiliException ex) { firstError ??= ex; }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
            {
                firstError ??= new BiliException("任务记录已移除，但本地文件正在使用或无权删除。");
            }
        }
        if (deleteScope != DeleteVideoFileScope.OriginalOnly)
        {
            var dmPath = CompletedFile.ResolveDanmakuPath(removed);
            if (!string.IsNullOrWhiteSpace(dmPath))
            {
                try
                {
                    var fullDm = Path.GetFullPath(dmPath);
                    EnsureFileNotReferenced(fullDm, comparison, checkRecycleBin: false);
                    CompletedFile.Delete(fullDm, expected: null);
                }
                catch (BiliException ex) { firstError ??= ex; }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
                {
                    firstError ??= new BiliException("任务记录已移除，但带弹幕视频正在使用或无权删除。");
                }
            }
        }
        if (firstError != null) throw firstError;
    }

    public async Task BackfillFileSizesAsync(IReadOnlyDictionary<Guid, long> sizes)
    {
        if (sizes.Count == 0) return;
        await CommitAsync(async () =>
        {
            var updates = new List<DownloadTaskData>();
            lock (sync)
            {
                foreach (var (id, size) in sizes)
                {
                    if (size < 0 || !tasks.TryGetValue(id, out var ctx)) continue;
                    if (ctx.Data.State == DownloadState.Completed && ctx.Data.FileSizeBytes != size)
                        updates.Add(ctx.Data with { FileSizeBytes = size });
                }
            }
            if (updates.Count == 0) return false;
            foreach (var updated in updates) await store.SaveAsync(updated).ConfigureAwait(false);
            lock (sync)
            {
                foreach (var updated in updates)
                    if (tasks.TryGetValue(updated.Id, out var ctx) && ctx.Data.State == DownloadState.Completed)
                        ctx.Data = updated;
            }
            return true;
        }).ConfigureAwait(false);
    }

    private static bool SameCompletedRecord(DownloadTaskData current, DownloadTaskData expected) =>
        current.State == DownloadState.Completed && expected.State == DownloadState.Completed &&
        current.CreatedAt == expected.CreatedAt && current.FilePath == expected.FilePath && current.FileIdentity == expected.FileIdentity;

    private void DeleteCache(Guid id)
    {
        var directory = Path.Combine(cache, id.ToString("N"));
        if (Directory.Exists(directory))
            try { Directory.Delete(directory, true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    public async Task<string> PostBurnDanmakuAsync(
        Guid completedTaskId,
        Func<double, string, Task>? onProgress = null,
        CancellationToken ct = default,
        bool? showBvidIntroOverride = null,
        bool overwriteOriginal = false)
    {
        DownloadTaskData task;
        lock (sync)
        {
            if (!tasks.TryGetValue(completedTaskId, out var context) || context.Data.State != DownloadState.Completed)
                throw new BiliException("找不到对应的已完成视频记录。");
            task = context.Data;
        }
        if (task.Item.Cid <= 0 || task.Item.UsesBridge || task.Item.Netease != null || task.Item.X != null)
            throw new BiliException("仅支持为 B 站视频合成弹幕。");
        if (string.IsNullOrWhiteSpace(task.FilePath) || !File.Exists(task.FilePath))
            throw new BiliException("本地视频文件不存在，请先重新下载。");

        var executable = ffmpeg();
        await danmakuMuxer.CheckCapabilitiesAsync(executable, BiliDanmakuFormat.BurnMp4, ct).ConfigureAwait(false);
        if (onProgress != null) await onProgress(0.01, "正在拉取全片 B 站弹幕…").ConfigureAwait(false);

        var baseStyle = settings?.Invoke()?.EffectiveDanmakuStyle ?? DanmakuStyleSettings.Default;
        var style = showBvidIntroOverride is { } showBvid
            ? baseStyle with { ShowSourceBvidIntro = showBvid }
            : baseStyle;
        var rawComments = await media.GetDanmakuCommentsAsync(task.Item, style.IncludeAdvancedDanmaku, ct).ConfigureAwait(false) ?? [];
        var comments = DanmakuLayoutEngine.WithSourceBvidIntro(rawComments, task.Item.Bvid, style);
        if (comments.Count == 0)
            throw new BiliException("未能获取到该视频的弹幕。");
        var dir = Path.GetDirectoryName(task.FilePath) ?? task.Directory;
        var stem = Path.GetFileNameWithoutExtension(task.FilePath);
        string targetPath;
        if (overwriteOriginal)
        {
            targetPath = task.FilePath;
        }
        else
        {
            var candidate = Path.Combine(dir, $"{stem} [弹幕].mp4");
            var suffix = 2;
            while (File.Exists(candidate))
                candidate = Path.Combine(dir, $"{stem} [弹幕] ({suffix++}).mp4");
            targetPath = candidate;
        }

        var work = Path.Combine(cache, $"postburn-{Guid.NewGuid():N}");
        Directory.CreateDirectory(work);
        var staging = Path.Combine(work, "burned.mp4");
        try
        {
            Func<double?, bool, Task> burnProgress = async (frac, hw) =>
            {
                if (onProgress == null) return;
                var clamped = frac is { } v ? Math.Clamp(v, 0, 1) : 0.0;
                var p = 0.02 + clamped * 0.96;
                var burnPct = (int)Math.Round(clamped * 100);
                var msg = hw
                    ? $"正在 GPU 硬件烧录弹幕 ({burnPct}%)…"
                    : $"正在烧录弹幕 ({burnPct}%)…";
                await onProgress(p, msg).ConfigureAwait(false);
            };
            if (onProgress != null) await onProgress(0.02, "正在准备 GPU 硬件烧录弹幕…").ConfigureAwait(false);

            var burnedNatively = false;
            if (danmakuMuxer.HasNativeGpuBurn)
            {
                try
                {
                    burnedNatively = await danmakuMuxer.TryNativeBurnAsync(task.FilePath, staging, comments, style, burnProgress, ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException) { throw; }
                catch (Exception)
                {
                    DeleteOptionalStaging(staging);
                    burnedNatively = false;
                }
            }
            if (!burnedNatively)
            {
                var placed = DanmakuLayoutEngine.Layout(comments, 1280, 720, style);
                if (placed.Count == 0) throw new BiliException("未能生成可渲染的弹幕。");
                var assBytes = System.Text.Encoding.UTF8.GetBytes(DanmakuLayoutEngine.ToStyledAss(placed, 1280, 720, style));
                await danmakuMuxer.MuxAsync(executable, BiliDanmakuFormat.BurnMp4, [task.FilePath], null, assBytes, work, staging, burnProgress, ct).ConfigureAwait(false);
            }

            if (onProgress != null) await onProgress(0.98, overwriteOriginal ? "正在覆盖原视频…" : "正在保存带弹幕视频…").ConfigureAwait(false);
            if (overwriteOriginal)
            {
                var siblingTmp = Path.Combine(dir, $".{stem}.danmaku-{Guid.NewGuid():N}.tmp");
                try
                {
                    File.Move(staging, siblingTmp, overwrite: true);
                    File.Move(siblingTmp, targetPath, overwrite: true);
                }
                catch
                {
                    try { if (File.Exists(siblingTmp)) File.Delete(siblingTmp); } catch { }
                    throw;
                }
            }
            else
            {
                File.Move(staging, targetPath, overwrite: false);
            }

            var newSize = new FileInfo(targetPath).Length;
            var newIdentity = overwriteOriginal ? FileIdentity.Capture(targetPath) : task.FileIdentity;
            var updated = overwriteOriginal
                ? task with { FileSizeBytes = newSize > 0 ? newSize : task.FileSizeBytes, FileIdentity = newIdentity }
                : task with { DanmakuFilePath = targetPath, DanmakuFileSizeBytes = newSize > 0 ? newSize : null };
            await CommitAsync(async () =>
            {
                await store.SaveAsync(updated).ConfigureAwait(false);
                lock (sync)
                {
                    if (tasks.TryGetValue(completedTaskId, out var ctx) && ctx.Data.State == DownloadState.Completed)
                        ctx.Data = updated;
                }
                return true;
            }).ConfigureAwait(false);
            NotifyChanged();

            if (onProgress != null) await onProgress(1.0, overwriteOriginal ? "已覆盖原视频" : "弹幕视频合成完成").ConfigureAwait(false);
            return targetPath;
        }
        finally
        {
            try { Directory.Delete(work, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
        }
    }

    public async Task RecordCompressedVideoAsync(
        string sourcePath,
        string outputPath,
        bool replacedOriginal,
        long finalSizeBytes,
        string summary)
    {
        if (string.IsNullOrWhiteSpace(outputPath) || !File.Exists(outputPath)) return;
        var fullSource = Path.GetFullPath(sourcePath);
        var fullOutput = Path.GetFullPath(outputPath);
        var fileName = Path.GetFileName(fullOutput);
        var stem = Path.GetFileNameWithoutExtension(fullOutput);
        var dir = Path.GetDirectoryName(fullOutput) ?? "";
        var actualSize = finalSizeBytes > 0 ? finalSizeBytes : new FileInfo(fullOutput).Length;
        var identity = FileIdentity.Capture(fullOutput);

        DownloadTaskData? existing = null;
        lock (sync)
        {
            existing = tasks.Values
                .Select(c => c.Data)
                .FirstOrDefault(t => t.State == DownloadState.Completed &&
                    !string.IsNullOrWhiteSpace(t.FilePath) &&
                    string.Equals(Path.GetFullPath(t.FilePath), fullSource, StringComparison.OrdinalIgnoreCase));
        }

        if (replacedOriginal && existing != null)
        {
            var updated = existing with
            {
                FilePath = fullOutput,
                FinalFileName = fileName,
                FileSizeBytes = actualSize > 0 ? actualSize : existing.FileSizeBytes,
                FileIdentity = identity,
                Message = string.IsNullOrWhiteSpace(summary) ? "已完成压缩" : summary,
            };
            await CommitAsync(async () =>
            {
                await store.SaveAsync(updated).ConfigureAwait(false);
                lock (sync)
                {
                    if (tasks.TryGetValue(existing.Id, out var ctx) && ctx.Data.State == DownloadState.Completed)
                        ctx.Data = updated;
                }
                return true;
            }).ConfigureAwait(false);
            NotifyChanged();
            return;
        }

        var item = existing != null
            ? existing.Item with { Id = $"compressed:{Guid.NewGuid():N}", Title = stem }
            : new MediaItem(
                Id: $"local-video:{Guid.NewGuid():N}",
                Title: stem,
                PartTitle: "",
                Cover: "",
                Kind: MediaKind.Video,
                Aid: 0,
                Bvid: "",
                Cid: 0,
                EpisodeId: 0,
                Index: 0,
                PageUrl: "");

        var entry = new DownloadTaskData(
            Id: Guid.NewGuid(),
            Item: item,
            Quality: existing?.Quality ?? 0,
            Directory: dir,
            State: DownloadState.Completed,
            Progress: 100,
            Message: string.IsNullOrWhiteSpace(summary) ? "已完成压缩" : summary,
            FilePath: fullOutput,
            CreatedAt: DateTimeOffset.UtcNow,
            OutputFileName: fileName,
            FinalFileName: fileName,
            FileIdentity: identity,
            FileSizeBytes: actualSize > 0 ? actualSize : null);

        await CommitAsync(async () =>
        {
            await store.SaveAsync(entry).ConfigureAwait(false);
            lock (sync) tasks[entry.Id] = new TaskContext(entry);
            return true;
        }).ConfigureAwait(false);
        NotifyChanged();
    }

    public ValueTask DisposeAsync()
    {
        lock (sync)
        {
            if (commands == 0) commandsFinished.TrySetResult();
            return new(disposal ??= Task.Run(DisposeCoreAsync));
        }
    }

    private async Task DisposeCoreAsync()
    {
        try
        {
            var stopping = shutdown.CancelAsync();
            Execution[] running;
            lock (sync) running = tasks.Values.Select(t => t.Running).OfType<Execution>().ToArray();
            await Task.WhenAll(running.Select(execution => execution.CancelAsync()));
            try { await stopping; }
            catch (AggregateException ex) { Trace.TraceError("Queue cancellation callback failed: {0}", ex); }
            await Task.WhenAll(commandsFinished.Task, Task.WhenAll(workers));
            // All producers have now left. No command can race the final pause or channel closure.
            await CommitAsync(async () =>
            {
                var paused = CaptureTasks().Where(t => t.State is DownloadState.Downloading or DownloadState.Merging or DownloadState.Queued)
                    .Select(t => t with { State = DownloadState.Paused, Message = "上次下载已暂停，可继续", Transfer = null }).ToArray();
                if (paused.Length > 0) await store.SaveBatchAsync(paused);
                lock (sync)
                {
                    structureRevision++;
                    foreach (var item in paused) tasks[item.Id].Data = item;
                }
                foreach (var context in tasks.Values.Where(t => t.Unsaved))
                {
                    try { await store.SaveAsync(context.Data); }
                    catch (Exception ex) { Trace.TraceError("Download state still unsaved ({0}).", ex.GetType().Name); }
                }
                return true;
            });
        }
        finally
        {
            channel.Writer.TryComplete();
            commits.Writer.TryComplete();
            try { await writer; }
            finally
            {
                try { coverRequests?.Dispose(); }
                finally
                {
                    try { downloader.Dispose(); }
                    finally { shutdown.Dispose(); }
                }
            }
        }
    }
}
