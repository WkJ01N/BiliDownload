using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Foundation;

namespace BiliDownload_Windows.Controls;

public sealed class SaltWrapPanel : Panel
{
    public static readonly DependencyProperty HorizontalSpacingProperty = DependencyProperty.Register(
        nameof(HorizontalSpacing),
        typeof(double),
        typeof(SaltWrapPanel),
        new PropertyMetadata(8.0, OnSpacingChanged));

    public static readonly DependencyProperty VerticalSpacingProperty = DependencyProperty.Register(
        nameof(VerticalSpacing),
        typeof(double),
        typeof(SaltWrapPanel),
        new PropertyMetadata(8.0, OnSpacingChanged));

    public double HorizontalSpacing
    {
        get => (double)GetValue(HorizontalSpacingProperty);
        set => SetValue(HorizontalSpacingProperty, value);
    }

    public double VerticalSpacing
    {
        get => (double)GetValue(VerticalSpacingProperty);
        set => SetValue(VerticalSpacingProperty, value);
    }

    private static void OnSpacingChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is SaltWrapPanel panel) panel.InvalidateMeasure();
    }

    protected override Size MeasureOverride(Size availableSize)
    {
        var maxWidth = double.IsInfinity(availableSize.Width) || availableSize.Width <= 0
            ? double.PositiveInfinity
            : availableSize.Width;
        var hSpace = Math.Max(0, HorizontalSpacing);
        var vSpace = Math.Max(0, VerticalSpacing);

        double lineWidth = 0;
        double lineHeight = 0;
        double totalWidth = 0;
        double totalHeight = 0;
        var hasItemsInLine = false;
        var hasLines = false;

        foreach (var child in Children)
        {
            if (child.Visibility == Visibility.Collapsed)
            {
                child.Measure(new Size(0, 0));
                continue;
            }

            var childConstraint = new Size(maxWidth, double.PositiveInfinity);
            child.Measure(childConstraint);
            var desired = child.DesiredSize;

            var neededWidth = hasItemsInLine ? lineWidth + hSpace + desired.Width : desired.Width;
            if (hasItemsInLine && neededWidth > maxWidth + 0.5)
            {
                totalWidth = Math.Max(totalWidth, lineWidth);
                totalHeight = hasLines ? totalHeight + vSpace + lineHeight : lineHeight;
                hasLines = true;

                lineWidth = desired.Width;
                lineHeight = desired.Height;
                hasItemsInLine = true;
            }
            else
            {
                lineWidth = neededWidth;
                lineHeight = Math.Max(lineHeight, desired.Height);
                hasItemsInLine = true;
            }
        }

        if (hasItemsInLine)
        {
            totalWidth = Math.Max(totalWidth, lineWidth);
            totalHeight = hasLines ? totalHeight + vSpace + lineHeight : lineHeight;
        }

        return new Size(
            double.IsInfinity(availableSize.Width) ? totalWidth : Math.Min(totalWidth, availableSize.Width),
            totalHeight);
    }

    protected override Size ArrangeOverride(Size finalSize)
    {
        var maxWidth = finalSize.Width > 0 ? finalSize.Width : double.PositiveInfinity;
        var hSpace = Math.Max(0, HorizontalSpacing);
        var vSpace = Math.Max(0, VerticalSpacing);

        double x = 0;
        double y = 0;
        double lineHeight = 0;
        var row = new List<(UIElement Element, double Width, double Height)>();

        void FlushRow()
        {
            if (row.Count == 0) return;
            double cursorX = 0;
            foreach (var (element, width, height) in row)
            {
                var offsetY = Math.Max(0, (lineHeight - height) * 0.5);
                element.Arrange(new Rect(cursorX, y + offsetY, width, height));
                cursorX += width + hSpace;
            }
            y += lineHeight + vSpace;
            row.Clear();
            x = 0;
            lineHeight = 0;
        }

        foreach (var child in Children)
        {
            if (child.Visibility == Visibility.Collapsed)
            {
                child.Arrange(new Rect(0, 0, 0, 0));
                continue;
            }

            var desired = child.DesiredSize;
            var width = Math.Min(desired.Width, maxWidth);
            var height = desired.Height;
            var neededX = row.Count > 0 ? x + hSpace + width : width;

            if (row.Count > 0 && neededX > maxWidth + 0.5)
            {
                FlushRow();
            }

            row.Add((child, width, height));
            x = row.Count == 1 ? width : x + hSpace + width;
            lineHeight = Math.Max(lineHeight, height);
        }

        FlushRow();
        return finalSize;
    }
}
