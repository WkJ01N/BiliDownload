using System.Collections.Frozen;
using System.Text;

namespace BiliDownload.Core;

public enum QueuePlatform
{
    All, Bilibili, YouTube, Netease, X,
    SoundCloud, Douyin, Xiaohongshu, YouTubeMusic,
    TikTok, Instagram, Twitch, NicoNico, Reddit, Vimeo, Facebook, Bandcamp, Pixiv, Osu,
}
public enum QueueMediaType { All, Video, Audio, Image, Document }
public enum QueueTaskStateFilter { All, Active, Paused, Failed, Canceled }
public enum QueueFileStateFilter { All, Available, Missing }
public enum QueueSortOrder { Newest, Oldest, SizeDesc, SizeAsc, TitleAsc, ProgressDesc }

public sealed record QueueFilterCriteria
{
    public IReadOnlySet<QueuePlatform> Platforms { get; init; } = FrozenSet<QueuePlatform>.Empty;
    /// <summary>Treats YouTube and YouTube Music as separate choices.</summary>
    public bool SeparateYouTubeMusic { get; init; }
    public string? Query { get; init; }
    public QueueMediaType MediaType { get; init; } = QueueMediaType.All;
    public QueueTaskStateFilter TaskState { get; init; } = QueueTaskStateFilter.All;
    public QueueFileStateFilter FileState { get; init; } = QueueFileStateFilter.All;
    public QueueSortOrder SortOrder { get; init; } = QueueSortOrder.Newest;

    internal bool HasPlatformFilter => Platforms.Count != 0 && !Platforms.Contains(QueuePlatform.All);

    public int ActiveFilterCount => (HasPlatformFilter ? 1 : 0)
        + (!string.IsNullOrWhiteSpace(Query) ? 1 : 0)
        + (MediaType != QueueMediaType.All ? 1 : 0)
        + (TaskState != QueueTaskStateFilter.All ? 1 : 0)
        + (FileState != QueueFileStateFilter.All ? 1 : 0);

    public bool HasActiveFilters => ActiveFilterCount > 0;
    public bool IsEmpty => !HasActiveFilters;
    public bool IsDefault => !HasActiveFilters && SortOrder == QueueSortOrder.Newest;
}

public sealed class QueueFilter(string? query, QueuePlatform platform)
{
    private readonly string[] terms = Normalize(query ?? "").Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);

    public bool Matches(DownloadTaskData task)
    {
        if (platform != QueuePlatform.All && platform != PlatformOf(task, platform == QueuePlatform.YouTubeMusic)) return false;
        return terms.Length == 0 || MatchesTerms(SearchText(task));
    }

    public bool Matches(QueuePlatform taskPlatform, string searchText)
    {
        if (platform != QueuePlatform.All && platform != taskPlatform) return false;
        return MatchesTerms(searchText);
    }

    private bool MatchesTerms(string searchText)
    {
        foreach (var term in terms)
            if (!searchText.Contains(term, StringComparison.OrdinalIgnoreCase)) return false;
        return true;
    }

    /// <summary>Filters a queue snapshot. File-state filters consider completed tasks only.</summary>
    public static IReadOnlyList<DownloadTaskData> Apply(IEnumerable<DownloadTaskData> tasks, QueueFilterCriteria criteria,
        Func<DownloadTaskData, CompletedFileStatus>? fileStatusResolver = null) => Apply(tasks, criteria, fileStatusResolver, null, null);

    public static IReadOnlyList<DownloadTaskData> Apply(IEnumerable<DownloadTaskData> tasks, QueueFilterCriteria criteria,
        Func<DownloadTaskData, CompletedFileStatus>? fileStatusResolver, Func<DownloadTaskData, string>? searchTextResolver,
        Func<DownloadTaskData, long?>? fileSizeResolver = null)
    {
        var search = new QueueFilter(criteria.Query, QueuePlatform.All);
        var hasPlatformFilter = criteria.HasPlatformFilter;
        var matching = tasks.Where(task =>
            (!hasPlatformFilter || MatchesPlatform(task, criteria))
            && (criteria.MediaType == QueueMediaType.All || criteria.MediaType == MediaTypeOf(task))
            && MatchesState(task.State, criteria.TaskState)
            && (search.terms.Length == 0 || search.MatchesTerms(searchTextResolver?.Invoke(task) ?? SearchText(task)))
            && MatchesFileState(task, criteria.FileState, fileStatusResolver));

        long? ResolveSize(DownloadTaskData task)
        {
            if (fileSizeResolver?.Invoke(task) is > 0 and var resolved) return resolved;
            var total = (task.FileSizeBytes is > 0 ? task.FileSizeBytes.Value : 0L)
                + (task.DanmakuFileSizeBytes is > 0 ? task.DanmakuFileSizeBytes.Value : 0L);
            return total > 0 ? total : null;
        }

        var sorted = criteria.SortOrder switch
        {
            QueueSortOrder.Oldest => matching.OrderBy(task => task.CreatedAt),
            QueueSortOrder.SizeDesc => matching
                .OrderBy(task => ResolveSize(task) == null)
                .ThenByDescending(task => ResolveSize(task) ?? 0L)
                .ThenByDescending(task => task.CreatedAt),
            QueueSortOrder.SizeAsc => matching
                .OrderBy(task => ResolveSize(task) == null)
                .ThenBy(task => ResolveSize(task) ?? long.MaxValue)
                .ThenByDescending(task => task.CreatedAt),
            QueueSortOrder.TitleAsc => matching.OrderBy(task => Normalize(task.Item.Title).Trim(), StringComparer.OrdinalIgnoreCase)
                .ThenByDescending(task => task.CreatedAt),
            QueueSortOrder.ProgressDesc => matching.OrderByDescending(task => task.Progress)
                .ThenByDescending(task => task.CreatedAt),
            _ => matching.OrderByDescending(task => task.CreatedAt),
        };
        return sorted.ToArray();
    }

    private static bool MatchesPlatform(DownloadTaskData task, QueueFilterCriteria criteria)
    {
        var platform = PlatformOf(task, separateYouTubeMusic: true);
        return criteria.Platforms.Contains(platform) || (platform == QueuePlatform.YouTubeMusic &&
            !criteria.SeparateYouTubeMusic && criteria.Platforms.Contains(QueuePlatform.YouTube));
    }

    private static bool MatchesState(DownloadState state, QueueTaskStateFilter filter) => filter switch
    {
        QueueTaskStateFilter.All => true,
        QueueTaskStateFilter.Active => state is DownloadState.Queued or DownloadState.Downloading or DownloadState.Merging,
        QueueTaskStateFilter.Paused => state == DownloadState.Paused,
        QueueTaskStateFilter.Failed => state == DownloadState.Failed,
        QueueTaskStateFilter.Canceled => state == DownloadState.Canceled,
        _ => false,
    };

    private static bool MatchesFileState(DownloadTaskData task, QueueFileStateFilter filter,
        Func<DownloadTaskData, CompletedFileStatus>? resolver)
    {
        if (filter == QueueFileStateFilter.All) return true;
        if (task.State != DownloadState.Completed) return false;
        var status = resolver?.Invoke(task) ?? CompletedFile.Check(task.FilePath);
        return (filter, status) is (QueueFileStateFilter.Available, CompletedFileStatus.Available)
            or (QueueFileStateFilter.Missing, CompletedFileStatus.Missing);
    }

    private static QueueMediaType MediaTypeOf(DownloadTaskData task)
    {
        if (task.Item.X is { Kind: "markdown" } or { Markdown: not null }) return QueueMediaType.Document;
        if (task.Item.X is { Kind: "image" } || task.Item.IsExternalImage || task.Item.IsExternalUgoira) return QueueMediaType.Image;
        if (task.AudioOutput != null || task.Item.Netease != null || task.Item.Music
            || task.Item.IsExternalAudioItem) return QueueMediaType.Audio;
        if (task.Item.X?.ExportGif == true) return QueueMediaType.Image;

        var file = !string.IsNullOrWhiteSpace(task.FinalFileName) ? task.FinalFileName
            : !string.IsNullOrWhiteSpace(task.FilePath) ? FileName(task.FilePath) : task.OutputFileName;
        var ext = Path.GetExtension(file)?.ToLowerInvariant();
        if (string.IsNullOrEmpty(ext) && task.Item.IsExternalFile)
            ext = task.Item.ExternalExtension?.ToLowerInvariant();
        return ext switch
        {
            ".mp3" or ".m4a" or ".flac" or ".opus" or ".ogg" or ".oga" or ".wav" or ".aac" or ".aif" or ".aiff" or ".ape" or ".mka" or ".wma" => QueueMediaType.Audio,
            ".jpg" or ".jpeg" or ".png" or ".webp" or ".gif" or ".bmp" or ".avif" or ".heic" or ".svg" or ".tif" or ".tiff" => QueueMediaType.Image,
            ".md" or ".markdown" or ".txt" or ".pdf" or ".html" or ".srt" or ".ass" or ".lrc" or ".vtt" or ".osz" => QueueMediaType.Document,
            _ => task.Item.IsExternalFile ? QueueMediaType.Document : QueueMediaType.Video,
        };
    }

    public static QueuePlatform PlatformOf(DownloadTaskData task) => PlatformOf(task, separateYouTubeMusic: false);

    private static QueuePlatform PlatformOf(DownloadTaskData task, bool separateYouTubeMusic) => task.Item switch
    {
        { Netease: not null } => QueuePlatform.Netease,
        { X: not null } => QueuePlatform.X,
        { ExternalPlatform: BridgePlatform.SoundCloud } => QueuePlatform.SoundCloud,
        { ExternalPlatform: BridgePlatform.Douyin } => QueuePlatform.Douyin,
        { ExternalPlatform: BridgePlatform.Xiaohongshu } => QueuePlatform.Xiaohongshu,
        { ExternalPlatform: BridgePlatform.TikTok } => QueuePlatform.TikTok,
        { ExternalPlatform: BridgePlatform.Instagram } => QueuePlatform.Instagram,
        { ExternalPlatform: BridgePlatform.Twitch } => QueuePlatform.Twitch,
        { ExternalPlatform: BridgePlatform.NicoNico } => QueuePlatform.NicoNico,
        { ExternalPlatform: BridgePlatform.Reddit } => QueuePlatform.Reddit,
        { ExternalPlatform: BridgePlatform.Vimeo } => QueuePlatform.Vimeo,
        { ExternalPlatform: BridgePlatform.Facebook } => QueuePlatform.Facebook,
        { ExternalPlatform: BridgePlatform.Bandcamp } => QueuePlatform.Bandcamp,
        { ExternalPlatform: BridgePlatform.Pixiv } => QueuePlatform.Pixiv,
        { ExternalPlatform: BridgePlatform.Osu } => QueuePlatform.Osu,
        { Music: true } when separateYouTubeMusic => QueuePlatform.YouTubeMusic,
        { YoutubeId: not null } or { Music: true } => QueuePlatform.YouTube,
        _ => QueuePlatform.Bilibili
    };

    public static string SearchText(DownloadTaskData task)
    {
        var tags = task.AudioOutput?.Track.Tags;
        // Only index the basename, including when a record came from another operating system.
        return Normalize(string.Join('\n', task.Item.Title, task.Item.PartTitle, task.Item.Netease?.Artist,
            tags?.Title, tags?.Artist, task.Item.SourceTags?.Title, task.Item.SourceTags?.Artist,
            task.OutputFileName, task.FinalFileName, FileName(task.FilePath)));
    }

    private static string? FileName(string? path) =>
        path == null ? null : path[(Math.Max(path.LastIndexOf('/'), path.LastIndexOf('\\')) + 1)..];

    private static string Normalize(string text)
    {
        try { return text.Normalize(NormalizationForm.FormKC); }
        catch (ArgumentException) { return text; }
    }
}

public enum QueueBatchAction { PauseAll, ResumeAll, RetryFailed, ClearCanceled, ClearCompleted }

public static class QueueBatch
{
    // A null target removes the record. CanApply first determines whether this action affects a row.
    internal static DownloadState? TargetState(QueueBatchAction action) => action switch
    {
        QueueBatchAction.PauseAll => DownloadState.Paused,
        QueueBatchAction.ResumeAll or QueueBatchAction.RetryFailed => DownloadState.Queued,
        QueueBatchAction.ClearCanceled or QueueBatchAction.ClearCompleted => null,
        _ => throw new ArgumentOutOfRangeException(nameof(action))
    };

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
