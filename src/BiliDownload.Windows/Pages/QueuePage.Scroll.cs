using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage
{
    private const double QueueScrollTopThreshold = 280;
    private ScrollViewer? queueScrollViewer;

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

    private void QueueScroll_ViewChanged(object? sender, ScrollViewerViewChangedEventArgs e) => UpdateQueueScrollTop();

    private void UpdateQueueScrollTop()
    {
        var visible = rows.Count > 0 && queueScrollViewer?.VerticalOffset > QueueScrollTopThreshold;
        UiMotion.SetFloatingButtonScrollVisibility(QueueScrollTopButton, visible);
        QueueScrollTopButton.IsHitTestVisible = visible;
    }

    private void ScrollTop_Click(object sender, RoutedEventArgs e) => queueScrollViewer?.ChangeView(null, 0, null);
}
