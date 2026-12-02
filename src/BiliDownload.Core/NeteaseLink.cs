namespace BiliDownload.Core;

/// <summary>网易云音乐链接解析结果。协议参考 docs/netease-research.md §C.4。</summary>
public sealed record NeteaseLink(string? SongId = null, string? AlbumId = null,
    string? PlaylistId = null, string? ArtistId = null, bool Short = false)
{
    private static readonly string[] Kinds = ["song", "album", "playlist", "artist"];

    public bool HasTarget => Short || SongId != null || AlbumId != null || PlaylistId != null || ArtistId != null;

    /// <summary>网易云短链（163cn.tv），需要请求 302 Location 才能得到真实地址。</summary>
    public static bool IsShort(Uri uri) => uri.Scheme is "http" or "https" && uri.IsDefaultPort &&
        (uri.Host.Equals("163cn.tv", StringComparison.OrdinalIgnoreCase) ||
         uri.Host.EndsWith(".163cn.tv", StringComparison.OrdinalIgnoreCase));

    public static bool IsMusicHost(string host) =>
        host.Equals("music.163.com", StringComparison.OrdinalIgnoreCase) ||
        host.EndsWith(".music.163.com", StringComparison.OrdinalIgnoreCase);

    /// <summary>解析歌曲 / 专辑 / 歌单 / 歌手链接，兼容分享链接、hash 路由和移动端路径。</summary>
    public static NeteaseLink? Parse(Uri uri)
    {
        if (uri.Scheme is not ("http" or "https") || !uri.IsDefaultPort) return null;
        if (IsShort(uri)) return new NeteaseLink(Short: true);
        if (!IsMusicHost(uri.Host)) return null;
        foreach (var (segments, query) in Routes(uri))
        {
            for (var i = 0; i < segments.Length; i++)
            {
                var kind = segments[i];
                if (!Kinds.Contains(kind, StringComparer.Ordinal)) continue;
                var raw = i + 1 < segments.Length && long.TryParse(segments[i + 1], out _) ? segments[i + 1] : "";
                if (raw.Length == 0 && !query.TryGetValue("id", out raw)) raw = "";
                if (raw.Length == 0 || !long.TryParse(raw, out var id) || id <= 0) continue;
                var text = id.ToString();
                return kind switch
                {
                    "song" => new NeteaseLink(SongId: text),
                    "album" => new NeteaseLink(AlbumId: text),
                    "playlist" => new NeteaseLink(PlaylistId: text),
                    _ => new NeteaseLink(ArtistId: text)
                };
            }
        }
        return null;
    }

    private static IEnumerable<(string[] Segments, Dictionary<string, string> Query)> Routes(Uri uri)
    {
        var pathSegments = uri.AbsolutePath.Split('/', StringSplitOptions.RemoveEmptyEntries)
            .Select(s => s.ToLowerInvariant()).ToArray();
        yield return (pathSegments, BiliClient.ParseQuery(uri));
        var fragment = uri.Fragment.TrimStart('#');
        if (fragment.Length == 0) yield break;
        var split = fragment.IndexOf('?');
        var hashPath = split >= 0 ? fragment[..split] : fragment;
        var hashQuery = split >= 0 ? fragment[(split + 1)..] : "";
        var segments = hashPath.Split('/', StringSplitOptions.RemoveEmptyEntries)
            .Select(s => s.ToLowerInvariant()).ToArray();
        yield return (segments, ParseQueryString(hashQuery));
    }

    private static Dictionary<string, string> ParseQueryString(string query) => query.TrimStart('?')
        .Split('&', StringSplitOptions.RemoveEmptyEntries)
        .Select(x => x.Split('=', 2))
        .GroupBy(x => Uri.UnescapeDataString(x[0]), StringComparer.OrdinalIgnoreCase)
        .ToDictionary(g => g.Key, g => Uri.UnescapeDataString(g.Last().ElementAtOrDefault(1) ?? ""), StringComparer.OrdinalIgnoreCase);
}
