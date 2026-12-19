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
    private readonly Func<string, CancellationToken, Task> checkFfmpeg;
    private readonly Func<string, IReadOnlyList<string>, string?, string, CancellationToken, Task> mergeVideo;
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
    /// <summary>Raised on a queue worker after a completed download has been published and saved.</summary>
    public event Action<DownloadTaskData>? TaskCompleted;

    public DownloadQueue(IMediaService media, TaskStore store, string cache, Func<string> ffmpeg, INeteaseService? netease = null,
        Func<AppSettings>? settings = null)
        : this(media, store, cache, ffmpeg, netease, settings, new DanmakuMuxer()) { }

    internal DownloadQueue(IMediaService media, TaskStore store, string cache, Func<string> ffmpeg, INeteaseService? netease,
        Func<AppSettings>? settings, IDanmakuMuxer danmakuMuxer, MediaDownloader? downloader = null,
        Func<string, IReadOnlyList<string>, string?, string, CancellationToken, Task>? mergeVideo = null,
        Func<string, CancellationToken, Task>? checkFfmpeg = null)
    {
        this.media = media; this.store = store; this.cache = cache; this.ffmpeg = ffmpeg; this.netease = netease;
        this.settings = settings;
        Func<NetworkSettings>? network = settings == null ? null : () => settings().EffectiveNetwork;
        this.downloader = downloader ?? new(network: network);
        this.danmakuMuxer = danmakuMuxer;
        this.checkFfmpeg = checkFfmpeg ?? MediaDownloader.CheckFfmpegAsync;
        this.mergeVideo = mergeVideo ?? MediaDownloader.MergeAsync;
        coverRequests = network == null ? null : AudioExporter.CreateCoverClient(network);
        if (settings?.Invoke() is { } initial)
            UpdateLimits(initial.ConcurrentDownloads, initial.TaskSpeedLimitKbPerSecond);
        foreach (var item in store.Load())
        {
            tasks[item.Id] = new(RestoreTask(item));
        }
        writer = Task.Run(async () =>
        {
            await foreach (var commit in commits.Reader.ReadAllAsync()) await commit();
        });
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
        string? fileNameTemplate = null) => EnqueueAsync(items, quality, directory, fileNames, formatId, audio, allowCompletedDuplicate, fileNameTemplate);

    public async Task<int> EnqueueAsync(IEnumerable<MediaItem> items, int quality, string directory, IReadOnlyDictionary<string, string>? fileNames = null, string? formatId = null, AudioOutput? audio = null, bool allowCompletedDuplicate = false,
        string? fileNameTemplate = null)
    {
        using var command = EnterCommand();
        var preferences = settings?.Invoke();
        var groupCollections = preferences?.AutoCollectionDirectory == true;
        var added = 0;
        foreach (var item in items)
        {
            var output = audio;
            if (output == null && item.ExternalPlatform == BridgePlatform.SoundCloud)
            {
                if (media is not MediaRouter router) throw YoutubeEngine.ExternalFailure(BridgePlatform.SoundCloud, "Engine");
                var track = (await router.AudioAsync(item, shutdown.Token)).FirstOrDefault() ??
                    throw YoutubeEngine.ExternalFailure(BridgePlatform.SoundCloud, "NoAudio");
                output = new(track);
            }
            var destination = groupCollections ? FileNaming.CollectionDirectory(directory, item) : directory;
            var fileName = fileNames != null && fileNames.TryGetValue(item.Id, out var name)
                ? FileNaming.Normalize(name, output?.Extension ?? item.X?.OutputExtension ?? ".mp4") : null;
            var queuedTemplate = item.Netease == null ? null : fileNameTemplate ??
                (fileName != null ? null : preferences?.FileNameTemplate ?? FileNaming.DefaultTemplate);
            var data = new DownloadTaskData(Guid.NewGuid(), item, quality, destination, CreatedAt: DateTimeOffset.UtcNow,
                OutputFileName: fileName, FormatId: formatId, AudioOutput: output, OutputFileNameTemplate: queuedTemplate);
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
        ApplyBatchAsync(QueueBatchAction.ClearCompleted, expected);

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
            var danmakuFormat = isBiliVideo ? downloadSettings?.BiliDanmaku ?? BiliDanmakuFormat.Disabled : BiliDanmakuFormat.Disabled;
            var inVideoDanmaku = danmakuFormat is BiliDanmakuFormat.EmbedMkv or BiliDanmakuFormat.BurnMp4;
            var downloadProgressLimit = danmakuFormat == BiliDanmakuFormat.BurnMp4 ? 90 : 95;
            var related = item.Item.X?.Related ?? [];
            var executable = item.Item.X != null && item.AudioOutput == null && !item.Item.X.ExportGif ? "" : ffmpeg();
            if (item.AudioOutput is { } output) await AudioExporter.CheckAsync(executable, output, ct);
            else if (item.Item.X?.ExportGif == true) await AudioExporter.CheckGifAsync(executable, ct);
            else if (inVideoDanmaku) await danmakuMuxer.CheckCapabilitiesAsync(executable, danmakuFormat, ct);
            else if (item.Item.X == null && item.Item.Netease == null)
                await checkFfmpeg(executable, ct);
            Directory.CreateDirectory(item.Directory);
            var work = Path.Combine(cache, id.ToString("N")); Directory.CreateDirectory(work);
            await UpdateAsync(id, revision, t => t with { State = DownloadState.Downloading, Message = "获取媒体源" });
            var actualQuality = item.Quality;
            IReadOnlyList<string> videoFiles = []; string? audioFile = null;
            var temporary = Path.Combine(work, "merged" + (item.AudioOutput?.Extension ?? item.Item.X?.OutputExtension ?? ".mp4"));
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
                        Progress = fraction * 95, Message = "正在下载 X 附件" }), ct, transfer);
                    if (item.AudioOutput != null) videoFiles = [file];
                    else if (x.ExportGif) {
                        await UpdateAsync(id,revision,t => t with { State = DownloadState.Merging, Message = "转换 GIF" });
                        await MediaDownloader.RunAsync(executable, ["-hide_banner","-loglevel","error","-nostdin","-y","-protocol_whitelist","file","-i",file,
                            "-filter_complex","fps=15,scale='min(480,iw)':-2:flags=lanczos,split[v][p];[p]palettegen[pal];[v][pal]paletteuse","-loop","0",temporary],ct);
                    } else temporary = file;
                }
            }
            else if (item.Item.UsesBridge)
            {
                if (media is not MediaRouter router)
                    throw (item.Item.ExternalPlatform is { } source ? YoutubeEngine.ExternalFailure(source, "Engine") :
                        new BiliException("请安装 YouTube 下载组件。", BiliErrorKind.YoutubeComponent));
                var label = item.Item.ExternalPlatform is { } platform ? ExternalMediaLink.Label(platform) : "YouTube";
                var tracks = await router.FetchAsync(item, work, fraction => Report(id, revision, t => t with {
                    Progress = fraction * 95, Message = item.AudioOutput == null ? $"正在下载 {label} 视频" : "正在下载音轨" }), ct, transfer);
                videoFiles = tracks.Video; audioFile = tracks.Audio; actualQuality = tracks.Quality;
                await UpdateAsync(id, revision, t => t with { FormatId = tracks.Format });
            }
            else if (item.Item.Netease != null)
            {
                if (netease == null) throw new BiliException("请安装网易云音乐下载组件。", BiliErrorKind.NeteaseSession);
                var requestedOutput = item.AudioOutput ?? new AudioOutput(NeteaseQuality.TrackFor(item.Item, item.Quality), 0);
                var song = await netease.FetchSongAsync(item.Item, item.Quality, work, fraction => Report(id, revision, t => t with {
                    Progress = fraction * 85, Message = "正在下载网易云音频" }), ct, transfer);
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
                    var files = new List<string>(); videoFiles = files; audioFile = null;
                    long? estimatedBytes = plan.Variant.EstimatedBytes;
                    for (var p = 0; p < parts.Length; p++)
                    {
                        var index = p; var part = parts[p];
                        var file = Path.Combine(work, LinkParser.SafeName(part.Key) + ".part");
                        var last = DateTime.UtcNow.AddSeconds(-2);
                        await downloader.DownloadPartAsync(part, file, fraction =>
                        {
                            if ((DateTime.UtcNow - last).TotalMilliseconds < 700 && fraction < 1) return;
                            last = DateTime.UtcNow;
                            Report(id, revision, t => t with { Progress = (index + fraction) / parts.Length * downloadProgressLimit,
                                Message = $"正在下载  {plan.Variant.Label}" });
                        }, ct, transfer, estimatedBytes, p + 1 < parts.Length);
                        if (estimatedBytes.HasValue) estimatedBytes -= new FileInfo(file).Length;
                        if (p < plan.Video.Count) files.Add(file); else audioFile = file;
                    }
                    break;
                }
                catch (Exception ex) when (attempt < 2 && !ct.IsCancellationRequested && IsNetworkFailure(ex))
                {
                    await UpdateAsync(id, revision, t => t with { Message = "连接中断，重新获取地址后重试" });
                    await Task.Delay(TimeSpan.FromSeconds(2 << attempt), ct);
                }
            }
            ct.ThrowIfCancellationRequested();
            var inVideoComments = inVideoDanmaku
                ? await FetchOptionalAsync(token => media.GetDanmakuAsync(item.Item, BiliDanmakuFormat.Ass, token), ct)
                : default;
            var danmakuAss = inVideoComments.Content;
            var hasDanmaku = danmakuAss is { Length: > 0 };
            var burnDanmaku = hasDanmaku && danmakuFormat == BiliDanmakuFormat.BurnMp4;
            if (item.Item.X == null || item.AudioOutput != null)
                await UpdateAsync(id, revision, t => t with
                {
                    State = DownloadState.Merging, Progress = burnDanmaku ? 90 : 96,
                    Message = burnDanmaku ? "正在烧录弹幕…" : item.AudioOutput == null ? "合并音视频" : "处理音频"
                });
            if (item.AudioOutput is { } export) await AudioExporter.ExportAsync(executable, videoFiles, export, item.Item, temporary, ct, coverRequests);
            else if (hasDanmaku)
            {
                if (danmakuFormat == BiliDanmakuFormat.EmbedMkv) temporary = Path.ChangeExtension(temporary, ".mkv");
                danmakuOutput = temporary;
                Func<double?, bool, Task>? progress = burnDanmaku ? (fraction, hardware) =>
                {
                    Report(id, revision, t => t with
                    {
                        Progress = fraction is { } value ? Math.Max(t.Progress, 90 + Math.Clamp(value, 0, 1) * 9) : t.Progress,
                        Message = hardware ? "正在烧录弹幕（硬件加速）…" : "正在烧录弹幕…"
                    });
                    return Task.CompletedTask;
                } : null;
                await danmakuMuxer.MuxAsync(executable, danmakuFormat, videoFiles, audioFile, danmakuAss!, work, temporary, progress, ct);
            }
            else if (item.Item.X == null) await mergeVideo(executable, videoFiles, audioFile, temporary, ct);
            ct.ThrowIfCancellationRequested();
            var filename = item.Item.Netease != null
                ? NeteaseFileName(item, actualQuality, downloadSettings?.FileNameTemplate)
                : item.OutputFileName ?? (item.Item.ExternalPlatform != null ? FileNaming.Render(item.Item,
                    downloadSettings?.FileNameTemplate ?? FileNaming.DefaultTemplate, extension: item.AudioOutput?.Extension ?? ".mp4",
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
            await PublishAsync(item, revision, temporary, filename, extras, ct);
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
        var format = preferences.BiliDanmaku;
        var externalDanmaku = !item.Item.UsesBridge && format is BiliDanmakuFormat.Xml or BiliDanmakuFormat.Ass;
        var danmaku = externalDanmaku
            ? FetchOptionalAsync(token => media.GetDanmakuAsync(item.Item, format, token), ct)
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
        DownloadExtras extras, CancellationToken ct)
    {
        var lyrics = extras.EmbeddedLyrics.Content;
        var staged = new Dictionary<string, string>();
        string? staging = null;
        try
        {
            staging = await StageOutputAsync(temporary, item.Directory, lyrics != null, ct);
            // Restore the untouched export if the optional tag write leaves an incomplete staging file.
            var embedded = lyrics != null && AudioExporter.TryEmbedLyrics(staging, lyrics, ct);
            if (lyrics != null && !embedded)
            {
                DeleteOptionalStaging(staging);
                staging = null;
                staging = await StageOutputAsync(temporary, item.Directory, false, ct);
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
                return t with { State = DownloadState.Completed, Progress = 100, Extras = results,
                    Message = results?.HasFailure == true ? "下载完成，部分附加内容保存失败。" : "下载完成",
                    FilePath = destination, FinalFileName = Path.GetFileName(destination), FileIdentity = identity };
            });
        }
        finally
        {
            foreach (var file in staged.Values) DeleteOptionalStaging(file);
            if (staging != null) DeleteOptionalStaging(staging);
        }
    }

    private static async Task<string> StageOutputAsync(string output, string directory, bool keepExtension, CancellationToken ct)
    {
        await using var source = File.OpenRead(output);
        return await StageAsync(source, directory, keepExtension ? Path.GetExtension(output) : "", ct);
    }

    private static async Task<string> StageAsync(Stream source, string directory, string extension, CancellationToken ct)
    {
        // Same-directory staging keeps the final rename atomic, even on a different volume from the cache.
        var target = FileNaming.CreateStagingFile(directory, extension);
        try
        {
            await using (target) await source.CopyToAsync(target, ct);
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
    public Task RemoveAsync(Guid id, bool deleteFile) => RemoveTaskAsync(id, deleteFile, null);

    public Task<bool> RemoveCompletedAsync(DownloadTaskData expected, bool deleteFile) =>
        expected.State == DownloadState.Completed ? RemoveTaskAsync(expected.Id, deleteFile, expected) : Task.FromResult(false);

    private async Task<bool> RemoveTaskAsync(Guid id, bool deleteFile, DownloadTaskData? expectedCompleted)
    {
        using var command = EnterCommand();
        BiliException? error = null;
        var result = await CommitAsync<(bool Removed, Execution? Running)>(async () =>
        {
            DownloadTaskData removed;
            lock (sync)
            {
                if (!tasks.TryGetValue(id, out var context)) return default;
                removed = context.Data;
                if (expectedCompleted != null && !SameCompletedRecord(removed, expectedCompleted)) return default;
            }
            await store.DeleteAsync(id);
            Execution? running;
            lock (sync) running = DetachTaskLocked(id);
            if (deleteFile && removed.State == DownloadState.Completed)
            {
                // Keep the shared-path check and deletion ordered with new publications.
                try { DeleteOutput(removed); }
                catch (BiliException ex) { error = ex; }
            }
            return (true, running);
        }).ConfigureAwait(false);
        if (!result.Removed) return false;
        if (result.Running != null) await result.Running.CancelAsync().ConfigureAwait(false);
        NotifyChanged();
        if (result.Running != null) await result.Running.Finished.Task.ConfigureAwait(false);
        DeleteCache(id);
        if (error != null) throw error;
        return true;
    }

    private void DeleteOutput(DownloadTaskData removed)
    {
        if (string.IsNullOrWhiteSpace(removed.FilePath)) return;
        try
        {
            var path = Path.GetFullPath(removed.FilePath);
            var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
            if (CaptureTasks().Any(other => other.State == DownloadState.Completed && !string.IsNullOrWhiteSpace(other.FilePath)
                && string.Equals(Path.GetFullPath(other.FilePath), path, comparison)))
                throw new BiliException("其他已完成记录仍在使用该文件，已仅移除记录并保留本地文件。");
            CompletedFile.Delete(path, removed.FileIdentity);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
        {
            throw new BiliException("任务记录已移除，但本地文件正在使用或无权删除。");
        }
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
