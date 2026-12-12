using BiliDownload.Core;
using BiliDownload_Windows.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using System.Runtime.InteropServices.WindowsRuntime;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.Storage.Streams;

namespace BiliDownload_Windows.Controls;

internal static class LocalAudioTagDialog
{
    private const ulong MaximumCoverSize = 8 * 1024 * 1024;
    private static readonly string[] CoverExtensions = [".jpg", ".jpeg", ".png"];

    internal static FileOpenPicker CreatePicker(IEnumerable<string> extensions)
    {
        var picker = new FileOpenPicker();
        foreach (var extension in extensions) picker.FileTypeFilter.Add(extension);
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Main));
        return picker;
    }

    internal static async Task<bool> ShowAsync(XamlRoot root, StorageFile file)
    {
        var path = file.Path;
        var tags = await LocalAudioToolbox.ReadTagsAsync(path);
        var snapshot = tags.Snapshot ?? throw new BiliException("无法确认音频文件状态，请重新打开后再编辑。");
        var title = new TextBox { Header = "标题", Text = tags.Title };
        var artist = new TextBox { Header = "歌手", Text = tags.Artist };
        var album = new TextBox { Header = "专辑", Text = tags.Album };
        var status = new TextBlock { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
        AutomationProperties.SetLiveSetting(status, AutomationLiveSetting.Polite);
        var preview = new Image { Width = 96, Height = 96, Stretch = Stretch.UniformToFill };
        AutomationProperties.SetName(preview, "封面预览");
        var coverPlaceholder = new FontIcon { Glyph = "\uE90B", FontSize = 32 };
        var coverTile = new Grid { Width = 96, Height = 96 };
        coverTile.Children.Add(coverPlaceholder);
        coverTile.Children.Add(preview);

        var replace = new Button { Content = "替换封面", HorizontalAlignment = HorizontalAlignment.Center };
        var coverControls = new StackPanel { Spacing = 8, VerticalAlignment = VerticalAlignment.Top };
        coverControls.Children.Add(new Border { Child = coverTile, CornerRadius = new CornerRadius(8) });
        coverControls.Children.Add(replace);
        var fields = new StackPanel { Spacing = 8 };
        fields.Children.Add(title);
        fields.Children.Add(artist);
        fields.Children.Add(album);
        var editor = new Grid { ColumnSpacing = 12 };
        editor.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        editor.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        Grid.SetColumn(fields, 1);
        editor.Children.Add(coverControls);
        editor.Children.Add(fields);
        var filename = new TextBlock { Text = file.Name, TextTrimming = TextTrimming.CharacterEllipsis };
        ToolTipService.SetToolTip(filename, path);
        var panel = new StackPanel { Spacing = 12 };
        panel.Children.Add(filename);
        panel.Children.Add(editor);
        panel.Children.Add(status);

        async Task DisplayCoverAsync(IRandomAccessStream data)
        {
            var bitmap = new BitmapImage { DecodePixelWidth = 192 };
            await bitmap.SetSourceAsync(data);
            preview.Source = bitmap;
            coverPlaceholder.Visibility = Visibility.Collapsed;
        }

        if (tags.Cover is { Length: > 0 } cover)
        {
            try
            {
                using var stream = new InMemoryRandomAccessStream();
                await stream.WriteAsync(cover.AsBuffer());
                stream.Seek(0);
                await DisplayCoverAsync(stream);
            }
            catch (Exception) { /* Keep the placeholder for unreadable legacy artwork. */ }
        }

        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = "编辑标签与封面",
            Content = panel,
            PrimaryButtonText = "保存",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary
        };
        string? coverPath = null;
        var saving = false;
        var closed = false;

        void ShowStatus(string message)
        {
            status.Text = message;
            status.Visibility = Visibility.Visible;
        }

        replace.Click += async (_, _) =>
        {
            if (saving) return;
            dialog.IsPrimaryButtonEnabled = replace.IsEnabled = false;
            try
            {
                var picked = await CreatePicker(CoverExtensions).PickSingleFileAsync();
                if (picked == null || closed) return;
                if (string.IsNullOrWhiteSpace(picked.Path) || (await picked.GetBasicPropertiesAsync()).Size > MaximumCoverSize)
                {
                    ShowStatus("请选择不超过 8 MB 的本地 JPEG 或 PNG 封面。");
                    return;
                }
                using var stream = await picked.OpenReadAsync();
                await DisplayCoverAsync(stream);
                coverPath = picked.Path;
                status.Visibility = Visibility.Collapsed;
            }
            catch (Exception)
            {
                if (!closed) ShowStatus("无法读取封面，请选择有效的 JPEG 或 PNG 图片。");
            }
            finally
            {
                dialog.IsPrimaryButtonEnabled = replace.IsEnabled = true;
            }
        };

        dialog.Closed += (_, _) => closed = true;
        dialog.Closing += (_, args) =>
        {
            if (saving) args.Cancel = true;
        };
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            if (saving) return;
            var deferral = args.GetDeferral();
            saving = true;
            dialog.IsPrimaryButtonEnabled = replace.IsEnabled = title.IsEnabled = artist.IsEnabled = album.IsEnabled = false;
            ShowStatus("正在保存…");
            try
            {
                await LocalAudioToolbox.SaveTagsAsync(path, title.Text, artist.Text, album.Text, coverPath, snapshot: snapshot);
                args.Cancel = false;
            }
            catch (Exception ex)
            {
                ShowStatus(ex is BiliException ? ex.Message : "保存失败，请检查音频文件与目录权限。");
            }
            finally
            {
                saving = false;
                dialog.IsPrimaryButtonEnabled = replace.IsEnabled = title.IsEnabled = artist.IsEnabled = album.IsEnabled = true;
                deferral.Complete();
            }
        };

        return await DialogCoordinator.ShowAsync(dialog) == ContentDialogResult.Primary;
    }
}
