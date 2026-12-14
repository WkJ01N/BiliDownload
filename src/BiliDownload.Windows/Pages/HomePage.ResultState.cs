using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private sealed record LinkResults(
        string? Key, string? DownloadedKey, string? VideoQualityReference, string? NeteaseQualityReference,
        bool ClipboardMode, bool LastParseFailed,
        MediaItem[] Items, ResultRow[] Rows, HashSet<string> Selection, PlaylistCursor[] Pages,
        IReadOnlyDictionary<string, IReadOnlyList<MediaVariant>> Estimates,
        IReadOnlyDictionary<string, IReadOnlyList<AudioTrack>> Tracks,
        IReadOnlyDictionary<string, string> TrackIds, IReadOnlyDictionary<string, string> Names, string[] GifExports,
        int Mode, int Export, int Rate, object? QualityOptions, object? Quality,
        object? NeteaseQualityOptions, object? NeteaseQuality, double ScrollOffset, bool QuickFabHiddenForScroll);

    private LinkResults? savedLinkResults;
    private bool showingCollections;
    private bool closingResults;
    private string? quickCloseInput;

    private LinkResults CaptureLinkResults() => new(activeParsedKey, downloadedParsedKey, videoQualityReference, neteaseQualityReference,
        clipboardMode, lastParseFailed,
        resolvedItems, Results.Items.OfType<ResultRow>().ToArray(),
        Results.SelectedItems.OfType<ResultRow>().Select(row => row.Id).ToHashSet(), pages.ToArray(),
        new Dictionary<string, IReadOnlyList<MediaVariant>>(estimates), new Dictionary<string, IReadOnlyList<AudioTrack>>(audioTracks),
        new Dictionary<string, string>(trackIds), new Dictionary<string, string>(names), gifExports.ToArray(),
        ModeBox.SelectedIndex, ExportBox.SelectedIndex, RateBox.SelectedIndex, QualityBox.ItemsSource, QualityBox.SelectedItem,
        NeteaseQualityBox.ItemsSource, NeteaseQualityBox.SelectedItem, GetHomeScrollViewer()?.VerticalOffset ?? 0, hideQuickFabForScroll);

    private void RestoreLinkResults(LinkResults state)
    {
        updatingQuality = true;
        try
        {
            activeParsedKey = state.Key;
            downloadedParsedKey = state.DownloadedKey;
            videoQualityReference = state.VideoQualityReference;
            neteaseQualityReference = state.NeteaseQualityReference;
            clipboardMode = state.ClipboardMode;
            lastParseFailed = state.LastParseFailed;
            resolvedItems = state.Items;
            foreach (var cursor in state.Pages) pages.Enqueue(cursor);
            foreach (var pair in state.Estimates) estimates.Add(pair.Key, pair.Value);
            foreach (var pair in state.Tracks) audioTracks.Add(pair.Key, pair.Value);
            foreach (var pair in state.TrackIds) trackIds.Add(pair.Key, pair.Value);
            foreach (var pair in state.Names) names.Add(pair.Key, pair.Value);
            gifExports.UnionWith(state.GifExports);
            ModeBox.SelectedIndex = state.Mode;
            ExportBox.SelectedIndex = state.Export;
            RateBox.SelectedIndex = state.Rate;
            QualityBox.ItemsSource = state.QualityOptions;
            QualityBox.SelectedItem = state.Quality;
            NeteaseQualityBox.ItemsSource = state.NeteaseQualityOptions;
            NeteaseQualityBox.SelectedItem = state.NeteaseQuality;
            Results.ItemsSource = state.Rows;
            foreach (var row in state.Rows.Where(row => state.Selection.Contains(row.Id))) Results.SelectedItems.Add(row);
            MoreButton.Visibility = pages.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
            if (resolvedItems.Length > 0) RevealResultActions($"找到 {resolvedItems.Length} 个条目");
        }
        finally { updatingQuality = false; }
        Estimate_Changed(this, null!);
        if (state.ScrollOffset > 0)
            DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
            {
                if (searchMode || !ReferenceEquals(Results.ItemsSource, state.Rows) || closingResults) return;
                // Restoring an offset is not a downward scroll gesture.
                scrollDirectionOffset = state.ScrollOffset;
                hideQuickFabForScroll = state.QuickFabHiddenForScroll;
                GetHomeScrollViewer()?.ChangeView(null, state.ScrollOffset, null, disableAnimation: true);
                RefreshQuickVisibility();
            });
    }

    private void SetResultList(bool collections)
    {
        if (showingCollections == collections) return;
        showingCollections = collections;
        Results.ItemsSource = null;
        Results.SelectionMode = collections ? ListViewSelectionMode.None : ListViewSelectionMode.Multiple;
        Results.IsItemClickEnabled = collections;
        Results.ItemTemplate = (DataTemplate)Resources[collections ? "HomeCollectionTemplate" : "HomeResultTemplate"];
        Results.ItemContainerStyle = (Style)Resources[collections ? "HomeCollectionContainerStyle" : "HomeResultContainerStyle"];
    }

    private void RevealResultActions(string title)
    {
        ResetResultClose();
        ResultTitle.Text = title;
        ResultTitle.Visibility = Visibility.Visible;
        UiMotion.SetVisibilityAnimated(EmptyGuide, false, offsetY: 4);
        UiMotion.SetVisibilityAnimated(ResultActions, true, offsetY: -6, revealMs: 220);
        UpdateDismissResultsAction();
    }

    private void ResetResultClose()
    {
        if (!closingResults) return;
        closingResults = false;
        quickCloseInput = null;
        if (Results.ItemsPanelRoot is { } panel) UiMotion.AnimateReveal(panel, durationMs: 0);
    }

    // Navigation and a new parse can interrupt the storyboard before its completion callback.
    private void FinishResultClose()
    {
        if (!closingResults) return;
        var inputToClear = quickCloseInput;
        ResetResultClose();
        // A paste or an import may have supplied the next link during the exit animation.
        if (inputToClear != null && LinkInput.Text == inputToClear)
        {
            LinkInput.Text = "";
            UpdateClearVisibility();
            ClearSearchNotice();
        }
        if (searchMode && expandedSearchCollection != null)
        {
            SearchBack_Click(this, null!);
        }
        else
        {
            if (searchMode) ClearSearchResults();
            else ClearDownloadResults();
            if (pageInactive) UiMotion.AnimateReveal(EmptyGuide, durationMs: 0);
            else UiMotion.SetVisibilityAnimated(EmptyGuide, true, offsetY: 6);
        }
        RefreshQuickActions();
    }

    private void UpdateDismissResultsAction()
    {
        if (DismissResultsLabel == null || DismissResultsButton == null || Results == null) return;
        var label = Results.SelectedItems.Count > 0 ? "取消" : "关闭";
        if (Equals(DismissResultsButton.Tag, label)) return;
        DismissResultsButton.Tag = label;
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(DismissResultsButton, label);
        UiMotion.AnimateFloatingButtonState(DismissResultsLabel, () => DismissResultsLabel.Text = label);
    }

    private void SelectNone_Click(object sender, RoutedEventArgs e)
    {
        if (closingResults || preparingDownloads || resolvedItems.Length == 0) return;
        if (Results.SelectedItems.Count > 0)
        {
            Results.SelectedItems.Clear();
            return;
        }
        BeginResultClose();
    }

    private void BeginResultClose(string? inputToClear = null)
    {
        CancelPending();
        quickCloseInput = inputToClear;
        downloadedParsedKey = null;
        closingResults = true;
        RefreshQuickActions();
        var panel = Results.ItemsPanelRoot;
        if (panel != null) UiMotion.AnimateHide(panel, toOffsetY: 6, durationMs: 140);
        UiMotion.AnimateHide(ResultActions, toOffsetY: 6, durationMs: 170, onHidden: FinishResultClose);
    }
}
