using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Storage.Pickers;

namespace BiliDownload_Windows.Pages;

public sealed partial class SettingsPage : Page
{
    private CancellationTokenSource? componentDownload;
    private CancellationTokenSource? noticeCts;
    private CancellationTokenSource? pageLifetime;
    private CancellationTokenSource? biliValidation;
    private CancellationTokenSource? neteaseValidation;
    private CancellationTokenSource? danmakuCapabilityCheck;
    private CancellationTokenSource? appUpdateCheck;
    private AppUpdateCheckResult? lastAppUpdateResult;
    private string selectedAccent = "Pink";
    private string selectedTheme = "Default";
    private string selectedDensity = "Standard";
    private readonly FrameworkElement[] settingsPanels;
    private readonly FrameworkElement[][] settingDescriptions;
    private int selectedTab;
    private bool initialized;
    private bool syncingControls;
    public sealed record NamingVariable(string Label, string Token);
    private static readonly MediaItem VideoNamingSample = new("video:123", "示例视频", "第二部分", "", MediaKind.Video,
        1, "BV1xx411c7mD", 123, 0, 2, "", 3, CollectionTitle: "示例合集");
    private static readonly MediaItem MusicNamingSample = new("ne:123", "示例歌曲", "", "", MediaKind.Video,
        0, "", 0, 0, 2, "", 3, PlaylistId: "ne:album:1", CollectionTitle: "示例专辑",
        Netease: new NeteaseSong("123", "示例歌手", "示例专辑", "", 0, 999, 0));

    public SettingsPage()
    {
        InitializeComponent();
        settingsPanels = [PanelGeneral, PanelAppearance, PanelAccounts, PanelStorage, PanelComponents];
        settingDescriptions = settingsPanels.Select(panel => FindSettingDescriptions(panel).ToArray()).ToArray();
        var settings = App.Services.Settings;
        VersionLabel.Text = $"BiliDownload  Windows {typeof(SettingsPage).Assembly.GetName().Version?.ToString(3) ?? "0.5.5"}";
        NamingVariables.ItemsSource = FileNaming.Variables.Select(variable => new NamingVariable(variable switch
        {
            "name" => "默认名称",
            "title" => "标题",
            "part" => "分项标题",
            "index" => "序号",
            "bvid" => "BV号",
            "id" => "编号",
            "artist" => "歌手",
            "album" => "专辑",
            "platform" => "平台",
            "quality" => "画质 / 音质",
            "collection" => "合集",
            _ => variable,
        }, "{" + variable + "}"));
        CloseBehaviorBox.SelectedValue = settings.CloseBehavior;
        DirectoryBox.Text = settings.DownloadDirectory;
        FfmpegBox.Text = settings.FfmpegPath;
        DetectSwitch.IsOn = settings.DetectOnActivate;
        MonitorSwitch.IsOn = settings.MonitorClipboard;
        AutoDownloadSwitch.IsOn = settings.AutoDownloadOnNotificationClick;

        var registryAutoStart = StartupManager.IsEnabled();
        var effectiveAutoStart = registryAutoStart || settings.AutoStartOnBoot;
        if (registryAutoStart != settings.AutoStartOnBoot && !UiMotion.IsSmokeTest)
        {
            effectiveAutoStart = registryAutoStart;
        }
        AutoStartSwitch.IsOn = effectiveAutoStart;
        StartMinimizedSwitch.IsOn = settings.StartMinimizedOnBoot;
        StartMinimizedRow.Visibility = effectiveAutoStart ? Visibility.Visible : Visibility.Collapsed;
        SyncPortableControls(settings);
        UiMotion.BindNoticeHost(NoticeHost, Notice, NoticeProgress, () => { noticeCts?.Cancel(); noticeCts?.Dispose(); noticeCts = null; });

        App.Services.Notifications.RefreshStatus();
        NotificationStatus.Text = App.Services.Notifications.Status;
        ComponentChoice.ItemsSource = App.Services.ComponentPackages;
        ComponentChoice.SelectedIndex = 0;
        RefreshYoutubeAccount();
        RefreshNeteaseAccount();

        initialized = true;
        ActualThemeChanged += (_, _) => RefreshTheme();
        Unloaded += (_, _) =>
        {
            App.Services.Queue.RecycleBinChanged -= OnSettingsRecycleBinChanged;
            pageLifetime?.Cancel();
            pageLifetime?.Dispose();
            pageLifetime = null;
            ShortcutSettings.CancelCapture();
            componentDownload?.Cancel();
            noticeCts?.Cancel();
            danmakuCapabilityCheck?.Cancel();
            appUpdateCheck?.Cancel();
        };
        Loaded += async (_, _) =>
        {
            App.Services.Queue.RecycleBinChanged += OnSettingsRecycleBinChanged;
            RefreshRecycleBinSummary();
            pageLifetime = new();
            var token = pageLifetime.Token;
            AccountLoginButton.IsEnabled = true;
            NeteaseLoginButton.IsEnabled = NeteaseMoreButton.IsEnabled = true;
            SyncClipboardSettings();
            RefreshComponents();
            RefreshNeteaseAccount();
            RefreshYoutubeAccount();
            RefreshTheme();
            UpdateCategoryTabs(animate: false);
            if (selectedTab == 3) _ = RefreshBiliDanmakuHintAsync();
            await Task.WhenAll(RefreshAccountAsync(token), ValidateNeteaseAsync(token));
        };
    }

    private bool IsActivePage(CancellationToken token) =>
        !token.IsCancellationRequested && IsLoaded && XamlRoot != null && !App.Main.IsExiting;

    private void UpdateAutoStartCaption(bool enabled, bool animate = true)
    {
        var disabledByTaskManager = enabled && StartupManager.IsDisabledByTaskManager();
        AutoStartCaption.Text = disabledByTaskManager
            ? "已在 Windows 任务管理器中被禁用；重新开关此项可恢复自启。"
            : "登录 Windows 时自动启动 BiliDownload（当前用户，免管理员权限）";
        SetSettingRowVisibility(AutoStartCaption, disabledByTaskManager || ShowSettingDescriptionsSwitch.IsOn, animate);
    }

    private void SelectTab(int index, bool animate = true)
    {
        index = Math.Clamp(index, 0, settingsPanels.Length - 1);
        if (selectedTab == index) return;
        if (selectedTab == 1) ShortcutSettings.CancelCapture();
        selectedTab = index;
        UpdateCategoryTabs(animate);
        SettingsScrollViewer.ChangeView(null, 0, null, disableAnimation: !animate || UiMotion.IsSmokeTest);
        for (var i = 0; i < settingsPanels.Length; i++)
        {
            if (i == selectedTab)
            {
                UiMotion.AnimateReveal(settingsPanels[i], fromOffsetY: 6, durationMs: animate ? 180 : 0);
            }
            else
            {
                UiMotion.AnimateHide(settingsPanels[i], durationMs: 0);
            }
        }
        if (index == 1)
        {
            DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
            {
                if (selectedTab != index || !IsLoaded) return;
                UpdateThemeSegment(animate: false);
                UpdateDensitySegment(animate: false);
            });
        }
        if (selectedTab == 3) _ = RefreshBiliDanmakuHintAsync();
        else danmakuCapabilityCheck?.Cancel();
    }

    private void CategoryTab_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement el && el.Tag is string s && int.TryParse(s, out var idx))
            SelectTab(idx, animate: true);
    }

    private void CategorySegment_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateCategoryTabs(animate: false);

    private void OnSettingsRecycleBinChanged() => DispatcherQueue.TryEnqueue(RefreshRecycleBinSummary);

    private void RefreshRecycleBinSummary()
    {
        if (RecycleBinSummaryText == null) return;
        var count = App.Services.Queue.RecycleBinSnapshot().Count;
        var policy = RecycleBinPolicy.AutoDeleteLabel(App.Services.Settings.RecycleBinAutoDeleteDays);
        RecycleBinSummaryText.Text = count > 0 ? $"当前 {count} 条记录 · {policy}" : $"暂无记录 · {policy}";
    }

    private void OpenRecycleBin_Click(object sender, RoutedEventArgs e) => App.Main.OpenRecycleBin();

    private async void CheckAppUpdate_Click(object sender, RoutedEventArgs e)
    {
        if (appUpdateCheck != null) return;
        var currentVersion = typeof(SettingsPage).Assembly.GetName().Version?.ToString(3) ?? "0.5.5";
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(pageLifetime?.Token ?? CancellationToken.None);
        appUpdateCheck = cts;
        CheckAppUpdateButton.IsEnabled = false;
        AppUpdateProgress.IsActive = true;
        AppUpdateProgress.Visibility = Visibility.Visible;
        AppUpdateStatusText.Text = "正在检查 GitHub 最新版本…";
        OpenAppUpdateButton.Visibility = Visibility.Collapsed;
        UiMotion.SetVisibilityAnimated(AppUpdateStatusRow, true, offsetY: -4, revealMs: 180, hideMs: 120);
        try
        {
            var result = await AppUpdateChecker.CheckAsync(currentVersion, () => App.Services.Settings.EffectiveNetwork, cts.Token);
            if (!IsActivePage(cts.Token)) return;
            lastAppUpdateResult = result;
            if (result.Status == AppUpdateStatus.UpdateAvailable)
            {
                AppUpdateStatusText.Text = $"发现新版本 v{result.Latest.Version}（当前 v{result.CurrentVersion}）";
                OpenAppUpdateButton.Visibility = Visibility.Visible;
                await ShowAppUpdateDialogAsync(result);
            }
            else
            {
                AppUpdateStatusText.Text = $"当前已是最新版本（v{result.CurrentVersion}）。";
                OpenAppUpdateButton.Visibility = Visibility.Collapsed;
                Show($"当前已是最新版本（v{result.CurrentVersion}）。", InfoBarSeverity.Success);
            }
        }
        catch (OperationCanceledException) when (cts.IsCancellationRequested) { }
        catch (Exception ex)
        {
            if (!IsActivePage(cts.Token)) return;
            var msg = ex is BiliException ? ex.Message : "检查更新失败，请检查网络或代理设置后重试。";
            AppUpdateStatusText.Text = msg;
            OpenAppUpdateButton.Visibility = Visibility.Collapsed;
            Show(msg, InfoBarSeverity.Warning);
        }
        finally
        {
            if (ReferenceEquals(appUpdateCheck, cts)) appUpdateCheck = null;
            CheckAppUpdateButton.IsEnabled = true;
            AppUpdateProgress.IsActive = false;
            AppUpdateProgress.Visibility = Visibility.Collapsed;
        }
    }

    private async void OpenAppUpdate_Click(object sender, RoutedEventArgs e)
    {
        if (lastAppUpdateResult is { Status: AppUpdateStatus.UpdateAvailable } result)
            await ShowAppUpdateDialogAsync(result);
    }

    private Task ShowAppUpdateDialogAsync(AppUpdateCheckResult result) =>
        !IsLoaded || XamlRoot is not { } root ? Task.CompletedTask : ShowAppUpdateDialogAsync(root, result);

    internal static async Task ShowAppUpdateDialogAsync(XamlRoot root, AppUpdateCheckResult result)
    {
        var panel = new StackPanel { Spacing = 10 };
        panel.Children.Add(new TextBlock
        {
            Text = $"当前版本 v{result.CurrentVersion} → 最新版本 v{result.Latest.Version}",
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        });
        var notesText = string.IsNullOrWhiteSpace(result.Latest.Notes)
            ? "暂无更新说明，可前往 GitHub Release 页面查看详情。"
            : result.Latest.Notes;
        panel.Children.Add(new ScrollViewer
        {
            MaxHeight = 280,
            Content = new TextBlock
            {
                Text = notesText,
                TextWrapping = TextWrapping.Wrap,
                IsTextSelectionEnabled = true,
            },
        });
        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = $"发现新版本 v{result.Latest.Version}",
            Content = panel,
            PrimaryButtonText = "前往下载",
            SecondaryButtonText = result.Latest.DownloadUrl != result.Latest.ReleaseUrl ? "查看发布页" : "",
            CloseButtonText = "稍后再说",
            DefaultButton = ContentDialogButton.Primary,
        };
        var outcome = await DialogCoordinator.ShowAsync(dialog);
        var url = outcome switch
        {
            ContentDialogResult.Primary => result.Latest.DownloadUrl,
            ContentDialogResult.Secondary => result.Latest.ReleaseUrl,
            _ => null,
        };
        if (url != null && Uri.TryCreate(url, UriKind.Absolute, out var uri))
        {
            await Windows.System.Launcher.LaunchUriAsync(uri);
        }
    }

    private void UpdateCategoryTabs(bool animate, bool updatePill = true)
    {
        var buttons = new[] { TabBtnGeneral, TabBtnAppearance, TabBtnAccounts, TabBtnStorage, TabBtnComponents };
        ApplySegmentVisuals(CategoryPill, buttons, selectedTab, animate, updatePill);
    }

    public void SelectXAccount()
    {
        SelectTab(2, animate: false);
        XLoginButton.StartBringIntoView();
    }

    public void SelectNeteaseAccount()
    {
        SelectTab(2, animate: false);
        NeteaseLoginButton.StartBringIntoView();
    }

    public void SelectFullFfmpeg() => SelectComponent("ffmpeg-full");
    public void SelectYoutubeComponent() => SelectComponent("youtube");

    internal void SyncClipboardSettings()
    {
        var wasSyncing = syncingControls;
        syncingControls = true;
        try
        {
            DetectSwitch.IsOn = App.Services.Settings.DetectOnActivate;
            MonitorSwitch.IsOn = App.Services.Settings.MonitorClipboard;
        }
        finally { syncingControls = wasSyncing; }
    }

    private void SelectComponent(string id)
    {
        SelectTab(4, animate: false);
        ComponentChoice.SelectedItem = App.Services.ComponentPackages.FirstOrDefault(p => p.Id == id);
        InstallComponent.StartBringIntoView();
    }

    private void PersistInstant(Func<AppSettings, AppSettings> update, string? feedback = null)
    {
        if (!initialized || syncingControls) return;
        try
        {
            App.Services.SaveSettings(update(App.Services.Settings));
            if (!string.IsNullOrWhiteSpace(feedback)) Show(feedback, InfoBarSeverity.Success);
        }
        catch (Exception ex)
        {
            SyncClipboardSettings();
            Show(ex is BiliException ? ex.Message : "设置保存失败，请检查本地目录权限。", InfoBarSeverity.Error);
        }
    }

    private void AutoStartSwitch_Toggled(object sender, RoutedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var enable = AutoStartSwitch.IsOn;
        try
        {
            StartupManager.SetEnabled(enable);
            UiMotion.SetVisibilityAnimated(StartMinimizedRow, enable, offsetY: -4, revealMs: 190, hideMs: 130);
            UpdateAutoStartCaption(enable);
            PersistInstant(s => s with { AutoStartOnBoot = enable, StartMinimizedOnBoot = StartMinimizedSwitch.IsOn },
                enable ? "已开启开机自动启动" : "已关闭开机自动启动");
        }
        catch (Exception ex)
        {
            syncingControls = true;
            AutoStartSwitch.IsOn = !enable;
            syncingControls = false;
            Show(ex is BiliException ? ex.Message : "无法修改开机启动项，请检查系统权限或安全软件拦截。", InfoBarSeverity.Error);
        }
    }

    private void InstantSetting_Changed(object sender, RoutedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        if (ReferenceEquals(sender, ShowSettingDescriptionsSwitch) || ReferenceEquals(sender, ShowHomeQuickFabSwitch))
        {
            PersistInstant(s => ReferenceEquals(sender, ShowSettingDescriptionsSwitch)
                ? s with { ShowSettingDescriptions = ShowSettingDescriptionsSwitch.IsOn }
                : s with { ShowHomeQuickFab = ShowHomeQuickFabSwitch.IsOn });
            syncingControls = true;
            try { SyncInteractionSettings(App.Services.Settings, animateDescriptions: true); }
            finally { syncingControls = false; }
            return;
        }

        PersistInstant(s => s with
        {
            DetectOnActivate = DetectSwitch.IsOn,
            MonitorClipboard = MonitorSwitch.IsOn,
            AutoDownloadOnNotificationClick = AutoDownloadSwitch.IsOn,
            ExpandRelatedItems = ExpandRelatedSwitch.IsOn,
            StartMinimizedOnBoot = StartMinimizedSwitch.IsOn,
        });
    }

    private void SyncInteractionSettings(AppSettings settings, bool animateDescriptions = false)
    {
        ShowSettingDescriptionsSwitch.IsOn = settings.ShowSettingDescriptions;
        ShowHomeQuickFabSwitch.IsOn = settings.ShowHomeQuickFab;
        UpdateAutoStartCaption(AutoStartSwitch.IsOn, animateDescriptions && selectedTab == 0);
        for (var i = 0; i < settingDescriptions.Length; i++)
        {
            foreach (var description in settingDescriptions[i])
                SetSettingRowVisibility(description, settings.ShowSettingDescriptions, animateDescriptions && i == selectedTab);
        }
    }

    private static IEnumerable<FrameworkElement> FindSettingDescriptions(FrameworkElement element)
    {
        if (element.Tag is "SettingsDescription") yield return element;
        var children = element switch
        {
            Panel panel => panel.Children.OfType<FrameworkElement>(),
            Border { Child: FrameworkElement child } => [child],
            UserControl { Content: FrameworkElement child } => [child],
            ContentControl { Content: FrameworkElement child } => [child],
            _ => [],
        };
        foreach (var child in children)
        {
            foreach (var description in FindSettingDescriptions(child)) yield return description;
        }
    }

    private static void SetSettingRowVisibility(UIElement element, bool visible, bool animate = true) =>
        UiMotion.SetVisibilityAnimated(element, visible, revealMs: animate ? 180 : 0, hideMs: animate ? 140 : 0);

    private void AutoNavigation_Changed(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleSwitch toggle) return;
        PersistInstant(settings => ReferenceEquals(toggle, AutoJumpQueueSwitch)
            ? settings with { AutoJumpToQueueOnDownload = toggle.IsOn }
            : settings with { AutoJumpToCompletedOnFinish = toggle.IsOn });
    }

    private ProxyMode SelectedProxyMode => NetworkProxyModeBox.SelectedValue is string value && Enum.TryParse<ProxyMode>(value, out var mode)
        ? mode : ProxyMode.System;

    private void UpdateNetworkProxyAddressRow(bool animate = true) =>
        SetSettingRowVisibility(NetworkProxyAddressRow, SelectedProxyMode == ProxyMode.Custom, animate);

    private void NetworkProxyMode_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        UpdateNetworkProxyAddressRow();
        SetSettingRowVisibility(NetworkValidationText, false);
    }

    private void NetworkInput_Changed(object sender, TextChangedEventArgs e)
    {
        if (initialized && !syncingControls) SetSettingRowVisibility(NetworkValidationText, false);
    }

    private void SaveNetworkSettings_Click(object sender, RoutedEventArgs e)
    {
        var settings = App.Services.Settings;
        var mode = SelectedProxyMode;
        var address = mode == ProxyMode.Custom ? NetworkProxyAddressBox.Text : settings.EffectiveNetwork.ProxyAddress;
        NetworkSettings network;
        try
        {
            network = new NetworkSettings(mode, address, NetworkRealIpBox.Text).Validate();
        }
        catch (BiliException ex)
        {
            NetworkValidationText.Text = ex.Message;
            SetSettingRowVisibility(NetworkValidationText, true);
            return;
        }

        try
        {
            App.Services.SaveSettings(settings with { Network = network });
            NetworkProxyAddressBox.Text = network.ProxyAddress;
            NetworkRealIpBox.Text = network.NeteaseRealIp;
            SetSettingRowVisibility(NetworkValidationText, false);
            Show("网络设置已保存", InfoBarSeverity.Success);
        }
        catch (Exception)
        {
            NetworkValidationText.Text = "网络设置保存失败，请检查本地目录权限。";
            SetSettingRowVisibility(NetworkValidationText, true);
        }
    }

    private void AutoCollectionDirectory_Changed(object sender, RoutedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        PersistInstant(settings => settings with { AutoCollectionDirectory = AutoCollectionDirectorySwitch.IsOn });
        syncingControls = true;
        AutoCollectionDirectorySwitch.IsOn = App.Services.Settings.AutoCollectionDirectory;
        syncingControls = false;
    }

    private void DownloadExtras_Changed(object sender, RoutedEventArgs e)
    {
        PersistInstant(settings => settings with
        {
            SaveNeteaseLyrics = SaveNeteaseLyricsSwitch.IsOn,
            EmbedNeteaseLyrics = EmbedNeteaseLyricsSwitch.IsOn,
            DownloadVideoSubtitles = DownloadVideoSubtitlesSwitch.IsOn,
        });
    }

    private void BiliDanmaku_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        if (BiliDanmakuBox.SelectedValue is not string value || !Enum.TryParse<BiliDanmakuFormat>(value, out var format)) return;
        PersistInstant(settings => settings with { BiliDanmaku = format });
        if (App.Services.Settings.BiliDanmaku != format)
        {
            syncingControls = true;
            BiliDanmakuBox.SelectedValue = App.Services.Settings.BiliDanmaku.ToString();
            syncingControls = false;
        }
        _ = RefreshBiliDanmakuHintAsync();
    }

    private async Task RefreshBiliDanmakuHintAsync()
    {
        danmakuCapabilityCheck?.Cancel();
        SetSettingRowVisibility(BiliDanmakuComponentButton, false);
        var format = App.Services.Settings.BiliDanmaku;
        var hasNativeGpu = WindowsGpuDanmakuBurner.IsAvailable;
        var hint = format switch
        {
            BiliDanmakuFormat.EmbedMkv => "需要完整版 FFmpeg。无损封装 MKV 弹幕轨，可在 PotPlayer / MPV / VLC 中开关弹幕。",
            BiliDanmakuFormat.BurnMp4 when hasNativeGpu =>
                "使用 Windows 原生 D3D11 + Direct2D GPU 管线烧录弹幕（无需完整版 FFmpeg、支持彩色 Emoji、自动拉取全片分段弹幕），冷门编码自动回退 FFmpeg。",
            BiliDanmakuFormat.BurnMp4 => "当前设备未检测到可用硬件管线，烧录需完整版 FFmpeg。",
            _ => "",
        };
        if (hint.Length > 0) BiliDanmakuHint.Text = hint;
        SetSettingRowVisibility(BiliDanmakuHint, hint.Length > 0);
        if (hint.Length == 0 || (format == BiliDanmakuFormat.BurnMp4 && hasNativeGpu)) return;

        using var check = new CancellationTokenSource();
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(check.Token);
        timeout.CancelAfter(TimeSpan.FromSeconds(8));
        danmakuCapabilityCheck = check;
        bool supported = false;
        try
        {
            supported = await DanmakuMuxer.SupportsAsync(App.Services.ResolveFfmpeg(), format, timeout.Token);
        }
        catch (OperationCanceledException) when (timeout.IsCancellationRequested) { }
        finally
        {
            if (ReferenceEquals(danmakuCapabilityCheck, check)) danmakuCapabilityCheck = null;
        }
        if (!check.IsCancellationRequested && !supported)
            SetSettingRowVisibility(BiliDanmakuComponentButton, true);
    }

    private void SyncDanmakuStyleControls(DanmakuStyleSettings style)
    {
        if (DanmakuOpacitySlider == null) return;
        var n = style.Normalize();
        DanmakuOpacitySlider.Value = Math.Round(n.Opacity * 100);
        DanmakuFontScaleSlider.Value = Math.Round(n.FontScale, 2);
        DanmakuDurationSlider.Value = Math.Round(n.ScrollDurationSec, 1);
        DanmakuOutlineSlider.Value = Math.Round(n.OutlineWidth, 1);
        DanmakuWeightSlider.Value = n.MinWeight;
        DanmakuBoldCheck.IsChecked = n.Bold;
        DanmakuMergeDupCheck.IsChecked = n.MergeDuplicates;
        DanmakuBvidIntroCheck.IsChecked = n.ShowSourceBvidIntro;
        DanmakuAdvancedCheck.IsChecked = n.IncludeAdvancedDanmaku;
        DanmakuAreaBox.SelectedValue = n.DisplayAreaRatio switch
        {
            <= 0.37f => "0.25",
            <= 0.62f => "0.5",
            <= 0.87f => "0.75",
            _ => "1.0",
        };
        UpdateDanmakuStyleLabelsAndPreview(n);
    }

    private DanmakuStyleSettings ReadDanmakuStyleFromControls()
    {
        var area = DanmakuAreaBox.SelectedValue is string s && float.TryParse(s, System.Globalization.CultureInfo.InvariantCulture, out var a) ? a : 0.75f;
        return new DanmakuStyleSettings(
            Opacity: (float)(DanmakuOpacitySlider.Value / 100.0),
            FontScale: (float)DanmakuFontScaleSlider.Value,
            DisplayAreaRatio: area,
            ScrollDurationSec: (float)DanmakuDurationSlider.Value,
            OutlineWidth: (float)DanmakuOutlineSlider.Value,
            Bold: DanmakuBoldCheck.IsChecked != false,
            MergeDuplicates: DanmakuMergeDupCheck.IsChecked != false,
            MinWeight: (int)Math.Round(DanmakuWeightSlider.Value),
            ShowSourceBvidIntro: DanmakuBvidIntroCheck.IsChecked != false,
            IncludeAdvancedDanmaku: DanmakuAdvancedCheck.IsChecked != false).Normalize();
    }

    private CancellationTokenSource? sliderAnimCts;

    private void ApplySliderPrecisionSteps(bool precise)
    {
        if (DanmakuOpacitySlider == null) return;
        DanmakuOpacitySlider.StepFrequency = precise ? 1.0 : 5.0;
        DanmakuFontScaleSlider.StepFrequency = precise ? 0.01 : 0.05;
        DanmakuDurationSlider.StepFrequency = precise ? 0.1 : 0.5;
        DanmakuOutlineSlider.StepFrequency = precise ? 0.1 : 0.5;
        DanmakuWeightSlider.StepFrequency = 1.0;
    }

    private void UpdateDanmakuStyleLabelsAndPreview(DanmakuStyleSettings n)
    {
        DanmakuOpacityValueBtn.Content = $"{(int)Math.Round(n.Opacity * 100)}%";
        DanmakuFontScaleValueBtn.Content = $"{n.FontScale:0.00}x";
        DanmakuDurationValueBtn.Content = $"{n.ScrollDurationSec:0.0} 秒";
        DanmakuOutlineValueBtn.Content = $"{n.OutlineWidth:0.0} px";
        DanmakuWeightValueBtn.Content = n.MinWeight <= 0 ? "关闭" : $"≥ {n.MinWeight}";
        DanmakuStyleSummaryText.Text = $"不透明度 {(int)Math.Round(n.Opacity * 100)}%  字号 {n.FontScale:0.00}x  区域 {(int)Math.Round(n.DisplayAreaRatio * 100)}%";
        RenderDanmakuPreview(n);
    }

    private void RenderDanmakuPreview(DanmakuStyleSettings style)
    {
        if (DanmakuPreviewCanvas == null) return;
        DanmakuPreviewCanvas.Children.Clear();
        const double cw = 330.0;
        const double ch = 186.0;
        if (style.DisplayAreaRatio < 0.99f)
        {
            var yLine = ch * style.DisplayAreaRatio;
            DanmakuPreviewCanvas.Children.Add(new Microsoft.UI.Xaml.Shapes.Line
            {
                X1 = 0, Y1 = yLine, X2 = cw, Y2 = yLine,
                Stroke = ResolveThemeBrush("AccentFillColorDefaultBrush"),
                StrokeThickness = 1.2,
                StrokeDashArray = [4, 3],
                Opacity = 0.55,
            });
        }
        var samples = DanmakuLayoutEngine.SamplePreviewComments();
        var withIntro = DanmakuLayoutEngine.WithSourceBvidIntro(samples, DanmakuLayoutEngine.SamplePreviewBvid, style);
        var previewSource = DanmakuLayoutEngine.WithSampleAdvancedPreview(withIntro, style);
        var placed = DanmakuLayoutEngine.Layout(previewSource, 1920, 1080, style);
        var basePlacedCount = placed.Count(p => !p.IsAdvanced && p.Text != $"原视频：{DanmakuLayoutEngine.SamplePreviewBvid}");
        if (DanmakuPreviewCountText != null)
            DanmakuPreviewCountText.Text = style.IncludeAdvancedDanmaku
                ? $"实时预览 16:9  {basePlacedCount}/{samples.Count} 条 + 高级"
                : $"实时预览 16:9  {basePlacedCount}/{samples.Count} 条";
        const double scaleX = cw / 1920.0;
        const double scaleY = ch / 1080.0;
        var scale = Math.Min(scaleX, scaleY);
        foreach (var item in placed)
        {
            double x;
            double y;
            if (item.IsAdvanced)
            {
                var (px, py) = item.CurrentPosition(2600);
                x = px * scaleX;
                y = py * scaleY;
            }
            else
            {
                x = item.IsFixed
                    ? item.StartX * scaleX
                    : ((item.CurrentX(2600) + 1920f) % 1920f - item.WidthPx * 0.25f) * scaleX;
                y = item.TopY * scaleY;
            }
            var fs = Math.Max(5.0, item.FontPx * scale);
            var effectiveOpacity = item.CurrentOpacity(2600);
            if (effectiveOpacity <= 0.005f) continue;
            var a = (byte)Math.Clamp((int)Math.Round(effectiveOpacity * 255), 0, 255);
            var textX = x;

            if (item.IsHighLike)
            {
                var iconSize = fs * 0.92;
                var iconPath = new Microsoft.UI.Xaml.Shapes.Path
                {
                    Data = (Geometry)Microsoft.UI.Xaml.Markup.XamlBindingHelper.ConvertValue(
                        typeof(Geometry),
                        "M2,11 H6.4 V21 H2 Z M8.2,11.4 L12.2,4 Q13.2,2.2 14.9,3 Q16.1,3.8 15.4,6.2 L14.5,9.2 H19.6 Q22.1,9.2 21.7,11.8 L20.5,18.8 Q20.1,21.2 17.6,21.2 H9.4 Q8.2,21.2 8.2,19.8 Z"),
                    Width = iconSize,
                    Height = iconSize,
                    Stretch = Stretch.Uniform,
                    Fill = new SolidColorBrush(Windows.UI.Color.FromArgb(a, 0xFF, 0xD1, 0x5C)),
                    Stroke = new SolidColorBrush(Windows.UI.Color.FromArgb((byte)(a * 0.92), 0, 0, 0)),
                    StrokeThickness = Math.Max(0.8, item.OutlinePx * scale * 0.8),
                };
                Canvas.SetLeft(iconPath, x);
                Canvas.SetTop(iconPath, y + fs * 0.10);
                DanmakuPreviewCanvas.Children.Add(iconPath);
                textX = x + DanmakuLayoutEngine.HighLikeIconAdvancePx((float)fs);
            }

            Brush mainBrush;
            if (item.IsVipGradual)
            {
                var grad = new LinearGradientBrush
                {
                    StartPoint = new Windows.Foundation.Point(0, 0.5),
                    EndPoint = new Windows.Foundation.Point(1, 0.5),
                };
                grad.GradientStops.Add(new GradientStop { Offset = 0.0, Color = Windows.UI.Color.FromArgb(a, 0xFB, 0x72, 0x99) });
                grad.GradientStops.Add(new GradientStop { Offset = 0.55, Color = Windows.UI.Color.FromArgb(a, 0xFF, 0x98, 0xB9) });
                grad.GradientStops.Add(new GradientStop { Offset = 1.0, Color = Windows.UI.Color.FromArgb(a, 0xFF, 0xB8, 0x70) });
                mainBrush = grad;
            }
            else
            {
                var r = (byte)((item.RgbColor >> 16) & 0xFF);
                var g = (byte)((item.RgbColor >> 8) & 0xFF);
                var b = (byte)(item.RgbColor & 0xFF);
                mainBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(a, r, g, b));
            }

            var rotate = item.IsAdvanced && MathF.Abs(item.RotateZDeg) > 0.01f
                ? new RotateTransform { Angle = item.RotateZDeg }
                : null;
            if (!item.IsAdvanced || item.HasOutline)
            {
                var shadowBlock = new TextBlock
                {
                    Text = item.Text,
                    FontSize = fs,
                    FontWeight = item.Bold ? Microsoft.UI.Text.FontWeights.Bold : Microsoft.UI.Text.FontWeights.Normal,
                    Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb((byte)(a * 0.9), 0, 0, 0)),
                    RenderTransform = rotate == null ? null : new RotateTransform { Angle = item.RotateZDeg },
                };
                Canvas.SetLeft(shadowBlock, textX + Math.Max(1.0, item.OutlinePx * 0.6));
                Canvas.SetTop(shadowBlock, y + Math.Max(1.0, item.OutlinePx * 0.6));
                DanmakuPreviewCanvas.Children.Add(shadowBlock);
            }

            var mainBlock = new TextBlock
            {
                Text = item.Text,
                FontSize = fs,
                FontWeight = item.Bold ? Microsoft.UI.Text.FontWeights.Bold : Microsoft.UI.Text.FontWeights.Normal,
                Foreground = mainBrush,
                RenderTransform = rotate,
            };
            Canvas.SetLeft(mainBlock, textX);
            Canvas.SetTop(mainBlock, y);
            DanmakuPreviewCanvas.Children.Add(mainBlock);
        }
    }

    private async Task AnimateDanmakuSlidersToAsync(DanmakuStyleSettings target)
    {
        sliderAnimCts?.Cancel();
        var cts = new CancellationTokenSource();
        sliderAnimCts = cts;
        var ct = cts.Token;

        var startOp = DanmakuOpacitySlider.Value;
        var startFs = DanmakuFontScaleSlider.Value;
        var startDur = DanmakuDurationSlider.Value;
        var startOut = DanmakuOutlineSlider.Value;
        var startW = DanmakuWeightSlider.Value;

        var endOp = Math.Round(target.Opacity * 100);
        var endFs = Math.Round(target.FontScale, 2);
        var endDur = Math.Round(target.ScrollDurationSec, 1);
        var endOut = Math.Round(target.OutlineWidth, 1);
        var endW = (double)target.MinWeight;

        const int steps = 10;
        try
        {
            for (var i = 1; i <= steps; i++)
            {
                ct.ThrowIfCancellationRequested();
                var p = i / (double)steps;
                var ease = 1.0 - Math.Pow(1.0 - p, 3.0);
                syncingControls = true;
                try
                {
                    DanmakuOpacitySlider.Value = startOp + (endOp - startOp) * ease;
                    DanmakuFontScaleSlider.Value = startFs + (endFs - startFs) * ease;
                    DanmakuDurationSlider.Value = startDur + (endDur - startDur) * ease;
                    DanmakuOutlineSlider.Value = startOut + (endOut - startOut) * ease;
                    DanmakuWeightSlider.Value = startW + (endW - startW) * ease;
                }
                finally { syncingControls = false; }
                if (i < steps) await Task.Delay(14, ct);
            }
            syncingControls = true;
            try { SyncDanmakuStyleControls(target); }
            finally { syncingControls = false; }
        }
        catch (OperationCanceledException) { }
    }

    private async void DanmakuValuePill_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string tag }) return;
        var current = App.Services.Settings.EffectiveDanmakuStyle;
        var (title, min, max, cur, decimals, unit) = tag switch
        {
            "Opacity" => ("调整不透明度", 25.0, 100.0, Math.Round(current.Opacity * 100.0), 0, "%"),
            "FontScale" => ("调整字号缩放", 0.60, 1.50, Math.Round(current.FontScale, 2), 2, "x"),
            "Duration" => ("调整滚动时长", 4.5, 13.0, Math.Round(current.ScrollDurationSec, 1), 1, "秒"),
            "Outline" => ("调整描边粗细", 0.5, 3.0, Math.Round(current.OutlineWidth, 1), 1, "px"),
            "Weight" => ("调整智能权重过滤", 0.0, 10.0, (double)current.MinWeight, 0, ""),
            _ => ("", 0.0, 0.0, 0.0, 0, ""),
        };
        if (string.IsNullOrEmpty(title)) return;

        var format = decimals == 0 ? "0" : "0." + new string('0', decimals);
        var suffix = string.IsNullOrEmpty(unit) ? "" : " " + unit;
        var rangeText = $"范围：{min.ToString(format, System.Globalization.CultureInfo.InvariantCulture)} – {max.ToString(format, System.Globalization.CultureInfo.InvariantCulture)}{suffix}";
        var box = new TextBox
        {
            Text = cur.ToString(format, System.Globalization.CultureInfo.InvariantCulture),
            PlaceholderText = rangeText,
        };
        box.SelectAll();
        var err = new TextBlock
        {
            Foreground = ResolveThemeBrush("SystemFillColorCriticalBrush"),
            FontSize = 12,
            Visibility = Visibility.Collapsed,
        };
        var panel = new StackPanel { Spacing = 8 };
        panel.Children.Add(new TextBlock { Text = rangeText, Opacity = 0.75, FontSize = 12.5 });
        panel.Children.Add(box);
        panel.Children.Add(err);

        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot,
            Title = title,
            Content = panel,
            PrimaryButtonText = "确定",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
        };
        double parsed = cur;
        dialog.PrimaryButtonClick += (_, args) =>
        {
            if (!double.TryParse(box.Text.Trim(), System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out var val) ||
                !double.IsFinite(val) || val < min - 0.0005 || val > max + 0.0005)
            {
                err.Text = $"请输入 {rangeText} 内的有效数值";
                err.Visibility = Visibility.Visible;
                args.Cancel = true;
                return;
            }
            parsed = Math.Clamp(Math.Round(val, decimals), min, max);
        };
        if (await dialog.ShowAsync() != ContentDialogResult.Primary) return;

        var next = tag switch
        {
            "Opacity" => current with { Opacity = (float)(parsed / 100.0) },
            "FontScale" => current with { FontScale = (float)parsed },
            "Duration" => current with { ScrollDurationSec = (float)parsed },
            "Outline" => current with { OutlineWidth = (float)parsed },
            "Weight" => current with { MinWeight = (int)Math.Round(parsed) },
            _ => current,
        };
        next = next.Normalize();
        PersistInstant(s => s with { DanmakuStyle = next });
        await AnimateDanmakuSlidersToAsync(next);
    }

    private void DanmakuStyleSlider_Changed(object sender, Microsoft.UI.Xaml.Controls.Primitives.RangeBaseValueChangedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var next = ReadDanmakuStyleFromControls();
        UpdateDanmakuStyleLabelsAndPreview(next);
        PersistInstant(s => s with { DanmakuStyle = next });
    }

    private void DanmakuStyleBox_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var next = ReadDanmakuStyleFromControls();
        UpdateDanmakuStyleLabelsAndPreview(next);
        PersistInstant(s => s with { DanmakuStyle = next });
    }

    private void DanmakuStyleCheck_Changed(object sender, RoutedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var next = ReadDanmakuStyleFromControls();
        UpdateDanmakuStyleLabelsAndPreview(next);
        PersistInstant(s => s with { DanmakuStyle = next });
    }

    private async void ResetDanmakuStyle_Click(object sender, RoutedEventArgs e)
    {
        PersistInstant(s => s with { DanmakuStyle = DanmakuStyleSettings.Default }, "已恢复默认弹幕样式");
        await AnimateDanmakuSlidersToAsync(DanmakuStyleSettings.Default);
    }

    private void BiliDanmakuComponent_Click(object sender, RoutedEventArgs e) => SelectFullFfmpeg();

    private void ConcurrentDownloads_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls || ConcurrentDownloadsBox.SelectedIndex < 0) return;
        var count = ConcurrentDownloadsBox.SelectedIndex + 1;
        if (count != App.Services.Settings.ConcurrentDownloads)
            PersistInstant(settings => settings with { ConcurrentDownloads = count });

        syncingControls = true;
        ConcurrentDownloadsBox.SelectedIndex = App.Services.Settings.ConcurrentDownloads - 1;
        syncingControls = false;
    }

    private void DownloadThreads_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls || DownloadThreadsBox.SelectedValue is not string tag) return;
        if (int.TryParse(tag, out var raw))
        {
            var threads = AppSettings.NormalizeDownloadThreads(raw);
            if (threads != App.Services.Settings.DownloadThreadsPerTask)
                PersistInstant(settings => settings with { DownloadThreadsPerTask = threads });
        }
        syncingControls = true;
        DownloadThreadsBox.SelectedValue = App.Services.Settings.DownloadThreadsPerTask.ToString();
        syncingControls = false;
    }

    private void QuickScrubberStyle_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls || QuickScrubberStyleBox.SelectedValue is not string tag) return;
        var normalized = AppSettings.NormalizeQuickScrubberStyle(tag);
        if (normalized != App.Services.Settings.QuickScrubberStyle)
            PersistInstant(settings => settings with { QuickScrubberStyle = normalized });
        syncingControls = true;
        QuickScrubberStyleBox.SelectedValue = App.Services.Settings.QuickScrubberStyle;
        syncingControls = false;
    }

    private void QuickScrubberKeepOpen_Toggled(object sender, RoutedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var keepOpen = QuickScrubberKeepOpenSwitch.IsOn;
        if (keepOpen != App.Services.Settings.QuickScrubberKeepOpen)
            PersistInstant(settings => settings with { QuickScrubberKeepOpen = keepOpen });
        syncingControls = true;
        QuickScrubberKeepOpenSwitch.IsOn = App.Services.Settings.QuickScrubberKeepOpen;
        syncingControls = false;
    }

    private void PreciseSliderStep_Toggled(object sender, RoutedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var precise = PreciseSliderStepSwitch.IsOn;
        if (precise != App.Services.Settings.PreciseSliderStep)
            PersistInstant(settings => settings with { PreciseSliderStep = precise });
        syncingControls = true;
        PreciseSliderStepSwitch.IsOn = App.Services.Settings.PreciseSliderStep;
        ApplySliderPrecisionSteps(App.Services.Settings.PreciseSliderStep);
        syncingControls = false;
    }

    private void PerformancePreset_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls || PerformancePresetBox.SelectedValue is not string tag) return;
        var preset = tag is "Low" or "High" ? tag : "Balanced";
        var softBlur = preset != "Low";
        PersistInstant(settings => settings with { PerformancePreset = preset, ScrubberSoftBlur = softBlur });
        syncingControls = true;
        PerformancePresetBox.SelectedValue = App.Services.Settings.PerformancePreset;
        ScrubberSoftBlurSwitch.IsOn = App.Services.Settings.ScrubberSoftBlur;
        syncingControls = false;
    }

    private void ScrubberSoftBlur_Toggled(object sender, RoutedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var softBlur = ScrubberSoftBlurSwitch.IsOn;
        var nextPreset = softBlur
            ? (App.Services.Settings.PerformancePreset == "Low" ? "Balanced" : App.Services.Settings.PerformancePreset)
            : "Low";
        PersistInstant(settings => settings with { ScrubberSoftBlur = softBlur, PerformancePreset = nextPreset });
        syncingControls = true;
        ScrubberSoftBlurSwitch.IsOn = App.Services.Settings.ScrubberSoftBlur;
        PerformancePresetBox.SelectedValue = App.Services.Settings.PerformancePreset;
        syncingControls = false;
    }

    private void TaskSpeedLimit_Changed(NumberBox sender, NumberBoxValueChangedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var value = e.NewValue;
        if (double.IsFinite(value) && value >= 0 && value <= int.MaxValue && value == Math.Truncate(value))
        {
            var limit = (int)value;
            if (limit != App.Services.Settings.TaskSpeedLimitKbPerSecond)
                PersistInstant(settings => settings with { TaskSpeedLimitKbPerSecond = limit });
        }
        else if (!double.IsNaN(value))
        {
            Show("单任务限速请输入非负整数。", InfoBarSeverity.Warning);
        }

        syncingControls = true;
        sender.Value = App.Services.Settings.TaskSpeedLimitKbPerSecond;
        syncingControls = false;
    }

    private void CloseBehaviorBox_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        var value = CloseBehaviorBox.SelectedValue as string ?? "Ask";
        PersistInstant(s => s with { CloseBehavior = value });
    }

    private void XLayout_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!initialized || syncingControls) return;
        PersistInstant(s => s with { XSortByType = XLayout.SelectedIndex == 1 });
    }

    private void SyncAccentSwatches()
    {
        var activeRing = ResolveThemeBrush("TextFillColorPrimaryBrush");
        var transparent = new SolidColorBrush(Microsoft.UI.Colors.Transparent);
        var isCustom = ThemeAccentHelper.IsCustomKey(selectedAccent);

        CheckPink.Visibility = selectedAccent == "Pink" ? Visibility.Visible : Visibility.Collapsed;
        CheckBlue.Visibility = selectedAccent == "Blue" ? Visibility.Visible : Visibility.Collapsed;
        CheckJade.Visibility = selectedAccent == "Jade" ? Visibility.Visible : Visibility.Collapsed;
        CheckAmber.Visibility = selectedAccent == "Amber" ? Visibility.Visible : Visibility.Collapsed;

        AccentPink.BorderBrush = selectedAccent == "Pink" ? activeRing : transparent;
        AccentBlue.BorderBrush = selectedAccent == "Blue" ? activeRing : transparent;
        AccentJade.BorderBrush = selectedAccent == "Jade" ? activeRing : transparent;
        AccentAmber.BorderBrush = selectedAccent == "Amber" ? activeRing : transparent;
        AccentCustom.BorderBrush = isCustom ? activeRing : transparent;
        if (ThemeAccentHelper.ParseCustomRgb(selectedAccent) is { } customColor)
        {
            AccentCustom.Background = new SolidColorBrush(customColor);
            CheckCustom.Glyph = "\uE70F";
            CheckCustom.Foreground = new SolidColorBrush(ThemeAccentHelper.ContrastOnColor(customColor));
        }
        else
        {
            var rainbow = new LinearGradientBrush
            {
                StartPoint = new Windows.Foundation.Point(0, 0),
                EndPoint = new Windows.Foundation.Point(1, 1),
            };
            rainbow.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0xFB, 0x72, 0x99), Offset = 0.0 });
            rainbow.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0xE7, 0x9A, 0x3A), Offset = 0.33 });
            rainbow.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x29, 0xA3, 0x83), Offset = 0.66 });
            rainbow.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x00, 0x90, 0xFF), Offset = 1.0 });
            AccentCustom.Background = rainbow;
            CheckCustom.Glyph = "\uE790";
            CheckCustom.Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0xFF, 0xFF, 0xFF, 0xFF));
        }
        AccentLabel.Text = ThemeAccentHelper.DisplayLabel(selectedAccent);
    }

    internal void RefreshTheme()
    {
        SyncAccentSwatches();
        // Refresh colors without interrupting a pill that is already moving.
        UpdateCategoryTabs(animate: false, updatePill: false);
        UpdateThemeSegment(animate: false, updatePill: false);
        UpdateDensitySegment(animate: false, updatePill: false);
    }

    private void AccentSwatch_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string key) return;
        selectedAccent = ThemeAccentHelper.Resolve(key).Key;
        UiMotion.AnimateScalePulse(btn);
        App.Main.PreviewAccent(selectedAccent);
        PersistInstant(s => s with { AccentColor = selectedAccent });
    }

    private async void AccentCustom_Click(object sender, RoutedEventArgs e)
    {
        if (XamlRoot is not { } root) return;
        var initialColor = ThemeAccentHelper.ParseCustomRgb(selectedAccent)
            ?? ThemeAccentHelper.Resolve(selectedAccent).Swatch;
        var picker = new ColorPicker
        {
            Color = initialColor,
            ColorSpectrumShape = ColorSpectrumShape.Box,
            IsMoreButtonVisible = false,
            IsColorSliderVisible = true,
            IsColorChannelTextInputVisible = false,
            IsHexInputVisible = true,
            IsAlphaEnabled = false,
        };
        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = "自定义主题色",
            Content = picker,
            PrimaryButtonText = "应用",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
        };
        if (await DialogCoordinator.ShowAsync(dialog) != ContentDialogResult.Primary) return;
        selectedAccent = ThemeAccentHelper.FormatCustomKey(picker.Color);
        UiMotion.AnimateScalePulse(AccentCustom);
        App.Main.PreviewAccent(selectedAccent);
        PersistInstant(s => s with { AccentColor = selectedAccent });
    }

    private void AppearanceRow_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        var row = (Grid)sender;
        var (label, segment) = row == ThemeRow ? (ThemeLabel, ThemeSegment) : (DensityLabel, DensitySegment);
        var narrow = e.NewSize.Width < 500;
        Grid.SetColumnSpan(label, narrow ? 2 : 1);
        Grid.SetRow(segment, narrow ? 1 : 0);
        Grid.SetColumn(segment, narrow ? 0 : 2);
        Grid.SetColumnSpan(segment, narrow ? 3 : 1);
        row.RowSpacing = narrow ? 12 : 0;
    }

    private void ThemeSegment_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateThemeSegment(animate: false);
    private void DensitySegment_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateDensitySegment(animate: false);

    private void ThemeSegment_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement el || el.Tag is not string themeKey) return;
        selectedTheme = themeKey;
        UpdateThemeSegment(animate: true);
        if (!initialized) return;
        App.Main.PreviewTheme(themeKey);
        PersistInstant(s => s with { Theme = selectedTheme });
    }

    private void DensitySegment_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement el || el.Tag is not string density) return;
        selectedDensity = AppSettings.NormalizeListDensity(density);
        UpdateDensitySegment(animate: true);
        PersistInstant(s => s with { ListDensity = selectedDensity });
    }

    private void UpdateThemeSegment(bool animate, bool updatePill = true)
    {
        var buttons = new[] { ThemeBtnDefault, ThemeBtnLight, ThemeBtnDark };
        var idx = selectedTheme switch { "Light" => 1, "Dark" => 2, _ => 0 };
        ApplySegmentVisuals(ThemePill, buttons, idx, animate, updatePill);
    }

    private void UpdateDensitySegment(bool animate, bool updatePill = true)
    {
        var buttons = new[] { DensityBtnCompact, DensityBtnStandard, DensityBtnComfortable };
        var idx = selectedDensity switch { "Compact" => 0, "Comfortable" => 2, _ => 1 };
        ApplySegmentVisuals(DensityPill, buttons, idx, animate, updatePill);
    }

    private static Brush ResolveThemeBrush(string key)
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

    private static void ApplySegmentVisuals(Border pill, Button[] buttons, int selectedIdx, bool animate, bool updatePill)
    {
        if (updatePill && buttons[0].Parent is Grid layout)
        {
            var gap = layout.ColumnSpacing;
            var pillWidth = (layout.ActualWidth - (buttons.Length - 1) * gap) / buttons.Length;
            UiMotion.AnimateSlidePill(pill, selectedIdx * (pillWidth + gap), pillWidth, animate);
        }
        var activeBrush = ResolveThemeBrush("SaltAccentSoftForegroundBrush");
        var inactiveBrush = ResolveThemeBrush("RadixSecondaryTextBrush");
        for (var i = 0; i < buttons.Length; i++)
        {
            buttons[i].FontWeight = i == selectedIdx ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal;
            buttons[i].Foreground = i == selectedIdx ? activeBrush : inactiveBrush;
        }
    }

    private void RefreshYoutubeAccount()
    {
        var hasX = App.Services.HasSession(true);
        XStatus.Text = hasX ? "已登录" : "未登录 · 点击登录以解析受限或需验证帖子";
        XLoginButton.Content = hasX ? "重新登录" : "登录 X";
        XRemoveMenuItem.Visibility = hasX ? Visibility.Visible : Visibility.Collapsed;
        var saved = App.Services.HasSession(false);
        YoutubeStatus.Text = saved ? "已登录" : "未登录 · 点击登录以访问会员或受限视频";
        YoutubeLoginButton.Content = saved ? "重新登录" : "登录 YouTube";
        YoutubeRemoveMenuItem.Visibility = saved ? Visibility.Visible : Visibility.Collapsed;
    }

    private async void YoutubeLogin_Click(object sender, RoutedEventArgs e) => await StartWebLoginAsync(WebLoginPlatform.YouTube);
    private async void XLogin_Click(object sender, RoutedEventArgs e) => await StartWebLoginAsync(WebLoginPlatform.X);

    private async Task StartWebLoginAsync(WebLoginPlatform platform)
    {
        if (pageLifetime?.Token is not { } token) return;
        var result = await WebLoginWindow.ShowAsync(platform);
        if (!IsActivePage(token)) return;
        RefreshYoutubeAccount();
        if (result.Outcome == LoginOutcome.Success)
            Show($"{(platform == WebLoginPlatform.X ? "X" : "YouTube")} 登录成功，可返回重试。", InfoBarSeverity.Success);
        else if (result.Outcome == LoginOutcome.Failed && result.Message != null)
            Show(result.Message, InfoBarSeverity.Error);
    }

    private async void YoutubeImport_Click(object sender, RoutedEventArgs e) => await ImportCookiesFileAsync(false);
    private async void XImport_Click(object sender, RoutedEventArgs e) => await ImportCookiesFileAsync(true);

    private async Task ImportCookiesFileAsync(bool isX)
    {
        try
        {
            var picker = new FileOpenPicker(); picker.FileTypeFilter.Add(".txt");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Main));
            var file = await picker.PickSingleFileAsync(); if (file == null) return;
            App.Services.ImportSession(file.Path, isX); RefreshYoutubeAccount(); Show("会话已导入，可返回重试。", InfoBarSeverity.Success);
        }
        catch (Exception ex) { Show(ex is BiliException ? ex.Message : "无法导入会话文件。", InfoBarSeverity.Error); }
    }

    private void YoutubeRemove_Click(object sender, RoutedEventArgs e) => ClearPlatformSession(false);
    private void XRemove_Click(object sender, RoutedEventArgs e) => ClearPlatformSession(true);

    private void ClearPlatformSession(bool isX)
    {
        try { App.Services.ClearSession(isX); RefreshYoutubeAccount(); Show(isX ? "X 会话已移除。" : "YouTube 会话已移除。", InfoBarSeverity.Success); }
        catch (IOException) { Show("无法移除本机会话。", InfoBarSeverity.Error); }
    }

    private void RefreshNeteaseAccount()
    {
        var saved = App.Services.HasNeteaseSession();
        var account = App.Services.Netease;
        var nickname = account.Nickname;
        NeteaseStatus.Text = saved && !account.IsLoggedIn ? "会话不可用，请重新登录" : saved
            ? string.IsNullOrWhiteSpace(nickname) ? "已登录" : $"已登录 · {nickname}"
            : "未登录 · 登录后可下载会员或无损音质";
        NeteaseLoginButton.Content = saved ? "重新登录" : "登录网易云音乐";
        NeteaseRemoveMenuItem.Visibility = saved ? Visibility.Visible : Visibility.Collapsed;
    }

    private async Task ValidateNeteaseAsync(CancellationToken token)
    {
        if (!IsActivePage(token) || !NeteaseLoginButton.IsEnabled || !App.Services.Netease.IsLoggedIn) return;
        neteaseValidation?.Cancel();
        using var validation = CancellationTokenSource.CreateLinkedTokenSource(token);
        neteaseValidation = validation;
        var generation = App.Services.Netease.SessionGeneration;
        bool Current() => IsActivePage(validation.Token) && generation == App.Services.Netease.SessionGeneration;
        try
        {
            var account = await App.Services.ValidateNeteaseAsync(validation.Token);
            if (!Current()) return;
            if (account is { } value)
            {
                NeteaseStatus.Text = $"已登录 · {value.Nickname}" + (value.IsVip ? " · VIP" : "");
            }
            else
            {
                App.Services.ClearNeteaseSession();
                NeteaseStatus.Text = "登录已失效 · 请重新登录网易云音乐";
                NeteaseLoginButton.Content = "登录网易云音乐";
                NeteaseRemoveMenuItem.Visibility = Visibility.Collapsed;
            }
        }
        catch (Exception)
        {
            if (Current()) NeteaseStatus.Text = "暂时无法验证网易云音乐登录状态";
        }
        finally { if (ReferenceEquals(neteaseValidation, validation)) neteaseValidation = null; }
    }

    private async void NeteaseLogin_Click(object sender, RoutedEventArgs e) => await ShowNeteaseLoginAsync(native: false);
    private async void NeteaseNativeLogin_Click(object sender, RoutedEventArgs e) => await ShowNeteaseLoginAsync(native: true);

    private async Task ShowNeteaseLoginAsync(bool native)
    {
        if (!NeteaseLoginButton.IsEnabled || pageLifetime?.Token is not { } token) return;
        neteaseValidation?.Cancel();
        NeteaseLoginButton.IsEnabled = false;
        NeteaseMoreButton.IsEnabled = false;
        try
        {
            var result = native ? await NeteaseLoginFlow.ShowAsync(XamlRoot) : await WebLoginWindow.ShowAsync(WebLoginPlatform.Netease);
            if (!IsActivePage(token)) return;
            RefreshNeteaseAccount();
            if (result.Outcome == LoginOutcome.Success) Show(result.Message ?? "网易云音乐登录成功，可返回重试。", InfoBarSeverity.Success);
            else if (result.Outcome == LoginOutcome.Failed) Show(result.Message ?? "登录失败，请重试。", InfoBarSeverity.Warning);
        }
        catch (Exception ex)
        {
            if (IsActivePage(token)) Show(ex is BiliException ? ex.Message : "无法启动网易云音乐登录，请重试。", InfoBarSeverity.Warning);
        }
        finally
        {
            if (IsActivePage(token)) NeteaseLoginButton.IsEnabled = NeteaseMoreButton.IsEnabled = true;
        }
    }

    private async void NeteaseImport_Click(object sender, RoutedEventArgs e)
    {
        if (!NeteaseLoginButton.IsEnabled || pageLifetime?.Token is not { } token) return;
        neteaseValidation?.Cancel();
        var generation = App.Services.Netease.SessionGeneration;
        NeteaseLoginButton.IsEnabled = NeteaseMoreButton.IsEnabled = false;
        try
        {
            var picker = new FileOpenPicker(); picker.FileTypeFilter.Add(".txt"); picker.FileTypeFilter.Add("*");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Main));
            var file = await picker.PickSingleFileAsync();
            if (file == null || !IsActivePage(token)) return;
            await App.Services.ImportNeteaseSessionAsync(file.Path, generation, token);
            if (!IsActivePage(token)) return;
            RefreshNeteaseAccount();
            Show("网易云会话已验证并导入。", InfoBarSeverity.Success);
        }
        catch (Exception ex)
        {
            if (IsActivePage(token))
                Show(ex is BiliException ? ex.Message : "网易云会话验证或导入失败，原会话已保留。", InfoBarSeverity.Error);
        }
        finally
        {
            if (IsActivePage(token)) NeteaseLoginButton.IsEnabled = NeteaseMoreButton.IsEnabled = true;
        }
    }

    private void NeteaseRemove_Click(object sender, RoutedEventArgs e)
    {
        neteaseValidation?.Cancel();
        try { App.Services.ClearNeteaseSession(); RefreshNeteaseAccount(); Show("网易云音乐会话已移除。", InfoBarSeverity.Success); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Show("无法移除本机会话。", InfoBarSeverity.Error); }
    }

    public void SyncClosePreference()
    {
        syncingControls = true;
        CloseBehaviorBox.SelectedValue = App.Services.Settings.CloseBehavior;
        syncingControls = false;
    }

    private int componentProbe;

    private async void RefreshComponents()
    {
        var revision = ++componentProbe;
        if (pageLifetime == null) return;
        var token = pageLifetime.Token;
        InstallComponent.IsEnabled = RemoveComponent.IsEnabled = false;
        if (ComponentChoice.SelectedItem is not ComponentPackage package) return;
        var youtube = package.Id == "youtube";
        CheckYoutube.Visibility = youtube ? Visibility.Visible : Visibility.Collapsed;
        try
        {
            var (installed, resolved, status) = await Task.Run(() =>
            {
                var path = App.Services.Components.InstalledPath(package);
                var tool = youtube ? "" : App.Services.ResolveFfmpeg();
                var label = !Path.IsPathFullyQualified(tool) ? "使用系统 FFmpeg" :
                    File.Exists(tool) ? "FFmpeg 已就绪" : "未找到 FFmpeg";
                return (path, tool, label);
            }, token);
            if (revision != componentProbe || !IsActivePage(token)) return;
            bool enabled = installed != null && (youtube ? App.Services.IsYoutubeActive(package) :
                string.Equals(resolved, installed, StringComparison.OrdinalIgnoreCase));
            ComponentStatus.Text = youtube ? (enabled ? "下载组件已启用" : installed != null ? "组件已安装，等待启用" : "此版本尚未安装") : status;
            InstallComponent.Content = enabled ? "已启用" : installed != null ? "启用组件" : "下载并启用";
            InstallComponent.IsEnabled = componentDownload == null && !enabled;
            RemoveComponent.IsEnabled = componentDownload == null && installed != null;
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (Exception)
        {
            if (revision == componentProbe && IsActivePage(token)) ComponentStatus.Text = "无法检查组件，请检查安装目录。";
        }
    }

    private void ComponentChoice_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (ComponentChoice.SelectedItem is not ComponentPackage package) return;
        ComponentSize.Text = $"下载约 {package.DownloadBytes / 1048576.0:F1} MiB  ·  安装约 {package.InstalledBytes / 1048576.0:F1} MiB";
        RefreshComponents();
    }

    private async void CheckYoutube_Click(object sender, RoutedEventArgs e)
    {
        if (componentDownload != null) return;
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(20));
        componentDownload = timeout;
        CheckYoutube.IsEnabled = ComponentChoice.IsEnabled = BundledComponent.IsEnabled = false;
        RefreshComponents();
        try
        {
            bool found = await App.Services.CheckYoutubeUpdateAsync(timeout.Token);
            ComponentChoice.ItemsSource = App.Services.ComponentPackages; SelectYoutubeComponent();
            ComponentMessage.Text = found ? "发现新版本，可下载更新。" : "当前已是最新版本。";
        }
        catch (Exception) { ComponentMessage.Text = "无法检查更新，请稍后重试。"; }
        finally
        {
            componentDownload = null;
            CheckYoutube.IsEnabled = ComponentChoice.IsEnabled = BundledComponent.IsEnabled = true;
            RefreshComponents();
        }
    }

    private bool QueueBusy() => App.Services.Queue.Snapshot().Any(t => t.State is DownloadState.Queued or DownloadState.Downloading or DownloadState.Merging);

    private void UseFfmpeg(string path)
    {
        App.Services.SaveSettings(App.Services.Settings with { FfmpegPath = path });
        FfmpegBox.Text = path; RefreshComponents();
    }

    private async void InstallComponent_Click(object sender, RoutedEventArgs e)
    {
        if (ComponentChoice.SelectedItem is not ComponentPackage package || componentDownload != null) return;
        componentDownload = new(); var token = componentDownload.Token;
        InstallComponent.IsEnabled = CheckYoutube.IsEnabled = ComponentChoice.IsEnabled = RemoveComponent.IsEnabled = BundledComponent.IsEnabled = false;
        try
        {
            bool download = App.Services.Components.InstalledPath(package) == null;
            var confirm = new ContentDialog
            {
                XamlRoot = XamlRoot, Title = download ? "下载并启用组件？" : "启用组件？",
                Content = download ? $"{package.DisplayName}\n下载约 {package.DownloadBytes / 1048576.0:F1} MiB，安装占用约 {package.InstalledBytes / 1048576.0:F1} MiB。" : package.DisplayName,
                PrimaryButtonText = download ? "下载并启用" : "启用", CloseButtonText = "取消", DefaultButton = ContentDialogButton.Primary
            };
            if (await DialogCoordinator.ShowAsync(confirm) != ContentDialogResult.Primary) return;
            token.ThrowIfCancellationRequested();
            CancelComponent.IsEnabled = true; ComponentProgress.Visibility = Visibility.Visible; ComponentProgress.IsIndeterminate = true;
            var progress = new Progress<BiliDownload.Core.ComponentProgress>(p => {
                if (componentDownload?.Token != token || token.IsCancellationRequested) return;
                ComponentMessage.Text = p.Message;
                ComponentProgress.IsIndeterminate = p.Fraction == null;
                if (p.Fraction != null) ComponentProgress.Value = p.Fraction.Value * 100;
            });
            var path = await App.Services.Components.InstallAsync(package, progress, token);
            token.ThrowIfCancellationRequested();
            if (package.EntryPoint == "ffmpeg.exe") { await MediaDownloader.CheckFfmpegAsync(path, token); UseFfmpeg(path); }
            else App.Services.ActivateYoutube(package);
            ComponentMessage.Text = "组件已启用，可返回重试。";
        }
        catch (OperationCanceledException) { ComponentMessage.Text = "下载已取消，原工具配置保留。"; }
        catch (Exception ex) { ComponentMessage.Text = ex is BiliException ? ex.Message : "组件下载或安装失败，请检查网络、磁盘空间后重试。"; }
        finally
        {
            componentDownload.Dispose(); componentDownload = null;
            InstallComponent.IsEnabled = CheckYoutube.IsEnabled = ComponentChoice.IsEnabled = BundledComponent.IsEnabled = true;
            CancelComponent.IsEnabled = false; ComponentProgress.Visibility = Visibility.Collapsed; RefreshComponents();
        }
    }

    private void CancelComponent_Click(object sender, RoutedEventArgs e) => componentDownload?.Cancel();

    private void RemoveComponent_Click(object sender, RoutedEventArgs e)
    {
        if (ComponentChoice.SelectedItem is not ComponentPackage package) return;
        if (QueueBusy()) { ComponentMessage.Text = "请先暂停正在运行的下载，再移除组件。"; return; }
        try
        {
            var installed = App.Services.Components.InstalledPath(package);
            if (package.Id == "youtube") App.Services.RemoveYoutube(package); else App.Services.Components.Remove(package);
            if (installed != null && App.Services.Settings.FfmpegPath == installed) UseFfmpeg("ffmpeg");
            ComponentMessage.Text = "下载的组件已移除，视频及任务记录保留。"; RefreshComponents();
        }
        catch (Exception) { ComponentMessage.Text = "组件正在使用或目录不可写，暂时无法移除。"; }
    }

    private void UseBundled_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var bundled = Path.Combine(AppContext.BaseDirectory, "tools", "ffmpeg.exe");
            UseFfmpeg(File.Exists(bundled) ? bundled : "ffmpeg");
            ComponentMessage.Text = "工具配置已更新。";
        }
        catch (Exception ex)
        {
            ComponentMessage.Text = ex is BiliException ? ex.Message : "无法保存工具配置，请检查目录权限。";
        }
    }

    private async Task RefreshAccountAsync(CancellationToken token)
    {
        if (!IsActivePage(token)) return;
        biliValidation?.Cancel();
        using var validation = CancellationTokenSource.CreateLinkedTokenSource(token);
        biliValidation = validation;
        var generation = App.Services.Bili.SessionGeneration;
        bool Current() => IsActivePage(validation.Token) && generation == App.Services.Bili.SessionGeneration;
        try
        {
            var data = await App.Services.Bili.ApiAsync("https://api.bilibili.com/x/web-interface/nav", validation.Token);
            if (!Current()) return;
            var loggedIn = data.Num("isLogin") != 0;
            AccountStatus.Text = loggedIn ? data.Str("uname") : "未登录";
            AccountLoginButton.Visibility = loggedIn ? Visibility.Collapsed : Visibility.Visible;
            AccountLogoutButton.Visibility = loggedIn ? Visibility.Visible : Visibility.Collapsed;
        }
        catch (BiliException ex)
        {
            if (Current()) AccountStatus.Text = ex.Kind == BiliErrorKind.RequestRestricted ? "请求受限，暂时无法验证登录状态" : "未登录或登录已过期";
        }
        catch (Exception)
        {
            if (Current()) AccountStatus.Text = "暂时无法验证登录状态，请检查网络";
        }
        finally { if (ReferenceEquals(biliValidation, validation)) biliValidation = null; }
    }

    private async void Login_Click(object sender, RoutedEventArgs e)
    {
        if (pageLifetime?.Token is not { } token) return;
        ((Button)sender).IsEnabled = false;
        try
        {
            var result = await BiliDownload_Windows.Services.LoginFlow.ShowAsync(XamlRoot);
            if (!IsActivePage(token)) return;
            if (result.Outcome == LoginOutcome.Success) await RefreshAccountAsync(token);
            else if (result.Outcome == LoginOutcome.Failed) Show(result.Message ?? "登录失败，请重试。", InfoBarSeverity.Warning);
        }
        finally { if (IsActivePage(token)) ((Button)sender).IsEnabled = true; }
    }

    private async void Directory_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var picker = new FolderPicker(); picker.FileTypeFilter.Add("*");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Main));
            var folder = await picker.PickSingleFolderAsync();
            if (folder != null)
            {
                DirectoryBox.Text = folder.Path;
                PersistInstant(s => s with { DownloadDirectory = folder.Path }, "保存目录已更新");
            }
        }
        catch (Exception) { Show("无法打开目录选择器，也可以手动填写路径。", InfoBarSeverity.Warning); }
    }

    private async void Logout_Click(object sender, RoutedEventArgs e)
    {
        if (pageLifetime?.Token is not { } token) return;
        try
        {
            App.Services.Logout();
            var generation = App.Services.Bili.SessionGeneration;
            await RefreshAccountAsync(token);
            if (IsActivePage(token) && generation == App.Services.Bili.SessionGeneration)
                Show("已删除本机登录信息。", InfoBarSeverity.Success);
        }
        catch (Exception)
        {
            if (IsActivePage(token)) Show("删除登录信息失败，请检查本地目录权限。", InfoBarSeverity.Error);
        }
    }

    private void SaveFfmpeg_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var path = FfmpegBox.Text.Trim();
            if (path.Length == 0) throw new BiliException("请填写 FFmpeg 程序路径。");
            var changed = App.Services.Settings.FfmpegPath != path;
            UseFfmpeg(path);
            if (changed) _ = RefreshBiliDanmakuHintAsync();
            Show("FFmpeg 路径已保存", InfoBarSeverity.Success);
        }
        catch (Exception ex) { Show(ex is BiliException ? ex.Message : "FFmpeg 路径保存失败。", InfoBarSeverity.Error); }
    }

    private bool savingPaths;
    private async void Save_Click(object sender, RoutedEventArgs e) => await SavePathsAsync();

    private async Task SavePathsAsync()
    {
        if (savingPaths) return;
        savingPaths = true;
        try
        {
            var directory = DirectoryBox.Text.Trim();
            var ffmpegPath = FfmpegBox.Text.Trim();
            var template = NamingTemplate.Text;
            if (!Path.IsPathFullyQualified(directory)) throw new BiliException("请填写绝对保存路径。");
            if (ffmpegPath.Length == 0) throw new BiliException("请填写 FFmpeg 程序路径。");
            FileNaming.Validate(template);
            await Task.Run(() => Directory.CreateDirectory(directory));
            if (!IsLoaded || App.Main.IsExiting || directory != DirectoryBox.Text.Trim() ||
                ffmpegPath != FfmpegBox.Text.Trim() || template != NamingTemplate.Text) return;

            var settings = App.Services.Settings;
            App.Services.SaveSettings(settings with
            {
                DownloadDirectory = directory,
                FfmpegPath = ffmpegPath,
                FileNameTemplate = template,
            });
            DirectoryBox.Text = directory;
            FfmpegBox.Text = ffmpegPath;
            RefreshComponents();
            if (settings.FfmpegPath != ffmpegPath) _ = RefreshBiliDanmakuHintAsync();
            Show("路径与命名设置已保存", InfoBarSeverity.Success);
        }
        catch (Exception ex) { if (IsLoaded && !App.Main.IsExiting) Show(ex is BiliException ? ex.Message : "设置保存失败，请检查目录是否可写。", InfoBarSeverity.Error); }
        finally { savingPaths = false; }
    }

    private void Naming_Changed(object sender, TextChangedEventArgs e) => UpdateNamingPreview();
    private void NamingPreviewSample_Changed(object sender, SelectionChangedEventArgs e) => UpdateNamingPreview();
    private void UpdateNamingPreview()
    {
        if (NamingPreview == null || NamingPreviewSample == null) return;
        var music = NamingPreviewSample.SelectedIndex == 1;
        try
        {
            NamingPreview.Text = "预览：" + FileNaming.Render(music ? MusicNamingSample : VideoNamingSample,
                NamingTemplate.Text, extension: music ? ".flac" : ".mp4", quality: music ? 999 : 80);
        }
        catch (BiliException ex) { NamingPreview.Text = ex.Message; }
    }

    private void InsertVariable_Click(object sender, RoutedEventArgs e)
    {
        var start = NamingTemplate.SelectionStart;
        var token = (string)((Button)sender).Tag;
        NamingTemplate.Text = NamingTemplate.Text.Remove(start, NamingTemplate.SelectionLength).Insert(start, token);
        NamingTemplate.Focus(FocusState.Programmatic);
        NamingTemplate.Select(start + token.Length, 0);
    }

    private void ResetNaming_Click(object sender, RoutedEventArgs e) => NamingTemplate.Text = FileNaming.DefaultTemplate;
    private void Show(string text, InfoBarSeverity severity) =>
        UiMotion.ShowAnimatedNotice(NoticeHost, Notice, NoticeProgress, text, severity, hasActions: false, noticeCts, c => noticeCts = c);
}
