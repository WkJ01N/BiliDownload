package io.github.bilidownload

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.HttpURLConnection
import java.net.IDN
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

internal enum class ProxyMode { System, Disabled, Custom }

internal class NetworkSettings private constructor(
    val mode: ProxyMode,
    private val proxy: URI?,
    val neteaseRealIp: String,
) {
    val proxyAddress: String get() = proxy?.toASCIIString().orEmpty()

    fun openConnection(target: URI): HttpURLConnection {
        val url = target.toURL()
        val connection = when (mode) {
            ProxyMode.System -> url.openConnection()
            ProxyMode.Disabled -> url.openConnection(Proxy.NO_PROXY)
            ProxyMode.Custom -> {
                val endpoint = checkNotNull(proxy)
                val type = if (endpoint.scheme == "socks5" || endpoint.scheme == "socks5h") Proxy.Type.SOCKS else Proxy.Type.HTTP
                url.openConnection(Proxy(type, InetSocketAddress(endpoint.host, endpoint.port)))
            }
        }
        return connection as HttpURLConnection
    }

    fun bridgeProxy(target: URI, selector: ProxySelector? = ProxySelector.getDefault()): String = when (mode) {
        ProxyMode.System -> runCatching {
            val selected = selector?.select(target)?.firstOrNull()
            val address = selected?.address() as? InetSocketAddress
            if (address == null || address.port !in 1..65535) "" else {
                val scheme = if (selected.type() == Proxy.Type.SOCKS) "socks5" else "http"
                val rawHost = address.hostString?.substringBefore('%')?.trim().orEmpty()
                if (rawHost.isEmpty()) "" else {
                    val asciiHost = normalizeProxyHost(rawHost) ?: return@runCatching ""
                    URI(scheme, null, asciiHost, address.port, null, null, null).toASCIIString()
                }
            }
        }.getOrDefault("")
        ProxyMode.Disabled -> ""
        ProxyMode.Custom -> proxyAddress
    }

    fun neteaseHeaderIp(target: URI): String? {
        val host = target.host?.lowercase(Locale.ROOT) ?: return null
        return neteaseRealIp.takeIf {
            it.isNotEmpty() && target.scheme.equals("https", ignoreCase = true) &&
                (host == "music.163.com" || host.endsWith(".music.163.com"))
        }
    }

    companion object {
        fun validate(mode: ProxyMode, address: String, realIp: String): NetworkSettings {
            val proxy = parseProxy(address)
            require(mode != ProxyMode.Custom || proxy != null) { "请输入代理地址。" }
            return NetworkSettings(mode, proxy, parseRealIp(realIp))
        }

        fun restore(mode: String?, address: String?, realIp: String?): NetworkSettings {
            val proxy = runCatching { parseProxy(address.orEmpty()) }.getOrNull()
            val parsedMode = ProxyMode.entries.firstOrNull { it.name == mode } ?: ProxyMode.System
            val safeMode = if (parsedMode == ProxyMode.Custom && proxy == null) ProxyMode.System else parsedMode
            val safeIp = runCatching { parseRealIp(realIp.orEmpty()) }.getOrDefault("")
            return NetworkSettings(safeMode, proxy, safeIp)
        }

        private fun parseProxy(value: String): URI? {
            val address = value.trim(' ')
            if (address.isEmpty()) return null
            require('@' !in address) { "代理地址不能包含用户名或密码。" }
            val error = "代理地址须为 http://、socks5:// 或 socks5h://，且仅包含主机和可选端口。"
            require(address.none { it.isWhitespace() || it.isISOControl() || it == '%' }) { error }
            val uri = try { URI(address) } catch (_: URISyntaxException) { throw IllegalArgumentException(error) }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            require(scheme == "http" || scheme == "socks5" || scheme == "socks5h") { error }
            val host = requireNotNull(uri.host) { error }
            require(!uri.rawAuthority.endsWith(':') && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.rawPath.isEmpty() || uri.rawPath == "/") && (uri.port == -1 || uri.port in 1..65535)) { error }
            val asciiHost = requireNotNull(normalizeProxyHost(host)) { error }
            val port = if (uri.port != -1) uri.port else if (scheme == "http") 80 else 1080
            val normalized = URI(scheme, null, asciiHost, port, null, null, null)
            require('%' !in normalized.toASCIIString()) { error }
            return normalized
        }

        private fun normalizeProxyHost(rawHost: String): String? {
            val trimmed = rawHost.trim()
            if (trimmed.isEmpty() || '%' in trimmed) return null
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) return trimmed.lowercase(Locale.ROOT)
            if (':' in trimmed) return trimmed.lowercase(Locale.ROOT)
            val ascii = try {
                IDN.toASCII(trimmed, IDN.USE_STD3_ASCII_RULES)
            } catch (_: IllegalArgumentException) {
                return null
            }.lowercase(Locale.ROOT)
            if (ascii.isEmpty() || ascii.any { it.code !in 33..126 || it in "@%?#\\" }) return null
            return ascii
        }

        private fun parseRealIp(value: String): String {
            val ip = value.trim(' ')
            if (ip.isEmpty()) return ""
            val parts = ip.split('.')
            require(parts.size == 4 && parts.all { part ->
                part.length in 1..3 && (part.length == 1 || part[0] != '0') &&
                    part.all { it in '0'..'9' } && part.toInt() <= 255
            }) { "请输入有效的 IPv4 地址。" }
            return ip
        }
    }
}

internal class NetworkSettingsStore(private val prefs: SharedPreferences) {
    private val settings = MutableStateFlow(NetworkSettings.restore(
        prefs.getString("networkProxyMode", null), prefs.getString("networkProxyAddress", null),
        prefs.getString("neteaseRealIp", null),
    ))
    val values = settings.asStateFlow()
    val current: NetworkSettings get() = settings.value

    fun save(value: NetworkSettings) {
        prefs.edit {
            putString("networkProxyMode", value.mode.name)
            putString("networkProxyAddress", value.proxyAddress)
            putString("neteaseRealIp", value.neteaseRealIp)
        }
        settings.value = value
    }
}
