using System.Diagnostics;
using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage;
using Windows.System;

namespace BiliDownload_Windows.Controls;

public sealed partial class AppUpdateDialog : UserControl
{
    private bool isDownloading;
    private UpdateDownloadResult? downloadedResult;

    public AppUpdateDialog() => InitializeComponent();

    internal static async Task ShowAsync(XamlRoot root, AppUpdateCheckResult result)
    {
        using var cts = new CancellationTokenSource();
        var view = new AppUpdateDialog();
        view.CurrentVersionText.Text = $"v{result.CurrentVersion}";
        view.LatestVersionText.Text = $"v{result.Latest.Version}";
        if (result.Latest.AssetBytes is > 0 and var expectedBytes)
        {
            view.AssetSizeText.Text = MediaSize.Format(expectedBytes);
            view.AssetSizeBadge.Visibility = Visibility.Visible;
        }
        view.NotesText.Text = string.IsNullOrWhiteSpace(result.Latest.Notes)
            ? "暂无更新说明，可点击「查看发布页」了解详情。"
            : result.Latest.Notes;
        view.NetworkStatusText.Text = AppUpdateDownloader.DescribeCurrentNetworkMode(App.Services.Settings.EffectiveNetwork);
        view.ChannelBox.SelectedIndex = 0;

        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = $"发现新版本 v{result.Latest.Version}",
            Content = view,
            PrimaryButtonText = "立即下载更新",
            SecondaryButtonText = "查看发布页",
            CloseButtonText = "稍后再说",
            DefaultButton = ContentDialogButton.Primary,
        };

        Task activeDownload = Task.CompletedTask;

        dialog.Closing += (_, args) =>
        {
            if (!view.isDownloading) return;
            args.Cancel = true;
            cts.Cancel();
            view.StageText.Text = "正在取消下载…";
        };

        dialog.PrimaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            if (view.isDownloading) return;
            if (view.downloadedResult is { } ready && File.Exists(ready.FilePath))
            {
                await view.LaunchDownloadedUpdateAsync(dialog, ready);
                return;
            }
            activeDownload = view.StartDownloadAsync(dialog, result.Latest, cts.Token);
        };

        dialog.SecondaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            if (Uri.TryCreate(result.Latest.ReleaseUrl, UriKind.Absolute, out var releaseUri))
                await Launcher.LaunchUriAsync(releaseUri);
        };

        try
        {
            await DialogCoordinator.ShowAsync(dialog);
        }
        finally
        {
            cts.Cancel();
            try { await activeDownload; } catch { }
        }
    }

    private void ChannelBox_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (CustomMirrorBox == null) return;
        var showCustom = SelectedChannel() == UpdateDownloadChannel.CustomMirror;
        UiMotion.SetVisibilityAnimated(CustomMirrorBox, showCustom, offsetY: -4, revealMs: 170, hideMs: 120);
    }

    private UpdateDownloadChannel SelectedChannel() =>
        ((ChannelBox.SelectedItem as ComboBoxItem)?.Tag as string) switch
        {
            "Direct" => UpdateDownloadChannel.Direct,
            "GhProxy" => UpdateDownloadChannel.GhProxy,
            "GhFast" => UpdateDownloadChannel.GhFast,
            "GhProxyNet" => UpdateDownloadChannel.GhProxyNet,
            "CustomMirror" => UpdateDownloadChannel.CustomMirror,
            _ => UpdateDownloadChannel.Auto,
        };

    private async Task StartDownloadAsync(ContentDialog dialog, AppReleaseInfo release, CancellationToken ct)
    {
        isDownloading = true;
        downloadedResult = null;
        dialog.IsPrimaryButtonEnabled = false;
        dialog.CloseButtonText = "取消下载";
        ChannelBox.IsEnabled = false;
        CustomMirrorBox.IsEnabled = false;
        AutoInstallCheck.IsEnabled = false;
        StatusNotice.IsOpen = false;

        ActiveRouteText.Text = "正在连接…";
        PercentText.Text = "";
        TransferredText.Text = "准备下载…";
        SpeedText.Text = "";
        StageText.Text = "正在探测最佳下载线路…";
        DownloadProgressBar.IsIndeterminate = true;
        DownloadProgressBar.Value = 0;
        UiMotion.SetVisibilityAnimated(DownloadProgressCard, true, offsetY: 6, revealMs: 210);

        var updatesDir = Path.Combine(App.Services.DataDirectory, "updates");
        var progress = new Progress<UpdateDownloadProgress>(p =>
        {
            if (!isDownloading || ct.IsCancellationRequested) return;
            ActiveRouteText.Text = p.RouteLabel;
            StageText.Text = p.Stage;
            if (p.Fraction is { } frac)
            {
                DownloadProgressBar.IsIndeterminate = false;
                DownloadProgressBar.Value = Math.Clamp(frac * 100.0, 0.0, 100.0);
                PercentText.Text = $"{frac * 100.0:F1}%";
            }
            else
            {
                DownloadProgressBar.IsIndeterminate = true;
                PercentText.Text = "";
            }
            TransferredText.Text = p.TotalBytes is > 0
                ? $"{MediaSize.Format(p.ReceivedBytes)} / {MediaSize.Format(p.TotalBytes)}"
                : p.ReceivedBytes > 0 ? $"已下载 {MediaSize.Format(p.ReceivedBytes)}" : "连接中…";
            SpeedText.Text = p.BytesPerSecond > 1024
                ? FormatSpeed(p.BytesPerSecond)
                : "";
        });

        try
        {
            var result = await AppUpdateDownloader.DownloadAsync(
                release,
                updatesDir,
                channel: SelectedChannel(),
                customMirrorPrefix: CustomMirrorBox.Text,
                network: () => App.Services.Settings.EffectiveNetwork,
                progress: progress,
                ct: ct);

            downloadedResult = result;
            DownloadProgressBar.IsIndeterminate = false;
            DownloadProgressBar.Value = 100;
            PercentText.Text = "100%";
            ActiveRouteText.Text = result.RouteLabel;
            TransferredText.Text = $"{MediaSize.Format(result.FileBytes)} / {MediaSize.Format(result.FileBytes)}";
            SpeedText.Text = "校验通过";
            UiMotion.AnimateScalePulse(DownloadProgressCard);

            if (AutoInstallCheck.IsChecked == true && result.IsInstaller)
            {
                StageText.Text = "安装包校验通过，正在自动启动安装程序…";
                isDownloading = false;
                await LaunchDownloadedUpdateAsync(dialog, result);
                return;
            }

            StageText.Text = result.IsInstaller
                ? "安装包已下载完成，点击下方按钮立即安装。"
                : "便携版压缩包已下载完成，点击下方按钮打开目录。";
            StatusNotice.Severity = InfoBarSeverity.Success;
            StatusNotice.Title = "下载完成";
            StatusNotice.Message = $"已通过 {result.RouteLabel} 下载并校验通过。";
            StatusNotice.IsOpen = true;
            dialog.PrimaryButtonText = result.IsInstaller ? "立即安装并重启" : "打开所在目录";
            dialog.CloseButtonText = "稍后安装";
            dialog.IsPrimaryButtonEnabled = true;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            StageText.Text = "下载已取消。";
            StatusNotice.Severity = InfoBarSeverity.Informational;
            StatusNotice.Title = "已取消";
            StatusNotice.Message = "你可以随时重新下载或切换其他镜像线路。";
            StatusNotice.IsOpen = true;
            dialog.PrimaryButtonText = "重新下载";
            dialog.CloseButtonText = "关闭";
            dialog.IsPrimaryButtonEnabled = true;
        }
        catch (Exception ex)
        {
            var msg = ex is BiliException ? ex.Message : "下载失败，请尝试切换镜像站或检查代理设置。";
            StageText.Text = "下载未完成";
            StatusNotice.Severity = InfoBarSeverity.Error;
            StatusNotice.Title = "下载失败";
            StatusNotice.Message = msg;
            StatusNotice.IsOpen = true;
            dialog.PrimaryButtonText = "重试下载";
            dialog.CloseButtonText = "关闭";
            dialog.IsPrimaryButtonEnabled = true;
        }
        finally
        {
            isDownloading = false;
            ChannelBox.IsEnabled = true;
            CustomMirrorBox.IsEnabled = true;
            AutoInstallCheck.IsEnabled = true;
        }
    }

    private async Task LaunchDownloadedUpdateAsync(ContentDialog dialog, UpdateDownloadResult result)
    {
        try
        {
            if (result.IsInstaller)
            {
                var startInfo = new ProcessStartInfo
                {
                    FileName = result.FilePath,
                    Arguments = AppUpdateDownloader.BuildWindowsInstallerArguments(autoRelaunch: true),
                    UseShellExecute = true,
                };
                var proc = Process.Start(startInfo);
                if (proc == null)
                    throw new BiliException("未能启动安装程序，请手动打开安装包目录。");

                StatusNotice.Severity = InfoBarSeverity.Success;
                StatusNotice.Title = "正在安装新版本";
                StatusNotice.Message = "安装程序已启动，应用即将自动退出并在更新完成后重启。";
                StatusNotice.IsOpen = true;
                dialog.IsPrimaryButtonEnabled = false;
                dialog.CloseButtonText = "关闭";
                await Task.Delay(650);
                dialog.Hide();
                await App.Main.RequestExitForUpdateAsync();
            }
            else
            {
                var dir = Path.GetDirectoryName(result.FilePath);
                if (!string.IsNullOrEmpty(dir))
                {
                    var folder = await StorageFolder.GetFolderFromPathAsync(Path.GetFullPath(dir));
                    await Launcher.LaunchFolderAsync(folder);
                }
            }
        }
        catch (Exception ex)
        {
            StatusNotice.Severity = InfoBarSeverity.Error;
            StatusNotice.Title = "无法自动启动安装";
            StatusNotice.Message = ex is BiliException ? ex.Message : "启动安装程序失败，请点击下方按钮重试或前往发布页下载。";
            StatusNotice.IsOpen = true;
            dialog.PrimaryButtonText = "重新拉起安装";
            dialog.IsPrimaryButtonEnabled = true;
        }
    }

    private static string FormatSpeed(double bytesPerSec) =>
        bytesPerSec >= 1048576.0 ? $"{bytesPerSec / 1048576.0:F2} MB/s"
        : $"{bytesPerSec / 1024.0:F0} KB/s";
}
