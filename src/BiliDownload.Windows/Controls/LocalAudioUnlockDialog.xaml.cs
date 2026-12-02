using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage;
using Windows.System;

namespace BiliDownload_Windows.Controls;

public sealed record LocalAudioUnlockRow(string Name, string SourcePath, string Outcome);

public sealed partial class LocalAudioUnlockDialog : UserControl
{
    private bool isRunning = true;

    public LocalAudioUnlockDialog() => InitializeComponent();

    internal static async Task ShowAsync(XamlRoot xamlRoot, IReadOnlyList<string> paths, string directory)
    {
        using var cancel = new CancellationTokenSource();
        var view = new LocalAudioUnlockDialog();
        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "解锁本地音频",
            Content = view,
            CloseButtonText = "取消"
        };

        Task job = Task.CompletedTask;
        dialog.Opened += (_, _) => job = view.RunAsync(dialog, paths, directory, cancel.Token);
        dialog.Closing += (_, args) =>
        {
            if (!view.isRunning) return;
            args.Cancel = true;
            cancel.Cancel();
            view.CurrentFile.Text = "正在取消…";
            ToolTipService.SetToolTip(view.CurrentFile, null);
        };
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            view.FolderError.Visibility = Visibility.Collapsed;
            try
            {
                var folder = await StorageFolder.GetFolderFromPathAsync(Path.GetFullPath(directory));
                if (await Launcher.LaunchFolderAsync(folder)) return;
            }
            catch (Exception) { }
            view.FolderError.Visibility = Visibility.Visible;
        };

        try { await DialogCoordinator.ShowAsync(dialog); }
        finally
        {
            cancel.Cancel();
            await job;
        }
    }

    private async Task RunAsync(ContentDialog dialog, IReadOnlyList<string> paths, string directory, CancellationToken ct)
    {
        try
        {
            var progress = new Progress<LocalUnlockProgress>(update => ShowProgress(update, ct));
            var result = await LocalAudioUnlock.UnlockPathsAsync(paths, directory, progress, ct);
            Summary.Text = SummaryText(result);
            if (result.Files.Count != 0)
            {
                Results.ItemsSource = result.Files.Select(ToRow).ToArray();
                Results.Visibility = Visibility.Visible;
            }
            if (result.SuccessCount > 0) dialog.PrimaryButtonText = "打开输出目录";
        }
        catch (BiliException ex) { Summary.Text = ex.Message; }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { Summary.Text = "已取消解锁。"; }
        catch (Exception) { Summary.Text = "解锁失败，请检查文件或目录权限。"; }
        finally
        {
            isRunning = false;
            ProgressHeader.Visibility = Visibility.Collapsed;
            UnlockProgress.Visibility = Visibility.Collapsed;
            Summary.Visibility = Visibility.Visible;
            dialog.CloseButtonText = "关闭";
            dialog.DefaultButton = ContentDialogButton.Close;
        }
    }

    private void ShowProgress(LocalUnlockProgress update, CancellationToken ct)
    {
        if (!isRunning || ct.IsCancellationRequested || update.IsScanning) return;
        var path = update.CurrentFile;
        CurrentFile.Text = path == null ? "正在整理结果…" : DisplayName(path);
        ToolTipService.SetToolTip(CurrentFile, path);
        FileCount.Text = $"{update.CompletedCount} / {update.TotalCount}";
        UnlockProgress.Maximum = Math.Max(1, update.TotalCount);
        UnlockProgress.Value = Math.Min(update.TotalCount, update.CompletedCount + (update.CurrentFileFraction ?? 0));
        UnlockProgress.IsIndeterminate = false;
    }

    private static string SummaryText(LocalUnlockResult result)
    {
        if (!result.Canceled && result.Files.Count == 0) return "未找到可解锁的加密音频文件。";
        var counts = $"已解锁 {result.SuccessCount} 个，失败 {result.FailureCount} 个。";
        if (!result.Canceled) return counts;
        var pending = result.TotalCount - result.Files.Count;
        return "已取消。" + counts + (pending > 0 ? $"还有 {pending} 个文件未处理。" : "");
    }

    private static LocalAudioUnlockRow ToRow(LocalUnlockFileResult result) => new(
        DisplayName(result.SourcePath), result.SourcePath,
        result.Success ? $"已解锁 · {DisplayName(result.OutputPath!)}" : $"失败 · {result.Message}");

    private static string DisplayName(string path)
    {
        var name = Path.GetFileName(Path.TrimEndingDirectorySeparator(path));
        return string.IsNullOrEmpty(name) ? path : name;
    }
}
