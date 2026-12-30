using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class DownloadProgressTests
{
    [Fact]
    public void CompositeDashProgressDoesNotJumpToHalfWhenAudioFinishesFirst()
    {
        // Video (part 0) hasn't returned Content-Length yet; audio (part 1, 5 MB) already finished.
        long[] received = [0, 5_000_000];
        long[] total = [0, 5_000_000];
        double[] fraction = [0, 1.0];

        var withEstimate = DownloadProgressMath.ComputeComposite(
            received, total, fraction, videoPartCount: 1, estimatedTotalBytes: 105_000_000);
        Assert.InRange(withEstimate, 0.04, 0.06);

        var withoutEstimate = DownloadProgressMath.ComputeComposite(
            received, total, fraction, videoPartCount: 1, estimatedTotalBytes: null);
        Assert.InRange(withoutEstimate, 0.07, 0.10);

        // Neither part knows total bytes yet and zero bytes reported, audio fraction = 1.
        var fractionOnly = DownloadProgressMath.ComputeComposite(
            [0, 0], [0, 0], [0, 1.0], videoPartCount: 1, estimatedTotalBytes: null);
        Assert.Equal(DownloadProgressMath.DefaultAudioWeight, fractionOnly, precision: 3);
    }

    [Fact]
    public void CompositeDashProgressUsesExactByteRatioAndStaysMonotonic()
    {
        // Step 1: video probing, audio done, estimate slightly underestimated (50 MB instead of real 100 MB).
        var p1 = DownloadProgressMath.ComputeComposite(
            [0, 5_000_000], [0, 5_000_000], [0, 1.0],
            videoPartCount: 1, estimatedTotalBytes: 50_000_000, previousProgress: 0);
        Assert.Equal(0.10, p1, precision: 3);

        // Step 2: real video total (100 MB) arrives with 0 bytes downloaded -> exact ratio is 5/105 (4.76%),
        // but monotonicity keeps progress at 10% instead of jumping backwards.
        var p2 = DownloadProgressMath.ComputeComposite(
            [0, 5_000_000], [100_000_000, 5_000_000], [0, 1.0],
            videoPartCount: 1, estimatedTotalBytes: 50_000_000, previousProgress: p1);
        Assert.Equal(p1, p2, precision: 5);

        // Step 3: video downloads 50 MB -> exact ratio is 55/105 (52.38%).
        var p3 = DownloadProgressMath.ComputeComposite(
            [50_000_000, 5_000_000], [100_000_000, 5_000_000], [0.5, 1.0],
            videoPartCount: 1, estimatedTotalBytes: 50_000_000, previousProgress: p2);
        Assert.Equal(55d / 105d, p3, precision: 4);

        // Step 4: both complete -> 1.0.
        var p4 = DownloadProgressMath.ComputeComposite(
            [100_000_000, 5_000_000], [100_000_000, 5_000_000], [1.0, 1.0],
            videoPartCount: 1, estimatedTotalBytes: 50_000_000, previousProgress: p3);
        Assert.Equal(1.0, p4, precision: 5);
    }

    [Fact]
    public async Task FfmpegProgressTrackerParsesDurationOutTimeAndProgressEnd()
    {
        var values = new List<double>();
        var tracker = new FfmpegProgressTracker(v =>
        {
            values.Add(v);
            return Task.CompletedTask;
        });

        tracker.ReadDiagnostic("  Duration: 00:02:00.00, start: 0.000000, bitrate: 1500 kb/s");
        await tracker.ReportAsync("out_time_us=N/A");
        await tracker.ReportAsync("out_time_us=30000000"); // 25%
        await tracker.ReportAsync("out_time_us=20000000"); // backwards, ignored
        await tracker.ReportAsync("out_time=00:01:00.000000"); // 50%
        await tracker.ReportAsync("progress=end"); // 100%
        await tracker.ReportAsync("progress=end"); // duplicate, ignored

        Assert.Equal([0.25, 0.5, 1.0], values);
    }

    [Fact]
    public void FfmpegClockParserSupportsStreamsLongerThan24Hours()
    {
        Assert.True(FfmpegProgressTracker.TryParseClockSeconds("25:30:10.50", out var secs));
        Assert.Equal(25 * 3600 + 30 * 60 + 10.5, secs, precision: 3);
        Assert.False(FfmpegProgressTracker.TryParseClockSeconds("N/A", out _));
    }
}
