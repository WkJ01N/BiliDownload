using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public static partial class AppDiagnosticsLog
{
    private const int MaxLines = 1500;
    private static readonly object Sync = new();
    private static readonly Queue<string> Lines = new(256);

    [GeneratedRegex(@"(?i)(cookie|sessdata|bili_jct|music_u|auth_token|reddit_session|token_v2|phpsessid|sessionid|authorization|bearer|password|token)\s*[:=]\s*[^\s,;'\""&}]+")]
    private static partial Regex SecretPattern();

    [GeneratedRegex(@"cookieNames=\[[^\]]*\]")]
    private static partial Regex CookieNamesPattern();

    [GeneratedRegex(@"username=[^\s,;)]+")]
    private static partial Regex UsernamePattern();

    [GeneratedRegex(@"device=[^)]+")]
    private static partial Regex DevicePattern();

    [GeneratedRegex(@"(https?|socks5h?)://[^/\s@]+@")]
    private static partial Regex UrlCredsPattern();

    [GeneratedRegex(@"\b(?:\d{1,3}\.){3}\d{1,3}\b")]
    private static partial Regex Ipv4Pattern();

    [GeneratedRegex(@"(?:[A-Za-z]:\\[^\s,;'\""()]+|/(?:storage|data|sdcard|Users|home)/[^\s,;'\""()]+)")]
    private static partial Regex PathPattern();

    public static void Info(string tag, string message) => Append("I", tag, message);
    public static void Warn(string tag, string message) => Append("W", tag, message);
    public static void Error(string tag, string message, Exception? ex = null)
    {
        var suffix = ex == null ? "" : $" | {ex.GetType().Name}: {ex.Message}";
        Append("E", tag, message + suffix);
    }

    public static int Count { get { lock (Sync) return Lines.Count; } }

    public static void Clear()
    {
        lock (Sync)
        {
            Lines.Clear();
            AppendLocked("I", "Log", "已清空运行日志");
        }
    }

    public static string ExportText(bool desensitized = false)
    {
        string raw;
        lock (Sync)
        {
            if (Lines.Count == 0) return "（暂无运行日志）";
            raw = string.Join(Environment.NewLine, Lines);
        }
        return desensitized ? Desensitize(raw) : raw;
    }

    private static void Append(string level, string tag, string rawMessage)
    {
        lock (Sync) AppendLocked(level, tag, rawMessage);
    }

    private static void AppendLocked(string level, string tag, string rawMessage)
    {
        var clean = NormalizeLine(rawMessage);
        var ts = DateTime.Now.ToString("HH:mm:ss.fff");
        if (Lines.Count >= MaxLines) Lines.Dequeue();
        Lines.Enqueue($"{ts} [{level}/{tag}] {clean}");
    }

    private static string NormalizeLine(string raw)
    {
        var single = raw.Replace('\r', ' ').Replace('\n', ' ').Trim();
        return single.Length > 600 ? single[..600] : single;
    }

    public static string Desensitize(string text)
    {
        var output = SecretPattern().Replace(text, m => $"{m.Groups[1].Value}=<redacted>");
        output = CookieNamesPattern().Replace(output, m =>
        {
            var inner = m.Value["cookieNames=[".Length..^1];
            var count = inner.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).Length;
            return $"cookieNames=[<{count} items>]";
        });
        output = UsernamePattern().Replace(output, "username=<redacted>");
        output = DevicePattern().Replace(output, "device=<redacted>");
        output = UrlCredsPattern().Replace(output, m => $"{m.Groups[1].Value}://<redacted>@");
        output = Ipv4Pattern().Replace(output, "<ip>");
        output = PathPattern().Replace(output, "<path>");
        return output;
    }

    internal static string Sanitize(string raw) => Desensitize(NormalizeLine(raw));
}
