using BiliDownload.Core;
using BiliDownload_Windows.Controls;
using BiliDownload_Windows.ViewModels;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage
{
    private readonly record struct CheckedFile(string? Path, CompletedFileStatus Status);

    private readonly Dictionary<Guid, CheckedFile> checkedFiles = new();
    private QueueFilterCriteria criteria = new() { SeparateYouTubeMusic = true };
    private bool filterDialogOpen;

    private QueueFilterCriteria PageCriteria => completed
        ? criteria with { TaskState = QueueTaskStateFilter.All }
        : criteria with { FileState = QueueFileStateFilter.All };

    private bool FiltersByFile => completed && criteria.FileState != QueueFileStateFilter.All;

    private async void QueueFilter_Click(object sender, RoutedEventArgs e)
    {
        if (filterDialogOpen || XamlRoot is not { } root) return;
        filterDialogOpen = true;
        var wasCompletedPage = completed;
        try
        {
            if (await QueueFilterDialog.ShowAsync(root, PageCriteria, wasCompletedPage) is not { } selected ||
                !IsLoaded || completed != wasCompletedPage) return;
            criteria = selected;
            ApplyFilters();
        }
        catch (Exception)
        {
            if (IsLoaded) Show("无法打开筛选，请重试。", InfoBarSeverity.Warning);
        }
        finally { filterDialogOpen = false; }
    }

    private void ApplyFilters()
    {
        searchDelay.Stop();
        criteria = criteria with { Query = TaskSearchBox.Text.Trim() };
        ApplyVisibleRows();
        if (FiltersByFile) ScheduleFileCheck(soon: true);
    }

    private void RefreshFilterChrome()
    {
        var count = (PageCriteria with { Query = null }).ActiveFilterCount;
        var text = count > 0 ? $"· {count}" : "";
        if (QueueFilterCount.Text == text) return;
        QueueFilterCount.Text = text;
        QueueFilterCount.Visibility = count > 0 ? Visibility.Visible : Visibility.Collapsed;
        AutomationProperties.SetName(QueueFilterButton, count > 0 ? $"筛选，已启用 {count} 项" : "筛选");
    }

    private string IndexedSearchText(DownloadTaskData task)
    {
        if (!searchIndex.TryGetValue(task.Id, out var indexed) ||
            indexed.Task.Item != task.Item || indexed.Task.AudioOutput?.Track.Tags != task.AudioOutput?.Track.Tags ||
            indexed.Task.FilePath != task.FilePath || indexed.Task.OutputFileName != task.OutputFileName ||
            indexed.Task.FinalFileName != task.FinalFileName)
        {
            indexed = (task, QueueFilter.SearchText(task));
            searchIndex[task.Id] = indexed;
        }
        return indexed.Text;
    }

    private IReadOnlyList<DownloadTaskData> FilterTasks(QueueFilterCriteria filters) =>
        QueueFilter.Apply(pageTasks, filters, CachedFileStatus, IndexedSearchText);

    private CompletedFileStatus CachedFileStatus(DownloadTaskData task) =>
        string.IsNullOrWhiteSpace(task.FilePath) ? CompletedFileStatus.Missing :
        checkedFiles.TryGetValue(task.Id, out var check) && check.Path == task.FilePath ? check.Status : CompletedFileStatus.Unknown;

    private bool NeedsFileCheck(DownloadTaskData task) => !string.IsNullOrWhiteSpace(task.FilePath) &&
        (!checkedFiles.TryGetValue(task.Id, out var check) || check.Path != task.FilePath);

    private bool AwaitingFileStatus() => FiltersByFile && FilterTasks(PageCriteria with { FileState = QueueFileStateFilter.All }).Any(NeedsFileCheck);

    private void ApplyCachedFileStatus(DownloadTaskViewModel row, DownloadTaskData task)
    {
        if (checkedFiles.TryGetValue(task.Id, out var check) && check.Path == task.FilePath)
            row.UpdateFileStatus(check.Path, check.Status);
    }

    private bool RecordFileStatus(Guid id, string? path, CompletedFileStatus status)
    {
        var check = new CheckedFile(path, status);
        if (checkedFiles.TryGetValue(id, out var previous) && previous == check) return false;
        checkedFiles[id] = check;
        if (knownRows.TryGetValue(id, out var row)) row.UpdateFileStatus(path, status);
        return true;
    }

    private IReadOnlyList<DownloadTaskData> FileCheckTargets()
    {
        // A file filter must also classify rows that are still hidden. Otherwise probe only the viewport.
        if (FiltersByFile) return FilterTasks(PageCriteria with { FileState = QueueFileStateFilter.All });
        if (Tasks.ItemsPanelRoot is not ItemsStackPanel { FirstVisibleIndex: >= 0 } panel) return [];
        var first = panel.FirstVisibleIndex;
        var count = Math.Min(panel.LastVisibleIndex, rows.Count - 1) - first + 1;
        return count > 0 ? rows.Skip(first).Take(count).Select(row => row.Data).ToArray() : [];
    }
}
