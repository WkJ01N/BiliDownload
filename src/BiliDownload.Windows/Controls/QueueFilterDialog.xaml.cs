using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;

namespace BiliDownload_Windows.Controls;

public sealed partial class QueueFilterDialog : UserControl
{
    private sealed record Choice<T>(T Value, string Label) where T : struct, Enum;

    private readonly HashSet<QueuePlatform> platforms = [];
    private bool completed;

    public QueueFilterDialog() => InitializeComponent();

    internal static async Task<QueueFilterCriteria?> ShowAsync(XamlRoot root, QueueFilterCriteria current, bool completed)
    {
        var view = new QueueFilterDialog { completed = completed };
        view.State.Header = completed ? "本地文件状态" : "任务状态";
        view.LoadChoices(current);
        var dialog = new ContentDialog
        {
            Title = "筛选与排序",
            Content = view,
            XamlRoot = root,
            PrimaryButtonText = "应用",
            SecondaryButtonText = "重置筛选",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary
        };
        dialog.SecondaryButtonClick += (_, args) =>
        {
            args.Cancel = true;
            view.LoadChoices(new());
        };
        if (await DialogCoordinator.ShowAsync(dialog) != ContentDialogResult.Primary) return null;
        return new QueueFilterCriteria
        {
            Platforms = new HashSet<QueuePlatform>(view.platforms),
            SeparateYouTubeMusic = true,
            Query = current.Query,
            MediaType = Read<QueueMediaType>(view.Media),
            TaskState = completed ? QueueTaskStateFilter.All : Read<QueueTaskStateFilter>(view.State),
            FileState = completed ? Read<QueueFileStateFilter>(view.State) : QueueFileStateFilter.All,
            SortOrder = Read<QueueSortOrder>(view.Sort)
        };
    }

    internal static async Task<RecycleBinFilterCriteria?> ShowRecycleBinAsync(XamlRoot root, RecycleBinFilterCriteria current)
    {
        var view = new QueueFilterDialog { completed = true };
        view.State.Header = "本地文件状态";
        view.LoadRecycleBinChoices(current);
        var dialog = new ContentDialog
        {
            Title = "筛选与排序",
            Content = view,
            XamlRoot = root,
            PrimaryButtonText = "应用",
            SecondaryButtonText = "重置筛选",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary
        };
        dialog.SecondaryButtonClick += (_, args) =>
        {
            args.Cancel = true;
            view.LoadRecycleBinChoices(new());
        };
        if (await DialogCoordinator.ShowAsync(dialog) != ContentDialogResult.Primary) return null;
        return new RecycleBinFilterCriteria
        {
            Platforms = new HashSet<QueuePlatform>(view.platforms),
            SeparateYouTubeMusic = true,
            Query = current.Query,
            MediaType = Read<QueueMediaType>(view.Media),
            FileState = Read<QueueFileStateFilter>(view.State),
            SortOrder = Read<RecycleBinSortOrder>(view.Sort)
        };
    }

    private void LoadRecycleBinChoices(RecycleBinFilterCriteria current)
    {
        platforms.Clear();
        if (!current.Platforms.Contains(QueuePlatform.All)) platforms.UnionWith(current.Platforms);
        RefreshPlatformChips();

        Load(Media, current.MediaType, new(QueueMediaType.All, "全部"), new(QueueMediaType.Video, "视频"),
            new(QueueMediaType.Audio, "音频"), new(QueueMediaType.Image, "图片"), new(QueueMediaType.Document, "正文"));
        Load(State, current.FileState, new(QueueFileStateFilter.All, "全部"),
            new(QueueFileStateFilter.Available, "文件存在"), new(QueueFileStateFilter.Missing, "文件缺失"));
        Load(Sort, current.SortOrder,
            new(RecycleBinSortOrder.DeletedNewest, "最近删除"),
            new(RecycleBinSortOrder.DeletedOldest, "最早删除"),
            new(RecycleBinSortOrder.SizeDesc, "文件从大到小"),
            new(RecycleBinSortOrder.SizeAsc, "文件从小到大"),
            new(RecycleBinSortOrder.TitleAsc, "标题 A-Z"));
    }

    private static T Read<T>(ComboBox selector) where T : struct, Enum =>
        selector.SelectedItem is ComboBoxItem { Tag: T value } ? value : default;

    private static void Load<T>(ComboBox selector, T current, params Choice<T>[] choices) where T : struct, Enum
    {
        selector.Items.Clear();
        foreach (var choice in choices)
            selector.Items.Add(new ComboBoxItem { Content = choice.Label, Tag = choice.Value });
        selector.SelectedIndex = Math.Max(0, Array.FindIndex(choices, choice => EqualityComparer<T>.Default.Equals(choice.Value, current)));
    }

    private void LoadChoices(QueueFilterCriteria current)
    {
        platforms.Clear();
        if (!current.Platforms.Contains(QueuePlatform.All)) platforms.UnionWith(current.Platforms);
        RefreshPlatformChips();

        Load(Media, current.MediaType, new(QueueMediaType.All, "全部"), new(QueueMediaType.Video, "视频"),
            new(QueueMediaType.Audio, "音频"), new(QueueMediaType.Image, "图片"), new(QueueMediaType.Document, "正文"));
        if (completed)
            Load(State, current.FileState, new(QueueFileStateFilter.All, "全部"),
                new(QueueFileStateFilter.Available, "文件存在"), new(QueueFileStateFilter.Missing, "文件缺失"));
        else
            Load(State, current.TaskState, new(QueueTaskStateFilter.All, "全部"), new(QueueTaskStateFilter.Active, "进行中"),
                new(QueueTaskStateFilter.Paused, "已暂停"), new(QueueTaskStateFilter.Failed, "失败"), new(QueueTaskStateFilter.Canceled, "已取消"));
        if (completed)
            Load(Sort, current.SortOrder,
                new(QueueSortOrder.Newest, "最新优先"),
                new(QueueSortOrder.Oldest, "最早优先"),
                new(QueueSortOrder.SizeDesc, "文件从大到小"),
                new(QueueSortOrder.SizeAsc, "文件从小到大"),
                new(QueueSortOrder.TitleAsc, "标题 A-Z"));
        else
            Load(Sort, current.SortOrder,
                new(QueueSortOrder.Newest, "最新优先"),
                new(QueueSortOrder.Oldest, "最早优先"),
                new(QueueSortOrder.TitleAsc, "标题 A-Z"),
                new(QueueSortOrder.ProgressDesc, "进度优先"));
    }

    private void Platform_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton { Tag: string tag } || !Enum.TryParse<QueuePlatform>(tag, out var platform)) return;
        if (platform == QueuePlatform.All) platforms.Clear();
        else if (!platforms.Add(platform)) platforms.Remove(platform);
        RefreshPlatformChips();
    }

    private void RefreshPlatformChips()
    {
        foreach (var chip in Platforms.Children.OfType<ToggleButton>())
        {
            if (chip.Tag is not string tag || !Enum.TryParse<QueuePlatform>(tag, out var platform)) continue;
            chip.IsChecked = platform == QueuePlatform.All ? platforms.Count == 0 : platforms.Contains(platform);
        }
    }
}
