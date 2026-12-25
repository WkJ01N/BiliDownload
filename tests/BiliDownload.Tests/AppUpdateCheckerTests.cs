using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public class AppUpdateCheckerTests
{
    [Fact]
    public void CompareVersionsHandlesNumericSegmentsAndPreReleases()
    {
        Assert.Equal(0, AppUpdateChecker.CompareVersions("v0.5.5", "0.5.5"));
        Assert.True(AppUpdateChecker.CompareVersions("0.5.10", "0.5.9") > 0);
        Assert.True(AppUpdateChecker.CompareVersions("0.6.0", "0.5.9") > 0);
        Assert.True(AppUpdateChecker.CompareVersions("0.5.5", "0.5.5-rc1") > 0);
        Assert.True(AppUpdateChecker.CompareVersions("0.5.4", "0.5.5") < 0);
    }

    [Fact]
    public void ParseReleaseJsonDetectsNewVersionAndPicksWindowsInstallerAsset()
    {
        const string json = """
            {
              "tag_name": "v0.5.6",
              "name": "BiliDownload 0.5.6",
              "body": "- 新增功能 A\n- 修复问题 B",
              "html_url": "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.6",
              "published_at": "2026-12-25T10:00:00Z",
              "assets": [
                {
                  "name": "BiliDownload-0.5.6-windows-x64-portable.zip",
                  "browser_download_url": "https://github.com/WkJ01N/BiliDownload/releases/download/v0.5.6/BiliDownload-0.5.6-windows-x64-portable.zip"
                },
                {
                  "name": "BiliDownload-0.5.6-windows-x64-setup.exe",
                  "browser_download_url": "https://github.com/WkJ01N/BiliDownload/releases/download/v0.5.6/BiliDownload-0.5.6-windows-x64-setup.exe"
                }
              ]
            }
            """;

        var result = AppUpdateChecker.ParseReleaseJson(json, "0.5.5");
        Assert.Equal(AppUpdateStatus.UpdateAvailable, result.Status);
        Assert.Equal("0.5.6", result.Latest.Version);
        Assert.Equal("BiliDownload 0.5.6", result.Latest.Title);
        Assert.EndsWith("windows-x64-setup.exe", result.Latest.DownloadUrl);

        var upToDate = AppUpdateChecker.ParseReleaseJson(json, "0.5.6");
        Assert.Equal(AppUpdateStatus.UpToDate, upToDate.Status);
    }

    [Fact]
    public void ValidateGithubUrlRejectsUntrustedHosts()
    {
        Assert.Null(AppUpdateChecker.ValidateGithubUrl("http://github.com/WkJ01N/BiliDownload"));
        Assert.Null(AppUpdateChecker.ValidateGithubUrl("https://evil.example.com/setup.exe"));
        Assert.NotNull(AppUpdateChecker.ValidateGithubUrl("https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.5"));
    }

    [Fact]
    public void RedirectFallbackCnProxyRoutesAndStartupPromptPolicy()
    {
        Assert.Contains(AppUpdateChecker.Routes, r => r.Url.Contains("gh-proxy.com", StringComparison.OrdinalIgnoreCase));
        Assert.Contains(AppUpdateChecker.Routes, r => r.Kind == AppUpdateChecker.UpdateRouteKind.WebLatestRedirect);

        var parsed = AppUpdateChecker.TryParseReleaseRedirectLocation(
            "https://gh-proxy.com/https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.6",
            "0.5.5");
        Assert.NotNull(parsed);
        Assert.Equal(AppUpdateStatus.UpdateAvailable, parsed!.Status);
        Assert.Equal("0.5.6", parsed.Latest.Version);
        Assert.Equal("https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.6", parsed.Latest.ReleaseUrl);
        Assert.Equal("https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.6", parsed.Latest.DownloadUrl);

        Assert.Equal(parsed.Latest, AppUpdatePromptPolicy.ShouldShowStartupBanner(parsed, null));
        Assert.Null(AppUpdatePromptPolicy.ShouldShowStartupBanner(parsed, "0.5.6"));
        Assert.Null(AppUpdatePromptPolicy.ShouldShowStartupBanner(parsed, "v0.5.6"));
        Assert.Equal(parsed.Latest, AppUpdatePromptPolicy.ShouldShowStartupBanner(parsed, "0.5.5"));
    }
}
