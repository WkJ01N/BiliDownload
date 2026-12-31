using BiliDownload.Core;
using BiliDownload_Windows.Controls;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private Task? activeLocalAudioTool;

    private Task PickAndCompressLocalVideosAsync() => RunLocalAudioToolAsync(async root =>
    {
        var completedVideos = App.Services.Queue.Snapshot()
            .Where(t => t.State == DownloadState.Completed &&
                !string.IsNullOrWhiteSpace(t.FilePath) &&
                File.Exists(t.FilePath) &&
                VideoCompressionPolicy.VideoExtensions.Contains(Path.GetExtension(t.FilePath), StringComparer.OrdinalIgnoreCase))
            .OrderByDescending(t => t.CreatedAt)
            .ToArray();

        string[] paths;
        if (completedVideos.Length > 0)
        {
            var sourceDialog = new ContentDialog
            {
                XamlRoot = root,
                Title = "选择要压缩的视频来源",
                Content = $"已完成列表中有 {completedVideos.Length} 个本地视频，也可以直接从电脑文件夹选择。",
                PrimaryButtonText = "从已完成列表选择",
                SecondaryButtonText = "从本地文件选择",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Primary,
            };
            var choice = await Services.DialogCoordinator.ShowAsync(sourceDialog);
            if (choice == ContentDialogResult.None) return;
            if (choice == ContentDialogResult.Primary)
            {
                var items = completedVideos.Select(v => new CompletedVideoPickItem(
                    v.Item.Title,
                    $"{MediaSize.Format(v.FileSizeBytes)} · {Path.GetFileName(v.FilePath)}",
                    v.FilePath!)).ToArray();
                var listView = new ListView
                {
                    SelectionMode = ListViewSelectionMode.Multiple,
                    MaxHeight = 320,
                    ItemsSource = items,
                    DisplayMemberPath = nameof(CompletedVideoPickItem.Display),
                };
                var pickerDialog = new ContentDialog
                {
                    XamlRoot = root,
                    Title = "选择已完成视频（支持多选）",
                    Content = listView,
                    PrimaryButtonText = "下一步",
                    CloseButtonText = "取消",
                    DefaultButton = ContentDialogButton.Primary,
                };
                var picked = await Services.DialogCoordinator.ShowAsync(pickerDialog);
                if (picked != ContentDialogResult.Primary) return;
                paths = listView.SelectedItems
                    .OfType<CompletedVideoPickItem>()
                    .Select(item => item.Path)
                    .ToArray();
            }
            else
            {
                var files = await LocalVideoCompressDialog.CreatePicker().PickMultipleFilesAsync();
                paths = files?.Select(file => file.Path).Where(path => !string.IsNullOrWhiteSpace(path)).ToArray() ?? [];
            }
        }
        else
        {
            var files = await LocalVideoCompressDialog.CreatePicker().PickMultipleFilesAsync();
            paths = files?.Select(file => file.Path).Where(path => !string.IsNullOrWhiteSpace(path)).ToArray() ?? [];
        }

        if (paths.Length > 0)
            await LocalVideoCompressDialog.ShowAsync(root, paths, App.Services.Settings.DownloadDirectory);
    });

    private sealed record CompletedVideoPickItem(string Title, string Sub, string Path)
    {
        public string Display => $"{Title}（{Sub}）";
    }

    internal async Task ProcessDroppedVideosAsync(IReadOnlyList<string> paths)
    {
        if (activeLocalAudioTool is { } running) await running;
        await RunLocalAudioToolAsync(root =>
            LocalVideoCompressDialog.ShowAsync(root, paths, App.Services.Settings.DownloadDirectory));
    }

    private Task PickAndProcessLocalAudioAsync(bool unlock) => RunLocalAudioToolAsync(async root =>
    {
        IEnumerable<string> extensions = unlock ? EncryptedAudio.SelectableExtensions : LocalAudioToolbox.AudioExtensions;
        var files = await LocalAudioTagDialog.CreatePicker(extensions).PickMultipleFilesAsync();
        var paths = files?.Select(file => file.Path).Where(path => !string.IsNullOrWhiteSpace(path)).ToArray() ?? [];
        if (paths.Length > 0)
            await LocalAudioUnlockDialog.ShowAsync(root, paths, App.Services.Settings.DownloadDirectory, unlock);
    });

    internal async Task ProcessDroppedAudioAsync(IReadOnlyList<string> paths, bool unlock)
    {
        if (activeLocalAudioTool is { } running) await running;
        await RunLocalAudioToolAsync(root =>
            LocalAudioUnlockDialog.ShowAsync(root, paths, App.Services.Settings.DownloadDirectory,
                unlock, startImmediately: unlock));
    }

    private Task EditAudioTagsAsync(StorageFile? file) => RunLocalAudioToolAsync(async root =>
    {
        file ??= await LocalAudioTagDialog.CreatePicker(LocalAudioToolbox.AudioExtensions).PickSingleFileAsync();
        if (file == null || string.IsNullOrWhiteSpace(file.Path)) return;
        if (await LocalAudioTagDialog.ShowAsync(root, file))
            Show("标签与封面已保存。", InfoBarSeverity.Success);
    });

    private Task RunLocalAudioToolAsync(Func<XamlRoot, Task> action)
    {
        var root = XamlRoot ?? (App.Main.Content as FrameworkElement)?.XamlRoot;
        if (activeLocalAudioTool != null || root == null) return Task.CompletedTask;
        var run = ExecuteLocalAudioToolAsync(root, action);
        activeLocalAudioTool = run.IsCompleted ? null : run;
        UpdateToolboxControls();
        return run;
    }

    private async Task ExecuteLocalAudioToolAsync(XamlRoot root, Func<XamlRoot, Task> action)
    {
        try { await action(root); }
        catch (Exception ex)
        {
            Show(ex is BiliException ? ex.Message : "无法处理音频，请检查文件或目录权限。", InfoBarSeverity.Error);
        }
        finally
        {
            activeLocalAudioTool = null;
            UpdateToolboxControls();
        }
    }
}
