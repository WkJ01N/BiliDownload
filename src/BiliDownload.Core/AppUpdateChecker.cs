using System.Net;
using System.Net.Http.Headers;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public sealed record AppReleaseInfo(
    string Version,
    string Title,
    string Notes,
    string ReleaseUrl,
    string DownloadUrl,
    DateTimeOffset? PublishedAt,
    string AssetName = "",
    long? AssetBytes = null);

public enum AppUpdateStatus { UpToDate, UpdateAvailable }

public sealed record AppUpdateCheckResult(
    AppUpdateStatus Status,
    string CurrentVersion,
    AppReleaseInfo Latest);

public static class AppUpdatePromptPolicy
{
    public static AppReleaseInfo? ShouldShowStartupBanner(
        AppUpdateCheckResult? result,
        string? dismissedVersion)
    {
        if (result is not { Status: AppUpdateStatus.UpdateAvailable }) return null;
        var latest = AppUpdateChecker.NormalizeVersion(result.Latest.Version);
        if (string.IsNullOrEmpty(latest)) return null;
        var dismissed = AppUpdateChecker.NormalizeVersion(dismissedVersion);
        return string.Equals(latest, dismissed, StringComparison.OrdinalIgnoreCase)
            ? null
            : result.Latest;
    }
}

public static partial class AppUpdateChecker
{
    public const string RepoOwner = "WkJ01N";
    public const string RepoName = "BiliDownload";
    public const string ReleasesPageUrl = $"https://github.com/{RepoOwner}/{RepoName}/releases";
    public const string LatestReleaseApiUrl = $"https://api.github.com/repos/{RepoOwner}/{RepoName}/releases/latest";
    public const string LatestReleaseWebUrl = $"https://github.com/{RepoOwner}/{RepoName}/releases/latest";

    public enum UpdateRouteKind { ApiJson, WebLatestRedirect }
    public sealed record UpdateRoute(string Name, string Url, UpdateRouteKind Kind);

    private static readonly TimeSpan PerRouteTimeout = TimeSpan.FromMilliseconds(5500);

    public static IReadOnlyList<UpdateRoute> Routes { get; } =
    [
        new("github-api", LatestReleaseApiUrl, UpdateRouteKind.ApiJson),
        new("gh-proxy-api", $"https://gh-proxy.com/{LatestReleaseApiUrl}", UpdateRouteKind.ApiJson),
        new("ghfast-api", $"https://ghfast.top/{LatestReleaseApiUrl}", UpdateRouteKind.ApiJson),
        new("ghproxy-net-api", $"https://ghproxy.net/{LatestReleaseApiUrl}", UpdateRouteKind.ApiJson),
        new("github-web", LatestReleaseWebUrl, UpdateRouteKind.WebLatestRedirect),
        new("gh-proxy-web", $"https://gh-proxy.com/{LatestReleaseWebUrl}", UpdateRouteKind.WebLatestRedirect),
        new("ghfast-web", $"https://ghfast.top/{LatestReleaseWebUrl}", UpdateRouteKind.WebLatestRedirect),
    ];

    [GeneratedRegex(@"/releases/tag/([^/?#""'\s<>]+)", RegexOptions.CultureInvariant)]
    private static partial Regex ReleaseTagRegex();

    public static async Task<AppUpdateCheckResult> CheckAsync(
        string currentVersion,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        using var apiHandler = NetworkSettings.CreateHandler(network, useCookies: false, allowAutoRedirect: true,
            decompression: DecompressionMethods.GZip | DecompressionMethods.Deflate);
        using var webHandler = NetworkSettings.CreateHandler(network, useCookies: false, allowAutoRedirect: false,
            decompression: DecompressionMethods.GZip | DecompressionMethods.Deflate);
        using var apiClient = new HttpClient(apiHandler) { Timeout = Timeout.InfiniteTimeSpan, MaxResponseContentBufferSize = 256 * 1024 };
        using var webClient = new HttpClient(webHandler) { Timeout = Timeout.InfiniteTimeSpan, MaxResponseContentBufferSize = 256 * 1024 };

        var ua = $"BiliDownload/{NormalizeVersion(currentVersion)}";
        var sawNotFound = false;
        var sawRateLimit = false;
        HttpStatusCode? lastHttpError = null;

        foreach (var route in Routes)
        {
            ct.ThrowIfCancellationRequested();
            using var routeCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            routeCts.CancelAfter(PerRouteTimeout);

            var client = route.Kind == UpdateRouteKind.ApiJson ? apiClient : webClient;
            using var request = new HttpRequestMessage(HttpMethod.Get, route.Url);
            request.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue(
                route.Kind == UpdateRouteKind.ApiJson ? "application/vnd.github+json" : "application/json"));
            request.Headers.UserAgent.ParseAdd(ua);

            HttpResponseMessage response;
            try
            {
                response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, routeCts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception)
            {
                continue;
            }

            using (response)
            {
                var statusInt = (int)response.StatusCode;
                if (route.Kind == UpdateRouteKind.WebLatestRedirect && statusInt is >= 300 and <= 399)
                {
                    var location = response.Headers.Location?.ToString();
                    if (TryParseReleaseRedirectLocation(location, currentVersion) is { } redirectResult)
                        return redirectResult;
                    continue;
                }
                if (response.StatusCode == HttpStatusCode.NotFound)
                {
                    sawNotFound = true;
                    continue;
                }
                if (response.StatusCode == HttpStatusCode.Forbidden || response.StatusCode == HttpStatusCode.TooManyRequests)
                {
                    sawRateLimit = true;
                    continue;
                }
                if (!response.IsSuccessStatusCode)
                {
                    lastHttpError = response.StatusCode;
                    continue;
                }

                try
                {
                    if (route.Kind == UpdateRouteKind.WebLatestRedirect &&
                        response.RequestMessage?.RequestUri?.AbsoluteUri is { } finalUri &&
                        TryParseReleaseRedirectLocation(finalUri, currentVersion) is { } finalResult)
                    {
                        return finalResult;
                    }

                    var body = await response.Content.ReadAsStringAsync(routeCts.Token).ConfigureAwait(false);
                    var trimmed = body.TrimStart();
                    if (trimmed.StartsWith('{'))
                        return ParseReleaseJson(body, currentVersion, preferWindowsInstaller: true);
                    if (route.Kind == UpdateRouteKind.WebLatestRedirect &&
                        TryParseReleaseRedirectLocation(body, currentVersion) is { } bodyResult)
                    {
                        return bodyResult;
                    }
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (Exception)
                {
                    // Fall through to next route.
                }
            }
        }

        if (sawNotFound && !sawRateLimit && lastHttpError == null)
            throw new BiliException("尚未找到已发布的版本信息。");
        if (sawRateLimit)
            throw new BiliException("所有检查更新线路均受限或超时，请稍后重试或配置代理。");
        throw new BiliException("所有检查更新线路均超时或不可用，请检查网络或代理设置后重试。");
    }

    public static AppUpdateCheckResult? TryParseReleaseRedirectLocation(string? locationOrText, string currentVersion)
    {
        if (string.IsNullOrWhiteSpace(locationOrText)) return null;
        var match = ReleaseTagRegex().Match(locationOrText);
        if (!match.Success) return null;
        var rawTag = match.Groups[1].Value.Trim();
        var latestVersion = NormalizeVersion(rawTag);
        if (string.IsNullOrEmpty(latestVersion)) return null;
        var canonicalTag = rawTag.StartsWith("v", StringComparison.OrdinalIgnoreCase) ? rawTag : $"v{latestVersion}";
        var releaseUrl = ValidateGithubUrl($"https://github.com/{RepoOwner}/{RepoName}/releases/tag/{canonicalTag}")
            ?? ReleasesPageUrl;
        var normalizedCurrent = NormalizeVersion(currentVersion);
        var status = CompareVersions(latestVersion, normalizedCurrent) > 0
            ? AppUpdateStatus.UpdateAvailable
            : AppUpdateStatus.UpToDate;
        var info = new AppReleaseInfo(latestVersion, canonicalTag, "", releaseUrl, releaseUrl, null);
        return new AppUpdateCheckResult(status, normalizedCurrent, info);
    }

    public static AppUpdateCheckResult ParseReleaseJson(string json, string currentVersion, bool preferWindowsInstaller = true)
    {
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        var tag = root.TryGetProperty("tag_name", out var tagEl) ? tagEl.GetString() : null;
        var latestVersion = NormalizeVersion(tag);
        if (string.IsNullOrEmpty(latestVersion))
            throw new BiliException("无法解析最新版本信息。");

        var title = root.TryGetProperty("name", out var nameEl) && !string.IsNullOrWhiteSpace(nameEl.GetString())
            ? nameEl.GetString()!.Trim()
            : $"v{latestVersion}";
        var notes = root.TryGetProperty("body", out var bodyEl) ? (bodyEl.GetString() ?? "").Trim() : "";
        var htmlUrl = root.TryGetProperty("html_url", out var htmlEl) ? htmlEl.GetString() : null;
        var safeReleaseUrl = ValidateGithubUrl(htmlUrl) ?? ReleasesPageUrl;

        DateTimeOffset? publishedAt = null;
        if (root.TryGetProperty("published_at", out var pubEl) && pubEl.GetString() is { Length: > 0 } pubText &&
            DateTimeOffset.TryParse(pubText, out var parsedDate))
        {
            publishedAt = parsedDate;
        }

        string? downloadUrl = null;
        string assetName = "";
        long? assetBytes = null;
        if (root.TryGetProperty("assets", out var assetsEl) && assetsEl.ValueKind == JsonValueKind.Array)
        {
            var assets = new List<(string Name, string Url, long? Size)>();
            foreach (var asset in assetsEl.EnumerateArray())
            {
                var name = asset.TryGetProperty("name", out var an) ? an.GetString() : null;
                var url = asset.TryGetProperty("browser_download_url", out var au) ? au.GetString() : null;
                long? size = asset.TryGetProperty("size", out var sz) && sz.ValueKind == JsonValueKind.Number && sz.TryGetInt64(out var s) && s > 0
                    ? s : null;
                if (!string.IsNullOrWhiteSpace(name) && ValidateGithubUrl(url) is { } validUrl)
                    assets.Add((name, validUrl, size));
            }
            if (preferWindowsInstaller)
            {
                var picked = assets.FirstOrDefault(a => a.Name.EndsWith("-windows-x64-setup.exe", StringComparison.OrdinalIgnoreCase));
                if (string.IsNullOrEmpty(picked.Url))
                    picked = assets.FirstOrDefault(a => a.Name.EndsWith(".exe", StringComparison.OrdinalIgnoreCase));
                if (string.IsNullOrEmpty(picked.Url))
                    picked = assets.FirstOrDefault(a => a.Name.EndsWith("-windows-x64-portable.zip", StringComparison.OrdinalIgnoreCase));
                if (!string.IsNullOrEmpty(picked.Url))
                {
                    downloadUrl = picked.Url;
                    assetName = picked.Name;
                    assetBytes = picked.Size;
                }
            }
        }

        var normalizedCurrent = NormalizeVersion(currentVersion);
        var status = CompareVersions(latestVersion, normalizedCurrent) > 0
            ? AppUpdateStatus.UpdateAvailable
            : AppUpdateStatus.UpToDate;
        var info = new AppReleaseInfo(latestVersion, title, notes, safeReleaseUrl, downloadUrl ?? safeReleaseUrl, publishedAt, assetName, assetBytes);
        return new AppUpdateCheckResult(status, normalizedCurrent, info);
    }

    public static string NormalizeVersion(string? raw)
    {
        var trimmed = (raw ?? "").Trim();
        if (trimmed.StartsWith("v", StringComparison.OrdinalIgnoreCase)) trimmed = trimmed[1..];
        var plus = trimmed.IndexOf('+');
        if (plus >= 0) trimmed = trimmed[..plus];
        return trimmed.Trim();
    }

    public static int CompareVersions(string left, string right)
    {
        var (leftCore, leftPre) = SplitVersion(left);
        var (rightCore, rightPre) = SplitVersion(right);
        var maxLen = Math.Max(leftCore.Length, rightCore.Length);
        for (var i = 0; i < maxLen; i++)
        {
            var a = i < leftCore.Length ? leftCore[i] : 0;
            var b = i < rightCore.Length ? rightCore[i] : 0;
            if (a != b) return a.CompareTo(b);
        }
        if (string.IsNullOrEmpty(leftPre) && string.IsNullOrEmpty(rightPre)) return 0;
        if (string.IsNullOrEmpty(leftPre)) return 1;
        if (string.IsNullOrEmpty(rightPre)) return -1;
        return string.Compare(leftPre, rightPre, StringComparison.OrdinalIgnoreCase);
    }

    private static (int[] Core, string PreRelease) SplitVersion(string raw)
    {
        var normalized = NormalizeVersion(raw);
        var dash = normalized.IndexOf('-');
        var corePart = dash >= 0 ? normalized[..dash] : normalized;
        var prePart = dash >= 0 ? normalized[(dash + 1)..] : "";
        var segments = corePart.Split('.', StringSplitOptions.RemoveEmptyEntries);
        var numbers = new int[segments.Length];
        for (var i = 0; i < segments.Length; i++)
            numbers[i] = int.TryParse(segments[i], out var value) ? Math.Max(0, value) : 0;
        return (numbers, prePart);
    }

    internal static string? ValidateGithubUrl(string? url)
    {
        if (string.IsNullOrWhiteSpace(url)) return null;
        if (!Uri.TryCreate(url.Trim(), UriKind.Absolute, out var uri)) return null;
        if (!string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase)) return null;
        var host = uri.Host;
        if (!host.Equals("github.com", StringComparison.OrdinalIgnoreCase) &&
            !host.EndsWith(".githubusercontent.com", StringComparison.OrdinalIgnoreCase))
            return null;
        return uri.AbsoluteUri;
    }
}
