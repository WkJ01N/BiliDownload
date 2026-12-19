using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public enum BridgePlatform { SoundCloud, Douyin, Xiaohongshu }

public sealed partial record ExternalMediaLink(BridgePlatform Platform, string Canonical, bool IsShort = false, string? SourceUrl = null)
{
    public bool AudioOnly => Platform == BridgePlatform.SoundCloud;
    public string WirePlatform => WireName(Platform);
    public string RequestUrl => SourceUrl ?? Canonical;

    public static string Label(BridgePlatform platform) => platform switch
    {
        BridgePlatform.SoundCloud => "SoundCloud",
        BridgePlatform.Douyin => "抖音",
        BridgePlatform.Xiaohongshu => "小红书",
        _ => "媒体"
    };

    internal static string WireName(BridgePlatform platform) => platform switch
    {
        BridgePlatform.SoundCloud => "soundcloud",
        BridgePlatform.Douyin => "douyin",
        BridgePlatform.Xiaohongshu => "xiaohongshu",
        _ => throw new ArgumentOutOfRangeException(nameof(platform))
    };

    internal static BridgePlatform? FromWire(string? platform) => platform switch
    {
        "soundcloud" => BridgePlatform.SoundCloud,
        "douyin" => BridgePlatform.Douyin,
        "xiaohongshu" => BridgePlatform.Xiaohongshu,
        _ => null
    };

    public static ExternalMediaLink? Parse(string? value) =>
        value is { Length: > 0 and <= 2048 } && Uri.TryCreate(value, UriKind.Absolute, out var uri) ? Parse(uri) : null;

    public static ExternalMediaLink? Parse(Uri uri)
    {
        if (!uri.IsAbsoluteUri || uri.Scheme is not ("http" or "https") || !uri.IsDefaultPort || uri.UserInfo.Length > 0 ||
            uri.OriginalString.Length > 2048 || uri.OriginalString.Any(c => char.IsWhiteSpace(c) || char.IsControl(c) || c == '\\')) return null;

        var path = uri.AbsolutePath.TrimEnd('/');
        return uri.IdnHost switch
        {
            "soundcloud.com" or "www.soundcloud.com" or "m.soundcloud.com" when SoundCloudTrack().IsMatch(path) =>
                new(BridgePlatform.SoundCloud, "https://soundcloud.com" + path),
            "on.soundcloud.com" when ShortToken().IsMatch(path) =>
                new(BridgePlatform.SoundCloud, "https://on.soundcloud.com" + path, true),
            "www.douyin.com" or "douyin.com" when DouyinVideo().IsMatch(path) =>
                new(BridgePlatform.Douyin, "https://www.douyin.com" + path),
            "v.douyin.com" when ShortToken().IsMatch(path) =>
                new(BridgePlatform.Douyin, "https://v.douyin.com" + path, true),
            "www.xiaohongshu.com" or "xiaohongshu.com" when XiaohongshuNote().Match(path) is { Success: true } note =>
                Xiaohongshu(uri, note.Groups[1].Value.ToLowerInvariant()),
            "xhslink.com" or "www.xhslink.com" when XiaohongshuShort().IsMatch(path) =>
                new(BridgePlatform.Xiaohongshu, "https://xhslink.com" + path, true),
            _ => null
        };
    }

    private static ExternalMediaLink Xiaohongshu(Uri uri, string id)
    {
        var canonical = "https://www.xiaohongshu.com/explore/" + id;
        string? token = null;
        foreach (var pair in uri.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var parts = pair.Split('=', 2);
            if (Uri.UnescapeDataString(parts[0]) != "xsec_token") continue;
            if (token != null || parts.Length != 2) return new(BridgePlatform.Xiaohongshu, canonical);
            token = Uri.UnescapeDataString(parts[1]);
            if (!XsecToken().IsMatch(token)) return new(BridgePlatform.Xiaohongshu, canonical);
        }
        // XsecToken permits only URL-safe characters and trailing padding. Keep the same
        // request spelling as Android and the bridge while the public URL stays token-free.
        return new(BridgePlatform.Xiaohongshu, canonical, SourceUrl: token == null ? null :
            canonical + "?xsec_token=" + token);
    }

    [GeneratedRegex(@"\A/[A-Za-z0-9_-]{1,128}/[A-Za-z0-9_-]{1,128}\z", RegexOptions.CultureInvariant)]
    private static partial Regex SoundCloudTrack();
    [GeneratedRegex(@"\A/[A-Za-z0-9_-]{1,64}\z", RegexOptions.CultureInvariant)]
    private static partial Regex ShortToken();
    [GeneratedRegex(@"\A/video/[1-9][0-9]{0,19}\z", RegexOptions.CultureInvariant)]
    private static partial Regex DouyinVideo();
    [GeneratedRegex(@"\A/(?:explore|discovery/item)/([A-Fa-f0-9]{24})\z", RegexOptions.CultureInvariant)]
    private static partial Regex XiaohongshuNote();
    [GeneratedRegex(@"\A/(?:[aomn]/)?[A-Za-z0-9_-]{1,64}\z", RegexOptions.CultureInvariant)]
    private static partial Regex XiaohongshuShort();
    [GeneratedRegex(@"\A[A-Za-z0-9_-]{1,512}={0,2}\z", RegexOptions.CultureInvariant)]
    private static partial Regex XsecToken();
}
