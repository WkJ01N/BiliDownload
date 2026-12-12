using System.Diagnostics;
using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class YoutubeBridgeTests
{
    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task VideoInspectionAndFetchPreserveYoutubeHost(bool music)
    {
        using var bili = new BiliClient();
        var requests = new List<JsonElement>();
        var router = new MediaRouter(bili, () => false, (request, _, _, _, _) =>
        {
            var json = JsonSerializer.SerializeToElement(request);
            requests.Add(json);
            return Task.FromResult(json.Str("op") == "inspect"
                ? JsonSerializer.SerializeToElement(new { variants = new[] { new { height = 720, format = "mp4" } } })
                : JsonSerializer.SerializeToElement(new { height = 720, format = "mp4", audio = false }));
        });
        var item = new MediaItem("id", "video", "", "", MediaKind.Video, 0, "", 0, 0, 1, "",
            YoutubeId: "jNQXAC9IVRw", Music: music);
        var format = Assert.Single(await router.GetVariantsAsync(item));
        await router.FetchAsync(new(Guid.NewGuid(), item, format.Quality, "work", FormatId: format.FormatId),
            "work", _ => { }, CancellationToken.None);

        Assert.Equal(["inspect", "fetch"], requests.Select(r => r.Str("op")));
        Assert.Equal("video", requests[0].Str("mode"));
        Assert.All(requests, r => Assert.Equal(music, r.GetProperty("music").GetBoolean()));
    }

    [Fact]
    public async Task ChangedXAttachmentExtensionRequiresReselection()
    {
        using var bili = new BiliClient();
        var router = new MediaRouter(bili, () => false, (_, _, _, _, _) =>
            Task.FromResult(JsonSerializer.SerializeToElement(new { extension = ".png" })));
        var item = new MediaItem("x:1:photo", "photo", "", "", MediaKind.Video, 0, "", 0, 0, 1, "",
            X: new("1", "user", "photo", "image", ".jpg"));
        var error = await Assert.ThrowsAsync<BiliException>(() =>
            router.FetchXAsync(new(Guid.NewGuid(), item, 0, "work"), "work", _ => { }, CancellationToken.None));
        Assert.Equal(BiliErrorKind.TrackChanged, error.Kind);
    }

    [Fact]
    public async Task CancellationWaitsForBridgeExit()
    {
        var windows = OperatingSystem.IsWindows();
        var start = new ProcessStartInfo(windows
            ? Path.Combine(Environment.SystemDirectory, "WindowsPowerShell", "v1.0", "powershell.exe")
            : "/bin/sh")
        {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = true,
            RedirectStandardOutput = true, RedirectStandardError = true
        };
        // Emit one progress line and stay alive until the engine terminates this process.
        string[] args = windows
            ? ["-NoProfile", "-NonInteractive", "-Command",
                "[void][Console]::ReadLine(); [Console]::WriteLine('{\"progress\":0.5}'); Start-Sleep -Seconds 30"]
            : ["-c", "read line; echo '{\"progress\":0.5}'; exec sleep 30"];
        foreach (var argument in args) start.ArgumentList.Add(argument);
        using var process = Process.Start(start)!;
        using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var reported = false;
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() =>
            YoutubeEngine.ExchangeAsync(process, "{}", YoutubeEngine.Failure, stop.Token, _ =>
            {
                reported = true;
                stop.Cancel();
            }, null));
        Assert.True(reported);
        Assert.True(process.HasExited);
    }
}
