namespace BiliDownload.Core;

public enum CompletedFileStatus { Unknown, Available, Missing }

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

    public static CompletedFileStatus Check(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return CompletedFileStatus.Missing;
        try
        {
            return File.GetAttributes(path).HasFlag(FileAttributes.Directory)
                ? CompletedFileStatus.Missing
                : CompletedFileStatus.Available;
        }
        catch (Exception error) when (error is FileNotFoundException or DirectoryNotFoundException or ArgumentException or NotSupportedException)
        {
            return CompletedFileStatus.Missing;
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            return CompletedFileStatus.Unknown;
        }
    }
}
