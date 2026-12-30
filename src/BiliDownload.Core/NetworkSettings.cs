using System.Net;
using System.Net.Sockets;
using System.Text.Json.Serialization;

namespace BiliDownload.Core;

public enum ProxyMode { System, Disabled, Custom }

public enum ProxyRoutingMode { All, OverseasOnly }

public sealed record ProxyPreset(
    string Name,
    ProxyMode Mode = ProxyMode.Custom,
    string ProxyAddress = "",
    ProxyRoutingMode RoutingMode = ProxyRoutingMode.All,
    string NeteaseRealIp = "");

public enum ResolvedRouteKind { System, Direct, DomesticDirect, Custom, PlatformOverride, PlatformDirect }

public sealed record ResolvedProxyRoute(ResolvedRouteKind Kind, string ProxyAddress = "", string? PlatformKey = null)
{
    public string Label => Kind switch
    {
        ResolvedRouteKind.PlatformOverride => "独立代理",
        ResolvedRouteKind.PlatformDirect => "独立直连",
        ResolvedRouteKind.DomesticDirect => "国内直连",
        ResolvedRouteKind.Custom => "全局代理",
        ResolvedRouteKind.Direct => "直连",
        _ => "系统代理",
    };
}

public sealed record NetworkSettings(
    ProxyMode Mode = ProxyMode.System,
    string ProxyAddress = "",
    string NeteaseRealIp = "",
    ProxyRoutingMode RoutingMode = ProxyRoutingMode.All,
    IReadOnlyDictionary<string, string>? PlatformProxies = null,
    bool PreferIpv4 = false,
    int ConnectTimeoutSeconds = 12,
    int RetryCount = 2,
    IReadOnlyList<ProxyPreset>? Presets = null)
{
    private const string InvalidProxyAddress = "代理地址须为 http://、socks5:// 或 socks5h://，可选用户名密码（如 http://user:pass@127.0.0.1:7890）。";
    public const int DefaultConnectTimeoutSeconds = 12;
    public const int MinConnectTimeoutSeconds = 1;
    public const int SliderMinConnectTimeoutSeconds = 5;
    public const int SliderMaxConnectTimeoutSeconds = 60;
    public const int MaxConnectTimeoutSeconds = 600;
    public const int DefaultRetryCount = 2;
    public const int SliderMaxRetryCount = 5;
    public const int MaxRetryCount = 50;
    public const int MaxPresets = 12;
    public const string DirectOverrideValue = "direct";

    public static NetworkSettings Default { get; } = new();

    public static readonly IReadOnlyList<(string Key, string Label)> ConfigurablePlatforms =
    [
        ("instagram", "Instagram"),
        ("pixiv", "Pixiv"),
        ("youtube", "YouTube"),
        ("x", "X"),
        ("osu", "osu!"),
        ("tiktok", "TikTok"),
        ("twitch", "Twitch"),
        ("niconico", "NicoNico"),
        ("facebook", "Facebook"),
        ("soundcloud", "SoundCloud"),
        ("reddit", "Reddit"),
        ("vimeo", "Vimeo"),
        ("bandcamp", "Bandcamp"),
        ("bilibili", "Bilibili"),
        ("netease", "网易云"),
        ("douyin", "抖音"),
        ("xiaohongshu", "小红书"),
    ];

    private static readonly HashSet<string> ValidPlatformKeys =
        ConfigurablePlatforms.Select(p => p.Key).ToHashSet(StringComparer.OrdinalIgnoreCase);

    private static readonly HashSet<string> DomesticPlatformKeys =
        new(StringComparer.OrdinalIgnoreCase) { "bilibili", "netease", "douyin", "xiaohongshu" };

    [JsonIgnore]
    public int EffectiveConnectTimeoutSeconds => NormalizeConnectTimeout(ConnectTimeoutSeconds);

    [JsonIgnore]
    public int EffectiveRetryCount => NormalizeRetryCount(RetryCount);

    public static int NormalizeConnectTimeout(int seconds) =>
        seconds <= 0 ? DefaultConnectTimeoutSeconds : Math.Clamp(seconds, MinConnectTimeoutSeconds, MaxConnectTimeoutSeconds);

    public static int NormalizeRetryCount(int retries) =>
        Math.Clamp(retries, 0, MaxRetryCount);

    public static string? ResolvePlatformForHost(string? host)
    {
        if (string.IsNullOrWhiteSpace(host)) return null;
        var h = host.Trim().TrimEnd('.').ToLowerInvariant();
        static bool Match(string hostName, string suffix) =>
            hostName == suffix || hostName.EndsWith("." + suffix, StringComparison.Ordinal);

        if (Match(h, "bilibili.com") || Match(h, "bilivideo.com") || Match(h, "bilivideo.cn") ||
            Match(h, "b23.tv") || Match(h, "hdslb.com") || Match(h, "acgvideo.com"))
            return "bilibili";
        if (Match(h, "music.163.com") || Match(h, "163.com") || Match(h, "126.net") || Match(h, "163cn.tv"))
            return "netease";
        if (Match(h, "douyin.com") || Match(h, "iesdouyin.com") || Match(h, "douyinpic.com") ||
            Match(h, "douyinvod.com") || Match(h, "douyincdn.com") || Match(h, "bytedance.com") ||
            Match(h, "byteimg.com") || Match(h, "snssdk.com"))
            return "douyin";
        if (Match(h, "xiaohongshu.com") || Match(h, "xhscdn.com") || Match(h, "xhslink.com"))
            return "xiaohongshu";
        if (Match(h, "youtube.com") || Match(h, "youtu.be") || Match(h, "googlevideo.com") ||
            Match(h, "ytimg.com") || Match(h, "ggpht.com"))
            return "youtube";
        if (Match(h, "x.com") || Match(h, "twitter.com") || Match(h, "twimg.com") || Match(h, "t.co"))
            return "x";
        if (Match(h, "instagram.com") || Match(h, "cdninstagram.com"))
            return "instagram";
        if (Match(h, "pixiv.net") || Match(h, "pximg.net") || Match(h, "pixiv.org"))
            return "pixiv";
        if (Match(h, "osu.ppy.sh") || Match(h, "ppy.sh") || Match(h, "catboy.best") || Match(h, "nerinyan.moe"))
            return "osu";
        if (Match(h, "tiktok.com") || Match(h, "tiktokcdn.com") || Match(h, "tiktokv.com") || Match(h, "musical.ly"))
            return "tiktok";
        if (Match(h, "twitch.tv") || Match(h, "ttvnw.net") || Match(h, "jtvnw.net"))
            return "twitch";
        if (Match(h, "nicovideo.jp") || Match(h, "nimg.jp") || Match(h, "dmc.nico") || Match(h, "nico.ms"))
            return "niconico";
        if (Match(h, "facebook.com") || Match(h, "fb.watch") || Match(h, "fbcdn.net"))
            return "facebook";
        if (Match(h, "soundcloud.com") || Match(h, "sndcdn.com"))
            return "soundcloud";
        if (Match(h, "reddit.com") || Match(h, "redd.it") || Match(h, "redditmedia.com") || Match(h, "redditstatic.com"))
            return "reddit";
        if (Match(h, "vimeo.com") || Match(h, "vimeocdn.com"))
            return "vimeo";
        if (Match(h, "bandcamp.com") || Match(h, "bcbits.com"))
            return "bandcamp";
        return null;
    }

    public static bool IsDomesticPlatform(string? platformKey) =>
        !string.IsNullOrEmpty(platformKey) && DomesticPlatformKeys.Contains(platformKey);

    public ResolvedProxyRoute ResolveRoute(Uri destination)
    {
        var platform = ResolvePlatformForHost(destination.Host);
        if (platform != null && PlatformProxies != null && PlatformProxies.TryGetValue(platform, out var rawOverride) &&
            !string.IsNullOrWhiteSpace(rawOverride))
        {
            var trimmed = rawOverride.Trim();
            if (trimmed.Equals(DirectOverrideValue, StringComparison.OrdinalIgnoreCase))
                return new(ResolvedRouteKind.PlatformDirect, "", platform);
            if (ParseProxy(trimmed) is { } parsedOverride)
                return new(ResolvedRouteKind.PlatformOverride, FormatProxy(parsedOverride), platform);
        }

        if (RoutingMode == ProxyRoutingMode.OverseasOnly && IsDomesticPlatform(platform))
            return new(ResolvedRouteKind.DomesticDirect, "", platform);

        if (Mode == ProxyMode.Disabled)
            return new(ResolvedRouteKind.Direct, "", platform);

        if (Mode == ProxyMode.Custom)
        {
            var formatted = ValidateProxyAddress(ProxyAddress);
            return new(ResolvedRouteKind.Custom, formatted, platform);
        }

        return new(ResolvedRouteKind.System, "", platform);
    }

    public string? BridgeProxyFor(Uri destination)
    {
        var route = ResolveRoute(destination);
        switch (route.Kind)
        {
            case ResolvedRouteKind.Direct:
            case ResolvedRouteKind.DomesticDirect:
            case ResolvedRouteKind.PlatformDirect:
                return "";
            case ResolvedRouteKind.Custom:
            case ResolvedRouteKind.PlatformOverride:
                return route.ProxyAddress;
        }

        try
        {
            var system = HttpClient.DefaultProxy;
            if (system.IsBypassed(destination) || system.GetProxy(destination) is not { } proxy) return "";
            if (system.Credentials != null || !proxy.IsAbsoluteUri || ParseProxy(proxy.AbsoluteUri) is not { } supported)
                return null;
            return FormatProxy(supported);
        }
        catch (Exception ex) when (ex is InvalidOperationException or HttpRequestException or System.ComponentModel.Win32Exception or UriFormatException)
        {
            return null;
        }
    }

    public NetworkSettings Validate()
    {
        if (!Enum.IsDefined(Mode)) throw new BiliException("请选择有效的代理模式。");
        if (!Enum.IsDefined(RoutingMode)) throw new BiliException("请选择有效的分流模式。");
        var address = ValidateProxyAddress(ProxyAddress);
        if (Mode == ProxyMode.Custom && address.Length == 0) throw new BiliException("请输入代理地址。");
        var overrides = ValidatePlatformProxies(PlatformProxies);
        var presets = ValidatePresets(Presets);
        return this with
        {
            ProxyAddress = address,
            NeteaseRealIp = ValidateNeteaseRealIp(NeteaseRealIp),
            PlatformProxies = overrides,
            ConnectTimeoutSeconds = NormalizeConnectTimeout(ConnectTimeoutSeconds),
            RetryCount = NormalizeRetryCount(RetryCount),
            Presets = presets,
        };
    }

    public static string ValidateProxyAddress(string? value)
    {
        var address = (value ?? "").Trim(' ');
        if (address.Length == 0) return "";
        if (ParseProxy(address) is not { } parsed)
            throw new BiliException(InvalidProxyAddress);
        return FormatProxy(parsed);
    }

    public static string ValidatePlatformProxyValue(string? value)
    {
        var trimmed = (value ?? "").Trim();
        if (trimmed.Length == 0) return "";
        if (trimmed.Equals(DirectOverrideValue, StringComparison.OrdinalIgnoreCase))
            return DirectOverrideValue;
        return ValidateProxyAddress(trimmed);
    }

    public static string MaskProxyAddress(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return "";
        if (value.Trim().Equals(DirectOverrideValue, StringComparison.OrdinalIgnoreCase)) return "强制直连";
        if (ParseProxy(value.Trim()) is not { } parsed) return value.Trim();
        var host = parsed.Endpoint.HostNameType == UriHostNameType.IPv6 ? parsed.Endpoint.Host : parsed.Endpoint.IdnHost;
        if (parsed.Username == null)
            return FormattableString.Invariant($"{parsed.Endpoint.Scheme}://{host}:{parsed.Endpoint.Port}");
        return FormattableString.Invariant($"{parsed.Endpoint.Scheme}://{parsed.Username}:***@{host}:{parsed.Endpoint.Port}");
    }

    public static string StripProxyCredentials(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return "";
        if (ParseProxy(value.Trim()) is not { } parsed) return "";
        if (parsed.Username != null) return "";
        return FormatProxy(parsed);
    }

    public static bool HasProxyCredentials(string? value) =>
        !string.IsNullOrWhiteSpace(value) && ParseProxy(value.Trim()) is { Username: not null };

    public static string ValidateNeteaseRealIp(string? value) => ParseIpv4(value) ??
        throw new BiliException("请输入有效的 IPv4 地址。");

    public NetworkSettings RecoverStoredSettings()
    {
        var mode = Enum.IsDefined(Mode) ? Mode : ProxyMode.System;
        var routing = Enum.IsDefined(RoutingMode) ? RoutingMode : ProxyRoutingMode.All;
        string address;
        try { address = ValidateProxyAddress(ProxyAddress); }
        catch (BiliException) { address = ""; }
        if (mode == ProxyMode.Custom && address.Length == 0) mode = ProxyMode.System;

        Dictionary<string, string>? cleanOverrides = null;
        if (PlatformProxies != null)
        {
            foreach (var (k, v) in PlatformProxies)
            {
                if (string.IsNullOrWhiteSpace(k) || !ValidPlatformKeys.Contains(k)) continue;
                try
                {
                    var normalized = ValidatePlatformProxyValue(v);
                    if (normalized.Length == 0) continue;
                    cleanOverrides ??= new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                    cleanOverrides[k.ToLowerInvariant()] = normalized;
                }
                catch (BiliException) { }
            }
        }

        List<ProxyPreset>? cleanPresets = null;
        if (Presets != null)
        {
            var seenNames = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var p in Presets)
            {
                if (cleanPresets?.Count >= MaxPresets) break;
                var name = (p?.Name ?? "").Trim();
                if (name.Length == 0 || name.Length > 40 || !seenNames.Add(name)) continue;
                var pMode = Enum.IsDefined(p!.Mode) ? p.Mode : ProxyMode.System;
                var pRouting = Enum.IsDefined(p.RoutingMode) ? p.RoutingMode : ProxyRoutingMode.All;
                string pAddr;
                try { pAddr = ValidateProxyAddress(p.ProxyAddress); }
                catch (BiliException) { continue; }
                if (pMode == ProxyMode.Custom && pAddr.Length == 0) continue;
                var pIp = ParseIpv4(p.NeteaseRealIp) ?? "";
                cleanPresets ??= [];
                cleanPresets.Add(new(name, pMode, pAddr, pRouting, pIp));
            }
        }

        return new(
            mode,
            address,
            ParseIpv4(NeteaseRealIp) ?? "",
            routing,
            cleanOverrides,
            PreferIpv4,
            NormalizeConnectTimeout(ConnectTimeoutSeconds),
            NormalizeRetryCount(RetryCount),
            cleanPresets);
    }

    private static IReadOnlyDictionary<string, string>? ValidatePlatformProxies(IReadOnlyDictionary<string, string>? source)
    {
        if (source == null || source.Count == 0) return null;
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var (k, v) in source)
        {
            var key = (k ?? "").Trim().ToLowerInvariant();
            if (!ValidPlatformKeys.Contains(key))
                throw new BiliException($"不支持的平台代理覆盖项：{k}");
            var normalized = ValidatePlatformProxyValue(v);
            if (normalized.Length > 0)
                result[key] = normalized;
        }
        return result.Count == 0 ? null : result;
    }

    private static IReadOnlyList<ProxyPreset>? ValidatePresets(IReadOnlyList<ProxyPreset>? source)
    {
        if (source == null || source.Count == 0) return null;
        var result = new List<ProxyPreset>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var p in source)
        {
            if (result.Count >= MaxPresets) break;
            var name = (p.Name ?? "").Trim();
            if (name.Length == 0 || name.Length > 40) throw new BiliException("预设名称长度须在 1 到 40 个字符之间。");
            if (!seen.Add(name)) continue;
            if (!Enum.IsDefined(p.Mode)) throw new BiliException("预设代理模式无效。");
            var routing = Enum.IsDefined(p.RoutingMode) ? p.RoutingMode : ProxyRoutingMode.All;
            var addr = ValidateProxyAddress(p.ProxyAddress);
            if (p.Mode == ProxyMode.Custom && addr.Length == 0) throw new BiliException($"预设「{name}」缺少代理地址。");
            var ip = ValidateNeteaseRealIp(p.NeteaseRealIp);
            result.Add(new(name, p.Mode, addr, routing, ip));
        }
        return result.Count == 0 ? null : result;
    }

    internal string? RealIpFor(Uri destination) => destination.Scheme == Uri.UriSchemeHttps &&
        (destination.Host.Equals("music.163.com", StringComparison.OrdinalIgnoreCase) ||
         destination.Host.EndsWith(".music.163.com", StringComparison.OrdinalIgnoreCase)) &&
        ParseIpv4(NeteaseRealIp) is { Length: > 0 } ip ? ip : null;

    internal readonly record struct ParsedProxy(Uri Endpoint, string? Username, string? Password);

    internal static ParsedProxy? ParseProxy(string address)
    {
        var separator = address.IndexOf("://", StringComparison.Ordinal);
        if (separator < 0 || address.Length > 512 || address.Any(c => c is <= ' ' or >= '\u007f') ||
            address.IndexOfAny(['\\', '?', '#']) >= 0) return null;

        var scheme = address[..separator].ToLowerInvariant();
        if (scheme is not ("http" or "socks5" or "socks5h")) return null;

        var authority = address.AsSpan(separator + 3);
        if (authority.EndsWith("/")) authority = authority[..^1];
        if (authority.IsEmpty || authority.Contains('/')) return null;

        string? username = null;
        string? password = null;
        var hostPort = authority;
        var atIndex = authority.LastIndexOf('@');
        if (atIndex >= 0)
        {
            var userInfo = authority[..atIndex];
            hostPort = authority[(atIndex + 1)..];
            if (userInfo.IsEmpty || hostPort.IsEmpty || userInfo.Contains('@') || hostPort.Contains('@')) return null;
            var colon = userInfo.IndexOf(':');
            var rawUser = (colon < 0 ? userInfo : userInfo[..colon]).ToString();
            var rawPass = (colon < 0 ? ReadOnlySpan<char>.Empty : userInfo[(colon + 1)..]).ToString();
            if (rawUser.Length == 0 || !HasValidPercentEncoding(rawUser) || !HasValidPercentEncoding(rawPass))
                return null;
            username = Uri.UnescapeDataString(rawUser);
            password = Uri.UnescapeDataString(rawPass);
            if (username.Length == 0 || username.Any(char.IsControl) || password.Any(char.IsControl))
                return null;
        }

        if (hostPort.IsEmpty || hostPort.EndsWith(":") || hostPort.Contains('%') || hostPort.Contains('@'))
            return null;

        var hostPortStr = hostPort.ToString();
        if (!Uri.TryCreate($"{scheme}://{hostPortStr}", UriKind.Absolute, out var uri) ||
            uri.HostNameType is not (UriHostNameType.Dns or UriHostNameType.IPv4 or UriHostNameType.IPv6) ||
            uri.Port is 0 or > 65535) return null;

        if (uri.HostNameType != UriHostNameType.IPv6)
        {
            var portSeparator = hostPort.IndexOf(':');
            var host = portSeparator < 0 ? hostPort : hostPort[..portSeparator];
            if (!IsDnsName(host) || (uri.HostNameType == UriHostNameType.IPv4 && !host.SequenceEqual(uri.Host))) return null;
        }

        var endpoint = uri.Port < 0 ? new UriBuilder(uri) { Port = scheme == "http" ? 80 : 1080 }.Uri : uri;
        return new(endpoint, username, password);
    }

    private static bool HasValidPercentEncoding(string value)
    {
        for (var i = 0; i < value.Length; i++)
        {
            if (value[i] != '%') continue;
            if (i + 2 >= value.Length || !Uri.IsHexDigit(value[i + 1]) || !Uri.IsHexDigit(value[i + 2]))
                return false;
            i += 2;
        }
        return true;
    }

    private static bool IsDnsName(ReadOnlySpan<char> host)
    {
        if (host.Length is 0 or > 253) return false;
        if (host.EndsWith(".")) host = host[..^1];
        foreach (var range in host.Split('.'))
        {
            var label = host[range];
            if (label.Length is 0 or > 63 || !char.IsAsciiLetterOrDigit(label[0]) ||
                !char.IsAsciiLetterOrDigit(label[^1])) return false;
            foreach (var character in label)
                if (character != '-' && !char.IsAsciiLetterOrDigit(character)) return false;
        }
        return true;
    }

    private static string FormatProxy(ParsedProxy parsed)
    {
        var uri = parsed.Endpoint;
        var host = uri.HostNameType == UriHostNameType.IPv6 ? uri.Host : uri.IdnHost;
        if (parsed.Username == null)
            return FormattableString.Invariant($"{uri.Scheme}://{host}:{uri.Port}");
        var userEsc = Uri.EscapeDataString(parsed.Username);
        var passEsc = string.IsNullOrEmpty(parsed.Password) ? "" : ":" + Uri.EscapeDataString(parsed.Password);
        return FormattableString.Invariant($"{uri.Scheme}://{userEsc}{passEsc}@{host}:{uri.Port}");
    }

    private static string? ParseIpv4(string? value)
    {
        var ip = (value ?? "").Trim(' ');
        if (ip.Length == 0) return "";
        var octets = ip.Split('.');
        if (octets.Length != 4) return null;
        foreach (var octet in octets)
        {
            if (octet.Length is 0 or > 3 || (octet.Length > 1 && octet[0] == '0') ||
                octet.Any(c => !char.IsAsciiDigit(c)) || !byte.TryParse(octet, out _)) return null;
        }
        return ip;
    }

    private static async ValueTask<Stream> ConnectPreferIpv4Async(SocketsHttpConnectionContext context, CancellationToken ct)
    {
        var host = context.DnsEndPoint.Host;
        var port = context.DnsEndPoint.Port;
        if (IPAddress.TryParse(host, out var literal))
        {
            var socket = new Socket(literal.AddressFamily, SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
            try
            {
                await socket.ConnectAsync(new IPEndPoint(literal, port), ct).ConfigureAwait(false);
                return new NetworkStream(socket, ownsSocket: true);
            }
            catch
            {
                socket.Dispose();
                throw;
            }
        }

        var addresses = await Dns.GetHostAddressesAsync(host, ct).ConfigureAwait(false);
        var ordered = addresses
            .OrderBy(a => a.AddressFamily == AddressFamily.InterNetwork ? 0 : 1)
            .ToArray();
        Exception? last = null;
        foreach (var address in ordered)
        {
            var socket = new Socket(address.AddressFamily, SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
            try
            {
                await socket.ConnectAsync(new IPEndPoint(address, port), ct).ConfigureAwait(false);
                return new NetworkStream(socket, ownsSocket: true);
            }
            catch (Exception ex) when (ex is SocketException or OperationCanceledException && !ct.IsCancellationRequested)
            {
                socket.Dispose();
                last = ex;
            }
            catch
            {
                socket.Dispose();
                throw;
            }
        }
        throw last ?? new SocketException((int)SocketError.HostNotFound);
    }

    public static HttpMessageHandler CreateHandler(Func<NetworkSettings>? current = null, bool useCookies = false,
        CookieContainer? cookies = null, bool allowAutoRedirect = true, DecompressionMethods decompression = DecompressionMethods.None)
    {
        if (useCookies) cookies ??= new CookieContainer();
        HttpClientHandler CreateSystemHandler()
        {
            var handler = new HttpClientHandler
            {
                UseCookies = useCookies,
                AllowAutoRedirect = allowAutoRedirect,
                AutomaticDecompression = decompression,
                Proxy = null,
            };
            if (cookies != null) handler.CookieContainer = cookies;
            return handler;
        }
        SocketsHttpHandler CreateConfiguredHandler(IWebProxy? proxy, bool preferIpv4)
        {
            var handler = new SocketsHttpHandler
            {
                UseCookies = useCookies,
                AllowAutoRedirect = allowAutoRedirect,
                AutomaticDecompression = decompression,
                ConnectTimeout = TimeSpan.FromSeconds(DefaultConnectTimeoutSeconds),
                UseProxy = proxy != null,
                Proxy = proxy,
            };
            if (cookies != null) handler.CookieContainer = cookies;
            if (preferIpv4) handler.ConnectCallback = ConnectPreferIpv4Async;
            return handler;
        }
        if (current == null) return CreateSystemHandler();
        var proxy = new RequestProxy();
        return new RoutedHandler(
            CreateSystemHandler(),
            CreateConfiguredHandler(proxy, preferIpv4: false),
            CreateConfiguredHandler(proxy, preferIpv4: true),
            CreateConfiguredHandler(null, preferIpv4: true),
            proxy,
            current);
    }

    internal static HttpMessageHandler CreateMediaHandler(Func<NetworkSettings>? current)
    {
        SocketsHttpHandler CreateSockets(IWebProxy? proxy, bool preferIpv4)
        {
            var handler = new SocketsHttpHandler
            {
                UseCookies = false,
                AllowAutoRedirect = false,
                AutomaticDecompression = DecompressionMethods.None,
                ConnectTimeout = TimeSpan.FromSeconds(DefaultConnectTimeoutSeconds),
                UseProxy = proxy != null,
                Proxy = proxy,
            };
            if (preferIpv4) handler.ConnectCallback = ConnectPreferIpv4Async;
            return handler;
        }
        if (current == null) return CreateSockets(null, preferIpv4: false);
        var proxy = new RequestProxy();
        return new RoutedHandler(
            CreateSockets(null, preferIpv4: false),
            CreateSockets(proxy, preferIpv4: false),
            CreateSockets(proxy, preferIpv4: true),
            CreateSockets(null, preferIpv4: true),
            proxy,
            current);
    }

    private sealed class RequestProxy : IWebProxy
    {
        public readonly record struct RouteEntry(Uri? Endpoint, ICredentials? Credentials);
        public AsyncLocal<RouteEntry> Route { get; } = new();
        public ICredentials? Credentials
        {
            get => Route.Value.Credentials;
            set { }
        }
        public bool IsBypassed(Uri destination) => Route.Value.Endpoint == null;
        public Uri? GetProxy(Uri destination) => Route.Value.Endpoint;
    }

    private sealed class RoutedHandler(
        HttpMessageHandler system,
        HttpMessageHandler configured,
        HttpMessageHandler configuredIpv4,
        HttpMessageHandler systemIpv4,
        RequestProxy proxy,
        Func<NetworkSettings> current) : DelegatingHandler(system)
    {
        private readonly HttpMessageInvoker explicitRequests = new(configured);
        private readonly HttpMessageInvoker explicitIpv4Requests = new(configuredIpv4);
        private readonly HttpMessageInvoker systemIpv4Requests = new(systemIpv4);

        protected override HttpResponseMessage Send(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var settings = current();
            var route = request.RequestUri != null ? settings.ResolveRoute(request.RequestUri) : new(ResolvedRouteKind.System);
            if (route.Kind == ResolvedRouteKind.System)
            {
                return settings.PreferIpv4
                    ? systemIpv4Requests.Send(request, cancellationToken)
                    : base.Send(request, cancellationToken);
            }
            var invoker = settings.PreferIpv4 ? explicitIpv4Requests : explicitRequests;
            return SendWithRoute(route, () => invoker.Send(request, cancellationToken));
        }

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var settings = current();
            var route = request.RequestUri != null ? settings.ResolveRoute(request.RequestUri) : new(ResolvedRouteKind.System);
            if (route.Kind == ResolvedRouteKind.System)
            {
                return settings.PreferIpv4
                    ? systemIpv4Requests.SendAsync(request, cancellationToken)
                    : base.SendAsync(request, cancellationToken);
            }
            var invoker = settings.PreferIpv4 ? explicitIpv4Requests : explicitRequests;
            return SendWithRoute(route, () => invoker.SendAsync(request, cancellationToken));
        }

        private T SendWithRoute<T>(ResolvedProxyRoute route, Func<T> send)
        {
            var previous = proxy.Route.Value;
            if (route.Kind is ResolvedRouteKind.Custom or ResolvedRouteKind.PlatformOverride)
            {
                var parsed = ParseProxy(route.ProxyAddress) ?? throw new BiliException(InvalidProxyAddress);
                ICredentials? creds = parsed.Username != null
                    ? new NetworkCredential(parsed.Username, parsed.Password ?? "")
                    : null;
                proxy.Route.Value = new(parsed.Endpoint, creds);
            }
            else
            {
                proxy.Route.Value = default;
            }
            try { return send(); }
            finally { proxy.Route.Value = previous; }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                explicitRequests.Dispose();
                explicitIpv4Requests.Dispose();
                systemIpv4Requests.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
