using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using System.Diagnostics;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage;
using BiliDownload_Windows.ViewModels;
using System.Collections.ObjectModel;
using BiliDownload_Windows.Services;
using Microsoft.UI.Dispatching;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage : Page
{
    private bool completed;
    private readonly ObservableCollection<DownloadTaskViewModel> rows = new();
    private readonly Dictionary<Guid, DownloadTaskViewModel> knownRows = new();
    private readonly Dictionary<Guid, (DownloadTaskData Task, string Text)> searchIndex = new();
    private readonly DispatcherQueueTimer searchDelay;
    private readonly DispatcherQueueTimer fileCheckTimer;
    private DownloadTaskData[] pageTasks = [];
    private readonly Dictionary<Guid, int> pagePositions = new();
    private readonly Dictionary<Guid, int> progressOrder = new();
    private bool smoke;
    private bool selectionMode;
    private bool changingSelection;
    private bool displayedSelectionMode;
    private bool displayedBatchMissingMode;
    private bool applyingBatch;
    private CancellationTokenSource? noticeCts;
    private CancellationTokenSource? fileCheckLifetime;
    private bool checkingFiles;
    private bool fileCheckRequested;
    private int queueTipIndex = PageFooters.PickInitialQueueTipIndex(App.Services.Settings.ClickableTipDismissCount);
    private int queueKaomojiIndex = Random.Shared.Next(PageFooters.QueueKaomojis.Count);
    private int completedKaomojiIndex = Random.Shared.Next(PageFooters.CompletedKaomojis.Count);

    public void ShowSmokeState(DownloadState state)
    {
        smoke = true;
        var item = new MediaItem("video:smoke", "响应式界面验证：这是一条较长的视频标题，用于检查窄窗口中的文字换行和操作菜单", "第一部分  下载后可复制文件、打开文件夹或播放", "", MediaKind.Video, 1, "BV1xx411c7mD", 1, 0, 1, "https://www.bilibili.com/");
        var task = new DownloadTaskData(Guid.NewGuid(), item, 80, "", state, state == DownloadState.Completed ? 100 : 42,
            state == DownloadState.Failed ? "请求受限，可登录或稍后重试" : state.ToString(),
            FailureKind: state == DownloadState.Failed ? BiliErrorKind.RequestRestricted : null)
        {
            Transfer = state == DownloadState.Downloading ? new DownloadTelemetry(4.2 * 1024 * 1024, TimeSpan.FromSeconds(12)) : null
        };
        pageTasks = [task];
        UpdateSpeed(QueueSummary.From(pageTasks));
        ApplyVisibleRows();
        UpdateBatchActions();
    }

    public QueuePage()
    {
        searchDelay = DispatcherQueue.CreateTimer();
        searchDelay.Interval = TimeSpan.FromMilliseconds(120);
        searchDelay.IsRepeating = false;
        searchDelay.Tick += (_, _) => ApplyFilters();
        fileCheckTimer = DispatcherQueue.CreateTimer();
        fileCheckTimer.IsRepeating = false;
        fileCheckTimer.Tick += async (_, _) =>
        {
            fileCheckTimer.Stop();
            await CheckVisibleFilesAsync();
        };
        InitializeComponent();
        UiMotion.EnableTapOutsideTextBoxUnfocus(this, TaskSearchBox);
        Tasks.ItemsSource = rows;
        QueueScrollTopButton.IndicatorProvider = QueueScrollIndicator;
        QueueScrollTopButton.LandmarksProvider = QueueScrollLandmarks;
        Tasks.Loaded += (_, _) => AttachQueueScrollViewer();
        UiMotion.BindNoticeHost(NoticeHost, Notice, NoticeProgress, () => { noticeCts?.Cancel(); noticeCts?.Dispose(); noticeCts = null; });
        Loaded += (_, _) =>
        {
            Refresh();
            if (!completed) return;
            App.Main.Activated += CompletedWindow_Activated;
            if (App.Main.IsForeground) StartFileChecks();
        };
        Unloaded += (_, _) =>
        {
            DetachQueueScrollViewer();
            noticeCts?.Cancel();
            searchDelay.Stop();
            App.Main.Activated -= CompletedWindow_Activated;
            StopFileChecks();
        };
        ActualThemeChanged += (_, _) => RefreshTheme();
    }

    internal void RefreshTheme()
    {
        foreach (var row in rows) row.RefreshTheme();
    }

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        completed = e.Parameter as string == "completed";
        SetSelectionMode(false);
        PageTitle.Text = completed ? "已完成" : "下载队列";
        ActiveBadge.Visibility = completed ? Visibility.Collapsed : Visibility.Visible;
        PauseAllMenuItem.Visibility = ResumeAllMenuItem.Visibility = RetryFailedMenuItem.Visibility = ClearCanceledMenuItem.Visibility =
            completed ? Visibility.Collapsed : Visibility.Visible;
        ClearCompletedMenuItem.Visibility = completed ? Visibility.Visible : Visibility.Collapsed;
    }

    private void Refresh()
    {
        if (!IsLoaded || smoke) return;
        var snapshot = App.Services.Queue.Snapshot();
        RefreshRows(snapshot, QueueSummary.From(snapshot));
    }

    private void Header_SizeChanged(object sender, SizeChangedEventArgs args)
    {
        var stack = PageTitle.ActualWidth + StatsStrip.ActualWidth + 12 > QueueHeader.ActualWidth;
        if (stack == (Grid.GetRow(StatsStrip) == 1)) return;
        Grid.SetRow(StatsStrip, stack ? 1 : 0);
        StatsStrip.HorizontalAlignment = stack ? HorizontalAlignment.Left : HorizontalAlignment.Right;
        QueueHeader.RowSpacing = stack ? 8 : 0;
    }

    private void UpdateSpeed(QueueSummary summary)
    {
        var speed = !completed && summary.BytesPerSecond > 0
            ? DownloadTelemetry.Format(new(summary.BytesPerSecond, null)) : null;
        if (speed != null && TotalSpeedText.Text != speed)
        {
            TotalSpeedText.Text = speed;
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(TotalSpeedText, $"总下载速度 {speed}");
        }
        UiMotion.SetVisibilityAnimated(SpeedBadge, speed != null, offsetY: 0, revealMs: 150, hideMs: 120);
    }

    // MainWindow supplies the same throttled snapshot used by the navigation badges and taskbar.
    internal void RefreshRows(IReadOnlyList<DownloadTaskData> snapshot, QueueSummary summary)
    {
        if (smoke) return;
        UpdateSpeed(summary);
        pageTasks = snapshot.Where(task => completed == (task.State == DownloadState.Completed)).ToArray();
        pagePositions.Clear();
        for (var i = 0; i < pageTasks.Length; i++) pagePositions[pageTasks[i].Id] = i;
        foreach (var id in knownRows.Keys.Where(id => !pagePositions.ContainsKey(id)).ToArray())
        {
            knownRows[id].SelectionChanged -= Row_SelectionChanged;
            knownRows.Remove(id);
        }
        foreach (var id in searchIndex.Keys.Where(id => !pagePositions.ContainsKey(id)).ToArray()) searchIndex.Remove(id);
        foreach (var id in checkedFiles.Keys.Where(id => !pagePositions.ContainsKey(id)).ToArray()) checkedFiles.Remove(id);
        if (pageTasks.Length == 0 && selectionMode) SetSelectionMode(false);
        ApplyVisibleRows();
        UpdateBatchActions();
    }

    internal void RefreshProgress(ReadOnlySpan<DownloadTaskData> running, QueueSummary summary)
    {
        if (completed || smoke) return;
        UpdateSpeed(summary);
        ApplyProgress(running);
    }

    private void ApplyProgress(ReadOnlySpan<DownloadTaskData> running)
    {
        foreach (var task in running)
        {
            if (!pagePositions.TryGetValue(task.Id, out var index)) { Refresh(); return; }
            UpdateRow(index, task);
        }
        // Check both neighbours after applying the whole sample. Most ticks do not change the order.
        if (progressOrder.Count == 0) return;
        foreach (var task in running)
        {
            if (!progressOrder.TryGetValue(task.Id, out var index)) continue;
            if (index > 0 && OutOfOrder(index - 1) || index + 1 < rows.Count && OutOfOrder(index))
            {
                ApplyVisibleRows();
                return;
            }
        }
    }

    private void UpdateRow(int index, DownloadTaskData task)
    {
        if (ReferenceEquals(pageTasks[index], task)) return;
        pageTasks[index] = task;
        if (knownRows.TryGetValue(task.Id, out var row)) row.Update(task);
    }

    private bool OutOfOrder(int index)
    {
        var a = rows[index].Data;
        var b = rows[index + 1].Data;
        return a.Progress < b.Progress || a.Progress == b.Progress &&
            (a.CreatedAt < b.CreatedAt || a.CreatedAt == b.CreatedAt && pagePositions[a.Id] > pagePositions[b.Id]);
    }

    private void TaskSearch_TextChanged(object sender, TextChangedEventArgs e)
    {
        searchDelay.Stop();
        searchDelay.Start();
    }

    private void CompletedWindow_Activated(object sender, WindowActivatedEventArgs e)
    {
        if (e.WindowActivationState == WindowActivationState.Deactivated)
            StopFileChecks();
        else
            StartFileChecks();
    }

    private void StartFileChecks()
    {
        fileCheckLifetime ??= new();
        ScheduleFileCheck(soon: true);
    }

    private void StopFileChecks()
    {
        fileCheckTimer.Stop();
        fileCheckRequested = false;
        // Invalidate the lifetime before cancellation can resume a check's finally block.
        var lifetime = fileCheckLifetime;
        fileCheckLifetime = null;
        lifetime?.Cancel();
        lifetime?.Dispose();
    }

    private void TaskContainer_Changing(ListViewBase sender, ContainerContentChangingEventArgs e)
    {
        if (!e.InRecycleQueue) ScheduleFileCheck(soon: true);
    }

    private void ScheduleFileCheck(bool soon)
    {
        if (fileCheckLifetime == null || smoke) return;
        if (checkingFiles)
        {
            fileCheckRequested |= soon;
            return;
        }
        var delay = soon ? TimeSpan.FromMilliseconds(80) : TimeSpan.FromSeconds(12);
        if (fileCheckTimer.IsRunning && fileCheckTimer.Interval <= delay) return;
        fileCheckTimer.Stop();
        fileCheckTimer.Interval = delay;
        fileCheckTimer.Start();
    }

    private async Task CheckVisibleFilesAsync()
    {
        if (fileCheckLifetime == null || smoke || queueScrubbing) return;
        var ct = fileCheckLifetime.Token;
        checkingFiles = true;
        try
        {
            var targets = FileCheckTargets();
            if (targets.Count == 0) return;
            var results = await Task.Run(() => targets.Select(target =>
            {
                ct.ThrowIfCancellationRequested();
                return (target.Id, target.FilePath, target.FileSizeBytes, Inspection: CompletedFile.InspectTaskFiles(target));
            }).ToArray(), ct);
            ct.ThrowIfCancellationRequested();
            var currentPaths = pageTasks.ToDictionary(task => task.Id, task => task.FilePath);
            var changed = false;
            Dictionary<Guid, long>? sizesToBackfill = null;
            foreach (var result in results)
            {
                if (currentPaths.TryGetValue(result.Id, out var path) && path == result.FilePath)
                {
                    changed |= RecordFileInspection(result.Id, path, result.Inspection.Original.Status, result.Inspection.TotalDisplaySizeBytes);
                    if (result.FileSizeBytes == null && result.Inspection.Original.SizeBytes is > 0)
                    {
                        sizesToBackfill ??= new Dictionary<Guid, long>();
                        sizesToBackfill[result.Id] = result.Inspection.Original.SizeBytes.Value;
                    }
                }
            }
            if (sizesToBackfill is { Count: > 0 })
                _ = App.Services.Queue.BackfillFileSizesAsync(sizesToBackfill);
            if ((FiltersByFile || SortsBySize) && changed) ApplyVisibleRows();
            else if (selectionMode) UpdateBatchChrome();
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
        finally
        {
            checkingFiles = false;
            var soon = fileCheckRequested;
            fileCheckRequested = false;
            ScheduleFileCheck(soon);
        }
    }

    private void ApplyVisibleRows()
    {
        var filters = PageCriteria;
        var visible = FilterTasks(filters);
        var next = new DownloadTaskViewModel[visible.Count];
        for (var index = 0; index < visible.Count; index++)
        {
            var task = visible[index];
            if (!knownRows.TryGetValue(task.Id, out var row))
            {
                row = new DownloadTaskViewModel(task);
                row.SelectionChanged += Row_SelectionChanged;
                row.SetSelectionMode(completed && selectionMode);
                knownRows.Add(task.Id, row);
            }
            else row.Update(task);
            ApplyCachedFileStatus(row, task);
            next[index] = row;
        }

        ReconcileVisibleRows(next);
        progressOrder.Clear();
        if (criteria.SortOrder == QueueSortOrder.ProgressDesc)
            for (var i = 0; i < next.Length; i++) progressOrder[next[i].Data.Id] = i;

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

        var hasFilters = filters.HasActiveFilters;
        RefreshFilterChrome();
        CompletedCountText.Text = completed
            ? (hasFilters ? $"已完成 {visible.Count}/{pageTasks.Length}" : $"已完成 {visible.Count}")
            : (hasFilters ? $"队列 {visible.Count}/{pageTasks.Length}" : $"队列 {visible.Count}");
        UpdateCompletedCompanionFooter();
        if (!completed)
            ActiveCountText.Text = $"进行中 {visible.Count(task => QueueBatch.CanApply(task, QueueBatchAction.PauseAll))}";
        UiMotion.SetVisibilityAnimated(Empty, visible.Count == 0, offsetY: 8, revealMs: 220, hideMs: 140);
        Tasks.IsHitTestVisible = Tasks.IsTabStop = visible.Count > 0;
        UpdateQueueScrollTop();
        EmptyTitle.Text = visible.Count == 0 && AwaitingFileStatus() ? "正在检查本地文件…" : hasFilters
            ? (completed ? "没有符合筛选条件的记录" : "没有符合筛选条件的任务")
            : (completed ? "暂无已完成内容" : "暂无下载任务");
        EmptySubtitle.Visibility = hasFilters ? Visibility.Collapsed : Visibility.Visible;
        EmptySubtitle.Text = completed ? "下载完成的内容会显示在这里" : "下载完成后会自动归入「已完成」";
        EmptyAction.Content = hasFilters ? "清除筛选" : "去解析链接";
        UpdateBatchChrome();
    }

    private void UpdateCompletedCompanionFooter()
    {
        if (CompletedCompanionFooter == null || CompletedCompanionCountText == null || CompletedCompanionKaomojiText == null) return;
        var showCompleted = completed && pageTasks.Length > 0;
        CompletedCompanionFooter.Visibility = showCompleted ? Visibility.Visible : Visibility.Collapsed;
        if (showCompleted)
        {
            CompletedCompanionCountText.Text = PageFooters.CompletedCompanionLabel(pageTasks.Length);
            CompletedCompanionKaomojiText.Text = PageFooters.CompletedKaomojis[Math.Clamp(completedKaomojiIndex, 0, PageFooters.CompletedKaomojis.Count - 1)];
        }

        var tip = PageFooters.QueueTips[Math.Clamp(queueTipIndex, 0, PageFooters.QueueTips.Count - 1)];
        var face = PageFooters.QueueKaomojis[Math.Clamp(queueKaomojiIndex, 0, PageFooters.QueueKaomojis.Count - 1)];
        if (QueueEmptyTipsButton != null)
        {
            QueueEmptyTipsButton.Visibility = !completed ? Visibility.Visible : Visibility.Collapsed;
            QueueEmptyTipText.Text = tip;
            QueueEmptyKaomojiText.Text = face;
        }
        if (QueueListTipsFooter != null)
        {
            QueueListTipsFooter.Visibility = !completed && rows.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
            QueueListTipText.Text = tip;
            QueueListKaomojiText.Text = face;
        }
    }

    private void QueueTips_Click(object sender, RoutedEventArgs e)
    {
        var hintClicks = PageFooters.IsClickableHintTip(queueTipIndex)
            ? App.Services.RecordClickableTipClicked()
            : App.Services.Settings.ClickableTipDismissCount;
        queueTipIndex = PageFooters.NextQueueTipIndex(queueTipIndex, hintClicks);
        queueKaomojiIndex = PageFooters.NextDistinctIndex(queueKaomojiIndex, PageFooters.QueueKaomojis.Count);
        var tip = PageFooters.QueueTips[queueTipIndex];
        var face = PageFooters.QueueKaomojis[queueKaomojiIndex];
        void Apply()
        {
            if (QueueEmptyTipText != null) QueueEmptyTipText.Text = tip;
            if (QueueEmptyKaomojiText != null) QueueEmptyKaomojiText.Text = face;
            if (QueueListTipText != null) QueueListTipText.Text = tip;
            if (QueueListKaomojiText != null) QueueListKaomojiText.Text = face;
        }
        if (rows.Count == 0 && QueueEmptyTipsContent != null)
            UiMotion.AnimateFloatingButtonState(QueueEmptyTipsContent, Apply);
        else if (QueueListTipsContent != null)
            UiMotion.AnimateFloatingButtonState(QueueListTipsContent, Apply);
        else
            Apply();
    }

    private void CompletedCompanion_Click(object sender, RoutedEventArgs e)
    {
        completedKaomojiIndex = PageFooters.NextDistinctIndex(completedKaomojiIndex, PageFooters.CompletedKaomojis.Count);
        var face = PageFooters.CompletedKaomojis[completedKaomojiIndex];
        UiMotion.AnimateFloatingButtonState(CompletedCompanionKaomojiText, () => CompletedCompanionKaomojiText.Text = face);
    }

    private void ReconcileVisibleRows(IReadOnlyList<DownloadTaskViewModel> next)
    {
        if (rows.Count == next.Count && rows.SequenceEqual(next)) return;
        var retained = next.ToHashSet();
        for (var index = rows.Count - 1; index >= 0; index--)
        {
            if (!retained.Contains(rows[index])) rows.RemoveAt(index);
        }
        for (var index = 0; index < next.Count; index++)
        {
            if (index == rows.Count)
            {
                rows.Add(next[index]);
                continue;
            }
            if (ReferenceEquals(rows[index], next[index])) continue;
            var existing = rows.IndexOf(next[index]);
            if (existing >= 0) rows.Move(existing, index);
            else rows.Insert(index, next[index]);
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
        UiMotion.SetVisibilityAnimated(BatchSelectButton, completed && (rows.Count > 0 || selectionMode), offsetY: -4);
        UiMotion.SetVisibilityAnimated(BatchBar, completed && selectionMode, offsetY: -6, revealMs: 210, hideMs: 160);
        BatchBar.IsHitTestVisible = completed && selectionMode;
        var selectionModeChanged = displayedSelectionMode != selectionMode;
        if (selectionModeChanged)
        {
            displayedSelectionMode = selectionMode;
            var label = selectionMode ? "取消" : "批量选择";
            BatchSelectButton.Style = (Style)Application.Current.Resources[selectionMode ? "SaltPillAccentCompactButtonStyle" : "SaltCompactButtonStyle"];
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(BatchSelectButton, label);
            UiMotion.AnimateFloatingButtonState(BatchSelectLabel, () => BatchSelectLabel.Text = label);
        }

        var selectedRows = selectionMode ? rows.Where(r => r.IsSelected).ToArray() : [];
        var count = selectedRows.Length;
        var expectedTitle = completed && selectionMode ? $"已选 {count} 项" : (completed ? "已完成" : "下载队列");
        if (PageTitle.Text != expectedTitle)
        {
            if (selectionModeChanged)
                UiMotion.AnimateFloatingButtonState(PageTitle, () => PageTitle.Text = expectedTitle);
            else
                PageTitle.Text = expectedTitle;
        }
        if (!selectionMode) return;

        SelectAllButton.IsEnabled = count < rows.Count;
        SelectNoneButton.IsEnabled = count > 0;
        var hasMissingSelected = selectedRows.Any(row => !row.CanUseFile);
        if (displayedBatchMissingMode != hasMissingSelected)
        {
            displayedBatchMissingMode = hasMissingSelected;
            var primaryLabel = hasMissingSelected ? "下载缺失项" : "复制文件";
            BatchCopyButton.Style = (Style)Application.Current.Resources[hasMissingSelected ? "SaltPillAccentCompactButtonStyle" : "SaltCompactButtonStyle"];
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(BatchCopyButton, primaryLabel);
            UiMotion.AnimateFloatingButtonState(BatchCopyLabel, () => BatchCopyLabel.Text = primaryLabel);
        }
        BatchCopyButton.IsEnabled = count > 0 && !applyingBatch;
        BatchRemoveButton.IsEnabled = count > 0 && !applyingBatch;
    }

    private void BatchSelect_Click(object sender, RoutedEventArgs e)
    {
        if (!completed) return;
        if (selectionMode || rows.Count > 0) SetSelectionMode(!selectionMode);
    }

    private void BatchExit_Click(object sender, RoutedEventArgs e)
    {
        SetSelectionMode(false);
    }

    private void SelectAll_Click(object sender, RoutedEventArgs e)
    {
        SetSelectedRows(rows, true);
    }

    private void SelectNone_Click(object sender, RoutedEventArgs e)
    {
        SetSelectedRows(knownRows.Values, false);
    }

    private void SetSelectedRows(IEnumerable<DownloadTaskViewModel> targets, bool selected)
    {
        changingSelection = true;
        try { foreach (var row in targets) row.IsSelected = selected; }
        finally { changingSelection = false; }
        UpdateBatchChrome();
    }

    private void Tasks_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (completed && selectionMode && e.ClickedItem is DownloadTaskViewModel row)
            row.IsSelected = !row.IsSelected;
    }

    private async void BatchCopy_Click(object sender, RoutedEventArgs e)
    {
        var selected = rows.Where(r => r.IsSelected).ToArray();
        if (selected.Length == 0) return;
        if (selected.Any(row => !row.CanUseFile))
        {
            try
            {
                var missingIds = new List<Guid>();
                foreach (var row in selected)
                {
                    if ((await CheckFileAsync(row)).Status == CompletedFileStatus.Missing)
                        missingIds.Add(row.Data.Id);
                }
                if (missingIds.Count == 0)
                {
                    Show("所选本地文件均正常，可直接复制。", InfoBarSeverity.Informational);
                    return;
                }
                var added = await App.Services.Queue.RedownloadCompletedBatchAsync(missingIds);
                if (added > 0)
                {
                    SetSelectionMode(false);
                    Show($"已将 {added} 项缺失内容加入下载队列。", InfoBarSeverity.Success);
                    App.Main.OnDownloadsQueued(this);
                }
                else
                {
                    Show("所选缺失项已在下载队列中。", InfoBarSeverity.Informational);
                }
            }
            catch (Exception)
            {
                Show("无法重新加入下载队列，请重试。", InfoBarSeverity.Warning);
            }
            finally { UpdateBatchChrome(); }
            return;
        }
        try
        {
            var files = new List<IStorageItem>();
            foreach (var row in selected)
            {
                if (await CheckFileAsync(row) is { Path: { } path, Status: CompletedFileStatus.Available })
                    files.Add(await StorageFile.GetFileFromPathAsync(path));
            }
            if (files.Count == 0) throw new BiliException("所选条目找不到有效的本地文件。");
            var data = new DataPackage { RequestedOperation = DataPackageOperation.Copy };
            data.SetStorageItems(files);
            Clipboard.SetContent(data);
            Clipboard.Flush();
            Show($"已复制 {files.Count} 个文件。", InfoBarSeverity.Success);
        }
        catch (Exception ex)
        {
            Show(ex is BiliException ? ex.Message : "批量复制失败，请检查文件是否被移动或删除。", InfoBarSeverity.Warning);
        }
        finally { UpdateBatchChrome(); }
    }

    private async void BatchRemove_Click(object sender, RoutedEventArgs e)
    {
        var targets = rows.Where(r => r.IsSelected).Select(r => r.Data).ToArray();
        if (targets.Length == 0) return;
        await ConfirmRemoveAsync(targets, batchSelection: true);
    }

    private void EmptyAction_Click(object sender, RoutedEventArgs e)
    {
        if (!PageCriteria.HasActiveFilters)
        {
            App.Main.OpenHome();
            return;
        }
        TaskSearchBox.Text = "";
        criteria = new QueueFilterCriteria { SeparateYouTubeMusic = true };
        ApplyFilters();
    }

    private void UpdateBatchActions()
    {
        PauseAllMenuItem.IsEnabled = !completed && CanApply(QueueBatchAction.PauseAll);
        ResumeAllMenuItem.IsEnabled = !completed && CanApply(QueueBatchAction.ResumeAll);
        RetryFailedMenuItem.IsEnabled = !completed && CanApply(QueueBatchAction.RetryFailed);
        ClearCanceledMenuItem.IsEnabled = !completed && CanApply(QueueBatchAction.ClearCanceled);
        ClearCompletedMenuItem.IsEnabled = completed && CanApply(QueueBatchAction.ClearCompleted);
        BatchActionsButton.IsEnabled = !applyingBatch && (PauseAllMenuItem.IsEnabled || ResumeAllMenuItem.IsEnabled ||
            RetryFailedMenuItem.IsEnabled || ClearCanceledMenuItem.IsEnabled || ClearCompletedMenuItem.IsEnabled);
    }

    private bool CanApply(QueueBatchAction action) => pageTasks.Any(task => QueueBatch.CanApply(task, action));

    private async void QueueBatch_Click(object sender, RoutedEventArgs e)
    {
        if (applyingBatch || sender is not MenuFlyoutItem { Tag: string tag } ||
            !Enum.TryParse<QueueBatchAction>(tag, out var action) || !CanApply(action)) return;
        applyingBatch = true;
        UpdateBatchActions();
        UpdateBatchChrome();
        try
        {
            var count = action == QueueBatchAction.ClearCompleted
                ? await ConfirmClearCompletedAsync()
                : await App.Services.Queue.ApplyBatchAsync(action);
            if (count == 0) return;
            var message = action switch
            {
                QueueBatchAction.PauseAll => $"已暂停 {count} 项任务。",
                QueueBatchAction.ResumeAll => $"已继续 {count} 项任务。",
                QueueBatchAction.RetryFailed => $"已重试 {count} 项失败任务。",
                QueueBatchAction.ClearCanceled => $"已清理 {count} 条取消记录。",
                _ => $"已清空 {count} 条已完成记录。"
            };
            Show(message, InfoBarSeverity.Success);
        }
        catch (Exception)
        {
            Show("批量操作未能完成，请重试。", InfoBarSeverity.Warning);
        }
        finally
        {
            applyingBatch = false;
            UpdateBatchActions();
            UpdateBatchChrome();
            Refresh();
        }
    }

    private static DownloadTaskData Item(object sender) => ((DownloadTaskViewModel)((FrameworkElement)sender).Tag).Data;
    private async void Pause_Click(object sender, RoutedEventArgs e) => await Change(sender, DownloadState.Paused);
    private async void Resume_Click(object sender, RoutedEventArgs e) => await Change(sender, DownloadState.Queued);
    private async void Cancel_Click(object sender, RoutedEventArgs e) => await Change(sender, DownloadState.Canceled);

    private async Task Change(object sender, DownloadState state)
    {
        try { await App.Services.Queue.SetStateAsync(Item(sender).Id, state); }
        catch (Exception) { Show("无法更新任务状态，请重试。", InfoBarSeverity.Error); }
    }

    private async void Remove_Click(object sender, RoutedEventArgs e) => await ConfirmRemoveAsync([Item(sender)]);

    private async void RedownloadMissing_Click(object sender, RoutedEventArgs e)
    {
        var row = (DownloadTaskViewModel)((FrameworkElement)sender).Tag;
        try
        {
            if ((await CheckFileAsync(row)).Status != CompletedFileStatus.Missing) return;
            if (await App.Services.Queue.RedownloadCompletedAsync(row.Data.Id))
                App.Main.OnDownloadsQueued(this);
            else
                Show("记录已更新，或相同任务已在队列中。", InfoBarSeverity.Informational);
        }
        catch (Exception)
        {
            Show("无法加入下载队列，请重试。", InfoBarSeverity.Error);
        }
    }

    private async void YoutubeSettings_Click(object sender, RoutedEventArgs e)
    {
        var kind = Item(sender).FailureKind;
        if (kind is BiliErrorKind.XSession or BiliErrorKind.YoutubeSession)
        {
            var result = await WebLoginWindow.ShowAsync(kind == BiliErrorKind.XSession ? WebLoginPlatform.X : WebLoginPlatform.YouTube);
            if (result.Outcome == LoginOutcome.Success)
            {
                Show("登录成功，可点击「继续 / 重试」。", InfoBarSeverity.Success);
                Refresh();
            }
            else if (result.Outcome == LoginOutcome.Failed && result.Message != null)
            {
                Show(result.Message, InfoBarSeverity.Warning);
            }
        }
        else if (kind == BiliErrorKind.XComponent)
        {
            App.Main.OpenYoutubeSettings();
        }
        else
        {
            App.Main.OpenYoutubeSettings();
        }
    }

    private async void Login_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { IsEnabled: true } button) return;
        button.IsEnabled = false;
        try
        {
            var result = Item(sender).FailureKind == BiliErrorKind.NeteaseSession
                ? await WebLoginWindow.ShowAsync(WebLoginPlatform.Netease)
                : await LoginFlow.ShowAsync(XamlRoot);
            if (result.Outcome == LoginOutcome.Success) Refresh();
            if (AuthRecovery.LoginMessage(result, forTask: true) is { } message)
                Show(message, result.Outcome == LoginOutcome.Success ? InfoBarSeverity.Success : InfoBarSeverity.Warning);
        }
        finally { button.IsEnabled = true; }
    }

    private void AudioSettings_Click(object sender, RoutedEventArgs e) => App.Main.OpenAudioSettings();

    private async void Reparse_Click(object sender, RoutedEventArgs e)
    {
        var task = Item(sender);
        var audio = task.AudioOutput != null || task.Item.X == null && task.Item.ExternalPlatform == null;
        await App.Main.ReparseAsync(task.Item.ExternalSourceUrl ?? task.Item.CanonicalPageUrl(), audio, forceRefresh: true);
    }

    private async void RedownloadOther_Click(object sender, RoutedEventArgs e)
    {
        var task = Item(sender);
        var item = task.Item;
        var isGif = item.X?.Kind == "gif";
        var isAssetCollection = item.ExternalPlatform == BridgePlatform.Osu ||
            item.IsExternalDirectAttachment ||
            item.X is { Kind: "image" or "markdown" };
        var canVideo = !isAssetCollection && item.Netease == null && !item.IsExternalAudioItem && !item.IsExternalDirectMedia && (item.X == null || item.X.Kind == "video");
        var canAudio = !isAssetCollection && !item.IsExternalDirectMedia && (item.Netease != null || item.X == null || (item.X.Kind == "video" && item.X.HasAudio));

        var modeItems = new List<(string Key, string Label)>();
        if (isAssetCollection)
        {
            // Asset collection mode renders a dedicated file-type/attachment picker instead of video/audio tabs.
        }
        else if (isGif)
        {
            modeItems.Add(("mp4", "原始 MP4"));
            modeItems.Add(("gif", "动图 GIF"));
        }
        else
        {
            if (canVideo) modeItems.Add(("video", "视频"));
            if (canAudio)
            {
                modeItems.Add(("audio", "原音"));
                modeItems.Add(("mp3", "MP3"));
            }
        }

        var panel = new StackPanel { Spacing = 14 };

        // Video preview header card
        var headerGrid = new Grid { ColumnSpacing = 12 };
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var coverBox = new Border
        {
            Width = 76,
            Height = 48,
            CornerRadius = new CornerRadius(8),
            Background = Application.Current.Resources["SaltSubCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
        };
        var coverInner = new Grid();
        coverInner.Children.Add(new FontIcon { Glyph = "\uE714", FontSize = 16, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center });
        if (BiliDownload_Windows.Services.CoverImageLoader.Create(item.Cover) is { } coverImg)
            coverInner.Children.Add(new Image { Source = coverImg, Stretch = Microsoft.UI.Xaml.Media.Stretch.UniformToFill });
        coverBox.Child = coverInner;
        headerGrid.Children.Add(coverBox);

        var titleStack = new StackPanel { Spacing = 3, VerticalAlignment = VerticalAlignment.Center };
        titleStack.Children.Add(new TextBlock
        {
            Text = item.Title,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            TextWrapping = TextWrapping.Wrap,
            MaxLines = 2,
        });
        var currentFormatLabel = task.AudioOutput != null
            ? task.AudioOutput.Summary
            : isAssetCollection && !string.IsNullOrWhiteSpace(item.PartTitle)
                ? item.PartTitle
                : (item.X?.Kind == "gif" ? (item.X.ExportGif ? "动图 GIF" : "原始 MP4") : item.X?.Kind == "image" ? "图片" : item.X?.Kind == "markdown" ? "正文 Markdown" : item.ExternalMediaKind == "audio" || item.Music ? "音频" : "视频");
        titleStack.Children.Add(new TextBlock
        {
            Text = $"当前记录：{currentFormatLabel}",
            FontSize = 12,
            Opacity = 0.72,
            TextTrimming = TextTrimming.CharacterEllipsis,
        });
        Grid.SetColumn(titleStack, 1);
        headerGrid.Children.Add(titleStack);

        var headerCard = new Border
        {
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(10),
            Background = Application.Current.Resources["SaltSubCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
            Child = headerGrid,
        };
        panel.Children.Add(headerCard);

        var defaultKey = isAssetCollection
            ? "assets"
            : isGif
                ? (item.X?.ExportGif == true ? "mp4" : "gif")
                : (canVideo && canAudio ? (task.AudioOutput == null ? "audio" : "video") : modeItems.FirstOrDefault().Key ?? "direct");
        var selectedModeIdx = Math.Max(0, modeItems.FindIndex(m => m.Key == defaultKey));
        var selectedMp3Rate = 320;

        Border? modeSegBorder = null;
        Border? modePill = null;
        var modeButtons = new List<Button>();
        void UpdateModeSeg(bool animate)
        {
            if (modeSegBorder == null || modePill == null || modeButtons.Count == 0) return;
            var innerW = modeSegBorder.ActualWidth - 6;
            if (innerW > 12)
            {
                var w = (innerW - (modeButtons.Count - 1) * 2.0) / modeButtons.Count;
                UiMotion.AnimateSlidePill(modePill, selectedModeIdx * (w + 2.0), w, animate);
            }
            for (var i = 0; i < modeButtons.Count; i++)
            {
                modeButtons[i].FontWeight = i == selectedModeIdx ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal;
                modeButtons[i].Opacity = i == selectedModeIdx ? 1.0 : 0.72;
            }
        }

        if (modeItems.Count > 1)
        {
            var segGrid = new Grid();
            modePill = new Border
            {
                HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Stretch,
                CornerRadius = new CornerRadius(8),
                Background = Application.Current.Resources["SaltCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
                BorderBrush = Application.Current.Resources["CardStrokeColorDefaultBrush"] as Microsoft.UI.Xaml.Media.Brush,
                BorderThickness = new Thickness(1),
            };
            segGrid.Children.Add(modePill);

            var btnGrid = new Grid { ColumnSpacing = 2 };
            for (var i = 0; i < modeItems.Count; i++)
            {
                btnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                var idx = i;
                var btn = new Button
                {
                    Content = modeItems[i].Label,
                    MinWidth = 0,
                    Style = Application.Current.Resources["SaltSegmentButtonStyle"] as Style,
                };
                Grid.SetColumn(btn, i);
                btnGrid.Children.Add(btn);
                modeButtons.Add(btn);
            }
            segGrid.Children.Add(btnGrid);
            modeSegBorder = new Border
            {
                CornerRadius = new CornerRadius(10),
                Padding = new Thickness(3),
                Background = Application.Current.Resources["SaltSubCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
                BorderBrush = Application.Current.Resources["CardStrokeColorDefaultBrush"] as Microsoft.UI.Xaml.Media.Brush,
                BorderThickness = new Thickness(1),
                Child = segGrid,
            };
            modeSegBorder.SizeChanged += (_, _) => UpdateModeSeg(animate: false);
            panel.Children.Add(modeSegBorder);
        }

        var loadingRow = new Grid { ColumnSpacing = 8, Visibility = Visibility.Collapsed };
        loadingRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        loadingRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        var spinner = new ProgressRing { Width = 18, Height = 18, IsActive = false };
        var loadingLabel = new TextBlock { Text = "正在获取可用画质 / 音轨…", TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center };
        Grid.SetColumn(loadingLabel, 1);
        loadingRow.Children.Add(spinner);
        loadingRow.Children.Add(loadingLabel);
        panel.Children.Add(loadingRow);

        var qualityBox = new ComboBox { Header = "选择画质", HorizontalAlignment = HorizontalAlignment.Stretch, Visibility = Visibility.Collapsed };
        var trackBox = new ComboBox { Header = "选择音轨", HorizontalAlignment = HorizontalAlignment.Stretch, Visibility = Visibility.Collapsed };
        var assetBox = new ComboBox
        {
            Header = item.ExternalPlatform == BridgePlatform.Osu ? "选择谱面文件类型" : "选择可下载项",
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Visibility = Visibility.Collapsed,
        };

        // MP3 bitrate segmented control
        var bitrateHost = new StackPanel { Spacing = 6, Visibility = Visibility.Collapsed };
        bitrateHost.Children.Add(new TextBlock { Text = "MP3 码率", FontSize = 13, Opacity = 0.78 });
        var bitrateRates = new[] { 320, 192, 128 };
        var bitrateButtons = new List<Button>();
        var bitratePill = new Border
        {
            HorizontalAlignment = HorizontalAlignment.Left,
            VerticalAlignment = VerticalAlignment.Stretch,
            CornerRadius = new CornerRadius(8),
            Background = Application.Current.Resources["SaltCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
            BorderBrush = Application.Current.Resources["CardStrokeColorDefaultBrush"] as Microsoft.UI.Xaml.Media.Brush,
            BorderThickness = new Thickness(1),
        };
        var bitrateSegGrid = new Grid();
        bitrateSegGrid.Children.Add(bitratePill);
        var bitrateBtnGrid = new Grid { ColumnSpacing = 2 };
        for (var i = 0; i < bitrateRates.Length; i++)
        {
            bitrateBtnGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            var btn = new Button
            {
                Content = $"{bitrateRates[i]} kb/s",
                Tag = bitrateRates[i],
                MinWidth = 0,
                Padding = new Thickness(4, 6, 4, 6),
                Style = Application.Current.Resources["SaltSegmentButtonStyle"] as Style,
            };
            Grid.SetColumn(btn, i);
            bitrateBtnGrid.Children.Add(btn);
            bitrateButtons.Add(btn);
        }
        bitrateSegGrid.Children.Add(bitrateBtnGrid);
        var bitrateSegBorder = new Border
        {
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(3),
            Background = Application.Current.Resources["SaltSubCardBackgroundBrush"] as Microsoft.UI.Xaml.Media.Brush,
            BorderBrush = Application.Current.Resources["CardStrokeColorDefaultBrush"] as Microsoft.UI.Xaml.Media.Brush,
            BorderThickness = new Thickness(1),
            Child = bitrateSegGrid,
        };
        void UpdateBitrateSeg(bool animate)
        {
            var innerW = bitrateSegBorder.ActualWidth - 6;
            var idx = Math.Max(0, Array.IndexOf(bitrateRates, selectedMp3Rate));
            if (innerW > 12)
            {
                var w = (innerW - 4.0) / bitrateRates.Length;
                UiMotion.AnimateSlidePill(bitratePill, idx * (w + 2.0), w, animate);
            }
            for (var i = 0; i < bitrateButtons.Count; i++)
            {
                bitrateButtons[i].FontWeight = i == idx ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal;
                bitrateButtons[i].Opacity = i == idx ? 1.0 : 0.72;
            }
        }
        bitrateSegBorder.SizeChanged += (_, _) => UpdateBitrateSeg(animate: false);
        bitrateHost.Children.Add(bitrateSegBorder);

        var infoText = new TextBlock { FontSize = 12, TextWrapping = TextWrapping.Wrap, Opacity = 0.82 };
        panel.Children.Add(assetBox);
        panel.Children.Add(qualityBox);
        panel.Children.Add(bitrateHost);
        panel.Children.Add(trackBox);
        panel.Children.Add(infoText);

        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot,
            Title = "下载其他格式",
            Content = panel,
            PrimaryButtonText = "加入下载队列",
            SecondaryButtonText = "在解析页打开",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
            IsPrimaryButtonEnabled = false,
        };

        IReadOnlyList<MediaVariant>? cachedVariants = null;
        IReadOnlyList<AudioTrack>? cachedTracks = null;
        IReadOnlyList<MediaVariant>? cachedNeteaseVariants = null;
        IReadOnlyList<MediaItem>? cachedAssets = null;
        CancellationTokenSource? modeRequest = null;

        string CurrentKey() => isAssetCollection ? "assets" : modeItems.Count == 0 ? "direct" : modeItems[Math.Clamp(selectedModeIdx, 0, modeItems.Count - 1)].Key;
        int CurrentMp3Rate() => selectedMp3Rate;

        void UpdateSummary()
        {
            var key = CurrentKey();
            if (key == "assets" && cachedAssets is { Count: > 0 } && assetBox.SelectedIndex >= 0 && assetBox.SelectedIndex < cachedAssets.Count)
            {
                var chosen = cachedAssets[assetBox.SelectedIndex];
                var label = string.IsNullOrWhiteSpace(chosen.PartTitle) ? chosen.Title : chosen.PartTitle;
                infoText.Text = $"将下载：{label} ({chosen.ItemExtension()})";
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = true;
            }
            else if (key == "video" && cachedVariants is { Count: > 0 } && qualityBox.SelectedIndex >= 0 && qualityBox.SelectedIndex < cachedVariants.Count)
            {
                var v = cachedVariants[qualityBox.SelectedIndex];
                infoText.Text = $"已选画质：{v.DisplayLabel}";
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = true;
            }
            else if (key is "audio" or "mp3" && cachedTracks is { Count: > 0 } && trackBox.SelectedIndex >= 0 && trackBox.SelectedIndex < cachedTracks.Count)
            {
                var output = new AudioOutput(cachedTracks[trackBox.SelectedIndex], key == "mp3" ? CurrentMp3Rate() : 0);
                infoText.Text = output.Summary;
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = true;
            }
            else if (key is "mp4" or "gif")
            {
                infoText.Text = key == "gif" ? "将转换为循环 GIF 动图导出。" : "将保留原始 MP4 动图文件下载。";
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = true;
            }
            else if (key == "direct")
            {
                infoText.Text = "可直接重新加入下载队列，或在解析页重新解析整个帖子。";
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = item.X?.Available != false;
            }
            else
            {
                dialog.IsPrimaryButtonEnabled = false;
            }
        }

        void SetLoading(bool loading)
        {
            spinner.IsActive = loading;
            UiMotion.SetVisibilityAnimated(loadingRow, loading, offsetY: 4, revealMs: 160, hideMs: 0);
        }

        void StopModeRequest()
        {
            var previous = modeRequest;
            modeRequest = null;
            previous?.Cancel();
            SetLoading(false);
        }

        async Task RefreshModeAsync(bool initialOpen = false)
        {
            StopModeRequest();
            using var request = new CancellationTokenSource();
            modeRequest = request;
            var ct = request.Token;
            var key = CurrentKey();
            UiMotion.AnimateHide(assetBox, durationMs: 0);
            UiMotion.AnimateHide(qualityBox, durationMs: 0);
            UiMotion.AnimateHide(trackBox, durationMs: 0);
            UiMotion.AnimateHide(infoText, durationMs: 0);
            UiMotion.SetVisibilityAnimated(bitrateHost, key == "mp3", offsetY: -4, revealMs: 190, hideMs: 0);
            if (key == "mp3") UpdateBitrateSeg(animate: false);
            dialog.IsPrimaryButtonEnabled = false;
            infoText.Text = "";

            try
            {
                if (initialOpen && !UiMotion.IsSmokeTest)
                {
                    await Task.Delay(80, ct);
                    ct.ThrowIfCancellationRequested();
                }

                if (key == "assets")
                {
                    if (cachedAssets == null)
                    {
                        loadingLabel.Text = item.ExternalPlatform == BridgePlatform.Osu ? "正在获取谱面可用文件类型…" : "正在获取可用下载项…";
                        SetLoading(true);
                        var sourceUrl = item.ExternalSourceUrl ?? item.CanonicalPageUrl();
                        var catalogs = string.IsNullOrWhiteSpace(sourceUrl)
                            ? []
                            : await App.Services.Media.ResolveAsync(sourceUrl, ct);
                        ct.ThrowIfCancellationRequested();
                        cachedAssets = catalogs.SelectMany(c => c.Items).DistinctBy(i => i.Id).ToArray();
                        assetBox.Items.Clear();
                        foreach (var a in cachedAssets)
                        {
                            var baseLabel = string.IsNullOrWhiteSpace(a.PartTitle) ? a.Title : a.PartTitle;
                            var ext = a.ItemExtension();
                            var isCur = a.Id == item.Id || (item.ExternalAttachment != null && a.ExternalAttachment == item.ExternalAttachment);
                            var text = !baseLabel.Contains(ext, StringComparison.OrdinalIgnoreCase) ? $"{baseLabel} ({ext})" : baseLabel;
                            if (isCur) text += " · 当前";
                            assetBox.Items.Add(text);
                        }
                        var otherIdx = cachedAssets.ToList().FindIndex(a => a.Id != item.Id && (item.ExternalAttachment == null || a.ExternalAttachment != item.ExternalAttachment));
                        assetBox.SelectedIndex = otherIdx >= 0 ? otherIdx : (cachedAssets.Count > 0 ? 0 : -1);
                    }
                    if (cachedAssets.Count > 0) UiMotion.AnimateReveal(assetBox, fromOffsetY: 6, durationMs: 200);
                    else
                    {
                        infoText.Text = "未能获取可用下载项，可点击「在解析页打开」。";
                        UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                    }
                }
                else if (key == "video")
                {
                    if (cachedVariants == null)
                    {
                        SetLoading(true);
                        var loaded = await App.Services.Media.GetVariantsAsync(item, ct);
                        ct.ThrowIfCancellationRequested();
                        cachedVariants = loaded;
                        qualityBox.Items.Clear();
                        foreach (var v in cachedVariants) qualityBox.Items.Add(v.DisplayLabel);
                        var best = cachedVariants.Where(v => v.FormatId != null ? v.Height <= 1080 : v.Quality <= 80).MaxBy(v => v.Quality) ?? cachedVariants.FirstOrDefault();
                        qualityBox.SelectedIndex = best != null ? cachedVariants.ToList().IndexOf(best) : (cachedVariants.Count > 0 ? 0 : -1);
                    }
                    if (cachedVariants.Count > 0) UiMotion.AnimateReveal(qualityBox, fromOffsetY: 6, durationMs: 200);
                    else
                    {
                        infoText.Text = "没有可用视频画质，可切换到音频。";
                        UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                    }
                }
                else if (key is "audio" or "mp3")
                {
                    if (cachedTracks == null)
                    {
                        SetLoading(true);
                        IReadOnlyList<AudioTrack> loaded;
                        if (item.Netease != null)
                        {
                            cachedNeteaseVariants = NeteaseQuality.Variants(item);
                            loaded = cachedNeteaseVariants.Select(v => NeteaseQuality.TrackFor(item, v.Quality)).ToArray();
                        }
                        else
                        {
                            loaded = await App.Services.Media.AudioAsync(item, ct);
                        }
                        ct.ThrowIfCancellationRequested();
                        cachedTracks = loaded;
                        trackBox.Items.Clear();
                        if (item.Netease != null && cachedNeteaseVariants != null)
                        {
                            trackBox.Header = "选择音质";
                            foreach (var v in cachedNeteaseVariants) trackBox.Items.Add(v.DisplayLabel);
                            var preferred = task.Quality > 0 ? task.Quality : NeteaseQuality.DefaultCode(item);
                            var preferredIndex = cachedNeteaseVariants.ToList().FindIndex(v => v.Quality == preferred);
                            trackBox.SelectedIndex = preferredIndex >= 0 ? preferredIndex : (cachedNeteaseVariants.Count > 0 ? 0 : -1);
                        }
                        else
                        {
                            foreach (var t in cachedTracks) trackBox.Items.Add(t.Label);
                            if (cachedTracks.Count > 0) trackBox.SelectedIndex = 0;
                        }
                    }
                    if (cachedTracks.Count > 1) UiMotion.AnimateReveal(trackBox, fromOffsetY: 6, durationMs: 200);
                    if (cachedTracks.Count == 0)
                    {
                        infoText.Text = "当前没有可用音轨。";
                        UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                    }
                }
                UpdateSummary();
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
            catch (Exception ex)
            {
                if (ct.IsCancellationRequested) return;
                infoText.Text = ex is BiliException ? ex.Message : key == "video"
                    ? "无法获取画质，可点击「在解析页打开」。" : "无法获取音轨，可点击「在解析页打开」。";
                UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                dialog.IsPrimaryButtonEnabled = false;
            }
            finally
            {
                if (modeRequest == request)
                {
                    modeRequest = null;
                    SetLoading(false);
                }
            }
        }

        for (var i = 0; i < modeButtons.Count; i++)
        {
            var idx = i;
            modeButtons[i].Click += async (_, _) =>
            {
                if (selectedModeIdx == idx) return;
                selectedModeIdx = idx;
                UpdateModeSeg(animate: true);
                await RefreshModeAsync();
            };
        }
        foreach (var btn in bitrateButtons)
        {
            btn.Click += (_, _) =>
            {
                if (btn.Tag is int rate && selectedMp3Rate != rate)
                {
                    selectedMp3Rate = rate;
                    UpdateBitrateSeg(animate: true);
                    UpdateSummary();
                }
            };
        }
        assetBox.SelectionChanged += (_, _) => UpdateSummary();
        qualityBox.SelectionChanged += (_, _) => UpdateSummary();
        trackBox.SelectionChanged += (_, _) => UpdateSummary();
        dialog.Opened += async (_, _) =>
        {
            UpdateModeSeg(animate: false);
            UpdateBitrateSeg(animate: false);
            await RefreshModeAsync(initialOpen: true);
        };

        ContentDialogResult result;
        try { result = await DialogCoordinator.ShowAsync(dialog); }
        finally { StopModeRequest(); }

        if (result == ContentDialogResult.Secondary)
        {
            var url = item.ExternalSourceUrl ?? item.CanonicalPageUrl();
            if (string.IsNullOrWhiteSpace(url))
            {
                Show("此记录缺少可解析的原始链接。", InfoBarSeverity.Warning);
                return;
            }
            await App.Main.ReparseAsync(url, CurrentKey() is "audio" or "mp3");
            return;
        }
        if (result != ContentDialogResult.Primary) return;

        try
        {
            var settings = App.Services.Settings;
            var key = CurrentKey();
            var targetItem = item;
            int quality = 0;
            string? formatId = null;
            AudioOutput? audio = null;
            string extension = item.X?.Extension ?? item.ItemExtension();

            if (key == "assets" && cachedAssets is { Count: > 0 } && assetBox.SelectedIndex >= 0 && assetBox.SelectedIndex < cachedAssets.Count)
            {
                targetItem = cachedAssets[assetBox.SelectedIndex];
                quality = 0;
                formatId = null;
                audio = null;
                extension = targetItem.ItemExtension();
            }
            else if (key == "video")
            {
                if (item.X == null) await MediaDownloader.CheckFfmpegAsync(App.Services.ResolveFfmpeg(), default);
                var v = cachedVariants![qualityBox.SelectedIndex];
                quality = v.Quality;
                formatId = v.FormatId;
                extension = item.X?.Extension ?? ".mp4";
            }
            else if (key is "audio" or "mp3")
            {
                audio = new AudioOutput(cachedTracks![trackBox.SelectedIndex], key == "mp3" ? CurrentMp3Rate() : 0);
                if (item.Netease != null && cachedNeteaseVariants != null && trackBox.SelectedIndex >= 0 && trackBox.SelectedIndex < cachedNeteaseVariants.Count)
                {
                    quality = cachedNeteaseVariants[trackBox.SelectedIndex].Quality;
                    if (audio.Mp3Kbps > 0) await AudioExporter.CheckAsync(App.Services.ResolveFfmpeg(), audio, default);
                }
                else
                {
                    await AudioExporter.CheckAsync(App.Services.ResolveFfmpeg(), audio, default);
                }
                formatId = audio.Track.Id;
                extension = audio.Extension;
            }
            else if (key is "mp4" or "gif" && item.X != null)
            {
                var asGif = key == "gif";
                if (asGif) await AudioExporter.CheckGifAsync(App.Services.ResolveFfmpeg(), default);
                targetItem = item with { X = item.X with { ExportGif = asGif } };
                extension = asGif ? ".gif" : ".mp4";
            }
            else
            {
                quality = task.Quality;
                formatId = task.FormatId;
                audio = task.AudioOutput;
                extension = audio?.Extension ?? item.X?.OutputExtension ?? ".mp4";
            }

            var dir = targetItem.X?.DirectoryUnder(settings.DownloadDirectory, settings.XSortByType, audio != null) ?? settings.DownloadDirectory;
            var fileName = FileNaming.Render(targetItem, settings.FileNameTemplate, null, extension, quality, audio);
            var count = await App.Services.Queue.EnqueueAsync([targetItem], quality, dir, new Dictionary<string, string> { [targetItem.Id] = fileName },
                formatId, audio, allowCompletedDuplicate: true,
                fileNameTemplate: targetItem.Netease != null ? settings.FileNameTemplate : null);
            if (count > 0)
            {
                Show("已加入下载队列", InfoBarSeverity.Success);
                App.Main.OnDownloadsQueued(this);
            }
            else Show("相同任务已在队列中。", InfoBarSeverity.Informational);
        }
        catch (Exception ex)
        {
            Show(ex is BiliException ? ex.Message : "无法加入下载队列，请重试。", InfoBarSeverity.Error);
        }
    }

    private async void PostBurnDanmaku_Click(object sender, RoutedEventArgs e)
    {
        var row = (DownloadTaskViewModel)((FrameworkElement)sender).Tag;
        if (XamlRoot is not { } root) return;

        var modeRadios = new RadioButtons
        {
            Header = "保存方式",
            Items = { "创建新视频（另存为 [弹幕].mp4）", "覆盖原视频（不占用双份空间）" },
            SelectedIndex = 0,
        };
        var modeHint = new TextBlock
        {
            Text = "保留原视频，另存为带「[弹幕].mp4」后缀的新文件。",
            Style = (Style)Application.Current.Resources["SaltCaptionStyle"],
            TextWrapping = TextWrapping.Wrap,
        };
        var includeBvidCheck = new CheckBox
        {
            Content = "片头叠加原视频 BV 号弹幕",
            IsChecked = App.Services.Settings.EffectiveDanmakuStyle.ShowSourceBvidIntro,
        };
        var confirmPanel = new StackPanel { Spacing = 10 };
        confirmPanel.Children.Add(new TextBlock
        {
            Text = row.Item.Title,
            TextWrapping = TextWrapping.Wrap,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        });
        confirmPanel.Children.Add(modeRadios);
        confirmPanel.Children.Add(modeHint);
        confirmPanel.Children.Add(includeBvidCheck);

        var confirmDialog = new ContentDialog
        {
            XamlRoot = root,
            Title = "合成弹幕视频",
            Content = confirmPanel,
            PrimaryButtonText = "开始合成",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
        };
        modeRadios.SelectionChanged += (_, _) =>
        {
            var overwrite = modeRadios.SelectedIndex == 1;
            modeHint.Text = overwrite
                ? "将直接替换原视频文件，不占用双份空间（覆盖后不可撤销）。"
                : "保留原视频，另存为带「[弹幕].mp4」后缀的新文件。";
            confirmDialog.PrimaryButtonText = overwrite ? "覆盖并合成" : "开始合成";
        };
        if (await DialogCoordinator.ShowAsync(confirmDialog) != ContentDialogResult.Primary) return;
        var includeBvid = includeBvidCheck.IsChecked == true;
        var overwriteOriginal = modeRadios.SelectedIndex == 1;

        using var cts = new CancellationTokenSource();
        var titleBlock = new TextBlock { Text = row.Item.Title, TextWrapping = TextWrapping.Wrap, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold };
        var trackBg = new Border
        {
            Height = 6,
            CornerRadius = new CornerRadius(3),
            Background = (Microsoft.UI.Xaml.Media.Brush)Application.Current.Resources["SaltAccentSoftBackgroundBrush"],
            HorizontalAlignment = HorizontalAlignment.Stretch,
        };
        var fillBar = new Border
        {
            Height = 6,
            Width = 0,
            CornerRadius = new CornerRadius(3),
            HorizontalAlignment = HorizontalAlignment.Left,
            Background = row.Stage2Foreground,
        };
        var progressTrack = new Grid { Height = 6 };
        progressTrack.Children.Add(trackBg);
        progressTrack.Children.Add(fillBar);

        var statusBlock = new TextBlock { Text = "正在准备合成弹幕视频…", Style = (Style)Application.Current.Resources["SaltCaptionStyle"], TextWrapping = TextWrapping.Wrap };
        var percentBlock = new TextBlock
        {
            Text = "0%",
            Style = (Style)Application.Current.Resources["SaltCaptionStyle"],
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            Foreground = (Microsoft.UI.Xaml.Media.Brush)Application.Current.Resources["SaltAccentSoftForegroundBrush"],
        };
        var statusRow = new Grid { ColumnSpacing = 8 };
        statusRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        statusRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(statusBlock, 0);
        Grid.SetColumn(percentBlock, 1);
        statusRow.Children.Add(statusBlock);
        statusRow.Children.Add(percentBlock);

        var panel = new StackPanel { Spacing = 10 };
        panel.Children.Add(titleBlock);
        panel.Children.Add(progressTrack);
        panel.Children.Add(statusRow);

        var targetFraction = 0.03;
        var displayFraction = 0.0;
        var animTimer = DispatcherQueue.CreateTimer();
        animTimer.Interval = TimeSpan.FromMilliseconds(16);
        animTimer.Tick += (_, _) =>
        {
            var delta = targetFraction - displayFraction;
            displayFraction = Math.Abs(delta) < 0.0015 ? targetFraction : displayFraction + delta * 0.20;
            var trackW = progressTrack.ActualWidth;
            if (trackW > 0)
                fillBar.Width = Math.Clamp(trackW * displayFraction, 0, trackW);
            percentBlock.Text = $"{(int)Math.Clamp(Math.Round(displayFraction * 100.0), 0, 100)}%";
        };
        animTimer.Start();

        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = "合成弹幕视频",
            Content = panel,
            CloseButtonText = "取消合成",
        };
        dialog.CloseButtonClick += (_, _) => cts.Cancel();

        string? savedPath = null;
        Exception? failure = null;
        dialog.Opened += async (_, _) =>
        {
            try
            {
                savedPath = await App.Services.Queue.PostBurnDanmakuAsync(
                    row.Data.Id,
                    (frac, msg) =>
                    {
                        DispatcherQueue.TryEnqueue(() =>
                        {
                            targetFraction = Math.Clamp(frac, 0.0, 1.0);
                            statusBlock.Text = msg;
                        });
                        return Task.CompletedTask;
                    },
                    cts.Token,
                    showBvidIntroOverride: includeBvid,
                    overwriteOriginal: overwriteOriginal);
            }
            catch (OperationCanceledException) { }
            catch (Exception ex) { failure = ex; }
            finally
            {
                DispatcherQueue.TryEnqueue(() =>
                {
                    animTimer.Stop();
                    try { dialog.Hide(); } catch (Exception) { }
                });
            }
        };

        await DialogCoordinator.ShowAsync(dialog);
        animTimer.Stop();
        if (savedPath != null)
        {
            Show(overwriteOriginal ? $"已用带弹幕视频覆盖原文件：{Path.GetFileName(savedPath)}" : $"已合成带弹幕视频：{Path.GetFileName(savedPath)}", InfoBarSeverity.Success);
            Refresh();
            ScheduleFileCheck(soon: true);
        }
        else if (failure != null)
            Show(failure is BiliException ? failure.Message : "合成弹幕视频失败，请重试。", InfoBarSeverity.Error);
        else if (cts.IsCancellationRequested)
            Show("已取消弹幕合成。", InfoBarSeverity.Informational);
    }

    private async void Copy_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var file = await StorageFile.GetFileFromPathAsync(await ExistingPathAsync(sender));
            var data = new DataPackage { RequestedOperation = DataPackageOperation.Copy };
            data.SetStorageItems([file]); Clipboard.SetContent(data); Clipboard.Flush();
            Show("已复制文件。", InfoBarSeverity.Success);
        }
        catch (Exception ex) { Show(ex is BiliException ? ex.Message : "文件无法复制，请检查文件是否被移动或删除。", InfoBarSeverity.Warning); }
    }

    private async void Folder_Click(object sender, RoutedEventArgs e)
    {
        try { var path = await ExistingPathAsync(sender); Process.Start(new ProcessStartInfo(Path.GetDirectoryName(path)!) { UseShellExecute = true }); }
        catch (Exception) { Show("完成下载后才能打开文件夹，请确认文件仍然存在。", InfoBarSeverity.Warning); }
    }

    private async void Open_Click(object sender, RoutedEventArgs e)
    {
        try { Process.Start(new ProcessStartInfo(await ExistingPathAsync(sender)) { UseShellExecute = true }); }
        catch (Exception ex) { Show(ex is BiliException ? ex.Message : "暂时无法打开文件，请检查默认打开方式。", InfoBarSeverity.Warning); }
    }

    private async Task<string> ExistingPathAsync(object sender)
    {
        var row = (DownloadTaskViewModel)((FrameworkElement)sender).Tag;
        var (path, status) = await CheckFileAsync(row);
        if (selectionMode) UpdateBatchChrome();
        if (status == CompletedFileStatus.Missing) throw new BiliException("文件已移动或删除。");
        return path ?? throw new BiliException("找不到可用的本地文件。");
    }

    private async Task<(string? Path, CompletedFileStatus Status)> CheckFileAsync(DownloadTaskViewModel row)
    {
        if (row.Data.State != DownloadState.Completed) return (null, CompletedFileStatus.Unknown);
        var path = row.Data.FilePath;
        var inspection = await Task.Run(() => CompletedFile.InspectTaskFiles(row.Data));
        if (row.Data.State != DownloadState.Completed || row.Data.FilePath != path)
            return (null, CompletedFileStatus.Unknown);
        if (row.Data.FileSizeBytes == null && inspection.Original.SizeBytes is > 0)
            _ = App.Services.Queue.BackfillFileSizesAsync(new Dictionary<Guid, long> { [row.Data.Id] = inspection.Original.SizeBytes.Value });
        if (RecordFileInspection(row.Data.Id, path, inspection.Original.Status, inspection.TotalDisplaySizeBytes) && (FiltersByFile || SortsBySize))
            DispatcherQueue.TryEnqueue(() => { if (IsLoaded) ApplyVisibleRows(); });
        return (path, inspection.Original.Status);
    }

    private void Show(string text, InfoBarSeverity severity) =>
        UiMotion.ShowAnimatedNotice(NoticeHost, Notice, NoticeProgress, text, severity, hasActions: false, noticeCts, c => noticeCts = c);

}
