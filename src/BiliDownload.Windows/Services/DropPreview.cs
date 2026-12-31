using BiliDownload.Core;
using Microsoft.UI.Xaml;
using Windows.ApplicationModel.DataTransfer;
using StorageFolder = Windows.Storage.StorageFolder;

namespace BiliDownload_Windows.Services;

internal sealed class DroppedFiles
{
    private readonly List<string> links = [], encrypted = [], audio = [], videos = [];
    public IReadOnlyList<string> Links => links;
    public IReadOnlyList<string> Encrypted => encrypted;
    public IReadOnlyList<string> Audio => audio;
    public IReadOnlyList<string> Videos => videos;
    public int Count => links.Count + encrypted.Count + audio.Count + videos.Count;
    public int Skipped { get; private set; }
    public bool Truncated { get; private set; }
    public bool HasFolders { get; private set; }
    public bool NeedsChoice => Truncated || (HasFolders && links.Count > 0) ||
        (Count > 0 && Count != links.Count && Count != encrypted.Count && Count != audio.Count && Count != videos.Count);

    public string Summary
    {
        get
        {
            var labels = new List<string>();
            if (links.Count > 0) labels.Add($"{links.Count} 个链接文件");
            if (videos.Count > 0) labels.Add($"{videos.Count} 个视频文件");
            if (encrypted.Count > 0) labels.Add($"{encrypted.Count} 个加密音频");
            if (audio.Count > 0) labels.Add($"{audio.Count} 个普通音频");
            if (labels.Count == 0) labels.Add("未找到链接文件或受支持的音视频");
            if (Truncated) labels.Add("仅显示部分结果");
            return string.Join("、", labels);
        }
    }

    internal static DroppedFiles Scan((string Path, bool Folder)[] items, CancellationToken ct)
    {
        // Match the local audio tools' limits. A drag preview only inspects names, never file contents.
        var options = new EnumerationOptions
        {
            RecurseSubdirectories = true, MaxRecursionDepth = 16,
            IgnoreInaccessible = true, AttributesToSkip = FileAttributes.ReparsePoint
        };
        var result = new DroppedFiles();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var scanned = 0;

        bool AtLimit()
        {
            ct.ThrowIfCancellationRequested();
            result.Truncated = ++scanned > 100_000 || result.Count >= 10_000;
            return result.Truncated;
        }

        foreach (var (path, folder) in items)
        {
            if (AtLimit()) break;
            if (string.IsNullOrWhiteSpace(path)) { result.Skipped++; continue; }
            if (!folder)
            {
                if (seen.Add(path)) result.Add(path);
                continue;
            }
            result.HasFolders = true;
            try
            {
                var root = new DirectoryInfo(path);
                if ((root.Attributes & FileAttributes.ReparsePoint) != 0) { result.Skipped++; continue; }
                foreach (var entry in root.EnumerateFileSystemInfos("*", options))
                {
                    if (AtLimit()) return result;
                    if (entry is FileInfo && seen.Add(entry.FullName)) result.Add(entry.FullName);
                }
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { result.Skipped++; }
        }
        return result;
    }

    private void Add(string path)
    {
        var extension = Path.GetExtension(path);
        if (extension.Equals(".txt", StringComparison.OrdinalIgnoreCase)) links.Add(path);
        else if (VideoCompressionPolicy.IsVideoExtension(extension)) videos.Add(path);
        else if (EncryptedAudio.SelectableExtensions.Contains(extension, StringComparer.OrdinalIgnoreCase) ||
                 QmcDecoder.IsQmcName(path)) encrypted.Add(path);
        else if (LocalAudioToolbox.AudioExtensions.Contains(extension, StringComparer.OrdinalIgnoreCase)) audio.Add(path);
        else Skipped++;
    }
}

internal sealed record DropContent(string? Text, DroppedFiles Files)
{
    public bool IsSupported => Text != null || Files.Count > 0;
    public string Hint(bool inToolbox)
    {
        if (Text != null) return $"松开以解析 {ClipboardPolicy.Links(Text).Length} 个链接";
        if (Files.Count == 0) return Files.Summary;
        if (Files.NeedsChoice || inToolbox && Files.Audio.Count > 0) return $"{Files.Summary}\n松开后选择工具";
        if (Files.Links.Count > 0) return $"松开以导入 {Files.Summary}";
        if (Files.Videos.Count > 0) return $"松开以压缩 {Files.Summary}";
        return Files.Encrypted.Count > 0 ? $"松开以解锁 {Files.Summary}" : $"松开以转换 {Files.Summary}";
    }
}

/// <summary>One drag session. Reuse a scan on drop only if the actual storage items still match.</summary>
internal sealed class DropPreview(bool allowText) : IDisposable
{
    private readonly CancellationTokenSource stop = new();
    private (string Path, bool Folder)[] sources = [];
    private Task<DroppedFiles>? scan;
    private Task<DropContent>? preview;
    public bool Rejected => preview is { IsCompleted: true } && (!preview.IsCompletedSuccessfully || !preview.Result.IsSupported);
    public Task<DropContent> StartAsync(DragEventArgs args) => preview ??= ReadAsync(args);

    public async Task<DropContent> ReadAsync(DragEventArgs args)
    {
        var ct = stop.Token;
        var deferral = args.GetDeferral();
        Task<DroppedFiles>? files = null;
        string? text = null;
        try
        {
            var data = args.DataView;
            // Browsers may offer a web link and a shortcut file for the same drag.
            if (allowText && data.Contains(StandardDataFormats.WebLink) &&
                await data.GetWebLinkAsync() is { Scheme: "http" or "https" } link && ClipboardPolicy.Links(link.AbsoluteUri).Length > 0)
                return new(link.AbsoluteUri, new());
            if (data.Contains(StandardDataFormats.StorageItems))
            {
                var items = (await data.GetStorageItemsAsync()).Select(item => (item.Path, item is StorageFolder)).ToArray();
                ct.ThrowIfCancellationRequested();
                if (scan == null || !items.SequenceEqual(sources))
                {
                    sources = items;
                    scan = Task.Run(() => DroppedFiles.Scan(items, ct), ct);
                }
                files = scan;
            }
            if (allowText && data.Contains(StandardDataFormats.Text))
                text = await data.GetTextAsync();
        }
        finally { deferral.Complete(); }

        // The source need not wait for filesystem enumeration before completing a drag event.
        var result = files == null ? new DroppedFiles() : await files;
        if (result.Count > 0 || text == null || ClipboardPolicy.Links(text).Length == 0) text = null;
        return new(text, result);
    }

    public void Dispose()
    {
        stop.Cancel();
        stop.Dispose();
    }
}
