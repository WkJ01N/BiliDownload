using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace BiliDownload_Windows.Pages;

public sealed partial class SettingsPage
{
    internal async Task<string> VerifySettingsSmokeAsync()
    {
        var original = App.Services.Settings;
        try
        {
            SelectTab(3);
            UpdateLayout();
            if (SettingsScrollViewer.ScrollableHeight > 0)
                SettingsScrollViewer.ChangeView(null, SettingsScrollViewer.ScrollableHeight, null, disableAnimation: true);
            SelectTab(1);
            await Task.Delay(80);
            if (SettingsScrollViewer.VerticalOffset > 1)
                throw new InvalidOperationException("Selecting a category did not return settings to the top.");

            CheckPill(CategoryPill, TabBtnAppearance);
            CheckPill(ThemePill, selectedTheme switch { "Light" => ThemeBtnLight, "Dark" => ThemeBtnDark, _ => ThemeBtnDefault });
            CheckPill(DensityPill, selectedDensity switch
            {
                "Compact" => DensityBtnCompact,
                "Comfortable" => DensityBtnComfortable,
                _ => DensityBtnStandard,
            });
            CheckSegmentBounds(ThemeRow, ThemeSegment);
            CheckSegmentBounds(DensityRow, DensitySegment);

            ShowSettingDescriptionsSwitch.IsOn = false;
            var descriptions = settingDescriptions.SelectMany(group => group).ToArray();
            if (descriptions.Length == 0 || descriptions.Any(element => element.Visibility != Visibility.Collapsed) ||
                App.Services.Settings.ShowSettingDescriptions)
                throw new InvalidOperationException("Hiding setting descriptions did not update the panels or preferences.");
            ShowSettingDescriptionsSwitch.IsOn = true;
            if (descriptions.Any(element => element.Visibility != Visibility.Visible) || !App.Services.Settings.ShowSettingDescriptions)
                throw new InvalidOperationException("Showing setting descriptions did not restore the panels or preferences.");

            var proxy = new NetworkSettings(ProxyMode.Custom, " SOCKS5://LOCALHOST:1080/ ", "1.2.3.4");
            var legacy = PortableBackup.Create(original with { Network = proxy, ShowHomeQuickFab = false }, [],
                includeUiPreferences: false).ApplyTo(original with { ShowHomeQuickFab = true });
            var preview = NetworkSummary(legacy.EffectiveNetwork, original.EffectiveNetwork);
            if (!legacy.ShowHomeQuickFab || !preview.Contains("自定义代理") ||
                !preview.Contains("socks5://localhost:1080") || !preview.Contains("1.2.3.4"))
                throw new InvalidOperationException("The legacy backup changed UI preferences or lost the normalized proxy preview.");

            var backup = PortableBackup.Create(original with
            {
                AutoJumpToQueueOnDownload = !original.AutoJumpToQueueOnDownload,
                AutoJumpToCompletedOnFinish = !original.AutoJumpToCompletedOnFinish,
                ShowSettingDescriptions = false,
                ShowHomeQuickFab = false,
            }, [], includeUiPreferences: true);
            var imported = backup.ApplyTo(App.Services.Settings with { ShortcutParse = "Alt+Enter" });
            App.Services.SaveSettings(imported);
            SyncPortableControls(imported);
            var parseShortcut = ShortcutSettings.FindName("ParseShortcut") as Button;
            if (ShowSettingDescriptionsSwitch.IsOn || ShowHomeQuickFabSwitch.IsOn ||
                AutoJumpQueueSwitch.IsOn != imported.AutoJumpToQueueOnDownload ||
                AutoJumpCompletedSwitch.IsOn != imported.AutoJumpToCompletedOnFinish ||
                parseShortcut?.Content as string != "Alt + Enter")
                throw new InvalidOperationException("Imported preferences did not refresh settings controls or preserve the local shortcut.");

            SelectTab(3);
            App.Services.SaveSettings(imported with { MonitorClipboard = !MonitorSwitch.IsOn });
            if (MonitorSwitch.IsOn != App.Services.Settings.MonitorClipboard)
                throw new InvalidOperationException("The clipboard toggle did not follow a settings change outside the page.");
            var beforeSave = App.Services.Settings;
            NamingTemplate.Text = "{title}-{id}";
            Save_Click(this, new RoutedEventArgs());
            if (App.Services.Settings != (beforeSave with { FileNameTemplate = NamingTemplate.Text }))
                throw new InvalidOperationException("Saving storage did not preserve unrelated settings.");
        }
        finally
        {
            App.Services.SaveSettings(original);
            SyncPortableControls(original);
            SelectTab(0, animate: false);
        }

        return "Settings checks passed: scroll reset, pill alignment, descriptions, portable sync, and scoped storage save.";
    }

    private static void CheckSegmentBounds(Grid row, Border segment)
    {
        var origin = segment.TransformToVisual(row).TransformPoint(default);
        if (origin.X < 0 || origin.X + segment.ActualWidth > row.ActualWidth + 1 ||
            (row.ActualWidth < 500 && Grid.GetRow(segment) != 1))
            throw new InvalidOperationException($"Settings segment did not fit its row: {segment.Name}.");
    }

    private static void CheckPill(Border pill, Button selected)
    {
        var position = selected.TransformToVisual(pill).TransformPoint(default);
        if (pill.RenderTransform is not TranslateTransform || pill.ActualWidth <= 0 ||
            Math.Abs(position.X) > 1.5 || Math.Abs(pill.ActualWidth - selected.ActualWidth) > 1.5)
            throw new InvalidOperationException($"Settings pill did not align with {selected.Name}.");
    }
}
