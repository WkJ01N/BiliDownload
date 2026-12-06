using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage;

namespace BiliDownload_Windows.Controls;

internal enum ToolboxAction { ImportLinks, UnlockAudio, ConvertAudio, EditTags }

internal sealed record ToolboxSelection(ToolboxAction Action, IReadOnlyList<StorageFile> Files);

public sealed partial class ToolboxDialog : UserControl
{
    private enum FileKind { LinkList, EncryptedAudio, Audio, Unsupported }

    private sealed record DroppedFile(StorageFile File, FileKind Kind);

    private const string DefaultDropHint = "将链接文件（.txt）或音频拖到这里";
    private IReadOnlyList<DroppedFile> droppedFiles = [];
    private Func<bool> canImport = () => true;
    private ToolboxSelection? selection;
    private int dropRevision;
    private bool showing;
    private Action? close;

    internal static bool IsOpen { get; private set; }

    public ToolboxDialog() => InitializeComponent();

    internal static async Task<ToolboxSelection?> ShowAsync(XamlRoot root, Func<bool> canImport)
    {
        var view = new ToolboxDialog { canImport = canImport };
        view.RefreshButtons();
        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = "工具箱",
            CloseButtonText = "关闭",
            Content = view
        };
        view.close = dialog.Hide;
        dialog.Opened += (_, _) => IsOpen = view.showing = true;
        try
        {
            await DialogCoordinator.ShowAsync(dialog);
            return view.selection;
        }
        finally
        {
            if (view.showing) IsOpen = view.showing = false;
            view.close = null;
        }
    }

    private static FileKind Classify(StorageFile file)
    {
        if (string.IsNullOrWhiteSpace(file.Path)) return FileKind.Unsupported;
        var extension = Path.GetExtension(file.Path);
        if (extension.Equals(".txt", StringComparison.OrdinalIgnoreCase)) return FileKind.LinkList;
        if (EncryptedAudio.SelectableExtensions.Contains(extension, StringComparer.OrdinalIgnoreCase) || QmcDecoder.IsQmcName(file.Path))
            return FileKind.EncryptedAudio;
        return LocalAudioToolbox.AudioExtensions.Contains(extension, StringComparer.OrdinalIgnoreCase)
            ? FileKind.Audio : FileKind.Unsupported;
    }

    private static bool AcceptsFiles(DragEventArgs args) => args.DataView.Contains(StandardDataFormats.StorageItems) &&
        (args.AllowedOperations & DataPackageOperation.Copy) != 0;

    private void DropZone_DragOver(object sender, DragEventArgs args)
    {
        args.Handled = true;
        var accepted = showing && AcceptsFiles(args);
        args.AcceptedOperation = accepted ? DataPackageOperation.Copy : DataPackageOperation.None;
        SetDropHighlight(accepted);
    }

    private void DropZone_DragLeave(object sender, DragEventArgs args)
    {
        args.Handled = true;
        SetDropHighlight(false);
    }

    private async void DropZone_Drop(object sender, DragEventArgs args)
    {
        args.Handled = true;
        SetDropHighlight(false);
        if (!showing || !AcceptsFiles(args)) return;
        var revision = ++dropRevision;
        IReadOnlyList<DroppedFile> files;
        var skipped = 0;
        var deferral = args.GetDeferral();
        try
        {
            var items = await args.DataView.GetStorageItemsAsync();
            files = items.OfType<StorageFile>().Select(file => new DroppedFile(file, Classify(file)))
                .Where(file => file.Kind != FileKind.Unsupported).ToArray();
            skipped = items.Count - files.Count;
            args.AcceptedOperation = files.Count > 0 ? DataPackageOperation.Copy : DataPackageOperation.None;
        }
        catch (Exception)
        {
            if (showing && dropRevision == revision) ShowDropNotice("无法读取拖入的文件，请重试或通过工具选择文件。");
            return;
        }
        finally { deferral.Complete(); }

        if (!showing || dropRevision != revision || selection != null) return;
        if (files.Count == 0)
        {
            ShowDropNotice("请拖入 .txt 链接文件或受支持的音频文件。");
            return;
        }

        droppedFiles = files;
        SetDropHighlight(false);
        RefreshButtons();
        DropNotice.IsOpen = false;
        if (files.All(file => file.Kind == FileKind.LinkList))
        {
            if (canImport()) Choose(ToolboxAction.ImportLinks);
            else ShowDropNotice("当前解析完成后可导入链接文件。");
        }
        else if (files.All(file => file.Kind == FileKind.EncryptedAudio))
        {
            Choose(ToolboxAction.UnlockAudio);
        }
        if (selection == null && skipped > 0 && !DropNotice.IsOpen)
            ShowDropNotice($"已跳过 {skipped} 个不支持的项目。");
    }

    private void SetDropHighlight(bool dragging)
    {
        VisualStateManager.GoToState(this, dragging || droppedFiles.Count > 0 ? "DropHighlighted" : "DropIdle", false);
        if (dragging) DropHint.Text = "松开以添加文件";
        else if (droppedFiles.Count == 0) DropHint.Text = DefaultDropHint;
        else UpdateSelectionHint();
    }

    private void UpdateSelectionHint()
    {
        if (droppedFiles.All(file => file.Kind == FileKind.Audio))
            DropHint.Text = droppedFiles.Count == 1 ? droppedFiles[0].File.Name : $"已选择 {droppedFiles.Count} 个音频文件，可批量转换格式";
        else if (droppedFiles.All(file => file.Kind == FileKind.LinkList))
            DropHint.Text = $"已选择 {droppedFiles.Count} 个链接文件";
        else
            DropHint.Text = $"已选择 {droppedFiles.Count} 个文件，请选择对应的工具";
    }

    private void RefreshButtons()
    {
        var picking = droppedFiles.Count == 0;
        ImportButton.IsEnabled = canImport() && (picking || droppedFiles.Any(file => file.Kind == FileKind.LinkList));
        UnlockButton.IsEnabled = picking || droppedFiles.Any(file => file.Kind == FileKind.EncryptedAudio);
        var audioCount = droppedFiles.Count(file => file.Kind == FileKind.Audio);
        ConvertButton.IsEnabled = picking || audioCount > 0;
        TagsButton.IsEnabled = picking || audioCount == 1;
    }

    private void Tool_Click(object sender, RoutedEventArgs args)
    {
        if (sender is Button { Tag: string tag } && Enum.TryParse<ToolboxAction>(tag, out var action)) Choose(action);
    }

    private void Choose(ToolboxAction action)
    {
        if (!showing || selection != null) return;
        if (action == ToolboxAction.ImportLinks && !canImport())
        {
            ShowDropNotice("当前解析完成后可导入链接文件。");
            return;
        }
        var kind = action switch
        {
            ToolboxAction.ImportLinks => FileKind.LinkList,
            ToolboxAction.UnlockAudio => FileKind.EncryptedAudio,
            _ => FileKind.Audio
        };
        var files = droppedFiles.Where(file => file.Kind == kind).Select(file => file.File).ToArray();
        if (droppedFiles.Count > 0 && (files.Length == 0 || action == ToolboxAction.EditTags && files.Length != 1)) return;
        selection = new(action, files);
        close?.Invoke();
    }

    private void ShowDropNotice(string message)
    {
        DropNotice.Message = message;
        DropNotice.IsOpen = true;
    }
}
