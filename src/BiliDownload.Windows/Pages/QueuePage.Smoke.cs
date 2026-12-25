using System.Collections.Specialized;
using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Foundation;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage
{
    internal async Task<string> VerifyQueueSmokeAsync()
    {
        if (TaskSearchBox.ActualHeight != QueueFilterButton.ActualHeight || QueueFilterButton.ActualHeight != BatchActionsButton.ActualHeight ||
            !TaskSearchBox.CornerRadius.Equals(QueueFilterButton.CornerRadius) || !QueueFilterButton.CornerRadius.Equals(BatchActionsButton.CornerRadius))
            throw new InvalidOperationException("The queue search controls do not share the same height and radius.");
        var searchBottom = TaskSearchBox.TransformToVisual(this).TransformPoint(new Point(0, TaskSearchBox.ActualHeight)).Y;
        var listTop = Tasks.TransformToVisual(this).TransformPoint(new Point()).Y;
        if (Math.Abs(listTop - searchBottom - 12) > 1.5)
            throw new InvalidOperationException("Hidden toolbar rows still added space above the queue.");

        var originalTasks = pageTasks;
        var originalCriteria = criteria;
        var original = rows.Single();
        var stats = StatsStrip.TransformToVisual(QueueHeader).TransformPoint(default);
        if ((Grid.GetRow(StatsStrip) == 0 && stats.X < PageTitle.ActualWidth + 10) ||
            stats.X + StatsStrip.ActualWidth > QueueHeader.ActualWidth + 1)
            throw new InvalidOperationException("Queue badges overlap the title or extend past the header.");
        var downloading = original.Data.State == DownloadState.Downloading;
        if ((SpeedBadge.Visibility == Visibility.Visible) != downloading || downloading && TotalSpeedText.Text != "4.2 MB/s")
            throw new InvalidOperationException("The speed badge does not reflect the active transfer.");
        if (completed)
        {
            var container = (ListViewItem)Tasks.ContainerFromIndex(0);
            var card = Find<Border>(container, "QueueTaskCard");
            var cover = Find<Border>(card, "QueueTaskCover");
            var indicator = Find<Border>(card, "QueueSelectionIndicator");
            var inset = cover.TransformToVisual(card).TransformPoint(new Point()).X;
            if (indicator.Visibility != Visibility.Collapsed || Math.Abs(inset - card.Padding.Left - card.BorderThickness.Left) > 1.5)
                throw new InvalidOperationException("An unchecked card retained space for the selection indicator.");

            BatchSelect_Click(this, null!);
            original.IsSelected = true;
            Tasks.UpdateLayout();
            if (BatchSelectButton.Visibility != Visibility.Visible || BatchSelectLabel.Text != "取消" || BatchBar.Visibility != Visibility.Visible ||
                PageTitle.Text != "已选 1 项" || BatchCopyLabel.Text != "复制文件" ||
                indicator.Visibility != Visibility.Visible || indicator.CornerRadius.TopLeft != 6 || indicator.ActualWidth < 19 ||
                indicator.TransformToVisual(card).TransformPoint(new Point()).X < 12 || cover.TransformToVisual(card).TransformPoint(new Point()).X - inset < 31 ||
                original.SelectionItemStatus != "已选中")
                throw new InvalidOperationException("The completed queue did not expose its inset selection state and cancel action.");
            original.UpdateFileStatus(original.Data.FilePath, CompletedFileStatus.Missing);
            UpdateBatchChrome();
            if (original.StateLabel != "已删除" || BatchCopyLabel.Text != "下载缺失项")
                throw new InvalidOperationException("Missing completed file did not switch the badge to 已删除 and batch action to 下载缺失项.");
            original.UpdateFileStatus(original.Data.FilePath, CompletedFileStatus.Available);
            UpdateBatchChrome();
            BatchSelect_Click(this, null!);
            if (original.IsSelected || BatchSelectLabel.Text != "批量选择" || BatchBar.Visibility != Visibility.Collapsed || PageTitle.Text != "已完成")
                throw new InvalidOperationException("Cancel did not exit completed selection mode.");
        }

        var actions = new List<NotifyCollectionChangedAction>();
        void Changed(object? sender, NotifyCollectionChangedEventArgs e) => actions.Add(e.Action);
        rows.CollectionChanged += Changed;
        try
        {
            pageTasks = [originalTasks[0]];
            var update = originalTasks[0] with { Message = "更新后的测试状态" };
            UpdateRow(0, update);
            if (original.Data.Message != update.Message ||
                actions.Count != 0 || !ReferenceEquals(rows.Single(), original))
                throw new InvalidOperationException("A task-only update changed the collection or recreated its row.");

            var recent = originalTasks[0] with { Id = Guid.NewGuid(), CreatedAt = DateTimeOffset.UtcNow };
            pageTasks = [originalTasks[0], recent];
            ApplyVisibleRows();
            criteria = criteria with { SortOrder = QueueSortOrder.Oldest };
            ApplyVisibleRows();
            if (!ReferenceEquals(rows[0], original) || QueueFilterCount.Visibility != Visibility.Collapsed ||
                !actions.Contains(NotifyCollectionChangedAction.Move))
                throw new InvalidOperationException("Changing sort did not move existing rows or wrongly lit up the filter badge.");

            criteria = originalCriteria with { MediaType = QueueMediaType.Document };
            ApplyVisibleRows();
            if (rows.Count != 0 || Empty.Visibility != Visibility.Visible || Tasks.IsHitTestVisible)
                throw new InvalidOperationException("Filtering out the last row did not activate the empty state.");

            if (downloading)
            {
                var second = recent with { Progress = 58, Transfer = new(8.2 * 1024 * 1024, null) };
                var paused = second with { Id = Guid.NewGuid(), State = DownloadState.Paused, Progress = 50 };
                var summary = QueueSummary.From([originalTasks[0], second, paused]);
                var advanced = second with { Progress = 88, Transfer = null };
                var tick = summary.WithProgress([originalTasks[0], advanced]);
                var expected = QueueSummary.From([originalTasks[0], advanced, paused]);
                if (tick.Progress != expected.Progress || tick.BytesPerSecond != expected.BytesPerSecond ||
                    !ReferenceEquals(tick.Failed, summary.Failed))
                    throw new InvalidOperationException("A progress tick did not preserve the paused contribution or latest transfer.");
                UpdateSpeed(summary);
                if (summary.Progress != 50 || summary.Running != 2 || TotalSpeedText.Text != "12.4 MB/s" ||
                    SpeedBadge.Visibility != Visibility.Visible)
                    throw new InvalidOperationException("The aggregate speed or progress changed with the queue filter.");
                UpdateSpeed(QueueSummary.From([paused, second with { Transfer = new(0, null) }]));
                if (SpeedBadge.Visibility != Visibility.Collapsed)
                    throw new InvalidOperationException("An idle transfer retained the speed badge.");

                criteria = originalCriteria with { SortOrder = QueueSortOrder.ProgressDesc };
                pageTasks = [second, originalTasks[0]];
                pagePositions[second.Id] = 0;
                pagePositions[original.Data.Id] = 1;
                ApplyVisibleRows();
                var beforeTick = actions.Count;
                ApplyProgress([advanced, originalTasks[0]]);
                if (actions.Count != beforeTick || !ReferenceEquals(rows[1], original) || rows[0].Data.Progress != 88)
                    throw new InvalidOperationException("Progress without a position change disturbed the list.");
                ApplyProgress([advanced, originalTasks[0] with { Progress = 90 }]);
                if (!ReferenceEquals(rows[0], original) || !actions.Skip(beforeTick).SequenceEqual([NotifyCollectionChangedAction.Move]))
                    throw new InvalidOperationException("Crossing another progress value did not move exactly one row.");
            }

            if (completed && ActualWidth > 700)
            {
                criteria = originalCriteria;
                pageTasks = Enumerable.Range(0, 40).Select(index => originalTasks[0] with
                {
                    Id = index == 0 ? original.Data.Id : Guid.NewGuid(),
                    CreatedAt = recent.CreatedAt.AddMinutes(-index),
                }).ToArray();
                ApplyVisibleRows();
                Tasks.UpdateLayout();
                AttachQueueScrollViewer();
                var viewer = queueScrollViewer ?? throw new InvalidOperationException("The queue has no scroll viewer.");
                viewer.ChangeView(null, 600, null, disableAnimation: true);
                await WaitForScrollAsync(() => viewer.VerticalOffset > 280 && QueueScrollTopButton.Visibility == Visibility.Visible);
                ScrollTop_Click(this, null!);
                await WaitForScrollAsync(() => viewer.VerticalOffset <= 1 && QueueScrollTopButton.Visibility == Visibility.Collapsed);
            }
            if (actions.Contains(NotifyCollectionChangedAction.Reset) || !actions.Contains(NotifyCollectionChangedAction.Remove))
                throw new InvalidOperationException("The queue used a reset instead of incremental changes.");
        }
        finally
        {
            rows.CollectionChanged -= Changed;
            criteria = originalCriteria;
            pageTasks = originalTasks;
            pagePositions.Clear();
            for (var i = 0; i < pageTasks.Length; i++) pagePositions[pageTasks[i].Id] = i;
            UpdateSpeed(QueueSummary.From(pageTasks));
            ApplyVisibleRows();
            Tasks.UpdateLayout();
            await Task.Delay(160);
        }
        return "Queue checks passed: header layout, transfer speed, search controls, selection, sort badge, incremental changes, empty state and scroll-to-top.";
    }

    private static async Task WaitForScrollAsync(Func<bool> condition)
    {
        var deadline = Environment.TickCount64 + 1800;
        while (!condition() && Environment.TickCount64 < deadline) await Task.Delay(40);
        if (!condition()) throw new InvalidOperationException("The expected scroll or return-to-top state did not appear.");
    }

    private static T Find<T>(DependencyObject root, string name) where T : FrameworkElement
    {
        return FindDescendant(root) ?? throw new InvalidOperationException($"Missing queue element {name}.");

        T? FindDescendant(DependencyObject node)
        {
            if (node is T element && element.Name == name) return element;
            for (var i = 0; i < VisualTreeHelper.GetChildrenCount(node); i++)
                if (FindDescendant(VisualTreeHelper.GetChild(node, i)) is { } descendant) return descendant;
            return null;
        }
    }
}
