using BiliDownload.Core;
using BiliDownload_Windows.Services;
using System.ComponentModel;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;

namespace BiliDownload_Windows.ViewModels;

public sealed class RecycleBinItemViewModel(RecycledTaskData data, int autoDeleteDays) : INotifyPropertyChanged
{
    private bool isSelected;
    private bool selectionMode;
    private string? coverUrl;
    private BitmapImage? coverImage;
    private int retentionDays = autoDeleteDays;
    private long? inspectedFileSizeBytes;

    public RecycledTaskData Data { get; private set; } = data;
    public DownloadTaskData Task => Data.Task;
    public MediaItem Item => Task.Item;
    public Guid Id => Task.Id;

    public string FileName => Task.FinalFileName ?? Task.OutputFileName ?? (Task.FilePath != null ? Path.GetFileName(Task.FilePath) : "");
    public string DeletedSummary
    {
        get
        {
            var deleted = RecycleBinPolicy.FormatDeletedAt(Data.DeletedAt, DateTimeOffset.UtcNow);
            return string.IsNullOrWhiteSpace(FileName) ? deleted : $"{deleted} · {FileName}";
        }
    }

    public string PlatformLabel => Item.ExternalPlatform is { } platform ? ExternalMediaLink.Label(platform) :
        Item.Netease != null ? "网易云" : Item.X != null ? "X" : Item.Music ? "YT Music" : Item.YoutubeId != null ? "YouTube" : "Bilibili";

    public Brush PlatformBadgeBackground => PlatformBrandHelper.ResolveBadge(PlatformLabel).Background;
    public Brush PlatformBadgeForeground => PlatformBrandHelper.ResolveBadge(PlatformLabel).Foreground;
    public Brush PlatformBadgeBorderBrush => PlatformBrandHelper.ResolveBadge(PlatformLabel).BorderBrush;
    public Thickness PlatformBadgeBorderThickness => PlatformBrandHelper.ResolveBadge(PlatformLabel).BorderThickness;

    public CompletedFileStatus FileStatus { get; private set; } = CompletedFileStatus.Unknown;
    public long? EffectiveFileSizeBytes
    {
        get
        {
            if (inspectedFileSizeBytes is > 0) return inspectedFileSizeBytes;
            var stored = (Task.FileSizeBytes is > 0 ? Task.FileSizeBytes.Value : 0L)
                + (Task.DanmakuFileSizeBytes is > 0 ? Task.DanmakuFileSizeBytes.Value : 0L);
            return stored > 0 ? stored : null;
        }
    }
    public string FileSizeText => EffectiveFileSizeBytes is > 0 ? MediaSize.Format(EffectiveFileSizeBytes.Value) : "";
    public Visibility FileSizeVisibility => FileSizeText.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
    public Windows.UI.Text.TextDecorations FileSizeDecorations => FileStatus == CompletedFileStatus.Missing
        ? Windows.UI.Text.TextDecorations.Strikethrough
        : Windows.UI.Text.TextDecorations.None;
    public double FileSizeOpacity => FileStatus == CompletedFileStatus.Missing ? 0.54 : 0.85;

    public string FileStateLabel => FileStatus == CompletedFileStatus.Missing ? "已删除" : "文件保留";
    public Brush FileStateBackground => ResolveBrush(FileStatus == CompletedFileStatus.Missing
        ? "SystemFillColorCriticalBackgroundBrush" : "SystemFillColorSuccessBackgroundBrush");
    public Brush FileStateForeground => ResolveBrush(FileStatus == CompletedFileStatus.Missing
        ? "SystemFillColorCriticalBrush" : "SystemFillColorSuccessBrush");

    private int? RemainingDays => RecycleBinPolicy.RemainingDays(Data.DeletedAt, retentionDays, DateTimeOffset.UtcNow);
    public Visibility RemainingVisibility => RemainingDays != null ? Visibility.Visible : Visibility.Collapsed;
    public string RemainingLabel => RemainingDays is { } days ? (days <= 0 ? "即将清理" : $"剩余 {days} 天") : "";
    public Brush RemainingBackground => ResolveBrush(RemainingDays is <= 2
        ? "SystemFillColorCautionBackgroundBrush" : "SaltSubCardBackgroundBrush");
    public Brush RemainingForeground => ResolveBrush(RemainingDays is <= 2
        ? "SystemFillColorCautionBrush" : "RadixSecondaryTextBrush");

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

    public Visibility SelectionIndicatorVisibility => selectionMode ? Visibility.Visible : Visibility.Collapsed;
    public Visibility SelectionGlyphVisibility => selectionMode && isSelected ? Visibility.Visible : Visibility.Collapsed;
    public Visibility ActionsVisibility => selectionMode ? Visibility.Collapsed : Visibility.Visible;
    public string SelectionItemStatus => selectionMode ? (isSelected ? "已选中" : "未选中") : "";
    public Brush SelectionIndicatorBackground => ResolveBrush(selectionMode && isSelected ? "AccentFillColorDefaultBrush" : "SaltSubCardBackgroundBrush");
    public Brush SelectionIndicatorBorderBrush => ResolveBrush(selectionMode && isSelected ? "AccentFillColorDefaultBrush" : "ControlStrokeColorDefaultBrush");
    public Brush CardBackground => ResolveBrush(selectionMode && isSelected ? "SaltAccentSoftBackgroundBrush" : "SaltCardBackgroundBrush");
    public Brush CardBorderBrush => ResolveBrush(selectionMode && isSelected ? "AccentFillColorDefaultBrush" : "CardStrokeColorDefaultBrush");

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

    public event PropertyChangedEventHandler? PropertyChanged;

    public void SetSelectionMode(bool enabled)
    {
        if (selectionMode == enabled) return;
        selectionMode = enabled;
        if (!enabled) isSelected = false;
        PropertyChanged?.Invoke(this, new(nameof(SelectionIndicatorVisibility)));
        PropertyChanged?.Invoke(this, new(nameof(ActionsVisibility)));
        RefreshSelectionAppearance();
    }

    public void Update(RecycledTaskData value, int autoDeleteDays)
    {
        Data = value;
        retentionDays = autoDeleteDays;
        PropertyChanged?.Invoke(this, new(null));
    }

    public void UpdateFileStatus(string? path, CompletedFileStatus status) =>
        UpdateFileInspection(path, status, null);

    public void UpdateFileInspection(string? path, CompletedFileStatus status, long? sizeBytes)
    {
        if (Task.FilePath != path) return;
        var statusChanged = FileStatus != status;
        var effectiveNewSize = sizeBytes is > 0 ? sizeBytes : inspectedFileSizeBytes;
        var sizeChanged = inspectedFileSizeBytes != effectiveNewSize;
        if (!statusChanged && !sizeChanged) return;
        FileStatus = status;
        inspectedFileSizeBytes = effectiveNewSize;
        if (statusChanged)
        {
            PropertyChanged?.Invoke(this, new(nameof(FileStateLabel)));
            PropertyChanged?.Invoke(this, new(nameof(FileStateBackground)));
            PropertyChanged?.Invoke(this, new(nameof(FileStateForeground)));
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
        PropertyChanged?.Invoke(this, new(nameof(FileStateBackground)));
        PropertyChanged?.Invoke(this, new(nameof(FileStateForeground)));
        PropertyChanged?.Invoke(this, new(nameof(RemainingBackground)));
        PropertyChanged?.Invoke(this, new(nameof(RemainingForeground)));
        RefreshSelectionBrushes();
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

    private static Brush ResolveBrush(string key)
    {
        var resources = Application.Current.Resources;
        if (resources.TryGetValue(key, out var value) && value is Brush brush) return brush;
        return new SolidColorBrush(Microsoft.UI.Colors.Transparent);
    }
}
