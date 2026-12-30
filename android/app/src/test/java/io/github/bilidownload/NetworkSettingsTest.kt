package io.github.bilidownload

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NetworkSettingsTest {
    @Test
    fun normalizesProxyAddressAndSuppliesDefaultPorts() {
        assertEquals("http://proxy.example:80", customProxy(" HTTP://Proxy.Example/ ").proxyAddress)
        assertEquals("http://127.0.0.1:8080", customProxy("http://127.0.0.1:8080").proxyAddress)
        assertEquals("socks5://[::1]:1080", customProxy("socks5://[::1]").proxyAddress)
    }

    @Test
    fun acceptsCredentialBearingProxiesAndRejectsMalformedAddresses() {
        val invalid = listOf("", "https://proxy.example", "http:///proxy.example", "http://proxy.example:",
            "http://proxy.example:0", "http://proxy.example:65536", "http://proxy.example:bad",
            "http://proxy.example/path", "http://proxy.example?query", "http://proxy.example#fragment",
            "http://user%40proxy.example:1234", "http://proxy.example\n", "http://:secret@proxy.example",
            "http://a@b@proxy.example")
        invalid.forEach { assertThrows(IllegalArgumentException::class.java) { customProxy(it) } }
        val authed = customProxy("http://user:secret@proxy.example")
        assertEquals("http://user:secret@proxy.example:80", authed.proxyAddress)
        assertEquals("http://user:***@proxy.example:80", NetworkSettings.maskProxyAddress(authed.proxyAddress))
        assertEquals("", NetworkSettings.stripProxyCredentials(authed.proxyAddress))
    }

    @Test
    fun supportsOverseasRoutingPlatformOverridesAndPresets() {
        val settings = NetworkSettings.validate(
            mode = ProxyMode.Custom,
            address = "http://127.0.0.1:7890",
            realIp = "",
            routingMode = ProxyRoutingMode.OverseasOnly,
            platformProxies = mapOf(
                "instagram" to "socks5h://res_user:res_pass@10.0.0.2:1080",
                "youtube" to "direct",
            ),
            preferIpv4 = true,
            connectTimeoutSeconds = 20,
            retryCount = 4,
            presets = listOf(ProxyPreset("Clash", ProxyMode.Custom, "http://127.0.0.1:7890", ProxyRoutingMode.OverseasOnly)),
        )
        assertEquals(ResolvedRouteKind.DomesticDirect, settings.resolveRoute(URI("https://api.bilibili.com/x/web-interface/nav")).kind)
        assertEquals("", settings.bridgeProxy(URI("https://www.douyin.com/video/123")))
        assertEquals(ResolvedRouteKind.PlatformOverride, settings.resolveRoute(URI("https://www.instagram.com/p/abc/")).kind)
        assertEquals("socks5h://res_user:res_pass@10.0.0.2:1080", settings.bridgeProxy(URI("https://www.instagram.com/p/abc/")))
        assertEquals(ResolvedRouteKind.PlatformDirect, settings.resolveRoute(URI("https://www.youtube.com/watch?v=123")).kind)
        assertEquals("", settings.bridgeProxy(URI("https://www.youtube.com/watch?v=123")))
        assertEquals("http://127.0.0.1:7890", settings.bridgeProxy(URI("https://osu.ppy.sh/home")))
        assertEquals(20, settings.connectTimeoutSeconds)
        assertEquals(4, settings.retryCount)
        assertEquals(1, settings.presets.size)

        val extended = NetworkSettings.validate(ProxyMode.System, "", "", connectTimeoutSeconds = 180, retryCount = 12)
        assertEquals(180, extended.connectTimeoutSeconds)
        assertEquals(12, extended.retryCount)
    }

    @Test
    fun validatesIpv4AndScopesNeteaseHeadersToHttpsMusicHosts() {
        val settings = NetworkSettings.validate(ProxyMode.System, "", " 223.5.5.5 ")
        assertEquals("223.5.5.5", settings.neteaseHeaderIp(URI("https://music.163.com/api")))
        assertEquals("223.5.5.5", settings.neteaseHeaderIp(URI("https://INTERFACE3.music.163.com/api")))
        assertNull(settings.neteaseHeaderIp(URI("http://music.163.com/api")))
        assertNull(settings.neteaseHeaderIp(URI("https://music.163.com.example.org/api")))
        assertNull(settings.neteaseHeaderIp(URI("https://other.163.com/api")))
        assertNull(settings.neteaseHeaderIp(URI("https://m801.music.126.net/audio")))
        assertNull(settings.neteaseHeaderIp(URI("https://163cn.tv/link")))
        assertNull(NetworkSettings.validate(ProxyMode.System, "", "").neteaseHeaderIp(URI("https://music.163.com")))
        listOf("127.1", "0223.5.5.5", "256.5.5.5", "::1", "+1.2.3.4", "1.2.3.4\r\n", "1.2.3.4, 1.1.1.1").forEach {
            assertThrows(IllegalArgumentException::class.java) { NetworkSettings.validate(ProxyMode.System, "", it) }
        }
    }

    @Test
    fun bridgeProxyResolvesSystemForTargetAndHonorsDirectAndCustomOverride() {
        val youtube = URI("https://www.youtube.com/")
        val x = URI("https://x.com/")
        val selector = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = if (uri == youtube) {
                listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example", 8080)), Proxy.NO_PROXY)
            } else listOf(Proxy.NO_PROXY)

            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
        }
        val system = NetworkSettings.restore(null, null, null)
        assertEquals("http://proxy.example:8080", system.bridgeProxy(youtube, selector))
        assertEquals("", system.bridgeProxy(x, selector))
        assertEquals("", system.bridgeProxy(youtube, null))
        assertEquals("", NetworkSettings.validate(ProxyMode.Disabled, "", "").bridgeProxy(youtube, selector))
        assertEquals("socks5://localhost:1080", customProxy("socks5://localhost").bridgeProxy(youtube, selector))
    }

    @Test
    fun restoresLegacyDefaultsAndDiscardsUnsafeStoredFields() {
        val legacy = NetworkSettings.restore(null, null, null)
        assertEquals(ProxyMode.System, legacy.mode)
        assertEquals("", legacy.proxyAddress)
        assertEquals("", legacy.neteaseRealIp)

        val invalid = NetworkSettings.restore("Custom", "https://proxy.example", "invalid")
        assertEquals(ProxyMode.System, invalid.mode)
        assertEquals("", invalid.proxyAddress)
        assertEquals("", invalid.neteaseRealIp)

        val disabled = NetworkSettings.restore("Disabled", "socks5://localhost", "223.5.5.5")
        assertEquals(ProxyMode.Disabled, disabled.mode)
        assertEquals("socks5://localhost:1080", disabled.proxyAddress)
        assertEquals("223.5.5.5", disabled.neteaseRealIp)
    }

    private fun customProxy(address: String) = NetworkSettings.validate(ProxyMode.Custom, address, "")
}
