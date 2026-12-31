using BiliDownload_Windows.Controls;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private bool toolboxActive;

    private bool CanImportLinkFiles() => !readingLinkFile && !preparingDownloads && parsing is null;

    private async void Toolbox_Click(object sender, RoutedEventArgs e) => await OpenToolboxAsync();

    internal Task ProcessDroppedFilesAsync(DroppedFiles files)
    {
        if (files.NeedsChoice) return OpenToolboxAsync(files);
        if (files.Links.Count > 0) return ImportLinkFilesAsync(files.Links);
        if (files.Videos.Count > 0) return ProcessDroppedVideosAsync(files.Videos);
        if (files.Encrypted.Count > 0) return ProcessDroppedAudioAsync(files.Encrypted, unlock: true);
        return ProcessDroppedAudioAsync(files.Audio, unlock: false);
    }

    private async Task OpenToolboxAsync(DroppedFiles? initial = null)
    {
        var root = XamlRoot ?? (App.Main.Content as FrameworkElement)?.XamlRoot;
        if (toolboxActive || readingLinkFile || activeLocalAudioTool != null || root == null) return;
        toolboxActive = true;
        UpdateToolboxControls();
        try
        {
            var selection = await ToolboxDialog.ShowAsync(root, CanImportLinkFiles, initial);
            if (selection == null || !IsLoaded || App.Main.IsExiting) return;
            var paths = selection.Paths;
            switch (selection.Action)
            {
                case ToolboxAction.ImportLinks:
                    await ImportLinkFilesAsync(paths);
                    break;
                case ToolboxAction.CompressVideo:
                    if (paths.Count == 0) await PickAndCompressLocalVideosAsync();
                    else await ProcessDroppedVideosAsync(paths);
                    break;
                case ToolboxAction.UnlockAudio:
                case ToolboxAction.ConvertAudio:
                    var unlock = selection.Action == ToolboxAction.UnlockAudio;
                    if (paths.Count == 0) await PickAndProcessLocalAudioAsync(unlock);
                    else await ProcessDroppedAudioAsync(paths, unlock);
                    break;
                case ToolboxAction.EditTags:
                    await EditAudioTagsAsync(paths.Count == 1 ? await StorageFile.GetFileFromPathAsync(paths[0]) : null);
                    break;
            }
        }
        catch (Exception)
        {
            if (IsLoaded && !App.Main.IsExiting) Show("无法打开工具箱，请重试。", InfoBarSeverity.Error);
        }
        finally
        {
            toolboxActive = false;
            UpdateToolboxControls();
        }
    }

    private void UpdateToolboxControls()
    {
        if (ToolboxButton != null) ToolboxButton.IsEnabled = !toolboxActive && !readingLinkFile && activeLocalAudioTool == null;
    }
}
