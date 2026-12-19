using System.Net;

namespace BiliDownload.Core;

internal static class BiliMediaCdn
{
    internal const int MaxRedirects = 5;

    private static readonly string[] MirrorHosts =
        ["upos-sz-mirrorcos.bilivideo.com", "upos-sz-mirrorali.bilivideo.com", "upos-sz-mirrorhw.bilivideo.com"];

    internal static IReadOnlyList<Uri> Prioritize(string primary, IEnumerable<string> backups)
    {
        var candidates = backups.Prepend(primary).Select(address =>
            Uri.TryCreate(address?.Trim(), UriKind.Absolute, out var uri) ? SecureUri(uri) : null)
            .OfType<Uri>().DistinctBy(uri => uri.AbsoluteUri).OrderBy(Priority).ToList();
        var origin = candidates.FirstOrDefault(uri =>
            Host(uri).StartsWith("upos-", StringComparison.Ordinal) && IsBiliVideo(Host(uri)) &&
            uri.AbsolutePath.StartsWith("/upgcxcode/", StringComparison.Ordinal));
        if (origin is null) return candidates;

        var existingHosts = candidates.Select(Host).ToHashSet(StringComparer.Ordinal);
        foreach (var mirror in MirrorHosts)
        {
            if (!existingHosts.Contains(mirror)) candidates.Add(WithAuthority(origin, mirror));
        }
        return candidates;
    }

    internal static bool IsRedirect(HttpStatusCode status) => (int)status is 301 or 302 or 303 or 307 or 308;

    internal static Uri? ResolveRedirect(Uri source, Uri? location) => location != null &&
        Uri.TryCreate(source, location, out var target) ? SecureUri(target) : null;

    internal static Uri? SecureUri(Uri uri)
    {
        if (!uri.IsAbsoluteUri || uri.HostNameType is not (UriHostNameType.Dns or UriHostNameType.IPv4 or UriHostNameType.IPv6) ||
            uri.UserInfo.Length != 0 || uri.Port is <= 0 or > 65535 ||
            uri.OriginalString.Any(c => char.IsControl(c) || char.IsWhiteSpace(c) || c == '\\') ||
            !IsRemoteHost(Host(uri))) return null;
        if (uri.Scheme == Uri.UriSchemeHttps) return uri;
        return uri.Scheme == Uri.UriSchemeHttp && uri.Port == 80 ? WithAuthority(uri, uri.Host) : null;
    }

    private static bool IsRemoteHost(string host)
    {
        if (!IPAddress.TryParse(host, out var address))
            return host.Contains('.') && !host.EndsWith(".localhost", StringComparison.Ordinal) &&
                !host.EndsWith(".local", StringComparison.Ordinal) && !host.EndsWith(".internal", StringComparison.Ordinal);
        if (address.IsIPv4MappedToIPv6) address = address.MapToIPv4();
        var b = address.GetAddressBytes();
        if (b.Length == 16) return (b[0] & 0xe0) == 0x20; // IPv6 global unicast
        return b[0] is not (0 or 10 or 127 or >= 224) &&
            !(b[0] == 100 && b[1] is >= 64 and <= 127 || b[0] == 169 && b[1] == 254 ||
              b[0] == 172 && b[1] is >= 16 and <= 31 || b[0] == 192 && b[1] == 168);
    }

    private static Uri WithAuthority(Uri uri, string host) => new($"https://{host}{uri.PathAndQuery}");

    private static string Host(Uri uri) => uri.IdnHost.TrimEnd('.').ToLowerInvariant();

    private static bool IsBiliVideo(string host) => host.EndsWith(".bilivideo.com", StringComparison.Ordinal);

    private static int Priority(Uri uri)
    {
        var host = Host(uri);
        if (uri.Port != 443 || uri.HostNameType is UriHostNameType.IPv4 or UriHostNameType.IPv6 ||
            host.Contains("mcdn", StringComparison.Ordinal) || host == "szbdyd.com" ||
            host.EndsWith(".szbdyd.com", StringComparison.Ordinal) || host.StartsWith("pcdn.", StringComparison.Ordinal) ||
            host.Contains(".pcdn.", StringComparison.Ordinal)) return 3;

        var bilivideo = IsBiliVideo(host);
        var akamai = host.EndsWith(".akamaized.net", StringComparison.Ordinal);
        if ((bilivideo || akamai) && host.StartsWith("upos-", StringComparison.Ordinal) ||
            bilivideo && host.StartsWith("cn-", StringComparison.Ordinal)) return 0;
        return bilivideo || akamai || host.EndsWith(".hdslb.com", StringComparison.Ordinal) ? 1 : 2;
    }
}

public sealed class MediaTransferException : IOException
{
    internal MediaTransferException(string message, Exception? inner = null) : base(message, inner) { }
}
