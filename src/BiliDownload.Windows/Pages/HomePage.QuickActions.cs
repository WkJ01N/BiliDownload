using BiliDownload.Core;
using BiliDownload_Windows.Services;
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
    private UIElement? homeShortcutRoot;
    private KeyEventHandler? homeShortcutHandler;
    private long? downloadEnabledToken;
    private double scrollDirectionOffset;
    private bool hideQuickFabForScroll;
    private bool quickActionInProgress;
    private QuickAction? displayedQuickAction;
    private AppSettings? quickActionTooltipSettings;

    private void InitializeQuickActions()
    {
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
        RefreshQuickActions();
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

        var actionsEnabled = !quickActionInProgress && !preparingDownloads && !closingResults && parsing == null;
        HomeCloseResultsFab.IsEnabled = actionsEnabled;
        if (!searchMode)
        {
            var action = CurrentQuickAction();
            if (displayedQuickAction != action)
            {
                displayedQuickAction = action;
                var (glyph, label) = action switch
                {
                    QuickAction.Paste => ("\uE77F", "粘贴剪贴板链接"),
                    QuickAction.Parse => ("\uE721", "解析链接"),
                    _ => ("\uE896", "下载选中内容")
                };
                AutomationProperties.SetName(HomeQuickFab, label);
                ToolTipService.SetToolTip(HomeQuickFab, label);
                if (HomeQuickFab.Visibility == Visibility.Visible)
                    UiMotion.AnimateFloatingButtonState(HomeQuickFabIcon, () =>
                    {
                        if (displayedQuickAction == action) HomeQuickFabIcon.Glyph = glyph;
                    });
                else HomeQuickFabIcon.Glyph = glyph;
            }
            HomeQuickFab.IsEnabled = actionsEnabled && (action != QuickAction.Download || DownloadButton.IsEnabled);
        }
        RefreshQuickVisibility();
    }

    private void RefreshQuickVisibility()
    {
        if (HomeQuickFab == null || HomeScrollTopButton == null || HomeCloseResultsFab == null) return;
        var showQuickFab = App.Services.Settings.ShowHomeQuickFab && !searchMode && !hideQuickFabForScroll;
        var showCloseFab = showQuickFab && resolvedItems.Length > 0 && activeParsedKey != null && downloadedParsedKey == activeParsedKey;
        var showScrollTop = homeScrollViewer?.VerticalOffset > ScrollTopThreshold;
        UiMotion.SetFloatingButtonScrollVisibility(HomeQuickFab, showQuickFab);
        HomeQuickFab.IsHitTestVisible = showQuickFab;
        UiMotion.SetFloatingButtonScrollVisibility(HomeCloseResultsFab, showCloseFab);
        HomeCloseResultsFab.IsHitTestVisible = HomeCloseResultsFab.IsTabStop = showCloseFab;
        UiMotion.SetFloatingButtonScrollVisibility(HomeScrollTopButton, showScrollTop);
        HomeScrollTopButton.IsHitTestVisible = showScrollTop;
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
            LinkInput.Text = link;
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
                    if (await PasteLatestLinkAsync() && parseAfterPaste) await ParseAsync(false);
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
        if (!searchMode && App.Services.Settings.ShowHomeQuickFab) await RunQuickActionAsync(CurrentQuickAction());
    }

    private void CloseResultsFab_Click(object sender, RoutedEventArgs e)
    {
        if (!CanUseHomeCommands() || !HomeCloseResultsFab.IsHitTestVisible || !HomeCloseResultsFab.IsEnabled) return;
        GetHomeScrollViewer()?.ChangeView(null, 0, null);
        BeginResultClose(LinkInput.Text);
    }

    private void ScrollTop_Click(object sender, RoutedEventArgs e) => GetHomeScrollViewer()?.ChangeView(null, 0, null);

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
