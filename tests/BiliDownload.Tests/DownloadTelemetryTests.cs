using System.Diagnostics;
using System.Globalization;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class DownloadTelemetryTests
{
    [Theory]
    [InlineData(4.2 * 1024 * 1024, 11.25, "4.2 MB/s · 剩余 12s")]
    [InlineData(1024.0, null, "1.0 KB/s")]
    [InlineData(512.0, 60.01, "512 B/s · 剩余 1m 1s")]
    [InlineData(1024.0, 3600.05, "1.0 KB/s · 剩余 1h 0m")]
    [InlineData(0.0, 12.0, "0 B/s")]
    public void FormatsSpeedAndEtaIndependentlyOfLocale(double speed, double? seconds, string expected)
    {
        var culture = CultureInfo.CurrentCulture;
        try
        {
            CultureInfo.CurrentCulture = CultureInfo.GetCultureInfo("fr-FR");
            var telemetry = new DownloadTelemetry(speed, seconds is { } value ? TimeSpan.FromSeconds(value) : null);
            Assert.Equal(expected, DownloadTelemetry.Format(telemetry));
        }
        finally
        {
            CultureInfo.CurrentCulture = culture;
        }
    }

    [Fact]
    public void HidesUnavailableSpeed()
    {
        Assert.Null(DownloadTelemetry.Format(null));
        Assert.Null(DownloadTelemetry.Format(new DownloadTelemetry(double.NaN, null)));
    }

    [Fact]
    public void RollingWindowDropsOldBytesAndClearsEtaWhenTransferStalls()
    {
        var clock = new ManualClock();
        var readings = new List<DownloadTelemetry>();
        var transfer = new DownloadTransfer(() => 0, readings.Add, clock);

        transfer.Report(0, remainingBytes: 3072);
        Assert.Empty(readings);

        clock.AdvanceSeconds(1);
        transfer.Report(1024, remainingBytes: 2048);
        var first = Assert.Single(readings);
        Assert.Equal(1024, first.BytesPerSecond);
        Assert.Equal(TimeSpan.FromSeconds(2), first.Remaining);

        clock.AdvanceSeconds(1);
        transfer.Report(1024, remainingBytes: 1024);
        clock.AdvanceSeconds(2);
        transfer.Report(0, remainingBytes: 1024);
        Assert.Equal(512, readings[^1].BytesPerSecond);

        clock.AdvanceSeconds(2);
        transfer.Report(0, remainingBytes: 1024);
        Assert.Equal(204.8, readings[^1].BytesPerSecond, precision: 6);
        Assert.Equal(TimeSpan.FromSeconds(5), readings[^1].Remaining);

        clock.AdvanceSeconds(1);
        transfer.Report(0, remainingBytes: 1024);
        Assert.Equal(0, readings[^1].BytesPerSecond);
        Assert.Null(readings[^1].Remaining);
    }

    [Fact]
    public async Task LimitsTheCombinedBytesAcrossReads()
    {
        const int block = 256;
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var transfer = new DownloadTransfer(() => 4, _ => { });
        var elapsed = Stopwatch.StartNew();

        await transfer.ReadAsync(block, remainingBytes: block * 2, deadline.Token);
        await transfer.ReadAsync(block, remainingBytes: block, deadline.Token);
        await transfer.ReadAsync(block, remainingBytes: 0, deadline.Token);

        Assert.True(elapsed.Elapsed >= TimeSpan.FromMilliseconds(150), $"Elapsed: {elapsed.Elapsed}");
    }

    [Fact]
    public async Task DisablingLimitReleasesTheCurrentWait()
    {
        var limit = 1;
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(3));
        var transfer = new DownloadTransfer(() => Volatile.Read(ref limit), _ => { });
        var read = transfer.ReadAsync(8 * 1024, remainingBytes: null, deadline.Token).AsTask();
        Assert.False(read.IsCompleted);

        Volatile.Write(ref limit, 0);

        await read;
    }

    [Fact]
    public async Task CancellationInterruptsTheCurrentWait()
    {
        using var cancellation = new CancellationTokenSource();
        var transfer = new DownloadTransfer(() => 1, _ => { });
        var read = transfer.ReadAsync(8 * 1024, remainingBytes: null, cancellation.Token).AsTask();
        Assert.False(read.IsCompleted);

        await cancellation.CancelAsync();

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => read);
    }

    private sealed class ManualClock : TimeProvider
    {
        private long timestamp;
        public override long TimestampFrequency => TimeSpan.TicksPerSecond;
        public override long GetTimestamp() => timestamp;
        public void AdvanceSeconds(int seconds) => timestamp += TimeSpan.FromSeconds(seconds).Ticks;
    }
}
