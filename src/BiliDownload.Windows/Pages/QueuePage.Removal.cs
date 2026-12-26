using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows.Pages;

public sealed partial class QueuePage
{
    private static (StackPanel? Picker, Func<DeleteVideoFileScope> GetScope) CreateDeleteScopePicker(
        DeletableVideoFilesSummary summary,
        CheckBox deleteFilesBox,
        Action<DeleteVideoFileScope>? onScopeChanged = null)
    {
        if (!summary.NeedsVariantChoice)
            return (null, () => DeleteVideoFileScope.Both);

        var radios = new RadioButtons
        {
            Header = "检测到同时存在原视频与弹幕版，请选择删除范围",
            Items =
            {
                "全部删除（原视频 + 弹幕版）",
                "仅删原视频（保留弹幕版）",
                "仅删弹幕版（保留原视频）",
            },
            SelectedIndex = 0,
        };
        var container = new StackPanel
        {
            Spacing = 6,
            Margin = new Thickness(24, 0, 0, 0),
            Visibility = Visibility.Collapsed,
        };
        container.Children.Add(radios);
        if (summary.SingleOriginalBytes is > 0 || summary.SingleDanmakuBytes is > 0)
        {
            var parts = new List<string>(2);
            if (summary.SingleOriginalBytes is > 0 and var o) parts.Add($"原视频 {MediaSize.Format(o)}");
            if (summary.SingleDanmakuBytes is > 0 and var d) parts.Add($"弹幕版 {MediaSize.Format(d)}");
            container.Children.Add(new TextBlock
            {
                Text = string.Join("  ", parts),
                Style = (Style)Application.Current.Resources["SaltCaptionStyle"],
                Opacity = 0.78,
            });
        }

        DeleteVideoFileScope CurrentScope() => radios.SelectedIndex switch
        {
            1 => DeleteVideoFileScope.OriginalOnly,
            2 => DeleteVideoFileScope.DanmakuOnly,
            _ => DeleteVideoFileScope.Both,
        };

        void SyncDeleteLabel()
        {
            var scope = CurrentScope();
            var count = summary.CountFor(scope);
            deleteFilesBox.Content = count > 1 ? $"同时删除本地文件（{count} 个）" : "同时删除本地文件";
            onScopeChanged?.Invoke(scope);
        }
        radios.SelectionChanged += (_, _) => SyncDeleteLabel();
        deleteFilesBox.Checked += (_, _) =>
        {
            SyncDeleteLabel();
            UiMotion.SetVisibilityAnimated(container, true, offsetY: -4, revealMs: 180, hideMs: 120);
        };
        deleteFilesBox.Unchecked += (_, _) =>
            UiMotion.SetVisibilityAnimated(container, false, offsetY: -4, revealMs: 180, hideMs: 120);

        return (container, CurrentScope);
    }

    private async Task<int> ConfirmClearCompletedAsync()
    {
        var targets = App.Services.Queue.Snapshot().Where(task => task.State == DownloadState.Completed).ToArray();
        if (targets.Length == 0 || !IsLoaded || XamlRoot is not { } root) return 0;

        var summaryFiles = await Task.Run(() => CompletedFile.SummarizeDeletable(targets));
        if (!IsLoaded) return 0;

        var panel = new StackPanel { Spacing = 10 };
        var summary = new TextBlock
        {
            Text = $"将把全部 {targets.Length} 条已完成记录移入回收站，可在设置 → 回收站中随时恢复。",
            TextWrapping = TextWrapping.Wrap,
        };
        panel.Children.Add(summary);

        CheckBox? deleteFilesBox = !summaryFiles.HasAny ? null : new CheckBox
        {
            Content = $"同时删除全部本地文件（{summaryFiles.CountFor(DeleteVideoFileScope.Both)} 个）",
            IsChecked = false,
        };
        Func<DeleteVideoFileScope> getScope = () => DeleteVideoFileScope.Both;
        if (deleteFilesBox != null)
        {
            panel.Children.Add(deleteFilesBox);
            var (picker, scopeGetter) = CreateDeleteScopePicker(summaryFiles, deleteFilesBox);
            getScope = scopeGetter;
            if (picker != null) panel.Children.Add(picker);
        }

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
        var deleteScope = getScope();
        var permanent = permanentBox.IsChecked == true;
        var fileCount = deleteFiles ? summaryFiles.CountFor(deleteScope) : 0;
        if (!await ConfirmCompletedRemovalAgainAsync(root, targets.Length, fileCount, permanent)) return 0;

        var result = await App.Services.Queue.ClearCompletedDetailedAsync(
            targets,
            deleteFiles: deleteFiles,
            moveToRecycleBin: !permanent,
            deleteScope: deleteScope);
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
            var completedTargets = targets.Where(t => t.State == DownloadState.Completed).ToArray();
            var summaryFiles = await Task.Run(() => CompletedFile.SummarizeDeletable(completedTargets));
            if (!IsLoaded) return;

            var panel = new StackPanel { Spacing = 10 };
            var summary = new TextBlock
            {
                Text = completedOnly
                    ? $"将把选中的 {targets.Count} 条已完成记录移入回收站，可在设置 → 回收站中随时恢复。"
                    : "进行中的下载会停止，并清理该任务的临时缓存。已下载的文件会保留。",
                TextWrapping = TextWrapping.Wrap,
            };
            panel.Children.Add(summary);

            var initialCount = summaryFiles.CountFor(DeleteVideoFileScope.Both);
            CheckBox? deleteBox = !summaryFiles.HasAny ? null : new CheckBox
            {
                Content = initialCount > 1 ? $"同时删除 {initialCount} 个本地文件" : "同时删除本地文件",
                IsChecked = false,
            };
            CheckBox? keepRecordBox = !summaryFiles.HasAny || !completedOnly ? null : new CheckBox
            {
                Content = "仅删本地文件，保留任务记录",
                IsChecked = false,
                Visibility = Visibility.Collapsed,
            };
            CheckBox? permanentBox = !completedOnly ? null : new CheckBox
            {
                Content = "永久删除，不放进回收站",
                IsChecked = false,
            };
            var userToggledKeepRecord = false;
            var syncingKeepRecord = false;
            Func<DeleteVideoFileScope> getScope = () => DeleteVideoFileScope.Both;

            var dialog = new ContentDialog
            {
                XamlRoot = root,
                Title = $"移除 {targets.Count} 条记录？",
                Content = panel,
                PrimaryButtonText = allCompleted ? "继续" : "移除",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Close,
            };

            void SyncDialogTexts()
            {
                var delFiles = deleteBox?.IsChecked == true;
                var keepOnly = delFiles && keepRecordBox?.IsChecked == true;
                var perm = permanentBox?.IsChecked == true;
                var sc = getScope();

                dialog.Title = keepOnly
                    ? (targets.Count > 1 ? $"仅删除 {targets.Count} 项的本地文件？" : "仅删除本地文件？")
                    : $"移除 {targets.Count} 条记录？";

                if (keepOnly)
                {
                    summary.Text = summaryFiles.NeedsVariantChoice && sc == DeleteVideoFileScope.OriginalOnly
                        ? "将仅删除原视频，任务记录会保留并自动指向剩余的弹幕版视频。"
                        : summaryFiles.NeedsVariantChoice && sc == DeleteVideoFileScope.DanmakuOnly
                            ? "将仅删除带弹幕视频，任务记录与原视频都会保留。"
                            : "将仅删除本地文件，任务记录会保留在已完成列表中（可随时重新下载）。";
                }
                else
                {
                    summary.Text = !completedOnly
                        ? "进行中的下载会停止，并清理该任务的临时缓存。已下载的文件会保留。"
                        : perm
                            ? $"将永久删除选中的 {targets.Count} 条已完成记录，不会放入回收站。"
                            : $"将把选中的 {targets.Count} 条已完成记录移入回收站，可在设置 → 回收站中随时恢复。";
                }

                if (keepRecordBox != null)
                {
                    keepRecordBox.Content = summaryFiles.NeedsVariantChoice && sc != DeleteVideoFileScope.Both
                        ? "保留任务记录（仅删除所选文件）"
                        : "仅删本地文件，保留任务记录";
                }
                if (permanentBox != null)
                {
                    UiMotion.SetVisibilityAnimated(permanentBox, !keepOnly, offsetY: -4, revealMs: 160, hideMs: 110);
                }

                var needsSecondStep = allCompleted && (!keepOnly || sc == DeleteVideoFileScope.Both);
                dialog.PrimaryButtonText = needsSecondStep ? "继续" : keepOnly ? "仅删文件" : perm ? "永久删除" : "移除";
            }

            if (deleteBox != null)
            {
                panel.Children.Add(deleteBox);
                var (picker, scopeGetter) = CreateDeleteScopePicker(summaryFiles, deleteBox, nextScope =>
                {
                    if (keepRecordBox != null && !userToggledKeepRecord)
                    {
                        syncingKeepRecord = true;
                        keepRecordBox.IsChecked = nextScope != DeleteVideoFileScope.Both;
                        syncingKeepRecord = false;
                    }
                    SyncDialogTexts();
                });
                getScope = scopeGetter;
                if (picker != null) panel.Children.Add(picker);
                if (keepRecordBox != null)
                {
                    panel.Children.Add(keepRecordBox);
                    keepRecordBox.Checked += (_, _) =>
                    {
                        if (!syncingKeepRecord) userToggledKeepRecord = true;
                        SyncDialogTexts();
                    };
                    keepRecordBox.Unchecked += (_, _) =>
                    {
                        if (!syncingKeepRecord) userToggledKeepRecord = true;
                        SyncDialogTexts();
                    };
                    deleteBox.Checked += (_, _) =>
                    {
                        if (summaryFiles.NeedsVariantChoice && getScope() != DeleteVideoFileScope.Both && !userToggledKeepRecord)
                        {
                            syncingKeepRecord = true;
                            keepRecordBox.IsChecked = true;
                            syncingKeepRecord = false;
                        }
                        UiMotion.SetVisibilityAnimated(keepRecordBox, true, offsetY: -4, revealMs: 170, hideMs: 120);
                        SyncDialogTexts();
                    };
                    deleteBox.Unchecked += (_, _) =>
                    {
                        userToggledKeepRecord = false;
                        syncingKeepRecord = true;
                        keepRecordBox.IsChecked = false;
                        syncingKeepRecord = false;
                        UiMotion.SetVisibilityAnimated(keepRecordBox, false, offsetY: -4, revealMs: 170, hideMs: 120);
                        SyncDialogTexts();
                    };
                }
            }

            if (permanentBox != null)
            {
                permanentBox.Checked += (_, _) => SyncDialogTexts();
                permanentBox.Unchecked += (_, _) => SyncDialogTexts();
                panel.Children.Add(permanentBox);
            }

            if (await DialogCoordinator.ShowAsync(dialog) != ContentDialogResult.Primary) return;
            if (!IsLoaded) return;

            var deleteFiles = deleteBox?.IsChecked == true;
            var deleteScope = getScope();
            var keepRecordOnly = deleteFiles && keepRecordBox?.IsChecked == true;
            var permanent = permanentBox?.IsChecked == true;
            var finalFileCount = deleteFiles ? summaryFiles.CountFor(deleteScope) : 0;
            if (batchSelection && completedOnly && (allCompleted || CoversCompletedHistory(targets)) &&
                (!keepRecordOnly || deleteScope == DeleteVideoFileScope.Both))
            {
                if (keepRecordOnly)
                {
                    var warn = new TextBlock
                    {
                        Text = $"将保留全部 {targets.Count} 条已完成记录，仅永久删除 {finalFileCount} 个本地文件（无法恢复）。",
                        TextWrapping = TextWrapping.Wrap,
                    };
                    if (!await ConfirmRemovalStepAsync(root, "再次确认", warn, "仅删文件")) return;
                }
                else if (!await ConfirmCompletedRemovalAgainAsync(root, targets.Count, finalFileCount, permanent))
                {
                    return;
                }
            }
            if (!IsLoaded) return;

            if (keepRecordOnly)
            {
                var res = await App.Services.Queue.DeleteCompletedFilesOnlyAsync(completedTargets, deleteScope);
                if (res.FileFailures > 0)
                    Show($"已保留记录，删除 {res.Removed} 个文件，有 {res.FileFailures} 个本地文件无法删除。", InfoBarSeverity.Warning);
                else if (res.Removed > 0)
                    Show(summaryFiles.NeedsVariantChoice && deleteScope == DeleteVideoFileScope.OriginalOnly
                        ? "已删除原视频，记录已更新为弹幕版视频。"
                        : summaryFiles.NeedsVariantChoice && deleteScope == DeleteVideoFileScope.DanmakuOnly
                            ? "已删除弹幕版视频，保留原视频与记录。"
                            : $"已删除 {res.Removed} 个本地文件，任务记录已保留。", InfoBarSeverity.Success);
                ScheduleFileCheck(soon: true);
            }
            else if (completedOnly && !deleteFiles)
            {
                var count = await App.Services.Queue.ClearCompletedAsync(targets, moveToRecycleBin: !permanent);
                ShowRemovedRecords(count, targets.Count, movedToRecycleBin: !permanent);
            }
            else
            {
                await RemoveIndividualTargetsAsync(targets, deleteFiles, deleteScope, moveToRecycleBin: !permanent);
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

    private async Task RemoveIndividualTargetsAsync(IReadOnlyList<DownloadTaskData> targets, bool deleteFiles, DeleteVideoFileScope deleteScope, bool moveToRecycleBin)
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
                    if (await App.Services.Queue.RemoveCompletedAsync(target, deleteFiles, moveToRecycleBin, deleteScope)) removed++;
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
        else if (deleteFiles && removed == targets.Count)
            Show(moveToRecycleBin ? $"已将 {removed} 条记录移入回收站并删除所选本地文件。" : $"已永久删除 {removed} 条记录及所选本地文件。", InfoBarSeverity.Success);
        else ShowRemovedRecords(removed, targets.Count, movedToRecycleBin: moveToRecycleBin && targets.All(t => t.State == DownloadState.Completed));
    }

    private void ShowRemovedRecords(int count, int requested, bool movedToRecycleBin = false) => Show(
        count == requested
            ? (movedToRecycleBin ? $"已将 {count} 条记录移入回收站。" : $"已移除 {count} 条记录。")
            : $"已移除 {count} 条记录，其余记录已更新。",
        count == requested ? InfoBarSeverity.Success : InfoBarSeverity.Informational);
}
