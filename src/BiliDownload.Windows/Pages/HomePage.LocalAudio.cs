using BiliDownload.Core;
using BiliDownload_Windows.Controls;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private Task? activeLocalAudioTool;

    private async void UnlockAudio_Click(object sender, RoutedEventArgs e) =>
        await PickAndProcessLocalAudioAsync(unlock: true);

    private async void ConvertAudio_Click(object sender, RoutedEventArgs e) =>
        await PickAndProcessLocalAudioAsync(unlock: false);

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

    private async void EditAudioTags_Click(object sender, RoutedEventArgs e) => await RunLocalAudioToolAsync(async root =>
    {
        var file = await LocalAudioTagDialog.CreatePicker(LocalAudioToolbox.AudioExtensions).PickSingleFileAsync();
        if (file == null || string.IsNullOrWhiteSpace(file.Path)) return;
        if (await LocalAudioTagDialog.ShowAsync(root, file))
            Show("标签与封面已保存。", InfoBarSeverity.Success);
    });

    private Task RunLocalAudioToolAsync(Func<XamlRoot, Task> action)
    {
        var root = XamlRoot ?? (App.Main.Content as FrameworkElement)?.XamlRoot;
        if (activeLocalAudioTool != null || root == null) return Task.CompletedTask;
        var run = ExecuteLocalAudioToolAsync(root, action);
        activeLocalAudioTool = run;
        return run;
    }

    private async Task ExecuteLocalAudioToolAsync(XamlRoot root, Func<XamlRoot, Task> action)
    {
        UnlockAudioButton.IsEnabled = AudioToolboxButton.IsEnabled = false;
        try { await action(root); }
        catch (Exception ex)
        {
            Show(ex is BiliException ? ex.Message : "无法处理音频，请检查文件或目录权限。", InfoBarSeverity.Error);
        }
        finally
        {
            activeLocalAudioTool = null;
            UnlockAudioButton.IsEnabled = AudioToolboxButton.IsEnabled = true;
        }
    }
}
