using System.Text.Json.Serialization;

namespace BiliDownload.Core;

public enum MediaKind { Video, Bangumi, Course }

/// <summary>网易云音乐歌曲信息（在线下载所需）。</summary>
public sealed record NeteaseSong(string SongId, string Artist, string Album, string CoverUrl, int DurationMs, int MaxBitrate, int Fee);

public record MediaItem(string Id, string Title, string PartTitle, string Cover, MediaKind Kind,
    long Aid, string Bvid, long Cid, long EpisodeId, int Index, string PageUrl, int PartCount = 1,
    string? YoutubeId = null, string? PlaylistId = null, bool Music = false, XAttachment? X = null,
    NeteaseSong? Netease = null, string? CollectionTitle = null, MusicTags? SourceTags = null,
    BridgePlatform? ExternalPlatform = null, string? ExternalSourceUrl = null,
    string? ExternalAttachment = null, string? ExternalMediaKind = null, string? ExternalExtension = null)
{
    [JsonIgnore]
    public bool UsesBridge => YoutubeId != null || ExternalPlatform != null;
    [JsonIgnore]
    public bool IsExternalImage => ExternalPlatform != null && ExternalMediaKind == "image";
    [JsonIgnore]
    public bool IsExternalUgoira => ExternalPlatform != null && ExternalMediaKind == "ugoira";
    [JsonIgnore]
    public bool IsExternalFile => ExternalPlatform != null && ExternalMediaKind == "file";
    [JsonIgnore]
    public bool IsExternalDirectAttachment => ExternalPlatform != null &&
        ExternalAttachment != null && !ExternalAttachment.StartsWith("entry-", StringComparison.Ordinal);
    [JsonIgnore]
    public bool IsExternalDirectMedia => IsExternalImage || IsExternalUgoira || IsExternalFile || IsExternalDirectAttachment;
    [JsonIgnore]
    public bool IsExternalAudioItem => ExternalPlatform != null && !IsExternalDirectAttachment &&
        (ExternalMediaKind == "audio" || (ExternalMediaKind == null && ExternalMediaLink.IsAudioOnly(ExternalPlatform.Value)));

    public string ItemExtension() => X?.OutputExtension ?? ExternalExtension ?? ".mp4";

    public string CanonicalPageUrl()
    {
        if (!string.IsNullOrWhiteSpace(PageUrl)) return PageUrl;
        if (Netease != null && !string.IsNullOrWhiteSpace(Netease.SongId)) return $"https://music.163.com/song?id={Netease.SongId}";
        if (X != null && !string.IsNullOrWhiteSpace(X.PostId)) return $"https://x.com/i/status/{X.PostId}";
        if (!string.IsNullOrWhiteSpace(YoutubeId))
            return (Music ? "https://music.youtube.com/watch?v=" : "https://www.youtube.com/watch?v=") + YoutubeId;
        if (EpisodeId > 0)
            return "https://www.bilibili.com/" + (Kind == MediaKind.Course ? "cheese/play/ep" : "bangumi/play/ep") + EpisodeId;
        return !string.IsNullOrWhiteSpace(Bvid) ? $"https://www.bilibili.com/video/{Bvid}?p={Index}" : "";
    }
}
public record MediaCatalog(string Title, IReadOnlyList<MediaItem> Items, string? TargetItemId = null, PlaylistCursor? More = null,
    IReadOnlyList<MediaVariant>? InitialVariants = null, IReadOnlyList<AudioTrack>? InitialAudio = null);
public record MediaVariant(int Quality, string Label, int Height, string Codec, long? EstimatedBytes = null, string? FormatId = null, BurnSizeSource? BurnSource = null) {
    public string DisplayLabel => Label + "  " + MediaSize.Format(EstimatedBytes);
    public BurnSizeEstimate? EstimateBurn(DanmakuBurnProfile profile) => BurnSource?.Estimate(profile);
    public string BurnDisplayLabel(DanmakuBurnProfile profile, bool gpuBurnAvailable) {
        var prefix = MediaSize.BurnProfileBadgePrefix(profile);
        return gpuBurnAvailable
            ? Label + "  " + (EstimateBurn(profile) is { } b ? $"{prefix}约 {MediaSize.Format(b.NominalBytes)}" : $"{prefix}大小未知")
            : Label + "  " + (EstimatedBytes is > 0 ? $"原片 {MediaSize.Format(EstimatedBytes)}，烧录不定" : "烧录大小不定");
    }
}
public record StreamPart(string Key, string Url, string[] Backups);
public record DownloadPlan(MediaVariant Variant, IReadOnlyList<StreamPart> Video, StreamPart? Audio);
public enum DownloadState { Queued, Downloading, Merging, Paused, Completed, Failed, Canceled }
public enum DownloadExtraStatus { NotRequested, Saved, Unavailable, Failed }
public sealed record DownloadExtraResults(
    DownloadExtraStatus LyricsFile = DownloadExtraStatus.NotRequested,
    DownloadExtraStatus EmbeddedLyrics = DownloadExtraStatus.NotRequested,
    DownloadExtraStatus Subtitles = DownloadExtraStatus.NotRequested,
    DownloadExtraStatus Danmaku = DownloadExtraStatus.NotRequested)
{
    internal bool HasFailure => LyricsFile == DownloadExtraStatus.Failed || EmbeddedLyrics == DownloadExtraStatus.Failed ||
        Subtitles == DownloadExtraStatus.Failed || Danmaku == DownloadExtraStatus.Failed;
}

public record DownloadTaskData(Guid Id, MediaItem Item, int Quality, string Directory,
    DownloadState State = DownloadState.Queued, double Progress = 0, string Message = "等待下载",
    string? FilePath = null, DateTimeOffset CreatedAt = default, BiliErrorKind? FailureKind = null, string? OutputFileName = null, string? FinalFileName = null, string? FormatId = null, AudioOutput? AudioOutput = null,
    string? OutputFileNameTemplate = null, FileIdentity? FileIdentity = null, long? FileSizeBytes = null,
    BiliDanmakuFormat? DanmakuFormatOverride = null,
    bool? DanmakuShowBvidIntroOverride = null,
    string? DanmakuFilePath = null,
    long? DanmakuFileSizeBytes = null,
    bool? DanmakuIncludeRegularOverride = null,
    bool? DanmakuIncludeAdvancedOverride = null,
    VideoCompressionPreset? VideoCompression = null)
{
    [JsonIgnore]
    public DownloadTelemetry? Transfer { get; init; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public DownloadExtraResults? Extras { get; init; }
}
public record AppSettings(string DownloadDirectory, string FfmpegPath = "ffmpeg",
    bool DetectOnActivate = false, bool MonitorClipboard = true, string Theme = "Default",
    bool AutoDownloadOnNotificationClick = true, bool ExpandRelatedItems = false, int ClipboardBehaviorVersion = 0, string FileNameTemplate = "{name}", string CloseBehavior = "Ask", bool XSortByType = false, string AccentColor = "Pink", string ListDensity = "Standard", string LastParsedInput = "", bool AutoStartOnBoot = false, bool StartMinimizedOnBoot = true,
    bool SaveNeteaseLyrics = false, bool EmbedNeteaseLyrics = false, bool DownloadVideoSubtitles = false,
    int ConcurrentDownloads = 2, int TaskSpeedLimitKbPerSecond = 0, bool AutoCollectionDirectory = false,
    NetworkSettings? Network = null, BiliDanmakuFormat BiliDanmaku = BiliDanmakuFormat.Disabled,
    bool AutoJumpToQueueOnDownload = false, bool AutoJumpToCompletedOnFinish = false,
    bool ShowSettingDescriptions = false, bool ShowHomeQuickFab = true,
    string ShortcutPasteAndParse = DesktopShortcut.DefaultPasteAndParse, string ShortcutParse = DesktopShortcut.DefaultParse,
    string ShortcutDownload = DesktopShortcut.DefaultDownload,
    int RecycleBinAutoDeleteDays = RecycleBinPolicy.DisabledDays,
    bool HomeGuideExpanded = true,
    int DownloadThreadsPerTask = 4,
    string QuickScrubberStyle = "Linear",
    bool QuickScrubberKeepOpen = true,
    bool PreciseSliderStep = false,
    string DismissedUpdateVersion = "",
    DanmakuStyleSettings? DanmakuStyle = null,
    bool ScrubberSoftBlur = true,
    string PerformancePreset = "Balanced",
    int ClickableTipDismissCount = 0)
{
    [JsonIgnore]
    public NetworkSettings EffectiveNetwork => Network ?? NetworkSettings.Default;

    [JsonIgnore]
    public DanmakuStyleSettings EffectiveDanmakuStyle => (DanmakuStyle ?? DanmakuStyleSettings.Default).Normalize();

    public const string DefaultQuickScrubberStyle = "Linear";

    public static int NormalizeConcurrentDownloads(int value) => Math.Clamp(value, 1, 4);
    public static int NormalizeDownloadThreads(int value) => Math.Clamp(value, 1, 6);
    public static int NormalizeTaskSpeedLimit(int value) => Math.Max(0, value);
    public static int NormalizeRecycleBinAutoDeleteDays(int value) => RecycleBinPolicy.NormalizeAutoDeleteDays(value);
    public static string NormalizeQuickScrubberStyle(string? value) => value is "Linear" or "Radial" or "FocusDial" ? value : DefaultQuickScrubberStyle;

    public string EffectiveListDensity => NormalizeListDensity(ListDensity);
    public static string NormalizeListDensity(string? value) => value switch
    {
        "Compact" or "Standard" or "Comfortable" => value,
        _ => "Standard"
    };
}

public static class StartupLaunch
{
    public const string AutoStartArgument = "--autostart";
    public const string RegistryValueName = "BiliDownload";

    public static bool HasAutoStartArgument(IEnumerable<string> args) =>
        args.Any(a => string.Equals(a, AutoStartArgument, StringComparison.OrdinalIgnoreCase));

    public static string ResolveExecutablePath(string? processPath, Func<string, bool> fileExists)
    {
        if (string.IsNullOrWhiteSpace(processPath)) return "";
        var full = Path.GetFullPath(processPath);
        var dir = Path.GetDirectoryName(full);
        if (!string.IsNullOrEmpty(dir)
            && string.Equals(Path.GetFileName(dir), "app", StringComparison.OrdinalIgnoreCase))
        {
            var parent = Path.GetDirectoryName(dir);
            if (!string.IsNullOrEmpty(parent))
            {
                var launcher = Path.Combine(parent, "BiliDownload.exe");
                if (fileExists(launcher)) return launcher;
            }
        }
        return full;
    }

    public static string BuildRunCommand(string executablePath)
    {
        var trimmed = executablePath.Trim().Trim('"');
        return $"\"{trimmed}\" {AutoStartArgument}";
    }
}
public enum BiliErrorKind { Unknown, LoginRequired, RequestRestricted, YoutubeSession, YoutubeComponent, AudioComponent, TrackChanged, XSession, XComponent, NoAudio, NeteaseSession, NeteaseVip, NeteaseWebLoginRequired, BandcampVerify }
public enum SessionState { Guest, Saved, Authenticated, Expired }
public enum LoginOutcome { Success, Canceled, Failed }
public record LoginResult(LoginOutcome Outcome, string? Message = null);
public class BiliException(string message, BiliErrorKind kind = BiliErrorKind.Unknown,
    int? httpStatus = null, long? apiCode = null) : Exception(message)
{
    public BiliErrorKind Kind { get; } = kind;
    public int? HttpStatus { get; } = httpStatus;
    public long? ApiCode { get; } = apiCode;
}

public static class AuthRecovery
{
    public static string? LoginMessage(LoginResult result, bool forTask = false) => result.Outcome switch
    {
        LoginOutcome.Success when forTask => "已登录，请点击“继续 / 重试”。",
        LoginOutcome.Success => "已登录，请重新解析。",
        LoginOutcome.Failed => result.Message ?? "登录失败，请重试。",
        _ => null
    };
    public static bool NeedsLogin(BiliErrorKind? kind, SessionState state) =>
        kind is BiliErrorKind.LoginRequired or BiliErrorKind.NeteaseSession
        || kind == BiliErrorKind.RequestRestricted && state != SessionState.Authenticated;
    public static string Message(BiliErrorKind kind, SessionState state) => kind switch
    {
        BiliErrorKind.LoginRequired => "登录信息已失效或此操作需要登录，请登录 B 站后重试。",
        BiliErrorKind.NeteaseSession => "网易云音乐登录已过期，请重新登录后重试。",
        BiliErrorKind.NeteaseVip => "该歌曲或音质需要网易云音乐 VIP，请登录有会员的账号或选择更低音质。",
        BiliErrorKind.RequestRestricted when state == SessionState.Authenticated => "B 站暂时限制了当前请求，请稍后重试。重新登录不一定能解除限制。",
        BiliErrorKind.RequestRestricted => "B 站暂时限制了当前请求。你可以先登录 B 站再重试，登录不保证解除所有请求限制。",
        _ => "请求失败，请稍后重试。"
    };
}

public interface IAudioPlanSource
{
    Task<DownloadPlan> AudioPlanAsync(MediaItem item, AudioOutput output, CancellationToken ct);
}

public interface IMediaService
{
    Task<IReadOnlyList<MediaCatalog>> ResolveAsync(string input, CancellationToken ct = default);
    Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct = default);
    Task<DownloadPlan> GetPlanAsync(MediaItem item, int quality, CancellationToken ct = default);
    Task<string?> GetSubtitlesAsync(MediaItem item, CancellationToken ct = default) => Task.FromResult<string?>(null);
    Task<byte[]?> GetDanmakuAsync(MediaItem item, BiliDanmakuFormat format, CancellationToken ct = default) =>
        Task.FromResult<byte[]?>(null);
    Task<IReadOnlyList<DanmakuComment>?> GetDanmakuCommentsAsync(MediaItem item, CancellationToken ct = default) =>
        Task.FromResult<IReadOnlyList<DanmakuComment>?>(null);
    Task<IReadOnlyList<DanmakuComment>?> GetDanmakuCommentsAsync(MediaItem item, bool includeSpecialDms, CancellationToken ct = default) =>
        GetDanmakuCommentsAsync(item, ct);
}
