using System.Diagnostics;
using System.Net;

namespace BiliDownload.Core;

public enum NetworkProbeStatus { Reachable, Restricted, Timeout, Failed }

public sealed record NetworkProbeResult(
    string PlatformKey,
    string PlatformLabel,
    string RouteLabel,
    NetworkProbeStatus Status,
    int? HttpStatusCode,
    long LatencyMs,
    string Detail);

public static class NetworkProbe
{
    private const string ProbeUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    public static readonly IReadOnlyList<(string Key, string Label, Uri Target)> Targets =
    [
        ("bilibili", "Bilibili", new Uri("https://api.bilibili.com/x/web-interface/nav")),
        ("netease", "网易云", new Uri("https://music.163.com/")),
        ("youtube", "YouTube", new Uri("https://www.youtube.com/generate_204")),
        ("x", "X", new Uri("https://x.com/robots.txt")),
        ("instagram", "Instagram", new Uri("https://www.instagram.com/accounts/login/")),
        ("pixiv", "Pixiv", new Uri("https://www.pixiv.net/robots.txt")),
        ("osu", "osu!", new Uri("https://osu.ppy.sh/robots.txt")),
    ];

    public static async Task<IReadOnlyList<NetworkProbeResult>> ProbeAllAsync(
        NetworkSettings settings,
        CancellationToken ct = default)
    {
        var timeoutSeconds = Math.Clamp(settings.EffectiveConnectTimeoutSeconds, 5, 15);
        using var handler = NetworkSettings.CreateHandler(
            () => settings,
            useCookies: false,
            allowAutoRedirect: true,
            decompression: DecompressionMethods.All);
        using var client = new HttpClient(handler)
        {
            Timeout = TimeSpan.FromSeconds(timeoutSeconds),
        };
        var tasks = Targets.Select(t => ProbeOneAsync(client, settings, t.Key, t.Label, t.Target, timeoutSeconds, ct));
        return await Task.WhenAll(tasks).ConfigureAwait(false);
    }

    private static async Task<NetworkProbeResult> ProbeOneAsync(
        HttpClient client,
        NetworkSettings settings,
        string key,
        string label,
        Uri target,
        int timeoutSeconds,
        CancellationToken ct)
    {
        var route = settings.ResolveRoute(target);
        var sw = Stopwatch.StartNew();
        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeoutCts.CancelAfter(TimeSpan.FromSeconds(timeoutSeconds));
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, target);
            req.Headers.UserAgent.ParseAdd(ProbeUserAgent);
            req.Headers.TryAddWithoutValidation("Accept", "*/*");
            if (settings.RealIpFor(target) is { } realIp)
            {
                req.Headers.TryAddWithoutValidation("X-Real-IP", realIp);
                req.Headers.TryAddWithoutValidation("X-Forwarded-For", realIp);
            }
            using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, timeoutCts.Token).ConfigureAwait(false);
            sw.Stop();
            var code = (int)res.StatusCode;
            if (code is >= 200 and < 400)
                return new(key, label, route.Label, NetworkProbeStatus.Reachable, code, sw.ElapsedMilliseconds, $"{sw.ElapsedMilliseconds} ms");
            if (code is 401 or 403 or 429 or 451)
                return new(key, label, route.Label, NetworkProbeStatus.Restricted, code, sw.ElapsedMilliseconds, $"HTTP {code}（可能受限或需登录）");
            return new(key, label, route.Label, NetworkProbeStatus.Failed, code, sw.ElapsedMilliseconds, $"HTTP {code}");
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            sw.Stop();
            return new(key, label, route.Label, NetworkProbeStatus.Timeout, null, sw.ElapsedMilliseconds, "连接超时");
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            sw.Stop();
            var msg = ex.InnerException?.Message ?? ex.Message;
            if (msg.Length > 36) msg = msg[..36] + "...";
            return new(key, label, route.Label, NetworkProbeStatus.Failed, null, sw.ElapsedMilliseconds, string.IsNullOrWhiteSpace(msg) ? "连接失败" : msg);
        }
    }
}
