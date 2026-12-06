using System.Collections.Specialized;
using BiliDownload.Core;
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
                indicator.Visibility != Visibility.Visible || indicator.CornerRadius.TopLeft != 6 || indicator.ActualWidth < 19 ||
                indicator.TransformToVisual(card).TransformPoint(new Point()).X < 12 || cover.TransformToVisual(card).TransformPoint(new Point()).X - inset < 31 ||
                original.SelectionItemStatus != "已选中")
                throw new InvalidOperationException("The completed queue did not expose its inset selection state and cancel action.");
            BatchSelect_Click(this, null!);
            if (original.IsSelected || BatchSelectLabel.Text != "批量选择" || BatchBar.Visibility != Visibility.Collapsed)
                throw new InvalidOperationException("Cancel did not exit completed selection mode.");
        }

        var actions = new List<NotifyCollectionChangedAction>();
        void Changed(object? sender, NotifyCollectionChangedEventArgs e) => actions.Add(e.Action);
        rows.CollectionChanged += Changed;
        try
        {
            pageTasks = [originalTasks[0] with { Message = "更新后的测试状态" }];
            ApplyVisibleRows();
            if (actions.Count != 0 || !ReferenceEquals(rows.Single(), original))
                throw new InvalidOperationException("A task-only update changed the collection or recreated its row.");

            var recent = originalTasks[0] with { Id = Guid.NewGuid(), CreatedAt = DateTimeOffset.UtcNow };
            pageTasks = [originalTasks[0], recent];
            ApplyVisibleRows();
            criteria = criteria with { SortOrder = QueueSortOrder.Oldest };
            ApplyVisibleRows();
            if (!ReferenceEquals(rows[0], original) || QueueFilterCount.Visibility != Visibility.Visible ||
                !actions.Contains(NotifyCollectionChangedAction.Move) || QueueFilterCount.Text != "· 1")
                throw new InvalidOperationException("Changing sort did not move existing rows or update the filter badge.");

            criteria = originalCriteria with { MediaType = QueueMediaType.Document };
            ApplyVisibleRows();
            if (rows.Count != 0 || Empty.Visibility != Visibility.Visible || Tasks.IsHitTestVisible)
                throw new InvalidOperationException("Filtering out the last row did not activate the empty state.");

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
            ApplyVisibleRows();
            Tasks.UpdateLayout();
            await Task.Delay(160);
        }
        return "Queue checks passed: search controls, cancel and selection inset, sort badge, incremental changes, empty state, and scroll-to-top (wide completed cases).";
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
