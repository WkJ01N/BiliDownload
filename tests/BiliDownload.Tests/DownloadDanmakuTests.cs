using System.Collections.Concurrent;
using System.Net;
using System.Text;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class DownloadDanmakuTests
{
    private static readonly MediaItem Video = new("video:99", "视频", "分P", "", MediaKind.Video, 22,
        "BV1MU411S7iJ", 99, 0, 2, "https://www.bilibili.com/video/BV1MU411S7iJ?p=2");
    private static readonly byte[] VideoBytes = [7, 8, 9];
    private static readonly byte[] Ass = Encoding.UTF8.GetBytes("[Script Info]\n[Events]\nDialogue: 弹幕\n");
    private const string CustomStem = "成片.第二版";
    private const string Srt = "1\n00:00:00,000 --> 00:00:02,000\n视频字幕\n";

    [Theory]
    [InlineData(BiliDanmakuFormat.EmbedMkv, true, false, ".mkv")]
    [InlineData(BiliDanmakuFormat.EmbedMkv, false, false, ".mp4")]
    [InlineData(BiliDanmakuFormat.EmbedMkv, false, true, ".mp4")]
    [InlineData(BiliDanmakuFormat.BurnMp4, true, false, ".mp4")]
    public async Task PublishesActualContainerWithoutAnExtraAssFile(BiliDanmakuFormat format,
        bool hasAss, bool lookupFailed, string extension)
    {
        var root = Directory.CreateTempSubdirectory("bili-danmaku-");
        try
        {
            var store = new TaskStore(Path.Combine(root.FullName, "data"));
            var media = new TestMedia(hasAss ? Ass : [], lookupFailed);
            var muxer = new RecordingMuxer();
            var stages = new ConcurrentQueue<(double Progress, string Message)>();
            await using var queue = CreateQueue(root, store, media, format, muxer);
            queue.Changed += () =>
            {
                if (queue.Snapshot().SingleOrDefault() is { State: DownloadState.Merging } item)
                    stages.Enqueue((item.Progress, item.Message));
            };
            var completed = await WaitForResultAsync(queue, () => queue.AddAsync([Video], 80, root.FullName,
                new Dictionary<string, string> { [Video.Id] = CustomStem + ".mp4" }));

            Assert.Equal(DownloadState.Completed, completed.State);
            Assert.Equal(CustomStem + extension, completed.FinalFileName);
            Assert.Equal(Path.Combine(root.FullName, CustomStem + extension), completed.FilePath);
            Assert.Equal(completed.FilePath, Assert.Single(store.Load()).FilePath);
            Assert.Equal(VideoBytes, await File.ReadAllBytesAsync(completed.FilePath!));
            Assert.Equal(Srt, await File.ReadAllTextAsync(Path.ChangeExtension(completed.FilePath!, ".srt")));
            Assert.Empty(Directory.EnumerateFiles(root.FullName, "*.ass"));
            Assert.Equal([BiliDanmakuFormat.Ass], media.DanmakuRequests);
            Assert.Equal(hasAss ? format : (BiliDanmakuFormat?)null, muxer.Format);
            if (hasAss) Assert.Equal(Ass, muxer.Danmaku);
            if (format == BiliDanmakuFormat.BurnMp4)
            {
                Assert.Contains((94.5, "正在烧录弹幕（硬件加速）…"), stages);
                Assert.Contains((94.5, "正在烧录弹幕…"), stages);
                Assert.Contains((99, "正在烧录弹幕…"), stages);
            }
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    [Fact]
    public async Task MissingFfmpegForDownloadedAssUsesComponentRecovery()
    {
        var root = Directory.CreateTempSubdirectory("bili-danmaku-component-");
        try
        {
            var store = new TaskStore(Path.Combine(root.FullName, "data"));
            await using var queue = CreateQueue(root, store, new TestMedia(Ass), BiliDanmakuFormat.EmbedMkv, new DanmakuMuxer());
            var failed = await WaitForResultAsync(queue, () => queue.AddAsync([Video], 80, root.FullName));

            Assert.Equal(DownloadState.Failed, failed.State);
            Assert.Equal(BiliErrorKind.AudioComponent, failed.FailureKind);
            Assert.Equal("内嵌或烧录弹幕需要完整版 FFmpeg，请在设置的组件管理中安装后重试。", failed.Message);
            Assert.Equal(failed, Assert.Single(store.Load()));
            Assert.Empty(Directory.EnumerateFiles(root.FullName));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    [Fact]
    public async Task RedownloadingAnMkvWithoutAssUsesMp4AndKeepsDottedName()
    {
        var root = Directory.CreateTempSubdirectory("bili-danmaku-redownload-");
        try
        {
            var store = new TaskStore(Path.Combine(root.FullName, "data"));
            var oldName = CustomStem + ".mkv";
            var oldPath = Path.Combine(root.FullName, oldName);
            await File.WriteAllBytesAsync(oldPath, VideoBytes);
            var previous = new DownloadTaskData(Guid.NewGuid(), Video, 80, root.FullName,
                State: DownloadState.Completed, FilePath: oldPath, FinalFileName: oldName);
            await store.SaveAsync(previous);
            await using var queue = CreateQueue(root, store, new TestMedia(null), BiliDanmakuFormat.EmbedMkv, new RecordingMuxer());
            var completed = await WaitForResultAsync(queue, async () => Assert.True(await queue.RedownloadCompletedAsync(previous.Id)));

            Assert.Equal(DownloadState.Completed, completed.State);
            Assert.Equal(previous.Id, completed.Id);
            Assert.Equal(CustomStem + ".mp4", completed.FinalFileName);
            Assert.True(File.Exists(oldPath));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    private static DownloadQueue CreateQueue(DirectoryInfo root, TaskStore store, TestMedia media,
        BiliDanmakuFormat format, IDanmakuMuxer muxer) =>
        new(media, store, Path.Combine(root.FullName, "cache"), () => Path.Combine(root.FullName, "missing-ffmpeg.exe"),
            null, () => new(root.FullName, DownloadVideoSubtitles: true, BiliDanmaku: format), muxer,
            new MediaDownloader(new TestHttpHandler()),
            (_, videos, _, output, _) =>
            {
                File.Copy(Assert.Single(videos), output, true);
                return Task.CompletedTask;
            });

    private static async Task<DownloadTaskData> WaitForResultAsync(DownloadQueue queue, Func<Task> start)
    {
        var completion = new TaskCompletionSource<DownloadTaskData>(TaskCreationOptions.RunContinuationsAsynchronously);
        void Changed()
        {
            if (queue.Snapshot().SingleOrDefault() is { State: DownloadState.Completed or DownloadState.Failed } task)
                completion.TrySetResult(task);
        }
        queue.Changed += Changed;
        try
        {
            await start();
            return await completion.Task.WaitAsync(TimeSpan.FromSeconds(10));
        }
        finally { queue.Changed -= Changed; }
    }

    private sealed class TestMedia(byte[]? danmaku, bool fail = false) : IMediaService
    {
        public List<BiliDanmakuFormat> DanmakuRequests { get; } = [];

        public Task<IReadOnlyList<MediaCatalog>> ResolveAsync(string input, CancellationToken ct = default) => throw new NotSupportedException();
        public Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct = default) => throw new NotSupportedException();
        public Task<DownloadPlan> GetPlanAsync(MediaItem item, int quality, CancellationToken ct = default) =>
            Task.FromResult(new DownloadPlan(new(quality, "1080p", 1080, "avc1"), [new("video", "https://media.example/video", [])], null));
        public Task<string?> GetSubtitlesAsync(MediaItem item, CancellationToken ct = default) => Task.FromResult<string?>(Srt);
        public Task<byte[]?> GetDanmakuAsync(MediaItem item, BiliDanmakuFormat format, CancellationToken ct = default)
        {
            DanmakuRequests.Add(format);
            return fail ? Task.FromException<byte[]?>(new HttpRequestException("Fixture HTTP failure")) : Task.FromResult(danmaku);
        }
    }

    private sealed class TestHttpHandler : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(VideoBytes) });
    }

    private sealed class RecordingMuxer : IDanmakuMuxer
    {
        public BiliDanmakuFormat? Format { get; private set; }
        public byte[]? Danmaku { get; private set; }

        public async Task MuxAsync(string ffmpeg, BiliDanmakuFormat format, IReadOnlyList<string> videos, string? audio,
            ReadOnlyMemory<byte> ass, string work, string output, Func<double?, bool, Task>? progress, CancellationToken ct)
        {
            Format = format;
            Danmaku = ass.ToArray();
            if (progress != null)
            {
                await progress(0.5, true);
                await progress(null, false);
                await progress(1, false);
            }
            File.Copy(Assert.Single(videos), output, true);
        }
    }
}
