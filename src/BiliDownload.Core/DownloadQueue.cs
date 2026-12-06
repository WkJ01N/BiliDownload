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
    private readonly Func<string, IReadOnlyList<string>, string?, string, CancellationToken, Task> mergeVideo;
    private readonly HttpClient? coverRequests;
    private readonly string cache;
    private readonly object sync = new();
    private readonly Dictionary<Guid, DownloadTaskData> tasks = new();
    private readonly Dictionary<Guid,int> waitingForAttachments = new();
    private readonly Dictionary<Guid, int> revisions = new();
    private readonly Dictionary<Guid, SemaphoreSlim> executionGates = new();
    private readonly Dictionary<Guid, CancellationTokenSource> running = new();
    private readonly Channel<(Guid Id, int Revision)> channel = Channel.CreateUnbounded<(Guid, int)>();
    private readonly CancellationTokenSource shutdown = new();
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
        Func<string, IReadOnlyList<string>, string?, string, CancellationToken, Task>? mergeVideo = null)
    {
        this.media = media; this.store = store; this.cache = cache; this.ffmpeg = ffmpeg; this.netease = netease;
        this.settings = settings;
        Func<NetworkSettings>? network = settings == null ? null : () => settings().EffectiveNetwork;
        this.downloader = downloader ?? new(network: network);
        this.danmakuMuxer = danmakuMuxer;
        this.mergeVideo = mergeVideo ?? MediaDownloader.MergeAsync;
        coverRequests = network == null ? null : AudioExporter.CreateCoverClient(network);
        if (settings?.Invoke() is { } initial)
            UpdateLimits(initial.ConcurrentDownloads, initial.TaskSpeedLimitKbPerSecond);
        foreach (var item in store.Load())
        {
            tasks[item.Id] = item.State is DownloadState.Completed or DownloadState.Canceled or DownloadState.Failed ? item :
                item with { State = DownloadState.Paused, Message = "上次下载已暂停，可继续" };
            revisions[item.Id] = 0;
            executionGates[item.Id] = new(1);
        }
        workers = Enumerable.Range(0, 4).Select(_ => Task.Run(WorkerAsync)).ToArray();
    }
    public IReadOnlyList<DownloadTaskData> Snapshot() { lock (sync) return tasks.Values.OrderByDescending(t => t.CreatedAt).ToArray(); }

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
        var preferences = settings?.Invoke();
        var groupCollections = preferences?.AutoCollectionDirectory == true;
        var added = 0;
        foreach (var item in items)
        {
            var output = audio;
            if (output == null && item.ExternalPlatform == BridgePlatform.SoundCloud)
            {
                if (media is not MediaRouter router) throw YoutubeEngine.ExternalFailure(BridgePlatform.SoundCloud, "Engine");
                var track = (await router.AudioAsync(item)).FirstOrDefault() ??
                    throw YoutubeEngine.ExternalFailure(BridgePlatform.SoundCloud, "NoAudio");
                output = new(track);
            }
            var child = groupCollections ? FileNaming.CollectionDirectoryName(item) : null;
            var destination = child == null ? directory : Path.Combine(directory, child);
            var fileName = fileNames != null && fileNames.TryGetValue(item.Id, out var name)
                ? FileNaming.Normalize(name, output?.Extension ?? item.X?.OutputExtension ?? ".mp4") : null;
            var queuedTemplate = item.Netease == null ? null : fileNameTemplate ??
                (fileName != null ? null : preferences?.FileNameTemplate ?? FileNaming.DefaultTemplate);
            DownloadTaskData data;
            lock (sync)
            {
                if (tasks.Values.Any(t => SameDownload(t, item, quality, output) &&
                    (IsActive(t) || !allowCompletedDuplicate && t.State == DownloadState.Completed))) continue;
                data = new(Guid.NewGuid(), item, quality, destination, CreatedAt: DateTimeOffset.UtcNow,
                    OutputFileName: fileName, FormatId: formatId, AudioOutput: output, OutputFileNameTemplate: queuedTemplate);
                tasks.Add(data.Id, data); revisions[data.Id] = 0; executionGates[data.Id] = new(1);
                store.SaveAsync(data).GetAwaiter().GetResult();
            }
            channel.Writer.TryWrite((data.Id, 0));
            added++;
        }
        Changed?.Invoke();
        return added;
    }

    public Task<bool> RedownloadCompletedAsync(Guid id) => Task.Run(() =>
    {
        int revision;
        lock (sync)
        {
            if (!tasks.TryGetValue(id, out var old) || old.State != DownloadState.Completed ||
                tasks.Values.Any(t => IsActive(t) && SameDownload(t, old.Item, old.Quality, old.AudioOutput))) return false;
            var data = InState(old, DownloadState.Queued) with
            {
                CreatedAt = DateTimeOffset.UtcNow,
                Progress = 0,
                FilePath = null,
                OutputFileName = old.FinalFileName ?? old.OutputFileName,
                OutputFileNameTemplate = null,
                FinalFileName = null,
            };
            store.SaveAsync(data).GetAwaiter().GetResult();
            (revision, _) = ChangeStateLocked(data);
        }
        channel.Writer.TryWrite((id, revision));
        Changed?.Invoke();
        return true;
    });

    private static bool IsActive(DownloadTaskData task) =>
        task.State is DownloadState.Queued or DownloadState.Downloading or DownloadState.Merging or DownloadState.Paused;

    private static bool SameDownload(DownloadTaskData task, MediaItem item, int quality, AudioOutput? audio) =>
        task.Item.X?.OutputExtension == item.X?.OutputExtension &&
        (task.Item.YoutubeId ?? task.Item.Id) == (item.YoutubeId ?? item.Id) &&
        task.Quality == quality && task.AudioOutput?.Track.Id == audio?.Track.Id && task.AudioOutput?.Mp3Kbps == audio?.Mp3Kbps;

    public async Task SetStateAsync(Guid id, DownloadState state)
    {
        int revision;
        lock (sync)
        {
            if (!tasks.TryGetValue(id, out var old)) return;
            if (old.State == DownloadState.Completed) return;
            if (state == DownloadState.Queued && old.State is not (DownloadState.Paused or DownloadState.Failed)) return;
            var data = InState(old, state);
            store.SaveAsync(data).GetAwaiter().GetResult();
            (revision, var active) = ChangeStateLocked(data);
            active?.Cancel();
            if (state != DownloadState.Queued) WakeDocuments(id);
        }
        Changed?.Invoke();
        if (state == DownloadState.Queued) channel.Writer.TryWrite((id, revision));
        if (state == DownloadState.Canceled)
        {
            SemaphoreSlim execution;
            lock (sync) execution = executionGates[id];
            await execution.WaitAsync();
            try
            {
                bool canceled; lock (sync) canceled = tasks.TryGetValue(id, out var current) && current.State == DownloadState.Canceled;
                if (canceled) DeleteCache(id);
            }
            finally { execution.Release(); }
        }
    }

    public Task<int> ApplyBatchAsync(QueueBatchAction action) => ApplyBatchAsync(action, null);

    public Task<int> ClearCompletedAsync(IEnumerable<DownloadTaskData> expected) =>
        ApplyBatchAsync(QueueBatchAction.ClearCompleted, expected.DistinctBy(task => task.Id).ToDictionary(task => task.Id));

    private Task<int> ApplyBatchAsync(QueueBatchAction action, Dictionary<Guid, DownloadTaskData>? expected) => Task.Run(async () =>
    {
        var removals = new List<(Guid Id, SemaphoreSlim Execution)>();
        int count;
        lock (sync)
        {
            var eligible = tasks.Values.Where(task => QueueBatch.CanApply(task, action) && (expected == null ||
                expected.TryGetValue(task.Id, out var previous) && SameCompletedRecord(task, previous))).ToArray();
            count = eligible.Length;
            if (count == 0) return 0;
            var cancellations = new List<CancellationTokenSource>();

            if (action is QueueBatchAction.ClearCanceled or QueueBatchAction.ClearCompleted)
            {
                store.DeleteBatchAsync(eligible.Select(task => task.Id).ToArray()).GetAwaiter().GetResult();
                foreach (var task in eligible)
                {
                    var (execution, active) = DetachTaskLocked(task.Id);
                    removals.Add((task.Id, execution));
                    if (active != null) cancellations.Add(active);
                }
                foreach (var task in eligible) WakeDocuments(task.Id);
            }
            else
            {
                var state = action == QueueBatchAction.PauseAll ? DownloadState.Paused : DownloadState.Queued;
                var updated = eligible.OrderBy(task => task.CreatedAt).Select(task => InState(task, state)).ToArray();
                store.SaveBatchAsync(updated).GetAwaiter().GetResult();
                foreach (var task in updated)
                {
                    var (_, active) = ChangeStateLocked(task);
                    if (active != null) cancellations.Add(active);
                }
                // Publish every new revision before a worker can resume or wake a dependent task.
                foreach (var task in updated)
                {
                    if (state == DownloadState.Queued) channel.Writer.TryWrite((task.Id, revisions[task.Id]));
                    else WakeDocuments(task.Id);
                }
            }

            foreach (var active in cancellations) active.Cancel();
        }

        Changed?.Invoke();
        foreach (var (id, execution) in removals)
        {
            await execution.WaitAsync();
            try { DeleteCache(id); }
            finally { execution.Release(); }
        }

        return count;
    });

    private static DownloadTaskData InState(DownloadTaskData task, DownloadState state) => task with
    {
        State = state,
        Transfer = null,
        FailureKind = null,
        Message = state switch { DownloadState.Paused => "已暂停", DownloadState.Canceled => "已取消", _ => "等待下载" }
    };

    private (int Revision, CancellationTokenSource? Active) ChangeStateLocked(DownloadTaskData task)
    {
        var id = task.Id;
        var revision = ++revisions[id];
        tasks[id] = task;
        waitingForAttachments.Remove(id);
        running.Remove(id, out var active);
        return (revision, active);
    }

    // Called under sync when an attachment settles. Waiting documents do not occupy a worker.
    private void WakeDocuments(Guid attachment)
    {
        foreach (var (id, revision) in waitingForAttachments.ToArray()) {
            if (tasks.TryGetValue(id, out var doc) && doc.Item.X?.Related?.Contains(attachment.ToString()) == true) {
                waitingForAttachments.Remove(id);
                channel.Writer.TryWrite((id, revision));
            }
        }
    }
    private async Task UpdateAsync(Guid id, int revision, Func<DownloadTaskData, DownloadTaskData> update, bool persist = true)
    {
        DownloadTaskData data;
        bool completed;
        lock (sync)
        {
            if (revisions[id] != revision || !tasks.TryGetValue(id, out var previous)) return;
            data = update(previous);
            if (data.State != DownloadState.Downloading && data.Transfer != null) data = data with { Transfer = null };
            tasks[id] = data;
            // Serialize persistent state transitions before a newer pause/resume can be persisted.
            if (persist) store.SaveAsync(data).GetAwaiter().GetResult();
            completed = persist && previous.State != DownloadState.Completed && data.State == DownloadState.Completed;
            if (data.State is DownloadState.Completed or DownloadState.Failed) WakeDocuments(id);
        }
        Changed?.Invoke();
        if (completed && TaskCompleted is { } handlers)
        {
            foreach (Action<DownloadTaskData> handler in handlers.GetInvocationList())
            {
                try { handler(data); }
                catch (Exception ex) { Trace.TraceError("Download completion listener failed ({0}).", ex.GetType().Name); }
            }
        }
        await Task.CompletedTask;
    }

    private void UpdateTransfer(Guid id, int revision, DownloadTelemetry transfer)
    {
        lock (sync)
        {
            if (revisions[id] != revision || !tasks.TryGetValue(id, out var task) || task.State != DownloadState.Downloading) return;
            if (task.Transfer == transfer) return;
            tasks[id] = task with { Transfer = transfer };
        }
        Changed?.Invoke();
    }

    private async Task WorkerAsync()
    {
        try
        {
            while (await ReadNextAsync() is { } next)
            {
                var (id, revision) = next;
                SemaphoreSlim? heldExecution = null;
                try
                {
                SemaphoreSlim execution;
                lock (sync) execution = executionGates[id];
                await execution.WaitAsync(shutdown.Token);
                heldExecution = execution;
                DownloadTaskData item; CancellationTokenSource token;
                lock (sync)
                {
                    if (revisions[id] != revision || !tasks.ContainsKey(id) || tasks[id].State != DownloadState.Queued) continue;
                    item = tasks[id];
                    if (item.Item.X?.Related is { Length: > 0 } dependencies && dependencies.Any(key =>
                        Guid.TryParse(key,out var dependency) && tasks.TryGetValue(dependency,out var task) &&
                        task.State is DownloadState.Downloading or DownloadState.Merging or DownloadState.Queued)) {
                        waitingForAttachments[id] = revision;
                        continue;
                    }
                    token = CancellationTokenSource.CreateLinkedTokenSource(shutdown.Token); running[id] = token;
                }
                using (token)
                {
                    using var tickerStop = CancellationTokenSource.CreateLinkedTokenSource(token.Token);
                    var transfer = new DownloadTransfer(() => Volatile.Read(ref taskSpeedLimitKbPerSecond),
                        sample => UpdateTransfer(id, revision, sample));
                    var ticker = transfer.RunTickerAsync(tickerStop.Token);
                    string? danmakuOutput = null;
                    try
                    {
                        var ct = token.Token;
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
                            await MediaDownloader.CheckFfmpegAsync(executable, ct);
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
                                var file = await router.FetchXAsync(item,work, fraction => UpdateAsync(id,revision,t => t with {
                                    Progress = fraction * 95, Message = "正在下载 X 附件" }, false).GetAwaiter().GetResult(), ct, transfer);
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
                            var tracks = await router.FetchAsync(item, work, fraction => UpdateAsync(id, revision, t => t with {
                                Progress = fraction * 95, Message = item.AudioOutput == null ? $"正在下载 {label} 视频" : "正在下载音轨" }, false).GetAwaiter().GetResult(), ct, transfer);
                            videoFiles = tracks.Video; audioFile = tracks.Audio; actualQuality = tracks.Quality;
                            await UpdateAsync(id, revision, t => t with { FormatId = tracks.Format });
                        }
                        else if (item.Item.Netease != null)
                        {
                            if (netease == null) throw new BiliException("请安装网易云音乐下载组件。", BiliErrorKind.NeteaseSession);
                            var requestedOutput = item.AudioOutput ?? new AudioOutput(NeteaseQuality.TrackFor(item.Item, item.Quality), 0);
                            var song = await netease.FetchSongAsync(item.Item, item.Quality, work, fraction => UpdateAsync(id, revision, t => t with {
                                Progress = fraction * 85, Message = "正在下载网易云音频" }, false).GetAwaiter().GetResult(), ct, transfer);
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
                                        UpdateAsync(id, revision, t => t with { Progress = (index + fraction) / parts.Length * downloadProgressLimit,
                                            Message = $"正在下载  {plan.Variant.Label}" }, false).GetAwaiter().GetResult();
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
                        var danmakuAss = inVideoDanmaku
                            ? await FetchOptionalAsync(token => media.GetDanmakuAsync(item.Item, BiliDanmakuFormat.Ass, token), ct)
                            : null;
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
                            Func<double?, bool, Task>? progress = burnDanmaku ? (fraction, hardware) => UpdateAsync(id, revision, t => t with
                            {
                                Progress = fraction is { } value ? Math.Max(t.Progress, 90 + Math.Clamp(value, 0, 1) * 9) : t.Progress,
                                Message = hardware ? "正在烧录弹幕（硬件加速）…" : "正在烧录弹幕…"
                            }, false) : null;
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
                        var (lyrics, sidecars) = await GetDownloadExtrasAsync(item, downloadSettings, ct);
                        var staging = Path.Combine(item.Directory, $".bilidownload-{id:N}.tmp" +
                            (lyrics == null ? "" : Path.GetExtension(temporary)));
                        try
                        {
                            await StageOutputAsync(temporary, staging, ct);
                            // Restore the untouched export if the optional tag write leaves an incomplete staging file.
                            if (lyrics != null && !AudioExporter.TryEmbedLyrics(staging, lyrics, ct))
                                await StageOutputAsync(temporary, staging, ct);
                            var stagedExtensions = new List<string>(sidecars.Length);
                            foreach (var sidecar in sidecars)
                                if (await TryStageSidecarAsync(staging + sidecar.Extension, sidecar.Content, ct))
                                    stagedExtensions.Add(sidecar.Extension);
                            await UpdateAsync(id, revision, t => {
                                ct.ThrowIfCancellationRequested();
                                var destination = FileNaming.MoveUnique(staging, item.Directory, filename, stagedExtensions);
                                foreach (var extension in stagedExtensions)
                                {
                                    try { File.Move(staging + extension, Path.ChangeExtension(destination, extension)); }
                                    catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
                                }
                                return t with { State = DownloadState.Completed, Progress = 100, Message = "下载完成", FilePath = destination, FinalFileName = Path.GetFileName(destination) };
                            });
                        }
                        finally
                        {
                            foreach (var sidecar in sidecars) DeleteOptionalStaging(staging + sidecar.Extension);
                            DeleteOptionalStaging(staging);
                        }
                        ct.ThrowIfCancellationRequested();
                        // Only this task's generated cache is removed; user output is never deleted.
                        try { Directory.Delete(work, true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
                    }
                    catch (Exception ex) when (token.IsCancellationRequested && IsNetworkFailure(ex)) { }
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
                        if (danmakuOutput != null) DeleteOptionalStaging(danmakuOutput);
                        tickerStop.Cancel();
                        try { await ticker; }
                        catch (OperationCanceledException) when (tickerStop.IsCancellationRequested) { }
                        lock (sync) { if (revisions[id] == revision) running.Remove(id); }
                    }
                }
                }
                finally
                {
                    heldExecution?.Release();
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
        IOException or UnauthorizedAccessException => "文件写入失败，请检查空间和目录权限。",
        _ => "下载失败，请重试或检查源视频是否仍可播放。",
    };

    private sealed record DownloadSidecar(string Extension, byte[] Content);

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

    private async Task<(string? Lyrics, DownloadSidecar[] Sidecars)> GetDownloadExtrasAsync(
        DownloadTaskData item, AppSettings? preferences, CancellationToken ct)
    {
        if (preferences == null) return (null, []);
        if (item.Item.Netease is { } song && netease != null && (preferences.SaveNeteaseLyrics || preferences.EmbedNeteaseLyrics))
        {
            var lyrics = await FetchOptionalTextAsync(token => netease.GetLyricsAsync(song.SongId, token), ct);
            return (preferences.EmbedNeteaseLyrics ? lyrics : null,
                preferences.SaveNeteaseLyrics && lyrics != null ? [new(".lrc", Encoding.UTF8.GetBytes(lyrics))] : []);
        }
        if (item.AudioOutput != null || item.Item.Netease != null || item.Item.X != null) return (null, []);

        var subtitles = preferences.DownloadVideoSubtitles
            ? FetchOptionalTextAsync(token => media.GetSubtitlesAsync(item.Item, token), ct)
            : Task.FromResult<string?>(null);
        var format = preferences.BiliDanmaku;
        var danmaku = !item.Item.UsesBridge && format is BiliDanmakuFormat.Xml or BiliDanmakuFormat.Ass
            ? FetchOptionalAsync(token => media.GetDanmakuAsync(item.Item, format, token), ct)
            : Task.FromResult<byte[]?>(null);
        await Task.WhenAll(subtitles, danmaku);
        var sidecars = new List<DownloadSidecar>(2);
        if (await subtitles is { } text) sidecars.Add(new(".srt", Encoding.UTF8.GetBytes(text)));
        if (await danmaku is { Length: > 0 } data) sidecars.Add(new(format == BiliDanmakuFormat.Xml ? ".xml" : ".ass", data));
        return (null, sidecars.ToArray());
    }

    private static async Task<string?> FetchOptionalTextAsync(Func<CancellationToken, Task<string?>> fetch, CancellationToken ct)
    {
        var text = await FetchOptionalAsync(fetch, ct);
        return string.IsNullOrWhiteSpace(text) ? null : text;
    }

    private static async Task<T?> FetchOptionalAsync<T>(Func<CancellationToken, Task<T?>> fetch, CancellationToken ct) where T : class
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(TimeSpan.FromSeconds(30));
        try
        {
            var content = await fetch(timeout.Token);
            ct.ThrowIfCancellationRequested();
            return content;
        }
        catch (Exception)
        {
            ct.ThrowIfCancellationRequested();
            return null;
        }
    }

    private static async Task StageOutputAsync(string output, string staging, CancellationToken ct)
    {
        await using var source = File.OpenRead(output);
        await using var target = new FileStream(staging, FileMode.Create, FileAccess.Write, FileShare.None, 65536, true);
        await source.CopyToAsync(target, ct);
    }

    private static async Task<bool> TryStageSidecarAsync(string file, byte[] content, CancellationToken ct)
    {
        try
        {
            await File.WriteAllBytesAsync(file, content, ct);
            return true;
        }
        catch (Exception)
        {
            ct.ThrowIfCancellationRequested();
            return false;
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

    private async Task<bool> RemoveTaskAsync(Guid id, bool deleteFile, DownloadTaskData? expectedCompleted) {
        SemaphoreSlim execution;
        DownloadTaskData? removed;
        lock (sync) {
            if (!tasks.TryGetValue(id, out removed)) return false;
            if (expectedCompleted != null && !SameCompletedRecord(removed, expectedCompleted)) return false;
            (execution, var active) = DetachTaskLocked(id);
            WakeDocuments(id);
            active?.Cancel();
        }
        Changed?.Invoke();
        await execution.WaitAsync();
        try {
            await store.DeleteAsync(id);
            DeleteCache(id);
            if (deleteFile && removed?.State == DownloadState.Completed && !string.IsNullOrWhiteSpace(removed.FilePath) && File.Exists(removed.FilePath))
            {
                try { File.Delete(removed.FilePath); }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    throw new BiliException("任务记录已移除，但本地文件正在使用或无权删除。");
                }
            }
        } finally { execution.Release(); }
        return true;
    }

    private static bool SameCompletedRecord(DownloadTaskData current, DownloadTaskData expected) =>
        current.State == DownloadState.Completed && expected.State == DownloadState.Completed &&
        current.CreatedAt == expected.CreatedAt && current.FilePath == expected.FilePath;

    private (SemaphoreSlim Execution, CancellationTokenSource? Active) DetachTaskLocked(Guid id)
    {
        tasks.Remove(id);
        waitingForAttachments.Remove(id);
        ++revisions[id];
        running.Remove(id, out var active);
        return (executionGates[id], active);
    }

    private void DeleteCache(Guid id)
    {
        var directory = Path.Combine(cache, id.ToString("N"));
        if (Directory.Exists(directory))
            try { Directory.Delete(directory, true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    public async ValueTask DisposeAsync()
    {
        shutdown.Cancel(); channel.Writer.TryComplete();
        await Task.WhenAll(workers);
        foreach (var item in Snapshot().Where(t => t.State is DownloadState.Downloading or DownloadState.Merging or DownloadState.Queued))
            await store.SaveAsync(item with { State = DownloadState.Paused, Message = "上次下载已暂停，可继续" });
        coverRequests?.Dispose(); downloader.Dispose(); shutdown.Dispose();
    }
}
