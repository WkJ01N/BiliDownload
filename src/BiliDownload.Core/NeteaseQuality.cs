namespace BiliDownload.Core;

/// <summary>网易云音质档位。协议参考 docs/netease-research.md §C.7。</summary>
public sealed record NeteaseQualityLevel(int Code, string Level, string Label, int Bitrate, string Container, string EncodeType, bool Vip);

public static class NeteaseQuality
{
    // code = bitrate_kbps，保持升序；与 docs/netease-design.md §2.1 一致。
    public static readonly IReadOnlyList<NeteaseQualityLevel> Levels =
    [
        new(128, "standard", "标准", 128, "mp3", "mp3", false),
        new(192, "higher", "高品", 192, "mp3", "mp3", false),
        new(320, "exhigh", "极高", 320, "mp3", "mp3", false),
        new(999, "lossless", "无损", 999, "flac", "flac", true),
        new(1900, "hires", "Hi-Res", 1900, "flac", "flac", true),
        new(2000, "jymaster", "母带", 2000, "flac", "flac", true)
    ];

    /// <summary>降档/升档顺序（从高到低），协议参考 research §C.7。</summary>
    public static readonly string[] PreferredLevels = ["jymaster", "sky", "jyeffect", "vivid", "dolby", "hires", "lossless", "exhigh", "higher", "standard"];

    public static NeteaseQualityLevel Standard => Levels[0];
    public static NeteaseQualityLevel Default => Levels[2];

    public static NeteaseQualityLevel LevelFor(int code) =>
        Levels.FirstOrDefault(l => l.Code == code) ??
        Levels.LastOrDefault(l => l.Code <= code) ?? Standard;

    public static int CodeForLevel(string? level) => level?.ToLowerInvariant() switch
    {
        "standard" => 128,
        "higher" => 192,
        "exhigh" => 320,
        "lossless" => 999,
        "hires" => 1900,
        "jymaster" or "sky" or "jyeffect" or "dolby" or "vivid" => 2000,
        _ => 0
    };

    internal static int ActualCode(string? level, int bitrateKbps, string codec, int fallback)
    {
        if (CodeForLevel(level) is > 0 and var code) return code;
        if (bitrateKbps > 0 && codec.ToLowerInvariant() is "mp3" or "aac" or "m4a")
            return LevelFor(Math.Min(bitrateKbps, Default.Code)).Code;
        return fallback;
    }

    /// <summary>item.Netease.MaxBitrate 可能是 privilege.pl 的原始 bps（如 999000），也可能是 kbps。</summary>
    public static int CapKbps(int maxBitrate) => maxBitrate <= 0 ? 0 : maxBitrate > 10000 ? maxBitrate / 1000 : maxBitrate;

    public static IReadOnlyList<MediaVariant> Variants(MediaItem item)
    {
        var cap = CapKbps(item.Netease?.MaxBitrate ?? 0);
        var levels = cap <= 0 ? Levels : Levels.Where(l => l.Bitrate <= cap).ToArray();
        if (levels.Count == 0) levels = [Standard];
        var seconds = item.Netease is { DurationMs: > 0 } song ? song.DurationMs / 1000d : 0;
        return levels.Select(l => new MediaVariant(l.Code, l.Label, 0, Codec(l), EstimatedBytes(seconds, l.Bitrate))).ToArray();
    }

    public static int DefaultCode(MediaItem item)
    {
        // 默认选中 exhigh(320)，同时不超过会员可用的最高音质（docs/netease-design.md §2.1）。
        var cap = CapKbps(item.Netease?.MaxBitrate ?? 0);
        var target = cap > 0 ? Math.Min(cap, Default.Bitrate) : Default.Bitrate;
        var best = Levels.Where(l => l.Bitrate <= target).LastOrDefault() ?? Standard;
        return best.Code;
    }

    public static string ExtensionFor(int code) => LevelFor(code).Container switch
    {
        "flac" => ".flac",
        _ => ".mp3"
    };

    public static string Codec(NeteaseQualityLevel level) => level.EncodeType switch
    {
        "flac" => "FLAC",
        "wav" => "WAV",
        _ => "MP3"
    };

    public static AudioTrack TrackFor(MediaItem item, int code)
    {
        var level = LevelFor(code);
        var song = item.Netease;
        var seconds = song is { DurationMs: > 0 } ? song.DurationMs / 1000d : 0;
        var bytes = EstimatedBytes(seconds, level.Bitrate);
        var tags = song == null
            ? new MusicTags(item.Title)
            : new MusicTags(item.Title, song.Artist, song.Album, song.CoverUrl);
        return new AudioTrack($"ne-{song?.SongId ?? item.Id}-{level.Level}", Codec(level), level.Bitrate, "", 2, seconds,
            false, bytes, bytes, tags, level.Container);
    }

    public static long? EstimatedBytes(double seconds, int bitrateKbps) =>
        seconds > 0 && bitrateKbps > 0 ? (long)Math.Ceiling(seconds * bitrateKbps * 1000 / 8) : null;

    public static IReadOnlyList<string> SupportedLevels => Levels.Select(l => l.Level).ToArray();
}
