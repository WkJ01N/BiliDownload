namespace BiliDownload.Core;

public sealed record RecycledTaskData(DownloadTaskData Task, DateTimeOffset DeletedAt);

public enum RecycleBinSortOrder { DeletedNewest, DeletedOldest, SizeDesc, SizeAsc, TitleAsc }

public sealed record RecycleBinFilterCriteria
{
    public IReadOnlySet<QueuePlatform> Platforms { get; init; } = new HashSet<QueuePlatform>();
    public bool SeparateYouTubeMusic { get; init; } = true;
    public string? Query { get; init; }
    public QueueMediaType MediaType { get; init; } = QueueMediaType.All;
    public QueueFileStateFilter FileState { get; init; } = QueueFileStateFilter.All;
    public RecycleBinSortOrder SortOrder { get; init; } = RecycleBinSortOrder.DeletedNewest;

    public bool HasPlatformFilter => Platforms.Count != 0 && !Platforms.Contains(QueuePlatform.All);

    public int ActiveFilterCount => (HasPlatformFilter ? 1 : 0)
        + (!string.IsNullOrWhiteSpace(Query) ? 1 : 0)
        + (MediaType != QueueMediaType.All ? 1 : 0)
        + (FileState != QueueFileStateFilter.All ? 1 : 0);

    public bool HasActiveFilters => ActiveFilterCount > 0;
    public bool IsDefault => !HasActiveFilters && SortOrder == RecycleBinSortOrder.DeletedNewest;
}

public readonly record struct CompletedRemovalResult(int Removed, int FileFailures);

public static class RecycleBinPolicy
{
    public const int DisabledDays = 0;
    public const int MinCustomDays = 1;
    public const int MaxCustomDays = 3650;
    public static readonly int[] PresetDays = [0, 7, 14, 30, 90];

    public static int NormalizeAutoDeleteDays(int days) =>
        days <= 0 ? DisabledDays : Math.Clamp(days, MinCustomDays, MaxCustomDays);

    public static bool IsExpired(DateTimeOffset deletedAt, int retentionDays, DateTimeOffset now)
    {
        var days = NormalizeAutoDeleteDays(retentionDays);
        if (days <= 0) return false;
        return now - deletedAt >= TimeSpan.FromDays(days);
    }

    public static int? RemainingDays(DateTimeOffset deletedAt, int retentionDays, DateTimeOffset now)
    {
        var days = NormalizeAutoDeleteDays(retentionDays);
        if (days <= 0) return null;
        var remaining = deletedAt.AddDays(days) - now;
        if (remaining <= TimeSpan.Zero) return 0;
        return (int)Math.Ceiling(remaining.TotalDays);
    }

    public static string AutoDeleteLabel(int retentionDays) => NormalizeAutoDeleteDays(retentionDays) switch
    {
        0 => "从不自动删除",
        var days => $"{days} 天后自动删除"
    };

    public static string FormatDeletedAt(DateTimeOffset deletedAt, DateTimeOffset now)
    {
        var local = deletedAt.ToLocalTime();
        var nowLocal = now.ToLocalTime();
        var delta = nowLocal - local;
        if (delta < TimeSpan.FromMinutes(1)) return "刚刚删除";
        if (delta < TimeSpan.FromHours(1)) return $"{(int)delta.TotalMinutes} 分钟前删除";
        if (local.Date == nowLocal.Date) return $"今天 {local:HH:mm} 删除";
        if (local.Date == nowLocal.Date.AddDays(-1)) return $"昨天 {local:HH:mm} 删除";
        if (local.Year == nowLocal.Year) return $"{local:MM-dd HH:mm} 删除";
        return $"{local:yyyy-MM-dd} 删除";
    }

    public static IReadOnlyList<RecycledTaskData> ApplyFilter(
        IEnumerable<RecycledTaskData> items,
        RecycleBinFilterCriteria criteria,
        Func<DownloadTaskData, CompletedFileStatus>? fileStatusResolver = null,
        Func<DownloadTaskData, string>? searchTextResolver = null,
        Func<DownloadTaskData, long?>? fileSizeResolver = null)
    {
        var source = items.ToArray();
        if (source.Length == 0) return [];
        var byId = source.ToDictionary(item => item.Task.Id);
        var queueCriteria = new QueueFilterCriteria
        {
            Platforms = criteria.Platforms,
            SeparateYouTubeMusic = criteria.SeparateYouTubeMusic,
            Query = criteria.Query,
            MediaType = criteria.MediaType,
            TaskState = QueueTaskStateFilter.All,
            FileState = criteria.FileState,
            SortOrder = criteria.SortOrder == RecycleBinSortOrder.TitleAsc ? QueueSortOrder.TitleAsc : QueueSortOrder.Newest,
        };
        var matchedTasks = QueueFilter.Apply(source.Select(item => item.Task), queueCriteria, fileStatusResolver, searchTextResolver, fileSizeResolver);
        var matched = matchedTasks.Select(task => byId[task.Id]);
        long? ResolveSize(RecycledTaskData item) =>
            item.Task.FileSizeBytes is > 0 ? item.Task.FileSizeBytes : fileSizeResolver?.Invoke(item.Task) is > 0 and var s ? s : null;
        return criteria.SortOrder switch
        {
            RecycleBinSortOrder.DeletedOldest => matched.OrderBy(item => item.DeletedAt).ToArray(),
            RecycleBinSortOrder.SizeDesc => matched
                .OrderBy(item => ResolveSize(item) == null)
                .ThenByDescending(item => ResolveSize(item) ?? 0L)
                .ThenByDescending(item => item.DeletedAt)
                .ToArray(),
            RecycleBinSortOrder.SizeAsc => matched
                .OrderBy(item => ResolveSize(item) == null)
                .ThenBy(item => ResolveSize(item) ?? long.MaxValue)
                .ThenByDescending(item => item.DeletedAt)
                .ToArray(),
            RecycleBinSortOrder.TitleAsc => matched.ToArray(),
            _ => matched.OrderByDescending(item => item.DeletedAt).ToArray(),
        };
    }
}
