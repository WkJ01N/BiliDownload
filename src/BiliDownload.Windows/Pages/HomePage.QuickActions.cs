using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Windows.ApplicationModel.DataTransfer;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private enum QuickAction { Paste, Parse, Download }

    private const double ScrollTopThreshold = 280;
    private const double ScrollDirectionThreshold = 8;
    private ScrollViewer? homeScrollViewer;
    private bool homeScrubbing;
    private UIElement? homeShortcutRoot;
    private KeyEventHandler? homeShortcutHandler;
    private long? downloadEnabledToken;
    private double scrollDirectionOffset;
    private bool hideQuickFabForScroll;
    private bool quickActionInProgress;
    private bool pastingClipboard;
    private QuickAction? displayedQuickAction;
    private bool displayedQuickBusy;
    private bool displayedPasteCancel;
    private HomeSecondaryFabMode displayedSecondaryMode = HomeSecondaryFabMode.None;
    private HomeQuickPendingIntent pendingQuickIntent = HomeQuickPendingIntent.None;
    private string? armedAutoDownloadKey;
    private bool showParsingVisual;
    private bool showAutoDownloadCancelVisual;
    private DispatcherQueueTimer? visualBusyTimer;
    private DispatcherQueueTimer? secondaryGraceTimer;
    private AppSettings? quickActionTooltipSettings;

    private void InitializeQuickActions()
    {
        visualBusyTimer = DispatcherQueue.CreateTimer();
        visualBusyTimer.Interval = TimeSpan.FromMilliseconds(HomeQuickPipeline.VisualBusyGraceMs);
        visualBusyTimer.IsRepeating = false;
        visualBusyTimer.Tick += (_, _) =>
        {
            visualBusyTimer.Stop();
            if (parsing != null || pastingClipboard)
            {
                showParsingVisual = true;
                RefreshQuickActions();
            }
        };

        secondaryGraceTimer = DispatcherQueue.CreateTimer();
        secondaryGraceTimer.Interval = TimeSpan.FromMilliseconds(HomeQuickPipeline.BufferedSecondaryGraceMs);
        secondaryGraceTimer.IsRepeating = false;
        secondaryGraceTimer.Tick += (_, _) =>
        {
            secondaryGraceTimer.Stop();
            if (pendingQuickIntent == HomeQuickPendingIntent.AutoDownload)
            {
                showAutoDownloadCancelVisual = true;
                RefreshQuickActions();
            }
        };

        homeShortcutHandler = HomeShortcut_KeyDown;
        Loaded += (_, _) =>
        {
            downloadEnabledToken ??= DownloadButton.RegisterPropertyChangedCallback(Control.IsEnabledProperty, (_, _) => RefreshQuickActions());
            homeShortcutRoot = App.Main?.Content as UIElement;
            homeShortcutRoot?.AddHandler(UIElement.PreviewKeyDownEvent, homeShortcutHandler, handledEventsToo: true);
            AttachHomeScrollViewer();
            RefreshQuickActions();
        };
        Unloaded += (_, _) =>
        {
            if (downloadEnabledToken is { } token)
            {
                DownloadButton.UnregisterPropertyChangedCallback(Control.IsEnabledProperty, token);
                downloadEnabledToken = null;
            }
            homeShortcutRoot?.RemoveHandler(UIElement.PreviewKeyDownEvent, homeShortcutHandler);
            homeShortcutRoot = null;
            if (homeScrollViewer != null) homeScrollViewer.ViewChanged -= HomeScroll_ViewChanged;
            homeScrollViewer = null;
        };
        Results.Loaded += (_, _) => AttachHomeScrollViewer();
        Results.SelectionChanged += (_, _) => RefreshQuickActions();
        LinkInput.TextChanged += (_, _) => RefreshQuickActions();
        if (HomeScrollTopButton != null)
        {
            HomeScrollTopButton.IndicatorProvider = HomeScrollIndicator;
            HomeScrollTopButton.LandmarksProvider = HomeScrollLandmarks;
        }
        RefreshQuickActions();
    }

    private void DisarmQuickPendingIntent()
    {
        pendingQuickIntent = HomeQuickPendingIntent.None;
        armedAutoDownloadKey = null;
        showAutoDownloadCancelVisual = false;
        secondaryGraceTimer?.Stop();
        RefreshQuickActions();
    }

    private void SyncParseBusyVisuals()
    {
        var isBusy = parsing != null || pastingClipboard;
        if (!isBusy)
        {
            visualBusyTimer?.Stop();
            showParsingVisual = false;
        }
        else if (!showParsingVisual && visualBusyTimer != null && !visualBusyTimer.IsRunning)
        {
            if (UiMotion.IsSmokeTest) showParsingVisual = true;
            else visualBusyTimer.Start();
        }
    }

    private void ArmAutoDownloadIntent()
    {
        pendingQuickIntent = HomeQuickPendingIntent.AutoDownload;
        armedAutoDownloadKey = inFlightParseKey ??
            (activeParsedKey != null && activeParsedKey == CanonicalParseKey(LinkInput.Text) ? activeParsedKey : null);
        if (HomeQuickPipeline.ShouldShowCancelQueuedImmediately(showParsingVisual) || UiMotion.IsSmokeTest)
        {
            secondaryGraceTimer?.Stop();
            showAutoDownloadCancelVisual = true;
        }
        else
        {
            secondaryGraceTimer?.Stop();
            secondaryGraceTimer?.Start();
        }
        RefreshQuickActions();
    }

    private async Task TryTriggerArmedAutoDownloadAsync()
    {
        if (!HomeQuickPipeline.ShouldTriggerAutoDownload(
                autoDownloadArmed: pendingQuickIntent == HomeQuickPendingIntent.AutoDownload,
                armedKey: armedAutoDownloadKey,
                activeParsedKey: activeParsedKey,
                loading: parsing != null,
                estimating: estimating != null,
                canDownload: DownloadButton.IsEnabled && Results.SelectedItems.OfType<ResultRow>().Any(),
                searchMode: searchMode))
            return;

        DisarmQuickPendingIntent();
        if (App.Main is { IsExiting: false } && !preparingDownloads && !closingResults)
            await DownloadSelectedAsync(fromNotification: false);
    }

    private void AttachHomeScrollViewer()
    {
        var scrollViewer = GetHomeScrollViewer();
        if (scrollViewer == null || ReferenceEquals(homeScrollViewer, scrollViewer)) return;
        if (homeScrollViewer != null) homeScrollViewer.ViewChanged -= HomeScroll_ViewChanged;
        homeScrollViewer = scrollViewer;
        scrollDirectionOffset = scrollViewer.VerticalOffset;
        if (scrollDirectionOffset <= 1) hideQuickFabForScroll = false;
        homeScrollViewer.ViewChanged += HomeScroll_ViewChanged;
        RefreshQuickVisibility();
    }

    private ScrollViewer? GetHomeScrollViewer()
    {
        static ScrollViewer? FindScrollViewer(DependencyObject element)
        {
            for (var index = 0; index < VisualTreeHelper.GetChildrenCount(element); index++)
            {
                var child = VisualTreeHelper.GetChild(element, index);
                if (child is ScrollViewer viewer) return viewer;
                if (FindScrollViewer(child) is { } nested) return nested;
            }
            return null;
        }

        return homeScrollViewer ?? (Results == null ? null : FindScrollViewer(Results));
    }

    private void HomeScroll_ViewChanged(object? sender, ScrollViewerViewChangedEventArgs e)
    {
        var offset = homeScrollViewer?.VerticalOffset ?? 0;
        HomeScrollTopButton?.NotifyListScroll();
        var movement = offset - scrollDirectionOffset;
        if (offset <= 1 || Math.Abs(movement) >= ScrollDirectionThreshold)
        {
            hideQuickFabForScroll = offset > 1 && movement > 0;
            scrollDirectionOffset = offset;
        }
        RefreshQuickVisibility();
    }

    private QuickAction CurrentQuickAction()
    {
        if (string.IsNullOrWhiteSpace(LinkInput.Text)) return QuickAction.Paste;
        return activeParsedKey != null && activeParsedKey == CanonicalParseKey(LinkInput.Text) &&
            Results.SelectedItems.Count != 0 ? QuickAction.Download : QuickAction.Parse;
    }

    private void UpdatePasteOrCancelButton()
    {
        if (PasteButton == null || PasteButtonContent == null || PasteButtonIcon == null || PasteButtonLabel == null) return;
        var showCancel = !searchMode && parsing != null && showParsingVisual;
        if (displayedPasteCancel == showCancel) return;
        displayedPasteCancel = showCancel;
        var targetLabel = showCancel ? "取消解析" : "粘贴";
        var brushKey = showCancel ? "SystemFillColorCriticalBrush" : null;
        var bgKey = showCancel ? "SystemFillColorCriticalBackgroundBrush" : null;
        void Apply()
        {
            if (displayedPasteCancel != showCancel) return;
            PasteButtonIcon.Glyph = showCancel ? "\uE711" : "\uE77F";
            PasteButtonLabel.Text = targetLabel;
            AutomationProperties.SetName(PasteButton, targetLabel);
            if (showCancel && brushKey != null && Application.Current.Resources.TryGetValue(brushKey, out var fg) && fg is Brush fgBrush)
                PasteButton.Foreground = fgBrush;
            else
                PasteButton.ClearValue(Control.ForegroundProperty);
            if (showCancel && bgKey != null && Application.Current.Resources.TryGetValue(bgKey, out var bg) && bg is Brush bgBrush)
                PasteButton.Background = bgBrush;
            else
                PasteButton.ClearValue(Control.BackgroundProperty);
        }
        if (PasteButton.Visibility == Visibility.Visible)
            UiMotion.AnimateFloatingButtonState(PasteButtonContent, Apply);
        else
            Apply();
    }

    private void RefreshQuickActions()
    {
        if (HomeQuickFab == null || HomeQuickFabIcon == null || HomeScrollTopButton == null || HomeCloseResultsFab == null ||
            LinkInput == null || Results == null || ParseButton == null || PasteButton == null || DownloadButton == null) return;

        var settings = App.Services.Settings;
        if (!ReferenceEquals(quickActionTooltipSettings, settings))
        {
            ToolTipService.SetToolTip(ParseButton, ShortcutTooltip("解析链接", settings.ShortcutParse));
            ToolTipService.SetToolTip(PasteButton, ShortcutTooltip("粘贴并解析", settings.ShortcutPasteAndParse));
            ToolTipService.SetToolTip(DownloadButton, ShortcutTooltip("下载选中内容", settings.ShortcutDownload));
            quickActionTooltipSettings = settings;
        }

        UpdatePasteOrCancelButton();

        var inputMatchesParsed = activeParsedKey != null && activeParsedKey == CanonicalParseKey(LinkInput.Text);
        var autoDownloadArmed = pendingQuickIntent == HomeQuickPendingIntent.AutoDownload;
        var isQuickBusy = pastingClipboard || parsing != null || (estimating != null && (autoDownloadArmed || inputMatchesParsed));
        var showQuickSpinner = isQuickBusy && showParsingVisual;

        if (!searchMode)
        {
            var action = CurrentQuickAction();
            var label = showQuickSpinner
                ? (autoDownloadArmed ? "已预定，解析完成后自动下载" : "解析中，再次点击预定解析后自动下载")
                : action switch
                {
                    QuickAction.Paste => "粘贴剪贴板链接",
                    QuickAction.Parse => "解析链接",
                    _ => "下载选中内容"
                };
            AutomationProperties.SetName(HomeQuickFab, label);
            ToolTipService.SetToolTip(HomeQuickFab, label);

            if (displayedQuickBusy != showQuickSpinner || displayedQuickAction != action)
            {
                displayedQuickBusy = showQuickSpinner;
                displayedQuickAction = action;
                var glyph = action switch
                {
                    QuickAction.Paste => "\uE77F",
                    QuickAction.Parse => "\uE721",
                    _ => "\uE896"
                };
                void ApplyFabVisual()
                {
                    if (displayedQuickBusy != showQuickSpinner || displayedQuickAction != action) return;
                    if (HomeQuickFabBusy != null)
                    {
                        HomeQuickFabBusy.IsActive = showQuickSpinner;
                        HomeQuickFabBusy.Visibility = showQuickSpinner ? Visibility.Visible : Visibility.Collapsed;
                    }
                    HomeQuickFabIcon.Visibility = showQuickSpinner ? Visibility.Collapsed : Visibility.Visible;
                    HomeQuickFabIcon.Glyph = glyph;
                }
                if (HomeQuickFab.Visibility == Visibility.Visible && HomeQuickFabGlyphHost != null)
                    UiMotion.AnimateFloatingButtonState(HomeQuickFabGlyphHost, ApplyFabVisual);
                else
                    ApplyFabVisual();
            }

            if (autoDownloadArmed && showQuickSpinner &&
                Application.Current.Resources.TryGetValue("SystemFillColorCautionBrush", out var cautionObj) &&
                cautionObj is Brush cautionBrush)
            {
                HomeQuickFab.BorderBrush = cautionBrush;
            }
            else if (Application.Current.Resources.TryGetValue("AccentFillColorDefaultBrush", out var accentObj) &&
                accentObj is Brush accentBrush)
            {
                HomeQuickFab.BorderBrush = accentBrush;
            }

            // Keep the main Quick FAB clickable while pasting or parsing so the user can triple-tap / arm auto-download.
            HomeQuickFab.IsEnabled = !preparingDownloads && !closingResults &&
                (isQuickBusy || action != QuickAction.Download || DownloadButton.IsEnabled);
        }
        RefreshQuickVisibility();
    }

    private void RefreshQuickVisibility()
    {
        if (HomeQuickFab == null || HomeScrollTopButton == null || HomeCloseResultsFab == null) return;
        var autoDownloadArmed = pendingQuickIntent == HomeQuickPendingIntent.AutoDownload;
        var isBusy = pastingClipboard || parsing != null || (estimating != null && autoDownloadArmed);
        var keepVisible = isBusy || autoDownloadArmed;
        var showQuickFab = App.Services.Settings.ShowHomeQuickFab && !searchMode && (!hideQuickFabForScroll || keepVisible);
        var showCloseReady = resolvedItems.Length > 0 && activeParsedKey != null;
        var secondaryMode = showQuickFab
            ? HomeQuickPipeline.ResolveSecondaryFabMode(
                autoDownloadArmed: autoDownloadArmed,
                showAutoDownloadCancelVisual: showAutoDownloadCancelVisual,
                showQuickClose: showCloseReady,
                isBusy: isBusy)
            : HomeSecondaryFabMode.None;

        var showSecondaryFab = secondaryMode != HomeSecondaryFabMode.None;
        if (secondaryMode != HomeSecondaryFabMode.None && displayedSecondaryMode != secondaryMode)
        {
            var targetMode = secondaryMode;
            var wasAlreadyVisible = HomeCloseResultsFab.Visibility == Visibility.Visible && displayedSecondaryMode != HomeSecondaryFabMode.None;
            displayedSecondaryMode = targetMode;
            void ApplySecondaryVisual()
            {
                if (displayedSecondaryMode != targetMode) return;
                var isCancelAuto = targetMode == HomeSecondaryFabMode.CancelQueuedDownload;
                if (HomeCloseResultsIcon != null)
                    HomeCloseResultsIcon.Visibility = isCancelAuto ? Visibility.Collapsed : Visibility.Visible;
                if (HomeCancelAutoDownloadIcon != null)
                    HomeCancelAutoDownloadIcon.Visibility = isCancelAuto ? Visibility.Visible : Visibility.Collapsed;
                var label = isCancelAuto ? "取消预定下载" : "关闭解析结果";
                AutomationProperties.SetName(HomeCloseResultsFab, label);
                ToolTipService.SetToolTip(HomeCloseResultsFab, label);
                var brushKey = isCancelAuto ? "SystemFillColorCautionBrush" : "SystemFillColorCriticalBrush";
                if (Application.Current.Resources.TryGetValue(brushKey, out var brushObj) && brushObj is Brush brush)
                    HomeCloseResultsFab.Foreground = brush;
            }
            if (wasAlreadyVisible && HomeSecondaryFabGlyphHost != null)
                UiMotion.AnimateFloatingButtonState(HomeSecondaryFabGlyphHost, ApplySecondaryVisual);
            else
                ApplySecondaryVisual();
        }
        else if (secondaryMode == HomeSecondaryFabMode.None)
        {
            displayedSecondaryMode = HomeSecondaryFabMode.None;
        }

        HomeCloseResultsFab.IsEnabled = showSecondaryFab && !preparingDownloads && !closingResults &&
            (secondaryMode == HomeSecondaryFabMode.CancelQueuedDownload || parsing == null);

        var offset = homeScrollViewer?.VerticalOffset ?? 0;
        var scrollable = homeScrollViewer?.ScrollableHeight ?? 0;
        var showScrollTop = offset > ScrollTopThreshold || homeScrubbing;
        HomeScrollTopButton.ScrubberStyle = App.Services.Settings.QuickScrubberStyle;
        HomeScrollTopButton.KeepOpen = App.Services.Settings.QuickScrubberKeepOpen;
        HomeScrollTopButton.EnableQuickScrub = Results.Items.Count >= 4;
        HomeScrollTopButton.Progress = ScrollScrubberMath.ComputeProgress(offset, scrollable);
        UiMotion.SetFloatingButtonScrollVisibility(HomeQuickFab, showQuickFab);
        HomeQuickFab.IsHitTestVisible = showQuickFab;
        UiMotion.SetFloatingButtonScrollVisibility(HomeCloseResultsFab, showSecondaryFab);
        HomeCloseResultsFab.IsHitTestVisible = HomeCloseResultsFab.IsTabStop = showSecondaryFab;
        UiMotion.SetFloatingButtonScrollVisibility(HomeScrollTopButton, showScrollTop);
        HomeScrollTopButton.IsHitTestVisible = showScrollTop;

        if (HomeFooterText != null)
            UiMotion.SetVisibilityAnimated(HomeFooterText, !searchMode, offsetY: 4, revealMs: 190, hideMs: 130);
    }

    private static string ShortcutTooltip(string label, string? shortcut) => DesktopShortcut.TryParse(shortcut, out var binding)
        ? $"{label}（{binding.FormatForDisplay()}）" : label;

    private bool CanUseHomeCommands() => IsLoaded && ReferenceEquals(Frame?.Content, this) &&
        App.Main is { IsExiting: false } && !DialogCoordinator.IsActive && !ShortcutRecording.IsActive;

    private async Task<bool> PasteLatestLinkAsync()
    {
        var previousText = LinkInput.Text;
        var wasSearching = searchMode;
        try
        {
            var clipboard = Clipboard.GetContent();
            var text = clipboard.Contains(StandardDataFormats.Text) ? await clipboard.GetTextAsync() : "";
            var link = text.Length == 0 ? null : await Task.Run(() => ClipboardPolicy.Links(text).LastOrDefault());
            if (link == null && clipboard.Contains(StandardDataFormats.WebLink) &&
                await clipboard.GetWebLinkAsync() is { IsAbsoluteUri: true } webLink)
                link = await Task.Run(() => ClipboardPolicy.Links(webLink.AbsoluteUri).LastOrDefault());
            if (!CanUseHomeCommands() || searchMode != wasSearching || LinkInput.Text != previousText) return false;
            if (link == null)
            {
                Show("剪贴板中没有可解析的链接。", InfoBarSeverity.Informational);
                return false;
            }
            SetSearchMode(false);
            suppressQuickDisarmOnInput = true;
            try { LinkInput.Text = link; }
            finally { suppressQuickDisarmOnInput = false; }
            return true;
        }
        catch (Exception ex) when (ex is System.Runtime.InteropServices.COMException or InvalidOperationException or UnauthorizedAccessException)
        {
            if (CanUseHomeCommands()) Show("暂时无法读取剪贴板，请手动粘贴。", InfoBarSeverity.Warning);
            return false;
        }
    }

    private async Task RunQuickActionAsync(QuickAction action, bool parseAfterPaste = false)
    {
        if (!CanUseHomeCommands() || quickActionInProgress || preparingDownloads || closingResults || parsing != null || searchRequest != null) return;
        quickActionInProgress = true;
        RefreshQuickActions();
        try
        {
            switch (action)
            {
                case QuickAction.Paste:
                    pastingClipboard = true;
                    SyncParseBusyVisuals();
                    RefreshQuickActions();
                    bool pasted;
                    try { pasted = await PasteLatestLinkAsync(); }
                    finally
                    {
                        pastingClipboard = false;
                        SyncParseBusyVisuals();
                    }
                    if (!pasted)
                    {
                        DisarmQuickPendingIntent();
                        break;
                    }
                    var bufferedIntent = pendingQuickIntent;
                    if (parseAfterPaste || bufferedIntent != HomeQuickPendingIntent.None)
                    {
                        if (bufferedIntent == HomeQuickPendingIntent.AutoParse)
                            pendingQuickIntent = HomeQuickPendingIntent.None;
                        await ParseAsync(false);
                    }
                    break;
                case QuickAction.Parse when !searchMode && !string.IsNullOrWhiteSpace(LinkInput.Text):
                    await ParseAsync(false);
                    break;
                case QuickAction.Download when DownloadButton.IsEnabled && Results.SelectedItems.OfType<ResultRow>().Any():
                    await DownloadSelectedAsync(false);
                    break;
            }
        }
        finally
        {
            quickActionInProgress = false;
            RefreshQuickActions();
        }
    }

    private async void QuickFab_Click(object sender, RoutedEventArgs e)
    {
        if (searchMode || !App.Services.Settings.ShowHomeQuickFab || !CanUseHomeCommands() || preparingDownloads || closingResults)
            return;

        var inputMatchesParsed = activeParsedKey != null && activeParsedKey == CanonicalParseKey(LinkInput.Text);
        var decision = HomeQuickPipeline.DecideTap(new HomeQuickTapContext(
            InputBlank: string.IsNullOrWhiteSpace(LinkInput.Text),
            Pasting: pastingClipboard,
            PreparingParse: false,
            Parsing: parsing != null,
            Estimating: estimating != null,
            CanDownload: DownloadButton.IsEnabled && Results.SelectedItems.OfType<ResultRow>().Any(),
            InputMatchesParsed: inputMatchesParsed,
            PendingIntent: pendingQuickIntent));

        switch (decision)
        {
            case HomeQuickTapDecision.StartPaste:
                await RunQuickActionAsync(QuickAction.Paste);
                break;
            case HomeQuickTapDecision.BufferAutoParse:
                pendingQuickIntent = HomeQuickPendingIntent.AutoParse;
                RefreshQuickActions();
                break;
            case HomeQuickTapDecision.StartParse:
                await RunQuickActionAsync(QuickAction.Parse);
                break;
            case HomeQuickTapDecision.ArmAutoDownload:
                ArmAutoDownloadIntent();
                break;
            case HomeQuickTapDecision.StartDownload:
                await RunQuickActionAsync(QuickAction.Download);
                break;
            case HomeQuickTapDecision.AlreadyArmedFeedback:
                break;
        }
    }

    private void CloseResultsFab_Click(object sender, RoutedEventArgs e)
    {
        if (!CanUseHomeCommands() || !HomeCloseResultsFab.IsHitTestVisible || !HomeCloseResultsFab.IsEnabled) return;
        if (displayedSecondaryMode == HomeSecondaryFabMode.CancelQueuedDownload)
        {
            DisarmQuickPendingIntent();
            return;
        }
        GetHomeScrollViewer()?.ChangeView(null, 0, null);
        BeginResultClose(LinkInput.Text);
    }

    private ScrollScrubIndicator? HomeScrollIndicator(double progress)
    {
        var count = Results.Items.Count;
        if (count <= 0) return null;
        var idx = ScrollScrubberMath.ProgressToIndex(progress, count);
        var primary = Results.Items[idx] switch
        {
            ResultRow row => ScrollScrubberMath.FormatTitleInitial(row.Item.Title),
            NeteaseSearchCollection col => ScrollScrubberMath.FormatTitleInitial(col.Title),
            _ => $"#{idx + 1}",
        };
        return new ScrollScrubIndicator(primary, $"{idx + 1} / {count}");
    }

    private IReadOnlyList<DialLandmark> HomeScrollLandmarks() =>
        ScrollScrubberMath.SampleDialLandmarks(Results.Items.Count, idx =>
        {
            var label = Results.Items[idx] switch
            {
                ResultRow row => ScrollScrubberMath.FormatTitleInitial(row.Item.Title),
                NeteaseSearchCollection col => ScrollScrubberMath.FormatTitleInitial(col.Title),
                _ => $"#{idx + 1}",
            };
            return (label, $"#{idx + 1}");
        });

    private void HomeScrollTop_Requested(object? sender, EventArgs e) => GetHomeScrollViewer()?.ChangeView(null, 0, null);

    private void HomeScroll_ScrubProgressChanged(object? sender, double progress)
    {
        if (GetHomeScrollViewer() is not { ScrollableHeight: > 0 } viewer) return;
        viewer.ChangeView(null, Math.Clamp(progress, 0.0, 1.0) * viewer.ScrollableHeight, null, disableAnimation: true);
    }

    private void HomeScroll_ScrubbingChanged(object? sender, bool active) => homeScrubbing = active;

    private async void HomeShortcut_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (!CanUseHomeCommands() || !DesktopShortcutInput.TryRead(e.Key, out var shortcut)) return;
        if (shortcut is { Ctrl: true, Alt: false, Shift: false, Key: "C" or "V" or "X" or "A" or "Z" } &&
            IsEditingText(FocusManager.GetFocusedElement(XamlRoot) as DependencyObject)) return;
        var settings = App.Services.Settings;

        bool Matches(string? value) => DesktopShortcut.TryParse(value, out var binding) && binding == shortcut;
        var paste = Matches(settings.ShortcutPasteAndParse);
        var parse = Matches(settings.ShortcutParse);
        var download = Matches(settings.ShortcutDownload);
        if ((paste ? 1 : 0) + (parse ? 1 : 0) + (download ? 1 : 0) != 1 || (parse && searchMode)) return;

        e.Handled = true;
        if (!e.KeyStatus.WasKeyDown)
            await RunQuickActionAsync(paste ? QuickAction.Paste : parse ? QuickAction.Parse : QuickAction.Download, parseAfterPaste: paste);
    }

    private static bool IsEditingText(DependencyObject? focused)
    {
        for (var current = focused; current is UIElement; current = VisualTreeHelper.GetParent(current))
        {
            if (current is TextBox or NumberBox or PasswordBox or RichEditBox or AutoSuggestBox or ComboBox { IsEditable: true })
                return true;
        }
        return false;
    }

    private static bool HasShortcutModifiers() => DesktopShortcutInput.HasModifiers;
}
