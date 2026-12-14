using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Foundation;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private const string SmokePostText = "正文可以选择并复制。";

    internal void ShowResultSmokeState()
    {
        SetSearchMode(false);
        SetResultList(false);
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
        activeParsedKey = CanonicalParseKey(source);
        var rows = resolvedItems.Select(item => new ResultRow(item, NameFor(item))).ToArray();
        Results.ItemsSource = rows;
        Results.SelectedItems.Add(rows[0]);
        RevealResultActions($"找到 {rows.Length} 个条目");
        RefreshQuickActions();
    }

    internal async Task<string> VerifyResultSelectionSmokeAsync()
    {
        if (Results.SelectionMode != ListViewSelectionMode.Multiple || Results.SelectedItems.Count != 1)
            throw new InvalidOperationException("Result list did not retain its multiple selection and initial selected item.");

        var input = LinkInput.Text;
        CheckQuickAction("下载选中内容");
        CheckQuickClose(false);
        LinkInput.Text = "";
        CheckQuickAction("粘贴剪贴板链接");
        LinkInput.Text = "https://www.bilibili.com/video/BV1MU411S7iJ";
        CheckQuickAction("解析链接");
        LinkInput.Text = input;

        var first = await CheckCardAsync(0, enabled: true, selected: true, "修改文件名", "动图格式：原始 MP4");
        if (!Descendants(first).OfType<TextBlock>().Any(text => text.Text == SmokePostText && text.IsTextSelectionEnabled))
            throw new InvalidOperationException("Result post text is no longer selectable.");
        await CheckCardAsync(1, enabled: true, selected: false, "修改文件名", "音质：自动最高");
        await CheckCardAsync(2, enabled: false, selected: false, "修改文件名");

        SelectAll_Click(this, null!);
        await Task.Yield();
        if (Results.SelectedItems.Count != 2 || Results.SelectedItems.Contains(Results.Items[2]))
            throw new InvalidOperationException("Select all did not honor the disabled result.");
        await CheckCardAsync(1, enabled: true, selected: true, "修改文件名", "音质：自动最高");
        SelectNone_Click(this, null!);
        await Task.Yield();
        if (Results.SelectedItems.Count != 0 || DismissResultsLabel.Text != "关闭" || Results.Items.Count != 3)
            throw new InvalidOperationException("The first dismissal did not clear only the selection and reveal the close action.");
        await CheckCardAsync(0, enabled: true, selected: false, "修改文件名", "动图格式：原始 MP4");
        Results.SelectedItems.Add(Results.Items[0]);
        var selectedResult = (ResultRow)Results.Items[0];
        var cover = selectedResult.CoverImage;
        RefreshNames();
        if (cover is null || !ReferenceEquals(cover, ((ResultRow)Results.Items[0]).CoverImage))
            throw new InvalidOperationException("Refreshing result filenames replaced an unchanged cover image.");

        var titleTop = HomeTitle.TransformToVisual(this).TransformPoint(new Point()).Y;
        var originalAudioFormat = ExportBox.SelectedIndex;
        names[selectedResult.Id] = "模式切换保留的文件名";
        RefreshNames();
        SetSearchMode(true);
        searchCollections = Enumerable.Range(1, 120).Select(index => new NeteaseSearchCollection(index.ToString(),
            $"歌单 {index}", "本地测试条目", "", $"https://music.163.com/playlist?id={index}", 10)).ToArray();
        RenderSearchCollections();
        if (Results.SelectionMode != ListViewSelectionMode.None || !Results.IsItemClickEnabled)
            throw new InvalidOperationException("Search collections did not switch to the clickable list template.");
        await VerifyVirtualizationAsync();

        SetSearchMode(false);
        if (Results.Items.Count != 3 || Results.SelectedItems.Count != 1 || Results.SelectedItems[0] is not ResultRow restored ||
            restored.Id != selectedResult.Id || ExportBox.SelectedIndex != originalAudioFormat ||
            names.GetValueOrDefault(selectedResult.Id) != "模式切换保留的文件名" || DismissResultsLabel.Text != "取消")
            throw new InvalidOperationException("Returning from search did not restore the parsed link results and controls.");
        if (!ReferenceEquals(cover, restored.CoverImage))
            throw new InvalidOperationException("Returning from search replaced an unchanged cover image.");

        var savedRows = Results.Items.OfType<ResultRow>().ToArray();
        Results.ItemsSource = Enumerable.Range(1, 120).Select(index => new ResultRow(
            selectedResult.Item with { Id = $"fixture:{index}", Title = $"解析结果 {index}" }, $"结果 {index}.mp4")).ToArray();
        await VerifyVirtualizationAsync();
        if (GetHomeScrollViewer() is not { VerticalOffset: > 0 } ||
            Math.Abs(titleTop - HomeTitle.TransformToVisual(this).TransformPoint(new Point()).Y) > 0.5)
            throw new InvalidOperationException("The home title moved with the scrollable content.");
        Results.ItemsSource = savedRows;
        Results.SelectedItems.Add(savedRows[0]);
        SelectNone_Click(this, null!);
        SelectNone_Click(this, null!);
        if (Results.Items.Count != 0 || ResultActions.Visibility != Visibility.Collapsed || EmptyGuide.Visibility != Visibility.Visible ||
            LinkInput.Text != input)
            throw new InvalidOperationException("The second dismissal did not return to the initial guide.");

        VerifyMixedQualitySmoke();
        await VerifyQuickCloseSmokeAsync();
        ShowResultSmokeState();
        await RealizeCardAsync(0);
        await Task.Delay(120);
        await CheckCardAsync(0, enabled: true, selected: true, "修改文件名", "动图格式：原始 MP4");
        await VerifyQuickCloseLayoutAsync();
        return "Result cards passed selection and inset, commands, cover reuse, pinned title, mode restoration, mixed quality limits, download snapshots, dismissal, list virtualization, FAB states and one-step close after enqueue.";

        void CheckQuickAction(string expected)
        {
            RefreshQuickActions();
            if (AutomationProperties.GetName(HomeQuickFab) != expected)
                throw new InvalidOperationException("The floating action did not reflect the current link state.");
        }

        async Task<ListViewItem> RealizeCardAsync(int index)
        {
            Results.UpdateLayout();
            Results.ScrollIntoView(Results.Items[index], ScrollIntoViewAlignment.Leading);
            for (var attempt = 0; attempt < 15; attempt++)
            {
                Results.UpdateLayout();
                if (Results.ContainerFromIndex(index) is ListViewItem { ActualWidth: > 0, ActualHeight: > 0 } item) return item;
                await Task.Delay(20);
            }
            throw new InvalidOperationException($"Result list could not realize row {index}.");
        }

        async Task VerifyVirtualizationAsync()
        {
            var count = Results.Items.Count;
            await RealizeCardAsync(count - 1);
            if (Enumerable.Range(0, count).Count(index => Results.ContainerFromIndex(index) != null) >= count)
                throw new InvalidOperationException("The result list realized the entire source instead of virtualizing it.");
        }

        async Task<Border> CheckCardAsync(int index, bool enabled, bool selected, params string[] labels)
        {
            var item = await RealizeCardAsync(index);
            if (item.IsEnabled != enabled || item.IsSelected != selected)
                throw new InvalidOperationException($"Unexpected result container state for row {index}.");
            var visualTree = Descendants(item).ToArray();
            if (visualTree.Any(element => element.GetType().Name == "ListViewItemPresenter"))
                throw new InvalidOperationException("The native selection presenter reappeared in a result card.");
            var focusRing = visualTree.OfType<Border>().Single(border => border.Name == "ResultFocusRing");
            if (focusRing.BorderThickness.Left != 2 || focusRing.BorderBrush == null)
                throw new InvalidOperationException("Result focus ring is missing or too thin.");
            var card = visualTree.OfType<Border>().Single(border => border.Name == "ResultCard");
            var indicator = visualTree.OfType<Border>().Single(border => border.Name == "SelectionIndicator");
            var glyph = visualTree.OfType<FontIcon>().Single(icon => icon.Name == "SelectionGlyph");
            var content = visualTree.OfType<ContentPresenter>().Single(presenter => presenter.Name == "ResultContentPresenter");
            if (card.CornerRadius.TopLeft != 14 || indicator.CornerRadius.TopLeft != 6 || item.UseSystemFocusVisuals ||
                indicator.ActualWidth < 19 || indicator.ActualHeight < 19 || Left(indicator, card) < 12 ||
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

    private void CheckQuickClose(bool visible)
    {
        if ((HomeCloseResultsFab.Visibility == Visibility.Visible) != visible || HomeCloseResultsFab.IsHitTestVisible != visible ||
            visible && (!HomeCloseResultsFab.IsEnabled || HomeQuickFab.Visibility != Visibility.Visible ||
                        AutomationProperties.GetName(HomeCloseResultsFab) != "关闭解析结果"))
            throw new InvalidOperationException($"Unexpected quick close state (expected visible: {visible}).");
    }

    private async Task VerifyQuickCloseSmokeAsync()
    {
        // Exercise the real enqueue paths with a local document that needs no network or media components.
        var id = Guid.NewGuid().ToString("N");
        const string source = "https://x.com/i/status/123";
        var item = new MediaItem($"x:{id}:doc", "快捷关闭检查", "", "", MediaKind.Video, 0, "", 0, 0, 1, source,
            X: new(id, "fixture", "doc", "markdown", ".md", Markdown: "# 快捷关闭检查"));
        LinkInput.Text = lastInput = source;
        activeParsedKey = CanonicalParseKey(source);
        resolvedItems = [item];
        var row = new ResultRow(item, NameFor(item));
        Results.ItemsSource = new[] { row };
        Results.SelectedItems.Add(row);
        RevealResultActions("找到 1 个条目");
        Results.UpdateLayout();
        GetHomeScrollViewer()?.ChangeView(null, 0, null, disableAnimation: true);
        await Task.Yield();
        CheckQuickClose(false);
        try
        {
            await RunQuickActionAsync(QuickAction.Download);
            CheckQuickClose(true);
            SelectNone_Click(this, null!);
            CheckQuickClose(true);
            Results.SelectedItems.Add(row);
            SetSearchMode(true);
            CheckQuickClose(false);
            SetSearchMode(false);
            CheckQuickClose(true);

            await ParseAsync(false);
            CheckQuickClose(true);
            const string otherSource = "https://x.com/i/status/456";
            var sourceKey = CanonicalParseKey(source);
            var otherKey = CanonicalParseKey(otherSource);
            parseCache[sourceKey] = new ParsedCacheEntry([item], [item.Id], [], new(), new(), DateTime.UtcNow, sessionRevision);
            parseCache[otherKey] = new ParsedCacheEntry([item], [item.Id], [], new(), new(), DateTime.UtcNow, sessionRevision);
            try
            {
                LinkInput.Text = otherSource;
                await ParseAsync(false);
                CheckQuickClose(false);
                LinkInput.Text = source;
                await ParseAsync(false);
                CheckQuickClose(false);
            }
            finally
            {
                parseCache.Remove(sourceKey);
                parseCache.Remove(otherKey);
            }
            await DownloadSelectedAsync(false);
            SuspendHome();
            ResumeEstimation();
            CheckQuickClose(true);
            if (Results.SelectedItems.Count != 1) throw new InvalidOperationException("Quick close needs a selected row.");
            CloseResultsFab_Click(HomeCloseResultsFab, null!);
            CheckQuickClose(false);
            if (resolvedItems.Length != 0 || Results.Items.Count != 0 || EmptyGuide.Visibility != Visibility.Visible ||
                LinkInput.Text != "" || RestoreLinkButton.Visibility != Visibility.Visible ||
                HomeQuickFab.Visibility != Visibility.Visible || AutomationProperties.GetName(HomeQuickFab) != "粘贴剪贴板链接")
                throw new InvalidOperationException("Quick close did not return directly to the paste action and initial guide.");
            RestoreLink_Click(this, null!);
            if (LinkInput.Text != source) throw new InvalidOperationException("Quick close lost the last parsed input.");
        }
        finally
        {
            var queue = App.Services.Queue;
            foreach (var task in queue.Snapshot().Where(task => task.Item.Id == item.Id))
                await queue.RemoveAsync(task.Id, deleteFile: true);
        }
    }

    private async Task VerifyQuickCloseLayoutAsync()
    {
        // Leave the sample cards and both floating actions visible in the layout captures.
        downloadedParsedKey = activeParsedKey;
        RefreshQuickActions();
        var viewer = GetHomeScrollViewer() ?? throw new InvalidOperationException("Missing home scroll viewer.");
        if (viewer.VerticalOffset > ScrollDirectionThreshold)
        {
            CheckQuickClose(false);
            viewer.ChangeView(null, Math.Max(0, viewer.VerticalOffset - 60), null, disableAnimation: true);
            await Task.Delay(120);
        }
        CheckQuickClose(true);
        SetSearchMode(true);
        SetSearchMode(false);
        await Task.Delay(120);
        CheckQuickClose(true);
        var close = HomeCloseResultsFab.TransformToVisual(HomeQuickFab).TransformPoint(new Point(HomeCloseResultsFab.ActualWidth / 2, 0));
        if (Math.Abs(close.X - HomeQuickFab.ActualWidth / 2) > 1 || close.Y + HomeCloseResultsFab.ActualHeight >= 0)
            throw new InvalidOperationException("Quick close was not centered above the main floating action.");
    }

    private void VerifyMixedQualitySmoke()
    {
        var video = new MediaItem("video", "视频", "", "", MediaKind.Video, 1, "", 1, 0, 1, "");
        var song = new MediaItem("song", "歌曲", "", "", MediaKind.Video, 0, "", 0, 0, 1, "", Music: true,
            Netease: new("123", "", "", "", 60000, 999000, 0));
        resolvedItems = [video, song];
        estimates[video.Id] = [new(64, "720p", 720, "H.264"), new(80, "1080p", 1080, "H.264")];
        var rows = resolvedItems.Select(item => new ResultRow(item, NameFor(item))).ToArray();
        Results.ItemsSource = rows;
        RevealResultActions("混合选择");
        Results.SelectedItems.Add(rows[0]);
        if (QualityBox.Visibility != Visibility.Visible || NeteaseQualityBox.Visibility != Visibility.Collapsed)
            throw new InvalidOperationException("Video selection displayed the wrong quality controls.");
        Results.SelectedItems.Add(rows[1]);
        var videoRequest = CaptureDownloadRequest(video);
        var songRequest = CaptureDownloadRequest(song);
        if (videoRequest.VideoLimit?.Quality != 80 || songRequest.Audio?.NeteaseCode != 320 ||
            rows[1].AudioChoice != "音质：极高" || NeteaseQualityBox.Visibility != Visibility.Visible ||
            QualityBox.Visibility != Visibility.Visible || !DownloadButton.IsEnabled)
            throw new InvalidOperationException("Video quality interfered with the NetEase bitrate.");

        NeteaseQualityBox.SelectedIndex = 0;
        QualityBox.SelectedIndex = 0;
        ExportBox.SelectedIndex = 1;
        if (NeteaseCode(song) != 128 || videoRequest.VideoLimit?.Quality != 80 ||
            songRequest.Audio is not { NeteaseCode: 320, Mp3Kbps: 0 })
            throw new InvalidOperationException("Changing quality or format mutated an existing download request.");
        SetSearchMode(true);
        SetSearchMode(false);
        if (NeteaseCode(song) != 128 || QualityBox.SelectedItem is not MediaVariant { Quality: 64 })
            throw new InvalidOperationException("Search mode did not restore both quality limits.");
        Results.SelectedItems.Remove(rows[0]);
        if (QualityBox.Visibility != Visibility.Collapsed || NeteaseQualityBox.Visibility != Visibility.Visible)
            throw new InvalidOperationException("A song-only selection kept video quality visible.");
        // A change while the page is away must be estimated when its cached instance returns.
        SuspendHome();
        DownloadButton.IsEnabled = false;
        NeteaseQualityBox.SelectedIndex = 1;
        ResumeEstimation();
        if (!DownloadButton.IsEnabled || NeteaseCode(song) != 192)
            throw new InvalidOperationException("Returning to the home page did not resume estimation.");

        SelectNone_Click(this, null!);
        var smoke = UiMotion.IsSmokeTest;
        try
        {
            UiMotion.IsSmokeTest = false;
            SelectNone_Click(this, null!);
            SuspendHome();
            ResumeEstimation();
        }
        finally { UiMotion.IsSmokeTest = smoke; }
        if (closingResults || Results.Items.Count != 0 || ResultActions.Visibility != Visibility.Collapsed)
            throw new InvalidOperationException("An interrupted dismissal left the results locked.");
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
