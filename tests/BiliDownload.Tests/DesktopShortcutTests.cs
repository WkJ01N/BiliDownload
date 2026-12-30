using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class DesktopShortcutTests
{
    [Theory]
    [InlineData("shift + alt + control + Return", "Ctrl+Alt+Shift+Enter", "Ctrl + Alt + Shift + Enter", "Enter", true, true, true)]
    [InlineData(" Alt + F24 ", "Alt+F24", "Alt + F24", "F24", false, true, false)]
    [InlineData("cTrL+5", "Ctrl+5", "Ctrl + 5", "5", true, false, false)]
    [InlineData("alt+spacebar", "Alt+Space", "Alt + Space", "Space", false, true, false)]
    [InlineData("ctrl+shift+v", "Ctrl+Shift+V", "Ctrl + Shift + V", "V", true, false, true)]
    [InlineData("ctrl+pgdn", "Ctrl+PageDown", "Ctrl + PageDown", "PageDown", true, false, false)]
    public void ParsesAndNormalizesSupportedBindings(string value, string normalized, string display, string key,
        bool ctrl, bool alt, bool shift)
    {
        Assert.True(DesktopShortcut.TryParse(value, out var shortcut));
        Assert.NotNull(shortcut);
        Assert.Equal(normalized, shortcut.ToString());
        Assert.Equal(normalized, DesktopShortcut.Normalize(value));
        Assert.Equal(display, shortcut.FormatForDisplay());
        Assert.Equal(key, shortcut.Key);
        Assert.Equal(ctrl, shortcut.Ctrl);
        Assert.Equal(alt, shortcut.Alt);
        Assert.Equal(shift, shortcut.Shift);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData(" ")]
    [InlineData("V")]
    [InlineData("Space")]
    [InlineData("Shift+Enter")]
    [InlineData("Ctrl")]
    [InlineData("Ctrl+Alt")]
    [InlineData("Ctrl+Control+B")]
    [InlineData("Ctrl+Alt+Shift+Shift+A")]
    [InlineData("X+Ctrl+A")]
    [InlineData("Win+Ctrl+V")]
    [InlineData("V+Ctrl")]
    [InlineData("Ctrl++A")]
    [InlineData("Alt+F0")]
    [InlineData("Alt+F01")]
    [InlineData("Alt+F25")]
    [InlineData("Ctrl+é")]
    [InlineData("Ctrl+V+D")]
    public void RejectsMalformedBindingsAndUnmodifiedInput(string? value)
    {
        Assert.False(DesktopShortcut.TryParse(value, out var shortcut));
        Assert.Null(shortcut);
        Assert.False(DesktopShortcut.IsValid(value));
        Assert.Null(DesktopShortcut.Normalize(value));
    }

    [Fact]
    public void FindsEachConflictingPairUsingCanonicalBindings()
    {
        var conflicts = DesktopShortcut.FindConflicts(" ctrl+shift+return ", "SHIFT+CONTROL+Enter", "Control+Shift+enter");
        Assert.Collection(conflicts,
            conflict => AssertPair(conflict, DesktopShortcutAction.PasteAndParse, DesktopShortcutAction.Parse),
            conflict => AssertPair(conflict, DesktopShortcutAction.PasteAndParse, DesktopShortcutAction.Download),
            conflict => AssertPair(conflict, DesktopShortcutAction.Parse, DesktopShortcutAction.Download));
        Assert.Empty(DesktopShortcut.FindConflicts("Alt+V", "Ctrl+V", "V"));
        Assert.Empty(DesktopShortcut.FindConflicts(DesktopShortcut.DefaultPasteAndParse, DesktopShortcut.DefaultParse,
            DesktopShortcut.DefaultDownload));
    }

    [Fact]
    public void OlderSettingsJsonReceivesDefaultsAndCanStoreNewValues()
    {
        const string legacy = """{"DownloadDirectory":"downloads","Theme":"Dark"}""";
        var settings = JsonSerializer.Deserialize<AppSettings>(legacy);
        Assert.NotNull(settings);
        Assert.Equal("Dark", settings.Theme);
        Assert.False(settings.AutoJumpToQueueOnDownload);
        Assert.False(settings.AutoJumpToCompletedOnFinish);
        Assert.False(settings.ShowSettingDescriptions);
        Assert.True(settings.ShowHomeQuickFab);
        Assert.Equal(DesktopShortcut.DefaultPasteAndParse, settings.ShortcutPasteAndParse);
        Assert.Equal(DesktopShortcut.DefaultParse, settings.ShortcutParse);
        Assert.Equal(DesktopShortcut.DefaultDownload, settings.ShortcutDownload);

        var custom = settings with
        {
            AutoJumpToQueueOnDownload = true,
            AutoJumpToCompletedOnFinish = true,
            ShowSettingDescriptions = false,
            ShowHomeQuickFab = false,
            ShortcutPasteAndParse = "Ctrl+Alt+V",
            ShortcutParse = "Alt+F9",
            ShortcutDownload = "Alt+Space"
        };
        Assert.Equal(custom, JsonSerializer.Deserialize<AppSettings>(JsonSerializer.Serialize(custom)));
    }

    private static void AssertPair(DesktopShortcutConflict conflict, DesktopShortcutAction first, DesktopShortcutAction second)
    {
        Assert.Equal(first, conflict.FirstAction);
        Assert.Equal(second, conflict.SecondAction);
        Assert.Equal("Ctrl+Shift+Enter", conflict.Shortcut.ToString());
    }
}
