using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage.Pickers;

namespace BiliDownload_Windows.Pages;

public sealed partial class HomePage
{
    private const int ImportedLinkBatchSize = 100;
    private readonly Queue<string> remainingImportedLinks = new();
    private string? importedBatchInput;
    private bool readingLinkFile;

    private async void ImportLinkFile_Click(object sender, RoutedEventArgs e)
    {
        if (readingLinkFile) return;
        readingLinkFile = true;
        UpdateImportedLinkControls();
        try
        {
            var picker = new FileOpenPicker();
            picker.FileTypeFilter.Add(".txt");
            WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Main));
            var file = await picker.PickSingleFileAsync();
            if (file is null) return;
            IReadOnlyList<string> links;
            await using (var input = await file.OpenStreamForReadAsync())
                links = await PortableLinkImport.ReadAsync(input);
            if (!IsLoaded || searchMode || App.Main.IsExiting) return;
            if (links.Count == 0)
            {
                Show("文件中没有可解析的链接。", InfoBarSeverity.Warning);
                return;
            }
            await ParseImportedLinksAsync(links);
        }
        catch (Exception ex)
        {
            Show(ex is InvalidDataException ? ex.Message : "无法读取链接文件，请检查文件权限。", InfoBarSeverity.Error);
        }
        finally
        {
            readingLinkFile = false;
            UpdateImportedLinkControls();
        }
    }

    internal Task ParseImportedLinksAsync(IReadOnlyList<string> links)
    {
        SetSearchMode(false);
        remainingImportedLinks.Clear();
        foreach (var link in links) remainingImportedLinks.Enqueue(link);
        InvalidateParseCache();
        return ParseNextImportedBatchAsync();
    }

    private async void NextImportedLinks_Click(object sender, RoutedEventArgs e) => await ParseNextImportedBatchAsync();

    private async Task ParseNextImportedBatchAsync()
    {
        if (remainingImportedLinks.Count == 0) return;
        var batch = new string[Math.Min(remainingImportedLinks.Count, ImportedLinkBatchSize)];
        for (var i = 0; i < batch.Length; i++) batch[i] = remainingImportedLinks.Dequeue();
        var text = string.Join(Environment.NewLine, batch);
        importedBatchInput = NormalizeBatchInput(text);
        LinkInput.Text = text;
        await ParseAsync(false, preserveSelection: false, forceRefresh: true);
    }

    private static string NormalizeBatchInput(string input) =>
        string.Join('\n', input.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries));

    private void UpdateImportedLinkControls()
    {
        ImportLinkFileButton.IsEnabled = NextImportedLinksButton.IsEnabled = !readingLinkFile && parsing is null;
        NextImportedLinksButton.Visibility = remainingImportedLinks.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
        NextImportedLinksButton.Content = $"解析下一批（剩余 {remainingImportedLinks.Count} 条）";
    }

    private async Task<(List<MediaCatalog> Catalogs, int FailedLinks, Exception? FirstFailure)> ResolveImportedLinksAsync(
        string input, CancellationToken ct)
    {
        var links = input.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        var catalogs = new List<MediaCatalog>();
        var failed = 0;
        Exception? firstFailure = null;
        for (var i = 0; i < links.Length; i++)
        {
            ct.ThrowIfCancellationRequested();
            ParseButtonLabel.Text = $"正在解析 {i + 1}/{links.Length}";
            try
            {
                var resolved = await App.Services.Media.ResolveAsync(links[i], ct);
                if (!resolved.Any(catalog => catalog.Items.Count > 0 || catalog.More is not null))
                    throw new BiliException("链接指定的条目已不可用。");
                catalogs.AddRange(resolved);
            }
            catch (Exception ex) when (!ct.IsCancellationRequested)
            {
                failed++;
                firstFailure ??= ex;
            }
        }
        ct.ThrowIfCancellationRequested();
        return (catalogs, failed, firstFailure);
    }

    private void ShowImportedLinkFailures(int failedLinks, Exception failure, InfoBarSeverity severity)
    {
        Recovery(failure);
        RetryButton.Visibility = Visibility.Visible;
        var detail = failure is BiliException ? failure.Message : "请检查网络后重试。";
        Show($"{failedLinks} 条链接解析失败。{detail}", severity);
    }
}
