package io.github.bilidownload

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.IDN
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal enum class ProxyMode { System, Disabled, Custom }

internal enum class ProxyRoutingMode { All, OverseasOnly }

internal data class ProxyPreset(
    val name: String,
    val mode: ProxyMode = ProxyMode.Custom,
    val proxyAddress: String = "",
    val routingMode: ProxyRoutingMode = ProxyRoutingMode.All,
    val neteaseRealIp: String = "",
)

internal enum class ResolvedRouteKind { System, Direct, DomesticDirect, Custom, PlatformOverride, PlatformDirect }

internal data class ResolvedProxyRoute(
    val kind: ResolvedRouteKind,
    val proxyAddress: String = "",
    val platformKey: String? = null,
) {
    val label: String
        get() = when (kind) {
            ResolvedRouteKind.PlatformOverride -> "独立代理"
            ResolvedRouteKind.PlatformDirect -> "独立直连"
            ResolvedRouteKind.DomesticDirect -> "国内直连"
            ResolvedRouteKind.Custom -> "全局代理"
            ResolvedRouteKind.Direct -> "直连"
            ResolvedRouteKind.System -> "系统代理"
        }
}

internal data class ParsedProxyEndpoint(
    val scheme: String,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
) {
    val formatted: String
        get() {
            val hostPart = if (':' in host && !host.startsWith("[")) "[$host]" else host
            return if (username == null) {
                "$scheme://$hostPart:$port"
            } else {
                val u = encodeUserInfoPart(username)
                val p = if (password.isNullOrEmpty()) "" else ":" + encodeUserInfoPart(password)
                "$scheme://$u$p@$hostPart:$port"
            }
        }

    val masked: String
        get() {
            val hostPart = if (':' in host && !host.startsWith("[")) "[$host]" else host
            return if (username == null) {
                "$scheme://$hostPart:$port"
            } else {
                "$scheme://$username:***@$hostPart:$port"
            }
        }
}

private fun encodeUserInfoPart(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal class NetworkSettings private constructor(
    val mode: ProxyMode,
    private val proxy: ParsedProxyEndpoint?,
    val neteaseRealIp: String,
    val routingMode: ProxyRoutingMode = ProxyRoutingMode.All,
    val platformProxies: Map<String, String> = emptyMap(),
    val preferIpv4: Boolean = false,
    val connectTimeoutSeconds: Int = DEFAULT_CONNECT_TIMEOUT_SECONDS,
    val retryCount: Int = DEFAULT_RETRY_COUNT,
    val presets: List<ProxyPreset> = emptyList(),
) {
    val proxyAddress: String get() = proxy?.formatted.orEmpty()

    fun resolveRoute(target: URI): ResolvedProxyRoute {
        val platform = resolvePlatformForHost(target.host)
        val rawOverride = if (platform != null) platformProxies[platform] else null
        if (!rawOverride.isNullOrBlank()) {
            val trimmed = rawOverride.trim()
            if (trimmed.equals(DIRECT_OVERRIDE_VALUE, ignoreCase = true)) {
                return ResolvedProxyRoute(ResolvedRouteKind.PlatformDirect, "", platform)
            }
            val parsed = runCatching { parseProxy(trimmed) }.getOrNull()
            if (parsed != null) {
                return ResolvedProxyRoute(ResolvedRouteKind.PlatformOverride, parsed.formatted, platform)
            }
        }
        if (routingMode == ProxyRoutingMode.OverseasOnly && isDomesticPlatform(platform)) {
            return ResolvedProxyRoute(ResolvedRouteKind.DomesticDirect, "", platform)
        }
        return when (mode) {
            ProxyMode.Disabled -> ResolvedProxyRoute(ResolvedRouteKind.Direct, "", platform)
            ProxyMode.Custom -> ResolvedProxyRoute(ResolvedRouteKind.Custom, proxyAddress, platform)
            ProxyMode.System -> ResolvedProxyRoute(ResolvedRouteKind.System, "", platform)
        }
    }

    fun openConnection(target: URI): HttpURLConnection {
        val url = target.toURL()
        val route = resolveRoute(target)
        val connection = when (route.kind) {
            ResolvedRouteKind.System -> url.openConnection()
            ResolvedRouteKind.Direct, ResolvedRouteKind.DomesticDirect, ResolvedRouteKind.PlatformDirect ->
                url.openConnection(Proxy.NO_PROXY)
            ResolvedRouteKind.Custom, ResolvedRouteKind.PlatformOverride -> {
                val endpoint = requireNotNull(runCatching { parseProxy(route.proxyAddress) }.getOrNull())
                val type = if (endpoint.scheme == "socks5" || endpoint.scheme == "socks5h") Proxy.Type.SOCKS else Proxy.Type.HTTP
                val bareHost = endpoint.host.removePrefix("[").removeSuffix("]")
                if (endpoint.username != null) {
                    ProxyAuthRegistry.register(bareHost, endpoint.port, endpoint.username, endpoint.password.orEmpty())
                }
                val conn = url.openConnection(Proxy(type, InetSocketAddress(bareHost, endpoint.port)))
                if (type == Proxy.Type.HTTP && endpoint.username != null && conn is HttpURLConnection) {
                    val token = Base64.getEncoder().encodeToString("${endpoint.username}:${endpoint.password.orEmpty()}".toByteArray(Charsets.UTF_8))
                    conn.setRequestProperty("Proxy-Authorization", "Basic $token")
                }
                conn
            }
        } as HttpURLConnection
        val timeoutMs = connectTimeoutSeconds * 1000
        connection.connectTimeout = timeoutMs
        connection.readTimeout = maxOf(timeoutMs, 12_000)
        return connection
    }

    fun bridgeProxy(target: URI, selector: ProxySelector? = ProxySelector.getDefault()): String {
        val route = resolveRoute(target)
        return when (route.kind) {
            ResolvedRouteKind.Direct, ResolvedRouteKind.DomesticDirect, ResolvedRouteKind.PlatformDirect -> ""
            ResolvedRouteKind.Custom, ResolvedRouteKind.PlatformOverride -> route.proxyAddress
            ResolvedRouteKind.System -> runCatching {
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
        }
    }

    fun neteaseHeaderIp(target: URI): String? {
        val host = target.host?.lowercase(Locale.ROOT) ?: return null
        return neteaseRealIp.takeIf {
            it.isNotEmpty() && target.scheme.equals("https", ignoreCase = true) &&
                (host == "music.163.com" || host.endsWith(".music.163.com"))
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NetworkSettings) return false
        return mode == other.mode &&
            proxyAddress == other.proxyAddress &&
            neteaseRealIp == other.neteaseRealIp &&
            routingMode == other.routingMode &&
            platformProxies == other.platformProxies &&
            preferIpv4 == other.preferIpv4 &&
            connectTimeoutSeconds == other.connectTimeoutSeconds &&
            retryCount == other.retryCount &&
            presets == other.presets
    }

    override fun hashCode(): Int {
        var result = mode.hashCode()
        result = 31 * result + proxyAddress.hashCode()
        result = 31 * result + neteaseRealIp.hashCode()
        result = 31 * result + routingMode.hashCode()
        result = 31 * result + platformProxies.hashCode()
        result = 31 * result + preferIpv4.hashCode()
        result = 31 * result + connectTimeoutSeconds
        result = 31 * result + retryCount
        result = 31 * result + presets.hashCode()
        return result
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 12
        const val MIN_CONNECT_TIMEOUT_SECONDS = 1
        const val SLIDER_MIN_CONNECT_TIMEOUT_SECONDS = 5
        const val SLIDER_MAX_CONNECT_TIMEOUT_SECONDS = 60
        const val MAX_CONNECT_TIMEOUT_SECONDS = 600
        const val DEFAULT_RETRY_COUNT = 2
        const val SLIDER_MAX_RETRY_COUNT = 5
        const val MAX_RETRY_COUNT = 50
        const val MAX_PRESETS = 12
        const val DIRECT_OVERRIDE_VALUE = "direct"

        val configurablePlatforms: List<Pair<String, String>> = listOf(
            "instagram" to "Instagram",
            "pixiv" to "Pixiv",
            "youtube" to "YouTube",
            "x" to "X",
            "osu" to "osu!",
            "tiktok" to "TikTok",
            "twitch" to "Twitch",
            "niconico" to "NicoNico",
            "facebook" to "Facebook",
            "soundcloud" to "SoundCloud",
            "reddit" to "Reddit",
            "vimeo" to "Vimeo",
            "bandcamp" to "Bandcamp",
            "bilibili" to "Bilibili",
            "netease" to "网易云",
            "douyin" to "抖音",
            "xiaohongshu" to "小红书",
        )

        private val validPlatformKeys = configurablePlatforms.map { it.first }.toSet()
        private val domesticPlatformKeys = setOf("bilibili", "netease", "douyin", "xiaohongshu")

        fun resolvePlatformForHost(host: String?): String? {
            if (host.isNullOrBlank()) return null
            val h = host.trim().trimEnd('.').lowercase(Locale.ROOT)
            fun matches(suffix: String) = h == suffix || h.endsWith(".$suffix")
            return when {
                matches("bilibili.com") || matches("bilivideo.com") || matches("bilivideo.cn") ||
                    matches("b23.tv") || matches("hdslb.com") || matches("acgvideo.com") -> "bilibili"
                matches("music.163.com") || matches("163.com") || matches("126.net") || matches("163cn.tv") -> "netease"
                matches("douyin.com") || matches("iesdouyin.com") || matches("douyinpic.com") ||
                    matches("douyinvod.com") || matches("douyincdn.com") || matches("bytedance.com") ||
                    matches("byteimg.com") || matches("snssdk.com") -> "douyin"
                matches("xiaohongshu.com") || matches("xhscdn.com") || matches("xhslink.com") -> "xiaohongshu"
                matches("youtube.com") || matches("youtu.be") || matches("googlevideo.com") ||
                    matches("ytimg.com") || matches("ggpht.com") -> "youtube"
                matches("x.com") || matches("twitter.com") || matches("twimg.com") || matches("t.co") -> "x"
                matches("instagram.com") || matches("cdninstagram.com") -> "instagram"
                matches("pixiv.net") || matches("pximg.net") || matches("pixiv.org") -> "pixiv"
                matches("osu.ppy.sh") || matches("ppy.sh") || matches("catboy.best") || matches("nerinyan.moe") -> "osu"
                matches("tiktok.com") || matches("tiktokcdn.com") || matches("tiktokv.com") || matches("musical.ly") -> "tiktok"
                matches("twitch.tv") || matches("ttvnw.net") || matches("jtvnw.net") -> "twitch"
                matches("nicovideo.jp") || matches("nimg.jp") || matches("dmc.nico") || matches("nico.ms") -> "niconico"
                matches("facebook.com") || matches("fb.watch") || matches("fbcdn.net") -> "facebook"
                matches("soundcloud.com") || matches("sndcdn.com") -> "soundcloud"
                matches("reddit.com") || matches("redd.it") || matches("redditmedia.com") || matches("redditstatic.com") -> "reddit"
                matches("vimeo.com") || matches("vimeocdn.com") -> "vimeo"
                matches("bandcamp.com") || matches("bcbits.com") -> "bandcamp"
                else -> null
            }
        }

        fun isDomesticPlatform(platformKey: String?): Boolean =
            platformKey != null && platformKey.lowercase(Locale.ROOT) in domesticPlatformKeys

        fun hasProxyCredentials(value: String?): Boolean =
            !value.isNullOrBlank() && runCatching { parseProxy(value) }.getOrNull()?.username != null

        fun stripProxyCredentials(value: String?): String {
            if (value.isNullOrBlank()) return ""
            val parsed = runCatching { parseProxy(value) }.getOrNull() ?: return ""
            return if (parsed.username != null) "" else parsed.formatted
        }

        fun maskProxyAddress(value: String?): String {
            if (value.isNullOrBlank()) return ""
            if (value.trim().equals(DIRECT_OVERRIDE_VALUE, ignoreCase = true)) return "强制直连"
            return runCatching { parseProxy(value)?.masked }.getOrNull() ?: value.trim()
        }

        fun validatePlatformProxyValue(value: String): String {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.equals(DIRECT_OVERRIDE_VALUE, ignoreCase = true)) return DIRECT_OVERRIDE_VALUE
            return requireNotNull(parseProxy(trimmed)).formatted
        }

        fun validate(
            mode: ProxyMode,
            address: String,
            realIp: String,
            routingMode: ProxyRoutingMode = ProxyRoutingMode.All,
            platformProxies: Map<String, String> = emptyMap(),
            preferIpv4: Boolean = false,
            connectTimeoutSeconds: Int = DEFAULT_CONNECT_TIMEOUT_SECONDS,
            retryCount: Int = DEFAULT_RETRY_COUNT,
            presets: List<ProxyPreset> = emptyList(),
        ): NetworkSettings {
            val proxy = parseProxy(address)
            require(mode != ProxyMode.Custom || proxy != null) { "请输入代理地址。" }
            val cleanOverrides = linkedMapOf<String, String>()
            for ((k, v) in platformProxies) {
                val key = k.trim().lowercase(Locale.ROOT)
                require(key in validPlatformKeys) { "不支持的平台代理覆盖项：$k" }
                val normalized = validatePlatformProxyValue(v)
                if (normalized.isNotEmpty()) cleanOverrides[key] = normalized
            }
            val cleanPresets = mutableListOf<ProxyPreset>()
            val seen = mutableSetOf<String>()
            for (preset in presets) {
                if (cleanPresets.size >= MAX_PRESETS) break
                val name = preset.name.trim()
                require(name.length in 1..40) { "预设名称长度须在 1 到 40 个字符之间。" }
                if (!seen.add(name.lowercase(Locale.ROOT))) continue
                val pProxy = parseProxy(preset.proxyAddress)
                require(preset.mode != ProxyMode.Custom || pProxy != null) { "预设「$name」缺少代理地址。" }
                cleanPresets += ProxyPreset(
                    name = name,
                    mode = preset.mode,
                    proxyAddress = pProxy?.formatted.orEmpty(),
                    routingMode = preset.routingMode,
                    neteaseRealIp = parseRealIp(preset.neteaseRealIp),
                )
            }
            return NetworkSettings(
                mode = mode,
                proxy = proxy,
                neteaseRealIp = parseRealIp(realIp),
                routingMode = routingMode,
                platformProxies = cleanOverrides,
                preferIpv4 = preferIpv4,
                connectTimeoutSeconds = connectTimeoutSeconds.coerceIn(MIN_CONNECT_TIMEOUT_SECONDS, MAX_CONNECT_TIMEOUT_SECONDS),
                retryCount = retryCount.coerceIn(0, MAX_RETRY_COUNT),
                presets = cleanPresets,
            )
        }

        fun restore(
            mode: String?,
            address: String?,
            realIp: String?,
            routingMode: String? = null,
            platformProxiesJson: String? = null,
            preferIpv4: Boolean = false,
            connectTimeoutSeconds: Int = DEFAULT_CONNECT_TIMEOUT_SECONDS,
            retryCount: Int = DEFAULT_RETRY_COUNT,
            presetsJson: String? = null,
        ): NetworkSettings {
            val proxy = runCatching { parseProxy(address.orEmpty()) }.getOrNull()
            val parsedMode = ProxyMode.entries.firstOrNull { it.name == mode } ?: ProxyMode.System
            val safeMode = if (parsedMode == ProxyMode.Custom && proxy == null) ProxyMode.System else parsedMode
            val safeIp = runCatching { parseRealIp(realIp.orEmpty()) }.getOrDefault("")
            val safeRouting = ProxyRoutingMode.entries.firstOrNull { it.name == routingMode } ?: ProxyRoutingMode.All
            val overrides = linkedMapOf<String, String>()
            if (!platformProxiesJson.isNullOrBlank()) {
                runCatching {
                    val obj = JSONObject(platformProxiesJson)
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next().trim().lowercase(Locale.ROOT)
                        if (k !in validPlatformKeys) continue
                        val normalized = runCatching { validatePlatformProxyValue(obj.optString(k)) }.getOrNull()
                        if (!normalized.isNullOrEmpty()) overrides[k] = normalized
                    }
                }
            }
            val presets = mutableListOf<ProxyPreset>()
            if (!presetsJson.isNullOrBlank()) {
                runCatching {
                    val arr = JSONArray(presetsJson)
                    val seen = mutableSetOf<String>()
                    for (i in 0 until arr.length()) {
                        if (presets.size >= MAX_PRESETS) break
                        val o = arr.optJSONObject(i) ?: continue
                        val name = o.optString("name").trim()
                        if (name.isEmpty() || name.length > 40 || !seen.add(name.lowercase(Locale.ROOT))) continue
                        val pMode = ProxyMode.entries.firstOrNull { it.name == o.optString("mode") } ?: ProxyMode.System
                        val pRouting = ProxyRoutingMode.entries.firstOrNull { it.name == o.optString("routingMode") } ?: ProxyRoutingMode.All
                        val pProxy = runCatching { parseProxy(o.optString("proxyAddress")) }.getOrNull()
                        if (pMode == ProxyMode.Custom && pProxy == null) continue
                        val pIp = runCatching { parseRealIp(o.optString("neteaseRealIp")) }.getOrDefault("")
                        presets += ProxyPreset(name, pMode, pProxy?.formatted.orEmpty(), pRouting, pIp)
                    }
                }
            }
            return NetworkSettings(
                mode = safeMode,
                proxy = proxy,
                neteaseRealIp = safeIp,
                routingMode = safeRouting,
                platformProxies = overrides,
                preferIpv4 = preferIpv4,
                connectTimeoutSeconds = connectTimeoutSeconds.coerceIn(MIN_CONNECT_TIMEOUT_SECONDS, MAX_CONNECT_TIMEOUT_SECONDS),
                retryCount = retryCount.coerceIn(0, MAX_RETRY_COUNT),
                presets = presets,
            )
        }

        internal fun encodePlatformProxies(map: Map<String, String>): String {
            if (map.isEmpty()) return ""
            val obj = JSONObject()
            for ((k, v) in map) obj.put(k, v)
            return obj.toString()
        }

        internal fun encodePresets(list: List<ProxyPreset>): String {
            if (list.isEmpty()) return ""
            val arr = JSONArray()
            for (p in list) {
                arr.put(JSONObject().apply {
                    put("name", p.name)
                    put("mode", p.mode.name)
                    put("proxyAddress", p.proxyAddress)
                    put("routingMode", p.routingMode.name)
                    put("neteaseRealIp", p.neteaseRealIp)
                })
            }
            return arr.toString()
        }

        private fun validPercentEncoding(value: String): Boolean {
            var i = 0
            while (i < value.length) {
                if (value[i] == '%') {
                    if (i + 2 >= value.length || !isHex(value[i + 1]) || !isHex(value[i + 2])) return false
                    i += 3
                    continue
                }
                i++
            }
            return true
        }

        private fun isHex(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

        private fun parseProxy(value: String): ParsedProxyEndpoint? {
            val address = value.trim(' ')
            if (address.isEmpty()) return null
            val error = "代理地址须为 http://、socks5:// 或 socks5h://，可选用户名密码（如 http://user:pass@127.0.0.1:7890）。"
            require(address.length <= 512 && address.none { it.isWhitespace() || it.isISOControl() || it in "\\?#" }) { error }
            val sep = address.indexOf("://")
            require(sep > 0) { error }
            val scheme = address.substring(0, sep).lowercase(Locale.ROOT)
            require(scheme == "http" || scheme == "socks5" || scheme == "socks5h") { error }

            var authority = address.substring(sep + 3)
            if (authority.endsWith('/')) authority = authority.dropLast(1)
            require(authority.isNotEmpty() && '/' !in authority) { error }

            var username: String? = null
            var password: String? = null
            val hostPort: String
            val atIndex = authority.lastIndexOf('@')
            if (atIndex >= 0) {
                val userInfo = authority.substring(0, atIndex)
                hostPort = authority.substring(atIndex + 1)
                require(userInfo.isNotEmpty() && hostPort.isNotEmpty() && '@' !in userInfo && '@' !in hostPort) { error }
                val colon = userInfo.indexOf(':')
                val rawUser = if (colon < 0) userInfo else userInfo.substring(0, colon)
                val rawPass = if (colon < 0) "" else userInfo.substring(colon + 1)
                require(rawUser.isNotEmpty() && validPercentEncoding(rawUser) && validPercentEncoding(rawPass)) { error }
                val decodedUser = URLDecoder.decode(rawUser.replace("+", "%2B"), "UTF-8")
                val decodedPass = URLDecoder.decode(rawPass.replace("+", "%2B"), "UTF-8")
                require(decodedUser.isNotEmpty() && decodedUser.none(Char::isISOControl) && decodedPass.none(Char::isISOControl)) { error }
                username = decodedUser
                password = decodedPass
            } else {
                hostPort = authority
            }

            require(hostPort.isNotEmpty() && !hostPort.endsWith(':') && '%' !in hostPort && '@' !in hostPort) { error }
            val uri = try { URI("$scheme://$hostPort") } catch (_: URISyntaxException) { throw IllegalArgumentException(error) }
            val host = requireNotNull(uri.host) { error }
            require(uri.rawQuery == null && uri.rawFragment == null && (uri.rawPath.isEmpty() || uri.rawPath == "/") &&
                (uri.port == -1 || uri.port in 1..65535)) { error }
            val asciiHost = requireNotNull(normalizeProxyHost(host)) { error }
            val port = if (uri.port != -1) uri.port else if (scheme == "http") 80 else 1080
            val normalizedUri = URI(scheme, null, asciiHost, port, null, null, null)
            require('%' !in normalizedUri.toASCIIString()) { error }
            return ParsedProxyEndpoint(scheme, asciiHost, port, username, password)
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

private object ProxyAuthRegistry {
    private val credentials = ConcurrentHashMap<String, PasswordAuthentication>()
    @Volatile private var installed = false

    fun register(host: String, port: Int, username: String, password: String) {
        credentials["${host.lowercase(Locale.ROOT)}:$port"] = PasswordAuthentication(username, password.toCharArray())
        if (!installed) {
            synchronized(this) {
                if (!installed) {
                    Authenticator.setDefault(object : Authenticator() {
                        override fun getPasswordAuthentication(): PasswordAuthentication? {
                            if (requestorType != RequestorType.PROXY) return null
                            val hostKey = (requestingHost ?: requestingSite?.hostName)?.lowercase(Locale.ROOT) ?: return null
                            return credentials["$hostKey:$requestingPort"]
                        }
                    })
                    installed = true
                }
            }
        }
    }
}

internal class NetworkSettingsStore(private val prefs: SharedPreferences) {
    private val settings = MutableStateFlow(
        NetworkSettings.restore(
            mode = prefs.getString("networkProxyMode", null),
            address = prefs.getString("networkProxyAddress", null),
            realIp = prefs.getString("neteaseRealIp", null),
            routingMode = prefs.getString("networkRoutingMode", null),
            platformProxiesJson = prefs.getString("networkPlatformProxies", null),
            preferIpv4 = prefs.getBoolean("networkPreferIpv4", false),
            connectTimeoutSeconds = prefs.getInt("networkConnectTimeout", NetworkSettings.DEFAULT_CONNECT_TIMEOUT_SECONDS),
            retryCount = prefs.getInt("networkRetryCount", NetworkSettings.DEFAULT_RETRY_COUNT),
            presetsJson = prefs.getString("networkPresets", null),
        ).also(::applyJvmStackPreference),
    )
    val values = settings.asStateFlow()
    val current: NetworkSettings get() = settings.value

    fun save(value: NetworkSettings) {
        prefs.edit {
            putString("networkProxyMode", value.mode.name)
            putString("networkProxyAddress", value.proxyAddress)
            putString("neteaseRealIp", value.neteaseRealIp)
            putString("networkRoutingMode", value.routingMode.name)
            putString("networkPlatformProxies", NetworkSettings.encodePlatformProxies(value.platformProxies))
            putBoolean("networkPreferIpv4", value.preferIpv4)
            putInt("networkConnectTimeout", value.connectTimeoutSeconds)
            putInt("networkRetryCount", value.retryCount)
            putString("networkPresets", NetworkSettings.encodePresets(value.presets))
        }
        applyJvmStackPreference(value)
        settings.value = value
    }

    private fun applyJvmStackPreference(value: NetworkSettings) {
        runCatching {
            System.setProperty("java.net.preferIPv4Stack", value.preferIpv4.toString())
            System.setProperty("java.net.preferIPv6Addresses", (!value.preferIpv4).toString())
        }
    }
}
