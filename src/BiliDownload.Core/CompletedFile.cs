namespace BiliDownload.Core;

public enum CompletedFileStatus { Unknown, Available, Missing }

public static class CompletedFile
{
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
