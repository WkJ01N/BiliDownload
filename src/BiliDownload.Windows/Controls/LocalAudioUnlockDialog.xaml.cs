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
    private sealed record FormatChoice(LocalAudioFormat Format, string Label);

    private static readonly FormatChoice[] Formats =
    [
        new(LocalAudioFormat.Original, "原格式"),
        new(LocalAudioFormat.Mp3_320, "MP3 320 kbps"),
        new(LocalAudioFormat.Mp3_192, "MP3 192 kbps"),
        new(LocalAudioFormat.Mp3_128, "MP3 128 kbps"),
        new(LocalAudioFormat.Flac, "FLAC"),
        new(LocalAudioFormat.M4a, "M4A"),
        new(LocalAudioFormat.Wav, "WAV"),
        new(LocalAudioFormat.Ogg, "OGG"),
    ];

    private bool isRunning;
    private bool isComplete;

    public LocalAudioUnlockDialog() => InitializeComponent();

    internal static async Task ShowAsync(XamlRoot xamlRoot, IReadOnlyList<string> paths, string directory,
        bool unlock, bool startImmediately = false)
    {
        using var cancel = new CancellationTokenSource();
        var view = new LocalAudioUnlockDialog();
        view.InputCount.Text = $"已选 {paths.Count} 个文件";
        foreach (var choice in unlock ? Formats[..6] : Formats[1..])
            view.OutputFormat.Items.Add(new ComboBoxItem { Content = choice.Label, Tag = choice.Format });
        view.OutputFormat.SelectedIndex = 0;
        if (startImmediately) view.Options.Visibility = Visibility.Collapsed;
        var action = unlock ? "解锁" : "转码";
        var startLabel = $"开始{action}";
        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = unlock ? "解锁本地音频" : "批量转码",
            Content = view,
            PrimaryButtonText = startImmediately ? "" : startLabel,
            CloseButtonText = "取消"
        };

        Task job = Task.CompletedTask;
        void Start(LocalAudioOptions options) =>
            job = view.RunAsync(dialog, paths, directory, unlock, options, startLabel, cancel.Token);
        if (startImmediately)
            dialog.Opened += (_, _) => Start(new LocalAudioOptions());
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
            if (view.isRunning) return;
            if (!view.isComplete)
            {
                if (view.OutputFormat.SelectedItem is ComboBoxItem { Tag: LocalAudioFormat format })
                    Start(new LocalAudioOptions(format, view.ReplayGain.IsChecked == true));
                return;
            }
            view.FolderError.Visibility = Visibility.Collapsed;
            try
            {
                var folder = await StorageFolder.GetFolderFromPathAsync(Path.GetFullPath(directory));
                if (await Launcher.LaunchFolderAsync(folder)) return;
            }
            catch (Exception) { }
            view.FolderError.Visibility = Visibility.Visible;
        };

        var result = ContentDialogResult.None;
        try { result = await DialogCoordinator.ShowAsync(dialog); }
        finally
        {
            cancel.Cancel();
            await job;
        }
        if (result == ContentDialogResult.Secondary) App.Main.OpenAudioSettings();
    }

    private async Task RunAsync(ContentDialog dialog, IReadOnlyList<string> paths, string directory,
        bool unlock, LocalAudioOptions options, string startLabel, CancellationToken ct)
    {
        isRunning = true;
        dialog.IsPrimaryButtonEnabled = false;
        dialog.SecondaryButtonText = "";
        Options.Visibility = Summary.Visibility = Visibility.Collapsed;
        ProgressHeader.Visibility = UnlockProgress.Visibility = Visibility.Visible;
        UnlockProgress.IsIndeterminate = true;
        CurrentFile.Text = "正在查找音频…";
        var needsComponent = false;
        try
        {
            var progress = new Progress<LocalUnlockProgress>(update => ShowProgress(update, ct));
            var ffmpeg = options.Format == LocalAudioFormat.Original && !options.WriteReplayGain
                ? "" : App.Services.ResolveFfmpeg();
            var result = unlock
                ? await LocalAudioUnlock.UnlockPathsAsync(paths, directory, options, ffmpeg, progress, ct)
                : await LocalAudioToolbox.ConvertPathsAsync(paths, directory, options, ffmpeg, progress, ct);
            Summary.Text = SummaryText(result, unlock);
            if (result.Files.Count != 0)
            {
                Results.ItemsSource = result.Files.Select(file => ToRow(file, unlock)).ToArray();
                Results.Visibility = Visibility.Visible;
            }
            dialog.PrimaryButtonText = result.SuccessCount > 0 ? "打开输出目录" : "";
        }
        catch (BiliException ex)
        {
            needsComponent = ex.Kind == BiliErrorKind.AudioComponent && !ct.IsCancellationRequested;
            Summary.Text = ex.Message;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { Summary.Text = "已取消。"; }
        catch (Exception) { Summary.Text = "处理失败，请检查文件或目录权限。"; }
        finally
        {
            isRunning = false;
            isComplete = !needsComponent;
            ProgressHeader.Visibility = Visibility.Collapsed;
            UnlockProgress.Visibility = Visibility.Collapsed;
            Summary.Visibility = Visibility.Visible;
            if (needsComponent)
            {
                Options.Visibility = Visibility.Visible;
                dialog.PrimaryButtonText = startLabel;
                dialog.SecondaryButtonText = "打开组件管理";
            }
            else
            {
                if (dialog.PrimaryButtonText == startLabel) dialog.PrimaryButtonText = "";
                dialog.CloseButtonText = "关闭";
            }
            dialog.IsPrimaryButtonEnabled = true;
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

    private static string SummaryText(LocalUnlockResult result, bool unlock)
    {
        if (!result.Canceled && result.Files.Count == 0)
            return unlock ? "未找到可解锁的加密音频文件。" : "未找到可转码的音频文件。";
        var counts = $"{(unlock ? "已解锁" : "已转码")} {result.SuccessCount} 个，失败 {result.FailureCount} 个。";
        if (!result.Canceled) return counts;
        var pending = result.TotalCount - result.Files.Count;
        return "已取消。" + counts + (pending > 0 ? $"还有 {pending} 个文件未处理。" : "");
    }

    private static LocalAudioUnlockRow ToRow(LocalUnlockFileResult result, bool unlock)
    {
        var outcome = result.Success
            ? $"{(unlock ? "已解锁" : "已转码")} · {DisplayName(result.OutputPath!)}"
            : "失败";
        if (!string.IsNullOrWhiteSpace(result.Message)) outcome += $" · {result.Message}";
        return new(DisplayName(result.SourcePath), result.SourcePath, outcome);
    }

    private static string DisplayName(string path)
    {
        var name = Path.GetFileName(Path.TrimEndingDirectorySeparator(path));
        return string.IsNullOrEmpty(name) ? path : name;
    }
}
