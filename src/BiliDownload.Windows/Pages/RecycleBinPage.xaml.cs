using BiliDownload.Core;
using BiliDownload_Windows.Controls;
using BiliDownload_Windows.Services;
using BiliDownload_Windows.ViewModels;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using System.Collections.ObjectModel;

namespace BiliDownload_Windows.Pages;

public sealed partial class RecycleBinPage : Page
{
    private readonly ObservableCollection<RecycleBinItemViewModel> rows = new();
    private readonly Dictionary<Guid, RecycleBinItemViewModel> knownRows = new();
    private readonly Dictionary<Guid, (string? Path, CompletedFileStatus Status, long? SizeBytes)> checkedFiles = new();
    private readonly DispatcherQueueTimer searchDelay;
    private ScrollViewer? binScrollViewer;
    private bool binScrubbing;
    private RecycledTaskData[] allItems = [];
    private RecycleBinFilterCriteria criteria = new() { SeparateYouTubeMusic = true };
    private bool selectionMode;
    private bool displayedSelectionMode;
    private bool changingSelection;
    private bool syncingRetention;
    private bool busy;
    private bool filterDialogOpen;
    private CancellationTokenSource? noticeCts;

    public RecycleBinPage()
    {
        searchDelay = DispatcherQueue.CreateTimer();
        searchDelay.Interval = TimeSpan.FromMilliseconds(120);
        searchDelay.IsRepeating = false;
        searchDelay.Tick += (_, _) => ApplyFilters();
        InitializeComponent();
        UiMotion.EnableTapOutsideTextBoxUnfocus(this, SearchBox);
        ItemsList.ItemsSource = rows;
        BinScrollTopButton.IndicatorProvider = BinScrollIndicator;
        BinScrollTopButton.LandmarksProvider = BinScrollLandmarks;
        ItemsList.Loaded += (_, _) => AttachBinScrollViewer();
        UiMotion.BindNoticeHost(NoticeHost, Notice, NoticeProgress, () => { noticeCts?.Cancel(); noticeCts?.Dispose(); noticeCts = null; });
        Loaded += async (_, _) =>
        {
            SyncRetentionControl();
            App.Services.Queue.RecycleBinChanged += OnRecycleBinChanged;
            await App.Services.Queue.PurgeExpiredRecycleBinAsync(App.Services.Settings.RecycleBinAutoDeleteDays);
            Refresh();
        };
        Unloaded += (_, _) =>
        {
            DetachBinScrollViewer();
            App.Services.Queue.RecycleBinChanged -= OnRecycleBinChanged;
            searchDelay.Stop();
            noticeCts?.Cancel();
        };
        ActualThemeChanged += (_, _) =>
        {
            foreach (var row in rows) row.RefreshTheme();
        };
    }

    private void OnRecycleBinChanged() => DispatcherQueue.TryEnqueue(Refresh);

    private void SyncRetentionControl()
    {
        syncingRetention = true;
        try
        {
            var days = RecycleBinPolicy.NormalizeAutoDeleteDays(App.Services.Settings.RecycleBinAutoDeleteDays);
            var preset = RecycleBinPolicy.PresetDays.Contains(days);
            RetentionBox.SelectedValue = preset ? days.ToString() : "custom";
            CustomRetentionPanel.Visibility = preset ? Visibility.Collapsed : Visibility.Visible;
            CustomDaysBox.Value = days > 0 ? days : 30;
        }
        finally { syncingRetention = false; }
    }

    private void Refresh()
    {
        if (!IsLoaded) return;
        allItems = App.Services.Queue.RecycleBinSnapshot().ToArray();
        var ids = allItems.Select(item => item.Task.Id).ToHashSet();
        foreach (var id in knownRows.Keys.Where(id => !ids.Contains(id)).ToArray())
        {
            knownRows[id].SelectionChanged -= Row_SelectionChanged;
            knownRows.Remove(id);
        }
        foreach (var id in checkedFiles.Keys.Where(id => !ids.Contains(id)).ToArray()) checkedFiles.Remove(id);
        if (allItems.Length == 0 && selectionMode) SetSelectionMode(false);
        ApplyVisibleRows();
        _ = ProbeFilesAsync(allItems);
    }

    private async Task ProbeFilesAsync(IReadOnlyList<RecycledTaskData> targets)
    {
        var uncheckedItems = targets.Where(item =>
            !string.IsNullOrWhiteSpace(item.Task.FilePath) &&
            (!checkedFiles.TryGetValue(item.Task.Id, out var cached) || cached.Path != item.Task.FilePath)).ToArray();
        if (uncheckedItems.Length == 0) return;
        var results = await Task.Run(() => uncheckedItems.Select(item =>
            (item.Task.Id, item.Task.FilePath, Inspection: CompletedFile.InspectTaskFiles(item.Task))).ToArray());
        if (!IsLoaded) return;
        var changed = false;
        foreach (var (id, path, inspection) in results)
        {
            var effectiveSize = inspection.TotalDisplaySizeBytes is > 0 ? inspection.TotalDisplaySizeBytes :
                checkedFiles.TryGetValue(id, out var existing) && existing.Path == path ? existing.SizeBytes : null;
            if (checkedFiles.TryGetValue(id, out var prev) && prev.Path == path && prev.Status == inspection.Original.Status && prev.SizeBytes == effectiveSize) continue;
            checkedFiles[id] = (path, inspection.Original.Status, effectiveSize);
            if (knownRows.TryGetValue(id, out var row)) row.UpdateFileInspection(path, inspection.Original.Status, effectiveSize);
            changed = true;
        }
        if (changed && (criteria.FileState != QueueFileStateFilter.All || criteria.SortOrder is RecycleBinSortOrder.SizeDesc or RecycleBinSortOrder.SizeAsc))
            ApplyVisibleRows();
    }

    private CompletedFileStatus CachedStatus(DownloadTaskData task) =>
        string.IsNullOrWhiteSpace(task.FilePath) ? CompletedFileStatus.Missing :
        checkedFiles.TryGetValue(task.Id, out var cached) && cached.Path == task.FilePath ? cached.Status : CompletedFileStatus.Unknown;

    private long? CachedSize(DownloadTaskData task) =>
        task.FileSizeBytes is > 0 ? task.FileSizeBytes :
        checkedFiles.TryGetValue(task.Id, out var cached) && cached.Path == task.FilePath ? cached.SizeBytes : null;

    private void ApplyVisibleRows()
    {
        var autoDeleteDays = App.Services.Settings.RecycleBinAutoDeleteDays;
        var visible = RecycleBinPolicy.ApplyFilter(allItems, criteria, CachedStatus, fileSizeResolver: CachedSize);
        var next = new RecycleBinItemViewModel[visible.Count];
        for (var i = 0; i < visible.Count; i++)
        {
            var item = visible[i];
            if (!knownRows.TryGetValue(item.Task.Id, out var row))
            {
                row = new RecycleBinItemViewModel(item, autoDeleteDays);
                row.SelectionChanged += Row_SelectionChanged;
                row.SetSelectionMode(selectionMode);
                knownRows[item.Task.Id] = row;
            }
            else row.Update(item, autoDeleteDays);
            row.UpdateFileInspection(item.Task.FilePath, CachedStatus(item.Task), CachedSize(item.Task));
            next[i] = row;
        }

        ReconcileRows(next);
        if (selectionMode)
        {
            var visibleSet = next.ToHashSet();
            changingSelection = true;
            try
            {
                foreach (var row in knownRows.Values)
                    if (!visibleSet.Contains(row) && row.IsSelected) row.IsSelected = false;
            }
            finally { changingSelection = false; }
        }

        var hasFilter = criteria.HasActiveFilters;
        var nonQueryFilters = (criteria with { Query = null }).ActiveFilterCount;
        FilterCount.Text = nonQueryFilters > 0 ? $"{nonQueryFilters}" : "";
        FilterCount.Visibility = nonQueryFilters > 0 ? Visibility.Visible : Visibility.Collapsed;
        CountText.Text = hasFilter ? $"共 {visible.Count}/{allItems.Length} 项" : $"共 {allItems.Length} 项";
        ClearAllButton.IsEnabled = !busy && allItems.Length > 0;
        UiMotion.SetVisibilityAnimated(Empty, visible.Count == 0, offsetY: 8, revealMs: 200, hideMs: 130);
        ItemsList.IsHitTestVisible = ItemsList.IsTabStop = visible.Count > 0;
        EmptyTitle.Text = hasFilter ? "没有符合筛选条件的回收站记录" : "回收站为空";
        EmptySubtitle.Text = hasFilter
            ? "可清除搜索关键词或筛选条件查看全部记录"
            : $"删除的已完成记录会暂存在这里（当前策略：{RecycleBinPolicy.AutoDeleteLabel(autoDeleteDays)}）";
        EmptyAction.Visibility = hasFilter ? Visibility.Visible : Visibility.Collapsed;
        UpdateBinScrollTop();
        UpdateBatchChrome();
    }

    private void ReconcileRows(IReadOnlyList<RecycleBinItemViewModel> next)
    {
        if (rows.Count == next.Count && rows.SequenceEqual(next)) return;
        var retained = next.ToHashSet();
        for (var i = rows.Count - 1; i >= 0; i--)
            if (!retained.Contains(rows[i])) rows.RemoveAt(i);
        for (var i = 0; i < next.Count; i++)
        {
            if (i == rows.Count) { rows.Add(next[i]); continue; }
            if (ReferenceEquals(rows[i], next[i])) continue;
            var existing = rows.IndexOf(next[i]);
            if (existing >= 0) rows.Move(existing, i);
            else rows.Insert(i, next[i]);
        }
    }

    private void SetSelectionMode(bool enabled)
    {
        selectionMode = enabled;
        foreach (var row in knownRows.Values) row.SetSelectionMode(enabled);
        UpdateBatchChrome();
    }

    private void Row_SelectionChanged(object? sender, EventArgs e)
    {
        if (!changingSelection) UpdateBatchChrome();
    }

    private void UpdateBatchChrome()
    {
        UiMotion.SetVisibilityAnimated(BatchSelectButton, rows.Count > 0 || selectionMode, offsetY: -4);
        UiMotion.SetVisibilityAnimated(BatchBar, selectionMode, offsetY: -6, revealMs: 210, hideMs: 160);
        BatchBar.IsHitTestVisible = selectionMode;
        var selectionModeChanged = displayedSelectionMode != selectionMode;
        if (selectionModeChanged)
        {
            displayedSelectionMode = selectionMode;
            var label = selectionMode ? "取消" : "批量选择";
            BatchSelectButton.Style = (Style)Application.Current.Resources[selectionMode ? "SaltPillAccentCompactButtonStyle" : "SaltCompactButtonStyle"];
            AutomationProperties.SetName(BatchSelectButton, label);
            UiMotion.AnimateFloatingButtonState(BatchSelectLabel, () => BatchSelectLabel.Text = label);
        }
        var selectedCount = selectionMode ? rows.Count(r => r.IsSelected) : 0;
        var expectedTitle = selectionMode ? $"已选 {selectedCount} 项" : "回收站";
        if (PageTitle.Text != expectedTitle)
        {
            if (selectionModeChanged)
                UiMotion.AnimateFloatingButtonState(PageTitle, () => PageTitle.Text = expectedTitle);
            else
                PageTitle.Text = expectedTitle;
        }
        if (!selectionMode) return;
        SelectAllButton.IsEnabled = selectedCount < rows.Count;
        SelectNoneButton.IsEnabled = selectedCount > 0;
        BatchRestoreButton.IsEnabled = selectedCount > 0 && !busy;
        BatchDeleteButton.IsEnabled = selectedCount > 0 && !busy;
    }

    private void Back_Click(object sender, RoutedEventArgs e)
    {
        if (selectionMode) { SetSelectionMode(false); return; }
        App.Main.OpenSettings();
    }

    private void SearchBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        searchDelay.Stop();
        searchDelay.Start();
    }

    private void ApplyFilters()
    {
        searchDelay.Stop();
        criteria = criteria with { Query = SearchBox.Text.Trim() };
        ApplyVisibleRows();
    }

    private void ClearFilters_Click(object sender, RoutedEventArgs e)
    {
        SearchBox.Text = "";
        criteria = new RecycleBinFilterCriteria { SeparateYouTubeMusic = true };
        ApplyVisibleRows();
    }

    private async void Filter_Click(object sender, RoutedEventArgs e)
    {
        if (filterDialogOpen || XamlRoot is not { } root) return;
        filterDialogOpen = true;
        try
        {
            if (await QueueFilterDialog.ShowRecycleBinAsync(root, criteria) is { } selected && IsLoaded)
            {
                criteria = selected;
                ApplyVisibleRows();
            }
        }
        finally { filterDialogOpen = false; }
    }

    private async void RetentionBox_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (syncingRetention || RetentionBox.SelectedValue is not string tag) return;
        if (tag == "custom")
        {
            CustomRetentionPanel.Visibility = Visibility.Visible;
            if (double.IsNaN(CustomDaysBox.Value) || CustomDaysBox.Value < 1) CustomDaysBox.Value = 30;
            return;
        }
        CustomRetentionPanel.Visibility = Visibility.Collapsed;
        if (int.TryParse(tag, out var days)) await SaveRetentionDaysAsync(days);
    }

    private async void ApplyCustomDays_Click(object sender, RoutedEventArgs e)
    {
        if (double.IsNaN(CustomDaysBox.Value)) return;
        var days = RecycleBinPolicy.NormalizeAutoDeleteDays((int)Math.Round(CustomDaysBox.Value));
        CustomDaysBox.Value = days;
        await SaveRetentionDaysAsync(days);
    }

    private async Task SaveRetentionDaysAsync(int days)
    {
        var normalized = RecycleBinPolicy.NormalizeAutoDeleteDays(days);
        try
        {
            App.Services.SaveSettings(App.Services.Settings with { RecycleBinAutoDeleteDays = normalized });
            var purged = normalized > 0 ? await App.Services.Queue.PurgeExpiredRecycleBinAsync(normalized) : 0;
            ApplyVisibleRows();
            Show(purged > 0
                ? $"已设为{RecycleBinPolicy.AutoDeleteLabel(normalized)}，并清理了 {purged} 条过期记录。"
                : $"已设为{RecycleBinPolicy.AutoDeleteLabel(normalized)}。", InfoBarSeverity.Success);
        }
        catch (Exception)
        {
            Show("无法保存自动清理设置，请重试。", InfoBarSeverity.Warning);
        }
    }

    private void BatchSelect_Click(object sender, RoutedEventArgs e)
    {
        if (selectionMode || rows.Count > 0) SetSelectionMode(!selectionMode);
    }

    private void BatchExit_Click(object sender, RoutedEventArgs e) => SetSelectionMode(false);

    private void SelectAll_Click(object sender, RoutedEventArgs e) => SetSelected(rows, true);
    private void SelectNone_Click(object sender, RoutedEventArgs e) => SetSelected(knownRows.Values, false);

    private void SetSelected(IEnumerable<RecycleBinItemViewModel> targets, bool selected)
    {
        changingSelection = true;
        try { foreach (var row in targets) row.IsSelected = selected; }
        finally { changingSelection = false; }
        UpdateBatchChrome();
    }

    private void ItemsList_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (selectionMode && e.ClickedItem is RecycleBinItemViewModel row) row.IsSelected = !row.IsSelected;
    }

    private void ItemContainer_Changing(ListViewBase sender, ContainerContentChangingEventArgs args) { }

    private async void Restore_Click(object sender, RoutedEventArgs e)
    {
        if (busy || sender is not FrameworkElement { Tag: RecycleBinItemViewModel row }) return;
        await RestoreIdsAsync([row.Id]);
    }

    private async void BatchRestore_Click(object sender, RoutedEventArgs e)
    {
        var ids = rows.Where(r => r.IsSelected).Select(r => r.Id).ToArray();
        if (busy || ids.Length == 0) return;
        await RestoreIdsAsync(ids);
        SetSelectionMode(false);
    }

    private async Task RestoreIdsAsync(IReadOnlyList<Guid> ids)
    {
        busy = true;
        UpdateBatchChrome();
        try
        {
            var count = await App.Services.Queue.RestoreFromRecycleBinAsync(ids);
            if (count > 0) Show(count == 1 ? "已恢复到「已完成」。" : $"已恢复 {count} 条记录到「已完成」。", InfoBarSeverity.Success);
        }
        catch (Exception)
        {
            Show("恢复失败，请重试。", InfoBarSeverity.Error);
        }
        finally
        {
            busy = false;
            Refresh();
        }
    }

    private async void PermanentDelete_Click(object sender, RoutedEventArgs e)
    {
        if (busy || sender is not FrameworkElement { Tag: RecycleBinItemViewModel row }) return;
        await ConfirmPermanentDeleteAsync([row.Data], clearAll: false);
    }

    private async void BatchDelete_Click(object sender, RoutedEventArgs e)
    {
        var targets = rows.Where(r => r.IsSelected).Select(r => r.Data).ToArray();
        if (busy || targets.Length == 0) return;
        await ConfirmPermanentDeleteAsync(targets, clearAll: false);
    }

    private async void ClearAll_Click(object sender, RoutedEventArgs e)
    {
        if (busy || allItems.Length == 0) return;
        await ConfirmPermanentDeleteAsync(allItems, clearAll: true);
    }

    private async Task ConfirmPermanentDeleteAsync(IReadOnlyList<RecycledTaskData> targets, bool clearAll)
    {
        if (targets.Count == 0 || !IsLoaded || XamlRoot is not { } root) return;
        busy = true;
        UpdateBatchChrome();
        try
        {
            var summaryFiles = await Task.Run(() => CompletedFile.SummarizeDeletable(targets.Select(t => t.Task)));
            if (!IsLoaded) return;

            var panel = new StackPanel { Spacing = 10 };
            panel.Children.Add(new TextBlock
            {
                Text = clearAll
                    ? $"将永久清空回收站中的全部 {targets.Count} 条记录，此操作无法撤销。"
                    : $"将从回收站永久删除选中的 {targets.Count} 条记录，此操作无法撤销。",
                TextWrapping = TextWrapping.Wrap,
            });
            var initialCount = summaryFiles.CountFor(DeleteVideoFileScope.Both);
            CheckBox? deleteFilesBox = !summaryFiles.HasAny ? null : new CheckBox
            {
                Content = initialCount > 1 ? $"同时删除仍保留的本地文件（{initialCount} 个）" : "同时删除仍保留的本地文件",
                IsChecked = false,
            };
            RadioButtons? scopeRadios = null;
            if (deleteFilesBox != null)
            {
                panel.Children.Add(deleteFilesBox);
                if (summaryFiles.NeedsVariantChoice)
                {
                    scopeRadios = new RadioButtons
                    {
                        Header = "检测到同时存在原视频与弹幕版，请选择删除范围",
                        Items =
                        {
                            "全部删除（原视频 + 弹幕版）",
                            "仅删原视频（保留弹幕版）",
                            "仅删弹幕版（保留原视频）",
                        },
                        SelectedIndex = 0,
                    };
                    var scopeHost = new StackPanel
                    {
                        Spacing = 6,
                        Margin = new Thickness(24, 0, 0, 0),
                        Visibility = Visibility.Collapsed,
                    };
                    scopeHost.Children.Add(scopeRadios);
                    scopeRadios.SelectionChanged += (_, _) =>
                    {
                        var sc = scopeRadios.SelectedIndex switch
                        {
                            1 => DeleteVideoFileScope.OriginalOnly,
                            2 => DeleteVideoFileScope.DanmakuOnly,
                            _ => DeleteVideoFileScope.Both,
                        };
                        var c = summaryFiles.CountFor(sc);
                        deleteFilesBox.Content = c > 1 ? $"同时删除仍保留的本地文件（{c} 个）" : "同时删除仍保留的本地文件";
                    };
                    deleteFilesBox.Checked += (_, _) =>
                        UiMotion.SetVisibilityAnimated(scopeHost, true, offsetY: -4, revealMs: 180, hideMs: 120);
                    deleteFilesBox.Unchecked += (_, _) =>
                        UiMotion.SetVisibilityAnimated(scopeHost, false, offsetY: -4, revealMs: 180, hideMs: 120);
                    panel.Children.Add(scopeHost);
                }
            }

            var dialog = new ContentDialog
            {
                XamlRoot = root,
                Title = clearAll ? "清空回收站？" : "彻底删除记录？",
                Content = panel,
                PrimaryButtonText = clearAll ? "确认清空" : "彻底删除",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Close,
            };
            if (await DialogCoordinator.ShowAsync(dialog) != ContentDialogResult.Primary || !IsLoaded) return;

            var deleteFiles = deleteFilesBox?.IsChecked == true;
            var deleteScope = scopeRadios?.SelectedIndex switch
            {
                1 => DeleteVideoFileScope.OriginalOnly,
                2 => DeleteVideoFileScope.DanmakuOnly,
                _ => DeleteVideoFileScope.Both,
            };
            var result = clearAll
                ? await App.Services.Queue.ClearRecycleBinAsync(deleteFiles, deleteScope)
                : await App.Services.Queue.DeleteFromRecycleBinAsync(targets.Select(t => t.Task.Id), deleteFiles, deleteScope);
            if (selectionMode) SetSelectionMode(false);
            if (result.FileFailures > 0)
                Show($"已彻底删除 {result.Removed} 条记录，有 {result.FileFailures} 个本地文件无法删除。", InfoBarSeverity.Warning);
            else if (result.Removed > 0)
                Show(clearAll ? $"已清空回收站（共 {result.Removed} 条）。" : $"已彻底删除 {result.Removed} 条记录。", InfoBarSeverity.Success);
        }
        catch (Exception)
        {
            Show("彻底删除失败，请重试。", InfoBarSeverity.Error);
        }
        finally
        {
            busy = false;
            Refresh();
        }
    }

    private void AttachBinScrollViewer()
    {
        ItemsList.ApplyTemplate();
        var viewer = FindScrollViewer(ItemsList);
        if (viewer == null || ReferenceEquals(viewer, binScrollViewer)) return;
        DetachBinScrollViewer();
        binScrollViewer = viewer;
        viewer.ViewChanged += BinScroll_ViewChanged;
        UpdateBinScrollTop();
    }

    private void DetachBinScrollViewer()
    {
        if (binScrollViewer == null) return;
        binScrollViewer.ViewChanged -= BinScroll_ViewChanged;
        binScrollViewer = null;
    }

    private static ScrollViewer? FindScrollViewer(DependencyObject root)
    {
        for (var i = 0; i < Microsoft.UI.Xaml.Media.VisualTreeHelper.GetChildrenCount(root); i++)
        {
            var child = Microsoft.UI.Xaml.Media.VisualTreeHelper.GetChild(root, i);
            if (child is ScrollViewer viewer) return viewer;
            if (FindScrollViewer(child) is { } nested) return nested;
        }
        return null;
    }

    private void BinScroll_ViewChanged(object? sender, ScrollViewerViewChangedEventArgs e)
    {
        BinScrollTopButton?.NotifyListScroll();
        UpdateBinScrollTop();
    }

    private void UpdateBinScrollTop()
    {
        var offset = binScrollViewer?.VerticalOffset ?? 0;
        var scrollable = binScrollViewer?.ScrollableHeight ?? 0;
        var visible = rows.Count > 0 && (offset > 200 || binScrubbing);
        BinScrollTopButton.ScrubberStyle = App.Services.Settings.QuickScrubberStyle;
        BinScrollTopButton.KeepOpen = App.Services.Settings.QuickScrubberKeepOpen;
        BinScrollTopButton.EnableQuickScrub = rows.Count >= 4;
        BinScrollTopButton.Progress = ScrollScrubberMath.ComputeProgress(offset, scrollable);
        UiMotion.SetFloatingButtonScrollVisibility(BinScrollTopButton, visible);
        BinScrollTopButton.IsHitTestVisible = visible;
    }

    private ScrollScrubIndicator? BinScrollIndicator(double progress)
    {
        if (rows.Count == 0) return null;
        var idx = ScrollScrubberMath.ProgressToIndex(progress, rows.Count);
        var target = rows[idx];
        var primary = criteria.SortOrder switch
        {
            RecycleBinSortOrder.TitleAsc => ScrollScrubberMath.FormatTitleInitial(target.Item.Title),
            RecycleBinSortOrder.SizeDesc or RecycleBinSortOrder.SizeAsc => ScrollScrubberMath.FormatSizeBubble(target.EffectiveFileSizeBytes),
            _ => ScrollScrubberMath.FormatTimeBubble(target.Data.DeletedAt),
        };
        return new ScrollScrubIndicator(primary, $"{idx + 1} / {rows.Count}");
    }

    private IReadOnlyList<DialLandmark> BinScrollLandmarks() =>
        ScrollScrubberMath.SampleDialLandmarks(rows.Count, idx =>
        {
            var target = rows[idx];
            var label = criteria.SortOrder switch
            {
                RecycleBinSortOrder.TitleAsc => ScrollScrubberMath.FormatTitleInitial(target.Item.Title),
                RecycleBinSortOrder.SizeDesc or RecycleBinSortOrder.SizeAsc => ScrollScrubberMath.FormatSizeBubble(target.EffectiveFileSizeBytes),
                _ => ScrollScrubberMath.FormatTimeShort(target.Data.DeletedAt),
            };
            return (label, $"#{idx + 1}");
        });

    private void BinScrollTop_Requested(object? sender, EventArgs e) => binScrollViewer?.ChangeView(null, 0, null);

    private void BinScroll_ScrubProgressChanged(object? sender, double progress)
    {
        if (binScrollViewer is not { ScrollableHeight: > 0 } viewer) return;
        viewer.ChangeView(null, Math.Clamp(progress, 0.0, 1.0) * viewer.ScrollableHeight, null, disableAnimation: true);
    }

    private void BinScroll_ScrubbingChanged(object? sender, bool active) => binScrubbing = active;

    private void Show(string text, InfoBarSeverity severity) =>
        UiMotion.ShowAnimatedNotice(NoticeHost, Notice, NoticeProgress, text, severity, hasActions: false, noticeCts, c => noticeCts = c);
}
