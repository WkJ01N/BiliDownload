using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage
{
    private async Task<int> ConfirmClearCompletedAsync()
    {
        var targets = App.Services.Queue.Snapshot().Where(task => task.State == DownloadState.Completed).ToArray();
        if (targets.Length == 0 || !IsLoaded || XamlRoot is not { } root) return 0;

        var warning = new TextBlock
        {
            Text = $"将清空全部 {targets.Length} 条已完成记录，保留本地文件。",
            TextWrapping = TextWrapping.Wrap,
        };
        if (!await ConfirmRemovalStepAsync(root, "清空全部记录？", warning, "继续")) return 0;
        if (!IsLoaded || !await ConfirmCompletedRemovalAgainAsync(root, targets.Length, 0)) return 0;

        return await App.Services.Queue.ClearCompletedAsync(targets);
    }

    private async Task ConfirmRemoveAsync(IReadOnlyList<DownloadTaskData> targets, bool batchSelection = false)
    {
        if (applyingBatch || targets.Count == 0 || !IsLoaded || XamlRoot is not { } root) return;
        applyingBatch = true;
        UpdateBatchActions();
        UpdateBatchChrome();
        try
        {
            var completedOnly = targets.All(task => task.State == DownloadState.Completed);
            var allCompleted = batchSelection && completedOnly && CoversCompletedHistory(targets);
            var approvedPaths = await Task.Run(() => targets.Where(t => t.State == DownloadState.Completed && t.FilePath != null)
                .Select(t => t.FilePath!).Distinct(StringComparer.OrdinalIgnoreCase)
                .Where(path => CompletedFile.Check(path) == CompletedFileStatus.Available).ToHashSet(StringComparer.OrdinalIgnoreCase));
            if (!IsLoaded) return;
            var localFiles = approvedPaths.Count;

            var panel = new StackPanel { Spacing = 10 };
            panel.Children.Add(new TextBlock
            {
                Text = completedOnly ? $"将移除选中的 {targets.Count} 条已完成记录。"
                    : "进行中的下载会停止，并清理该任务的临时缓存。已下载的文件会保留。",
                TextWrapping = TextWrapping.Wrap,
            });
            CheckBox? deleteBox = localFiles == 0 ? null : new CheckBox
            {
                Content = $"同时删除 {localFiles} 个本地文件",
                IsChecked = false,
            };
            if (deleteBox != null) panel.Children.Add(deleteBox);
            if (!await ConfirmRemovalStepAsync(root, $"移除 {targets.Count} 条记录？", panel, allCompleted ? "继续" : "移除")) return;
            if (!IsLoaded) return;

            var deleteFiles = deleteBox?.IsChecked == true;
            if (batchSelection && completedOnly && (allCompleted || CoversCompletedHistory(targets)) &&
                !await ConfirmCompletedRemovalAgainAsync(root, targets.Count, deleteFiles ? localFiles : 0)) return;
            if (!IsLoaded) return;

            if (completedOnly && !deleteFiles)
            {
                var count = await App.Services.Queue.ClearCompletedAsync(targets);
                ShowRemovedRecords(count, targets.Count);
            }
            else
            {
                await RemoveIndividualTargetsAsync(targets, deleteFiles ? approvedPaths : null);
            }
            if (selectionMode && batchSelection) SetSelectionMode(false);
        }
        catch (Exception)
        {
            Show("记录移除失败，请重试。", InfoBarSeverity.Error);
        }
        finally
        {
            applyingBatch = false;
            UpdateBatchActions();
            UpdateBatchChrome();
            Refresh();
        }
    }

    private bool CoversCompletedHistory(IReadOnlyList<DownloadTaskData> targets)
    {
        var ids = App.Services.Queue.Snapshot().Where(task => task.State == DownloadState.Completed).Select(task => task.Id).ToHashSet();
        return ids.Count > 0 && ids.SetEquals(targets.Select(task => task.Id));
    }

    private static Task<bool> ConfirmCompletedRemovalAgainAsync(XamlRoot root, int count, int localFiles)
    {
        var warning = new TextBlock
        {
            Text = localFiles > 0
                ? $"将移除 {count} 条已完成记录，并删除 {localFiles} 个本地文件。此操作无法撤销。"
                : $"将移除 {count} 条已完成记录，本地文件会保留。此操作无法撤销。",
            TextWrapping = TextWrapping.Wrap,
        };
        return ConfirmRemovalStepAsync(root, "再次确认移除", warning, localFiles > 0 ? "删除记录和文件" : "仅移除记录");
    }

    private static async Task<bool> ConfirmRemovalStepAsync(XamlRoot root, string title, UIElement content, string confirmLabel)
    {
        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = title,
            Content = content,
            PrimaryButtonText = confirmLabel,
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Close,
        };
        return await DialogCoordinator.ShowAsync(dialog) == ContentDialogResult.Primary;
    }

    private async Task RemoveIndividualTargetsAsync(IReadOnlyList<DownloadTaskData> targets, IReadOnlySet<string>? approvedPaths)
    {
        var removed = 0;
        var fileFailures = 0;
        var failedAny = false;
        foreach (var target in targets)
        {
            try
            {
                if (target.State == DownloadState.Completed)
                {
                    var deleteFiles = target.FilePath != null && approvedPaths?.Contains(target.FilePath) == true;
                    if (await App.Services.Queue.RemoveCompletedAsync(target, deleteFiles)) removed++;
                }
                else
                {
                    await App.Services.Queue.RemoveAsync(target.Id);
                    removed++;
                }
            }
            catch (BiliException)
            {
                removed++;
                fileFailures++;
            }
            catch (Exception) { failedAny = true; }
        }
        if (failedAny) Show("部分记录移除失败，请重试。", InfoBarSeverity.Error);
        else if (fileFailures > 0) Show($"已移除 {removed} 条记录，有 {fileFailures} 个本地文件无法删除。", InfoBarSeverity.Warning);
        else if (approvedPaths?.Count > 0 && removed == targets.Count) Show($"已删除 {removed} 条记录及所选本地文件。", InfoBarSeverity.Success);
        else ShowRemovedRecords(removed, targets.Count);
    }

    private void ShowRemovedRecords(int count, int requested) => Show(
        count == requested ? $"已移除 {count} 条记录。" : $"已移除 {count} 条记录，其余记录已更新。",
        count == requested ? InfoBarSeverity.Success : InfoBarSeverity.Informational);
}
