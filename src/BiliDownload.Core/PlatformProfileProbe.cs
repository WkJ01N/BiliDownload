using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public static partial class PlatformProfileProbe
{
    private const string YoutubeOrigin = "https://www.youtube.com";
    private const string XOrigin = "https://x.com";
    // Public X web client bearer token used by x.com first-party web requests.
    private const string XWebBearer = "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA";
    private const string InstagramWebAppId = "936619743392459";
    private const string InstagramMobileUa = "Instagram 275.0.0.27.98 Android (33/13; 420dpi; 1080x2400; Google; Pixel 7; panther; panther; en_US; 458229258)";
    private const string BrowserUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private const string MobileBrowserUa = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    public static Dictionary<string, string> ParseNetscapeCookies(string? netscape, long? now = null)
    {
        var result = new Dictionary<string, string>(StringComparer.Ordinal);
        if (string.IsNullOrWhiteSpace(netscape)) return result;
        var current = now ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        foreach (var rawLine in netscape.Split('\n'))
        {
            var line = rawLine.TrimEnd('\r').Trim();
            if (line.Length == 0) continue;
            if (line.StartsWith("#HttpOnly_", StringComparison.OrdinalIgnoreCase))
                line = line["#HttpOnly_".Length..];
            else if (line.StartsWith('#'))
                continue;
            var cols = line.Split('\t');
            if (cols.Length < 7) continue;
            var name = cols[5].Trim();
            var value = cols[6].Trim();
            if (name.Length == 0 || value.Length == 0) continue;
            if (long.TryParse(cols[4], out var expires) && expires > 0 && expires <= current) continue;
            result[name] = value;
        }
        return result;
    }

    public static string BuildYoutubeSapisidHash(string sapisid, long unixSeconds, string origin = YoutubeOrigin, string scheme = "SAPISIDHASH")
    {
        var payload = $"{unixSeconds} {sapisid} {origin}";
        var hash = SHA1.HashData(Encoding.UTF8.GetBytes(payload));
        var hex = Convert.ToHexString(hash).ToLowerInvariant();
        return $"{scheme} {unixSeconds}_{hex}";
    }

    public static string? BuildYoutubeAuthorizationHeader(IReadOnlyDictionary<string, string> cookies, long unixSeconds, string origin = YoutubeOrigin)
    {
        var tokens = new List<string>(3);
        if (cookies.TryGetValue("SAPISID", out var sapisid) && !string.IsNullOrEmpty(sapisid))
            tokens.Add(BuildYoutubeSapisidHash(sapisid, unixSeconds, origin, "SAPISIDHASH"));
        if (cookies.TryGetValue("__Secure-1PAPISID", out var p1) && !string.IsNullOrEmpty(p1))
            tokens.Add(BuildYoutubeSapisidHash(p1, unixSeconds, origin, "SAPISID1PHASH"));
        if (cookies.TryGetValue("__Secure-3PAPISID", out var p3) && !string.IsNullOrEmpty(p3))
        {
            if (tokens.Count == 0)
                tokens.Add(BuildYoutubeSapisidHash(p3, unixSeconds, origin, "SAPISIDHASH"));
            tokens.Add(BuildYoutubeSapisidHash(p3, unixSeconds, origin, "SAPISID3PHASH"));
        }
        return tokens.Count == 0 ? null : string.Join(' ', tokens);
    }

    public static string? ParseYoutubeAccountMenuUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        var trimmed = json.TrimStart();
        if (trimmed.StartsWith(")]}'", StringComparison.Ordinal))
        {
            var nl = trimmed.IndexOf('\n');
            trimmed = nl >= 0 ? trimmed[(nl + 1)..] : trimmed[4..];
        }
        try
        {
            using var doc = JsonDocument.Parse(trimmed);
            if (TryFindProperty(doc.RootElement, "activeAccountHeaderRenderer", out var header) &&
                header.ValueKind == JsonValueKind.Object)
            {
                var accountName = ReadYoutubeText(header, "accountName");
                var handle = ReadYoutubeText(header, "channelHandle");
                var email = ReadYoutubeText(header, "email");
                var resolved = CleanUsername(accountName) ?? CleanUsername(handle) ?? CleanUsername(email);
                if (resolved != null) return resolved;
            }
            if (TryFindProperty(doc.RootElement, "googleAccountHeaderRenderer", out var googleHeader) &&
                googleHeader.ValueKind == JsonValueKind.Object)
            {
                var name = ReadYoutubeText(googleHeader, "name");
                var email = ReadYoutubeText(googleHeader, "email");
                var resolved = CleanUsername(name) ?? CleanUsername(email);
                if (resolved != null) return resolved;
            }
            if (TryFindAccountItemUsername(doc.RootElement) is { } fromAccountItem)
                return fromAccountItem;
            return null;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public static string? ParseYoutubeHtmlUsername(string? html)
    {
        if (string.IsNullOrWhiteSpace(html)) return null;
        foreach (var regex in new[]
        {
            YoutubeChannelHandleRegex(),
            YoutubeChannelHandleRunsRegex(),
            YoutubeMetadataHandleRegex(),
            YoutubeHeaderHandleRegex(),
            YoutubeAccountNameRegex(),
            YoutubeAccountNameRunsRegex(),
            YoutubePageHeaderTitleRegex(),
            YoutubePageTitleRegex(),
            YoutubeAccountBylineRegex(),
            YoutubeEmailSimpleTextRegex(),
        })
        {
            var match = regex.Match(html);
            if (!match.Success) continue;
            var decoded = DecodeJsonString(match.Groups[1].Value);
            if (CleanUsername(decoded) is { } resolved) return resolved;
        }
        return null;
    }

    public static string? NormalizeXUsername(string? raw)
    {
        var clean = CleanUsername(raw);
        if (clean == null) return null;
        var paren = XHandleInParensRegex().Match(clean);
        if (paren.Success) return "@" + paren.Groups[1].Value;
        var trimmed = clean.TrimStart('@');
        return XBareHandleRegex().IsMatch(trimmed) ? "@" + trimmed : clean;
    }

    public static string? ParseXAccountUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return null;
            return FormatHandleOnly(root.Str("screen_name"));
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public static string? ParseXHomeHtmlUsername(string? html, string? twidCookie = null)
    {
        if (string.IsNullOrWhiteSpace(html)) return null;
        var uid = ExtractXUserId(twidCookie);
        if (!string.IsNullOrEmpty(uid))
        {
            var idx = html.IndexOf($"\"{uid}\":{{", StringComparison.Ordinal);
            if (idx >= 0)
            {
                var slice = html.Substring(idx, Math.Min(4096, html.Length - idx));
                var screen = ExtractJsonField(slice, "screen_name");
                if (FormatHandleOnly(screen) is { } formatted) return formatted;
            }
        }
        var fallbackScreen = ExtractJsonField(html, "screen_name");
        return FormatHandleOnly(fallbackScreen);
    }

    public static string? ExtractXUserId(string? twidCookie)
    {
        if (string.IsNullOrWhiteSpace(twidCookie)) return null;
        var unescaped = Uri.UnescapeDataString(twidCookie);
        var match = DigitsAfterEqualsRegex().Match(unescaped);
        return match.Success ? match.Groups[1].Value : null;
    }

    public static string? ParseDouyinAccountUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return null;
            if (root.TryGetProperty("error_code", out var errCode) && errCode.ValueKind == JsonValueKind.Number && errCode.GetInt32() != 0)
                return null;
            if (root.TryGetProperty("status_code", out var statusCode) && statusCode.ValueKind == JsonValueKind.Number && statusCode.GetInt32() != 0)
                return null;
            if (root.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object)
            {
                if (data.TryGetProperty("error_code", out var dataErr) && dataErr.ValueKind == JsonValueKind.Number && dataErr.GetInt32() != 0)
                    return null;
                if (data.TryGetProperty("is_login", out var isLogin) && isLogin.ValueKind == JsonValueKind.False)
                    return null;
                if (data.TryGetProperty("not_logged_in", out var notLoggedIn) && notLoggedIn.ValueKind == JsonValueKind.Number && notLoggedIn.GetInt32() != 0)
                    return null;
                var candidate = CleanUsername(data.Str("screen_name"))
                    ?? CleanUsername(data.Str("nickname"))
                    ?? CleanUsername(data.Str("name"))
                    ?? CleanUsername(data.Str("unique_id"));
                if (candidate != null) return candidate;
            }
            if (root.TryGetProperty("user", out var user) && user.ValueKind == JsonValueKind.Object)
            {
                var candidate = CleanUsername(user.Str("nickname"))
                    ?? CleanUsername(user.Str("screen_name"))
                    ?? CleanUsername(user.Str("unique_id"));
                if (candidate != null) return candidate;
            }
            return null;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public static string? ParseDouyinHtmlUsername(string? html)
    {
        if (string.IsNullOrWhiteSpace(html)) return null;
        var titleMatch = HtmlTitleRegex().Match(html);
        if (titleMatch.Success)
        {
            var title = WebUtility.HtmlDecode(titleMatch.Groups[1].Value).Trim();
            var m = DouyinProfileTitleRegex().Match(title);
            if (m.Success && CleanUsername(m.Groups[1].Value) is { } fromTitle)
                return fromTitle;
        }
        var nameMatch = DouyinEmbeddedNicknameRegex().Match(html);
        if (nameMatch.Success)
        {
            var decoded = DecodeJsonString(nameMatch.Groups[1].Value);
            if (CleanUsername(decoded) is { } embedded) return embedded;
        }
        return null;
    }

    public static string? ParseXiaohongshuAccountUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return null;
            if (root.TryGetProperty("success", out var success) && success.ValueKind == JsonValueKind.False)
                return null;
            if (!root.TryGetProperty("data", out var data) || data.ValueKind != JsonValueKind.Object)
                return null;
            if (data.TryGetProperty("guest", out var guest) && guest.ValueKind == JsonValueKind.True)
                return null;
            return CleanUsername(data.Str("nickname")) ?? CleanUsername(data.Str("red_id"));
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public static string? ParseInstagramAccountUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return null;
            if (root.TryGetProperty("form_data", out var form) && form.ValueKind == JsonValueKind.Object)
            {
                var resolved = FormatNameAndHandle(form.Str("first_name"), form.Str("username"));
                if (resolved != null) return resolved;
            }
            var user = root.TryGetProperty("user", out var u) && u.ValueKind == JsonValueKind.Object ? u : root;
            return FormatNameAndHandle(user.Str("full_name"), user.Str("username"));
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public static string? ParseInstagramHtmlUsername(string? html)
    {
        if (string.IsNullOrWhiteSpace(html)) return null;
        var idx = html.IndexOf("PolarisViewer", StringComparison.Ordinal);
        if (idx >= 0)
        {
            var slice = html.Substring(idx, Math.Min(2048, html.Length - idx));
            var username = ExtractJsonField(slice, "username");
            var fullName = ExtractJsonField(slice, "full_name");
            if (FormatNameAndHandle(fullName, username) is { } viewer) return viewer;
        }
        var m = InstagramViewerUsernameRegex().Match(html);
        if (m.Success)
        {
            var decoded = DecodeJsonString(m.Groups[1].Value);
            if (FormatHandleOnly(decoded) is { } handle) return handle;
        }
        return null;
    }

    public static string? ExtractPixivUserId(string? phpSessionId)
    {
        if (!YoutubeCookies.IsAuthenticatedPixivSessionId(phpSessionId)) return null;
        var sep = phpSessionId!.IndexOf('_');
        return sep > 0 ? phpSessionId[..sep] : null;
    }

    public static string? ParsePixivAccountUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return null;
            if (root.TryGetProperty("error", out var err) && err.ValueKind == JsonValueKind.True)
                return null;
            if (!root.TryGetProperty("body", out var body) || body.ValueKind != JsonValueKind.Object)
                return null;
            if (body.TryGetProperty("user_status", out var status) && status.ValueKind == JsonValueKind.Object)
            {
                if (status.TryGetProperty("is_logged_in", out var loggedIn) && loggedIn.ValueKind == JsonValueKind.False)
                    return null;
                return CleanUsername(status.Str("user_name")) ?? CleanUsername(status.Str("user_account"));
            }
            return CleanUsername(body.Str("name")) ?? CleanUsername(body.Str("user_name"));
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public static string? CleanUsername(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var sb = new StringBuilder(Math.Min(raw.Length, 80));
        foreach (var ch in raw.Trim())
        {
            if (sb.Length >= 80) break;
            if (char.IsControl(ch)) continue;
            sb.Append(ch);
        }
        var clean = sb.ToString().Trim();
        if (clean.Length == 0) return null;
        if (clean.Equals("Sign in", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("登录", StringComparison.Ordinal) ||
            clean.Equals("Log in", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("Log Into Facebook", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("Facebook", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("YouTube", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("Instagram", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("TikTok", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("osu!", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("抖音", StringComparison.Ordinal) ||
            clean.Equals("小红书", StringComparison.Ordinal) ||
            clean.Equals("错误", StringComparison.Ordinal) ||
            clean.Equals("出错了", StringComparison.Ordinal) ||
            clean.Equals("发生错误", StringComparison.Ordinal) ||
            clean.Equals("Error", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("Not Found", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("Page Not Found", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("404", StringComparison.Ordinal) ||
            clean.Equals("Home", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("首页", StringComparison.Ordinal) ||
            clean.Equals("Avatar", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("Avatar image", StringComparison.OrdinalIgnoreCase) ||
            clean.Equals("头像", StringComparison.Ordinal) ||
            clean.Equals("头像图片", StringComparison.Ordinal) ||
            clean.Equals("我", StringComparison.Ordinal))
            return null;
        return clean;
    }

    private static string? FormatHandleOnly(string? rawHandle)
    {
        var handle = CleanUsername(rawHandle)?.TrimStart('@');
        return string.IsNullOrEmpty(handle) ? null : $"@{handle}";
    }

    private static string? FormatNameAndHandle(string? rawName, string? rawHandle)
    {
        var handle = CleanUsername(rawHandle)?.TrimStart('@');
        var name = CleanUsername(rawName);
        if (!string.IsNullOrEmpty(name) && !string.IsNullOrEmpty(handle))
        {
            return string.Equals(name, handle, StringComparison.OrdinalIgnoreCase)
                ? $"@{handle}"
                : $"{name} (@{handle})";
        }
        if (!string.IsNullOrEmpty(handle)) return $"@{handle}";
        return name;
    }

    public static async Task<string?> FetchYoutubeUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var auth = BuildYoutubeAuthorizationHeader(cookies, now, YoutubeOrigin);

        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(18));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(7));
            if (auth != null)
            {
                foreach (var (url, origin, clientId, clientName, clientVer) in new[]
                {
                    ("https://www.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false", YoutubeOrigin, "1", "WEB", "2.20251101.00.00"),
                    ("https://music.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false", "https://music.youtube.com", "67", "WEB_REMIX", "1.20251101.03.00"),
                })
                {
                    var reqAuth = origin == YoutubeOrigin ? auth : BuildYoutubeAuthorizationHeader(cookies, now, origin);
                    if (reqAuth == null) continue;
                    using var request = new HttpRequestMessage(HttpMethod.Post, url);
                    request.Headers.UserAgent.ParseAdd(BrowserUa);
                    request.Headers.TryAddWithoutValidation("Accept", "*/*");
                    request.Headers.TryAddWithoutValidation("Origin", origin);
                    request.Headers.TryAddWithoutValidation("Referer", origin + "/");
                    request.Headers.TryAddWithoutValidation("X-Origin", origin);
                    request.Headers.TryAddWithoutValidation("X-Goog-AuthUser", "0");
                    request.Headers.TryAddWithoutValidation("X-Youtube-Bootstrap-Logged-In", "true");
                    request.Headers.TryAddWithoutValidation("X-Youtube-Client-Name", clientId);
                    request.Headers.TryAddWithoutValidation("X-Youtube-Client-Version", clientVer);
                    request.Headers.TryAddWithoutValidation("Sec-Fetch-Site", "same-origin");
                    request.Headers.TryAddWithoutValidation("Sec-Fetch-Mode", "cors");
                    request.Headers.TryAddWithoutValidation("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
                    request.Headers.TryAddWithoutValidation("Authorization", reqAuth);
                    request.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
                    request.Content = new StringContent(
                        "{\"context\":{\"client\":{\"clientName\":\"" + clientName + "\",\"clientVersion\":\"" + clientVer + "\",\"hl\":\"zh-CN\"}}}",
                        Encoding.UTF8,
                        "application/json");

                    using var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                    if (!response.IsSuccessStatusCode) continue;
                    await response.Content.LoadIntoBufferAsync(2 * 1024 * 1024, budget.Token).ConfigureAwait(false);
                    var body = await response.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                    if (ParseYoutubeAccountMenuUsername(body) is { } parsed) return parsed;
                }
            }

            // Try lightweight account switcher JSON endpoint.
            try
            {
                using var swReq = new HttpRequestMessage(HttpMethod.Get, "https://www.youtube.com/getAccountSwitcherEndpoint");
                swReq.Headers.UserAgent.ParseAdd(BrowserUa);
                swReq.Headers.TryAddWithoutValidation("Accept", "*/*");
                swReq.Headers.TryAddWithoutValidation("Referer", YoutubeOrigin + "/");
                swReq.Headers.TryAddWithoutValidation("X-Youtube-Client-Name", "1");
                swReq.Headers.TryAddWithoutValidation("X-Youtube-Client-Version", "2.20251101.00.00");
                if (auth != null) swReq.Headers.TryAddWithoutValidation("Authorization", auth);
                swReq.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
                using var swRes = await client.SendAsync(swReq, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                if (swRes.IsSuccessStatusCode)
                {
                    await swRes.Content.LoadIntoBufferAsync(2 * 1024 * 1024, budget.Token).ConfigureAwait(false);
                    var swBody = await swRes.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                    if (ParseYoutubeAccountMenuUsername(swBody) is { } fromSwitcher) return fromSwitcher;
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
            catch (Exception) { }

            // Fallback: fetch mobile/desktop YouTube account pages with generous buffer.
            foreach (var (pageUrl, ua) in new[]
            {
                ("https://m.youtube.com/feed/you", MobileBrowserUa),
                ("https://www.youtube.com/channel_switcher?next=%2F", BrowserUa),
                ("https://www.youtube.com/feed/you", BrowserUa),
                ("https://www.youtube.com/account", BrowserUa),
            })
            {
                try
                {
                    using var htmlReq = new HttpRequestMessage(HttpMethod.Get, pageUrl);
                    htmlReq.Headers.UserAgent.ParseAdd(ua);
                    htmlReq.Headers.TryAddWithoutValidation("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                    htmlReq.Headers.TryAddWithoutValidation("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
                    htmlReq.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
                    using var htmlRes = await client.SendAsync(htmlReq, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                    if (!htmlRes.IsSuccessStatusCode) continue;
                    await htmlRes.Content.LoadIntoBufferAsync(6 * 1024 * 1024, budget.Token).ConfigureAwait(false);
                    var html = await htmlRes.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                    if (ParseYoutubeHtmlUsername(html) is { } fromHtml) return fromHtml;
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
                catch (Exception) { }
            }
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception)
        {
            return null;
        }
    }

    public static async Task<string?> FetchXUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (!cookies.TryGetValue("auth_token", out var authToken) || string.IsNullOrEmpty(authToken))
            return null;
        var ct0 = cookies.GetValueOrDefault("ct0");
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));

        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(10));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(10));
            if (!string.IsNullOrEmpty(ct0))
            {
                string[] endpoints =
                [
                    "https://x.com/i/api/1.1/account/verify_credentials.json?skip_status=true&include_entities=false",
                    "https://x.com/i/api/1.1/account/settings.json",
                    "https://api.x.com/1.1/account/verify_credentials.json?skip_status=true&include_entities=false",
                ];
                foreach (var endpoint in endpoints)
                {
                    using var request = new HttpRequestMessage(HttpMethod.Get, endpoint);
                    request.Headers.UserAgent.ParseAdd(BrowserUa);
                    request.Headers.TryAddWithoutValidation("Accept", "*/*");
                    request.Headers.TryAddWithoutValidation("Authorization", $"Bearer {XWebBearer}");
                    request.Headers.TryAddWithoutValidation("x-csrf-token", ct0);
                    request.Headers.TryAddWithoutValidation("x-twitter-auth-type", "OAuth2Session");
                    request.Headers.TryAddWithoutValidation("x-twitter-active-user", "yes");
                    request.Headers.TryAddWithoutValidation("x-twitter-client-language", "en");
                    request.Headers.TryAddWithoutValidation("Origin", XOrigin);
                    request.Headers.TryAddWithoutValidation("Referer", XOrigin + "/home");
                    request.Headers.TryAddWithoutValidation("Cookie", cookieHeader);

                    using var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                    if (!response.IsSuccessStatusCode) continue;
                    await response.Content.LoadIntoBufferAsync(512 * 1024, budget.Token).ConfigureAwait(false);
                    var body = await response.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                    if (ParseXAccountUsername(body) is { } username) return username;
                }
            }

            // Fallback: fetch x.com/home HTML and read embedded __INITIAL_STATE__ for twid user.
            using var homeReq = new HttpRequestMessage(HttpMethod.Get, "https://x.com/home");
            homeReq.Headers.UserAgent.ParseAdd(BrowserUa);
            homeReq.Headers.TryAddWithoutValidation("Accept", "text/html,application/xhtml+xml");
            homeReq.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
            using var homeRes = await client.SendAsync(homeReq, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
            if (homeRes.IsSuccessStatusCode)
            {
                await homeRes.Content.LoadIntoBufferAsync(2 * 1024 * 1024, budget.Token).ConfigureAwait(false);
                var html = await homeRes.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                return ParseXHomeHtmlUsername(html, cookies.GetValueOrDefault("twid"));
            }
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception)
        {
            return null;
        }
    }

    public static Task<string?> FetchExternalUsernameAsync(
        BridgePlatform platform,
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default) => platform switch
    {
        BridgePlatform.Douyin => FetchDouyinUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.Xiaohongshu => FetchXiaohongshuUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.Instagram => FetchInstagramUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.Pixiv => FetchPixivUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.Osu => FetchOsuUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.NicoNico => FetchNicoNicoUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.Facebook => FetchFacebookUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.TikTok => FetchTikTokUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.Twitch => FetchTwitchUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.Reddit => FetchRedditUsernameAsync(netscapeCookies, network, ct),
        BridgePlatform.Bandcamp => FetchBandcampUsernameAsync(netscapeCookies, network, ct),
        _ => Task.FromResult<string?>(null),
    };

    public static async Task<string?> FetchDouyinUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        string[] endpoints =
        [
            "https://www.douyin.com/passport/web/account/info/?aid=6383&account_sdk_source=web&device_platform=webapp",
            "https://sso.douyin.com/passport/web/account/info/?aid=6383&account_sdk_source=web",
            "https://www.douyin.com/passport/web/account/info/",
            "https://www.douyin.com/aweme/v1/web/user/profile/self/?device_platform=webapp&aid=6383",
        ];
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(10));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(10));
            foreach (var endpoint in endpoints)
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, endpoint);
                req.Headers.UserAgent.ParseAdd(BrowserUa);
                req.Headers.TryAddWithoutValidation("Accept", "application/json, text/plain, */*");
                req.Headers.TryAddWithoutValidation("Origin", "https://www.douyin.com");
                req.Headers.TryAddWithoutValidation("Referer", "https://www.douyin.com/");
                req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
                using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                if (!res.IsSuccessStatusCode) continue;
                await res.Content.LoadIntoBufferAsync(512 * 1024, budget.Token).ConfigureAwait(false);
                var body = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                if (ParseDouyinAccountUsername(body) is { } name) return name;
            }
            using var pageReq = new HttpRequestMessage(HttpMethod.Get, "https://www.douyin.com/user/self");
            pageReq.Headers.UserAgent.ParseAdd(BrowserUa);
            pageReq.Headers.TryAddWithoutValidation("Accept", "text/html,application/xhtml+xml");
            pageReq.Headers.TryAddWithoutValidation("Referer", "https://www.douyin.com/");
            pageReq.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
            using var pageRes = await client.SendAsync(pageReq, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
            if (pageRes.IsSuccessStatusCode)
            {
                await pageRes.Content.LoadIntoBufferAsync(1024 * 1024, budget.Token).ConfigureAwait(false);
                var html = await pageRes.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                if (ParseDouyinHtmlUsername(html) is { } fromHtml) return fromHtml;
            }
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    public static async Task<string?> FetchXiaohongshuUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(8));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(8));
            using var req = new HttpRequestMessage(HttpMethod.Get, "https://edith.xiaohongshu.com/api/sns/web/v2/user/me");
            req.Headers.UserAgent.ParseAdd(BrowserUa);
            req.Headers.TryAddWithoutValidation("Accept", "application/json, text/plain, */*");
            req.Headers.TryAddWithoutValidation("Origin", "https://www.xiaohongshu.com");
            req.Headers.TryAddWithoutValidation("Referer", "https://www.xiaohongshu.com/");
            req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
            using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
            if (!res.IsSuccessStatusCode) return null;
            await res.Content.LoadIntoBufferAsync(512 * 1024, budget.Token).ConfigureAwait(false);
            var body = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
            return ParseXiaohongshuAccountUsername(body);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    public static async Task<string?> FetchInstagramUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        var csrf = cookies.GetValueOrDefault("csrftoken");
        var dsUserId = cookies.GetValueOrDefault("ds_user_id");
        var endpoints = new List<(string Url, string Referer, string Ua)>
        {
            ("https://www.instagram.com/api/v1/accounts/edit/web_form_data/", "https://www.instagram.com/accounts/edit/", BrowserUa),
            ("https://www.instagram.com/api/v1/accounts/current_user/?edit=true", "https://www.instagram.com/", BrowserUa),
        };
        if (!string.IsNullOrEmpty(dsUserId) && dsUserId.All(char.IsAsciiDigit))
            endpoints.Add(($"https://i.instagram.com/api/v1/users/{dsUserId}/info/", "https://www.instagram.com/", InstagramMobileUa));

        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(10));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(10));
            foreach (var (endpoint, referer, ua) in endpoints)
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, endpoint);
                req.Headers.UserAgent.ParseAdd(ua);
                req.Headers.TryAddWithoutValidation("Accept", "*/*");
                req.Headers.TryAddWithoutValidation("x-ig-app-id", InstagramWebAppId);
                req.Headers.TryAddWithoutValidation("x-requested-with", "XMLHttpRequest");
                req.Headers.TryAddWithoutValidation("Sec-Fetch-Site", "same-origin");
                req.Headers.TryAddWithoutValidation("Sec-Fetch-Mode", "cors");
                if (!string.IsNullOrEmpty(csrf)) req.Headers.TryAddWithoutValidation("x-csrftoken", csrf);
                req.Headers.TryAddWithoutValidation("Referer", referer);
                req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
                using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                if (!res.IsSuccessStatusCode) continue;
                await res.Content.LoadIntoBufferAsync(512 * 1024, budget.Token).ConfigureAwait(false);
                var body = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                if (ParseInstagramAccountUsername(body) is { } name) return name;
            }
            using var homeReq = new HttpRequestMessage(HttpMethod.Get, "https://www.instagram.com/");
            homeReq.Headers.UserAgent.ParseAdd(BrowserUa);
            homeReq.Headers.TryAddWithoutValidation("Accept", "text/html,application/xhtml+xml");
            homeReq.Headers.TryAddWithoutValidation("Sec-Fetch-Mode", "navigate");
            homeReq.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
            using var homeRes = await client.SendAsync(homeReq, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
            if (homeRes.IsSuccessStatusCode)
            {
                await homeRes.Content.LoadIntoBufferAsync(1536 * 1024, budget.Token).ConfigureAwait(false);
                var html = await homeRes.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                if (ParseInstagramHtmlUsername(html) is { } fromHtml) return fromHtml;
            }
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    public static async Task<string?> FetchPixivUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var uid = ExtractPixivUserId(cookies.GetValueOrDefault("PHPSESSID"));
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        var endpoints = new List<string> { "https://www.pixiv.net/touch/ajax/user/self/status" };
        if (!string.IsNullOrEmpty(uid))
            endpoints.Add($"https://www.pixiv.net/ajax/user/{uid}");

        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(8));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(8));
            foreach (var endpoint in endpoints)
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, endpoint);
                req.Headers.UserAgent.ParseAdd(BrowserUa);
                req.Headers.TryAddWithoutValidation("Accept", "application/json");
                req.Headers.TryAddWithoutValidation("Referer", "https://www.pixiv.net/");
                req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
                using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                if (!res.IsSuccessStatusCode) continue;
                await res.Content.LoadIntoBufferAsync(512 * 1024, budget.Token).ConfigureAwait(false);
                var body = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                if (ParsePixivAccountUsername(body) is { } name) return name;
            }
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    public static string? ParseOsuHomeHtmlUsername(string? html)
    {
        if (string.IsNullOrWhiteSpace(html)) return null;
        foreach (var regex in new[] { OsuCurrentUserRegex(), OsuUserScriptRegex() })
        {
            var m = regex.Match(html);
            if (!m.Success) continue;
            try
            {
                using var doc = JsonDocument.Parse(WebUtility.HtmlDecode(m.Groups[1].Value));
                if (doc.RootElement.ValueKind == JsonValueKind.Object)
                {
                    var name = CleanUsername(doc.RootElement.Str("username"));
                    if (name != null) return name;
                }
            }
            catch (JsonException) { }
        }
        foreach (var attrMatch in OsuDataAttrRegex().Matches(html).Cast<Match>())
        {
            try
            {
                using var doc = JsonDocument.Parse(WebUtility.HtmlDecode(attrMatch.Groups[1].Value));
                if (doc.RootElement.ValueKind != JsonValueKind.Object) continue;
                var root = doc.RootElement;
                if (CleanUsername(root.Str("username")) is { } direct) return direct;
                if (root.TryGetProperty("current_user", out var cu) && cu.ValueKind == JsonValueKind.Object &&
                    CleanUsername(cu.Str("username")) is { } fromCu) return fromCu;
                if (root.TryGetProperty("user", out var u) && u.ValueKind == JsonValueKind.Object &&
                    CleanUsername(u.Str("username")) is { } fromUser) return fromUser;
            }
            catch (JsonException) { }
        }
        if (ParseOsuBalancedCurrentUser(html) is { } fromBalanced)
            return fromBalanced;
        var currentObjMatch = OsuCurrentUserInlineRegex().Match(html);
        if (currentObjMatch.Success)
        {
            var decoded = DecodeJsonString(currentObjMatch.Groups[1].Value);
            if (CleanUsername(decoded) is { } inlineName) return inlineName;
        }
        var titleMatch = HtmlTitleRegex().Match(html);
        if (titleMatch.Success)
        {
            if (ParseOsuPlayerTitleCandidate(WebUtility.HtmlDecode(titleMatch.Groups[1].Value).Trim()) is { } fromTitle)
                return fromTitle;
        }
        var ogMatch = OsuOgTitleRegex().Match(html);
        if (ogMatch.Success)
        {
            if (ParseOsuPlayerTitleCandidate(WebUtility.HtmlDecode(ogMatch.Groups[1].Value).Trim()) is { } fromOg)
                return fromOg;
        }
        return null;
    }

    private static string? ParseOsuPlayerTitleCandidate(string title)
    {
        var pm = OsuPlayerTitleRegex().Match(title);
        if (!pm.Success) return null;
        var candidate = pm.Groups[1].Value.Trim();
        if (candidate.Equals("home", StringComparison.OrdinalIgnoreCase) ||
            candidate.Equals("dashboard", StringComparison.OrdinalIgnoreCase) ||
            candidate.Equals("welcome", StringComparison.OrdinalIgnoreCase) ||
            candidate.Equals("beatmap listing", StringComparison.OrdinalIgnoreCase) ||
            candidate.Equals("account settings", StringComparison.OrdinalIgnoreCase))
            return null;
        return CleanUsername(candidate);
    }

    public static string? ExtractOsuUserIdFromHtml(string? html)
    {
        if (string.IsNullOrWhiteSpace(html)) return null;
        if (ExtractOsuBalancedCurrentUserId(html) is { } fromBalanced)
            return fromBalanced;
        foreach (var regex in new[]
        {
            OsuMetaUserIdRegex(),
            OsuDataUserIdRegex(),
            OsuCurrentUserIdInlineRegex(),
            OsuAvatarUserLinkRegex(),
            OsuAvatarUserLinkReverseRegex(),
        })
        {
            var m = regex.Match(html);
            if (m.Success && m.Groups[1].Value is { Length: > 0 } id && id != "0")
                return id;
        }
        return null;
    }

    private static readonly string[] OsuCurrentUserMarkers =
    [
        "var currentUser",
        "window.currentUser",
        "let currentUser",
        "const currentUser",
        "\"current_user\"",
        "\"currentUser\"",
    ];

    private static string? ParseOsuBalancedCurrentUser(string html)
    {
        foreach (var jsonObj in EnumerateJsonObjectsAfterMarkers(html, OsuCurrentUserMarkers))
        {
            try
            {
                using var doc = JsonDocument.Parse(jsonObj);
                if (doc.RootElement.ValueKind == JsonValueKind.Object &&
                    CleanUsername(doc.RootElement.Str("username")) is { } name)
                    return name;
            }
            catch (JsonException) { }
        }
        return null;
    }

    private static string? ExtractOsuBalancedCurrentUserId(string html)
    {
        foreach (var jsonObj in EnumerateJsonObjectsAfterMarkers(html, OsuCurrentUserMarkers))
        {
            try
            {
                using var doc = JsonDocument.Parse(jsonObj);
                if (doc.RootElement.ValueKind == JsonValueKind.Object &&
                    doc.RootElement.TryGetProperty("id", out var idEl))
                {
                    var id = idEl.ValueKind == JsonValueKind.Number
                        ? idEl.GetRawText()
                        : idEl.ValueKind == JsonValueKind.String ? idEl.GetString() : null;
                    if (!string.IsNullOrEmpty(id) && id != "0" && id.All(char.IsAsciiDigit))
                        return id;
                }
            }
            catch (JsonException) { }
        }
        return null;
    }

    private static IEnumerable<string> EnumerateJsonObjectsAfterMarkers(string text, string[] markers)
    {
        const int maxObjectLength = 65536;
        foreach (var marker in markers)
        {
            var searchFrom = 0;
            while (searchFrom < text.Length)
            {
                var idx = text.IndexOf(marker, searchFrom, StringComparison.Ordinal);
                if (idx < 0) break;
                searchFrom = idx + marker.Length;
                var i = searchFrom;
                while (i < text.Length && i < searchFrom + 16 && (char.IsWhiteSpace(text[i]) || text[i] is '=' or ':'))
                    i++;
                if (i >= text.Length || text[i] != '{') continue;
                var start = i;
                var depth = 0;
                var inString = false;
                var escaped = false;
                var limit = Math.Min(text.Length, start + maxObjectLength);
                for (; i < limit; i++)
                {
                    var ch = text[i];
                    if (inString)
                    {
                        if (escaped) { escaped = false; continue; }
                        if (ch == '\\') { escaped = true; continue; }
                        if (ch == '"') inString = false;
                        continue;
                    }
                    if (ch == '"') { inString = true; continue; }
                    if (ch == '{') depth++;
                    else if (ch == '}')
                    {
                        depth--;
                        if (depth == 0)
                        {
                            yield return text[start..(i + 1)];
                            searchFrom = i + 1;
                            break;
                        }
                    }
                }
            }
        }
    }

    public static string? ExtractOsuUserIdFromUrl(Uri? uri)
    {
        if (uri == null) return null;
        var m = OsuUserUrlIdRegex().Match(uri.AbsolutePath);
        return m.Success && m.Groups[1].Value != "0" ? m.Groups[1].Value : null;
    }

    public static async Task<string?> FetchOsuUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(18));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(7));
            string? discoveredUserId = null;
            foreach (var endpoint in new[]
            {
                "https://osu.ppy.sh/home",
                "https://osu.ppy.sh/home/account/edit",
                "https://osu.ppy.sh/u/me",
                "https://osu.ppy.sh/users/me",
            })
            {
                try
                {
                    using var req = new HttpRequestMessage(HttpMethod.Get, endpoint);
                    req.Headers.UserAgent.ParseAdd(BrowserUa);
                    req.Headers.TryAddWithoutValidation("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                    req.Headers.TryAddWithoutValidation("Accept-Language", "en-US,en;q=0.9");
                    req.Headers.TryAddWithoutValidation("Sec-Fetch-Dest", "document");
                    req.Headers.TryAddWithoutValidation("Sec-Fetch-Mode", "navigate");
                    req.Headers.TryAddWithoutValidation("Sec-Fetch-Site", "same-origin");
                    req.Headers.TryAddWithoutValidation("Upgrade-Insecure-Requests", "1");
                    req.Headers.TryAddWithoutValidation("Referer", "https://osu.ppy.sh/");
                    req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
                    using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                    discoveredUserId ??= ExtractOsuUserIdFromUrl(res.RequestMessage?.RequestUri);
                    if (!res.IsSuccessStatusCode) continue;
                    await res.Content.LoadIntoBufferAsync(4 * 1024 * 1024, budget.Token).ConfigureAwait(false);
                    var html = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                    if (ParseOsuHomeHtmlUsername(html) is { } name) return name;
                    discoveredUserId ??= ExtractOsuUserIdFromHtml(html);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
                catch (Exception) { }
            }
            if (!string.IsNullOrEmpty(discoveredUserId))
            {
                using var profileReq = new HttpRequestMessage(HttpMethod.Get, $"https://osu.ppy.sh/users/{discoveredUserId}");
                profileReq.Headers.UserAgent.ParseAdd(BrowserUa);
                profileReq.Headers.TryAddWithoutValidation("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                profileReq.Headers.TryAddWithoutValidation("Accept-Language", "en-US,en;q=0.9");
                profileReq.Headers.TryAddWithoutValidation("Sec-Fetch-Dest", "document");
                profileReq.Headers.TryAddWithoutValidation("Sec-Fetch-Mode", "navigate");
                profileReq.Headers.TryAddWithoutValidation("Sec-Fetch-Site", "same-origin");
                using var profileRes = await client.SendAsync(profileReq, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                if (profileRes.IsSuccessStatusCode)
                {
                    await profileRes.Content.LoadIntoBufferAsync(4 * 1024 * 1024, budget.Token).ConfigureAwait(false);
                    var html = await profileRes.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                    if (ParseOsuHomeHtmlUsername(html) is { } name) return name;
                }
            }
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    public static string? ParseNicoNicoAccountUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return null;
            if (root.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object &&
                data.TryGetProperty("user", out var user) && user.ValueKind == JsonValueKind.Object)
                return CleanUsername(user.Str("nickname"));
            return null;
        }
        catch (JsonException) { return null; }
    }

    public static async Task<string?> FetchNicoNicoUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(8));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(8));
            using var req = new HttpRequestMessage(HttpMethod.Get, "https://nvapi.nicovideo.jp/v1/users/me");
            req.Headers.UserAgent.ParseAdd(BrowserUa);
            req.Headers.TryAddWithoutValidation("X-Frontend-Id", "6");
            req.Headers.TryAddWithoutValidation("X-Frontend-Version", "0");
            req.Headers.TryAddWithoutValidation("Referer", "https://www.nicovideo.jp/");
            req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
            using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
            if (!res.IsSuccessStatusCode) return null;
            await res.Content.LoadIntoBufferAsync(512 * 1024, budget.Token).ConfigureAwait(false);
            var body = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
            return ParseNicoNicoAccountUsername(body);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    public static string? ParseFacebookHtmlUsername(string? html)
    {
        if (string.IsNullOrWhiteSpace(html)) return null;
        var idx = html.IndexOf("CurrentUserInitialData", StringComparison.Ordinal);
        if (idx >= 0)
        {
            var slice = html.Substring(idx, Math.Min(1536, html.Length - idx));
            var uid = ExtractJsonField(slice, "USER_ID");
            if (uid != "0")
            {
                var name = CleanUsername(ExtractJsonField(slice, "NAME"))
                    ?? CleanUsername(ExtractJsonField(slice, "SHORT_NAME"));
                if (name != null) return name;
            }
        }
        var actorMatch = FacebookViewerActorRegex().Match(html);
        if (actorMatch.Success)
        {
            var decoded = DecodeJsonString(actorMatch.Groups[1].Value);
            if (CleanUsername(decoded) is { } actorName) return actorName;
        }
        return null;
    }

    public static async Task<string?> FetchFacebookUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(10));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(10));
            foreach (var endpoint in new[] { "https://www.facebook.com/", "https://www.facebook.com/me" })
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, endpoint);
                req.Headers.UserAgent.ParseAdd(BrowserUa);
                req.Headers.TryAddWithoutValidation("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                req.Headers.TryAddWithoutValidation("Accept-Language", "en-US,en;q=0.9");
                req.Headers.TryAddWithoutValidation("Sec-Fetch-Dest", "document");
                req.Headers.TryAddWithoutValidation("Sec-Fetch-Mode", "navigate");
                req.Headers.TryAddWithoutValidation("Sec-Fetch-Site", "none");
                req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
                using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
                if (!res.IsSuccessStatusCode) continue;
                await res.Content.LoadIntoBufferAsync(2 * 1024 * 1024, budget.Token).ConfigureAwait(false);
                var html = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
                if (ParseFacebookHtmlUsername(html) is { } name) return name;
            }
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    public static async Task<string?> FetchTikTokUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(8));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(8));
            using var req = new HttpRequestMessage(HttpMethod.Get, "https://www.tiktok.com/passport/web/account/info/");
            req.Headers.UserAgent.ParseAdd(BrowserUa);
            req.Headers.TryAddWithoutValidation("Accept", "application/json, text/plain, */*");
            req.Headers.TryAddWithoutValidation("Referer", "https://www.tiktok.com/");
            req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
            using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
            if (!res.IsSuccessStatusCode) return null;
            await res.Content.LoadIntoBufferAsync(512 * 1024, budget.Token).ConfigureAwait(false);
            var body = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(body);
            if (doc.RootElement.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object)
            {
                if (data.TryGetProperty("error_code", out var err) && err.ValueKind == JsonValueKind.Number && err.GetInt32() != 0)
                    return null;
                return FormatNameAndHandle(data.Str("screen_name"), data.Str("username"));
            }
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    public static string? ParseTwitchUserCookie(string? twilightUserCookie, string? loginCookie)
    {
        if (!string.IsNullOrWhiteSpace(twilightUserCookie))
        {
            try
            {
                var decoded = Uri.UnescapeDataString(twilightUserCookie);
                using var doc = JsonDocument.Parse(decoded);
                if (doc.RootElement.ValueKind == JsonValueKind.Object)
                {
                    var formatted = FormatNameAndHandle(doc.RootElement.Str("displayName"), doc.RootElement.Str("login"));
                    if (formatted != null) return formatted;
                }
            }
            catch { }
        }
        return CleanUsername(loginCookie);
    }

    public static async Task<string?> FetchTwitchUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        if (ParseTwitchUserCookie(cookies.GetValueOrDefault("twilight-user"), cookies.GetValueOrDefault("login")) is { } fromCookie)
            return fromCookie;
        if (!cookies.TryGetValue("auth-token", out var token) || string.IsNullOrEmpty(token)) return null;
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(8));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(8));
            using var req = new HttpRequestMessage(HttpMethod.Post, "https://gql.twitch.tv/gql");
            req.Headers.UserAgent.ParseAdd(BrowserUa);
            req.Headers.TryAddWithoutValidation("Client-Id", "kimne78kx3ncx6brgo4mv6wki5h1ko");
            req.Headers.TryAddWithoutValidation("Authorization", $"OAuth {token}");
            req.Content = new StringContent("""{"query":"{ currentUser { displayName login } }"}""", Encoding.UTF8, "application/json");
            using var res = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, budget.Token).ConfigureAwait(false);
            if (!res.IsSuccessStatusCode) return null;
            await res.Content.LoadIntoBufferAsync(256 * 1024, budget.Token).ConfigureAwait(false);
            var body = await res.Content.ReadAsStringAsync(budget.Token).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(body);
            if (doc.RootElement.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object &&
                data.TryGetProperty("currentUser", out var user) && user.ValueKind == JsonValueKind.Object)
                return FormatNameAndHandle(user.Str("displayName"), user.Str("login"));
            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception) { return null; }
    }

    private static HttpClient CreateClient(Func<NetworkSettings>? network, TimeSpan timeout) =>
        new(NetworkSettings.CreateHandler(
            network,
            useCookies: false,
            allowAutoRedirect: true,
            decompression: DecompressionMethods.All))
        { Timeout = timeout };

    private static string? TryFindAccountItemUsername(JsonElement root)
    {
        string? fallback = null;
        void Walk(JsonElement element, ref string? selected)
        {
            if (selected != null) return;
            if (element.ValueKind == JsonValueKind.Object)
            {
                foreach (var prop in element.EnumerateObject())
                {
                    if (prop.Name == "accountItemRenderer" && prop.Value.ValueKind == JsonValueKind.Object)
                    {
                        var item = prop.Value;
                        var resolved = CleanUsername(ReadYoutubeText(item, "accountName"))
                            ?? CleanUsername(ReadYoutubeText(item, "channelHandle"))
                            ?? CleanUsername(ReadYoutubeText(item, "accountByline"));
                        if (resolved != null)
                        {
                            if (item.TryGetProperty("isSelected", out var sel) && sel.ValueKind == JsonValueKind.True)
                            {
                                selected = resolved;
                                return;
                            }
                            fallback ??= resolved;
                        }
                    }
                    else
                    {
                        Walk(prop.Value, ref selected);
                        if (selected != null) return;
                    }
                }
            }
            else if (element.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in element.EnumerateArray())
                {
                    Walk(item, ref selected);
                    if (selected != null) return;
                }
            }
        }
        string? picked = null;
        Walk(root, ref picked);
        return picked ?? fallback;
    }

    private static bool TryFindProperty(JsonElement element, string propertyName, out JsonElement found)
    {
        if (element.ValueKind == JsonValueKind.Object)
        {
            foreach (var prop in element.EnumerateObject())
            {
                if (prop.Name == propertyName)
                {
                    found = prop.Value;
                    return true;
                }
                if (TryFindProperty(prop.Value, propertyName, out found)) return true;
            }
        }
        else if (element.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in element.EnumerateArray())
            {
                if (TryFindProperty(item, propertyName, out found)) return true;
            }
        }
        found = default;
        return false;
    }

    private static string? ReadYoutubeText(JsonElement parent, string propertyName)
    {
        if (!parent.TryGetProperty(propertyName, out var el) || el.ValueKind != JsonValueKind.Object)
            return null;
        var simple = el.Str("simpleText");
        if (!string.IsNullOrWhiteSpace(simple)) return simple;
        if (el.TryGetProperty("runs", out var runs) && runs.ValueKind == JsonValueKind.Array)
        {
            var sb = new StringBuilder();
            foreach (var run in runs.EnumerateArray())
                sb.Append(run.Str("text"));
            if (sb.Length > 0) return sb.ToString();
        }
        return null;
    }

    private static string? ExtractJsonField(string text, string fieldName)
    {
        var token = $"\"{fieldName}\":\"";
        var start = text.IndexOf(token, StringComparison.Ordinal);
        if (start < 0) return null;
        start += token.Length;
        var sb = new StringBuilder();
        var escaped = false;
        for (var i = start; i < text.Length && i < start + 256; i++)
        {
            var ch = text[i];
            if (escaped)
            {
                sb.Append('\\').Append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\') { escaped = true; continue; }
            if (ch == '"') break;
            sb.Append(ch);
        }
        return DecodeJsonString(sb.ToString());
    }

    private static string? DecodeJsonString(string raw)
    {
        try { return JsonSerializer.Deserialize<string>($"\"{raw}\""); }
        catch (JsonException) { return raw; }
    }

    [GeneratedRegex("\"channelHandle\":\\{\"simpleText\":\"((?:\\\\.|[^\"\\\\])*)\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeChannelHandleRegex();

    [GeneratedRegex("\"channelHandle\":\\{\"runs\":\\[\\{\"text\":\"((?:\\\\.|[^\"\\\\])*)\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeChannelHandleRunsRegex();

    [GeneratedRegex("\"accountName\":\\{\"simpleText\":\"((?:\\\\.|[^\"\\\\])*)\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeAccountNameRegex();

    [GeneratedRegex("\"accountName\":\\{\"runs\":\\[\\{\"text\":\"((?:\\\\.|[^\"\\\\])*)\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeAccountNameRunsRegex();

    [GeneratedRegex("\"handle\":\\{\"content\":\"(@(?:\\\\.|[^\"\\\\])+)\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeHeaderHandleRegex();

    [GeneratedRegex("\"metadataParts\":\\[\\{\"text\":\\{\"content\":\"(@(?:\\\\.|[^\"\\\\])+)\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeMetadataHandleRegex();

    [GeneratedRegex("\"pageHeaderViewModel\":\\{\"pageTitle\":\"((?:\\\\.|[^\"\\\\]){1,80})\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubePageTitleRegex();

    [GeneratedRegex("\"pageHeaderViewModel\":\\{[\\s\\S]{0,600}?\"dynamicTextViewModel\":\\{\"text\":\\{\"content\":\"((?:\\\\.|[^\"\\\\]){1,80})\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubePageHeaderTitleRegex();

    [GeneratedRegex("\"accountByline\":\\{\"simpleText\":\"((?:\\\\.|[^\"\\\\]){1,80})\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeAccountBylineRegex();

    [GeneratedRegex("\"email\":\\{\"simpleText\":\"((?:\\\\.|[^\"\\\\]){3,80}@[^\"\\\\]{2,80})\"", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeEmailSimpleTextRegex();

    [GeneratedRegex("\\(@([A-Za-z0-9_]{1,32})\\)$", RegexOptions.CultureInvariant)]
    private static partial Regex XHandleInParensRegex();

    [GeneratedRegex("^[A-Za-z0-9_]{1,32}$", RegexOptions.CultureInvariant)]
    private static partial Regex XBareHandleRegex();

    [GeneratedRegex("^(.+?)的(?:抖音|主页)\\s*[-–—]\\s*抖音$", RegexOptions.CultureInvariant)]
    private static partial Regex DouyinProfileTitleRegex();

    [GeneratedRegex("\"(?:screen_name|nickname)\":\"((?:\\\\.|[^\"\\\\]){1,60})\"", RegexOptions.CultureInvariant)]
    private static partial Regex DouyinEmbeddedNicknameRegex();

    [GeneratedRegex("\"viewer\":\\{[^\\}]{0,500}\"username\":\"((?:\\\\.|[^\"\\\\]){1,40})\"", RegexOptions.CultureInvariant)]
    private static partial Regex InstagramViewerUsernameRegex();

    [GeneratedRegex("=(\\d{4,})", RegexOptions.CultureInvariant)]
    private static partial Regex DigitsAfterEqualsRegex();

    [GeneratedRegex("<script[^>]+id=[\"']json-current-user[\"'][^>]*>(.*?)</script>", RegexOptions.IgnoreCase | RegexOptions.Singleline | RegexOptions.CultureInvariant)]
    private static partial Regex OsuCurrentUserRegex();

    [GeneratedRegex("<script[^>]+id=[\"']json-user[\"'][^>]*>(.*?)</script>", RegexOptions.IgnoreCase | RegexOptions.Singleline | RegexOptions.CultureInvariant)]
    private static partial Regex OsuUserScriptRegex();

    [GeneratedRegex("data-(?:current-user|initial-data)=[\"']([^\"']+)[\"']", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex OsuDataAttrRegex();

    [GeneratedRegex("(?:current_user|currentUser)[\"'\\s:=]+\\{[^\\}]{0,500}\"username\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\]){1,40})\"", RegexOptions.CultureInvariant)]
    private static partial Regex OsuCurrentUserInlineRegex();

    [GeneratedRegex("^(.+?)\\s*[·•|\\-]\\s*(?:player info|玩家信息|玩家資訊|プレイヤー情報)(?:\\s*\\|\\s*osu!)?$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex OsuPlayerTitleRegex();

    [GeneratedRegex("<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex OsuOgTitleRegex();

    [GeneratedRegex("<meta[^>]+name=[\"']current-user-id[\"'][^>]+content=[\"'](\\d+)[\"']", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex OsuMetaUserIdRegex();

    [GeneratedRegex("data-user-id=[\"'](\\d+)[\"']", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex OsuDataUserIdRegex();

    [GeneratedRegex("(?:current_user|currentUser)[\"'\\s:=]+\\{[^\\}]{0,300}\"id\"\\s*:\\s*(\\d+)", RegexOptions.CultureInvariant)]
    private static partial Regex OsuCurrentUserIdInlineRegex();

    [GeneratedRegex("js-current-user-avatar[^>]{0,200}users/(\\d+)", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex OsuAvatarUserLinkRegex();

    [GeneratedRegex("users/(\\d+)[^>]{0,200}js-current-user-avatar", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex OsuAvatarUserLinkReverseRegex();

    [GeneratedRegex("^/users/(\\d+)(?:/|$)", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex OsuUserUrlIdRegex();

    [GeneratedRegex("\"viewer\"\\s*:\\s*\\{\\s*\"actor\"\\s*:\\s*\\{[^\\}]{0,400}\"name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\]){1,80})\"", RegexOptions.CultureInvariant)]
    private static partial Regex FacebookViewerActorRegex();

    public static async Task<string?> FetchRedditUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(8));
            using var req = new HttpRequestMessage(HttpMethod.Get, "https://old.reddit.com/api/me.json");
            req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
            req.Headers.TryAddWithoutValidation("User-Agent", "BiliDownload/0.6 (+https://github.com/WkJ01N/BiliDownload)");
            req.Headers.TryAddWithoutValidation("Accept", "application/json");
            using var resp = await client.SendAsync(req, ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return null;
            var body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            return ParseRedditMeJsonUsername(body);
        }
        catch (Exception)
        {
            return null;
        }
    }

    public static string? ParseRedditMeJsonUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try
        {
            using var doc = System.Text.Json.JsonDocument.Parse(json);
            var target = doc.RootElement.TryGetProperty("data", out var data) && data.ValueKind == System.Text.Json.JsonValueKind.Object
                ? data
                : doc.RootElement;
            if (target.ValueKind == System.Text.Json.JsonValueKind.Object
                && target.TryGetProperty("name", out var nameEl) && nameEl.ValueKind == System.Text.Json.JsonValueKind.String)
            {
                var name = CleanUsername(nameEl.GetString());
                if (!string.IsNullOrWhiteSpace(name))
                    return name.StartsWith("u/", StringComparison.OrdinalIgnoreCase) ? name : "u/" + name;
            }
        }
        catch (Exception) { }
        return null;
    }

    public static async Task<string?> FetchBandcampUsernameAsync(
        string netscapeCookies,
        Func<NetworkSettings>? network = null,
        CancellationToken ct = default)
    {
        var cookies = ParseNetscapeCookies(netscapeCookies);
        if (cookies.Count == 0) return null;
        var cookieHeader = string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}"));
        try
        {
            using var client = CreateClient(network, TimeSpan.FromSeconds(8));
            using var req = new HttpRequestMessage(HttpMethod.Get, "https://bandcamp.com/api/fan/2/collection_summary");
            req.Headers.TryAddWithoutValidation("User-Agent", BrowserUa);
            req.Headers.TryAddWithoutValidation("Accept", "application/json");
            req.Headers.TryAddWithoutValidation("Referer", "https://bandcamp.com/");
            req.Headers.TryAddWithoutValidation("Cookie", cookieHeader);
            using var resp = await client.SendAsync(req, ct).ConfigureAwait(false);
            if (resp.IsSuccessStatusCode)
            {
                var body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
                var parsed = ParseBandcampCollectionSummaryUsername(body);
                if (!string.IsNullOrWhiteSpace(parsed)) return parsed;
            }
        }
        catch (Exception) { }
        return null;
    }

    public static string? ParseBandcampCollectionSummaryUsername(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try
        {
            using var doc = System.Text.Json.JsonDocument.Parse(json);
            var target = doc.RootElement.TryGetProperty("collection_summary", out var summary) &&
                summary.ValueKind == System.Text.Json.JsonValueKind.Object
                ? summary
                : doc.RootElement;
            if (target.ValueKind == System.Text.Json.JsonValueKind.Object)
            {
                if (target.TryGetProperty("username", out var u) && u.ValueKind == System.Text.Json.JsonValueKind.String)
                {
                    var name = CleanUsername(u.GetString());
                    if (!string.IsNullOrWhiteSpace(name)) return name;
                }
                if (target.TryGetProperty("name", out var n) && n.ValueKind == System.Text.Json.JsonValueKind.String)
                {
                    var name = CleanUsername(n.GetString());
                    if (!string.IsNullOrWhiteSpace(name)) return name;
                }
                if (target.TryGetProperty("url", out var urlEl) && urlEl.ValueKind == System.Text.Json.JsonValueKind.String &&
                    Uri.TryCreate(urlEl.GetString(), UriKind.Absolute, out var uri))
                {
                    var seg = uri.AbsolutePath.Trim('/').Split('/')[0];
                    var name = CleanUsername(seg);
                    if (!string.IsNullOrWhiteSpace(name)) return name;
                }
            }
        }
        catch (Exception) { }
        return null;
    }

    [GeneratedRegex("<title[^>]*>(.*?)</title>", RegexOptions.IgnoreCase | RegexOptions.Singleline | RegexOptions.CultureInvariant)]
    private static partial Regex HtmlTitleRegex();
}
