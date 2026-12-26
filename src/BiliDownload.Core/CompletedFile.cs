namespace BiliDownload.Core;

public enum CompletedFileStatus { Unknown, Available, Missing }

public enum DeleteVideoFileScope { Both, OriginalOnly, DanmakuOnly }

public readonly record struct CompletedFileInspection(CompletedFileStatus Status, long? SizeBytes);

public readonly record struct CompletedTaskFilesInspection(
    CompletedFileInspection Original,
    string? DanmakuPath,
    CompletedFileInspection Danmaku,
    long? TotalDisplaySizeBytes);

public readonly record struct DeletableVideoFilesSummary(
    bool HasOriginal,
    bool HasDanmaku,
    int OriginalCount,
    int DanmakuCount,
    long? SingleOriginalBytes,
    long? SingleDanmakuBytes)
{
    public bool HasAny => HasOriginal || HasDanmaku;
    public bool NeedsVariantChoice => HasOriginal && HasDanmaku;
    public int CountFor(DeleteVideoFileScope scope) => !NeedsVariantChoice
        ? OriginalCount + DanmakuCount
        : scope switch
        {
            DeleteVideoFileScope.OriginalOnly => OriginalCount,
            DeleteVideoFileScope.DanmakuOnly => DanmakuCount,
            _ => OriginalCount + DanmakuCount,
        };
}

public static class CompletedFile
{
    internal static BiliException Replaced() => new("文件已被替换或移动，已仅移除记录并保留本地文件。");

    internal static void Delete(string path, FileIdentity? expected)
    {
        try
        {
            if (OperatingSystem.IsWindows())
            {
                WindowsFile.Delete(path, expected);
                return;
            }

            if ((File.GetAttributes(path) & (FileAttributes.ReparsePoint | FileAttributes.Directory)) != 0 ||
                expected != null && FileIdentity.Capture(path) != expected)
                throw Replaced();
            File.Delete(path);
        }
        catch (Exception ex) when (ex is FileNotFoundException or DirectoryNotFoundException)
        {
            if (expected != null) throw Replaced();
        }
    }

    public static CompletedFileStatus Check(string? path) => Inspect(path).Status;

    public static CompletedFileInspection Inspect(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return new(CompletedFileStatus.Missing, null);
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists || info.Attributes.HasFlag(FileAttributes.Directory))
                return new(CompletedFileStatus.Missing, null);
            return new(CompletedFileStatus.Available, info.Length > 0 ? info.Length : null);
        }
        catch (Exception error) when (error is FileNotFoundException or DirectoryNotFoundException or ArgumentException or NotSupportedException)
        {
            return new(CompletedFileStatus.Missing, null);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            return new(CompletedFileStatus.Unknown, null);
        }
    }

    public static string? ResolveDanmakuPath(DownloadTaskData task)
    {
        if (!string.IsNullOrWhiteSpace(task.DanmakuFilePath))
            return task.DanmakuFilePath;
        if (string.IsNullOrWhiteSpace(task.FilePath)) return null;
        try
        {
            var dir = Path.GetDirectoryName(task.FilePath);
            var stem = Path.GetFileNameWithoutExtension(task.FilePath);
            if (string.IsNullOrWhiteSpace(dir) || string.IsNullOrWhiteSpace(stem)) return null;
            if (stem.EndsWith(" [弹幕]", StringComparison.Ordinal)) return null;
            var candidate = Path.Combine(dir, $"{stem} [弹幕].mp4");
            return File.Exists(candidate) ? candidate : null;
        }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or PathTooLongException or IOException or UnauthorizedAccessException)
        {
            return null;
        }
    }

    public static CompletedTaskFilesInspection InspectTaskFiles(DownloadTaskData task)
    {
        var orig = Inspect(task.FilePath);
        var dmPath = ResolveDanmakuPath(task);
        var comparison = OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
        if (dmPath != null && task.FilePath != null && string.Equals(dmPath, task.FilePath, comparison))
            dmPath = null;
        var dm = dmPath != null ? Inspect(dmPath) : new CompletedFileInspection(CompletedFileStatus.Missing, null);

        var origSize = orig.SizeBytes ?? (task.FileSizeBytes is > 0 ? task.FileSizeBytes : null);
        var dmSize = dm.SizeBytes ?? (dmPath != null && task.DanmakuFileSizeBytes is > 0 ? task.DanmakuFileSizeBytes : null);
        var origAvail = orig.Status != CompletedFileStatus.Missing && !string.IsNullOrWhiteSpace(task.FilePath);
        var dmAvail = dmPath != null && dm.Status != CompletedFileStatus.Missing;
        long? total = (origAvail, dmAvail) switch
        {
            (true, true) => ((origSize ?? 0L) + (dmSize ?? 0L)) is > 0 and var sum ? sum : null,
            (true, false) => origSize,
            (false, true) => dmSize,
            (false, false) => ((origSize ?? 0L) + (dmSize ?? 0L)) is > 0 and var sum ? sum : null,
        };
        return new CompletedTaskFilesInspection(orig, dmPath, dm, total);
    }

    public static DeletableVideoFilesSummary SummarizeDeletable(IEnumerable<DownloadTaskData> targets)
    {
        var comparer = OperatingSystem.IsWindows() ? StringComparer.OrdinalIgnoreCase : StringComparer.Ordinal;
        var origPaths = new HashSet<string>(comparer);
        var dmPaths = new HashSet<string>(comparer);
        long? singleOrigBytes = null;
        long? singleDmBytes = null;
        var targetCount = 0;

        foreach (var task in targets)
        {
            targetCount++;
            var insp = InspectTaskFiles(task);
            if (!string.IsNullOrWhiteSpace(task.FilePath) && insp.Original.Status == CompletedFileStatus.Available)
            {
                origPaths.Add(task.FilePath);
                if (targetCount == 1) singleOrigBytes = insp.Original.SizeBytes ?? task.FileSizeBytes;
            }
            if (!string.IsNullOrWhiteSpace(insp.DanmakuPath) && insp.Danmaku.Status == CompletedFileStatus.Available)
            {
                dmPaths.Add(insp.DanmakuPath);
                if (targetCount == 1) singleDmBytes = insp.Danmaku.SizeBytes ?? task.DanmakuFileSizeBytes;
            }
        }
        return new DeletableVideoFilesSummary(
            HasOriginal: origPaths.Count > 0,
            HasDanmaku: dmPaths.Count > 0,
            OriginalCount: origPaths.Count,
            DanmakuCount: dmPaths.Count,
            SingleOriginalBytes: targetCount == 1 ? singleOrigBytes : null,
            SingleDanmakuBytes: targetCount == 1 ? singleDmBytes : null);
    }
}
