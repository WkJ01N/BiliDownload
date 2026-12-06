using System.Text.Json;
using System.Threading.Channels;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class DownloadLimitsTests
{
    [Fact]
    public void SettingsRoundTripAndLegacySettingsUseCompatibleDefaults()
    {
        var legacy = JsonSerializer.Deserialize<AppSettings>("""{"DownloadDirectory":"D:/Videos"}""")!;
        Assert.Equal(2, legacy.ConcurrentDownloads);
        Assert.Equal(0, legacy.TaskSpeedLimitKbPerSecond);

        var updated = legacy with { ConcurrentDownloads = 4, TaskSpeedLimitKbPerSecond = 512 };
        Assert.Equal(updated, JsonSerializer.Deserialize<AppSettings>(JsonSerializer.Serialize(updated)));
        Assert.Equal(1, AppSettings.NormalizeConcurrentDownloads(0));
        Assert.Equal(4, AppSettings.NormalizeConcurrentDownloads(12));
        Assert.Equal(0, AppSettings.NormalizeTaskSpeedLimit(-1));
    }

    [Fact]
    public void TransferSampleIsExcludedFromTaskSerialization()
    {
        var task = new DownloadTaskData(Guid.NewGuid(), Song(1), 320, "D:/Music", DownloadState.Downloading)
        {
            Transfer = new DownloadTelemetry(5400, TimeSpan.FromSeconds(32))
        };
        var saved = JsonSerializer.Serialize(task);

        Assert.DoesNotContain(nameof(DownloadTaskData.Transfer), saved);
        Assert.Equal(task with { Transfer = null }, JsonSerializer.Deserialize<DownloadTaskData>(saved));
    }

    [Fact]
    public async Task LimitsChangeRunningTransferAndControlAdmission()
    {
        var root = Directory.CreateTempSubdirectory("bili-limits-");
        var fake = new GatedNetease();
        try
        {
            using var media = new BiliClient();
            await using var queue = new DownloadQueue(media, new TaskStore(Path.Combine(root.FullName, "data")),
                Path.Combine(root.FullName, "cache"), () => "", fake);
            await queue.AddAsync(Enumerable.Range(1, 4).Select(Song), 320, Path.Combine(root.FullName, "output"));

            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            var first = await fake.Started.Reader.ReadAsync(timeout.Token);
            var second = await fake.Started.Reader.ReadAsync(timeout.Token);
            Assert.Equal(0, first.Transfer.SpeedLimitKbPerSecond);
            await AssertNoNewTransferAsync(fake.Started.Reader);

            queue.UpdateLimits(1, 64);
            Assert.Equal(64, first.Transfer.SpeedLimitKbPerSecond);
            Assert.Equal(64, second.Transfer.SpeedLimitKbPerSecond);
            first.Finish.TrySetResult();
            await AssertNoNewTransferAsync(fake.Started.Reader);

            queue.UpdateLimits(3, 0);
            Assert.Equal(0, second.Transfer.SpeedLimitKbPerSecond);
            var third = await fake.Started.Reader.ReadAsync(timeout.Token);
            var fourth = await fake.Started.Reader.ReadAsync(timeout.Token);
            Assert.Equal(0, third.Transfer.SpeedLimitKbPerSecond);
            Assert.Equal(0, fourth.Transfer.SpeedLimitKbPerSecond);
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    [Fact]
    public async Task EnqueueReportsOnlyNewTasksWhenSomeAreAlreadyQueued()
    {
        var root = Directory.CreateTempSubdirectory("bili-admission-");
        var fake = new GatedNetease();
        try
        {
            using var media = new BiliClient();
            await using var queue = new DownloadQueue(media, new TaskStore(Path.Combine(root.FullName, "data")),
                Path.Combine(root.FullName, "cache"), () => "", fake);
            var output = Path.Combine(root.FullName, "output");
            Assert.Equal(1, await queue.EnqueueAsync([Song(1), Song(1)], 320, output));
            Assert.Equal(1, await queue.EnqueueAsync([Song(1), Song(2)], 320, output));
            Assert.Equal(0, await queue.EnqueueAsync([Song(1), Song(2)], 320, output));
            Assert.Equal(2, queue.Snapshot().Count);
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            root.Delete(true);
        }
    }

    private static async Task AssertNoNewTransferAsync(ChannelReader<RunningTransfer> reader)
    {
        using var budget = new CancellationTokenSource(TimeSpan.FromMilliseconds(150));
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => reader.WaitToReadAsync(budget.Token).AsTask());
    }

    private static MediaItem Song(int id) => new($"ne:{id}", "标题", "", "", MediaKind.Video, 0, "", 0, 0, 1, "",
        Netease: new(id.ToString(), "", "", "", 120000, 320000, 0));

    private sealed record RunningTransfer(DownloadTransfer Transfer, TaskCompletionSource Finish);

    private sealed class GatedNetease : INeteaseService
    {
        public Channel<RunningTransfer> Started { get; } = Channel.CreateUnbounded<RunningTransfer>();

        public Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string directory,
            Action<double>? progress, CancellationToken ct = default) => throw new NotSupportedException();

        public async Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string directory,
            Action<double>? progress, CancellationToken ct, DownloadTransfer transfer)
        {
            var finish = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            await Started.Writer.WriteAsync(new(transfer, finish), ct);
            await finish.Task.WaitAsync(ct);
            throw new BiliException("Synthetic transfer ended.");
        }
    }
}
