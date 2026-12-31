using BiliDownload.Core;
using BiliDownload_Windows.Controls;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Microsoft.UI.Xaml.Navigation;
using Windows.ApplicationModel.DataTransfer;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage : Page
{
    private CancellationTokenSource? parsing;
    private string? inFlightParseKey;
    private string? lastInput;
    private string? activeParsedKey;
    private string? downloadedParsedKey;
    private bool clipboardMode;
    private bool suppressQuickDisarmOnInput;
    private bool guideExpanded = true;
    private readonly Dictionary<string, string> names = new();
    private MediaItem[] resolvedItems = [];
    private CancellationTokenSource? estimating, paging;
    private bool needsEstimate, pageInactive;
    private readonly Queue<PlaylistCursor> pages = new();
    private string? videoQualityReference, neteaseQualityReference;
    private bool updatingQuality;
    private bool youtubeRecovery, audioRecovery, xAccountRecovery, youtubeSessionRecovery, neteaseSessionRecovery, bandcampVerifyRecovery;
    private BiliErrorKind? recoveryKind;
    private CancellationTokenSource? noticeCts;
    private int sessionRevision;
    private SessionState observedBiliState = SessionState.Guest;
    private SessionState observedNeteaseState = SessionState.Guest;
    private NetworkSettings observedNetwork = App.Services.Settings.EffectiveNetwork;
    private bool lastParseFailed;
    private bool preparingDownloads;

    private sealed record ParsedCacheEntry(
        MediaItem[] Items,
        string[] DefaultSelectedIds,
        PlaylistCursor[] Pages,
        Dictionary<string, IReadOnlyList<MediaVariant>> Estimates,
        Dictionary<string, IReadOnlyList<AudioTrack>> AudioTracks,
        DateTime CachedAtUtc,
        int SessionRevision);

    private readonly Dictionary<string, ParsedCacheEntry> parseCache = new(StringComparer.Ordinal);
    private readonly LinkedList<string> parseCacheOrder = new();
    private static readonly TimeSpan ParseCacheTtl = TimeSpan.FromMinutes(10);
    private const int ParseCacheCapacity = 12;

    private string CanonicalParseKey(string raw)
    {
        var lines = raw.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        var body = lines.Length > 0 ? string.Join("\n", lines) : raw.Trim();
        return $"{App.Services.Settings.ExpandRelatedItems}|{body}";
    }

    private void SyncSessionRevision()
    {
        var currentBili = App.Services.Bili.SessionState;
        var currentNetease = App.Services.Netease.SessionState;
        if (currentBili != observedBiliState || currentNetease != observedNeteaseState ||
            observedNetwork != App.Services.Settings.EffectiveNetwork)
            InvalidateParseCache();
    }

    private void InvalidateParseCache()
    {
        observedBiliState = App.Services.Bili.SessionState;
        observedNeteaseState = App.Services.Netease.SessionState;
        observedNetwork = App.Services.Settings.EffectiveNetwork;
        sessionRevision++;
        parseCache.Clear();
        parseCacheOrder.Clear();
    }

    private void PutParseCache(string key, ParsedCacheEntry entry)
    {
        parseCache[key] = entry;
        parseCacheOrder.Remove(key);
        parseCacheOrder.AddLast(key);
        while (parseCacheOrder.Count > ParseCacheCapacity && parseCacheOrder.First is { } oldest)
        {
            parseCacheOrder.RemoveFirst();
            parseCache.Remove(oldest.Value);
        }
    }

    private void SyncActiveCacheSnapshot()
    {
        if (activeParsedKey is null || !parseCache.TryGetValue(activeParsedKey, out var current)) return;
        PutParseCache(activeParsedKey, current with
        {
            Items = resolvedItems,
            Pages = pages.ToArray(),
            Estimates = new Dictionary<string, IReadOnlyList<MediaVariant>>(estimates),
            AudioTracks = new Dictionary<string, IReadOnlyList<AudioTrack>>(audioTracks),
        });
    }

    public async Task ReparseAsync(string url, bool audio, bool forceRefresh = false)
    {
        SetSearchMode(false);
        LinkInput.Text = url;
        await ParseAsync(false, preserveSelection: !forceRefresh, forceRefresh: forceRefresh);
        if (audio && !searchMode) ModeBox.SelectedIndex = 2;
    }

    internal Task ParseDroppedTextAsync(string text)
    {
        CancelPending();
        return ReparseAsync(text, false);
    }

    private readonly Dictionary<string, IReadOnlyList<MediaVariant>> estimates = new();
    private readonly Dictionary<string, IReadOnlyList<AudioTrack>> audioTracks = new();
    private readonly Dictionary<string, string> trackIds = new();
    private static bool AudioOnly(MediaItem item) => item.Netease != null || item.IsExternalAudioItem;
    private bool AudioMode(MediaItem item) => !item.IsExternalDirectMedia && (AudioOnly(item) ||
        (item.X == null || item.X.HasAudio && item.X.Kind == "video") &&
        (ModeBox.SelectedIndex == 2 || ModeBox.SelectedIndex <= 0 && item.Music));
    private bool VideoQuality(MediaItem item) => !item.IsExternalDirectMedia && !AudioMode(item) && (item.X == null || item.X.Kind == "video");
    private string Extension(MediaItem item) => item.IsExternalDirectMedia
        ? item.ExternalExtension ?? (item.IsExternalUgoira ? ".gif" : ".jpg")
        : AudioMode(item)
            ? Rate > 0 ? ".mp3" : item.Netease != null ? NeteaseQuality.ExtensionFor(NeteaseCode(item)) : Pick(item)?.Extension ?? ".m4a"
            : item.X?.Kind == "gif" && gifExports.Contains(item.Id) ? ".gif" : item.X?.Extension ?? ".mp4";
    private readonly HashSet<string> gifExports = new();
    private int Rate => ExportBox.SelectedIndex == 1 ? RateBox.SelectedIndex switch { 1 => 192, 2 => 128, _ => 320 } : 0;
    private AudioTrack? Pick(MediaItem item) => audioTracks.TryGetValue(item.Id, out var list)
        ? SelectTrack(list, trackIds.GetValueOrDefault(item.Id)) : null;
    private static AudioTrack? SelectTrack(IReadOnlyList<AudioTrack> tracks, string? id) =>
        tracks.FirstOrDefault(t => t.Id == id) ?? tracks.FirstOrDefault();
    private int NeteaseCode(MediaItem item)
    {
        var requested = (NeteaseQualityBox.SelectedItem as MediaVariant)?.Quality ?? NeteaseQuality.DefaultCode(item);
        var variants = NeteaseQuality.Variants(item);
        return (variants.Where(v => v.Quality <= requested).MaxBy(v => v.Quality) ?? variants.MinBy(v => v.Quality))!.Quality;
    }
    private sealed record AudioSelection(int? NeteaseCode, string? TrackId, int Mp3Kbps);
    private AudioSelection CaptureAudio(MediaItem item) =>
        new(item.Netease != null ? NeteaseCode(item) : null, trackIds.GetValueOrDefault(item.Id), Rate);

    private async Task<AudioOutput> AudioForAsync(MediaItem item, AudioSelection selection, CancellationToken ct)
    {
        if (selection.NeteaseCode is { } code)
            return new(NeteaseQuality.TrackFor(item, code), selection.Mp3Kbps);
        if (!audioTracks.TryGetValue(item.Id, out var tracks))
        {
            tracks = await App.Services.Media.AudioAsync(item, ct);
            ct.ThrowIfCancellationRequested();
            audioTracks[item.Id] = tracks;
        }
        return new(SelectTrack(tracks, selection.TrackId) ?? throw new BiliException("当前没有可用音轨。"), selection.Mp3Kbps);
    }

    private string NameFor(MediaItem item)
    {
        if (AudioMode(item))
        {
            int? quality = item.Netease != null ? NeteaseCode(item) : null;
            var track = quality is { } code ? NeteaseQuality.TrackFor(item, code) : Pick(item);
            var audio = track == null ? null : new AudioOutput(track, Rate);
            return NameFor(item, audio?.Extension ?? (Rate > 0 ? ".mp3" : ".m4a"), quality, audio);
        }

        var videoQuality = VideoQuality(item) && QualityBox.SelectedItem is MediaVariant limit &&
            estimates.TryGetValue(item.Id, out var variants) ? AtMost(variants, limit, item)?.Quality : null;
        return NameFor(item, Extension(item), videoQuality);
    }

    private string NameFor(MediaItem item, string extension, int? quality, AudioOutput? audio = null) =>
        FileNaming.Render(item, App.Services.Settings.FileNameTemplate, names.GetValueOrDefault(item.Id), extension, quality, audio);

    private void GifFormat_Click(object sender, RoutedEventArgs e)
    {
        var button = (Button)sender;
        var id = (string)button.Tag;
        var menu = new MenuFlyout();
        foreach (var gif in new[] { false, true })
        {
            var option = new ToggleMenuFlyoutItem { Text = gif ? "GIF" : "原始 MP4", IsChecked = gifExports.Contains(id) == gif };
            option.Click += (_, _) => {
                if (gif) gifExports.Add(id); else gifExports.Remove(id);
                Estimate_Changed(this, null!);
            };
            menu.Items.Add(option);
        }
        menu.ShowAt(button);
    }

    private async void Track_Click(object sender, RoutedEventArgs e)
    {
        var button = (Button)sender; var item = resolvedItems.First(i => i.Id == (string)button.Tag);
        try
        {
            await AudioForAsync(item, CaptureAudio(item), CancellationToken.None);
            if (!IsLoaded || !audioTracks.TryGetValue(item.Id, out var tracks)) return;
            var menu = new MenuFlyout();
            void Add(string label, string? id)
            {
                var option = new ToggleMenuFlyoutItem { Text = label, IsChecked = trackIds.GetValueOrDefault(item.Id) == id };
                option.Click += (_, _) => { if (id == null) trackIds.Remove(item.Id); else trackIds[item.Id] = id; Estimate_Changed(this, null!); }; menu.Items.Add(option);
            }
            Add("自动最高", null); foreach (var track in tracks) Add(track.Label, track.Id); menu.ShowAt(button);
        }
        catch (Exception ex) { Recovery(ex); Show(ex.Message, InfoBarSeverity.Warning); }
    }

    private void AssetChoice_Click(object sender, RoutedEventArgs e)
    {
        var button = (Button)sender;
        if (button.Tag is not ResultRow row || row.AssetOptions.Count <= 1) return;
        var menu = new MenuFlyout();
        foreach (var optionItem in row.AssetOptions)
        {
            var label = ResultRow.FormatAssetOptionLabel(optionItem);
            var menuItem = new ToggleMenuFlyoutItem { Text = label, IsChecked = row.IsAssetSelected(optionItem.Id) };
            menuItem.Click += (_, _) =>
            {
                var hasAny = row.ToggleAsset(optionItem, NameFor);
                if (hasAny)
                {
                    if (!Results.SelectedItems.Contains(row)) Results.SelectedItems.Add(row);
                }
                else
                {
                    Results.SelectedItems.Remove(row);
                }
                Estimate_Changed(this, null!);
            };
            menu.Items.Add(menuItem);
        }
        menu.Items.Add(new MenuFlyoutSeparator());
        var selectAll = new MenuFlyoutItem { Text = "全部勾选（下载全部文件）" };
        selectAll.Click += (_, _) =>
        {
            row.SelectAllAssets(NameFor);
            if (!Results.SelectedItems.Contains(row)) Results.SelectedItems.Add(row);
            Estimate_Changed(this, null!);
        };
        menu.Items.Add(selectAll);
        menu.ShowAt(button);
    }

    private ResultRow[] BuildResultRows(MediaItem[] items)
    {
        var rows = new List<ResultRow>(items.Length);
        var osuGroups = new Dictionary<string, List<MediaItem>>(StringComparer.Ordinal);
        var osuOrder = new List<(string Key, int RowIndex)>();
        foreach (var item in items)
        {
            if (item.ExternalPlatform == BridgePlatform.Osu)
            {
                var key = item.PageUrl is { Length: > 0 } p ? p : item.Title;
                if (!osuGroups.TryGetValue(key, out var list))
                {
                    list = [];
                    osuGroups[key] = list;
                    osuOrder.Add((key, rows.Count));
                    rows.Add(new ResultRow(item, NameFor(item), list));
                }
                list.Add(item);
            }
            else
            {
                rows.Add(new ResultRow(item, NameFor(item)));
            }
        }
        foreach (var (_, idx) in osuOrder)
            rows[idx].NotifyAssetOptionsChanged();
        return rows.ToArray();
    }

    public sealed class ResultRow(MediaItem item, string fileName, IReadOnlyList<MediaItem>? assetOptions = null) : System.ComponentModel.INotifyPropertyChanged
    {
        public MediaItem Item { get; private set; } = item;
        public IReadOnlyList<MediaItem> AssetOptions { get; } = assetOptions ?? [];
        private readonly HashSet<string> selectedAssetIds = [item.Id];
        private Lazy<BitmapImage?> coverImage = new(() => CreateCoverImage(item.Cover));
        private string name = fileName;
        public string FileName
        {
            get => name;
            set
            {
                if (name == value) return;
                name = value;
                PropertyChanged?.Invoke(this, new(nameof(FileName)));
            }
        }
        public IReadOnlyList<MediaItem> SelectedAssets => AssetOptions.Count > 1
            ? AssetOptions.Where(a => selectedAssetIds.Contains(a.Id)).ToArray()
            : [Item];
        public bool IsAssetSelected(string assetId) => selectedAssetIds.Contains(assetId);
        public Visibility AssetChoiceVisibility => AssetOptions.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
        public string AssetChoiceLabel
        {
            get
            {
                if (AssetOptions.Count <= 1) return "";
                var chosen = SelectedAssets;
                if (chosen.Count == 0) return "文件类型：未选择";
                if (chosen.Count == 1) return $"文件类型：{FormatAssetOptionLabel(chosen[0])}";
                var summary = string.Join("、", chosen.Select(a => string.IsNullOrWhiteSpace(a.PartTitle) ? (a.ExternalExtension ?? a.Title) : a.PartTitle));
                return $"文件类型：已选 {chosen.Count} 项（{summary}）";
            }
        }
        internal static string FormatAssetOptionLabel(MediaItem candidate)
        {
            var label = string.IsNullOrWhiteSpace(candidate.PartTitle) ? candidate.Title : candidate.PartTitle;
            var ext = candidate.ExternalExtension ?? "";
            return ext.Length > 0 && !label.Contains(ext, StringComparison.OrdinalIgnoreCase)
                ? $"{label} ({ext})"
                : label;
        }
        internal void NotifyAssetOptionsChanged()
        {
            PropertyChanged?.Invoke(this, new(nameof(AssetChoiceVisibility)));
            PropertyChanged?.Invoke(this, new(nameof(AssetChoiceLabel)));
        }
        internal bool ToggleAsset(MediaItem chosen, Func<MediaItem, string> nameFor)
        {
            if (!selectedAssetIds.Add(chosen.Id))
                selectedAssetIds.Remove(chosen.Id);
            var active = SelectedAssets;
            var primary = active.FirstOrDefault() ?? chosen;
            Item = primary;
            name = active.Count > 1
                ? $"已选 {active.Count} 项：{string.Join("、", active.Select(a => string.IsNullOrWhiteSpace(a.PartTitle) ? (a.ExternalExtension ?? a.Title) : a.PartTitle))}"
                : nameFor(primary);
            NotifyAssetStateChanged();
            return active.Count > 0;
        }
        internal void SelectAllAssets(Func<MediaItem, string> nameFor)
        {
            foreach (var opt in AssetOptions) selectedAssetIds.Add(opt.Id);
            var active = SelectedAssets;
            if (active.Count > 0) Item = active[0];
            name = active.Count > 1
                ? $"已选 {active.Count} 项：{string.Join("、", active.Select(a => string.IsNullOrWhiteSpace(a.PartTitle) ? (a.ExternalExtension ?? a.Title) : a.PartTitle))}"
                : nameFor(Item);
            NotifyAssetStateChanged();
        }
        private void NotifyAssetStateChanged()
        {
            PropertyChanged?.Invoke(this, new(nameof(Item)));
            PropertyChanged?.Invoke(this, new(nameof(Id)));
            PropertyChanged?.Invoke(this, new(nameof(PartTitle)));
            PropertyChanged?.Invoke(this, new(nameof(PartTitleVisibility)));
            PropertyChanged?.Invoke(this, new(nameof(KindLabel)));
            PropertyChanged?.Invoke(this, new(nameof(AssetChoiceLabel)));
            PropertyChanged?.Invoke(this, new(nameof(FileName)));
        }
        private Visibility audioVisibility = Visibility.Collapsed;
        public Visibility GifVisibility => Item.X?.Kind == "gif" ? Visibility.Visible : Visibility.Collapsed;
        private string gifLabel = "动图格式：原始 MP4";
        public string GifLabel { get => gifLabel; set { gifLabel = value; PropertyChanged?.Invoke(this, new(nameof(GifLabel))); } }
        private string choice = "音质：自动最高";
        public string AudioChoice { get => choice; set { choice = value; PropertyChanged?.Invoke(this, new(nameof(AudioChoice))); } }
        public Visibility AudioVisibility { get => audioVisibility; set { audioVisibility = value; PropertyChanged?.Invoke(this, new(nameof(AudioVisibility))); } }
        private string sizeText = "";
        public string SizeText
        {
            get => sizeText;
            set
            {
                sizeText = value;
                PropertyChanged?.Invoke(this, new(nameof(SizeText)));
                PropertyChanged?.Invoke(this, new(nameof(SizeVisibility)));
            }
        }
        public Visibility SizeVisibility => string.IsNullOrWhiteSpace(sizeText) ? Visibility.Collapsed : Visibility.Visible;
        public event System.ComponentModel.PropertyChangedEventHandler? PropertyChanged;
        public string Id => Item.Id;
        public string Title => Item.X is { Kind: "markdown", Author.Length: > 0 } post ? $"{post.Author} (@{post.Handle})" : Item.Title;
        public string PostText => Item.X?.Text ?? "";
        public Visibility PostTextVisibility => PostText.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        public Visibility CoverVisibility => string.IsNullOrEmpty(Item.Cover) ? Visibility.Collapsed : Visibility.Visible;
        public string PartTitle => Item.X is { Kind: "markdown", Truncated: true } ? "正文（部分内容）" : Item.PartTitle == Item.Title ? "" : Item.PartTitle;
        public Visibility PartTitleVisibility => string.IsNullOrWhiteSpace(PartTitle) ? Visibility.Collapsed : Visibility.Visible;
        public string PlatformLabel => Item.ExternalPlatform is { } platform ? ExternalMediaLink.Label(platform) :
            Item.Netease != null ? "网易云" : Item.X != null ? "X" : Item.Music ? "YT Music" : Item.YoutubeId != null ? "YouTube" : "Bilibili";
        public Brush PlatformBadgeBackground => PlatformBrandHelper.ResolveBadge(PlatformLabel).Background;
        public Brush PlatformBadgeForeground => PlatformBrandHelper.ResolveBadge(PlatformLabel).Foreground;
        public Brush PlatformBadgeBorderBrush => PlatformBrandHelper.ResolveBadge(PlatformLabel).BorderBrush;
        public Thickness PlatformBadgeBorderThickness => PlatformBrandHelper.ResolveBadge(PlatformLabel).BorderThickness;
        public string KindLabel => Item.Netease != null
            ? (Item.PlaylistId?.StartsWith("ne:playlist:", StringComparison.Ordinal) == true ? "歌单"
                : Item.PlaylistId?.StartsWith("ne:album:", StringComparison.Ordinal) == true ? "专辑"
                : Item.PlaylistId?.StartsWith("ne:artist:", StringComparison.Ordinal) == true ? "歌手"
                : "歌曲")
            : Item.IsExternalImage ? "图片"
            : Item.IsExternalUgoira ? "动图"
            : Item.IsExternalFile ? (Item.ExternalExtension?.ToLowerInvariant() switch
            {
                ".osz" => "谱面",
                ".mp3" or ".ogg" or ".flac" or ".wav" or ".m4a" => "音频",
                ".mp4" or ".mkv" or ".webm" or ".avi" => "视频",
                _ => "文件",
            })
            : Item.ExternalMediaKind == "audio" ? "音频"
            : Item.ExternalMediaKind == "video" ? "视频"
            : Item.X?.Kind switch
        {
            "markdown" => "正文",
            "image" => "图片",
            "gif" => "动图",
            "video" => "视频",
            _ when Item.Music => "音乐",
            _ when Item.UsesBridge => "视频",
            _ => Item.Kind switch
            {
                MediaKind.Bangumi => "番剧",
                MediaKind.Course => "课程",
                _ => "投稿"
            }
        };
        public BitmapImage? CoverImage => coverImage.Value;

        private static BitmapImage? CreateCoverImage(string? url) =>
            BiliDownload_Windows.Services.CoverImageLoader.Create(url);

        internal ResultRow WithUpdatedItem(MediaItem value, string updatedName)
        {
            if (Item == value)
            {
                FileName = updatedName;
                return this;
            }

            var replacement = new ResultRow(value, updatedName);
            if (string.Equals(Item.Cover, value.Cover, StringComparison.Ordinal)) replacement.coverImage = coverImage;
            return replacement;
        }
    }

    private void RefreshNames()
    {
        var previousRows = Results.Items.OfType<ResultRow>().ToArray();
        var previousById = new Dictionary<string, ResultRow>(StringComparer.Ordinal);
        foreach (var row in previousRows) previousById.TryAdd(row.Id, row);
        var rows = resolvedItems.Select(item =>
        {
            var name = NameFor(item);
            return previousById.Remove(item.Id, out var row) ? row.WithUpdatedItem(item, name) : new ResultRow(item, name);
        }).ToArray();
        if (previousRows.SequenceEqual(rows)) return;

        var ids = Results.SelectedItems.OfType<ResultRow>().Select(r => r.Id).ToHashSet();
        Results.ItemsSource = rows;
        foreach (var row in rows.Where(r => ids.Contains(r.Id))) Results.SelectedItems.Add(row);
    }

    private async void Rename_Click(object sender, RoutedEventArgs e)
    {
        var id = (string)((Button)sender).Tag;
        var item = resolvedItems.First(i => i.Id == id);
        var box = new TextBox { Text = Path.GetFileNameWithoutExtension(NameFor(item)), Header = "文件名（自动添加 " + Path.GetExtension(NameFor(item)) + "）", AcceptsReturn = false };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetAutomationId(box, "RenameFileName");
        var preview = new TextBlock { TextWrapping = TextWrapping.Wrap };
        void Update() => preview.Text = "实际文件名：" + FileNaming.Normalize(box.Text, Path.GetExtension(NameFor(item)));
        box.TextChanged += (_, _) => Update(); Update();
        var panel = new StackPanel { Spacing = 12 }; panel.Children.Add(box); panel.Children.Add(preview);
        var dialog = new ContentDialog { XamlRoot = XamlRoot, Title = "修改文件名", Content = panel, PrimaryButtonText = "保存", SecondaryButtonText = "恢复默认", CloseButtonText = "取消", DefaultButton = ContentDialogButton.Primary };
        var result = await DialogCoordinator.ShowAsync(dialog);
        if (result == ContentDialogResult.Primary) names[id] = Path.GetFileNameWithoutExtension(FileNaming.Normalize(box.Text, Extension(item)));
        else if (result == ContentDialogResult.Secondary) names.Remove(id);
        RefreshNames();
    }

    public HomePage()
    {
        InitializeComponent();
        UiMotion.EnableTapOutsideTextBoxUnfocus(this, LinkInput, NeteaseSearchInput);
        NavigationCacheMode = NavigationCacheMode.Enabled;
        lastInput = string.IsNullOrWhiteSpace(App.Services.Settings.LastParsedInput) ? null : App.Services.Settings.LastParsedInput;
        guideExpanded = App.Services.Settings.HomeGuideExpanded;
        var defaultDanmakuOn = App.Services.Settings.BiliDanmaku != BiliDanmakuFormat.Disabled;
        homeIncludeRegularDanmaku = defaultDanmakuOn;
        homeIncludeAdvancedDanmaku = defaultDanmakuOn && App.Services.Settings.EffectiveDanmakuStyle.IncludeAdvancedDanmaku;
        danmakuSplitProgress = HomeDanmakuExpanded ? 1.0 : 0.0;
        homeIncludeBvidIntro = App.Services.Settings.EffectiveDanmakuStyle.ShowSourceBvidIntro;
        HomeFooterText.Text = PageFooters.HomeCheersText;
        ApplyGuideExpanded(animate: false);
        UiMotion.BindNoticeHost(NoticeHost, Notice, NoticeProgress, () => { noticeCts?.Cancel(); noticeCts?.Dispose(); noticeCts = null; });
        ActualThemeChanged += (_, _) => RefreshTheme();
        Loaded += (_, _) =>
        {
            App.Services.NetworkSettingsChanged += OnNetworkSettingsChanged;
            SyncSessionRevision(); // Network preferences can change while this page is cached.
            SyncHomeDanmakuControls(animateSplit: false);
            SyncHomeCompressControls(animateSplit: false);
            RefreshTheme();
            ResumeEstimation();
        };
        Unloaded += (_, _) =>
        {
            App.Services.NetworkSettingsChanged -= OnNetworkSettingsChanged;
            danmakuSplitTimer?.Stop();
            compressSplitTimer?.Stop();
            SuspendHome();
        };
        InitializeQuickActions();
        UpdateClearVisibility();
    }

    private void OnNetworkSettingsChanged() => DispatcherQueue.TryEnqueue(() =>
    {
        if (IsLoaded && !App.Main.IsExiting) SyncSessionRevision();
    });

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        if (e.Parameter is string text && text != "home")
        {
            SetSearchMode(false);
            LinkInput.Text = text;
        }
        if (resolvedItems.Length > 0)
        {
            RefreshNames();
            if (Results.SelectedItems.Count > 0) needsEstimate = true;
        }
        ResumeEstimation();
        UpdateClearVisibility();
        RefreshQuickActions();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e) => SuspendHome();

    private void SuspendHome()
    {
        pageInactive = true;
        needsEstimate |= estimating != null || searchRequest != null;
        FinishResultClose();
        // Keep active link parsing running in the background across tab navigation; only cancel on app exit or explicit cancel.
        if (App.Main is { IsExiting: true })
        {
            CancelPending();
            return;
        }
        estimating?.Cancel();
        paging?.Cancel();
        CancelSearchRequest();
    }

    private void ResumeEstimation()
    {
        pageInactive = false;
        if (!needsEstimate) return;
        if (Results.SelectedItems.Count > 0) Estimate_Changed(this, null!);
        else needsEstimate = false;
    }

    public void CancelPending()
    {
        FinishResultClose();
        DisarmQuickPendingIntent();
        parsing?.Cancel();
        estimating?.Cancel();
        paging?.Cancel();
        CancelSearchRequest();
    }

    private void CancelActiveParse()
    {
        DisarmQuickPendingIntent();
        parsing?.Cancel();
        RefreshQuickActions();
    }

    private void ResetParseControls()
    {
        ParseButtonLabel.Text = "解析链接";
        Busy.IsActive = false;
        Busy.Visibility = Visibility.Collapsed;
        ParseButton.IsEnabled = RetryButton.IsEnabled = RefreshParseButton.IsEnabled = MoreButton.IsEnabled = true;
        UpdateImportedLinkControls();
        SyncParseBusyVisuals();
        RefreshQuickActions();
    }

    private void GuideToggle_Click(object sender, RoutedEventArgs e)
    {
        guideExpanded = !guideExpanded;
        App.Services.SaveHomeGuideExpanded(guideExpanded);
        ApplyGuideExpanded(animate: true);
    }

    private void ApplyGuideExpanded(bool animate)
    {
        if (GuideGrid == null || GuideToggleLabel == null || GuideToggleIcon == null || GuideToggleButton == null) return;
        GuideToggleLabel.Text = guideExpanded ? "收起" : "展开";
        GuideToggleIcon.Glyph = guideExpanded ? "\uE70E" : "\uE70D";
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(GuideToggleButton, guideExpanded ? "收起使用步骤" : "展开使用步骤");
        if (animate) UiMotion.SetVisibilityAnimated(GuideGrid, guideExpanded, offsetY: -4, revealMs: 190, hideMs: 130);
        else GuideGrid.Visibility = guideExpanded ? Visibility.Visible : Visibility.Collapsed;
    }

    private void LinkInput_TextChanged(object sender, TextChangedEventArgs e)
    {
        if (!suppressQuickDisarmOnInput) DisarmQuickPendingIntent();
        UpdateClearVisibility();
    }

    private void HomePage_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        var narrow = e.NewSize.Width < 680;
        if (narrow)
        {
            GuideCol0.Width = new GridLength(1, GridUnitType.Star);
            GuideCol1.Width = new GridLength(0);
            GuideCol2.Width = new GridLength(0);
            Grid.SetColumn(GuideStep0, 0); Grid.SetRow(GuideStep0, 0);
            Grid.SetColumn(GuideStep1, 0); Grid.SetRow(GuideStep1, 1);
            Grid.SetColumn(GuideStep2, 0); Grid.SetRow(GuideStep2, 2);
        }
        else
        {
            GuideCol0.Width = new GridLength(1, GridUnitType.Star);
            GuideCol1.Width = new GridLength(1, GridUnitType.Star);
            GuideCol2.Width = new GridLength(1, GridUnitType.Star);
            Grid.SetColumn(GuideStep0, 0); Grid.SetRow(GuideStep0, 0);
            Grid.SetColumn(GuideStep1, 1); Grid.SetRow(GuideStep1, 0);
            Grid.SetColumn(GuideStep2, 2); Grid.SetRow(GuideStep2, 0);
        }
    }
    private void UpdateClearVisibility()
    {
        if (ClearButton != null)
            UiMotion.SetVisibilityAnimated(ClearButton, !string.IsNullOrEmpty(LinkInput.Text), offsetY: -3, revealMs: 170, hideMs: 120);
        if (RestoreLinkButton != null)
            UiMotion.SetVisibilityAnimated(RestoreLinkButton, !string.IsNullOrWhiteSpace(lastInput) && LinkInput.Text != lastInput, offsetY: -3, revealMs: 180, hideMs: 120);
    }

    private void Clear_Click(object sender, RoutedEventArgs e) { LinkInput.Text = ""; UpdateClearVisibility(); }

    private void RestoreLink_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrWhiteSpace(lastInput))
        {
            LinkInput.Text = lastInput;
            UpdateClearVisibility();
        }
    }

    private async void Parse_Click(object sender, RoutedEventArgs e)
    {
        if (searchMode)
        {
            if (expandedSearchCollection is { } collection) await OpenSearchCollectionAsync(collection);
            else await SearchPageAsync(append: false);
            return;
        }
        var isRetry = ReferenceEquals(sender, RetryButton);
        await ParseAsync(isRetry && clipboardMode, preserveSelection: true, forceRefresh: isRetry);
    }

    private async void RefreshParse_Click(object sender, RoutedEventArgs e) =>
        await ParseAsync(false, preserveSelection: true, forceRefresh: true);

    public async Task OpenClipboardAsync(ClipboardRequest request, bool fromNotification)
    {
        SetSearchMode(false);
        LinkInput.Text = string.Join(Environment.NewLine, request.Links);
        var catalogs = await ParseAsync(true, false);
        if (!searchMode && catalogs != null && fromNotification && ClipboardPolicy.ShouldAutoDownload(App.Services.Settings, request.Links.Length, catalogs))
        {
            if (Results.SelectedItems.Cast<ResultRow>().Any(r => VideoQuality(r.Item)) && QualityBox.SelectedItem is MediaVariant v && !WithinDefault(v))
            {
                Show("没有可用的 1080p 及以下画质，请确认画质后手动下载。", InfoBarSeverity.Warning); return;
            }
            await DownloadSelectedAsync(fromNotification: true);
        }
    }

    private async Task<IReadOnlyList<MediaCatalog>?> ParseAsync(bool fromClipboard, bool preserveSelection = true, bool forceRefresh = false)
    {
        if (searchMode || preparingDownloads) return null;
        FinishResultClose();
        SyncSessionRevision();
        var requestInput = forceRefresh && string.IsNullOrWhiteSpace(LinkInput.Text) ? (lastInput ?? "") : LinkInput.Text;
        var requestKey = CanonicalParseKey(requestInput);

        if (!fromClipboard && !forceRefresh && !lastParseFailed && !string.IsNullOrWhiteSpace(requestInput))
        {
            if (activeParsedKey == requestKey && resolvedItems.Length > 0)
            {
                if (Results.SelectedItems.Count == 0 && parseCache.TryGetValue(requestKey, out var activeCached))
                {
                    var restoreIds = activeCached.DefaultSelectedIds.ToHashSet();
                    foreach (var row in Results.Items.Cast<ResultRow>().Where(r => r.Item.X?.Available != false && restoreIds.Contains(r.Id)))
                        Results.SelectedItems.Add(row);
                }
                lastInput = requestInput;
                UpdateClearVisibility();
                Show("当前链接已解析，如需重新拉取可点击「刷新」。", InfoBarSeverity.Informational);
                return null;
            }
            if (parseCache.TryGetValue(requestKey, out var cached)
                && DateTime.UtcNow - cached.CachedAtUtc <= ParseCacheTtl
                && cached.SessionRevision == sessionRevision)
            {
                var preservedAutoDownload = pendingQuickIntent == HomeQuickPendingIntent.AutoDownload;
                downloadedParsedKey = null;
                RefreshQuickVisibility();
                CancelPending();
                if (preservedAutoDownload)
                {
                    pendingQuickIntent = HomeQuickPendingIntent.AutoDownload;
                    armedAutoDownloadKey = requestKey;
                }
                noticeCts?.Cancel(); noticeCts?.Dispose(); noticeCts = null;
                Notice.IsOpen = false; NoticeProgress.Visibility = Visibility.Collapsed; NoticeHost.Visibility = Visibility.Collapsed;
                LoginButton.Visibility = RetryButton.Visibility = ComponentButton.Visibility = Visibility.Collapsed;
                estimates.Clear(); foreach (var kv in cached.Estimates) estimates[kv.Key] = kv.Value;
                audioTracks.Clear(); foreach (var kv in cached.AudioTracks) audioTracks[kv.Key] = kv.Value;
                pages.Clear(); foreach (var cursor in cached.Pages) pages.Enqueue(cursor);
                MoreButton.Visibility = pages.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
                updatingQuality = true;
                try
                {
                    names.Clear(); trackIds.Clear(); gifExports.Clear(); ClearQualityOptions();
                    ModeBox.SelectedIndex = cached.Items.All(i => i.Music) ? 2 : cached.Items.All(i => !i.Music) ? 1 : 0;
                    ExportBox.SelectedIndex = RateBox.SelectedIndex = 0;
                    resolvedItems = cached.Items;
                    var cachedRows = BuildResultRows(resolvedItems);
                    Results.ItemsSource = cachedRows;
                    RevealResultActions($"找到 {cachedRows.Length} 个条目");
                    lastInput = requestInput;
                    activeParsedKey = requestKey;
                    UpdateClearVisibility();
                    var defaultSet = cached.DefaultSelectedIds.ToHashSet();
                    foreach (var row in Results.Items.Cast<ResultRow>().Where(r => r.Item.X?.Available != false && defaultSet.Contains(r.Id)))
                        Results.SelectedItems.Add(row);
                }
                finally { updatingQuality = false; }
                Estimate_Changed(this, null!);
                return null;
            }
        }

        var preservePendingAutoDownload = pendingQuickIntent == HomeQuickPendingIntent.AutoDownload &&
            (armedAutoDownloadKey == null || armedAutoDownloadKey == requestKey);
        downloadedParsedKey = null;
        RefreshQuickVisibility();
        CancelPending();
        if (preservePendingAutoDownload)
        {
            pendingQuickIntent = HomeQuickPendingIntent.AutoDownload;
            armedAutoDownloadKey = requestKey;
        }
        using var current = new CancellationTokenSource(); parsing = current; inFlightParseKey = requestKey; var ct = current.Token;
        var selectedPlaylists = Results.SelectedItems.Cast<ResultRow>().Select(r => r.Item).Where(i => i.PlaylistId != null).ToArray();
        var sameInput = preserveSelection && activeParsedKey == requestKey;
        var previousIds = sameInput ? Results.SelectedItems.Cast<ResultRow>().Select(r => r.Item).Select(i => i.Id).ToHashSet() : null;
        var previousQuality = sameInput ? (QualityBox.SelectedItem as MediaVariant)?.Quality : null;
        if (!sameInput) { estimates.Clear(); audioTracks.Clear(); pages.Clear(); MoreButton.Visibility = Visibility.Collapsed; }
        clipboardMode = fromClipboard;
        Busy.Visibility = Visibility.Visible;
        Busy.IsActive = true; ParseButton.IsEnabled = DownloadButton.IsEnabled = false;
        UpdateImportedLinkControls();
        SyncParseBusyVisuals();
        RefreshQuickActions();
        if (RefreshParseButton != null) RefreshParseButton.IsEnabled = false;
        noticeCts?.Cancel(); noticeCts?.Dispose(); noticeCts = null;
        Notice.IsOpen = false; NoticeProgress.Visibility = Visibility.Collapsed; NoticeHost.Visibility = Visibility.Collapsed;
        LoginButton.Visibility = RetryButton.Visibility = ComponentButton.Visibility = Visibility.Collapsed; RetryButton.IsEnabled = false;
        if (!sameInput)
        {
            UiMotion.AnimateHide(ResultActions, durationMs: 0);
            ResultTitle.Visibility = SizeSummary.Visibility = Visibility.Collapsed;
            UiMotion.SetVisibilityAnimated(EmptyGuide, true);
            names.Clear(); resolvedItems = []; Results.ItemsSource = null; ClearQualityOptions();
        }
        try
        {
            List<MediaCatalog> catalogs;
            var failedLinks = 0;
            Exception? firstFailure = null;
            if (!fromClipboard && importedBatchInput is not null && NormalizeBatchInput(requestInput) == importedBatchInput)
            {
                (catalogs, failedLinks, firstFailure) = await ResolveImportedLinksAsync(requestInput, ct);
                if (catalogs.Count == 0 && firstFailure is not null)
                {
                    lastParseFailed = true;
                    ShowImportedLinkFailures(failedLinks, firstFailure, InfoBarSeverity.Error);
                    return null;
                }
            }
            else
            {
                catalogs = (await App.Services.Media.ResolveAsync(requestInput, ct)).ToList();
            }
            ct.ThrowIfCancellationRequested();
            if (sameInput && selectedPlaylists.Length != 0)
            {
                for (var i = 0; i < catalogs.Count; i++)
                {
                    var catalog = catalogs[i];
                    while (catalog.More is { } cursor && selectedPlaylists.Any(s => s.PlaylistId == cursor.Id && catalog.Items.All(j => j.Id != s.Id)))
                    {
                        var next = await App.Services.Media.PageAsync(cursor, ct); ct.ThrowIfCancellationRequested();
                        catalog = catalog with { Items = catalog.Items.Concat(next.Items).DistinctBy(j => j.Id).ToArray(), More = next.More };
                    }
                    catalogs[i] = catalog;
                }
            }
            if (forceRefresh || !sameInput) { estimates.Clear(); audioTracks.Clear(); videoQualityReference = neteaseQualityReference = null; }
            pages.Clear();
            foreach (var catalog in catalogs)
            {
                if (catalog.TargetItemId != null && catalog.InitialAudio != null) audioTracks[catalog.TargetItemId] = catalog.InitialAudio;
                if (catalog.More != null) pages.Enqueue(catalog.More);
                if (catalog.TargetItemId != null && catalog.InitialVariants != null) estimates[catalog.TargetItemId] = catalog.InitialVariants;
            }
            MoreButton.Visibility = pages.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
            var items = fromClipboard ? ClipboardPolicy.VisibleItems(App.Services.Settings, catalogs).ToArray() : catalogs.SelectMany(c => c.Items).DistinctBy(i => i.Id).ToArray();
            if (items.Length == 0) throw new BiliException("链接指定的条目已不可用，请重新解析或选择其他内容。");
            if (!sameInput) names.Clear();
            if (!sameInput)
            {
                trackIds.Clear(); ModeBox.SelectedIndex = items.All(i => i.Music) ? 2 : items.All(i => !i.Music) ? 1 : 0;
                gifExports.Clear(); ExportBox.SelectedIndex = RateBox.SelectedIndex = 0;
            }
            items = items.OrderBy(i => i.Music).ToArray();
            resolvedItems = items;
            var rows = BuildResultRows(items);
            Results.ItemsSource = rows;
            RevealResultActions($"找到 {rows.Length} 个条目");
            lastInput = requestInput; activeParsedKey = requestKey; lastParseFailed = failedLinks > 0;
            if (!string.IsNullOrWhiteSpace(requestInput) && App.Services.Settings.LastParsedInput != requestInput)
            {
                try { App.Services.SaveLastParsedInput(requestInput); } catch { }
            }
            UpdateClearVisibility();
            var targets = catalogs.Where(c => c.TargetItemId != null).Select(c => c.TargetItemId).ToHashSet();
            var selected = catalogs.SelectMany(c => c.Items.Where(i => i.X != null && c.TargetItemId == null && i.X.Kind != "markdown")).Select(i => i.Id).ToHashSet();
            var defaultIds = items.Where(i => i.X?.Available != false && (targets.Contains(i.Id) || selected.Contains(i.Id))).Select(i => i.Id).ToList();
            if (!fromClipboard && defaultIds.Count == 0 && !items[0].UsesBridge && items[0].X == null) defaultIds.Add(items[0].Id);
            var effectiveSelection = previousIds is { Count: > 0 } ? previousIds : defaultIds.ToHashSet();
            foreach (var row in rows.Where(r => r.Item.X?.Available != false && effectiveSelection.Contains(r.Id)))
                Results.SelectedItems.Add(row);
            PutParseCache(requestKey, new ParsedCacheEntry(
                items,
                defaultIds.ToArray(),
                pages.ToArray(),
                new Dictionary<string, IReadOnlyList<MediaVariant>>(estimates),
                new Dictionary<string, IReadOnlyList<AudioTrack>>(audioTracks),
                DateTime.UtcNow,
                sessionRevision));
            ParseButtonLabel.Text = "获取画质…";
            var selection = Results.SelectedItems.OfType<ResultRow>().ToArray();
            var video = selection.FirstOrDefault(row => VideoQuality(row.Item))?.Item;
            SetNeteaseQuality(selection);
            if (video != null) await SetVideoQualityAsync(video, previousQuality, ct);
            SyncActiveCacheSnapshot();
            if (firstFailure is not null)
                ShowImportedLinkFailures(failedLinks, firstFailure, InfoBarSeverity.Warning);
            return catalogs;
        }
        catch (OperationCanceledException)
        {
            if (ReferenceEquals(parsing, current)) DisarmQuickPendingIntent();
            return null;
        }
        catch (Exception ex)
        {
            if (ct.IsCancellationRequested) return null;
            DisarmQuickPendingIntent();
            lastParseFailed = true;
            Show(ex is BiliException ? ex.Message : "解析失败，请检查网络后重试。", InfoBarSeverity.Error);
            Recovery(ex);
            RetryButton.Visibility = Visibility.Visible; return null;
        }
        finally
        {
            if (ReferenceEquals(parsing, current))
            {
                parsing = null;
                inFlightParseKey = null;
                ResetParseControls();
                Estimate_Changed(this, null!);
            }
        }
    }

    private static bool WithinDefault(MediaVariant variant) => variant.FormatId != null ? variant.Height <= 1080 : variant.Quality <= 80;

    private void Recovery(Exception ex)
    {
        var kind = (ex as BiliException)?.Kind;
        recoveryKind = kind;
        xAccountRecovery = kind == BiliErrorKind.XSession;
        youtubeSessionRecovery = kind == BiliErrorKind.YoutubeSession;
        neteaseSessionRecovery = kind == BiliErrorKind.NeteaseSession;
        bandcampVerifyRecovery = kind == BiliErrorKind.BandcampVerify;
        audioRecovery = kind == BiliErrorKind.AudioComponent;
        youtubeRecovery = kind is BiliErrorKind.YoutubeSession or BiliErrorKind.YoutubeComponent or BiliErrorKind.XSession or BiliErrorKind.XComponent;
        var state = kind == BiliErrorKind.NeteaseSession ? App.Services.Netease.SessionState : App.Services.Bili.SessionState;
        LoginButton.Visibility = AuthRecovery.NeedsLogin(kind, state) ? Visibility.Visible : Visibility.Collapsed;
        LoginButton.Content = kind == BiliErrorKind.NeteaseSession ? "登录网易云音乐" : "登录 B 站";
        ComponentButton.Visibility = youtubeRecovery || bandcampVerifyRecovery ? Visibility.Visible : Visibility.Collapsed;
        if (bandcampVerifyRecovery)
        {
            ComponentButton.Content = "人机验证";
            _ = TriggerBandcampVerifyAsync();
            return;
        }
        if (kind == BiliErrorKind.AudioComponent) { ComponentButton.Content = "安装 / 配置 FFmpeg"; ComponentButton.Visibility = Visibility.Visible; return; }
        ComponentButton.Content = kind switch { BiliErrorKind.XSession => "登录 X", BiliErrorKind.YoutubeSession => "登录 YouTube", _ => "安装下载组件" };
    }

    private void ClearQualityOptions()
    {
        videoQualityReference = neteaseQualityReference = null;
        QualityBox.ItemsSource = NeteaseQualityBox.ItemsSource = null;
    }

    private void SetNeteaseQuality(ResultRow[] selected)
    {
        // Offer the widest range in the selection. Each song still honors its own bitrate cap.
        var song = selected.Where(row => row.Item.Netease != null)
            .MaxBy(row => NeteaseQuality.CapKbps(row.Item.Netease!.MaxBitrate) is > 0 and var cap ? cap : int.MaxValue)?.Item;
        UiMotion.SetVisibilityAnimated(NeteaseQualityBox, song != null, offsetY: -4, revealMs: 180, hideMs: 120);
        if (song == null || neteaseQualityReference == song.Id) return;
        var preferred = NeteaseCode(song);
        var variants = NeteaseQuality.Variants(song);
        updatingQuality = true;
        try
        {
            neteaseQualityReference = song.Id;
            NeteaseQualityBox.ItemsSource = variants;
            NeteaseQualityBox.SelectedItem = variants.First(v => v.Quality == preferred);
        }
        finally { updatingQuality = false; }
    }

    private async Task SetVideoQualityAsync(MediaItem item, int? preferred, CancellationToken ct)
    {
        if (!estimates.TryGetValue(item.Id, out var variants)) variants = await App.Services.Media.GetVariantsAsync(item, ct);
        ct.ThrowIfCancellationRequested();

        estimates[item.Id] = variants;
        updatingQuality = true;
        try
        {
            videoQualityReference = item.Id;
            QualityBox.ItemsSource = variants;
            QualityBox.SelectedItem = variants.FirstOrDefault(v => v.Quality == preferred)
                ?? variants.Where(WithinDefault).MaxBy(v => v.Quality) ?? variants.MinBy(v => v.Quality);
        }
        finally { updatingQuality = false; }
    }

    private async void More_Click(object sender, RoutedEventArgs e)
    {
        if (!pages.TryPeek(out var cursor) || paging != null) return;
        using var current = new CancellationTokenSource(); paging = current; MoreButton.IsEnabled = false;
        try
        {
            var page = await App.Services.Media.PageAsync(cursor, current.Token); current.Token.ThrowIfCancellationRequested();
            pages.Dequeue(); if (page.More != null) pages.Enqueue(page.More);
            resolvedItems = resolvedItems.Concat(page.Items).DistinctBy(i => i.Id).ToArray();
            RefreshNames(); ResultTitle.Text = $"找到 {resolvedItems.Length} 个条目";
            MoreButton.Visibility = pages.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
            SyncActiveCacheSnapshot();
        }
        catch (OperationCanceledException) { }
        catch (Exception ex) when (!current.IsCancellationRequested) { Show(ex is BiliException ? ex.Message : "无法加载播放列表，请重试。", InfoBarSeverity.Warning); Recovery(ex); }
        catch (Exception) when (current.IsCancellationRequested) { }
        finally { if (ReferenceEquals(paging, current)) { paging = null; MoreButton.IsEnabled = true; } }
    }

    private async void Login_Click(object sender, RoutedEventArgs e)
    {
        LoginButton.IsEnabled = false;
        try
        {
            var netease = recoveryKind == BiliErrorKind.NeteaseSession;
            var result = netease ? await WebLoginWindow.ShowAsync(WebLoginPlatform.Netease) : await LoginFlow.ShowAsync(XamlRoot);
            if (result.Outcome == LoginOutcome.Success)
            {
                InvalidateParseCache();
                if (netease && !searchMode && !string.IsNullOrWhiteSpace(LinkInput.Text))
                {
                    lastParseFailed = false;
                    await ParseAsync(false, preserveSelection: true, forceRefresh: true);
                }
            }
            if (AuthRecovery.LoginMessage(result) is { } message) Show(message, result.Outcome == LoginOutcome.Failed ? InfoBarSeverity.Warning : InfoBarSeverity.Success);
        }
        finally { LoginButton.IsEnabled = true; }
    }

    private async void Paste_Click(object sender, RoutedEventArgs e)
    {
        if (parsing != null)
        {
            CancelActiveParse();
            return;
        }
        try { var content = Clipboard.GetContent(); if (content.Contains(StandardDataFormats.Text)) LinkInput.Text = await content.GetTextAsync(); }
        catch (Exception) { Show("暂时无法读取剪贴板，请手动粘贴。", InfoBarSeverity.Warning); }
    }

    private async void Download_Click(object sender, RoutedEventArgs e) => await DownloadSelectedAsync(false);

    private sealed record DownloadRequest(MediaItem Item, string? CustomName, AudioSelection? Audio, MediaVariant? VideoLimit);

    private DownloadRequest CaptureDownloadRequest(MediaItem item)
    {
        if (item.X is { Kind: "gif" } gif)
            item = item with { X = gif with { ExportGif = gifExports.Contains(item.Id) } };
        return new(item, names.GetValueOrDefault(item.Id), AudioMode(item) ? CaptureAudio(item) : null,
            VideoQuality(item) ? QualityBox.SelectedItem as MediaVariant : null);
    }

    private async Task DownloadSelectedAsync(bool fromNotification)
    {
        if (preparingDownloads || closingResults) return;
        // Capture every choice before the first asynchronous probe. The controls stay editable.
        var selected = Results.SelectedItems.OfType<ResultRow>()
            .SelectMany(r => r.SelectedAssets.Count > 0 ? r.SelectedAssets : [r.Item])
            .Select(CaptureDownloadRequest)
            .ToArray();
        if (selected.Length == 0) return;
        var requestedBatch = resolvedItems;
        var requestedKey = activeParsedKey;
        var settings = App.Services.Settings;
        preparingDownloads = true;
        LinkModeButton.IsEnabled = SearchModeButton.IsEnabled = false;
        DownloadButton.IsEnabled = false;
        RefreshQuickActions();
        UpdateImportedLinkControls();
        try
        {
            var ffmpeg = App.Services.ResolveFfmpeg();
            var pending = new List<(DownloadRequest Request, int Quality, string? Format, AudioOutput? Audio, int? NamingQuality)>();
            foreach (var request in selected)
            {
                var item = request.Item;
                if (request.Audio is { } selection)
                {
                    var audio = await AudioForAsync(item, selection, default);
                    if (audio.Track.Mixed && fromNotification) { Show(audio.Summary + "，请确认后下载。", InfoBarSeverity.Warning); return; }
                    if (item.Netease == null) await AudioExporter.CheckAsync(ffmpeg, audio, default);
                    pending.Add((request, selection.NeteaseCode ?? 0, audio.Track.Id, audio, selection.NeteaseCode));
                }
                else
                {
                    if (item.IsExternalDirectMedia)
                    {
                        if (item.IsExternalUgoira && UgoiraGifEncoder.DefaultFrameDecoder == null)
                            await AudioExporter.CheckGifAsync(ffmpeg, default);
                        pending.Add((request, 0, null, null, null));
                        continue;
                    }
                    if (item.X is { } x && x.Kind != "video")
                    {
                        if (x.Kind == "gif" && x.ExportGif) await AudioExporter.CheckGifAsync(ffmpeg, default);
                        pending.Add((request, 0, null, null, null));
                        continue;
                    }
                    try { if (item.X == null) await MediaDownloader.CheckFfmpegAsync(ffmpeg, default); }
                    catch (BiliException) { throw new BiliException("请在设置中安装 FFmpeg 后重试。", BiliErrorKind.AudioComponent); }
                    if (request.VideoLimit is not { } quality) throw new BiliException("请选择可用画质，或切换到音频。");
                    if (!estimates.TryGetValue(item.Id, out var variants)) variants = await App.Services.Media.GetVariantsAsync(item);
                    var actual = AtMost(variants, quality, item) ?? throw new BiliException("所选画质下没有兼容格式：" + item.Title);
                    pending.Add((request, item.X == null && !item.UsesBridge && quality.FormatId == null ? quality.Quality : actual.Quality,
                        actual.FormatId, null, actual.Quality));
                }
            }
            if (App.Main.IsExiting) return;
            var added = 0;
            foreach (var task in pending.OrderBy(t => t.Request.Item.X?.Kind == "markdown"))
            {
                var item = task.Request.Item;
                var dir = item.X?.DirectoryUnder(settings.DownloadDirectory, settings.XSortByType, task.Audio != null) ?? settings.DownloadDirectory;
                if (item.X is { Kind: "markdown" } doc && !settings.XSortByType)
                {
                    var related = App.Services.Queue.Snapshot().Where(t => t.Directory == dir && t.Item.X?.PostId == doc.PostId &&
                        pending.Any(s => s.Request.Item.Id == t.Item.Id && s.Request.Item.X?.Kind != "markdown" && s.Quality == t.Quality &&
                            s.Request.Item.X?.OutputExtension == t.Item.X?.OutputExtension && s.Audio?.Track.Id == t.AudioOutput?.Track.Id &&
                            s.Audio?.Mp3Kbps == t.AudioOutput?.Mp3Kbps)).Select(t => t.Id.ToString()).ToArray();
                    item = item with { X = doc with { Related = related } };
                }
                var extension = task.Audio?.Extension ?? item.ItemExtension();
                var customName = task.Request.CustomName;
                var fileName = FileNaming.Render(item, settings.FileNameTemplate, customName, extension,
                    task.NamingQuality, task.Audio);
                var isBiliVideo = item.Cid > 0 && !item.UsesBridge && item.Netease == null && item.X == null && task.Audio == null;
                var wantAnyDanmaku = HomeDanmakuExpanded;
                BiliDanmakuFormat? danmakuOverride = isBiliVideo
                    ? (!wantAnyDanmaku
                        ? BiliDanmakuFormat.Disabled
                        : settings.BiliDanmaku == BiliDanmakuFormat.Disabled
                            ? BiliDanmakuFormat.BurnMp4
                            : settings.BiliDanmaku)
                    : null;
                var isVideoTask = task.Audio == null && !item.IsExternalDirectMedia &&
                    item.Netease == null && (item.X == null || item.X.Kind == "video");
                var taskCompression = isVideoTask && homeCompressVideo ? homeCompressPreset : VideoCompressionPreset.None;
                added += await App.Services.Queue.EnqueueAsync([item], task.Quality, dir, new Dictionary<string, string> { [item.Id] = fileName },
                    task.Format, task.Audio, allowCompletedDuplicate: true,
                    fileNameTemplate: item.Netease != null && customName == null ? settings.FileNameTemplate : null,
                    danmakuFormatOverride: danmakuOverride,
                    danmakuShowBvidIntroOverride: isBiliVideo ? homeIncludeBvidIntro : null,
                    danmakuIncludeRegularOverride: isBiliVideo ? homeIncludeRegularDanmaku : null,
                    danmakuIncludeAdvancedOverride: isBiliVideo ? homeIncludeAdvancedDanmaku : null,
                    videoCompression: taskCompression);
            }
            if (!searchMode && resolvedItems.Length > 0 && activeParsedKey != null &&
                requestedKey == activeParsedKey && ReferenceEquals(requestedBatch, resolvedItems))
            {
                downloadedParsedKey = activeParsedKey;
                RefreshQuickActions();
            }
            if (added > 0)
            {
                Show("已加入下载队列", InfoBarSeverity.Success);
                App.Main.OnDownloadsQueued(this);
            }
            else Show("所选任务已在下载队列中。", InfoBarSeverity.Informational);
        }
        catch (Exception ex) { Recovery(ex); Show(ex is BiliException ? ex.Message : "任务保存失败，请检查本地目录权限。", InfoBarSeverity.Error); }
        finally
        {
            preparingDownloads = false;
            LinkModeButton.IsEnabled = SearchModeButton.IsEnabled = true;
            UpdateImportedLinkControls();
            RefreshQuickActions();
            Estimate_Changed(this, null!);
        }
    }

    private async Task TriggerBandcampVerifyAsync()
    {
        var bandcampUrl = LinkParser.ExtractSupported(LinkInput.Text)
            .FirstOrDefault(u => u.Host.Contains("bandcamp.com", StringComparison.OrdinalIgnoreCase))
            ?.AbsoluteUri;
        var result = await WebLoginWindow.ShowAsync(WebLoginPlatform.Bandcamp, verifyMode: true, targetUrl: bandcampUrl);
        if (result.Outcome == LoginOutcome.Success)
        {
            InvalidateParseCache();
            Show("Bandcamp 验证完成，正在重新解析…", InfoBarSeverity.Success);
            await ParseAsync(false, preserveSelection: true, forceRefresh: true);
        }
        else if (result.Outcome == LoginOutcome.Failed && result.Message != null)
        {
            Show(result.Message, InfoBarSeverity.Warning);
        }
    }

    private async void Component_Click(object sender, RoutedEventArgs e)
    {
        if (bandcampVerifyRecovery)
        {
            await TriggerBandcampVerifyAsync();
            return;
        }
        if (xAccountRecovery || youtubeSessionRecovery)
        {
            var result = await WebLoginWindow.ShowAsync(xAccountRecovery ? WebLoginPlatform.X : WebLoginPlatform.YouTube);
            if (result.Outcome == LoginOutcome.Success) { InvalidateParseCache(); Show("登录成功，请重新解析或重试。", InfoBarSeverity.Success); }
            else if (result.Outcome == LoginOutcome.Failed && result.Message != null) Show(result.Message, InfoBarSeverity.Warning);
        }
        else if (youtubeRecovery) App.Main.OpenYoutubeSettings();
        else if (audioRecovery) App.Main.OpenAudioSettings();
        else App.Main.OpenSettings();
    }

    private void ResultContainer_Changing(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        if (!args.InRecycleQueue) args.ItemContainer.IsEnabled = args.Item is not ResultRow row || row.Item.X?.Available != false;
    }

    private void SelectAll_Click(object sender, RoutedEventArgs e)
    {
        var selected = Results.SelectedItems.OfType<ResultRow>().ToHashSet();
        updatingQuality = true;
        try
        {
            foreach (var row in Results.Items.OfType<ResultRow>().Where(row => row.Item.X?.Available != false && !selected.Contains(row)))
                Results.SelectedItems.Add(row);
        }
        finally { updatingQuality = false; }
        Estimate_Changed(this, null!);
    }

    private async void Estimate_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!updatingQuality) UpdateDismissResultsAction();
        if (updatingQuality || parsing != null || searchRequest != null || showingCollections || closingResults || preparingDownloads || Results == null || SizeSummary == null || NeteaseQualityBox == null) return;
        if ((pageInactive && pendingQuickIntent != HomeQuickPendingIntent.AutoDownload) || App.Main is { IsExiting: true })
        {
            needsEstimate = Results.SelectedItems.Count > 0;
            return;
        }
        needsEstimate = false;
        estimating?.Cancel();
        using var request = new CancellationTokenSource(); estimating = request; var ct = request.Token;
        var selected = Results.SelectedItems.OfType<ResultRow>().ToArray();
        var anyAudio = resolvedItems.Any(AudioMode);
        UiMotion.SetVisibilityAnimated(ExportBox, anyAudio, offsetY: -4, revealMs: 180, hideMs: 120);
        UiMotion.SetVisibilityAnimated(RateBox, anyAudio && ExportBox.SelectedIndex == 1, offsetY: -4, revealMs: 180, hideMs: 120);
        UiMotion.SetVisibilityAnimated(ModeBox, resolvedItems.Any(i => !AudioOnly(i) && !i.IsExternalDirectMedia && (i.X == null || i.X.HasAudio)), offsetY: -4, revealMs: 180, hideMs: 120);
        var video = selected.FirstOrDefault(row => VideoQuality(row.Item))?.Item;
        UiMotion.SetVisibilityAnimated(QualityBox, video != null, offsetY: -4, revealMs: 180, hideMs: 120);
        SyncHomeDanmakuControls();
        SyncHomeCompressControls();
        SetNeteaseQuality(selected);
        foreach (var row in Results.Items.OfType<ResultRow>())
        {
            if (row.Item.X?.Kind == "gif") row.GifLabel = gifExports.Contains(row.Id) ? "动图格式：GIF" : "动图格式：原始 MP4";
            row.AudioVisibility = AudioMode(row.Item) && row.Item.Netease == null ? Visibility.Visible : Visibility.Collapsed;
            row.FileName = NameFor(row.Item); row.SizeText = row.Item.X?.Available == false ? "此附件没有可下载的格式" : "";
        }
        UiMotion.SetVisibilityAnimated(SizeSummary, selected.Length > 0, offsetY: -3, revealMs: 160, hideMs: 110);
        if (selected.Length > 0) SizeSummary.Text = "正在估算大小…";
        DownloadButton.IsEnabled = false;
        if (DownloadButtonLabel != null) DownloadButtonLabel.Text = selected.Length > 0 ? $"下载选中内容 ({selected.Length})" : "下载选中内容";
        var summaryEntries = new List<SelectionSizeEntry>(selected.Length);
        var configuredDanmaku = App.Services.Settings.BiliDanmaku;
        var gpuBurnAvailable = WindowsGpuDanmakuBurner.IsAvailable;
        bool ready = true;
        try
        {
            if (selected.Length == 0) return;
            if (video != null && videoQualityReference != video.Id)
                await SetVideoQualityAsync(video, (QualityBox.SelectedItem as MediaVariant)?.Quality, ct);
            foreach (var row in selected)
            {
                if (row.Item.IsExternalDirectMedia)
                {
                    row.SizeText = Extension(row.Item).TrimStart('.').ToUpperInvariant();
                    summaryEntries.Add(new SelectionSizeEntry(NormalBytes: null));
                }
                else if (row.Item.X is { } x && !VideoQuality(row.Item) && !AudioMode(row.Item))
                {
                    var bytes = x.Kind == "markdown" ? System.Text.Encoding.UTF8.GetByteCount(x.Markdown ?? "") : x.Bytes;
                    row.SizeText = Extension(row.Item).TrimStart('.').ToUpperInvariant() + "  " + MediaSize.Format(bytes);
                    summaryEntries.Add(new SelectionSizeEntry(NormalBytes: bytes));
                }
                else if (AudioMode(row.Item))
                {
                    var selection = CaptureAudio(row.Item);
                    var audio = await AudioForAsync(row.Item, selection, ct);
                    ct.ThrowIfCancellationRequested();
                    row.AudioChoice = selection.NeteaseCode is { } code
                        ? "音质：" + NeteaseQuality.LevelFor(code).Label
                        : trackIds.ContainsKey(row.Id) ? "音质：" + audio.Track.Codec : "音质：自动最高";
                    row.SizeText = row.Item.Netease != null ? row.AudioChoice + "  " + audio.Summary : audio.Summary;
                    row.FileName = NameFor(row.Item, audio.Extension, selection.NeteaseCode, audio);
                    summaryEntries.Add(new SelectionSizeEntry(NormalBytes: audio.EstimatedBytes));
                }
                else
                {
                    if (!estimates.TryGetValue(row.Id, out var variants)) { variants = await App.Services.Media.GetVariantsAsync(row.Item, ct); ct.ThrowIfCancellationRequested(); estimates[row.Id] = variants; }
                    var actual = QualityBox.SelectedItem is MediaVariant limit ? AtMost(variants, limit, row.Item) : null;
                    var burnProfile = actual == null
                        ? DanmakuBurnProfile.None
                        : MediaSize.ResolveBurnProfile(
                            row.Item, configuredDanmaku, homeIncludeRegularDanmaku, homeIncludeAdvancedDanmaku);
                    row.SizeText = actual == null
                        ? "无兼容画质，可选择音频"
                        : burnProfile != DanmakuBurnProfile.None ? actual.BurnDisplayLabel(burnProfile, gpuBurnAvailable) : actual.DisplayLabel;
                    row.FileName = NameFor(row.Item, Extension(row.Item), actual?.Quality);
                    ready &= actual != null;
                    summaryEntries.Add(burnProfile != DanmakuBurnProfile.None
                        ? new SelectionSizeEntry(
                            NormalBytes: actual!.EstimatedBytes,
                            BurnEstimate: actual.EstimateBurn(burnProfile),
                            BurnProfile: burnProfile,
                            BurnUnpredictable: !gpuBurnAvailable)
                        : new SelectionSizeEntry(NormalBytes: actual?.EstimatedBytes));
                }
            }
            DownloadButton.IsEnabled = ready;
            var baseSummary = MediaSize.FormatSelectionSummary(summaryEntries);
            if (homeCompressVideo && selected.Any(r => VideoQuality(r.Item)))
            {
                var videoOrigTotal = summaryEntries.Where(e => !e.IsBurn && e.NormalBytes is > 0).Sum(e => e.NormalBytes!.Value);
                if (videoOrigTotal > 0 && VideoCompressionPolicy.EstimateCompressedRange(videoOrigTotal, homeCompressPreset, App.Services.VideoCompressor.HasNativeHevcEncoder) is { } range)
                {
                    SizeSummary.Text = $"{baseSummary} · {VideoCompressionPolicy.PresetLabel(homeCompressPreset)}压缩预计 {MediaSize.FormatRange(range.LowBytes, range.HighBytes)}";
                }
                else
                {
                    SizeSummary.Text = $"{baseSummary} · 已开启{VideoCompressionPolicy.PresetLabel(homeCompressPreset)}视频压缩";
                }
            }
            else
            {
                SizeSummary.Text = baseSummary;
            }
            SyncActiveCacheSnapshot();
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            if (ct.IsCancellationRequested) return;
            DisarmQuickPendingIntent();
            DownloadButton.IsEnabled = false; Recovery(ex); RetryButton.Visibility = Visibility.Visible;
            Show(ex is BiliException ? ex.Message : "无法获取画质，请重试。", InfoBarSeverity.Warning);
        }
        finally
        {
            if (ReferenceEquals(estimating, request))
            {
                estimating = null;
                RefreshQuickActions();
                await TryTriggerArmedAutoDownloadAsync();
            }
        }
    }

    private static MediaVariant? AtMost(IReadOnlyList<MediaVariant> variants, MediaVariant limit, MediaItem item)
    {
        if ((item.UsesBridge || item.X != null) == (limit.FormatId != null)) return variants.Where(v => v.Quality <= limit.Quality).MaxBy(v => v.Quality);
        int Height(MediaVariant v) => v.FormatId != null ? v.Height : v.Quality switch
        {
            <= 6 => 240, <= 16 => 360, <= 32 => 480, <= 74 => 720, <= 116 => 1080, <= 126 => 2160, _ => 4320
        };
        return variants.Where(v => Height(v) <= Height(limit)).MaxBy(Height);
    }

    private bool homeIncludeRegularDanmaku;
    private bool homeIncludeAdvancedDanmaku;
    private bool homeIncludeBvidIntro = true;
    private bool HomeDanmakuExpanded => homeIncludeRegularDanmaku || homeIncludeAdvancedDanmaku;
    private double danmakuSplitProgress;
    private double danmakuSplitVelocity;
    private Microsoft.UI.Dispatching.DispatcherQueueTimer? danmakuSplitTimer;

    private void SyncHomeDanmakuControls(bool animateSplit = false)
    {
        if (HomeDanmakuOptionsRow == null) return;
        var hasBiliVideo = !searchMode && resolvedItems.Any(i => i.Cid > 0 && !i.UsesBridge && i.Netease == null && i.X == null && !AudioMode(i));
        UiMotion.SetVisibilityAnimated(HomeDanmakuOptionsRow, hasBiliVideo, offsetY: -4, revealMs: 180, hideMs: 120);
        if (!hasBiliVideo) return;

        var expanded = HomeDanmakuExpanded;
        HomeIncludeDanmakuLabel.Text = expanded ? "普通弹幕" : "附带 B 站弹幕";
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(HomeIncludeDanmakuToggle, HomeIncludeDanmakuLabel.Text);
        HomeIncludeBvidIntroLabel.Text = expanded ? "BV 号" : "原视频 BV 号";
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(HomeIncludeBvidIntroToggle, "原视频 BV 号");
        ApplyHomeToggleStyle(HomeIncludeDanmakuToggle, HomeIncludeDanmakuLabel, expanded && homeIncludeRegularDanmaku);
        ApplyHomeToggleStyle(HomeIncludeAdvancedToggle, HomeIncludeAdvancedLabel, expanded && homeIncludeAdvancedDanmaku);
        ApplyHomeToggleStyle(HomeIncludeBvidIntroToggle, HomeIncludeBvidIntroLabel, homeIncludeBvidIntro);

        var target = expanded ? 1.0 : 0.0;
        if (!animateSplit)
        {
            danmakuSplitTimer?.Stop();
            danmakuSplitProgress = target;
            danmakuSplitVelocity = 0.0;
            LayoutHomeDanmakuSplitRow(danmakuSplitProgress);
        }
        else
        {
            StartDanmakuSplitAnimation();
        }
    }

    private void StartDanmakuSplitAnimation()
    {
        if (danmakuSplitTimer == null)
        {
            danmakuSplitTimer = DispatcherQueue.CreateTimer();
            danmakuSplitTimer.Interval = TimeSpan.FromMilliseconds(16);
            danmakuSplitTimer.Tick += (_, _) =>
            {
                const double dt = 0.016;
                const double stiffness = 340.0;
                const double damping = 32.0;
                var target = HomeDanmakuExpanded ? 1.0 : 0.0;
                var force = (target - danmakuSplitProgress) * stiffness;
                danmakuSplitVelocity = (danmakuSplitVelocity + force * dt) * Math.Max(0.0, 1.0 - damping * dt);
                danmakuSplitProgress = Math.Clamp(danmakuSplitProgress + danmakuSplitVelocity * dt, 0.0, 1.0);
                if (Math.Abs(target - danmakuSplitProgress) < 0.002 && Math.Abs(danmakuSplitVelocity) < 0.01)
                {
                    danmakuSplitProgress = target;
                    danmakuSplitVelocity = 0.0;
                    danmakuSplitTimer.Stop();
                }
                LayoutHomeDanmakuSplitRow(danmakuSplitProgress);
            };
        }
        if (!danmakuSplitTimer.IsRunning) danmakuSplitTimer.Start();
    }

    private void HomeDanmakuOptionsRow_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        LayoutHomeDanmakuSplitRow(danmakuSplitProgress);
    }

    private void LayoutHomeDanmakuSplitRow(double t)
    {
        if (HomeDanmakuOptionsRow == null) return;
        var totalW = HomeDanmakuOptionsRow.ActualWidth;
        if (totalW <= 4) return;
        const double gap = 8.0;
        var clamped = Math.Clamp(t, 0.0, 1.0);
        var wTwo = Math.Max(0.0, (totalW - gap) / 2.0);
        var wThree = Math.Max(0.0, (totalW - 2.0 * gap) / 3.0);
        var w1 = wTwo + (wThree - wTwo) * clamped;
        var w3 = wTwo + (wThree - wTwo) * clamped;
        var gap12 = gap * clamped;
        var w2 = Math.Max(0.0, totalW - w1 - w3 - gap12 - gap);

        HomeIncludeDanmakuToggle.Width = w1;
        Canvas.SetLeft(HomeIncludeDanmakuToggle, 0);
        Canvas.SetTop(HomeIncludeDanmakuToggle, 0);

        var showAdv = clamped > 0.02 && w2 >= 2.0;
        HomeIncludeAdvancedToggle.Visibility = showAdv ? Visibility.Visible : Visibility.Collapsed;
        HomeIncludeAdvancedToggle.IsHitTestVisible = clamped > 0.45;
        if (showAdv)
        {
            HomeIncludeAdvancedToggle.Width = w2;
            HomeIncludeAdvancedToggle.Opacity = Math.Clamp((clamped - 0.12) / 0.88, 0.0, 1.0);
            Canvas.SetLeft(HomeIncludeAdvancedToggle, w1 + gap12);
            Canvas.SetTop(HomeIncludeAdvancedToggle, 0);
        }

        HomeIncludeBvidIntroToggle.Width = w3;
        Canvas.SetLeft(HomeIncludeBvidIntroToggle, totalW - w3);
        Canvas.SetTop(HomeIncludeBvidIntroToggle, 0);
    }

    private void ApplyHomeToggleStyle(Button button, TextBlock label, bool active)
    {
        button.IsEnabled = true;
        var radix = Application.Current.Resources.MergedDictionaries.FirstOrDefault(d =>
            d.Source?.OriginalString.EndsWith("RadixTheme.xaml", StringComparison.OrdinalIgnoreCase) == true);
        var dict = radix != null ? (ResourceDictionary)radix.ThemeDictionaries[ActualTheme == ElementTheme.Light ? "Light" : "Default"] : null;
        if (dict != null)
        {
            button.Background = (Brush)dict[active ? "SaltAccentSoftBackgroundBrush" : "SaltSubCardBackgroundBrush"];
            button.BorderBrush = (Brush)dict[active ? "AccentFillColorDefaultBrush" : "CardStrokeColorDefaultBrush"];
            label.Foreground = (Brush)dict[active ? "SaltAccentSoftForegroundBrush" : "RadixSecondaryTextBrush"];
        }
        label.FontWeight = active ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal;
        if (!ReferenceEquals(button, HomeIncludeAdvancedToggle) &&
            !ReferenceEquals(button, HomeCompressLightBtn) &&
            !ReferenceEquals(button, HomeCompressBalancedBtn) &&
            !ReferenceEquals(button, HomeCompressCompactBtn))
            button.Opacity = 1.0;
    }

    private void HomeIncludeDanmaku_Click(object sender, RoutedEventArgs e)
    {
        if (!HomeDanmakuExpanded)
        {
            homeIncludeRegularDanmaku = true;
            homeIncludeAdvancedDanmaku = App.Services.Settings.EffectiveDanmakuStyle.IncludeAdvancedDanmaku;
        }
        else
        {
            homeIncludeRegularDanmaku = !homeIncludeRegularDanmaku;
        }
        SyncHomeDanmakuControls(animateSplit: true);
        Estimate_Changed(this, null!);
    }

    private void HomeIncludeAdvanced_Click(object sender, RoutedEventArgs e)
    {
        if (!HomeDanmakuExpanded) return;
        homeIncludeAdvancedDanmaku = !homeIncludeAdvancedDanmaku;
        SyncHomeDanmakuControls(animateSplit: true);
        Estimate_Changed(this, null!);
    }

    private void HomeIncludeBvidIntro_Click(object sender, RoutedEventArgs e)
    {
        homeIncludeBvidIntro = !homeIncludeBvidIntro;
        SyncHomeDanmakuControls(animateSplit: true);
    }

    private bool homeCompressVideo;
    private VideoCompressionPreset homeCompressPreset = VideoCompressionPreset.Balanced;
    private double compressSplitProgress;
    private double compressSplitVelocity;
    private Microsoft.UI.Dispatching.DispatcherQueueTimer? compressSplitTimer;

    private void SyncHomeCompressControls(bool animateSplit = false)
    {
        if (HomeCompressOptionsRow == null) return;
        var hasVideo = !searchMode && resolvedItems.Any(VideoQuality);
        UiMotion.SetVisibilityAnimated(HomeCompressOptionsRow, hasVideo, offsetY: -4, revealMs: 180, hideMs: 120);
        if (!hasVideo) return;

        HomeCompressToggleLabel.Text = homeCompressVideo ? "压缩体积" : "压缩视频体积（尽量保持原画质）";
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(HomeCompressToggle, HomeCompressToggleLabel.Text);
        ApplyHomeToggleStyle(HomeCompressToggle, HomeCompressToggleLabel, homeCompressVideo);
        ApplyHomeToggleStyle(HomeCompressLightBtn, HomeCompressLightLabel, homeCompressVideo && homeCompressPreset == VideoCompressionPreset.Light);
        ApplyHomeToggleStyle(HomeCompressBalancedBtn, HomeCompressBalancedLabel, homeCompressVideo && homeCompressPreset == VideoCompressionPreset.Balanced);
        ApplyHomeToggleStyle(HomeCompressCompactBtn, HomeCompressCompactLabel, homeCompressVideo && homeCompressPreset == VideoCompressionPreset.Compact);

        var target = homeCompressVideo ? 1.0 : 0.0;
        if (!animateSplit)
        {
            compressSplitTimer?.Stop();
            compressSplitProgress = target;
            compressSplitVelocity = 0.0;
            LayoutHomeCompressSplitRow(compressSplitProgress);
        }
        else
        {
            StartCompressSplitAnimation();
        }
    }

    private void StartCompressSplitAnimation()
    {
        if (compressSplitTimer == null)
        {
            compressSplitTimer = DispatcherQueue.CreateTimer();
            compressSplitTimer.Interval = TimeSpan.FromMilliseconds(16);
            compressSplitTimer.Tick += (_, _) =>
            {
                const double dt = 0.016;
                const double stiffness = 340.0;
                const double damping = 32.0;
                var target = homeCompressVideo ? 1.0 : 0.0;
                var force = (target - compressSplitProgress) * stiffness;
                compressSplitVelocity = (compressSplitVelocity + force * dt) * Math.Max(0.0, 1.0 - damping * dt);
                compressSplitProgress = Math.Clamp(compressSplitProgress + compressSplitVelocity * dt, 0.0, 1.0);
                if (Math.Abs(target - compressSplitProgress) < 0.002 && Math.Abs(compressSplitVelocity) < 0.01)
                {
                    compressSplitProgress = target;
                    compressSplitVelocity = 0.0;
                    compressSplitTimer.Stop();
                }
                LayoutHomeCompressSplitRow(compressSplitProgress);
            };
        }
        if (!compressSplitTimer.IsRunning) compressSplitTimer.Start();
    }

    private void HomeCompressOptionsRow_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        LayoutHomeCompressSplitRow(compressSplitProgress);
    }

    private void LayoutHomeCompressSplitRow(double t)
    {
        if (HomeCompressOptionsRow == null) return;
        var totalW = HomeCompressOptionsRow.ActualWidth;
        if (totalW <= 4) return;
        const double gap = 6.0;
        var clamped = Math.Clamp(t, 0.0, 1.0);
        var wFour = Math.Max(0.0, (totalW - 3.0 * gap) / 4.0);
        var wToggle = totalW + (wFour - totalW) * clamped;
        HomeCompressToggle.Width = wToggle;
        Canvas.SetLeft(HomeCompressToggle, 0);
        Canvas.SetTop(HomeCompressToggle, 0);

        var showPresets = clamped > 0.02 && wFour >= 2.0;
        var remaining = Math.Max(0.0, totalW - wToggle - gap * clamped);
        var presetW = showPresets ? Math.Max(0.0, (remaining - 2.0 * gap * clamped) / 3.0) : 0.0;
        var opacity = Math.Clamp((clamped - 0.12) / 0.88, 0.0, 1.0);
        var presets = new[] { HomeCompressLightBtn, HomeCompressBalancedBtn, HomeCompressCompactBtn };
        for (var i = 0; i < presets.Length; i++)
        {
            var btn = presets[i];
            btn.Visibility = showPresets && presetW >= 2.0 ? Visibility.Visible : Visibility.Collapsed;
            btn.IsHitTestVisible = clamped > 0.45;
            if (btn.Visibility == Visibility.Visible)
            {
                btn.Width = presetW;
                btn.Opacity = opacity;
                Canvas.SetLeft(btn, wToggle + gap * clamped + i * (presetW + gap * clamped));
                Canvas.SetTop(btn, 0);
            }
        }
    }

    private void HomeCompressToggle_Click(object sender, RoutedEventArgs e)
    {
        homeCompressVideo = !homeCompressVideo;
        SyncHomeCompressControls(animateSplit: true);
        Estimate_Changed(this, null!);
    }

    private void HomeCompressPreset_Click(object sender, RoutedEventArgs e)
    {
        if (!homeCompressVideo || sender is not Button { Tag: string tag }) return;
        homeCompressPreset = tag switch
        {
            "Light" => VideoCompressionPreset.Light,
            "Compact" => VideoCompressionPreset.Compact,
            _ => VideoCompressionPreset.Balanced,
        };
        SyncHomeCompressControls(animateSplit: false);
        UiMotion.AnimateScalePulse((UIElement)sender);
        Estimate_Changed(this, null!);
    }

    private void Show(string text, InfoBarSeverity severity)
    {
        var hasActions = LoginButton.Visibility == Visibility.Visible || RetryButton.Visibility == Visibility.Visible || ComponentButton.Visibility == Visibility.Visible;
        UiMotion.ShowAnimatedNotice(NoticeHost, Notice, NoticeProgress, text, severity, hasActions, noticeCts, c => noticeCts = c);
    }
}
