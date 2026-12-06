using System.Net;

namespace BiliDownload.Core;

public enum ProxyMode { System, Disabled, Custom }

public sealed record NetworkSettings(ProxyMode Mode = ProxyMode.System, string ProxyAddress = "", string NeteaseRealIp = "")
{
    private const string InvalidProxyAddress = "代理地址须为 http://、socks5:// 或 socks5h://，且仅包含主机和可选端口。";
    public static NetworkSettings Default { get; } = new();

    public string? BridgeProxyFor(Uri destination)
    {
        if (Mode == ProxyMode.Disabled) return "";
        if (Mode == ProxyMode.Custom) return ValidateProxyAddress(ProxyAddress);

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
        var address = ValidateProxyAddress(ProxyAddress);
        if (Mode == ProxyMode.Custom && address.Length == 0) throw new BiliException("请输入代理地址。");
        return this with { ProxyAddress = address, NeteaseRealIp = ValidateNeteaseRealIp(NeteaseRealIp) };
    }

    public static string ValidateProxyAddress(string? value)
    {
        var address = (value ?? "").Trim(' ');
        if (address.Length == 0) return "";
        if (address.Contains('@')) throw new BiliException("代理地址不能包含用户名或密码。");
        if (ParseProxy(address) is not { } uri)
            throw new BiliException(InvalidProxyAddress);
        return FormatProxy(uri);
    }

    public static string ValidateNeteaseRealIp(string? value) => ParseIpv4(value) ??
        throw new BiliException("请输入有效的 IPv4 地址。");

    public NetworkSettings RecoverStoredSettings()
    {
        var mode = Enum.IsDefined(Mode) ? Mode : ProxyMode.System;
        string address;
        try { address = ValidateProxyAddress(ProxyAddress); }
        catch (BiliException) { address = ""; }
        if (mode == ProxyMode.Custom && address.Length == 0) mode = ProxyMode.System;
        return new(mode, address, ParseIpv4(NeteaseRealIp) ?? "");
    }

    internal string? RealIpFor(Uri destination) => destination.Scheme == Uri.UriSchemeHttps &&
        (destination.Host.Equals("music.163.com", StringComparison.OrdinalIgnoreCase) ||
         destination.Host.EndsWith(".music.163.com", StringComparison.OrdinalIgnoreCase)) &&
        ParseIpv4(NeteaseRealIp) is { Length: > 0 } ip ? ip : null;

    private static Uri? ParseProxy(string address)
    {
        var separator = address.IndexOf("://", StringComparison.Ordinal);
        if (separator < 0 || address.Any(c => c is <= ' ' or >= '\u007f') ||
            address.IndexOfAny(['@', '%', '\\', '?', '#']) >= 0) return null;
        var authority = address.AsSpan(separator + 3);
        if (authority.EndsWith("/")) authority = authority[..^1];
        if (authority.IsEmpty || authority.Contains('/') || authority.EndsWith(":")) return null;
        if (!Uri.TryCreate(address, UriKind.Absolute, out var uri) || uri.Scheme is not ("http" or "socks5" or "socks5h") ||
            uri.HostNameType is not (UriHostNameType.Dns or UriHostNameType.IPv4 or UriHostNameType.IPv6) ||
            uri.Port is 0 or > 65535) return null;
        if (uri.HostNameType != UriHostNameType.IPv6)
        {
            var portSeparator = authority.IndexOf(':');
            var host = portSeparator < 0 ? authority : authority[..portSeparator];
            if (!IsDnsName(host) || (uri.HostNameType == UriHostNameType.IPv4 && !host.SequenceEqual(uri.Host))) return null;
        }
        return uri.Port < 0 ? new UriBuilder(uri) { Port = uri.Scheme == "http" ? 80 : 1080 }.Uri : uri;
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

    private static string FormatProxy(Uri uri)
    {
        var host = uri.HostNameType == UriHostNameType.IPv6 ? uri.Host : uri.IdnHost;
        return FormattableString.Invariant($"{uri.Scheme}://{host}:{uri.Port}");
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

    public static HttpMessageHandler CreateHandler(Func<NetworkSettings>? current = null, bool useCookies = false,
        CookieContainer? cookies = null, bool allowAutoRedirect = true, DecompressionMethods decompression = DecompressionMethods.None)
    {
        if (useCookies) cookies ??= new CookieContainer();
        HttpClientHandler CreateNativeHandler(IWebProxy? proxy = null)
        {
            var handler = new HttpClientHandler
            {
                UseCookies = useCookies,
                AllowAutoRedirect = allowAutoRedirect,
                AutomaticDecompression = decompression,
                Proxy = proxy
            };
            if (cookies != null) handler.CookieContainer = cookies;
            return handler;
        }
        return RouteHandler(current, CreateNativeHandler);
    }

    internal static HttpMessageHandler CreateMediaHandler(Func<NetworkSettings>? current) =>
        RouteHandler(current, proxy => new SocketsHttpHandler
        {
            UseCookies = false,
            AllowAutoRedirect = false,
            AutomaticDecompression = DecompressionMethods.None,
            ConnectTimeout = TimeSpan.FromSeconds(12),
            Proxy = proxy
        });

    private static HttpMessageHandler RouteHandler(Func<NetworkSettings>? current, Func<IWebProxy?, HttpMessageHandler> create)
    {
        var system = create(null);
        if (current == null) return system;
        var proxy = new RequestProxy();
        return new RoutedHandler(system, create(proxy), proxy, current);
    }

    private sealed class RequestProxy : IWebProxy
    {
        public ICredentials? Credentials { get; set; }
        // The selected route flows with this send, including any automatic redirects.
        public AsyncLocal<Uri?> Route { get; } = new();
        public bool IsBypassed(Uri destination) => Route.Value == null;
        public Uri? GetProxy(Uri destination) => Route.Value;
    }

    private sealed class RoutedHandler(HttpMessageHandler system, HttpMessageHandler configured,
        RequestProxy proxy, Func<NetworkSettings> current) : DelegatingHandler(system)
    {
        private readonly HttpMessageInvoker explicitRequests = new(configured);

        protected override HttpResponseMessage Send(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var settings = current();
            return settings.Mode == ProxyMode.System ? base.Send(request, cancellationToken) :
                SendWithRoute(settings, () => explicitRequests.Send(request, cancellationToken));
        }

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var settings = current();
            return settings.Mode == ProxyMode.System ? base.SendAsync(request, cancellationToken) :
                SendWithRoute(settings, () => explicitRequests.SendAsync(request, cancellationToken));
        }

        private T SendWithRoute<T>(NetworkSettings settings, Func<T> send)
        {
            var previous = proxy.Route.Value;
            proxy.Route.Value = settings.Mode == ProxyMode.Custom
                ? ParseProxy((settings.ProxyAddress ?? "").Trim(' ')) ?? throw new BiliException(InvalidProxyAddress)
                : null;
            try { return send(); }
            finally { proxy.Route.Value = previous; }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing) explicitRequests.Dispose();
            base.Dispose(disposing);
        }
    }
}
