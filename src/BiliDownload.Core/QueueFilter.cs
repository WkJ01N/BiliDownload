using System.Text;

namespace BiliDownload.Core;

public enum QueuePlatform { All, Bilibili, YouTube, Netease, X, SoundCloud, Douyin, Xiaohongshu }

public sealed class QueueFilter(string? query, QueuePlatform platform)
{
    private readonly string[] terms = Normalize(query ?? "").Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);

    public bool Matches(DownloadTaskData task)
    {
        var taskPlatform = PlatformOf(task);
        if (platform != QueuePlatform.All && platform != taskPlatform) return false;
        return terms.Length == 0 || Matches(taskPlatform, SearchText(task));
    }

    public bool Matches(QueuePlatform taskPlatform, string searchText)
    {
        if (platform != QueuePlatform.All && platform != taskPlatform) return false;
        foreach (var term in terms)
            if (!searchText.Contains(term, StringComparison.OrdinalIgnoreCase)) return false;
        return true;
    }

    public static QueuePlatform PlatformOf(DownloadTaskData task) => task.Item switch
    {
        { Netease: not null } => QueuePlatform.Netease,
        { X: not null } => QueuePlatform.X,
        { ExternalPlatform: BridgePlatform.SoundCloud } => QueuePlatform.SoundCloud,
        { ExternalPlatform: BridgePlatform.Douyin } => QueuePlatform.Douyin,
        { ExternalPlatform: BridgePlatform.Xiaohongshu } => QueuePlatform.Xiaohongshu,
        { YoutubeId: not null } or { Music: true } => QueuePlatform.YouTube,
        _ => QueuePlatform.Bilibili
    };

    public static string SearchText(DownloadTaskData task)
    {
        var tags = task.AudioOutput?.Track.Tags;
        // Only index the basename, including when a record came from another operating system.
        var path = task.FilePath;
        var file = path == null ? null : path[(Math.Max(path.LastIndexOf('/'), path.LastIndexOf('\\')) + 1)..];
        return Normalize(string.Join('\n', task.Item.Title, task.Item.PartTitle, task.Item.Netease?.Artist,
            tags?.Title, tags?.Artist, task.Item.SourceTags?.Title, task.Item.SourceTags?.Artist,
            task.OutputFileName, task.FinalFileName, file));
    }

    private static string Normalize(string text)
    {
        try { return text.Normalize(NormalizationForm.FormKC); }
        catch (ArgumentException) { return text; }
    }
}

public enum QueueBatchAction { PauseAll, ResumeAll, RetryFailed, ClearCanceled, ClearCompleted }

public static class QueueBatch
{
    public static bool CanApply(DownloadTaskData task, QueueBatchAction action) => action switch
    {
        QueueBatchAction.PauseAll => task.State is DownloadState.Queued or DownloadState.Downloading or DownloadState.Merging,
        QueueBatchAction.ResumeAll => task.State == DownloadState.Paused,
        QueueBatchAction.RetryFailed => task.State == DownloadState.Failed,
        QueueBatchAction.ClearCanceled => task.State == DownloadState.Canceled,
        QueueBatchAction.ClearCompleted => task.State == DownloadState.Completed,
        _ => false
    };
}
