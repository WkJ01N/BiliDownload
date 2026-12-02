using System.Globalization;

namespace BiliDownload.Core;

public sealed record DownloadTelemetry(double BytesPerSecond, TimeSpan? Remaining)
{
    public static string? Format(DownloadTelemetry? telemetry)
    {
        if (telemetry == null || !double.IsFinite(telemetry.BytesPerSecond)) return null;
        var value = Math.Max(0, telemetry.BytesPerSecond);
        string[] units = ["B/s", "KB/s", "MB/s", "GB/s"];
        var unit = 0;
        while (value >= 1024 && unit < units.Length - 1)
        {
            value /= 1024;
            unit++;
        }

        var speed = value.ToString(unit == 0 ? "F0" : "F1", CultureInfo.InvariantCulture) + " " + units[unit];
        if (telemetry.BytesPerSecond <= 0 || telemetry.Remaining is not { } remaining || remaining <= TimeSpan.Zero)
            return speed;

        var seconds = (long)Math.Ceiling(remaining.TotalSeconds);
        var time = seconds switch
        {
            >= 3600 => FormattableString.Invariant($"{seconds / 3600}h {seconds / 60 % 60}m"),
            >= 60 => FormattableString.Invariant($"{seconds / 60}m {seconds % 60}s"),
            _ => FormattableString.Invariant($"{seconds}s")
        };
        return speed + " · 剩余 " + time;
    }
}

/// <summary>One download's rolling throughput and optional byte pacing.</summary>
public sealed class DownloadTransfer
{
    private static readonly TimeSpan SampleInterval = TimeSpan.FromMilliseconds(250);
    private static readonly TimeSpan Window = TimeSpan.FromSeconds(5);
    private readonly Func<int> limitKbPerSecond;
    private readonly Action<DownloadTelemetry> report;
    private readonly TimeProvider clock;
    private readonly object meterLock = new();
    private readonly Queue<(long Time, long Bytes)> samples = new();
    private long totalBytes, lastSample;
    private long? remainingBytes;
    private int bucketLimit;
    private long bucketTime;
    private double tokens;

    public DownloadTransfer(Func<int> limitKbPerSecond, Action<DownloadTelemetry> report, TimeProvider? clock = null)
    {
        this.limitKbPerSecond = limitKbPerSecond;
        this.report = report;
        this.clock = clock ?? TimeProvider.System;
    }

    public int SpeedLimitKbPerSecond => Math.Max(0, limitKbPerSecond());

    public async ValueTask ReadAsync(int bytesRead, long? remainingBytes, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        SetRemainingBytes(remainingBytes);
        await ConsumeAsync(bytesRead, ct).ConfigureAwait(false);
        Report(bytesRead, remainingBytes);
    }

    public void Report(long bytesRead, long? remainingBytes)
    {
        if (bytesRead < 0) return;
        Sample(bytesRead, remainingBytes, fromTransfer: true);
    }

    public void SetRemainingBytes(long? remainingBytes) => Report(0, remainingBytes);

    public async Task RunTickerAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(500), clock);
        while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            Sample(0, null, fromTransfer: false);
    }

    private void Sample(long bytes, long? remaining, bool fromTransfer)
    {
        DownloadTelemetry? reading = null;
        lock (meterLock)
        {
            var now = clock.GetTimestamp();
            if (fromTransfer)
            {
                if (samples.Count == 0)
                {
                    lastSample = now;
                    samples.Enqueue((now, totalBytes));
                }
                totalBytes += bytes;
                remainingBytes = remaining;
            }
            if (samples.Count == 0 || clock.GetElapsedTime(lastSample, now) < SampleInterval) return;

            samples.Enqueue((now, totalBytes));
            while (samples.Count > 2 && clock.GetElapsedTime(samples.Peek().Time, now) > Window)
                samples.Dequeue();
            var first = samples.Peek();
            var speed = (totalBytes - first.Bytes) / clock.GetElapsedTime(first.Time, now).TotalSeconds;
            var seconds = speed > 0 && remainingBytes is > 0 ? remainingBytes.Value / speed : 0;
            TimeSpan? eta = seconds > 0 && seconds < TimeSpan.MaxValue.TotalSeconds ? TimeSpan.FromSeconds(seconds) : null;
            reading = new DownloadTelemetry(speed, eta);
            lastSample = now;
        }
        report(reading);
    }

    // A quarter second of tokens allows small bursts. Recheck the setting while a chunk is waiting.
    private async ValueTask ConsumeAsync(int bytes, CancellationToken ct)
    {
        double pending = bytes;
        while (pending > 0)
        {
            ct.ThrowIfCancellationRequested();
            var limit = SpeedLimitKbPerSecond;
            var now = clock.GetTimestamp();
            var rate = limit * 1024.0;
            if (limit != bucketLimit)
            {
                bucketLimit = limit;
                bucketTime = now;
                tokens = 0;
            }
            if (limit == 0) return;

            tokens = Math.Min(rate / 4, tokens + clock.GetElapsedTime(bucketTime, now).TotalSeconds * rate);
            bucketTime = now;
            var allowed = Math.Min(pending, tokens);
            pending -= allowed;
            tokens -= allowed;
            if (pending > 0)
                await Task.Delay(TimeSpan.FromMilliseconds(Math.Clamp(pending / rate * 1000, 1, 100)), clock, ct)
                    .ConfigureAwait(false);
        }
    }
}
