using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage
{
    private const double QueueScrollTopThreshold = 200;
    private ScrollViewer? queueScrollViewer;
    private bool queueScrubbing;

    private void AttachQueueScrollViewer()
    {
        Tasks.ApplyTemplate();
        var viewer = FindQueueScrollViewer(Tasks);
        if (viewer == null || ReferenceEquals(viewer, queueScrollViewer)) return;
        DetachQueueScrollViewer();
        queueScrollViewer = viewer;
        viewer.ViewChanged += QueueScroll_ViewChanged;
        UpdateQueueScrollTop();
    }

    private void DetachQueueScrollViewer()
    {
        if (queueScrollViewer == null) return;
        queueScrollViewer.ViewChanged -= QueueScroll_ViewChanged;
        queueScrollViewer = null;
    }

    private static ScrollViewer? FindQueueScrollViewer(DependencyObject root)
    {
        for (var index = 0; index < VisualTreeHelper.GetChildrenCount(root); index++)
        {
            var child = VisualTreeHelper.GetChild(root, index);
            if (child is ScrollViewer viewer) return viewer;
            if (FindQueueScrollViewer(child) is { } nested) return nested;
        }
        return null;
    }

    private void QueueScroll_ViewChanged(object? sender, ScrollViewerViewChangedEventArgs e)
    {
        QueueScrollTopButton?.NotifyListScroll();
        UpdateQueueScrollTop();
    }

    private void UpdateQueueScrollTop()
    {
        var offset = queueScrollViewer?.VerticalOffset ?? 0;
        var scrollable = queueScrollViewer?.ScrollableHeight ?? 0;
        var visible = rows.Count > 0 && (offset > QueueScrollTopThreshold || queueScrubbing);
        QueueScrollTopButton.ScrubberStyle = App.Services.Settings.QuickScrubberStyle;
        QueueScrollTopButton.KeepOpen = App.Services.Settings.QuickScrubberKeepOpen;
        QueueScrollTopButton.EnableQuickScrub = rows.Count >= 4;
        QueueScrollTopButton.Progress = ScrollScrubberMath.ComputeProgress(offset, scrollable);
        UiMotion.SetFloatingButtonScrollVisibility(QueueScrollTopButton, visible);
        QueueScrollTopButton.IsHitTestVisible = visible;
    }

    private ScrollScrubIndicator? QueueScrollIndicator(double progress)
    {
        if (rows.Count == 0) return null;
        var idx = ScrollScrubberMath.ProgressToIndex(progress, rows.Count);
        var target = rows[idx];
        var primary = criteria.SortOrder switch
        {
            QueueSortOrder.TitleAsc => ScrollScrubberMath.FormatTitleInitial(target.Item.Title),
            QueueSortOrder.SizeDesc or QueueSortOrder.SizeAsc => ScrollScrubberMath.FormatSizeBubble(target.EffectiveFileSizeBytes),
            QueueSortOrder.ProgressDesc => $"{(int)Math.Clamp(target.Progress, 0, 100)}%",
            _ => ScrollScrubberMath.FormatTimeBubble(target.Data.CreatedAt),
        };
        return new ScrollScrubIndicator(primary, $"{idx + 1} / {rows.Count}");
    }

    private IReadOnlyList<DialLandmark> QueueScrollLandmarks() =>
        ScrollScrubberMath.SampleDialLandmarks(rows.Count, idx =>
        {
            var target = rows[idx];
            var label = criteria.SortOrder switch
            {
                QueueSortOrder.TitleAsc => ScrollScrubberMath.FormatTitleInitial(target.Item.Title),
                QueueSortOrder.SizeDesc or QueueSortOrder.SizeAsc => ScrollScrubberMath.FormatSizeBubble(target.EffectiveFileSizeBytes),
                QueueSortOrder.ProgressDesc => $"{(int)Math.Clamp(target.Progress, 0, 100)}%",
                _ => ScrollScrubberMath.FormatTimeShort(target.Data.CreatedAt),
            };
            return (label, $"#{idx + 1}");
        });

    private void ScrollTop_Click(object? sender, RoutedEventArgs? e) => ScrollTop_Requested(sender, EventArgs.Empty);

    private void ScrollTop_Requested(object? sender, EventArgs e) => queueScrollViewer?.ChangeView(null, 0, null);

    private void QueueScroll_ScrubProgressChanged(object? sender, double progress)
    {
        if (queueScrollViewer is not { ScrollableHeight: > 0 } viewer) return;
        viewer.ChangeView(null, Math.Clamp(progress, 0.0, 1.0) * viewer.ScrollableHeight, null, disableAnimation: true);
    }

    private void QueueScroll_ScrubbingChanged(object? sender, bool active)
    {
        queueScrubbing = active;
        if (!active && completed) ScheduleFileCheck(soon: true);
    }
}
