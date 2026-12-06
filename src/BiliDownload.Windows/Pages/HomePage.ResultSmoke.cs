using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Foundation;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private const string SmokePostText = "正文可以选择并复制。";

    internal void ShowResultSmokeState()
    {
        const string source = "https://x.com/i/status/123";
        const string cover = "ms-appx:///Assets/AppIcon.ico";
        var format = new MediaVariant(720, "720p", 720, "H.264", 2304, "fixture");
        resolvedItems =
        [
            new("x:smoke-gif", "已选动图 · 用长标题验证窄窗口换行", "", cover, MediaKind.Video, 0, "", 0, 0, 1, source,
                X: new("123", "fixture", "gif", "gif", ".mp4", Bytes: 2304, Variants: [format], Text: SmokePostText)),
            new("x:smoke-audio", "可选视频音轨", "", cover, MediaKind.Video, 0, "", 0, 0, 2, source,
                X: new("123", "fixture", "audio", "video", ".mp4", Variants: [format], HasAudio: true)),
            new("x:smoke-disabled", "不可用附件", "", "", MediaKind.Video, 0, "", 0, 0, 3, source,
                X: new("123", "fixture", "disabled", "video", ".mp4")),
        ];
        audioTracks[resolvedItems[1].Id] = [new("fixture", "AAC", 128, "", 2, 1, false, 2048, 2048)];
        ModeBox.SelectedIndex = 2;
        LinkInput.Text = source;
        EmptyGuide.Visibility = Visibility.Collapsed;
        ResultActions.Visibility = ResultTitle.Visibility = Results.Visibility = Visibility.Visible;
        ResultTitle.Text = $"找到 {resolvedItems.Length} 个条目";
        var rows = resolvedItems.Select(item => new ResultRow(item, NameFor(item))).ToArray();
        Results.ItemsSource = rows;
        Results.SelectedItems.Add(rows[0]);
    }

    internal async Task<string> VerifyResultSelectionSmokeAsync()
    {
        if (Results.SelectionMode != ListViewSelectionMode.Multiple || Results.SelectedItems.Count != 1)
            throw new InvalidOperationException("Result list did not retain its multiple selection and initial selected item.");

        var first = CheckCard(0, enabled: true, selected: true, "修改文件名", "动图格式：原始 MP4");
        if (!Descendants(first).OfType<TextBlock>().Any(text => text.Text == SmokePostText && text.IsTextSelectionEnabled))
            throw new InvalidOperationException("Result post text is no longer selectable.");
        CheckCard(1, enabled: true, selected: false, "修改文件名", "音质：自动最高");
        CheckCard(2, enabled: false, selected: false, "修改文件名");

        SelectAll_Click(this, null!);
        await Task.Yield();
        if (Results.SelectedItems.Count != 2 || Results.SelectedItems.Contains(Results.Items[2]))
            throw new InvalidOperationException("Select all did not honor the disabled result.");
        CheckCard(1, enabled: true, selected: true, "修改文件名", "音质：自动最高");
        SelectNone_Click(this, null!);
        await Task.Yield();
        if (Results.SelectedItems.Count != 0) throw new InvalidOperationException("Clear selection did not clear all results.");
        CheckCard(0, enabled: true, selected: false, "修改文件名", "动图格式：原始 MP4");
        Results.SelectedItems.Add(Results.Items[0]);
        var selectedResult = (ResultRow)Results.Items[0];
        var cover = selectedResult.CoverImage;
        RefreshNames();
        if (cover is null || !ReferenceEquals(cover, ((ResultRow)Results.Items[0]).CoverImage))
            throw new InvalidOperationException("Refreshing result filenames replaced an unchanged cover image.");

        var titleTop = HomeTitle.TransformToVisual(this).TransformPoint(new Point()).Y;
        HomeContentScroll.ChangeView(null, HomeContentScroll.ScrollableHeight, null, disableAnimation: true);
        await Task.Yield();
        if (Math.Abs(titleTop - HomeTitle.TransformToVisual(this).TransformPoint(new Point()).Y) > 0.5)
            throw new InvalidOperationException("The home title moved with the scrollable content.");
        return "Result cards passed selection, command layout and labels, selectable post text, cover reuse, and pinned title checks.";

        Border CheckCard(int index, bool enabled, bool selected, params string[] labels)
        {
            if (Results.ContainerFromIndex(index) is not ListViewItem item || item.IsEnabled != enabled || item.IsSelected != selected)
                throw new InvalidOperationException($"Unexpected result container state for row {index}.");
            var visualTree = Descendants(item).ToArray();
            if (visualTree.Any(element => element.GetType().Name == "ListViewItemPresenter"))
                throw new InvalidOperationException("The native selection presenter reappeared in a result card.");
            var card = visualTree.OfType<Border>().Single(border => border.Name == "ResultCard");
            var indicator = visualTree.OfType<Border>().Single(border => border.Name == "SelectionIndicator");
            var glyph = visualTree.OfType<FontIcon>().Single(icon => icon.Name == "SelectionGlyph");
            var content = visualTree.OfType<ContentPresenter>().Single(presenter => presenter.Name == "ResultContentPresenter");
            if (card.CornerRadius.TopLeft != 14 || indicator.ActualWidth < 19 || indicator.ActualHeight < 19 ||
                Left(content, card) - Left(indicator, card) - indicator.ActualWidth < 11 || (glyph.Opacity > .5) != selected ||
                (card.Opacity < .75) == enabled)
                throw new InvalidOperationException($"Incorrect result selection layout for row {index}.");
            var row = (ResultRow)Results.Items[index];
            var buttons = visualTree.OfType<Button>().Where(button => button.Visibility == Visibility.Visible).ToArray();
            if (!labels.Order().SequenceEqual(buttons.Select(button => button.Content as string).Order()) ||
                buttons.Any(button => !Equals(button.Tag, row.Id) || button.IsEnabled != enabled || button.ActualWidth <= 0 ||
                    Left(button, content) < -1 || Left(button, content) + button.ActualWidth > content.ActualWidth + 1.5))
                throw new InvalidOperationException($"Unexpected or clipped result commands for row {index}.");
            foreach (var button in buttons) CheckCommandLabel(button);
            return card;
        }

        static void CheckCommandLabel(Button button)
        {
            var label = (string)button.Content;
            var probe = new TextBlock
            {
                Text = label,
                FontFamily = button.FontFamily,
                FontSize = button.FontSize,
                FontStyle = button.FontStyle,
                FontWeight = button.FontWeight,
                FontStretch = button.FontStretch,
                CharacterSpacing = button.CharacterSpacing,
            };
            probe.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
            var available = button.ActualWidth - button.Padding.Left - button.Padding.Right -
                button.BorderThickness.Left - button.BorderThickness.Right;
            if (Descendants(button).OfType<ContentPresenter>().FirstOrDefault(candidate => Equals(candidate.Content, label)) is { } presenter)
                available = Math.Min(available, presenter.ActualWidth - presenter.Padding.Left - presenter.Padding.Right -
                    presenter.BorderThickness.Left - presenter.BorderThickness.Right);
            if (probe.DesiredSize.Width <= 0 || probe.DesiredSize.Width > available + 1.5)
                throw new InvalidOperationException($"Clipped result command label '{label}' measures {probe.DesiredSize.Width:F1} DIP with {available:F1} DIP available.");
        }

        static double Left(UIElement element, UIElement relativeTo) => element.TransformToVisual(relativeTo).TransformPoint(new Point()).X;
    }

    private static IEnumerable<DependencyObject> Descendants(DependencyObject root)
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            yield return child;
            foreach (var descendant in Descendants(child)) yield return descendant;
        }
    }
}
