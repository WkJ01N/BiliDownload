using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class StartupManagerTests
{
    [Fact]
    public void AppSettingsAutoStartDefaultsAndBackwardsCompatDeserialize()
    {
        var legacyJson = """{"DownloadDirectory":"D:\\Videos","Theme":"Dark"}""";
        var loaded = JsonSerializer.Deserialize<AppSettings>(legacyJson);

        Assert.NotNull(loaded);
        Assert.False(loaded.AutoStartOnBoot);
        Assert.True(loaded.StartMinimizedOnBoot);
    }

    [Fact]
    public void StartupLaunchDetectsAutoStartFlagCaseInsensitively()
    {
        Assert.True(StartupLaunch.HasAutoStartArgument(["BiliDownload.exe", "--autostart"]));
        Assert.True(StartupLaunch.HasAutoStartArgument(["BiliDownload.exe", "--AUTOSTART"]));
        Assert.False(StartupLaunch.HasAutoStartArgument(["BiliDownload.exe", "--smoke-test"]));
        Assert.False(StartupLaunch.HasAutoStartArgument([]));
    }

    [Fact]
    public void StartupLaunchPrefersParentNativeLauncherWhenPresent()
    {
        var inner = Path.Combine("D:", "Program Files", "BiliDownload", "app", "BiliDownload.exe");
        var expectedOuter = Path.Combine("D:", "Program Files", "BiliDownload", "BiliDownload.exe");

        var resolved = StartupLaunch.ResolveExecutablePath(inner, p => string.Equals(p, expectedOuter, StringComparison.OrdinalIgnoreCase));
        Assert.Equal(expectedOuter, resolved);
        Assert.Equal($"\"{expectedOuter}\" --autostart", StartupLaunch.BuildRunCommand(resolved));
    }

    [Fact]
    public void StartupLaunchFallsBackToCurrentProcessWhenNoParentLauncher()
    {
        var inner = Path.Combine("D:", "Portable", "app", "BiliDownload.exe");
        var resolved = StartupLaunch.ResolveExecutablePath(inner, _ => false);
        Assert.Equal(Path.GetFullPath(inner), resolved);
    }
}
