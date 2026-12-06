using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage.Pickers;

namespace BiliDownload_Windows.Pages;

public sealed partial class SettingsPage
{
    private bool portableTransferActive;

    private async void ExportPortableBackup_Click(object sender, RoutedEventArgs e) =>
        await RunPortableTransferAsync(ExportPortableBackupAsync, "无法导出配置与清单，请检查文件权限。");

    private async void ImportPortableBackup_Click(object sender, RoutedEventArgs e) =>
        await RunPortableTransferAsync(ImportPortableBackupAsync, "无法导入配置与清单，请检查文件权限。");

    private async Task RunPortableTransferAsync(Func<Task> action, string failureMessage)
    {
        if (portableTransferActive) return;
        portableTransferActive = true;
        ExportPortableBackupButton.IsEnabled = ImportPortableBackupButton.IsEnabled = false;
        try { await action(); }
        catch (Exception ex)
        {
            Show(ex is InvalidDataException or BiliException ? ex.Message : failureMessage, InfoBarSeverity.Error);
        }
        finally
        {
            portableTransferActive = false;
            ExportPortableBackupButton.IsEnabled = ImportPortableBackupButton.IsEnabled = true;
        }
    }

    private async Task ExportPortableBackupAsync()
    {
        var backup = PortableBackup.Create(App.Services.Settings, App.Services.Queue.Snapshot());
        using var payload = new MemoryStream();
        await backup.WriteAsync(payload);
        payload.Position = 0;

        var picker = new FileSavePicker { SuggestedFileName = "BiliDownload-配置与清单" };
        picker.FileTypeChoices.Add("JSON", new[] { ".json" });
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Main));
        var file = await picker.PickSaveFileAsync();
        if (file is null) return;

        using var transaction = await file.OpenTransactedWriteAsync();
        await using var output = transaction.Stream.AsStream();
        output.SetLength(0);
        await payload.CopyToAsync(output);
        await output.FlushAsync();
        await transaction.CommitAsync();
        Show("配置与清单已导出。", InfoBarSeverity.Success);
    }

    private async Task ImportPortableBackupAsync()
    {
        var picker = new FileOpenPicker();
        picker.FileTypeFilter.Add(".json");
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Main));
        var file = await picker.PickSingleFileAsync();
        if (file is null) return;

        PortableBackup backup;
        await using (var input = await file.OpenStreamForReadAsync())
            backup = await PortableBackup.ReadAsync(input);
        if (!IsLoaded || XamlRoot is not { } root || App.Main.IsExiting) return;

        var pending = backup.PendingLinks;
        var completed = backup.CompletedLinks;
        var hasLinks = pending.Count > 0 || completed.Count > 0;
        var content = new StackPanel { Spacing = 8 };
        content.Children.Add(new TextBlock
        {
            Text = $"待下载链接 {pending.Count} 条 · 已完成链接 {completed.Count} 条",
            TextWrapping = TextWrapping.Wrap,
        });
        var includeCompleted = new CheckBox
        {
            Content = "包含已完成链接",
            IsChecked = pending.Count == 0,
        };
        if (completed.Count > 0) content.Children.Add(includeCompleted);

        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = "导入配置与清单",
            Content = content,
            PrimaryButtonText = hasLinks ? "导入并解析" : "导入配置",
            SecondaryButtonText = hasLinks ? "仅导入配置" : "",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
        };
        if (pending.Count == 0 && completed.Count > 0)
        {
            includeCompleted.Checked += (_, _) => dialog.IsPrimaryButtonEnabled = true;
            includeCompleted.Unchecked += (_, _) => dialog.IsPrimaryButtonEnabled = false;
        }
        var result = await DialogCoordinator.ShowAsync(dialog);
        if (result == ContentDialogResult.None) return;

        App.Services.SaveSettings(backup.ApplyTo(App.Services.Settings));
        App.Main.ApplyTheme();
        SyncPortableControls(App.Services.Settings);
        _ = RefreshBiliDanmakuHintAsync();
        if (result == ContentDialogResult.Primary && hasLinks)
        {
            var links = pending.Concat(includeCompleted.IsChecked == true ? completed : Array.Empty<string>())
                .Distinct(StringComparer.Ordinal).ToArray();
            await App.Main.OpenImportedLinksAsync(links);
        }
        else
        {
            Show("配置已导入。", InfoBarSeverity.Success);
        }
    }

    private void SyncPortableControls(AppSettings settings)
    {
        syncingControls = true;
        try
        {
            NamingTemplate.Text = settings.FileNameTemplate;
            selectedTheme = settings.Theme;
            selectedDensity = settings.EffectiveListDensity;
            selectedAccent = ThemeAccentHelper.Resolve(settings.AccentColor).Key;
            ExpandRelatedSwitch.IsOn = settings.ExpandRelatedItems;
            AutoCollectionDirectorySwitch.IsOn = settings.AutoCollectionDirectory;
            XLayout.SelectedIndex = settings.XSortByType ? 1 : 0;
            SaveNeteaseLyricsSwitch.IsOn = settings.SaveNeteaseLyrics;
            EmbedNeteaseLyricsSwitch.IsOn = settings.EmbedNeteaseLyrics;
            DownloadVideoSubtitlesSwitch.IsOn = settings.DownloadVideoSubtitles;
            BiliDanmakuBox.SelectedValue = Enum.IsDefined(settings.BiliDanmaku)
                ? settings.BiliDanmaku.ToString() : nameof(BiliDanmakuFormat.Disabled);
            ConcurrentDownloadsBox.SelectedIndex = settings.ConcurrentDownloads - 1;
            TaskSpeedLimitBox.Value = settings.TaskSpeedLimitKbPerSecond;
            AutoJumpQueueSwitch.IsOn = settings.AutoJumpToQueueOnDownload;
            AutoJumpCompletedSwitch.IsOn = settings.AutoJumpToCompletedOnFinish;
            SyncInteractionSettings(settings, animateDescriptions: initialized);
            ShortcutSettings.RefreshSettings();
            NetworkProxyModeBox.SelectedValue = settings.EffectiveNetwork.Mode.ToString();
            NetworkProxyAddressBox.Text = settings.EffectiveNetwork.ProxyAddress;
            NetworkRealIpBox.Text = settings.EffectiveNetwork.NeteaseRealIp;
            var animateNetwork = initialized && selectedTab == 0;
            SetSettingRowVisibility(NetworkValidationText, false, animateNetwork);
            UpdateNetworkProxyAddressRow(animate: animateNetwork);
            SyncAccentSwatches();
            UpdateCategoryTabs(animate: false);
            UpdateThemeSegment(animate: false);
            UpdateDensitySegment(animate: false);
            UpdateNamingPreview();
        }
        finally { syncingControls = false; }
    }
}
