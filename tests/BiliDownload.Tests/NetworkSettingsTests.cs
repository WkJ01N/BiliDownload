using System.Net;
using System.Text.Json;
using BiliDownload.Core;
using Xunit;

namespace BiliDownload.Tests;

public sealed class NetworkSettingsTests
{
    [Theory]
    [InlineData(" HTTP://Proxy.Example/ ", "http://proxy.example:80")]
    [InlineData("socks5://127.0.0.1:7890", "socks5://127.0.0.1:7890")]
    [InlineData("socks5://[::1]/", "socks5://[::1]:1080")]
    [InlineData("http://xn--fiqs8s.example", "http://xn--fiqs8s.example:80")]
    [InlineData("", "")]
    public void NormalizesProxyAddress(string input, string expected) =>
        Assert.Equal(expected, NetworkSettings.ValidateProxyAddress(input));

    [Theory]
    [InlineData("https://localhost")]
    [InlineData("http://")]
    [InlineData("http://proxy.example:0")]
    [InlineData("http://proxy.example:65536")]
    [InlineData("http://proxy.example:")]
    [InlineData("http://proxy .example")]
    [InlineData("http://proxy.example/path/..")]
    [InlineData("http://proxy.example/?")]
    [InlineData("http://proxy.example/#")]
    [InlineData("http://proxy.example\r\n")]
    [InlineData("http://-proxy.example")]
    [InlineData("http://my_proxy.example")]
    [InlineData("http://中国.example")]
    [InlineData("http://127.1")]
    public void RejectsNonProxyUris(string address) =>
        Assert.Throws<BiliException>(() => NetworkSettings.ValidateProxyAddress(address));

    [Fact]
    public void SupportsProxyCredentialsAndRecoversInvalidStoredValues()
    {
        const string authed = "http://user:secret@proxy.example";
        var validAuthed = new NetworkSettings(ProxyMode.Custom, authed, "223.5.5.5").Validate();
        Assert.Equal("http://user:secret@proxy.example:80", validAuthed.ProxyAddress);
        Assert.Equal("http://user:***@proxy.example:80", NetworkSettings.MaskProxyAddress(validAuthed.ProxyAddress));
        Assert.True(NetworkSettings.HasProxyCredentials(validAuthed.ProxyAddress));
        Assert.Equal("", NetworkSettings.StripProxyCredentials(validAuthed.ProxyAddress));
        Assert.Throws<BiliException>(() => NetworkSettings.ValidateProxyAddress("http://:secret@proxy.example"));
        Assert.Throws<BiliException>(() => NetworkSettings.ValidateProxyAddress("http://a@b@proxy.example"));

        var invalid = new NetworkSettings(ProxyMode.Custom, "https://proxy.example", "223.5.5.5");
        Assert.Equal(new NetworkSettings(NeteaseRealIp: "223.5.5.5"), invalid.RecoverStoredSettings());
        Assert.Throws<BiliException>(() => new NetworkSettings(ProxyMode.Custom).Validate());
    }

    [Fact]
    public void SupportsOverseasRoutingPlatformOverridesAndPresets()
    {
        var settings = new NetworkSettings(
            Mode: ProxyMode.Custom,
            ProxyAddress: "http://127.0.0.1:7890",
            RoutingMode: ProxyRoutingMode.OverseasOnly,
            PlatformProxies: new Dictionary<string, string>
            {
                ["instagram"] = "socks5h://res_user:res_pass@10.0.0.2:1080",
                ["youtube"] = "direct",
            },
            PreferIpv4: true,
            ConnectTimeoutSeconds: 20,
            RetryCount: 4,
            Presets: [new ProxyPreset("Clash", ProxyMode.Custom, "http://127.0.0.1:7890", ProxyRoutingMode.OverseasOnly)]).Validate();

        Assert.Equal(ResolvedRouteKind.DomesticDirect, settings.ResolveRoute(new Uri("https://api.bilibili.com/x/web-interface/nav")).Kind);
        Assert.Equal("", settings.BridgeProxyFor(new Uri("https://www.douyin.com/video/123")));
        Assert.Equal(ResolvedRouteKind.PlatformOverride, settings.ResolveRoute(new Uri("https://www.instagram.com/p/abc/")).Kind);
        Assert.Equal("socks5h://res_user:res_pass@10.0.0.2:1080", settings.BridgeProxyFor(new Uri("https://www.instagram.com/p/abc/")));
        Assert.Equal(ResolvedRouteKind.PlatformDirect, settings.ResolveRoute(new Uri("https://www.youtube.com/watch?v=123")).Kind);
        Assert.Equal("", settings.BridgeProxyFor(new Uri("https://www.youtube.com/watch?v=123")));
        Assert.Equal(ResolvedRouteKind.Custom, settings.ResolveRoute(new Uri("https://osu.ppy.sh/home")).Kind);
        Assert.Equal("http://127.0.0.1:7890", settings.BridgeProxyFor(new Uri("https://osu.ppy.sh/home")));
        Assert.Equal(20, settings.EffectiveConnectTimeoutSeconds);
        Assert.Equal(4, settings.EffectiveRetryCount);
        Assert.Single(settings.Presets!);

        var extended = new NetworkSettings(ConnectTimeoutSeconds: 180, RetryCount: 12).Validate();
        Assert.Equal(180, extended.EffectiveConnectTimeoutSeconds);
        Assert.Equal(12, extended.EffectiveRetryCount);
    }

    [Theory]
    [InlineData(" 223.5.5.5 ", "223.5.5.5")]
    [InlineData("255.0.0.1", "255.0.0.1")]
    [InlineData(" ", "")]
    public void NormalizesOptionalRealIp(string input, string expected) =>
        Assert.Equal(expected, NetworkSettings.ValidateNeteaseRealIp(input));

    [Theory]
    [InlineData("1.2.3.256")]
    [InlineData("1.2.3.04")]
    [InlineData("1.2.3")]
    [InlineData("1.2.3.4, 5.6.7.8")]
    [InlineData("::ffff:1.2.3.4")]
    [InlineData("1.2.3.4\r\n")]
    public void RejectsMalformedRealIp(string input) =>
        Assert.Throws<BiliException>(() => NetworkSettings.ValidateNeteaseRealIp(input));

    [Fact]
    public void LoadsLegacySettingsAndRoundTripsNetworkSettings()
    {
        var legacy = JsonSerializer.Deserialize<AppSettings>("""{"DownloadDirectory":"downloads"}""")!;
        Assert.Equal(NetworkSettings.Default, legacy.EffectiveNetwork);
        var destination = new Uri("https://www.youtube.com/");
        Assert.Equal("", new NetworkSettings(ProxyMode.Disabled).BridgeProxyFor(destination));

        var network = new NetworkSettings(ProxyMode.Custom, "socks5://proxy.example", "223.5.5.5").Validate();
        var json = JsonSerializer.Serialize(legacy with { Network = network });
        var updated = JsonSerializer.Deserialize<AppSettings>(json)!;
        Assert.Equal(network, updated.EffectiveNetwork);
        Assert.Equal("socks5://proxy.example:1080", updated.EffectiveNetwork.BridgeProxyFor(destination));
        Assert.DoesNotContain("BridgeProxy", json);
    }

    [Fact]
    public void NativeHandlerPreservesSystemProxyAndCookies()
    {
        var cookies = new CookieContainer();
        using var routed = Assert.IsAssignableFrom<DelegatingHandler>(NetworkSettings.CreateHandler(
            () => NetworkSettings.Default, useCookies: true, cookies: cookies, allowAutoRedirect: false));
        var system = Assert.IsType<HttpClientHandler>(routed.InnerHandler);
        Assert.True(system.UseProxy);
        Assert.Null(system.Proxy);
        Assert.Same(cookies, system.CookieContainer);
        Assert.False(system.AllowAutoRedirect);
    }

    [Fact]
    public async Task NeteaseAddsRealIpOnlyOnTrustedHttpsRequests()
    {
        var current = new NetworkSettings(NeteaseRealIp: "223.5.5.5");
        var handler = new RealIpHandler();
        using var client = new NeteaseClient(handler, () => current);

        Assert.Equal("223.5.5.5", current.RealIpFor(new Uri("https://interface3.music.163.com/")));
        Assert.Null(current.RealIpFor(new Uri("http://music.163.com/")));
        Assert.Null(current.RealIpFor(new Uri("https://m701.music.126.net/")));
        Assert.Null(current.RealIpFor(new Uri("https://music.163.com.example/")));
        await client.FetchAccountAsync();
        await client.ExpandShortLinkAsync("https://163cn.tv/example");
        await client.ExpandShortLinkAsync("https://music.163.com.example/");
        current = new NetworkSettings();
        await client.FetchAccountAsync();

        Assert.Equal(new (string?, string?)[] {
            ("223.5.5.5", "223.5.5.5"), (null, null), (null, null)
        }, handler.RealIpHeaders);
    }

    private sealed class RealIpHandler : HttpMessageHandler
    {
        public List<(string?, string?)> RealIpHeaders { get; } = [];

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            RealIpHeaders.Add((ReadHeader(request, "X-Real-IP"), ReadHeader(request, "X-Forwarded-For")));
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent("""{"code":200}""") });
        }

        private static string? ReadHeader(HttpRequestMessage request, string name) =>
            request.Headers.TryGetValues(name, out var values) ? Assert.Single(values) : null;
    }
}
