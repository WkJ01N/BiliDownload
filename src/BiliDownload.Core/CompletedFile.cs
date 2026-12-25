namespace BiliDownload.Core;

public enum CompletedFileStatus { Unknown, Available, Missing }

public readonly record struct CompletedFileInspection(CompletedFileStatus Status, long? SizeBytes);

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
}
