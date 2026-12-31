using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.ApplicationModel.DataTransfer;

namespace BiliDownload_Windows.Controls;

internal enum ToolboxAction { ImportLinks, CompressVideo, UnlockAudio, ConvertAudio, EditTags }

internal sealed record ToolboxSelection(ToolboxAction Action, IReadOnlyList<string> Paths);

public sealed partial class ToolboxDialog : UserControl
{
    private const string DefaultDropHint = "拖入链接文件（.txt）、视频、音频或文件夹";
    private DroppedFiles droppedFiles = new();
    private DropPreview? dragPreview;
    private Func<bool> canImport = () => true;
    private ToolboxSelection? selection;
    private int dropRevision;
    private bool showing;
    private Action? close;

    internal static bool IsOpen { get; private set; }

    public ToolboxDialog() => InitializeComponent();

    internal static async Task<ToolboxSelection?> ShowAsync(XamlRoot root, Func<bool> canImport, DroppedFiles? initial = null)
    {
        var view = new ToolboxDialog { canImport = canImport, droppedFiles = initial ?? new() };
        view.SetDropHighlight(false);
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
            view.dragPreview?.Dispose();
            view.dragPreview = null;
            view.close = null;
        }
    }

    private static bool AcceptsFiles(DragEventArgs args) => args.DataView.Contains(StandardDataFormats.StorageItems) &&
        (args.AllowedOperations & DataPackageOperation.Copy) != 0;

    private async void DropZone_DragOver(object sender, DragEventArgs args)
    {
        args.Handled = true;
        if (!showing || !AcceptsFiles(args)) { args.AcceptedOperation = DataPackageOperation.None; return; }
        args.AcceptedOperation = DataPackageOperation.Copy;
        if (dragPreview != null)
        {
            if (dragPreview.Rejected) args.AcceptedOperation = DataPackageOperation.None;
            return;
        }

        var preview = dragPreview = new DropPreview(allowText: false);
        SetDropHighlight(true);
        try
        {
            var content = await preview.StartAsync(args);
            if (dragPreview == preview) DropHint.Text = content.Hint(inToolbox: true);
        }
        catch (Exception)
        {
            if (dragPreview == preview) DropHint.Text = "无法读取拖入的文件";
        }
    }

    private void DropZone_DragLeave(object sender, DragEventArgs args)
    {
        args.Handled = true;
        dragPreview?.Dispose();
        dragPreview = null;
        SetDropHighlight(false);
    }

    private async void DropZone_Drop(object sender, DragEventArgs args)
    {
        args.Handled = true;
        using var drop = dragPreview ?? new DropPreview(allowText: false);
        dragPreview = null;
        if (!showing || !AcceptsFiles(args)) return;
        args.AcceptedOperation = DataPackageOperation.Copy;
        var revision = ++dropRevision;
        DroppedFiles files;
        try { files = (await drop.ReadAsync(args)).Files; }
        catch (Exception)
        {
            if (showing && dropRevision == revision)
            {
                SetDropHighlight(false);
                ShowDropNotice("无法读取拖入的文件，请重试或通过工具选择文件。");
            }
            return;
        }
        if (!showing || dropRevision != revision || selection != null) return;
        if (files.Count == 0)
        {
            SetDropHighlight(false);
            ShowDropNotice(files.Summary);
            return;
        }

        droppedFiles = files;
        SetDropHighlight(false);
        RefreshButtons();
        DropNotice.IsOpen = false;
        if (!files.NeedsChoice && files.Links.Count > 0)
        {
            Choose(ToolboxAction.ImportLinks);
        }
        else if (!files.NeedsChoice && files.Videos.Count > 0)
        {
            Choose(ToolboxAction.CompressVideo);
        }
        else if (!files.NeedsChoice && files.Encrypted.Count > 0)
        {
            Choose(ToolboxAction.UnlockAudio);
        }
        if (selection == null && files.Skipped > 0 && !DropNotice.IsOpen)
            ShowDropNotice($"已跳过 {files.Skipped} 个不支持或无法读取的项目。");
    }

    private void SetDropHighlight(bool dragging)
    {
        VisualStateManager.GoToState(this, dragging || droppedFiles.Count > 0 ? "DropHighlighted" : "DropIdle", false);
        DropHint.Text = dragging ? "正在识别文件…" : droppedFiles.Count == 0 ? DefaultDropHint : droppedFiles.Summary;
    }

    private void RefreshButtons()
    {
        var picking = droppedFiles.Count == 0;
        ImportButton.IsEnabled = canImport() && (picking || droppedFiles.Links.Count > 0);
        CompressVideoButton.IsEnabled = picking || droppedFiles.Videos.Count > 0;
        UnlockButton.IsEnabled = picking || droppedFiles.Encrypted.Count > 0;
        ConvertButton.IsEnabled = picking || droppedFiles.Audio.Count > 0;
        TagsButton.IsEnabled = picking || droppedFiles.Audio.Count == 1;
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
        var paths = action switch
        {
            ToolboxAction.ImportLinks => droppedFiles.Links,
            ToolboxAction.CompressVideo => droppedFiles.Videos,
            ToolboxAction.UnlockAudio => droppedFiles.Encrypted,
            _ => droppedFiles.Audio
        };
        if (droppedFiles.Count > 0 && (paths.Count == 0 || action == ToolboxAction.EditTags && paths.Count != 1)) return;
        selection = new(action, paths);
        close?.Invoke();
    }

    private void ShowDropNotice(string message)
    {
        DropNotice.Message = message;
        DropNotice.IsOpen = true;
    }
}
