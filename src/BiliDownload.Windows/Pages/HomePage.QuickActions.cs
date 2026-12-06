using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Windows.ApplicationModel.DataTransfer;
using Windows.System;
using Windows.UI.Core;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private enum QuickAction { Paste, Parse, Download }

    private const double ScrollTopThreshold = 280;
    private const double ScrollDirectionThreshold = 8;
    private ScrollViewer? homeScrollViewer;
    private UIElement? homeShortcutRoot;
    private KeyEventHandler? homeShortcutHandler;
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
            homeShortcutRoot = App.Main?.Content as UIElement;
            homeShortcutRoot?.AddHandler(UIElement.KeyDownEvent, homeShortcutHandler, handledEventsToo: true);
            AttachHomeScrollViewer();
            RefreshQuickActions();
        };
        Unloaded += (_, _) =>
        {
            homeShortcutRoot?.RemoveHandler(UIElement.KeyDownEvent, homeShortcutHandler);
            homeShortcutRoot = null;
            if (homeScrollViewer != null) homeScrollViewer.ViewChanged -= HomeScroll_ViewChanged;
            homeScrollViewer = null;
        };
        Results.Loaded += (_, _) => AttachHomeScrollViewer();
        Results.SelectionChanged += (_, _) => RefreshQuickActions();
        LinkInput.TextChanged += (_, _) => RefreshQuickActions();
        DownloadButton.RegisterPropertyChangedCallback(Control.IsEnabledProperty, (_, _) => RefreshQuickActions());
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
            Results.SelectedItems.OfType<ResultRow>().Any() ? QuickAction.Download : QuickAction.Parse;
    }

    private void RefreshQuickActions()
    {
        if (HomeQuickFab == null || HomeQuickFabIcon == null || HomeScrollTopButton == null ||
            LinkInput == null || Results == null || ParseButton == null || PasteButton == null || DownloadButton == null) return;

        var settings = App.Services.Settings;
        if (!ReferenceEquals(quickActionTooltipSettings, settings))
        {
            ToolTipService.SetToolTip(ParseButton, ShortcutTooltip("解析链接", settings.ShortcutParse));
            ToolTipService.SetToolTip(PasteButton, ShortcutTooltip("粘贴并解析", settings.ShortcutPasteAndParse));
            ToolTipService.SetToolTip(DownloadButton, ShortcutTooltip("下载选中内容", settings.ShortcutDownload));
            quickActionTooltipSettings = settings;
        }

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
            HomeQuickFab.IsEnabled = !quickActionInProgress && !preparingDownloads && !closingResults && parsing == null &&
                (action != QuickAction.Download || DownloadButton.IsEnabled);
        }
        RefreshQuickVisibility();
    }

    private void RefreshQuickVisibility()
    {
        if (HomeQuickFab == null || HomeScrollTopButton == null) return;
        var enabled = App.Services.Settings.ShowHomeQuickFab;
        UiMotion.SetFloatingButtonScrollVisibility(HomeQuickFab, enabled && !searchMode && !hideQuickFabForScroll);
        UiMotion.SetFloatingButtonScrollVisibility(HomeScrollTopButton,
            enabled && homeScrollViewer?.VerticalOffset > ScrollTopThreshold);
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
            var link = clipboard.Contains(StandardDataFormats.Text)
                ? ClipboardPolicy.Links(await clipboard.GetTextAsync()).LastOrDefault() : null;
            if (link == null && clipboard.Contains(StandardDataFormats.WebLink) &&
                await clipboard.GetWebLinkAsync() is { IsAbsoluteUri: true } webLink)
                link = ClipboardPolicy.Links(webLink.AbsoluteUri).LastOrDefault();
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

    private void ScrollTop_Click(object sender, RoutedEventArgs e) => GetHomeScrollViewer()?.ChangeView(null, 0, null);

    private async void HomeShortcut_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (!CanUseHomeCommands()) return;

        var control = IsKeyDown(VirtualKey.Control);
        var alt = IsKeyDown(VirtualKey.Menu);
        if ((!control && !alt) || IsKeyDown(VirtualKey.LeftWindows) || IsKeyDown(VirtualKey.RightWindows) || KeyName(e.Key) is not { } key) return;
        var shift = IsKeyDown(VirtualKey.Shift);
        var settings = App.Services.Settings;

        bool Matches(string? value) => DesktopShortcut.TryParse(value, out var binding) &&
            binding.Ctrl == control && binding.Alt == alt && binding.Shift == shift && binding.Key == key;
        var paste = Matches(settings.ShortcutPasteAndParse);
        var parse = Matches(settings.ShortcutParse);
        var download = Matches(settings.ShortcutDownload);
        if ((paste ? 1 : 0) + (parse ? 1 : 0) + (download ? 1 : 0) != 1 || (parse && searchMode)) return;

        e.Handled = true;
        if (!e.KeyStatus.WasKeyDown)
            await RunQuickActionAsync(paste ? QuickAction.Paste : parse ? QuickAction.Parse : QuickAction.Download, parseAfterPaste: paste);
    }

    private static bool HasShortcutModifiers() => IsKeyDown(VirtualKey.Control) || IsKeyDown(VirtualKey.Menu) ||
        IsKeyDown(VirtualKey.Shift) || IsKeyDown(VirtualKey.LeftWindows) || IsKeyDown(VirtualKey.RightWindows);

    private static bool IsKeyDown(VirtualKey key) =>
        (InputKeyboardSource.GetKeyStateForCurrentThread(key) & CoreVirtualKeyStates.Down) != 0;

    private static string? KeyName(VirtualKey key) => key switch
    {
        >= VirtualKey.A and <= VirtualKey.Z or >= VirtualKey.Number0 and <= VirtualKey.Number9 => ((char)key).ToString(),
        >= VirtualKey.NumberPad0 and <= VirtualKey.NumberPad9 => ((char)('0' + (int)key - (int)VirtualKey.NumberPad0)).ToString(),
        >= VirtualKey.F1 and <= VirtualKey.F24 => $"F{(int)key - (int)VirtualKey.F1 + 1}",
        VirtualKey.Enter => "Enter",
        VirtualKey.Space => "Space",
        VirtualKey.Escape => "Escape",
        VirtualKey.Tab => "Tab",
        VirtualKey.Back => "Backspace",
        VirtualKey.Delete => "Delete",
        VirtualKey.Insert => "Insert",
        VirtualKey.Home => "Home",
        VirtualKey.End => "End",
        VirtualKey.PageUp => "PageUp",
        VirtualKey.PageDown => "PageDown",
        VirtualKey.Up => "Up",
        VirtualKey.Down => "Down",
        VirtualKey.Left => "Left",
        VirtualKey.Right => "Right",
        _ => null
    };
}
