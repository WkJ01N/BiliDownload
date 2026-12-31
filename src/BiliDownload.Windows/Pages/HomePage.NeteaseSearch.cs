using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using BiliDownload_Windows.Services;
using Windows.System;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private bool searchMode;
    private NeteaseSearchKind searchKind = NeteaseSearchKind.Song;
    private string? submittedSearch;
    private int? nextSearchOffset;
    private CancellationTokenSource? searchRequest;
    private NeteaseSearchCollection[] searchCollections = [];
    private NeteaseSearchCollection? expandedSearchCollection;

    private void InputMode_Click(object sender, RoutedEventArgs e) =>
        SetSearchMode(ReferenceEquals(sender, SearchModeButton));

    private void SetSearchMode(bool enabled)
    {
        if (enabled == searchMode || preparingDownloads) return;

        FinishResultClose();
        if (enabled) savedLinkResults = CaptureLinkResults();
        CancelPending();
        parsing = estimating = paging = null;
        searchMode = enabled;
        clipboardMode = false;
        lastParseFailed = false;
        ClearSearchResults();
        ClearSearchNotice();
        ResetParseControls();
        SearchModePanel.IsHitTestVisible = enabled;
        LinkModePanel.IsHitTestVisible = !enabled;
        UiMotion.SetVisibilityAnimated(SearchModePanel, enabled, offsetY: 5);
        UiMotion.SetVisibilityAnimated(LinkModePanel, !enabled, offsetY: 5);
        RefreshParseButton.Visibility = enabled ? Visibility.Collapsed : Visibility.Visible;
        if (enabled)
        {
            // Hide footer before collapsing EmptyGuide so the cheers text never jumps upward.
            HomeFooterText.Visibility = Visibility.Collapsed;
            UiMotion.AnimateHide(EmptyGuide, durationMs: 0);
        }
        else
        {
            UiMotion.AnimateReveal(EmptyGuide, durationMs: 0);
            UiMotion.SetVisibilityAnimated(HomeFooterText, true, offsetY: 0, revealMs: 180, hideMs: 90);
        }
        HomeTitle.Text = enabled ? "网易云搜索" : "链接解析";
        RefreshHomeSegments(animate: true);
        GetHomeScrollViewer()?.ChangeView(null, 0, null, disableAnimation: true);
        if (!enabled && savedLinkResults is { } saved)
        {
            savedLinkResults = null;
            RestoreLinkResults(saved);
        }
        RefreshQuickActions();
        if (enabled) NeteaseSearchInput.Focus(FocusState.Programmatic);
    }

    internal void RefreshTheme()
    {
        RefreshHomeSegments(animate: false);
        SyncHomeDanmakuControls();
        SyncHomeCompressControls();
    }

    private void HomeSegment_SizeChanged(object sender, SizeChangedEventArgs e) => RefreshHomeSegments(animate: false);

    private void RefreshHomeSegments(bool animate)
    {
        if (InputModePill == null || SearchKindPill == null || SearchKinds == null) return;
        ApplySegment(InputModeSegment, InputModePill, [LinkModeButton, SearchModeButton], searchMode ? 1 : 0, animate);
        var kinds = SearchKinds.Children.OfType<Button>().OrderBy(Grid.GetColumn).ToArray();
        var selected = Array.FindIndex(kinds, button => Equals(button.Tag, searchKind.ToString()));
        if (selected >= 0) ApplySegment(SearchKindSegment, SearchKindPill, kinds, selected, animate);
    }

    private void ApplySegment(Border container, Border pill, IReadOnlyList<Button> buttons, int selected, bool animate)
    {
        const double gap = 2;
        var innerWidth = container.ActualWidth - container.Padding.Left - container.Padding.Right -
            container.BorderThickness.Left - container.BorderThickness.Right;
        var width = (innerWidth - gap * (buttons.Count - 1)) / buttons.Count;
        UiMotion.AnimateSlidePill(pill, selected * (width + gap), width, animate);
        var radix = Application.Current.Resources.MergedDictionaries.First(d =>
            d.Source?.OriginalString.EndsWith("RadixTheme.xaml", StringComparison.OrdinalIgnoreCase) == true);
        var theme = (ResourceDictionary)radix.ThemeDictionaries[ActualTheme == ElementTheme.Light ? "Light" : "Default"];
        for (var i = 0; i < buttons.Count; i++)
        {
            buttons[i].FontWeight = i == selected ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal;
            buttons[i].Foreground = (Brush)theme[i == selected ? "SaltAccentSoftForegroundBrush" : "RadixSecondaryTextBrush"];
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetItemStatus(buttons[i], i == selected ? "已选中" : "");
        }
    }

    private void SearchInput_TextChanged(object sender, TextChangedEventArgs e)
    {
        if (!searchMode) return;
        CancelSearchRequest();
        if (submittedSearch != null && NeteaseSearchInput.Text.Trim() != submittedSearch)
        {
            ClearSearchResults();
            ClearSearchNotice();
            return;
        }
        RefreshSearchControls();
    }

    private async void SearchInput_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key != VirtualKey.Enter || HasShortcutModifiers()) return;
        e.Handled = true;
        await SearchPageAsync(append: false);
    }

    private async void Search_Click(object sender, RoutedEventArgs e) => await SearchPageAsync(append: false);

    private async void SearchMore_Click(object sender, RoutedEventArgs e) => await SearchPageAsync(append: true);

    private async void SearchKind_Click(object sender, RoutedEventArgs e)
    {
        if (!searchMode || preparingDownloads || sender is not Button { Tag: string value } ||
            !Enum.TryParse<NeteaseSearchKind>(value, out var kind)) return;
        if (kind == searchKind) return;
        var repeatSearch = submittedSearch != null;
        searchKind = kind;
        RefreshHomeSegments(animate: true);
        CancelSearchRequest();
        ClearSearchResults();
        ClearSearchNotice();
        if (repeatSearch) await SearchPageAsync(append: false);
    }

    private Task SearchPageAsync(bool append)
    {
        if (!searchMode || searchRequest != null || preparingDownloads) return Task.CompletedTask;
        var query = NeteaseSearchInput.Text.Trim();
        if (query.Length == 0) return Task.CompletedTask;
        var offset = 0;
        if (append)
        {
            if (query != submittedSearch || expandedSearchCollection != null || nextSearchOffset is not { } next)
                return Task.CompletedTask;
            offset = next;
        }
        else
        {
            ClearSearchResults();
            submittedSearch = query;
        }

        var kind = searchKind;
        return RunSearchRequestAsync(async ct =>
        {
            var page = await App.Services.Netease.SearchAsync(query, kind, offset, ct: ct);
            ct.ThrowIfCancellationRequested();
            nextSearchOffset = page.NextOffset is { } more && more > offset ? more : null;
            if (kind == NeteaseSearchKind.Song)
            {
                var songs = resolvedItems.Concat(page.Songs).DistinctBy(item => item.Id).ToArray();
                RenderSearchSongs(songs, $"找到 {songs.Length} 首歌曲", "没有找到匹配的结果");
            }
            else
            {
                searchCollections = searchCollections.Concat(page.Collections).DistinctBy(item => item.Id).ToArray();
                RenderSearchCollections();
            }
        }, append ? "无法加载更多结果，请重试。" : "搜索失败，请检查网络后重试。");
    }

    private async void SearchCollection_Click(object sender, ItemClickEventArgs e)
    {
        if (searchMode && showingCollections && e.ClickedItem is NeteaseSearchCollection collection)
            await OpenSearchCollectionAsync(collection);
    }

    private Task OpenSearchCollectionAsync(NeteaseSearchCollection collection) => RunSearchRequestAsync(async ct =>
    {
        var catalogs = await App.Services.Netease.ResolveAsync(collection.Url, ct);
        ct.ThrowIfCancellationRequested();
        var songs = catalogs.SelectMany(catalog => catalog.Items).DistinctBy(item => item.Id).ToArray();
        expandedSearchCollection = collection;
        SearchBackButton.Visibility = Visibility.Visible;
        RenderSearchSongs(songs, collection.Title, "此列表内没有可下载的歌曲。");
    }, "无法展开歌曲列表，请重试。");

    private void SearchBack_Click(object sender, RoutedEventArgs e)
    {
        if (!searchMode || preparingDownloads) return;
        CancelSearchRequest();
        ClearSearchNotice();
        expandedSearchCollection = null;
        SearchBackButton.Visibility = Visibility.Collapsed;
        ClearDownloadResults();
        RenderSearchCollections();
        RefreshSearchControls();
    }

    private async Task RunSearchRequestAsync(Func<CancellationToken, Task> action, string fallbackError)
    {
        if (!searchMode || searchRequest != null || preparingDownloads) return;
        using var request = new CancellationTokenSource();
        searchRequest = request;
        ClearSearchNotice();
        RefreshSearchControls();
        try
        {
            await action(request.Token);
        }
        catch (OperationCanceledException) when (request.IsCancellationRequested) { }
        catch (Exception ex)
        {
            if (!request.IsCancellationRequested)
            {
                Recovery(ex);
                Show(ex is BiliException ? ex.Message : fallbackError, InfoBarSeverity.Error);
            }
        }
        finally
        {
            if (ReferenceEquals(searchRequest, request))
            {
                searchRequest = null;
                RefreshSearchControls();
                if (resolvedItems.Length > 0) Estimate_Changed(this, null!);
            }
        }
    }

    private void RenderSearchSongs(MediaItem[] songs, string title, string emptyMessage)
    {
        SetResultList(false);
        resolvedItems = songs;
        RefreshNames();
        if (songs.Length > 0) RevealResultActions(title);
        else ResultActions.Visibility = ResultTitle.Visibility = Visibility.Collapsed;
        SetSearchStatus(songs.Length == 0 ? emptyMessage : null);
    }

    private void RenderSearchCollections()
    {
        SetResultList(true);
        Results.ItemsSource = searchCollections;
        Results.IsItemClickEnabled = searchRequest == null;
        SetSearchStatus(searchCollections.Length == 0 ? "没有找到匹配的结果" : null);
    }

    private void SetSearchStatus(string? message)
    {
        SearchStatus.Text = message ?? "";
        SearchStatus.Visibility = message == null ? Visibility.Collapsed : Visibility.Visible;
    }

    private void CancelSearchRequest()
    {
        var request = searchRequest;
        if (request == null) return;
        searchRequest = null;
        request.Cancel();
        RefreshSearchControls();
    }

    private void RefreshSearchControls()
    {
        var busy = searchRequest != null;
        var query = NeteaseSearchInput.Text.Trim();
        SearchBusy.IsActive = busy;
        SearchBusy.Visibility = busy ? Visibility.Visible : Visibility.Collapsed;
        NeteaseSearchButton.IsEnabled = !busy && query.Length > 0;
        Results.IsItemClickEnabled = showingCollections && !busy;
        SearchMoreButton.IsEnabled = !busy;
        SearchMoreButton.Visibility = searchMode && nextSearchOffset != null && expandedSearchCollection == null && submittedSearch == query
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    private void ClearSearchResults()
    {
        submittedSearch = null;
        nextSearchOffset = null;
        expandedSearchCollection = null;
        searchCollections = [];
        SearchBackButton.Visibility = Visibility.Collapsed;
        SetSearchStatus(null);
        ClearDownloadResults();
        RefreshSearchControls();
    }

    private void ClearDownloadResults()
    {
        ResetResultClose();
        estimating?.Cancel();
        needsEstimate = false;
        activeParsedKey = null;
        downloadedParsedKey = null;
        resolvedItems = [];
        estimates.Clear();
        audioTracks.Clear();
        trackIds.Clear();
        gifExports.Clear();
        names.Clear();
        pages.Clear();
        updatingQuality = true;
        try
        {
            SetResultList(false);
            Results.ItemsSource = null;
            ClearQualityOptions();
            UiMotion.AnimateHide(ResultActions, durationMs: 0);
            ResultTitle.Visibility = SizeSummary.Visibility = MoreButton.Visibility = Visibility.Collapsed;
            DownloadButton.IsEnabled = false;
            ModeBox.SelectedIndex = searchMode ? 2 : 0;
            ExportBox.SelectedIndex = RateBox.SelectedIndex = 0;
        }
        finally { updatingQuality = false; }
        RefreshQuickActions();
    }

    private void ClearSearchNotice()
    {
        noticeCts?.Cancel();
        noticeCts?.Dispose();
        noticeCts = null;
        Notice.IsOpen = false;
        NoticeProgress.Visibility = NoticeHost.Visibility = Visibility.Collapsed;
        LoginButton.Visibility = RetryButton.Visibility = ComponentButton.Visibility = Visibility.Collapsed;
    }
}
