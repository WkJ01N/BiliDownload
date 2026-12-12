using System.Net;
using System.Net.Sockets;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class DownloadQueueNetworkTests
{
    private static readonly MediaItem Video = new("video:7", "视频", "", "", MediaKind.Video, 7,
        "BV1MU411S7iJ", 7, 0, 1, "https://www.bilibili.com/video/BV1MU411S7iJ");
    private static readonly byte[] VideoBytes = [1, 2, 3];

    [Fact]
    public Task TransferIOExceptionRefreshesPlayUrlAndIsReportedAsNetworkFailure() => InTempDirectoryAsync(async root =>
    {
        var media = new PlanMedia();
        var handler = new MediaHandler(_ =>
        {
            var content = new StreamContent(new ResetStream());
            content.Headers.ContentLength = VideoBytes.Length;
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = content };
        });
        var store = new TaskStore(Path.Combine(root, "data"));
        await using var queue = CreateQueue(root, store, media, handler);
        var completed = 0;
        queue.TaskCompleted += _ => Interlocked.Increment(ref completed);

        var result = await DownloadAsync(queue, root);

        Assert.Equal(DownloadState.Failed, result.State);
        Assert.Equal(3, media.PlanRequests);
        Assert.Equal(["/video-1", "/video-2", "/video-3"], handler.RequestPaths);
        Assert.DoesNotContain("文件写入", result.Message);
        Assert.Matches("连接|中断|网络", result.Message);
        Assert.Equal(0, Volatile.Read(ref completed));
        Assert.Equal(result, Assert.Single(store.Load()));
    });

    [Fact]
    public Task UnknownPartialLengthNeverReachesPublicationOrCompletion() => InTempDirectoryAsync(async root =>
    {
        var media = new PlanMedia();
        var handler = new MediaHandler(_ =>
        {
            var content = new ByteArrayContent(VideoBytes);
            content.Headers.ContentRange = new(0, VideoBytes.Length - 1);
            return new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = content };
        });
        var store = new TaskStore(Path.Combine(root, "data"));
        await using var queue = CreateQueue(root, store, media, handler);
        var completed = 0;
        queue.TaskCompleted += _ => Interlocked.Increment(ref completed);
        var task = await DownloadAsync(queue, root);
        Assert.Equal(DownloadState.Failed, task.State);
        Assert.Contains("总长度", task.Message);
        Assert.Null(task.FilePath);
        Assert.Equal(0, Volatile.Read(ref completed));
        Assert.Empty(Directory.EnumerateFiles(task.Directory));
        Assert.Equal(task, Assert.Single(store.Load()));
    });

    [Fact]
    public Task PlayUrlTimeoutAndIOExceptionRetryAndNotifyAfterCompletionIsSaved() => InTempDirectoryAsync(async root =>
    {
        var media = new PlanMedia(request => request switch
        {
            1 => new IOException("Response ended before JSON arrived."),
            2 => new OperationCanceledException("One request timed out."),
            _ => null,
        });
        var handler = new MediaHandler(_ => new HttpResponseMessage(HttpStatusCode.OK)
        {
            Content = new ByteArrayContent(VideoBytes),
        });
        var store = new TaskStore(Path.Combine(root, "data"));
        await using var queue = CreateQueue(root, store, media, handler);
        var notified = new TaskCompletionSource<(DownloadTaskData Task, DownloadTaskData Saved, bool FileExists)>(
            TaskCreationOptions.RunContinuationsAsynchronously);
        var notificationCount = 0;
        queue.TaskCompleted += _ => throw new InvalidOperationException("Listener failure must not fail the download.");
        queue.TaskCompleted += task =>
        {
            Interlocked.Increment(ref notificationCount);
            try { notified.TrySetResult((task, Assert.Single(store.Load()), File.Exists(task.FilePath))); }
            catch (Exception ex) { notified.TrySetException(ex); }
        };

        var result = await DownloadAsync(queue, root);
        Assert.True(result.State == DownloadState.Completed, result.Message);
        var notification = await notified.Task.WaitAsync(TimeSpan.FromSeconds(5));

        Assert.Equal(3, media.PlanRequests);
        Assert.Equal(["/video-3"], handler.RequestPaths);
        Assert.Equal(result, notification.Task);
        Assert.Equal(result, notification.Saved);
        Assert.True(notification.FileExists);
        Assert.Equal(VideoBytes, await File.ReadAllBytesAsync(result.FilePath!));
        Assert.Equal(1, Volatile.Read(ref notificationCount));
        Assert.Equal(DownloadState.Completed, Assert.Single(queue.Snapshot()).State);
    });

    [Fact]
    public Task DiskWriteFailureDuringTransferDoesNotRefreshPlayUrl() => InTempDirectoryAsync(async root =>
    {
        var media = new PlanMedia();
        var handler = new MediaHandler(_ =>
        {
            var work = Assert.Single(Directory.GetDirectories(Path.Combine(root, "cache")));
            Directory.CreateDirectory(Path.Combine(work, "video.part"));
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(VideoBytes) };
        });
        var store = new TaskStore(Path.Combine(root, "data"));
        await using var queue = CreateQueue(root, store, media, handler);

        var result = await DownloadAsync(queue, root);

        Assert.Equal(DownloadState.Failed, result.State);
        Assert.Equal(1, media.PlanRequests);
        Assert.Single(handler.RequestPaths);
        Assert.Contains("文件写入失败", result.Message);
    });

    [Fact]
    public Task RestrictedPlayUrlIsNotRetried() => InTempDirectoryAsync(async root =>
    {
        var media = new PlanMedia(_ => new HttpRequestException("Restricted.", null, HttpStatusCode.PreconditionFailed));
        var handler = new MediaHandler(_ => throw new InvalidOperationException("A restricted plan must not start a transfer."));
        var store = new TaskStore(Path.Combine(root, "data"));
        await using var queue = CreateQueue(root, store, media, handler);

        var result = await DownloadAsync(queue, root);

        Assert.Equal(DownloadState.Failed, result.State);
        Assert.Equal(BiliErrorKind.RequestRestricted, result.FailureKind);
        Assert.Equal(1, media.PlanRequests);
        Assert.Empty(handler.RequestPaths);
    });

    [Fact]
    public async Task BiliClientPreservesRequestTimeoutAsARetryableError()
    {
        using var client = new BiliClient(new MediaHandler(_ => throw new OperationCanceledException()));

        var error = await Assert.ThrowsAsync<BiliClient.RequestTimeoutException>(() =>
            client.GetPlanAsync(Video with { Kind = MediaKind.Bangumi, EpisodeId = 1 }, 80));

        Assert.Contains("超时", error.Message);
    }

    private static DownloadQueue CreateQueue(string root, TaskStore store, PlanMedia media, MediaHandler handler) =>
        new(media, store, Path.Combine(root, "cache"), () => "", null,
            () => new(root, BiliDanmaku: BiliDanmakuFormat.EmbedMkv), new NoopMuxer(), new MediaDownloader(handler),
            (_, videos, _, output, _) =>
            {
                File.Copy(Assert.Single(videos), output, overwrite: true);
                return Task.CompletedTask;
            });

    private static async Task<DownloadTaskData> DownloadAsync(DownloadQueue queue, string root)
    {
        var terminal = new TaskCompletionSource<DownloadTaskData>(TaskCreationOptions.RunContinuationsAsynchronously);
        void Changed()
        {
            if (queue.Snapshot().SingleOrDefault() is { State: DownloadState.Completed or DownloadState.Failed } task)
                terminal.TrySetResult(task);
        }
        queue.Changed += Changed;
        try
        {
            await queue.AddAsync([Video], 80, Path.Combine(root, "output"));
            return await terminal.Task.WaitAsync(TimeSpan.FromSeconds(15));
        }
        finally { queue.Changed -= Changed; }
    }

    private static async Task InTempDirectoryAsync(Func<string, Task> test)
    {
        var directory = Directory.CreateTempSubdirectory("bili-queue-network-");
        try { await test(directory.FullName); }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            directory.Delete(recursive: true);
        }
    }

    private sealed class PlanMedia(Func<int, Exception?>? planFailure = null) : IMediaService
    {
        public int PlanRequests { get; private set; }

        public Task<IReadOnlyList<MediaCatalog>> ResolveAsync(string input, CancellationToken ct = default) => throw new NotSupportedException();
        public Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct = default) => throw new NotSupportedException();
        public Task<DownloadPlan> GetPlanAsync(MediaItem item, int quality, CancellationToken ct = default)
        {
            var request = ++PlanRequests;
            if (planFailure?.Invoke(request) is { } failure) return Task.FromException<DownloadPlan>(failure);
            return Task.FromResult(new DownloadPlan(new(quality, "1080p", 1080, "avc1"),
                [new("video", $"https://media.example/video-{request}", [])], null));
        }
    }

    private sealed class MediaHandler(Func<HttpRequestMessage, HttpResponseMessage> respond) : HttpMessageHandler
    {
        public List<string> RequestPaths { get; } = [];

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            RequestPaths.Add(request.RequestUri!.AbsolutePath);
            return Task.FromResult(respond(request));
        }
    }

    private sealed class ResetStream : MemoryStream
    {
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default) =>
            ValueTask.FromException<int>(new IOException("Connection reset.", new SocketException((int)SocketError.ConnectionReset)));
    }

    private sealed class NoopMuxer : IDanmakuMuxer
    {
        public Task CheckCapabilitiesAsync(string ffmpeg, BiliDanmakuFormat format, CancellationToken ct) => Task.CompletedTask;
        public Task MuxAsync(string ffmpeg, BiliDanmakuFormat format, IReadOnlyList<string> videos, string? audio,
            ReadOnlyMemory<byte> ass, string work, string output, Func<double?, bool, Task>? progress, CancellationToken ct) =>
            throw new NotSupportedException();
    }
}
