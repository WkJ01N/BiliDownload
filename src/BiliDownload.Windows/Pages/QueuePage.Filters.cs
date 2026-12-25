using BiliDownload.Core;
using BiliDownload_Windows.Controls;
using BiliDownload_Windows.ViewModels;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage
{
    private readonly record struct CheckedFile(string? Path, CompletedFileStatus Status, long? SizeBytes);

    private readonly Dictionary<Guid, CheckedFile> checkedFiles = new();
    private QueueFilterCriteria criteria = new() { SeparateYouTubeMusic = true };
    private bool filterDialogOpen;

    private QueueFilterCriteria PageCriteria => completed
        ? criteria with { TaskState = QueueTaskStateFilter.All }
        : criteria with { FileState = QueueFileStateFilter.All };

    private bool FiltersByFile => completed && criteria.FileState != QueueFileStateFilter.All;
    private bool SortsBySize => completed && criteria.SortOrder is QueueSortOrder.SizeDesc or QueueSortOrder.SizeAsc;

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
        if (FiltersByFile || SortsBySize) ScheduleFileCheck(soon: true);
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
        QueueFilter.Apply(pageTasks, filters, CachedFileStatus, IndexedSearchText, CachedFileSize);

    private CompletedFileStatus CachedFileStatus(DownloadTaskData task) =>
        string.IsNullOrWhiteSpace(task.FilePath) ? CompletedFileStatus.Missing :
        checkedFiles.TryGetValue(task.Id, out var check) && check.Path == task.FilePath ? check.Status : CompletedFileStatus.Unknown;

    private long? CachedFileSize(DownloadTaskData task) =>
        task.FileSizeBytes is > 0 ? task.FileSizeBytes :
        checkedFiles.TryGetValue(task.Id, out var check) && check.Path == task.FilePath ? check.SizeBytes : null;

    private bool NeedsFileCheck(DownloadTaskData task) => !string.IsNullOrWhiteSpace(task.FilePath) &&
        (!checkedFiles.TryGetValue(task.Id, out var check) || check.Path != task.FilePath);

    private bool AwaitingFileStatus() => FiltersByFile && FilterTasks(PageCriteria with { FileState = QueueFileStateFilter.All }).Any(NeedsFileCheck);

    private void ApplyCachedFileStatus(DownloadTaskViewModel row, DownloadTaskData task)
    {
        if (checkedFiles.TryGetValue(task.Id, out var check) && check.Path == task.FilePath)
            row.UpdateFileInspection(check.Path, check.Status, check.SizeBytes);
    }

    private bool RecordFileInspection(Guid id, string? path, CompletedFileStatus status, long? sizeBytes)
    {
        var effectiveSize = sizeBytes is > 0 ? sizeBytes :
            checkedFiles.TryGetValue(id, out var existing) && existing.Path == path ? existing.SizeBytes : null;
        var check = new CheckedFile(path, status, effectiveSize);
        if (checkedFiles.TryGetValue(id, out var previous) && previous == check) return false;
        checkedFiles[id] = check;
        if (knownRows.TryGetValue(id, out var row)) row.UpdateFileInspection(path, status, effectiveSize);
        return true;
    }

    private IReadOnlyList<DownloadTaskData> FileCheckTargets()
    {
        // A file filter or size sort must also inspect rows outside the current viewport.
        if (FiltersByFile || SortsBySize) return FilterTasks(PageCriteria with { FileState = QueueFileStateFilter.All });
        if (Tasks.ItemsPanelRoot is not ItemsStackPanel { FirstVisibleIndex: >= 0 } panel) return [];
        var first = panel.FirstVisibleIndex;
        var count = Math.Min(panel.LastVisibleIndex, rows.Count - 1) - first + 1;
        return count > 0 ? rows.Skip(first).Take(count).Select(row => row.Data).ToArray() : [];
    }
}
