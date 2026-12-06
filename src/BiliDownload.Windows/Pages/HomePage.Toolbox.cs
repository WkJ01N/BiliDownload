using BiliDownload_Windows.Controls;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private bool toolboxActive;

    private bool CanImportLinkFiles() => !readingLinkFile && !preparingDownloads && parsing is null;

    private async void Toolbox_Click(object sender, RoutedEventArgs e)
    {
        if (toolboxActive || readingLinkFile || activeLocalAudioTool != null || XamlRoot is not { } root) return;
        toolboxActive = true;
        UpdateToolboxControls();
        try
        {
            var selection = await ToolboxDialog.ShowAsync(root, CanImportLinkFiles);
            if (selection == null || !IsLoaded || App.Main.IsExiting) return;
            var files = selection.Files;
            switch (selection.Action)
            {
                case ToolboxAction.ImportLinks:
                    await ImportLinkFilesAsync(files);
                    break;
                case ToolboxAction.UnlockAudio:
                case ToolboxAction.ConvertAudio:
                    var unlock = selection.Action == ToolboxAction.UnlockAudio;
                    if (files.Count == 0) await PickAndProcessLocalAudioAsync(unlock);
                    else await ProcessDroppedAudioAsync(files.Select(file => file.Path).ToArray(), unlock);
                    break;
                case ToolboxAction.EditTags:
                    await EditAudioTagsAsync(files.Count == 1 ? files[0] : null);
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
