using System.Diagnostics;
using System.Net;
using System.Net.Http.Headers;

namespace BiliDownload.Core;

public enum UpdateDownloadChannel
{
    Auto = 0,
    Direct = 1,
    GhProxy = 2,
    GhFast = 3,
    GhProxyNet = 4,
    CustomMirror = 5,
}

public sealed record UpdateDownloadRoute(
    string Id,
    string Label,
    string Url,
    bool IsMirror);

public sealed record UpdateDownloadProgress(
    double? Fraction,
    long ReceivedBytes,
    long? TotalBytes,
    double BytesPerSecond,
    string RouteLabel,
    string Stage);

public sealed record UpdateDownloadResult(
    string FilePath,
    long FileBytes,
    string RouteLabel,
    bool IsInstaller);

public static class AppUpdateDownloader
{
    private const long MaxUpdateBytes = 512L * 1024 * 1024;
    private const long DefaultMinPackageBytes = 512L * 1024;
    private static readonly TimeSpan ProbeTimeout = TimeSpan.FromMilliseconds(3500);
    private static readonly TimeSpan StallTimeout = TimeSpan.FromSeconds(14);
    private static readonly Uri GithubOriginUri = new("https://github.com/");

    public static readonly IReadOnlyList<(string Id, string Label, string Prefix)> BuiltInMirrors =
    [
        ("gh-proxy", "gh-proxy 镜像加速", "https://gh-proxy.com/"),
        ("ghfast", "ghfast 镜像加速", "https://ghfast.top/"),
        ("ghproxy-net", "ghproxy 镜像加速", "https://ghproxy.net/"),
    ];

    public static string ChannelLabel(UpdateDownloadChannel channel) => channel switch
    {
        UpdateDownloadChannel.Auto => "自动优选（镜像 / 代理）",
        UpdateDownloadChannel.Direct => "GitHub 官方（跟随代理设置）",
        UpdateDownloadChannel.GhProxy => "gh-proxy 镜像站",
        UpdateDownloadChannel.GhFast => "ghfast 镜像站",
        UpdateDownloadChannel.GhProxyNet => "ghproxy 镜像站",
        UpdateDownloadChannel.CustomMirror => "自定义镜像站",
        _ => "自动优选（镜像 / 代理）",
    };

    /// <summary>
    /// Resolves a direct downloadable GitHub release asset URL for Windows.
    /// Falls back to canonical setup.exe URL when check fell back to web tag redirect.
    /// </summary>
    public static (string AssetUrl, string FileName) ResolveWindowsAsset(AppReleaseInfo release)
    {
        var version = AppUpdateChecker.NormalizeVersion(release.Version);
        if (!string.IsNullOrWhiteSpace(release.DownloadUrl) &&
            AppUpdateChecker.ValidateGithubUrl(release.DownloadUrl) is { } valid &&
            (valid.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) ||
             valid.EndsWith(".zip", StringComparison.OrdinalIgnoreCase)))
        {
            var fileName = !string.IsNullOrWhiteSpace(release.AssetName)
                ? LinkParser.SafeName(release.AssetName)
                : LinkParser.SafeName(Path.GetFileName(new Uri(valid).AbsolutePath));
            if (string.IsNullOrWhiteSpace(fileName))
                fileName = $"BiliDownload-{version}-windows-x64-setup.exe";
            return (valid, fileName);
        }

        var canonicalName = $"BiliDownload-{version}-windows-x64-setup.exe";
        var tag = string.IsNullOrWhiteSpace(version) ? "latest" : $"v{version}";
        var canonicalUrl = $"https://github.com/{AppUpdateChecker.RepoOwner}/{AppUpdateChecker.RepoName}/releases/download/{tag}/{canonicalName}";
        return (canonicalUrl, canonicalName);
    }

    public static bool HasActiveProxy(NetworkSettings network)
    {
        var route = network.ResolveRoute(GithubOriginUri);
        if (route.Kind is ResolvedRouteKind.Custom or ResolvedRouteKind.PlatformOverride)
            return !string.IsNullOrWhiteSpace(route.ProxyAddress);
        if (route.Kind != ResolvedRouteKind.System)
            return false;
        try
        {
            var sys = HttpClient.DefaultProxy;
            if (sys.IsBypassed(GithubOriginUri)) return false;
            var proxyUri = sys.GetProxy(GithubOriginUri);
            return proxyUri != null && !string.Equals(proxyUri.Host, GithubOriginUri.Host, StringComparison.OrdinalIgnoreCase);
        }
        catch (Exception)
        {
            return false;
        }
    }

    public static string DescribeCurrentNetworkMode(NetworkSettings network)
    {
        var route = network.ResolveRoute(GithubOriginUri);
        return route.Kind switch
        {
            ResolvedRouteKind.Custom or ResolvedRouteKind.PlatformOverride => $"当前代理：{NetworkSettings.MaskProxyAddress(route.ProxyAddress)}",
            ResolvedRouteKind.Direct or ResolvedRouteKind.PlatformDirect or ResolvedRouteKind.DomesticDirect => "当前网络：直连（推荐自动优选镜像）",
            _ => HasActiveProxy(network) ? "当前网络：已检测到系统代理" : "当前网络：系统直连（推荐自动优选镜像）",
        };
    }

    public static string? NormalizeMirrorPrefix(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var trimmed = raw.Trim();
        if (trimmed.Any(c => char.IsWhiteSpace(c) || char.IsControl(c))) return null;
        if (!trimmed.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) return null;
        if (!Uri.TryCreate(trimmed, UriKind.Absolute, out var uri) ||
            !string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase) ||
            string.IsNullOrWhiteSpace(uri.Host))
            return null;
        return trimmed.EndsWith('/') ? trimmed : trimmed + "/";
    }

    public static IReadOnlyList<UpdateDownloadRoute> BuildRoutes(
        string assetUrl,
        UpdateDownloadChannel channel,
        string? customMirrorPrefix,
        NetworkSettings network,
        bool? proxyActiveOverride = null)
    {
        var validAsset = AppUpdateChecker.ValidateGithubUrl(assetUrl)
            ?? throw new BiliException("更新包下载地址无效或不在受信任的 GitHub 域名内。");

        var proxyActive = proxyActiveOverride ?? HasActiveProxy(network);
        var directRoute = new UpdateDownloadRoute(
            "github-direct",
            proxyActive ? "GitHub 官方（当前代理）" : "GitHub 官方直连",
            validAsset,
            IsMirror: false);

        var mirrorRoutes = BuiltInMirrors
            .Select(m => new UpdateDownloadRoute(m.Id, m.Label, m.Prefix + validAsset, IsMirror: true))
            .ToArray();

        return channel switch
        {
            UpdateDownloadChannel.Direct => [directRoute],
            UpdateDownloadChannel.GhProxy => [mirrorRoutes[0]],
            UpdateDownloadChannel.GhFast => [mirrorRoutes[1]],
            UpdateDownloadChannel.GhProxyNet => [mirrorRoutes[2]],
            UpdateDownloadChannel.CustomMirror => NormalizeMirrorPrefix(customMirrorPrefix) is { } prefix
                ? [new UpdateDownloadRoute("custom-mirror", $"自定义镜像（{new Uri(prefix).Host}）", prefix + validAsset, IsMirror: true)]
                : throw new BiliException("请输入有效的 HTTPS 自定义镜像站前缀（例如 https://gh-proxy.com/）。"),
            _ => proxyActive
                // Proxy users: prefer GitHub direct via proxy first, then CN mirrors as seamless failover.
                ? [directRoute, .. mirrorRoutes]
                // Mainland China direct users: prefer CN mirrors first, then GitHub direct as fallback.
                : [.. mirrorRoutes, directRoute],
        };
    }

    public static async Task<UpdateDownloadResult> DownloadAsync(
        AppReleaseInfo release,
        string updatesDirectory,
        UpdateDownloadChannel channel = UpdateDownloadChannel.Auto,
        string? customMirrorPrefix = null,
        Func<NetworkSettings>? network = null,
        IProgress<UpdateDownloadProgress>? progress = null,
        CancellationToken ct = default,
        HttpMessageHandler? customHandler = null,
        long minPackageBytes = DefaultMinPackageBytes)
    {
        var currentNet = network?.Invoke() ?? NetworkSettings.Default;
        var (assetUrl, fileName) = ResolveWindowsAsset(release);
        var routes = BuildRoutes(assetUrl, channel, customMirrorPrefix, currentNet);
        var ua = $"BiliDownload/{AppUpdateChecker.NormalizeVersion(release.Version)}";

        Directory.CreateDirectory(updatesDirectory);
        var finalPath = Path.Combine(updatesDirectory, fileName);
        var partPath = finalPath + ".part";
        var isInstaller = fileName.EndsWith(".exe", StringComparison.OrdinalIgnoreCase);

        var ownHandler = customHandler == null;
        var handler = customHandler ?? NetworkSettings.CreateHandler(
            network,
            useCookies: false,
            allowAutoRedirect: true,
            decompression: DecompressionMethods.None);
        using var client = new HttpClient(handler, disposeHandler: ownHandler)
        {
            Timeout = Timeout.InfiniteTimeSpan,
        };

        try
        {
            var orderedRoutes = routes;
            if (channel == UpdateDownloadChannel.Auto && routes.Count > 1 && customHandler == null)
            {
                progress?.Report(new(null, 0, release.AssetBytes, 0, "自动测速中", "正在并行探测最快线路（镜像 / 代理）…"));
                orderedRoutes = await PrioritizeFastestRouteAsync(client, routes, ua, ct).ConfigureAwait(false);
            }

            Exception? lastError = null;
            for (var i = 0; i < orderedRoutes.Count; i++)
            {
                ct.ThrowIfCancellationRequested();
                var route = orderedRoutes[i];
                var attemptStage = i == 0
                    ? $"正在连接 {route.Label}…"
                    : $"当前线路不可用，已切换至 {route.Label}…";
                progress?.Report(new(null, 0, release.AssetBytes, 0, route.Label, attemptStage));

                DeleteQuietly(partPath);
                try
                {
                    var bytes = await DownloadFromRouteAsync(
                        client, route, partPath, ua, release.AssetBytes, isInstaller, minPackageBytes, progress, ct).ConfigureAwait(false);

                    progress?.Report(new(1.0, bytes, bytes, 0, route.Label, "正在校验安装包完整性…"));
                    ValidateBinaryMagic(partPath, fileName, bytes, minPackageBytes);

                    File.Move(partPath, finalPath, overwrite: true);
                    CleanupOldUpdates(updatesDirectory, finalPath);
                    progress?.Report(new(1.0, bytes, bytes, 0, route.Label, "下载完成，校验通过"));
                    return new UpdateDownloadResult(finalPath, bytes, route.Label, isInstaller);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    DeleteQuietly(partPath);
                    throw;
                }
                catch (Exception ex)
                {
                    DeleteQuietly(partPath);
                    lastError = ex;
                }
            }

            throw new BiliException(
                lastError is BiliException bili
                    ? bili.Message
                    : "所有下载线路均失败或超时，请切换镜像站、检查系统代理或前往发布页手动下载。");
        }
        finally
        {
            DeleteQuietly(partPath);
        }
    }

    private static async Task<IReadOnlyList<UpdateDownloadRoute>> PrioritizeFastestRouteAsync(
        HttpClient client,
        IReadOnlyList<UpdateDownloadRoute> routes,
        string userAgent,
        CancellationToken ct)
    {
        using var raceCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        raceCts.CancelAfter(ProbeTimeout);
        var tasks = routes.Select(route => ProbeRouteAsync(client, route, userAgent, raceCts.Token)).ToList();

        UpdateDownloadRoute? winner = null;
        while (tasks.Count > 0)
        {
            var finished = await Task.WhenAny(tasks).ConfigureAwait(false);
            tasks.Remove(finished);
            var candidate = await finished.ConfigureAwait(false);
            if (candidate != null)
            {
                winner = candidate;
                await raceCts.CancelAsync().ConfigureAwait(false);
                break;
            }
        }
        if (winner == null) return routes;

        var reordered = new List<UpdateDownloadRoute>(routes.Count) { winner };
        foreach (var route in routes)
        {
            if (route.Id != winner.Id) reordered.Add(route);
        }
        return reordered;
    }

    private static async Task<UpdateDownloadRoute?> ProbeRouteAsync(
        HttpClient client,
        UpdateDownloadRoute route,
        string userAgent,
        CancellationToken ct)
    {
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, route.Url);
            req.Headers.UserAgent.ParseAdd(userAgent);
            req.Headers.Range = new RangeHeaderValue(0, 0);
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return null;
            var contentType = resp.Content.Headers.ContentType?.MediaType ?? "";
            if (contentType.Contains("text/html", StringComparison.OrdinalIgnoreCase)) return null;
            return route;
        }
        catch (Exception)
        {
            return null;
        }
    }

    private static async Task<long> DownloadFromRouteAsync(
        HttpClient client,
        UpdateDownloadRoute route,
        string partPath,
        string userAgent,
        long? expectedTotalBytes,
        bool isInstaller,
        long minPackageBytes,
        IProgress<UpdateDownloadProgress>? progress,
        CancellationToken ct)
    {
        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        connectCts.CancelAfter(TimeSpan.FromSeconds(12));

        using var req = new HttpRequestMessage(HttpMethod.Get, route.Url);
        req.Headers.UserAgent.ParseAdd(userAgent);
        using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, connectCts.Token).ConfigureAwait(false);
        if (!resp.IsSuccessStatusCode)
            throw new BiliException($"{route.Label} 返回 HTTP {(int)resp.StatusCode}。");

        var mediaType = resp.Content.Headers.ContentType?.MediaType ?? "";
        if (mediaType.Contains("text/html", StringComparison.OrdinalIgnoreCase))
            throw new BiliException($"{route.Label} 返回了网页而非安装包。");

        var totalBytes = resp.Content.Headers.ContentLength ?? expectedTotalBytes;
        if (totalBytes is > MaxUpdateBytes)
            throw new BiliException("更新包体积超出安全限制。");

        await using var input = await resp.Content.ReadAsStreamAsync(connectCts.Token).ConfigureAwait(false);
        await using var output = new FileStream(partPath, FileMode.Create, FileAccess.Write, FileShare.None, 65536, useAsync: true);

        var buffer = new byte[65536];
        long received = 0;
        var sw = Stopwatch.StartNew();
        long lastReportMs = 0;
        long speedWindowStartMs = 0;
        long speedWindowBytes = 0;
        double smoothedSpeed = 0;

        while (true)
        {
            using var readCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            readCts.CancelAfter(StallTimeout);
            int read;
            try
            {
                read = await input.ReadAsync(buffer.AsMemory(0, buffer.Length), readCts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                throw new BiliException($"{route.Label} 下载超时或卡顿。");
            }
            if (read == 0) break;

            // Validate magic header on the very first chunk so broken mirrors fail immediately.
            if (received == 0 && read >= 4)
            {
                if (isInstaller && !(buffer[0] == (byte)'M' && buffer[1] == (byte)'Z'))
                    throw new BiliException($"{route.Label} 返回的不是有效的 Windows 安装程序。");
                if (!isInstaller && !(buffer[0] == (byte)'P' && buffer[1] == (byte)'K'))
                    throw new BiliException($"{route.Label} 返回的不是有效的压缩包。");
            }

            received += read;
            if (received > MaxUpdateBytes)
                throw new BiliException("更新包体积超出安全限制。");

            await output.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
            speedWindowBytes += read;

            var nowMs = sw.ElapsedMilliseconds;
            if (nowMs - speedWindowStartMs >= 350)
            {
                var instant = speedWindowBytes * 1000.0 / Math.Max(1L, nowMs - speedWindowStartMs);
                smoothedSpeed = smoothedSpeed <= 0 ? instant : smoothedSpeed * 0.65 + instant * 0.35;
                speedWindowStartMs = nowMs;
                speedWindowBytes = 0;
            }
            if (nowMs - lastReportMs >= 80 || (totalBytes is > 0 && received >= totalBytes.Value))
            {
                lastReportMs = nowMs;
                double? frac = totalBytes is > 0 ? Math.Clamp((double)received / totalBytes.Value, 0.0, 1.0) : null;
                progress?.Report(new(frac, received, totalBytes, smoothedSpeed, route.Label, $"正在通过 {route.Label} 下载…"));
            }
        }

        await output.FlushAsync(ct).ConfigureAwait(false);
        if (resp.Content.Headers.ContentLength is { } exact && received != exact)
            throw new BiliException($"{route.Label} 下载不完整（已接收 {received} / {exact} 字节）。");
        if (received < minPackageBytes)
            throw new BiliException($"{route.Label} 返回的文件过小，可能已损坏。");
        return received;
    }

    internal static void ValidateBinaryMagic(string filePath, string fileName, long bytes, long minPackageBytes)
    {
        if (bytes < minPackageBytes)
            throw new BiliException("下载的更新包不完整，请重试。");
        Span<byte> header = stackalloc byte[4];
        using var fs = File.OpenRead(filePath);
        var read = fs.Read(header);
        if (read < 4) throw new BiliException("更新包文件头无效。");
        if (fileName.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
        {
            if (header[0] != (byte)'M' || header[1] != (byte)'Z')
                throw new BiliException("安装包校验失败：非有效的 Windows 可执行文件。");
        }
        else if (fileName.EndsWith(".zip", StringComparison.OrdinalIgnoreCase))
        {
            if (header[0] != (byte)'P' || header[1] != (byte)'K' || header[2] != 3 || header[3] != 4)
                throw new BiliException("压缩包校验失败：非有效的 ZIP 归档文件。");
        }
    }

    public static string BuildWindowsInstallerArguments(bool autoRelaunch = true) =>
        autoRelaunch
            ? "/SP- /SILENT /CLOSEAPPLICATIONS /SUPPRESSMSGBOXES /NORESTART /AUTORELAUNCH"
            : "/SP- /SILENT /CLOSEAPPLICATIONS /SUPPRESSMSGBOXES /NORESTART";

    private static void CleanupOldUpdates(string updatesDir, string keepPath)
    {
        try
        {
            var keepFull = Path.GetFullPath(keepPath);
            foreach (var file in Directory.EnumerateFiles(updatesDir))
            {
                if (!string.Equals(Path.GetFullPath(file), keepFull, StringComparison.OrdinalIgnoreCase))
                    DeleteQuietly(file);
            }
        }
        catch (Exception) { }
    }

    private static void DeleteQuietly(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
    }
}
