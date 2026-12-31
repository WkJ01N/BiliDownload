using System.Net;
using System.Net.Http.Headers;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public class AppUpdateDownloaderTests
{
    [Fact]
    public void ResolveWindowsAssetUsesDirectAssetOrSynthesizesInstallerUrl()
    {
        var direct = new AppReleaseInfo(
            "0.6.3", "v0.6.3", "",
            "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.6.3",
            "https://github.com/WkJ01N/BiliDownload/releases/download/v0.6.3/BiliDownload-0.6.3-windows-x64-setup.exe",
            null,
            "BiliDownload-0.6.3-windows-x64-setup.exe",
            42_000_000);
        var (url1, name1) = AppUpdateDownloader.ResolveWindowsAsset(direct);
        Assert.Equal(direct.DownloadUrl, url1);
        Assert.Equal("BiliDownload-0.6.3-windows-x64-setup.exe", name1);

        var redirectFallback = new AppReleaseInfo(
            "0.6.3", "v0.6.3", "",
            "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.6.3",
            "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.6.3",
            null);
        var (url2, name2) = AppUpdateDownloader.ResolveWindowsAsset(redirectFallback);
        Assert.Equal("https://github.com/WkJ01N/BiliDownload/releases/download/v0.6.3/BiliDownload-0.6.3-windows-x64-setup.exe", url2);
        Assert.Equal("BiliDownload-0.6.3-windows-x64-setup.exe", name2);
    }

    [Fact]
    public void BuildRoutesPrioritizesProxyDirectOrCnMirrorsSmartly()
    {
        const string asset = "https://github.com/WkJ01N/BiliDownload/releases/download/v0.6.3/BiliDownload-0.6.3-windows-x64-setup.exe";

        var withProxy = AppUpdateDownloader.BuildRoutes(asset, UpdateDownloadChannel.Auto, null, NetworkSettings.Default, proxyActiveOverride: true);
        Assert.False(withProxy[0].IsMirror);
        Assert.Equal("github-direct", withProxy[0].Id);
        Assert.True(withProxy.Count >= 4);

        var withoutProxy = AppUpdateDownloader.BuildRoutes(asset, UpdateDownloadChannel.Auto, null, NetworkSettings.Default, proxyActiveOverride: false);
        Assert.True(withoutProxy[0].IsMirror);
        Assert.Equal("github-direct", withoutProxy[^1].Id);

        var custom = AppUpdateDownloader.BuildRoutes(asset, UpdateDownloadChannel.CustomMirror, "https://mirror.example.com", NetworkSettings.Default);
        Assert.Single(custom);
        Assert.Equal("https://mirror.example.com/" + asset, custom[0].Url);

        Assert.Throws<BiliException>(() => AppUpdateDownloader.BuildRoutes(asset, UpdateDownloadChannel.CustomMirror, "http://insecure.example.com", NetworkSettings.Default));
        Assert.Throws<BiliException>(() => AppUpdateDownloader.BuildRoutes("https://evil.example.com/a.exe", UpdateDownloadChannel.Auto, null, NetworkSettings.Default));
    }

    [Fact]
    public async Task DownloadAsyncFailsOverFromBrokenHtmlMirrorToValidPeInstaller()
    {
        var tempDir = Path.Combine(Path.GetTempPath(), "bili-update-test-" + Guid.NewGuid().ToString("N"));
        try
        {
            var fakeExe = new byte[4096];
            fakeExe[0] = (byte)'M';
            fakeExe[1] = (byte)'Z';
            fakeExe[2] = 0x90;
            fakeExe[3] = 0x00;

            var requests = new List<string>();
            var handler = new StubHandler(req =>
            {
                var uri = req.RequestUri!.AbsoluteUri;
                requests.Add(uri);
                // First mirror returns an HTML error page with 200 OK
                if (requests.Count == 1)
                {
                    var html = new HttpResponseMessage(HttpStatusCode.OK)
                    {
                        Content = new StringContent("<html>blocked</html>"),
                    };
                    html.Content.Headers.ContentType = new MediaTypeHeaderValue("text/html");
                    return html;
                }
                // Second mirror returns a valid PE binary
                var bin = new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new ByteArrayContent(fakeExe),
                };
                bin.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
                bin.Content.Headers.ContentLength = fakeExe.Length;
                return bin;
            });

            var release = new AppReleaseInfo(
                "0.6.3", "v0.6.3", "notes",
                "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.6.3",
                "https://github.com/WkJ01N/BiliDownload/releases/download/v0.6.3/BiliDownload-0.6.3-windows-x64-setup.exe",
                null);

            var result = await AppUpdateDownloader.DownloadAsync(
                release,
                tempDir,
                channel: UpdateDownloadChannel.Auto,
                network: () => new NetworkSettings(Mode: ProxyMode.Disabled),
                customHandler: handler,
                minPackageBytes: 1024);

            Assert.True(result.IsInstaller);
            Assert.True(File.Exists(result.FilePath));
            Assert.Equal(fakeExe.Length, result.FileBytes);
            Assert.Equal(2, requests.Count);
            Assert.Contains("/AUTORELAUNCH", AppUpdateDownloader.BuildWindowsInstallerArguments(autoRelaunch: true));
        }
        finally
        {
            if (Directory.Exists(tempDir)) Directory.Delete(tempDir, true);
        }
    }

    private sealed class StubHandler(Func<HttpRequestMessage, HttpResponseMessage> responder) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(responder(request));
    }
}
