using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.System;

namespace BiliDownload_Windows.Controls;

public sealed record LocalVideoCompressRow(string Name, string SourcePath, string Outcome);

public sealed partial class LocalVideoCompressDialog : UserControl
{
    private VideoCompressionPreset selectedPreset = VideoCompressionPreset.Balanced;
    private bool isRunning;
    private bool isComplete;

    public LocalVideoCompressDialog()
    {
        InitializeComponent();
        Loaded += (_, _) =>
        {
            UpdatePresetUi(animate: false);
            UpdateHardwareBadge();
        };
    }

    internal static FileOpenPicker CreatePicker()
    {
        var picker = new FileOpenPicker { SuggestedStartLocation = PickerLocationId.VideosLibrary };
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Main));
        foreach (var ext in VideoCompressionPolicy.VideoExtensions)
            picker.FileTypeFilter.Add(ext);
        return picker;
    }

    internal static async Task ShowAsync(XamlRoot xamlRoot, IReadOnlyList<string> paths, string outputDirectory)
    {
        using var cancel = new CancellationTokenSource();
        var view = new LocalVideoCompressDialog();
        view.InputCount.Text = $"已选 {paths.Count} 个视频 / 文件夹，原音轨保持无损直通";
        view.PreferHevcCheck.IsChecked = App.Services.VideoCompressor.HasNativeHevcEncoder;
        if (!App.Services.VideoCompressor.HasNativeHevcEncoder)
            view.PreferHevcCheck.Content = "优先使用 HEVC (H.265) 编码（当前环境将自动回退 H.264）";

        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "视频文件大小压缩",
            Content = view,
            PrimaryButtonText = "开始压缩",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
        };

        Task job = Task.CompletedTask;
        void Start()
        {
            var opts = new VideoCompressionOptions(
                Preset: view.selectedPreset,
                PreferHevc: view.PreferHevcCheck.IsChecked == true,
                ReplaceOriginal: view.ReplaceOriginalCheck.IsChecked == true);
            job = view.RunAsync(dialog, paths, outputDirectory, opts, cancel.Token);
        }

        dialog.Closing += (_, args) =>
        {
            if (!view.isRunning) return;
            args.Cancel = true;
            cancel.Cancel();
            view.StageText.Text = "正在取消当前任务…";
        };

        dialog.PrimaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            if (view.isRunning) return;
            if (!view.isComplete)
            {
                Start();
                return;
            }
            view.FolderError.Visibility = Visibility.Collapsed;
            try
            {
                var targetDir = view.ReplaceOriginalCheck.IsChecked == true && paths.Count > 0 && File.Exists(paths[0])
                    ? Path.GetDirectoryName(paths[0]) ?? outputDirectory
                    : outputDirectory;
                var folder = await StorageFolder.GetFolderFromPathAsync(Path.GetFullPath(targetDir));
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

    private void UpdateHardwareBadge()
    {
        var comp = App.Services.VideoCompressor;
        if (comp.HasNativeHevcEncoder)
            HardwareBadgeText.Text = "GPU 硬件加速 (HEVC / H.264)";
        else if (comp.HasNativeGpuCompress)
            HardwareBadgeText.Text = "GPU 硬件加速 (H.264)";
        else
            HardwareBadgeText.Text = "FFmpeg 兼容模式";
    }

    private void PresetSegment_SizeChanged(object sender, SizeChangedEventArgs e) =>
        UpdatePresetUi(animate: false);

    private void Preset_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string tag }) return;
        selectedPreset = tag switch
        {
            "Light" => VideoCompressionPreset.Light,
            "Compact" => VideoCompressionPreset.Compact,
            _ => VideoCompressionPreset.Balanced,
        };
        UpdatePresetUi(animate: true);
        UiMotion.AnimateReveal(PresetHint, fromOffsetY: -3, durationMs: 160);
    }

    private void UpdatePresetUi(bool animate)
    {
        if (PresetButtonsGrid == null || PresetPill == null || PresetHint == null) return;
        PresetHint.Text = VideoCompressionPolicy.PresetDescription(selectedPreset);
        var idx = selectedPreset switch
        {
            VideoCompressionPreset.Light => 0,
            VideoCompressionPreset.Compact => 2,
            _ => 1,
        };
        var buttons = new[] { LightPresetBtn, BalancedPresetBtn, CompactPresetBtn };
        for (var i = 0; i < buttons.Length; i++)
        {
            buttons[i].FontWeight = i == idx
                ? Microsoft.UI.Text.FontWeights.SemiBold
                : Microsoft.UI.Text.FontWeights.Normal;
        }
        var totalW = PresetButtonsGrid.ActualWidth;
        if (totalW <= 6) return;
        const double gap = 2.0;
        var itemW = Math.Max(0, (totalW - gap * 2) / 3.0);
        var targetX = idx * (itemW + gap);
        UiMotion.AnimateSlidePill(PresetPill, targetX, itemW, animate, durationMs: 220);
    }

    private async Task RunAsync(
        ContentDialog dialog,
        IReadOnlyList<string> paths,
        string outputDirectory,
        VideoCompressionOptions options,
        CancellationToken ct)
    {
        isRunning = true;
        dialog.IsPrimaryButtonEnabled = false;
        dialog.SecondaryButtonText = "";
        UiMotion.SetVisibilityAnimated(OptionsPanel, false, offsetY: -4, hideMs: 130);
        UiMotion.SetVisibilityAnimated(SummaryCard, false, offsetY: -4, hideMs: 100);
        ResultsList.Visibility = Visibility.Collapsed;
        UiMotion.SetVisibilityAnimated(ProgressPanel, true, offsetY: 6, revealMs: 200);
        CompressProgressBar.IsIndeterminate = true;
        CurrentFileText.Text = "正在扫描视频文件…";
        FileCountText.Text = "";
        StageText.Text = "准备硬件编码器…";
        LiveSavedBadge.Visibility = Visibility.Collapsed;

        var needsComponent = false;
        long lastShownSaved = 0;
        try
        {
            var progress = new Progress<LocalVideoCompressProgress>(update =>
            {
                if (!isRunning || ct.IsCancellationRequested) return;
                if (update.IsScanning)
                {
                    CurrentFileText.Text = "正在扫描视频文件…";
                    StageText.Text = update.Stage;
                    CompressProgressBar.IsIndeterminate = true;
                    return;
                }
                CurrentFileText.Text = update.CurrentFile == null ? "正在整理结果…" : DisplayName(update.CurrentFile);
                ToolTipService.SetToolTip(CurrentFileText, update.CurrentFile);
                FileCountText.Text = $"{Math.Min(update.TotalCount, update.CompletedCount + (update.CurrentFile != null ? 1 : 0))} / {update.TotalCount}";
                StageText.Text = update.Stage;
                CompressProgressBar.IsIndeterminate = false;
                CompressProgressBar.Maximum = Math.Max(1, update.TotalCount);
                CompressProgressBar.Value = Math.Min(update.TotalCount, update.CompletedCount + (update.CurrentFileFraction ?? 0));
                if (update.TotalSavedBytes > 0)
                {
                    LiveSavedText.Text = $"已省 {MediaSize.Format(update.TotalSavedBytes)}";
                    if (LiveSavedBadge.Visibility != Visibility.Visible)
                        UiMotion.SetVisibilityAnimated(LiveSavedBadge, true, offsetY: -3, revealMs: 180);
                    else if (update.TotalSavedBytes != lastShownSaved)
                        UiMotion.AnimateScalePulse(LiveSavedBadge);
                    lastShownSaved = update.TotalSavedBytes;
                }
            });

            var result = await App.Services.VideoCompressor.CompressPathsAsync(
                paths,
                outputDirectory,
                options,
                App.Services.ResolveFfmpeg(),
                progress,
                ct);

            foreach (var file in result.Files)
            {
                if (file.Success && !file.KeptOriginal && !string.IsNullOrWhiteSpace(file.OutputPath))
                {
                    await App.Services.Queue.RecordCompressedVideoAsync(
                        file.SourcePath,
                        file.OutputPath,
                        options.ReplaceOriginal,
                        file.FinalBytes,
                        file.Message);
                }
            }

            ApplySummary(result);
            if (result.Files.Count > 0)
            {
                ResultsList.ItemsSource = result.Files.Select(ToRow).ToArray();
                UiMotion.SetVisibilityAnimated(ResultsList, true, offsetY: 6, revealMs: 210);
            }
            dialog.PrimaryButtonText = result.CompressedCount > 0 ? "打开输出目录" : "";
            needsComponent = result.FailureCount > 0 && result.SuccessCount == 0 &&
                result.Files.Any(f => f.Message.Contains("FFmpeg", StringComparison.OrdinalIgnoreCase));
        }
        catch (BiliException ex)
        {
            needsComponent = ex.Kind == BiliErrorKind.AudioComponent && !ct.IsCancellationRequested;
            SummaryTitle.Text = "无法开始压缩";
            SummaryDetail.Text = ex.Message;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            SummaryTitle.Text = "已取消压缩";
            SummaryDetail.Text = "已完成的文件已保留，未完成临时文件已清理。";
        }
        catch (Exception)
        {
            SummaryTitle.Text = "处理失败";
            SummaryDetail.Text = "请检查视频文件或输出目录权限后重试。";
        }
        finally
        {
            isRunning = false;
            isComplete = !needsComponent;
            UiMotion.SetVisibilityAnimated(ProgressPanel, false, offsetY: -4, hideMs: 130);
            UiMotion.SetVisibilityAnimated(SummaryCard, true, offsetY: 6, revealMs: 220);
            if (needsComponent)
            {
                UiMotion.SetVisibilityAnimated(OptionsPanel, true, offsetY: -4, revealMs: 190);
                dialog.PrimaryButtonText = "开始压缩";
                dialog.SecondaryButtonText = "打开组件管理";
            }
            else
            {
                if (dialog.PrimaryButtonText == "开始压缩") dialog.PrimaryButtonText = "";
                dialog.CloseButtonText = "关闭";
            }
            dialog.IsPrimaryButtonEnabled = true;
            dialog.DefaultButton = ContentDialogButton.Close;
        }
    }

    private void ApplySummary(LocalVideoCompressBatchResult result)
    {
        if (!result.Canceled && result.Files.Count == 0)
        {
            SummaryTitle.Text = "未找到可压缩的视频文件";
            SummaryDetail.Text = "支持 MP4、MOV、MKV、WebM、FLV、AVI 等常见视频格式。";
            return;
        }

        var prefix = result.Canceled ? "已取消 · " : "";
        if (result.TotalSavedBytes > 0 && result.TotalOriginalBytes > 0)
        {
            var pct = result.TotalSavedBytes * 100.0 / result.TotalOriginalBytes;
            SummaryTitle.Text = $"{prefix}共节省 {MediaSize.Format(result.TotalSavedBytes)}（缩减 {pct:F1}%）";
        }
        else if (result.KeptOriginalCount > 0 && result.FailureCount == 0)
        {
            SummaryTitle.Text = $"{prefix}原视频已足够紧凑，全部保留原画质";
        }
        else
        {
            SummaryTitle.Text = $"{prefix}压缩处理完成";
        }

        var parts = new List<string>();
        if (result.CompressedCount > 0) parts.Add($"成功压缩 {result.CompressedCount} 个");
        if (result.KeptOriginalCount > 0) parts.Add($"无需重压 {result.KeptOriginalCount} 个");
        if (result.FailureCount > 0) parts.Add($"失败 {result.FailureCount} 个");
        if (result.TotalOriginalBytes > 0)
            parts.Add($"总计 {MediaSize.Format(result.TotalOriginalBytes)} → {MediaSize.Format(result.TotalFinalBytes)}");
        SummaryDetail.Text = string.Join(" · ", parts);
    }

    private static LocalVideoCompressRow ToRow(LocalVideoCompressFileResult file)
    {
        var name = DisplayName(file.SourcePath);
        return new(name, file.SourcePath, file.Message);
    }

    private static string DisplayName(string path)
    {
        var name = Path.GetFileName(Path.TrimEndingDirectorySeparator(path));
        return string.IsNullOrEmpty(name) ? path : name;
    }
}
