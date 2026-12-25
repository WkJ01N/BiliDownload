using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class SegmentedDownloaderTests
{
    [Fact]
    public void SegmentCoordinator_UniformSplit_CoversWholeFileAndWorkSteals()
    {
        const long total = 10L * 1024 * 1024;
        var coord = SegmentCoordinator.CreateUniform(total, 2);
        Assert.Equal(0L, coord.CompletedBytes());
        Assert.False(coord.IsAllCompleted());

        var s1 = coord.ClaimOrSteal();
        var s2 = coord.ClaimOrSteal();
        Assert.NotNull(s1);
        Assert.NotNull(s2);
        Assert.Equal(0L, s1!.Start);
        Assert.Equal(total - 1, s2!.End);
        Assert.Equal(s1.End + 1, s2.Start);

        // Both segments active with 5 MiB remaining each -> a 3rd claim steals half of one segment.
        var s3 = coord.ClaimOrSteal();
        Assert.NotNull(s3);
        Assert.True(s3!.Remaining >= 2L * 1024 * 1024);

        // Complete all claimed segments and verify exact total byte coverage.
        foreach (var seg in new[] { s1, s2, s3 })
        {
            while (true)
            {
                var (cur, end) = coord.SnapshotBounds(seg);
                if (cur > end) break;
                var chunk = (int)Math.Min(512 * 1024, end - cur + 1);
                coord.Advance(seg, chunk);
            }
            coord.Release(seg);
        }

        Assert.Equal(total, coord.CompletedBytes());
        Assert.True(coord.IsAllCompleted());
        Assert.Null(coord.ClaimOrSteal());
    }

    [Fact]
    public void SegmentCoordinator_DoesNotStealBelowThreshold()
    {
        const long total = 3L * 1024 * 1024;
        var coord = SegmentCoordinator.CreateUniform(total, 2);
        var s1 = coord.ClaimOrSteal();
        var s2 = coord.ClaimOrSteal();
        Assert.NotNull(s1);
        Assert.NotNull(s2);
        // Each segment is 1.5 MiB < 2 MiB steal threshold.
        Assert.Null(coord.ClaimOrSteal());
    }

    [Fact]
    public void SlowStallDetector_TripsOnlyAfterSustainedSlowWithoutSpeedLimit()
    {
        long now = 1_000L;
        var detector = new SlowStallDetector(() => now, minBytesPerSecond: 150 * 1024, windowMs: 10_000);

        // Speed limit active -> never trips
        now += 15_000;
        Assert.False(detector.RecordAndCheckStalled(10 * 1024, hasSpeedLimit: true, hasAlternativeMirror: true));

        // No alternative mirror -> never trips
        now += 15_000;
        Assert.False(detector.RecordAndCheckStalled(10 * 1024, hasSpeedLimit: false, hasAlternativeMirror: false));

        // Fast throughput -> window resets without tripping
        now += 10_000;
        Assert.False(detector.RecordAndCheckStalled(5 * 1024 * 1024, hasSpeedLimit: false, hasAlternativeMirror: true));

        // Sustained slow (< 150 KB/s for 10s) -> trips
        now += 10_500;
        Assert.True(detector.RecordAndCheckStalled(100 * 1024, hasSpeedLimit: false, hasAlternativeMirror: true));
    }

    [Fact]
    public void BiliMediaCdn_SlowHostDemotedBehindHealthyMirror()
    {
        BiliMediaCdn.ClearSlowHosts();
        var slow = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/a.m4s";
        var healthy = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/a.m4s";
        try
        {
            BiliMediaCdn.ReportSlowHost(new Uri(slow));
            Assert.True(BiliMediaCdn.IsSlowHost("upos-sz-mirrorcos.bilivideo.com"));
            Assert.False(BiliMediaCdn.IsSlowHost("upos-sz-mirrorali.bilivideo.com"));

            var ordered = BiliMediaCdn.Prioritize(slow, [healthy]);
            Assert.Equal("upos-sz-mirrorali.bilivideo.com", ordered[0].Host);
            Assert.True(ordered.ToList().FindIndex(u => u.Host == "upos-sz-mirrorcos.bilivideo.com") > 0);
        }
        finally
        {
            BiliMediaCdn.ClearSlowHosts();
        }
    }

    [Fact]
    public void QueueFilterAndRecycleBin_SortByFileSizeDescAndAsc()
    {
        var itemA = new MediaItem("v1", "小文件", "", "", MediaKind.Video, 1, "BV1", 1, 0, 1, "");
        var itemB = new MediaItem("v2", "大文件", "", "", MediaKind.Video, 1, "BV2", 2, 0, 1, "");
        var itemC = new MediaItem("v3", "未知大小", "", "", MediaKind.Video, 1, "BV3", 3, 0, 1, "");
        var t1 = new DownloadTaskData(Guid.NewGuid(), itemA, 80, "", DownloadState.Completed, 100, "", FilePath: "a.mp4", FileSizeBytes: 5_000_000);
        var t2 = new DownloadTaskData(Guid.NewGuid(), itemB, 80, "", DownloadState.Completed, 100, "", FilePath: "b.mp4", FileSizeBytes: 50_000_000);
        var t3 = new DownloadTaskData(Guid.NewGuid(), itemC, 80, "", DownloadState.Completed, 100, "", FilePath: "c.mp4", FileSizeBytes: null);

        var desc = QueueFilter.Apply([t1, t2, t3], new QueueFilterCriteria { SortOrder = QueueSortOrder.SizeDesc });
        Assert.Equal(["v2", "v1", "v3"], desc.Select(t => t.Item.Id));

        var asc = QueueFilter.Apply([t1, t2, t3], new QueueFilterCriteria { SortOrder = QueueSortOrder.SizeAsc });
        Assert.Equal(["v1", "v2", "v3"], asc.Select(t => t.Item.Id));

        var recycled = new[]
        {
            new RecycledTaskData(t1, DateTimeOffset.UtcNow),
            new RecycledTaskData(t2, DateTimeOffset.UtcNow),
            new RecycledTaskData(t3, DateTimeOffset.UtcNow),
        };
        var binDesc = RecycleBinPolicy.ApplyFilter(recycled, new RecycleBinFilterCriteria { SortOrder = RecycleBinSortOrder.SizeDesc });
        Assert.Equal(["v2", "v1", "v3"], binDesc.Select(r => r.Task.Item.Id));

        var binAsc = RecycleBinPolicy.ApplyFilter(recycled, new RecycleBinFilterCriteria { SortOrder = RecycleBinSortOrder.SizeAsc });
        Assert.Equal(["v1", "v2", "v3"], binAsc.Select(r => r.Task.Item.Id));
    }
}
