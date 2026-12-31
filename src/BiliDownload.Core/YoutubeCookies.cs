namespace BiliDownload.Core;

public sealed record BrowserCookie(string Domain, string Path, bool Secure, bool HttpOnly, long ExpiresUnix, string Name, string Value);

public static class YoutubeCookies
{
    public const int MaximumBytes = 128 * 1024;
    private static readonly HashSet<string> YoutubeAuthKeys = new(StringComparer.Ordinal)
    {
        "SID", "SAPISID", "__Secure-1PSID", "__Secure-3PSID", "__Secure-3PAPISID"
    };

    private static readonly Dictionary<BridgePlatform, (string[] Domains, string[] AuthKeys)> ExternalCookieSpecs = new()
    {
        [BridgePlatform.Douyin] = (["douyin.com", "iesdouyin.com"], ["sessionid", "sessionid_ss", "sid_tt", "uid_tt", "sid_guard"]),
        [BridgePlatform.Xiaohongshu] = (["xiaohongshu.com"], ["id_token", "web_session"]),
        [BridgePlatform.Instagram] = (["instagram.com"], ["sessionid", "ds_user_id"]),
        [BridgePlatform.Pixiv] = (["pixiv.net"], ["PHPSESSID"]),
        [BridgePlatform.Osu] = (["osu.ppy.sh", "ppy.sh"], ["osu_session"]),
        [BridgePlatform.NicoNico] = (["nicovideo.jp"], ["user_session"]),
        [BridgePlatform.Facebook] = (["facebook.com"], ["c_user", "xs"]),
        [BridgePlatform.TikTok] = (["tiktok.com"], ["sessionid", "sessionid_ss", "sid_tt", "uid_tt", "sid_guard"]),
        [BridgePlatform.Twitch] = (["twitch.tv"], ["auth-token"]),
        [BridgePlatform.Reddit] = (["reddit.com"], ["reddit_session", "token_v2"]),
        [BridgePlatform.Bandcamp] = (["bandcamp.com"], ["identity", "client_id", "BACKENDID3"]),
    };

    public static string Filter(string input, long? now = null) => Filter(input, false, now);
    public static string FilterX(string input, long? now = null) => Filter(input, true, now);

    public static string FromBrowserCookies(IEnumerable<BrowserCookie> cookies, bool x, long? now = null)
    {
        var current = now ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var list = cookies.Where(c => !string.IsNullOrWhiteSpace(c.Name) && !string.IsNullOrEmpty(c.Value)).ToList();
        var lines = new List<string>(list.Count);
        var hasAuth = false;
        foreach (var c in list)
        {
            var rawDomain = (c.Domain ?? "").Trim();
            if (string.IsNullOrEmpty(rawDomain)) continue;
            var host = rawDomain.TrimStart('.').ToLowerInvariant();
            bool Match(string domain) => host == domain || host.EndsWith("." + domain, StringComparison.Ordinal);
            if (x ? !Match("x.com") && !Match("twitter.com") : !Match("youtube.com")) continue;
            if (c.ExpiresUnix > 0 && c.ExpiresUnix <= current) continue;
            if (x ? c.Name == "auth_token" : YoutubeAuthKeys.Contains(c.Name)) hasAuth = true;
            var includeSubdomains = rawDomain.StartsWith('.') ? "TRUE" : "FALSE";
            var path = string.IsNullOrEmpty(c.Path) || !c.Path.StartsWith('/') ? "/" : c.Path;
            var secure = c.Secure ? "TRUE" : "FALSE";
            var expires = c.ExpiresUnix > 0 ? c.ExpiresUnix : 0;
            var prefix = c.HttpOnly ? "#HttpOnly_" : "";
            lines.Add($"{prefix}{(includeSubdomains == "TRUE" ? "." + host : host)}\t{includeSubdomains}\t{path}\t{secure}\t{expires}\t{c.Name}\t{c.Value}");
        }
        if (!hasAuth)
            throw new BiliException(
                x ? "尚未检测到 X 登录状态，请先完成网页登录。" : "尚未检测到 YouTube 登录状态，请先完成网页登录。",
                x ? BiliErrorKind.XSession : BiliErrorKind.YoutubeSession);
        var joined = string.Join('\n', lines);
        return x ? FilterX(joined, current) : Filter(joined, current);
    }

    public static string FilterExternal(BridgePlatform platform, string input, long? now = null)
    {
        if (!ExternalCookieSpecs.TryGetValue(platform, out var spec))
            throw new BiliException($"{ExternalMediaLink.Label(platform)} 暂不支持会话导入。");
        return FilterDomains(input, spec.Domains, ExternalMediaLink.Label(platform), now);
    }

    public static bool IsExternalAuthCookie(BridgePlatform platform, string name, string value, bool strict = true)
    {
        if (string.IsNullOrWhiteSpace(name) || string.IsNullOrEmpty(value)) return false;
        return platform switch
        {
            BridgePlatform.Douyin => name is "sessionid" or "sessionid_ss" or "sid_tt" or "uid_tt" or "sid_guard" && value.Length >= 8,
            BridgePlatform.Xiaohongshu => name == "id_token"
                ? value.Length >= 8
                : name == "web_session" && (strict
                    ? value.StartsWith("0400", StringComparison.Ordinal) && value.Length >= 20
                    : value.Length >= 16),
            BridgePlatform.Instagram => name == "sessionid"
                ? value.Length >= 10
                : name == "ds_user_id" && value.All(char.IsDigit),
            BridgePlatform.Pixiv => name == "PHPSESSID" && IsAuthenticatedPixivSessionId(value),
            BridgePlatform.Osu => name == "osu_session" && value.Length >= 16,
            BridgePlatform.NicoNico => name == "user_session" && IsAuthenticatedNicoSession(value),
            BridgePlatform.Facebook => name == "c_user"
                ? value.Length >= 4 && value.All(char.IsAsciiDigit)
                : name == "xs" && value.Length >= 12,
            BridgePlatform.TikTok => name is "sessionid" or "sessionid_ss" or "sid_tt" or "uid_tt" or "sid_guard" && value.Length >= 8,
            BridgePlatform.Twitch => name == "auth-token" && value.Length >= 12,
            BridgePlatform.Reddit => name switch
            {
                "reddit_session" => value.Length >= 12,
                "token_v2" => strict ? IsAuthenticatedRedditTokenV2(value) : value.Length >= 12,
                "session_tracker" => !strict && value.Length >= 12,
                _ => false,
            },
            BridgePlatform.Bandcamp => strict
                ? name == "identity" && value.Length >= 8
                : (name is "identity" or "client_id" or "BACKENDID3" or "js_logged_in" ||
                    name.StartsWith("_fs", StringComparison.OrdinalIgnoreCase) ||
                    name.StartsWith("cf_", StringComparison.OrdinalIgnoreCase)) && value.Length >= 4,
            _ => false,
        };
    }

    public static bool IsAuthenticatedRedditTokenV2(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return false;
        var parts = value.Split('.');
        if (parts.Length != 3 || parts[1].Length < 4) return false;
        try
        {
            var payload = parts[1].Replace('-', '+').Replace('_', '/');
            var pad = payload.Length % 4;
            if (pad > 0) payload += new string('=', 4 - pad);
            var json = System.Text.Encoding.UTF8.GetString(Convert.FromBase64String(payload));
            using var doc = System.Text.Json.JsonDocument.Parse(json);
            if (doc.RootElement.ValueKind != System.Text.Json.JsonValueKind.Object) return false;
            if (doc.RootElement.TryGetProperty("logged_in", out var loggedIn))
                return loggedIn.ValueKind == System.Text.Json.JsonValueKind.True;
            if (doc.RootElement.TryGetProperty("sub", out var subEl) &&
                subEl.ValueKind == System.Text.Json.JsonValueKind.String)
            {
                var sub = (subEl.GetString() ?? "").Trim();
                if (sub.Length == 0 || string.Equals(sub, "t2_0", StringComparison.Ordinal) ||
                    sub.StartsWith("lo_", StringComparison.OrdinalIgnoreCase) ||
                    sub.StartsWith("loid", StringComparison.OrdinalIgnoreCase))
                    return false;
                return sub.StartsWith("t2_", StringComparison.Ordinal) || !doc.RootElement.TryGetProperty("loid", out _);
            }
            return false;
        }
        catch
        {
            return false;
        }
    }

    public static bool IsAuthenticatedNicoSession(string? value)
    {
        if (string.IsNullOrWhiteSpace(value) || !value.StartsWith("user_session_", StringComparison.Ordinal))
            return false;
        var rest = value["user_session_".Length..];
        var sep = rest.IndexOf('_');
        if (sep <= 0 || rest.Length - sep - 1 < 8) return false;
        for (var i = 0; i < sep; i++)
            if (!char.IsAsciiDigit(rest[i])) return false;
        return true;
    }

    public static bool IsAuthenticatedPixivSessionId(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return false;
        var sep = value.IndexOf('_');
        if (sep <= 0 || value.Length - sep - 1 < 8) return false;
        for (var i = 0; i < sep; i++)
            if (!char.IsAsciiDigit(value[i])) return false;
        for (var i = sep + 1; i < value.Length; i++)
        {
            var ch = value[i];
            if (!(char.IsAsciiLetterOrDigit(ch) || ch is '_' or '-')) return false;
        }
        return true;
    }

    public static bool HasExternalAuthCookies(BridgePlatform platform, IEnumerable<BrowserCookie> cookies, long? now = null)
    {
        if (!ExternalCookieSpecs.TryGetValue(platform, out var spec)) return false;
        var current = now ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        foreach (var c in cookies)
        {
            if (string.IsNullOrWhiteSpace(c.Name) || string.IsNullOrEmpty(c.Value)) continue;
            if (c.ExpiresUnix > 0 && c.ExpiresUnix <= current) continue;
            var host = (c.Domain ?? "").Trim().TrimStart('.').ToLowerInvariant();
            if (!MatchesAny(host, spec.Domains)) continue;
            if (IsExternalAuthCookie(platform, c.Name, c.Value, strict: true)) return true;
        }
        return false;
    }

    public static string FromExternalBrowserCookies(BridgePlatform platform, IEnumerable<BrowserCookie> cookies, long? now = null, bool webViewConfirmedLogin = false)
    {
        if (!ExternalCookieSpecs.TryGetValue(platform, out var spec))
            throw new BiliException($"{ExternalMediaLink.Label(platform)} 暂不支持会话登录。");
        var label = ExternalMediaLink.Label(platform);
        var current = now ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var lines = new List<string>();
        var hasAuth = false;
        var hasRelaxedAuth = false;
        foreach (var c in cookies)
        {
            if (string.IsNullOrWhiteSpace(c.Name) || string.IsNullOrEmpty(c.Value)) continue;
            var rawDomain = (c.Domain ?? "").Trim();
            if (string.IsNullOrEmpty(rawDomain)) continue;
            var host = rawDomain.TrimStart('.').ToLowerInvariant();
            if (!MatchesAny(host, spec.Domains)) continue;
            if (c.ExpiresUnix > 0 && c.ExpiresUnix <= current) continue;
            if (IsExternalAuthCookie(platform, c.Name, c.Value, strict: true)) hasAuth = true;
            if (IsExternalAuthCookie(platform, c.Name, c.Value, strict: false)) hasRelaxedAuth = true;
            var includeSubdomains = rawDomain.StartsWith('.') ? "TRUE" : "FALSE";
            var path = string.IsNullOrEmpty(c.Path) || !c.Path.StartsWith('/') ? "/" : c.Path;
            var secure = c.Secure ? "TRUE" : "FALSE";
            var expires = c.ExpiresUnix > 0 ? c.ExpiresUnix : 0;
            var prefix = c.HttpOnly ? "#HttpOnly_" : "";
            lines.Add($"{prefix}{(includeSubdomains == "TRUE" ? "." + host : host)}\t{includeSubdomains}\t{path}\t{secure}\t{expires}\t{c.Name}\t{c.Value}");
        }
        if (!hasAuth && !(webViewConfirmedLogin && hasRelaxedAuth))
            throw new BiliException($"尚未检测到 {label} 登录状态，请先完成网页登录。");
        return FilterDomains(string.Join('\n', lines), spec.Domains, label, current);
    }

    private static bool MatchesAny(string host, string[] domains)
    {
        foreach (var domain in domains)
            if (host == domain || host.EndsWith("." + domain, StringComparison.Ordinal)) return true;
        return false;
    }

    private static string Filter(string input, bool x, long? now) =>
        FilterDomains(input, x ? ["x.com", "twitter.com"] : ["youtube.com"], x ? "X" : "YouTube", now);

    private static string FilterDomains(string input, string[] domains, string label, long? now)
    {
        var current = now ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var rows = new List<string>();
        foreach (var line in input.Split('\n'))
        {
            var row = line.TrimEnd('\r');
            var data = row.StartsWith("#HttpOnly_", StringComparison.Ordinal) ? row[10..] : row;
            var fields = data.Split('\t');
            if (fields.Length != 7 || fields.Any(f => f.Any(char.IsControl))) continue;
            var host = fields[0].TrimStart('.').ToLowerInvariant();
            if (!MatchesAny(host, domains)) continue;
            if (fields[1] is not ("TRUE" or "FALSE") || fields[3] is not ("TRUE" or "FALSE") ||
                !fields[2].StartsWith('/') || fields[5].Length == 0 || fields[6].Length == 0 ||
                !long.TryParse(fields[4], out var expires) || expires != 0 && expires <= current) continue;
            // Normalize host-only flags to the convention MozillaCookieJar accepts.
            fields[0] = fields[1] == "TRUE" ? "." + host : host;
            rows.Add(string.Join('\t', fields));
        }
        if (rows.Count == 0) throw new BiliException($"文件中没有有效的 {label} 会话记录。");
        return "# Netscape HTTP Cookie File\n" + string.Join('\n', rows) + "\n";
    }
}
