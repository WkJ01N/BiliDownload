using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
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
        LinkModeButton.IsChecked = !enabled;
        SearchModeButton.IsChecked = enabled;
        if (enabled == searchMode) return;

        CancelPending();
        searchMode = enabled;
        clipboardMode = false;
        ClearSearchResults();
        ClearSearchNotice();
        var searchVisibility = enabled ? Visibility.Visible : Visibility.Collapsed;
        var linkVisibility = enabled ? Visibility.Collapsed : Visibility.Visible;
        SearchModePanel.Visibility = searchVisibility;
        LinkModePanel.Visibility = RefreshParseButton.Visibility = EmptyGuide.Visibility = linkVisibility;
        HomeTitle.Text = enabled ? "网易云搜索" : "链接解析";
        if (enabled) NeteaseSearchInput.Focus(FocusState.Programmatic);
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
        if (e.Key != VirtualKey.Enter) return;
        e.Handled = true;
        await SearchPageAsync(append: false);
    }

    private async void Search_Click(object sender, RoutedEventArgs e) => await SearchPageAsync(append: false);

    private async void SearchMore_Click(object sender, RoutedEventArgs e) => await SearchPageAsync(append: true);

    private async void SearchKind_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton { Tag: string value } || !Enum.TryParse<NeteaseSearchKind>(value, out var kind)) return;
        foreach (var chip in SearchKinds.Children.OfType<ToggleButton>())
            chip.IsChecked = Equals(chip.Tag, value);
        if (kind == searchKind) return;
        var repeatSearch = submittedSearch != null;
        searchKind = kind;
        CancelSearchRequest();
        ClearSearchResults();
        ClearSearchNotice();
        if (repeatSearch) await SearchPageAsync(append: false);
    }

    private Task SearchPageAsync(bool append)
    {
        if (!searchMode || searchRequest != null) return Task.CompletedTask;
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
        if (e.ClickedItem is NeteaseSearchCollection collection)
            await OpenSearchCollectionAsync(collection);
    }

    private Task OpenSearchCollectionAsync(NeteaseSearchCollection collection) => RunSearchRequestAsync(async ct =>
    {
        var catalogs = await App.Services.Netease.ResolveAsync(collection.Url, ct);
        ct.ThrowIfCancellationRequested();
        var songs = catalogs.SelectMany(catalog => catalog.Items).DistinctBy(item => item.Id).ToArray();
        expandedSearchCollection = collection;
        SearchBackButton.Visibility = Visibility.Visible;
        SearchCollections.Visibility = Visibility.Collapsed;
        RenderSearchSongs(songs, collection.Title, "此列表内没有可下载的歌曲。");
    }, "无法展开歌曲列表，请重试。");

    private void SearchBack_Click(object sender, RoutedEventArgs e)
    {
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
        if (!searchMode || searchRequest != null) return;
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
        resolvedItems = songs;
        RefreshNames();
        var visibility = songs.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        ResultActions.Visibility = ResultTitle.Visibility = Results.Visibility = visibility;
        ResultTitle.Text = title;
        SetSearchStatus(songs.Length == 0 ? emptyMessage : null);
    }

    private void RenderSearchCollections()
    {
        SearchCollections.ItemsSource = searchCollections;
        SearchCollections.Visibility = searchCollections.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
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
        SearchCollections.IsEnabled = SearchMoreButton.IsEnabled = !busy;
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
        SearchCollections.ItemsSource = null;
        SearchCollections.Visibility = SearchBackButton.Visibility = Visibility.Collapsed;
        SetSearchStatus(null);
        ClearDownloadResults();
        RefreshSearchControls();
    }

    private void ClearDownloadResults()
    {
        estimating?.Cancel();
        activeParsedKey = qualityReference = null;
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
            Results.ItemsSource = QualityBox.ItemsSource = null;
            Results.Visibility = ResultActions.Visibility = ResultTitle.Visibility = SizeSummary.Visibility = MoreButton.Visibility = Visibility.Collapsed;
            DownloadButton.IsEnabled = false;
            ModeBox.SelectedIndex = searchMode ? 2 : 0;
            ExportBox.SelectedIndex = RateBox.SelectedIndex = 0;
        }
        finally { updatingQuality = false; }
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
