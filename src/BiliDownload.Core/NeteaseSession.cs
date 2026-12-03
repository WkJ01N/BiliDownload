namespace BiliDownload.Core;

/// <summary>网易云 Cookie 会话解析/校验。协议参考 docs/netease-research.md §C.1、§C.9。</summary>
public static class NeteaseSession
{
    public const int MaximumBytes = 128 * 1024;
    private static readonly HashSet<string> AuthKeys = new(StringComparer.Ordinal) { "MUSIC_U" };

    public static bool HasAuthCookie(string? cookieHeader) => ParseHeader(cookieHeader ?? "")
        .Any(c => AuthKeys.Contains(c.Name) && c.Value.Length > 0);

    /// <summary>仅保留网易云域名可用的 cookie，并返回标准 "a=b; c=d" 头。</summary>
    public static string FromCookieHeader(string input)
    {
        var cookies = ParseHeader(input);
        if (cookies.Count == 0) throw new BiliException("文件中没有有效的网易云音乐会话记录。", BiliErrorKind.NeteaseSession);
        return Join(cookies);
    }

    /// <summary>读取可用于网易云音乐站点根路径的浏览器会话。</summary>
    public static string FromBrowserCookies(IEnumerable<BrowserCookie> cookies, long? now = null)
    {
        var current = now ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var entries = cookies.ToArray();
        var values = ReadScopedBrowserCookies(entries, "music.163.com", current);
        if (!values.ContainsKey("MUSIC_U")) values = ReadScopedBrowserCookies(entries, "y.music.163.com", current);

        if (!values.ContainsKey("MUSIC_U"))
            throw new BiliException("尚未检测到网易云音乐登录状态，请先完成网页登录。", BiliErrorKind.NeteaseSession);
        return Join(values.Select(pair => (pair.Key, pair.Value)));
    }

    private static Dictionary<string, string> ReadScopedBrowserCookies(BrowserCookie[] cookies, string host, long current)
    {
        int Priority(string domain)
        {
            if (domain.Equals(host, StringComparison.OrdinalIgnoreCase)) return 3;
            if (domain.Equals(".163.com", StringComparison.OrdinalIgnoreCase)) return 0;
            if (domain.Equals(".music.163.com", StringComparison.OrdinalIgnoreCase)) return 1;
            return domain.Equals("." + host, StringComparison.OrdinalIgnoreCase) ? 2 : -1;
        }

        var values = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var cookie in cookies.OrderBy(c => Priority(c.Domain)))
        {
            if (Priority(cookie.Domain) < 0 || cookie.Path != "/") continue;
            if (cookie.ExpiresUnix != 0 && cookie.ExpiresUnix <= current) continue;
            if (string.IsNullOrWhiteSpace(cookie.Name) || string.IsNullOrWhiteSpace(cookie.Value) ||
                cookie.Name.Any(c => char.IsWhiteSpace(c) || char.IsControl(c) || c is '=' or ';') ||
                cookie.Value.Any(c => char.IsControl(c) || c == ';')) continue;
            values[cookie.Name] = cookie.Value;
        }

        return values;
    }

    /// <summary>从 Netscape cookies.txt 中过滤网易云记录并返回请求头格式。</summary>
    public static string FromNetscape(string input)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var cookies = new List<BrowserCookie>();
        foreach (var rawLine in input.Split('\n'))
        {
            var line = rawLine.TrimEnd('\r');
            var data = line.StartsWith("#HttpOnly_", StringComparison.Ordinal) ? line[10..] : line;
            if (data.Length == 0 || data[0] == '#') continue;
            var fields = data.Split('\t');
            if (fields.Length != 7) continue;
            var domain = fields[0].TrimStart('.').ToLowerInvariant();
            if (!IsNeteaseDomain(domain)) continue;
            if (!long.TryParse(fields[4], out var expires)) continue;
            if (expires > 0 && expires <= now) continue;
            if (fields[5].Length == 0 || fields[6].Length == 0) continue;
            cookies.Add(new BrowserCookie(domain, fields[2], fields[3].Equals("TRUE", StringComparison.OrdinalIgnoreCase), false, expires, fields[5], fields[6]));
        }
        if (cookies.Count == 0) throw new BiliException("文件中没有有效的网易云音乐会话记录。", BiliErrorKind.NeteaseSession);
        return Join(cookies.Select(c => (c.Name, c.Value)).ToList());
    }

    /// <summary>校验请求头：必须包含 MUSIC_U，否则抛出 NeteaseSession。</summary>
    public static string Validate(string? cookieHeader)
    {
        if (!HasAuthCookie(cookieHeader))
            throw new BiliException("网易云登录已失效，请重新登录。", BiliErrorKind.NeteaseSession);
        return FromCookieHeader(cookieHeader!);
    }

    /// <summary>合并多个 Cookie 头（后面的覆盖前面），用于二维码登录的 JSON cookie + Set-Cookie。</summary>
    public static string Merge(params string?[] headers)
    {
        var ordered = new List<(string Name, string Value)>();
        var index = new Dictionary<string, int>(StringComparer.Ordinal);
        foreach (var header in headers)
        {
            foreach (var cookie in ParseHeader(header ?? ""))
            {
                if (index.TryGetValue(cookie.Name, out var at)) ordered[at] = cookie;
                else { index[cookie.Name] = ordered.Count; ordered.Add(cookie); }
            }
        }
        return Join(ordered);
    }

    public static bool IsNeteaseDomain(string host) =>
        host.Equals("163.com", StringComparison.OrdinalIgnoreCase) ||
        host.EndsWith(".163.com", StringComparison.OrdinalIgnoreCase) ||
        host.Equals("music.163.com", StringComparison.OrdinalIgnoreCase);

    private static List<(string Name, string Value)> ParseHeader(string input)
    {
        var cookies = new List<(string, string)>();
        var text = input.Trim();
        if (text.StartsWith("Cookie:", StringComparison.OrdinalIgnoreCase)) text = text[7..].Trim();
        foreach (var part in text.Split(';', StringSplitOptions.RemoveEmptyEntries))
        {
            var item = part.Trim();
            var split = item.IndexOf('=');
            if (split <= 0) continue;
            var name = item[..split].Trim();
            var value = item[(split + 1)..].Trim();
            if (name.Length == 0 || name.Any(c => char.IsControl(c) || c == ' ')) continue;
            if (value.Length == 0) continue;
            cookies.Add((name, value));
        }
        return cookies;
    }

    private static string Join(IEnumerable<(string Name, string Value)> cookies) =>
        string.Join("; ", cookies.Select(c => $"{c.Name}={c.Value}"));
}
