using BiliDownload.Core;
using BiliDownload_Windows.Services;
using System.ComponentModel;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;

namespace BiliDownload_Windows.ViewModels;

public sealed class DownloadTaskViewModel(DownloadTaskData data) : INotifyPropertyChanged
{
    private bool isSelected;
    private bool selectionMode;
    private string? coverUrl;
    private BitmapImage? coverImage;
    private long? inspectedFileSizeBytes;

    public DownloadTaskData Data { get; private set; } = data;
    public MediaItem Item => Data.Item;
    public string PartTitle => Item.PartTitle == Item.Title ? "" : Item.PartTitle;
    public Visibility PartTitleVisibility =>
        App.Services.Settings.EffectiveListDensity != "Compact" && !string.IsNullOrWhiteSpace(PartTitle)
            ? Visibility.Visible
            : Visibility.Collapsed;
    private static double DisplayProgress(double value) => double.IsFinite(value) ? Math.Clamp(Math.Round(value, 2), 0, 100) : 0;
    private static int Percent(double value) => double.IsFinite(value) ? (int)Math.Clamp(value, 0, 100) : 0;
    public double Progress => DisplayProgress(Data.Progress);
    public string ProgressText => $"{Percent(Data.Progress)}%";
    public string TransferText => Data.State == DownloadState.Downloading ? DownloadTelemetry.Format(Data.Transfer) ?? "" : "";
    public Visibility TransferVisibility => TransferText.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
    public string Message
    {
        get
        {
            if (!string.IsNullOrWhiteSpace(Data.Message)
                && !string.Equals(Data.Message, Data.State.ToString(), StringComparison.OrdinalIgnoreCase))
            {
                return Data.Message;
            }
            return Data.State switch
            {
                DownloadState.Queued => "等待队列调度…",
                DownloadState.Downloading => "正在下载媒体流…",
                DownloadState.Merging => "正在合并音视频…",
                DownloadState.Paused => "任务已暂停，可随时继续",
                DownloadState.Canceled => "任务已取消",
                DownloadState.Failed => "下载失败，请查看提示或重试",
                _ => Data.Message ?? ""
            };
        }
    }
    public string FileName => Data.FinalFileName ?? Data.OutputFileName ?? (Data.FilePath != null ? Path.GetFileName(Data.FilePath) : "");
    public Visibility FileNameVisibility => string.IsNullOrWhiteSpace(FileName) ? Visibility.Collapsed : Visibility.Visible;
    public string PlatformLabel => Item.ExternalPlatform is { } platform ? ExternalMediaLink.Label(platform) :
        Item.Netease != null ? "网易云" : Item.X != null ? "X" : Item.Music ? "YT Music" : Item.YoutubeId != null ? "YouTube" : "Bilibili";

    public Brush PlatformBadgeBackground => PlatformBrandHelper.ResolveBadge(PlatformLabel).Background;
    public Brush PlatformBadgeForeground => PlatformBrandHelper.ResolveBadge(PlatformLabel).Foreground;
    public Brush PlatformBadgeBorderBrush => PlatformBrandHelper.ResolveBadge(PlatformLabel).BorderBrush;
    public Thickness PlatformBadgeBorderThickness => PlatformBrandHelper.ResolveBadge(PlatformLabel).BorderThickness;

    public bool IsSecondStage => Data.State == DownloadState.Merging;
    public double Stage1Progress => IsSecondStage ? 100.0 : Progress;
    public double Stage2Progress => IsSecondStage ? Progress : 0.0;
    public Visibility Stage2Visibility => IsSecondStage ? Visibility.Visible : Visibility.Collapsed;
    public Brush Stage1Foreground => IsSecondStage
        ? PlatformBrandHelper.ResolveStage1BaseBrush(App.Services.Settings.AccentColor)
        : PlatformBrandHelper.ResolveStage1ActiveBrush(App.Services.Settings.AccentColor);
    public Brush Stage2Foreground => PlatformBrandHelper.ResolveStage2OverlayBrush(App.Services.Settings.AccentColor);

    public string FormatBadgeText
    {
        get
        {
            if (Data.AudioOutput is { } audio)
            {
                if (audio.Mp3Kbps > 0) return $"MP3 {audio.Mp3Kbps}k";
                var codec = audio.Track.Codec?.Trim().ToUpperInvariant();
                return string.IsNullOrWhiteSpace(codec) ? "原音" : $"原音 {codec}";
            }
            if (Item.X is { } x)
            {
                return x.Kind switch
                {
                    "gif" => x.ExportGif || (FileName.EndsWith(".gif", StringComparison.OrdinalIgnoreCase)) ? "GIF" : "MP4 动图",
                    "image" => "图片",
                    "markdown" => "正文",
                    _ => Data.Quality > 0 ? $"{Data.Quality}p" : "视频"
                };
            }
            if (Data.Quality <= 0) return "";
            if (Item.UsesBridge) return $"{Data.Quality}p";
            return Data.Quality switch
            {
                127 => "8K",
                126 => "杜比视界",
                125 => "HDR",
                120 => "4K",
                116 => "1080P60",
                112 => "1080P+",
                80 => "1080P",
                64 => "720P",
                32 => "480P",
                16 => "360P",
                _ => Data.Quality >= 240 ? $"{Data.Quality}p" : ""
            };
        }
    }

    public Visibility FormatBadgeVisibility => string.IsNullOrWhiteSpace(FormatBadgeText) ? Visibility.Collapsed : Visibility.Visible;

    public string StateLabel => Data.State switch
    {
        DownloadState.Queued => "等待中",
        DownloadState.Downloading => "下载中",
        DownloadState.Merging => Data.AudioOutput == null ? "合并中" : "处理中",
        DownloadState.Paused => "已暂停",
        DownloadState.Completed when FileStatus == CompletedFileStatus.Missing => "已删除",
        DownloadState.Completed => "已完成",
        DownloadState.Failed => "失败",
        DownloadState.Canceled => "已取消",
        _ => Data.State.ToString()
    };

    public bool IsSelected
    {
        get => isSelected;
        set
        {
            if (isSelected == value) return;
            isSelected = value;
            RefreshSelectionAppearance();
            SelectionChanged?.Invoke(this, EventArgs.Empty);
        }
    }

    public event EventHandler? SelectionChanged;

    private bool ShowSelectionIndicator => selectionMode && Data.State == DownloadState.Completed;
    private bool HighlightSelection => ShowSelectionIndicator && isSelected;

    public Visibility SelectionIndicatorVisibility => ShowSelectionIndicator ? Visibility.Visible : Visibility.Collapsed;
    public Visibility SelectionGlyphVisibility => HighlightSelection ? Visibility.Visible : Visibility.Collapsed;
    public string SelectionItemStatus => ShowSelectionIndicator ? (isSelected ? "已选中" : "未选中") : "";
    public Brush SelectionIndicatorBackground => ResolveBrush(HighlightSelection ? "AccentFillColorDefaultBrush" : "SaltSubCardBackgroundBrush");
    public Brush SelectionIndicatorBorderBrush => ResolveBrush(HighlightSelection ? "AccentFillColorDefaultBrush" : "ControlStrokeColorDefaultBrush");
    public Brush CardBackground => ResolveBrush(HighlightSelection ? "SaltAccentSoftBackgroundBrush" : "SaltCardBackgroundBrush");
    public Brush CardBorderBrush => ResolveBrush(HighlightSelection ? "AccentFillColorDefaultBrush" : "CardStrokeColorDefaultBrush");

    public void SetSelectionMode(bool enabled)
    {
        if (selectionMode == enabled) return;
        selectionMode = enabled;
        if (!enabled) isSelected = false;
        PropertyChanged?.Invoke(this, new(nameof(SelectionIndicatorVisibility)));
        RefreshSelectionAppearance();
    }

    private void RefreshSelectionAppearance()
    {
        PropertyChanged?.Invoke(this, new(nameof(IsSelected)));
        PropertyChanged?.Invoke(this, new(nameof(SelectionItemStatus)));
        PropertyChanged?.Invoke(this, new(nameof(SelectionGlyphVisibility)));
        RefreshSelectionBrushes();
    }

    private void RefreshSelectionBrushes()
    {
        PropertyChanged?.Invoke(this, new(nameof(SelectionIndicatorBackground)));
        PropertyChanged?.Invoke(this, new(nameof(SelectionIndicatorBorderBrush)));
        PropertyChanged?.Invoke(this, new(nameof(CardBackground)));
        PropertyChanged?.Invoke(this, new(nameof(CardBorderBrush)));
    }

    public Thickness CardPadding => App.Services.Settings.EffectiveListDensity switch
    {
        "Compact" => new Thickness(12, 10, 12, 10),
        "Comfortable" => new Thickness(18, 15, 18, 15),
        _ => new Thickness(15, 12, 15, 12)
    };

    public double CoverWidth => App.Services.Settings.EffectiveListDensity switch
    {
        "Compact" => 68,
        "Comfortable" => 100,
        _ => 84
    };

    public double CoverHeight => App.Services.Settings.EffectiveListDensity switch
    {
        "Compact" => 42,
        "Comfortable" => 62,
        _ => 52
    };

    public double CardSpacing => App.Services.Settings.EffectiveListDensity switch
    {
        "Compact" => 7,
        "Comfortable" => 12,
        _ => 9
    };

    public int TitleMaxLines => App.Services.Settings.EffectiveListDensity switch
    {
        "Compact" => 1,
        "Comfortable" => 3,
        _ => 2
    };

    public Visibility MessageVisibility => Data.State == DownloadState.Completed ? Visibility.Collapsed : Visibility.Visible;
    public Visibility DividerVisibility => App.Services.Settings.EffectiveListDensity == "Compact" ? Visibility.Collapsed : Visibility.Visible;

    public BitmapImage? CoverImage
    {
        get
        {
            var url = Item.Cover;
            if (string.Equals(url, coverUrl, StringComparison.Ordinal)) return coverImage;

            coverUrl = url;
            if (string.IsNullOrWhiteSpace(url)) return coverImage = null;
            var normalized = url.StartsWith("//", StringComparison.Ordinal) ? "https:" + url : url;
            return coverImage = Uri.TryCreate(normalized, UriKind.Absolute, out var uri) ? new BitmapImage(uri) : null;
        }
    }

    public Brush StateBadgeBackground => ResolveBrush(Data.State switch
    {
        DownloadState.Completed when FileStatus == CompletedFileStatus.Missing => "SystemFillColorCriticalBackgroundBrush",
        DownloadState.Completed => "SystemFillColorSuccessBackgroundBrush",
        DownloadState.Failed => "SystemFillColorCriticalBackgroundBrush",
        DownloadState.Paused => "SystemFillColorCautionBackgroundBrush",
        DownloadState.Downloading or DownloadState.Merging => "SystemFillColorAttentionBackgroundBrush",
        _ => "SystemFillColorNeutralBackgroundBrush"
    });

    public Brush StateBadgeForeground => ResolveBrush(Data.State switch
    {
        DownloadState.Completed when FileStatus == CompletedFileStatus.Missing => "SystemFillColorCriticalBrush",
        DownloadState.Completed => "SystemFillColorSuccessBrush",
        DownloadState.Failed => "SystemFillColorCriticalBrush",
        DownloadState.Paused => "SystemFillColorCautionBrush",
        DownloadState.Downloading or DownloadState.Merging => "SystemFillColorAttentionBrush",
        _ => "SystemFillColorNeutralBrush"
    });

    public Brush MessageForeground => ResolveBrush(Data.State == DownloadState.Failed
        ? "SystemFillColorCriticalBrush"
        : "RadixSecondaryTextBrush");

    public Visibility ProgressVisibility => Data.State == DownloadState.Completed ? Visibility.Collapsed : Visibility.Visible;

    public bool CanPause => Data.State is DownloadState.Queued or DownloadState.Downloading or DownloadState.Merging;
    public bool CanResume => Data.State is DownloadState.Paused or DownloadState.Failed;
    public bool CanCancel => Data.State is not (DownloadState.Completed or DownloadState.Canceled);
    public CompletedFileStatus FileStatus { get; private set; }
    public long? EffectiveFileSizeBytes
    {
        get
        {
            if (inspectedFileSizeBytes is > 0) return inspectedFileSizeBytes;
            var stored = (Data.FileSizeBytes is > 0 ? Data.FileSizeBytes.Value : 0L)
                + (Data.DanmakuFileSizeBytes is > 0 ? Data.DanmakuFileSizeBytes.Value : 0L);
            return stored > 0 ? stored : null;
        }
    }
    public string FileSizeText => EffectiveFileSizeBytes is > 0 ? MediaSize.Format(EffectiveFileSizeBytes.Value) : "";
    public Visibility FileSizeVisibility => Data.State == DownloadState.Completed && FileSizeText.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
    public Windows.UI.Text.TextDecorations FileSizeDecorations => FileStatus == CompletedFileStatus.Missing
        ? Windows.UI.Text.TextDecorations.Strikethrough
        : Windows.UI.Text.TextDecorations.None;
    public double FileSizeOpacity => FileStatus == CompletedFileStatus.Missing ? 0.54 : 0.85;
    public bool CanUseFile => Data.State == DownloadState.Completed && FileStatus != CompletedFileStatus.Missing;
    public Visibility PauseVisibility => CanPause ? Visibility.Visible : Visibility.Collapsed;
    public Visibility ResumeVisibility => CanResume ? Visibility.Visible : Visibility.Collapsed;
    public Visibility CancelVisibility => CanCancel ? Visibility.Visible : Visibility.Collapsed;
    public Visibility FileVisibility => CanUseFile ? Visibility.Visible : Visibility.Collapsed;
    public Visibility PostBurnDanmakuVisibility =>
        CanUseFile && Item.Cid > 0 && !Item.UsesBridge && Item.Netease == null && Item.X == null && Data.AudioOutput == null
            ? Visibility.Visible
            : Visibility.Collapsed;
    public Visibility MissingFileVisibility => Data.State == DownloadState.Completed && FileStatus == CompletedFileStatus.Missing
        ? Visibility.Visible
        : Visibility.Collapsed;
    public string OpenLabel => Item.X?.Kind is "image" or "markdown" || Item.X?.ExportGif == true ? "打开文件" : "播放";
    public string ReparseLabel => Data.AudioOutput != null || Item.X == null && Item.ExternalPlatform == null ? "重选音轨" : "重新解析";
    public string EngineSettingsLabel => Data.FailureKind switch
    {
        BiliErrorKind.XSession => "登录 X",
        BiliErrorKind.YoutubeSession => "登录 YouTube",
        BiliErrorKind.XComponent => "下载组件",
        _ => Item.ExternalPlatform != null ? "下载组件" : "YouTube 设置"
    };
    public Visibility YoutubeVisibility => Data.State == DownloadState.Failed && Data.FailureKind is BiliErrorKind.YoutubeComponent or BiliErrorKind.YoutubeSession or BiliErrorKind.XComponent or BiliErrorKind.XSession ? Visibility.Visible : Visibility.Collapsed;
    public Visibility AudioComponentVisibility => Data.State == DownloadState.Failed && Data.FailureKind == BiliErrorKind.AudioComponent ? Visibility.Visible : Visibility.Collapsed;
    public Visibility TrackChangedVisibility => Data.State == DownloadState.Failed && Data.FailureKind == BiliErrorKind.TrackChanged ? Visibility.Visible : Visibility.Collapsed;
    public string LoginLabel => Data.FailureKind == BiliErrorKind.NeteaseSession ? "登录网易云音乐" : "登录 B 站";
    public Visibility LoginVisibility => Data.State == DownloadState.Failed && AuthRecovery.NeedsLogin(Data.FailureKind, Data.FailureKind == BiliErrorKind.NeteaseSession ? App.Services.Netease.SessionState : App.Services.Bili.SessionState) ? Visibility.Visible : Visibility.Collapsed;

    public event PropertyChangedEventHandler? PropertyChanged;

    public void Update(DownloadTaskData value)
    {
        var previous = Data;
        if (previous == value) return;
        Data = value;
        if (previous.State != value.State || previous.FilePath != value.FilePath)
        {
            FileStatus = CompletedFileStatus.Unknown;
            inspectedFileSizeBytes = null;
        }
        if ((previous with { Progress = value.Progress, Transfer = value.Transfer, Message = value.Message }) != value)
        {
            PropertyChanged?.Invoke(this, new(null));
            return;
        }
        if (previous.Message != value.Message)
            PropertyChanged?.Invoke(this, new(nameof(Message)));
        if (DisplayProgress(previous.Progress) != Progress)
        {
            PropertyChanged?.Invoke(this, new(nameof(Progress)));
            PropertyChanged?.Invoke(this, new(nameof(Stage1Progress)));
            PropertyChanged?.Invoke(this, new(nameof(Stage2Progress)));
        }
        if (Percent(previous.Progress) != Percent(value.Progress))
            PropertyChanged?.Invoke(this, new(nameof(ProgressText)));
        if (value.State == DownloadState.Downloading && previous.Transfer != value.Transfer)
        {
            var before = DownloadTelemetry.Format(previous.Transfer) ?? "";
            var after = TransferText;
            if (before != after) PropertyChanged?.Invoke(this, new(nameof(TransferText)));
            if ((before.Length == 0) != (after.Length == 0)) PropertyChanged?.Invoke(this, new(nameof(TransferVisibility)));
        }
    }

    public void UpdateFileStatus(string? path, CompletedFileStatus status) =>
        UpdateFileInspection(path, status, null);

    public void UpdateFileInspection(string? path, CompletedFileStatus status, long? sizeBytes)
    {
        if (Data.State != DownloadState.Completed || Data.FilePath != path) return;
        var statusChanged = FileStatus != status;
        var effectiveNewSize = sizeBytes is > 0 ? sizeBytes : inspectedFileSizeBytes;
        var sizeChanged = inspectedFileSizeBytes != effectiveNewSize;
        if (!statusChanged && !sizeChanged) return;
        FileStatus = status;
        inspectedFileSizeBytes = effectiveNewSize;
        if (statusChanged)
        {
            PropertyChanged?.Invoke(this, new(nameof(StateLabel)));
            PropertyChanged?.Invoke(this, new(nameof(StateBadgeBackground)));
            PropertyChanged?.Invoke(this, new(nameof(StateBadgeForeground)));
            PropertyChanged?.Invoke(this, new(nameof(FileVisibility)));
            PropertyChanged?.Invoke(this, new(nameof(PostBurnDanmakuVisibility)));
            PropertyChanged?.Invoke(this, new(nameof(MissingFileVisibility)));
            PropertyChanged?.Invoke(this, new(nameof(FileSizeDecorations)));
            PropertyChanged?.Invoke(this, new(nameof(FileSizeOpacity)));
        }
        if (sizeChanged)
        {
            PropertyChanged?.Invoke(this, new(nameof(EffectiveFileSizeBytes)));
            PropertyChanged?.Invoke(this, new(nameof(FileSizeText)));
            PropertyChanged?.Invoke(this, new(nameof(FileSizeVisibility)));
        }
    }

    public void RefreshTheme()
    {
        PropertyChanged?.Invoke(this, new(nameof(StateBadgeBackground)));
        PropertyChanged?.Invoke(this, new(nameof(StateBadgeForeground)));
        PropertyChanged?.Invoke(this, new(nameof(MessageForeground)));
        PropertyChanged?.Invoke(this, new(nameof(PlatformBadgeBackground)));
        PropertyChanged?.Invoke(this, new(nameof(PlatformBadgeForeground)));
        PropertyChanged?.Invoke(this, new(nameof(PlatformBadgeBorderBrush)));
        PropertyChanged?.Invoke(this, new(nameof(PlatformBadgeBorderThickness)));
        PropertyChanged?.Invoke(this, new(nameof(Stage1Foreground)));
        PropertyChanged?.Invoke(this, new(nameof(Stage2Foreground)));
        RefreshSelectionBrushes();
    }
    public void RefreshDensity() => PropertyChanged?.Invoke(this, new(null));

    private static Brush ResolveBrush(string key)
    {
        var radix = Application.Current.Resources.MergedDictionaries
            .FirstOrDefault(d => d.Source?.OriginalString.EndsWith("RadixTheme.xaml", StringComparison.OrdinalIgnoreCase) == true);
        if (radix != null)
        {
            var isLight = App.Main?.Content is FrameworkElement fe &&
                (fe.RequestedTheme == ElementTheme.Light || (fe.RequestedTheme == ElementTheme.Default && fe.ActualTheme == ElementTheme.Light));
            var themeKey = isLight ? "Light" : "Default";
            if (radix.ThemeDictionaries.TryGetValue(themeKey, out var dictObj) && dictObj is ResourceDictionary dict && dict.TryGetValue(key, out var themed) && themed is Brush b)
                return b;
        }
        return new SolidColorBrush(Microsoft.UI.Colors.Gray);
    }
}
