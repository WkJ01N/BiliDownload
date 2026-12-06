using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using System.Diagnostics;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage;
using BiliDownload_Windows.ViewModels;
using System.Collections.ObjectModel;
using System.Collections.Specialized;
using System.ComponentModel;
using BiliDownload_Windows.Services;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml.Controls.Primitives;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage : Page
{
    private bool completed;
    private readonly VisibleRows rows = new();
    private readonly Dictionary<Guid, DownloadTaskViewModel> knownRows = new();
    private readonly Dictionary<Guid, (DownloadTaskData Task, string Text)> searchIndex = new();
    private readonly DispatcherQueueTimer searchDelay;
    private readonly DispatcherQueueTimer fileCheckTimer;
    private DownloadTaskData[] pageTasks = [];
    private QueueFilter filter = new(null, QueuePlatform.All);
    private string query = "";
    private QueuePlatform platform = QueuePlatform.All;
    private bool smoke;
    private bool selectionMode;
    private bool changingSelection;
    private bool applyingBatch;
    private int refreshQueued;
    private CancellationTokenSource? noticeCts;
    private CancellationTokenSource? fileCheckLifetime;
    private bool checkingFiles;
    private bool fileCheckRequested;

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
        ApplyVisibleRows(reset: true);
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
        Tasks.ItemsSource = rows;
        UiMotion.BindNoticeHost(NoticeHost, Notice, NoticeProgress, () => { noticeCts?.Cancel(); noticeCts?.Dispose(); noticeCts = null; });
        Loaded += (_, _) =>
        {
            App.Services.Queue.Changed += Refresh;
            Refresh();
            if (!completed) return;
            fileCheckLifetime = new();
            App.Main.Activated += CompletedWindow_Activated;
            ScheduleFileCheck(soon: true);
        };
        Unloaded += (_, _) =>
        {
            App.Services.Queue.Changed -= Refresh;
            noticeCts?.Cancel();
            searchDelay.Stop();
            App.Main.Activated -= CompletedWindow_Activated;
            fileCheckTimer.Stop();
            fileCheckLifetime?.Cancel();
            fileCheckLifetime?.Dispose();
            fileCheckLifetime = null;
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
        Refresh();
    }

    private void Refresh()
    {
        if (Interlocked.Exchange(ref refreshQueued, 1) != 0) return;
        if (!DispatcherQueue.TryEnqueue(RefreshRows)) Interlocked.Exchange(ref refreshQueued, 0);
    }

    private void RefreshRows()
    {
        Interlocked.Exchange(ref refreshQueued, 0);
        if (smoke) return;
        pageTasks = App.Services.Queue.Snapshot()
            .Where(task => completed == (task.State == DownloadState.Completed)).ToArray();
        var ids = pageTasks.Select(task => task.Id).ToHashSet();
        foreach (var id in knownRows.Keys.Where(id => !ids.Contains(id)).ToArray())
        {
            knownRows[id].SelectionChanged -= Row_SelectionChanged;
            knownRows.Remove(id);
        }
        foreach (var id in searchIndex.Keys.Where(id => !ids.Contains(id)).ToArray()) searchIndex.Remove(id);
        if (pageTasks.Length == 0 && selectionMode) SetSelectionMode(false);
        ApplyVisibleRows(reset: false);
        UpdateBatchActions();
    }

    private void TaskSearch_TextChanged(object sender, TextChangedEventArgs e)
    {
        searchDelay.Stop();
        searchDelay.Start();
    }

    private void CompletedWindow_Activated(object sender, WindowActivatedEventArgs e)
    {
        if (e.WindowActivationState == WindowActivationState.Deactivated)
            fileCheckTimer.Stop();
        else
            ScheduleFileCheck(soon: true);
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
        if (fileCheckLifetime == null || smoke) return;
        var ct = fileCheckLifetime.Token;
        checkingFiles = true;
        try
        {
            // Only probe the viewport. Large, filtered histories stay cheap to open and scroll.
            if (Tasks.ItemsPanelRoot is not ItemsStackPanel panel || panel.FirstVisibleIndex < 0) return;
            var first = panel.FirstVisibleIndex;
            var count = Math.Min(panel.LastVisibleIndex, rows.Count - 1) - first + 1;
            if (count <= 0) return;
            var targets = rows.Skip(first).Take(count).Select(row => (Row: row, Path: row.Data.FilePath)).ToArray();
            var results = await Task.Run(() => targets.Select(target =>
            {
                ct.ThrowIfCancellationRequested();
                return (target.Row, target.Path, Status: CompletedFile.Check(target.Path));
            }).ToArray(), ct);
            ct.ThrowIfCancellationRequested();
            foreach (var result in results) result.Row.UpdateFileStatus(result.Path, result.Status);
            if (selectionMode) UpdateBatchChrome();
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

    private void PlatformChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton { Tag: string value } || !Enum.TryParse<QueuePlatform>(value, out var selected)) return;
        platform = selected;
        UpdatePlatformChips();
        ApplyFilters();
    }

    private void UpdatePlatformChips()
    {
        foreach (var chip in PlatformChips.Children.OfType<ToggleButton>())
            chip.IsChecked = Equals(chip.Tag, platform.ToString());
    }

    private void ApplyFilters()
    {
        searchDelay.Stop();
        query = TaskSearchBox.Text.Trim();
        filter = new QueueFilter(query, platform);
        ApplyVisibleRows(reset: true);
    }

    private bool MatchesFilter(DownloadTaskData task)
    {
        if (query.Length == 0) return filter.Matches(task);
        if (!searchIndex.TryGetValue(task.Id, out var indexed) ||
            indexed.Task.Item != task.Item || indexed.Task.AudioOutput?.Track.Tags != task.AudioOutput?.Track.Tags ||
            indexed.Task.FilePath != task.FilePath || indexed.Task.OutputFileName != task.OutputFileName ||
            indexed.Task.FinalFileName != task.FinalFileName)
        {
            indexed = (task, QueueFilter.SearchText(task));
            searchIndex[task.Id] = indexed;
        }
        return filter.Matches(QueueFilter.PlatformOf(task), indexed.Text);
    }

    private void ApplyVisibleRows(bool reset)
    {
        var visible = pageTasks.Where(MatchesFilter).ToArray();
        var next = new DownloadTaskViewModel[visible.Length];
        for (var index = 0; index < visible.Length; index++)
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
            next[index] = row;
        }

        if (!rows.SequenceEqual(next))
        {
            if (reset || Math.Abs(rows.Count - next.Length) > 32) rows.ReplaceAll(next);
            else ReconcileVisibleRows(next);
        }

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

        var hasFilters = query.Length > 0 || platform != QueuePlatform.All;
        CompletedCountText.Text = completed
            ? (hasFilters ? $"已完成 {visible.Length}/{pageTasks.Length}" : $"已完成 {visible.Length}")
            : (hasFilters ? $"队列 {visible.Length}/{pageTasks.Length}" : $"队列 {visible.Length}");
        if (!completed)
            ActiveCountText.Text = $"进行中 {visible.Count(task => QueueBatch.CanApply(task, QueueBatchAction.PauseAll))}";
        Empty.Visibility = visible.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
        Tasks.Visibility = visible.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        EmptyTitle.Text = hasFilters
            ? (completed ? "没有符合筛选条件的记录" : "没有符合筛选条件的任务")
            : (completed ? "暂无已完成内容" : "暂无下载任务");
        EmptySubtitle.Visibility = hasFilters ? Visibility.Collapsed : Visibility.Visible;
        EmptySubtitle.Text = completed ? "下载完成的内容会显示在这里" : "下载完成后会自动归入「已完成」";
        EmptyAction.Content = hasFilters ? "清除筛选" : "去解析链接";
        UpdateBatchChrome();
    }

    private void ReconcileVisibleRows(IReadOnlyList<DownloadTaskViewModel> next)
    {
        var retained = next.ToHashSet();
        for (var index = rows.Count - 1; index >= 0; index--)
        {
            if (!retained.Contains(rows[index])) rows.RemoveAt(index);
        }
        for (var index = 0; index < next.Count; index++)
        {
            if (index < rows.Count && ReferenceEquals(rows[index], next[index])) continue;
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
        BatchSelectButton.Visibility = completed && rows.Count > 0 && !selectionMode ? Visibility.Visible : Visibility.Collapsed;
        BatchBar.Visibility = completed && selectionMode ? Visibility.Visible : Visibility.Collapsed;
        if (!selectionMode) return;

        var count = rows.Count(r => r.IsSelected);
        SelectedCountText.Text = $"已选 {count} 项";
        SelectAllButton.IsEnabled = count < rows.Count;
        SelectNoneButton.IsEnabled = count > 0;
        BatchCopyButton.IsEnabled = rows.Any(row => row.IsSelected && row.CanUseFile);
        BatchRemoveButton.IsEnabled = count > 0;
    }

    private void BatchSelect_Click(object sender, RoutedEventArgs e)
    {
        if (completed && rows.Count > 0 && !selectionMode) SetSelectionMode(true);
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
        await ConfirmRemoveAsync(targets);
    }

    private void EmptyAction_Click(object sender, RoutedEventArgs e)
    {
        if (query.Length == 0 && platform == QueuePlatform.All)
        {
            App.Main.OpenHome();
            return;
        }
        TaskSearchBox.Text = "";
        platform = QueuePlatform.All;
        UpdatePlatformChips();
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
        try
        {
            if (action == QueueBatchAction.ClearCompleted)
            {
                var dialog = new ContentDialog
                {
                    XamlRoot = XamlRoot,
                    Title = "清空全部记录",
                    Content = new TextBlock { Text = $"将清空全部 {pageTasks.Length} 条已完成记录，已下载的本地文件会保留。", TextWrapping = TextWrapping.Wrap },
                    PrimaryButtonText = "清空记录",
                    CloseButtonText = "取消",
                    DefaultButton = ContentDialogButton.Close
                };
                if (await DialogCoordinator.ShowAsync(dialog) != ContentDialogResult.Primary) return;
            }

            var count = await App.Services.Queue.ApplyBatchAsync(action);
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
                App.Main.OpenQueue();
            else
                Show("记录已更新，或相同任务已在队列中。", InfoBarSeverity.Informational);
        }
        catch (Exception)
        {
            Show("无法加入下载队列，请重试。", InfoBarSeverity.Error);
        }
    }

    private async Task ConfirmRemoveAsync(IReadOnlyList<DownloadTaskData> targets)
    {
        var fileTargets = await Task.Run(() => targets.Count(t =>
            t.State == DownloadState.Completed && CompletedFile.Check(t.FilePath) == CompletedFileStatus.Available));
        var root = XamlRoot;
        if (!IsLoaded || root == null) return;
        var panel = new StackPanel { Spacing = 10 };
        panel.Children.Add(new TextBlock
        {
            Text = targets.All(t => t.State == DownloadState.Completed)
                ? (targets.Count > 1 ? $"将移除选中的 {targets.Count} 条下载记录。" : "将移除此下载记录。")
                : "进行中的下载会停止，并清理该任务的临时缓存。已下载的文件会保留。",
            TextWrapping = TextWrapping.Wrap,
        });
        CheckBox? deleteBox = null;
        if (fileTargets > 0)
        {
            deleteBox = new CheckBox
            {
                Content = fileTargets > 1 ? $"同时删除已下载的本地文件（{fileTargets} 个）" : "同时删除已下载的本地文件",
                IsChecked = false,
            };
            panel.Children.Add(deleteBox);
        }
        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = targets.Count > 1 ? $"移除 {targets.Count} 条记录？" : "移除任务记录？",
            Content = panel,
            PrimaryButtonText = "移除",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Close,
        };
        if (await DialogCoordinator.ShowAsync(dialog) != ContentDialogResult.Primary) return;

        var deleteFiles = deleteBox?.IsChecked == true;
        var fileFailures = 0;
        var failedAny = false;
        foreach (var target in targets)
        {
            try
            {
                await App.Services.Queue.RemoveAsync(target.Id, deleteFiles);
            }
            catch (BiliException)
            {
                fileFailures++;
            }
            catch
            {
                failedAny = true;
            }
        }
        if (selectionMode && targets.Count > 1)
            SetSelectionMode(false);
        if (failedAny) Show("部分记录移除失败，请重试。", InfoBarSeverity.Error);
        else if (fileFailures > 0) Show($"记录已移除，有 {fileFailures} 个本地文件正在使用或无权删除。", InfoBarSeverity.Warning);
        else if (deleteFiles && fileTargets > 0) Show("记录与所选本地文件已删除。", InfoBarSeverity.Success);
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
        var canVideo = item.Netease == null && item.ExternalPlatform != BridgePlatform.SoundCloud && (item.X == null || item.X.Kind == "video");
        var canAudio = item.Netease != null || item.X == null || (item.X.Kind == "video" && item.X.HasAudio);

        var modeItems = new List<(string Key, string Label)>();
        if (isGif)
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

        var panel = new StackPanel { Spacing = 14, MinWidth = 380 };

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
        if (!string.IsNullOrWhiteSpace(item.Cover))
        {
            var normalized = item.Cover.StartsWith("//", StringComparison.Ordinal) ? "https:" + item.Cover : item.Cover;
            if (Uri.TryCreate(normalized, UriKind.Absolute, out var coverUri))
                coverInner.Children.Add(new Image { Source = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage(coverUri), Stretch = Microsoft.UI.Xaml.Media.Stretch.UniformToFill });
        }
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
            : (item.X?.Kind == "gif" ? (item.X.ExportGif ? "动图 GIF" : "原始 MP4") : item.X?.Kind == "image" ? "图片" : item.X?.Kind == "markdown" ? "正文 Markdown" : "视频");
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

        var defaultKey = isGif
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

        var loadingRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Visibility = Visibility.Collapsed };
        var spinner = new ProgressRing { Width = 18, Height = 18, IsActive = false };
        loadingRow.Children.Add(spinner);
        loadingRow.Children.Add(new TextBlock { Text = "正在获取可用画质 / 音轨…", VerticalAlignment = VerticalAlignment.Center });
        panel.Children.Add(loadingRow);

        var qualityBox = new ComboBox { Header = "选择画质", HorizontalAlignment = HorizontalAlignment.Stretch, Visibility = Visibility.Collapsed };
        var trackBox = new ComboBox { Header = "选择音轨", HorizontalAlignment = HorizontalAlignment.Stretch, Visibility = Visibility.Collapsed };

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
        using var cts = new CancellationTokenSource();
        var requestSeq = 0;

        string CurrentKey() => modeItems.Count == 0 ? "direct" : modeItems[Math.Clamp(selectedModeIdx, 0, modeItems.Count - 1)].Key;
        int CurrentMp3Rate() => selectedMp3Rate;

        void UpdateSummary()
        {
            var key = CurrentKey();
            if (key == "video" && cachedVariants is { Count: > 0 } && qualityBox.SelectedIndex >= 0 && qualityBox.SelectedIndex < cachedVariants.Count)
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

        async Task RefreshModeAsync(bool initialOpen = false)
        {
            var seq = ++requestSeq;
            var key = CurrentKey();
            qualityBox.Visibility = Visibility.Collapsed;
            trackBox.Visibility = Visibility.Collapsed;
            UiMotion.SetVisibilityAnimated(bitrateHost, key == "mp3", offsetY: -4, revealMs: 190, hideMs: 120);
            if (key == "mp3") UpdateBitrateSeg(animate: false);
            dialog.IsPrimaryButtonEnabled = false;
            infoText.Text = "";

            if (initialOpen && !UiMotion.IsSmokeTest)
            {
                await Task.Delay(80);
                if (seq != requestSeq || cts.IsCancellationRequested) return;
            }

            if (key == "video")
            {
                if (cachedVariants == null)
                {
                    spinner.IsActive = true;
                    UiMotion.SetVisibilityAnimated(loadingRow, true, offsetY: 4, revealMs: 160);
                    try
                    {
                        var loaded = await App.Services.Media.GetVariantsAsync(item, cts.Token);
                        if (seq != requestSeq) return;
                        cachedVariants = loaded;
                        qualityBox.Items.Clear();
                        foreach (var v in cachedVariants) qualityBox.Items.Add(v.DisplayLabel);
                        var best = cachedVariants.Where(v => v.FormatId != null ? v.Height <= 1080 : v.Quality <= 80).MaxBy(v => v.Quality) ?? cachedVariants.FirstOrDefault();
                        qualityBox.SelectedIndex = best != null ? cachedVariants.ToList().IndexOf(best) : (cachedVariants.Count > 0 ? 0 : -1);
                    }
                    catch (OperationCanceledException) { return; }
                    catch (Exception ex)
                    {
                        if (seq != requestSeq) return;
                        infoText.Text = ex is BiliException ? ex.Message : "无法获取画质，可点击「在解析页打开」。";
                        UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                        return;
                    }
                    finally
                    {
                        if (seq == requestSeq)
                        {
                            spinner.IsActive = false;
                            loadingRow.Visibility = Visibility.Collapsed;
                        }
                    }
                }
                if (seq != requestSeq) return;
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
                    spinner.IsActive = true;
                    UiMotion.SetVisibilityAnimated(loadingRow, true, offsetY: 4, revealMs: 160);
                    try
                    {
                        IReadOnlyList<AudioTrack> loaded;
                        if (item.Netease != null)
                        {
                            cachedNeteaseVariants = NeteaseQuality.Variants(item);
                            loaded = cachedNeteaseVariants.Select(v => NeteaseQuality.TrackFor(item, v.Quality)).ToArray();
                        }
                        else
                        {
                            loaded = await App.Services.Media.AudioAsync(item, cts.Token);
                        }
                        if (seq != requestSeq) return;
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
                    catch (OperationCanceledException) { return; }
                    catch (Exception ex)
                    {
                        if (seq != requestSeq) return;
                        infoText.Text = ex is BiliException ? ex.Message : "无法获取音轨，可点击「在解析页打开」。";
                        UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                        return;
                    }
                    finally
                    {
                        if (seq == requestSeq)
                        {
                            spinner.IsActive = false;
                            loadingRow.Visibility = Visibility.Collapsed;
                        }
                    }
                }
                if (seq != requestSeq) return;
                if (cachedTracks.Count > 1) UiMotion.AnimateReveal(trackBox, fromOffsetY: 6, durationMs: 200);
                if (cachedTracks.Count == 0)
                {
                    infoText.Text = "当前没有可用音轨。";
                    UiMotion.SetVisibilityAnimated(infoText, true, offsetY: 4, revealMs: 170);
                }
            }
            UpdateSummary();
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
        qualityBox.SelectionChanged += (_, _) => UpdateSummary();
        trackBox.SelectionChanged += (_, _) => UpdateSummary();
        dialog.Opened += async (_, _) =>
        {
            UpdateModeSeg(animate: false);
            UpdateBitrateSeg(animate: false);
            await RefreshModeAsync(initialOpen: true);
        };

        var result = await DialogCoordinator.ShowAsync(dialog);
        cts.Cancel();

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
            string extension = item.X?.Extension ?? ".mp4";

            if (key == "video")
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
            await App.Services.Queue.AddAsync([targetItem], quality, dir, new Dictionary<string, string> { [targetItem.Id] = fileName },
                formatId, audio, allowCompletedDuplicate: true,
                fileNameTemplate: targetItem.Netease != null ? settings.FileNameTemplate : null);
            Show("已加入下载队列", InfoBarSeverity.Success);
            if (completed) App.Main.OpenQueue();
        }
        catch (Exception ex)
        {
            Show(ex is BiliException ? ex.Message : "无法加入下载队列，请重试。", InfoBarSeverity.Error);
        }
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

    private static async Task<(string? Path, CompletedFileStatus Status)> CheckFileAsync(DownloadTaskViewModel row)
    {
        if (row.Data.State != DownloadState.Completed) return (null, CompletedFileStatus.Unknown);
        var path = row.Data.FilePath;
        var status = await Task.Run(() => CompletedFile.Check(path));
        if (row.Data.State != DownloadState.Completed || row.Data.FilePath != path)
            return (null, CompletedFileStatus.Unknown);
        row.UpdateFileStatus(path, status);
        return (path, status);
    }

    private void Show(string text, InfoBarSeverity severity) =>
        UiMotion.ShowAnimatedNotice(NoticeHost, Notice, NoticeProgress, text, severity, hasActions: false, noticeCts, c => noticeCts = c);

    private sealed class VisibleRows : ObservableCollection<DownloadTaskViewModel>
    {
        public void ReplaceAll(IReadOnlyList<DownloadTaskViewModel> next)
        {
            Items.Clear();
            foreach (var row in next) Items.Add(row);
            OnPropertyChanged(new PropertyChangedEventArgs(nameof(Count)));
            OnPropertyChanged(new PropertyChangedEventArgs("Item[]"));
            OnCollectionChanged(new NotifyCollectionChangedEventArgs(NotifyCollectionChangedAction.Reset));
        }
    }
}
