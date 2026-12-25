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

        var approvedPaths = await Task.Run(() => targets.Where(t => t.FilePath != null)
            .Select(t => t.FilePath!).Distinct(StringComparer.OrdinalIgnoreCase)
            .Where(path => CompletedFile.Check(path) == CompletedFileStatus.Available)
            .ToHashSet(StringComparer.OrdinalIgnoreCase));
        if (!IsLoaded) return 0;

        var panel = new StackPanel { Spacing = 10 };
        var summary = new TextBlock
        {
            Text = $"将把全部 {targets.Length} 条已完成记录移入回收站，可在设置 → 回收站中随时恢复。",
            TextWrapping = TextWrapping.Wrap,
        };
        panel.Children.Add(summary);

        CheckBox? deleteFilesBox = approvedPaths.Count == 0 ? null : new CheckBox
        {
            Content = $"同时删除全部本地文件（{approvedPaths.Count} 个）",
            IsChecked = false,
        };
        if (deleteFilesBox != null) panel.Children.Add(deleteFilesBox);

        var permanentBox = new CheckBox
        {
            Content = "永久删除，不放进回收站",
            IsChecked = false,
        };
        permanentBox.Checked += (_, _) => summary.Text = $"将永久清空全部 {targets.Length} 条已完成记录，不放入回收站。";
        permanentBox.Unchecked += (_, _) => summary.Text = $"将把全部 {targets.Length} 条已完成记录移入回收站，可在设置 → 回收站中随时恢复。";
        panel.Children.Add(permanentBox);

        if (!await ConfirmRemovalStepAsync(root, "清空全部记录？", panel, "继续")) return 0;
        if (!IsLoaded) return 0;

        var deleteFiles = deleteFilesBox?.IsChecked == true;
        var permanent = permanentBox.IsChecked == true;
        if (!await ConfirmCompletedRemovalAgainAsync(root, targets.Length, deleteFiles ? approvedPaths.Count : 0, permanent)) return 0;

        var result = await App.Services.Queue.ClearCompletedDetailedAsync(targets, deleteFiles: deleteFiles, moveToRecycleBin: !permanent);
        if (selectionMode && result.Removed > 0) SetSelectionMode(false);
        if (result.FileFailures > 0)
            Show($"已处理 {result.Removed} 条记录，有 {result.FileFailures} 个本地文件无法删除。", InfoBarSeverity.Warning);
        return result.Removed;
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
            var summary = new TextBlock
            {
                Text = completedOnly
                    ? $"将把选中的 {targets.Count} 条已完成记录移入回收站，可在设置 → 回收站中随时恢复。"
                    : "进行中的下载会停止，并清理该任务的临时缓存。已下载的文件会保留。",
                TextWrapping = TextWrapping.Wrap,
            };
            panel.Children.Add(summary);

            CheckBox? deleteBox = localFiles == 0 ? null : new CheckBox
            {
                Content = $"同时删除 {localFiles} 个本地文件",
                IsChecked = false,
            };
            if (deleteBox != null) panel.Children.Add(deleteBox);

            CheckBox? permanentBox = !completedOnly ? null : new CheckBox
            {
                Content = "永久删除，不放进回收站",
                IsChecked = false,
            };
            if (permanentBox != null)
            {
                permanentBox.Checked += (_, _) => summary.Text = $"将永久删除选中的 {targets.Count} 条已完成记录，不会放入回收站。";
                permanentBox.Unchecked += (_, _) => summary.Text = $"将把选中的 {targets.Count} 条已完成记录移入回收站，可在设置 → 回收站中随时恢复。";
                panel.Children.Add(permanentBox);
            }

            if (!await ConfirmRemovalStepAsync(root, $"移除 {targets.Count} 条记录？", panel, allCompleted ? "继续" : "移除")) return;
            if (!IsLoaded) return;

            var deleteFiles = deleteBox?.IsChecked == true;
            var permanent = permanentBox?.IsChecked == true;
            if (batchSelection && completedOnly && (allCompleted || CoversCompletedHistory(targets)) &&
                !await ConfirmCompletedRemovalAgainAsync(root, targets.Count, deleteFiles ? localFiles : 0, permanent)) return;
            if (!IsLoaded) return;

            if (completedOnly && !deleteFiles)
            {
                var count = await App.Services.Queue.ClearCompletedAsync(targets, moveToRecycleBin: !permanent);
                ShowRemovedRecords(count, targets.Count, movedToRecycleBin: !permanent);
            }
            else
            {
                await RemoveIndividualTargetsAsync(targets, deleteFiles ? approvedPaths : null, moveToRecycleBin: !permanent);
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

    private static Task<bool> ConfirmCompletedRemovalAgainAsync(XamlRoot root, int count, int localFiles, bool permanent)
    {
        var recordPart = permanent
            ? $"将永久移除 {count} 条已完成记录（不放进回收站）"
            : $"将把 {count} 条已完成记录移入回收站";
        var filePart = localFiles > 0
            ? $"，并永久删除 {localFiles} 个本地文件（无法恢复）。"
            : permanent ? "，本地文件会保留。此操作无法撤销。" : "，本地文件会保留。";
        var warning = new TextBlock
        {
            Text = recordPart + filePart,
            TextWrapping = TextWrapping.Wrap,
        };
        var confirmLabel = localFiles > 0 ? "删除记录和文件" : permanent ? "确认永久删除" : "移入回收站";
        return ConfirmRemovalStepAsync(root, "再次确认", warning, confirmLabel);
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

    private async Task RemoveIndividualTargetsAsync(IReadOnlyList<DownloadTaskData> targets, IReadOnlySet<string>? approvedPaths, bool moveToRecycleBin)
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
                    if (await App.Services.Queue.RemoveCompletedAsync(target, deleteFiles, moveToRecycleBin)) removed++;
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
        else if (approvedPaths?.Count > 0 && removed == targets.Count)
            Show(moveToRecycleBin ? $"已将 {removed} 条记录移入回收站并删除本地文件。" : $"已永久删除 {removed} 条记录及所选本地文件。", InfoBarSeverity.Success);
        else ShowRemovedRecords(removed, targets.Count, movedToRecycleBin: moveToRecycleBin && targets.All(t => t.State == DownloadState.Completed));
    }

    private void ShowRemovedRecords(int count, int requested, bool movedToRecycleBin = false) => Show(
        count == requested
            ? (movedToRecycleBin ? $"已将 {count} 条记录移入回收站。" : $"已移除 {count} 条记录。")
            : $"已移除 {count} 条记录，其余记录已更新。",
        count == requested ? InfoBarSeverity.Success : InfoBarSeverity.Informational);
}
