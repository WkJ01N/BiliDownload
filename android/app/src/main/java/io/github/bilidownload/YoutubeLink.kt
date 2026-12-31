package io.github.bilidownload

import java.net.URI
import java.net.URLDecoder

data class YoutubeLink(val video: String?, val playlist: String?, val music: Boolean = false) {
    companion object {
        fun parse(text: String): YoutubeLink? = runCatching {
            val uri = URI(text)
            if (uri.scheme !in setOf("http", "https") || uri.port != -1 || uri.userInfo != null) return null
            val query = uri.rawQuery.orEmpty().split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            }
            val path = uri.path.trimEnd('/')
            val video = when (uri.host?.lowercase()) {
                "youtu.be" -> if (path.startsWith("/shorts/")) path.removePrefix("/shorts/") else path.removePrefix("/")
                "youtube.com", "m.youtube.com", "www.youtube.com", "music.youtube.com" -> when {
                    path == "/watch" -> query["v"]
                    path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
                    path.startsWith("/live/") -> path.removePrefix("/live/")
                    path.startsWith("/embed/") -> path.removePrefix("/embed/")
                    path.startsWith("/v/") -> path.removePrefix("/v/")
                    path == "/playlist" -> null
                    else -> return null
                }
                else -> return null
            }
            if (video != null && !video.matches(Regex("[a-zA-Z0-9_-]{11}"))) return null
            val list = query["list"]?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{2,128}")) }
            if (video == null && list == null) null else YoutubeLink(video, list, uri.host.equals("music.youtube.com", true))
        }.getOrNull()
    }
}

object YoutubeCookies {
    const val MAX_BYTES = 128 * 1024
    private val YOUTUBE_AUTH_KEYS = setOf("SID", "SAPISID", "__Secure-1PSID", "__Secure-3PSID", "__Secure-3PAPISID")

    private data class ExternalCookieSpec(
        val domains: List<String>,
        val authKeys: Set<String>,
    )

    private val externalSpecs = mapOf(
        BridgePlatform.Douyin to ExternalCookieSpec(
            domains = listOf("douyin.com", "iesdouyin.com"),
            authKeys = setOf("sessionid", "sessionid_ss", "sid_tt", "uid_tt", "sid_guard"),
        ),
        BridgePlatform.Xiaohongshu to ExternalCookieSpec(
            domains = listOf("xiaohongshu.com"),
            authKeys = setOf("id_token", "web_session"),
        ),
        BridgePlatform.Instagram to ExternalCookieSpec(
            domains = listOf("instagram.com"),
            authKeys = setOf("sessionid", "ds_user_id"),
        ),
        BridgePlatform.Pixiv to ExternalCookieSpec(
            domains = listOf("pixiv.net"),
            authKeys = setOf("PHPSESSID"),
        ),
        BridgePlatform.Osu to ExternalCookieSpec(
            domains = listOf("osu.ppy.sh", "ppy.sh"),
            authKeys = setOf("osu_session"),
        ),
        BridgePlatform.NicoNico to ExternalCookieSpec(
            domains = listOf("nicovideo.jp"),
            authKeys = setOf("user_session"),
        ),
        BridgePlatform.Facebook to ExternalCookieSpec(
            domains = listOf("facebook.com"),
            authKeys = setOf("c_user", "xs"),
        ),
        BridgePlatform.TikTok to ExternalCookieSpec(
            domains = listOf("tiktok.com"),
            authKeys = setOf("sessionid", "sessionid_ss", "sid_tt", "uid_tt", "sid_guard"),
        ),
        BridgePlatform.Twitch to ExternalCookieSpec(
            domains = listOf("twitch.tv"),
            authKeys = setOf("auth-token"),
        ),
        BridgePlatform.Reddit to ExternalCookieSpec(
            domains = listOf("reddit.com"),
            authKeys = setOf("reddit_session", "token_v2"),
        ),
        BridgePlatform.Bandcamp to ExternalCookieSpec(
            domains = listOf("bandcamp.com"),
            authKeys = setOf("identity", "client_id", "BACKENDID3"),
        ),
    )

    fun isAuthenticatedNicoSession(value: String?): Boolean {
        if (value.isNullOrBlank() || !value.startsWith("user_session_")) return false
        val rest = value.removePrefix("user_session_")
        val sep = rest.indexOf('_')
        if (sep <= 0 || rest.length - sep - 1 < 8) return false
        for (i in 0 until sep) if (rest[i] !in '0'..'9') return false
        return true
    }

    fun isAuthenticatedPixivSessionId(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        val sep = value.indexOf('_')
        if (sep <= 0 || value.length - sep - 1 < 8) return false
        for (i in 0 until sep) if (value[i] !in '0'..'9') return false
        for (i in (sep + 1) until value.length) {
            val ch = value[i]
            if (!(ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '-')) return false
        }
        return true
    }

    fun isExternalAuthCookie(platform: BridgePlatform, name: String, value: String, strict: Boolean = true): Boolean {
        if (name.isBlank() || value.isEmpty()) return false
        return when (platform) {
            BridgePlatform.Douyin ->
                name in setOf("sessionid", "sessionid_ss", "sid_tt", "uid_tt", "sid_guard") && value.length >= 8
            BridgePlatform.Xiaohongshu -> when (name) {
                "id_token" -> value.length >= 8
                "web_session" -> if (strict) value.startsWith("0400") && value.length >= 20 else value.length >= 16
                else -> false
            }
            BridgePlatform.Instagram -> when (name) {
                "sessionid" -> value.length >= 10
                "ds_user_id" -> value.all { it in '0'..'9' }
                else -> false
            }
            BridgePlatform.Pixiv -> name == "PHPSESSID" && isAuthenticatedPixivSessionId(value)
            BridgePlatform.Osu -> name == "osu_session" && value.length >= 16
            BridgePlatform.NicoNico -> name == "user_session" && isAuthenticatedNicoSession(value)
            BridgePlatform.Facebook -> when (name) {
                "c_user" -> value.length >= 4 && value.all { it in '0'..'9' }
                "xs" -> value.length >= 12
                else -> false
            }
            BridgePlatform.TikTok ->
                name in setOf("sessionid", "sessionid_ss", "sid_tt", "uid_tt", "sid_guard") && value.length >= 8
            BridgePlatform.Twitch -> name == "auth-token" && value.length >= 12
            BridgePlatform.Reddit -> when (name) {
                "reddit_session" -> value.length >= 12
                "token_v2" -> if (strict) isAuthenticatedRedditTokenV2(value) else value.length >= 12
                "session_tracker" -> !strict && value.length >= 12
                else -> false
            }
            BridgePlatform.Bandcamp -> if (strict) {
                name == "identity" && value.length >= 8
            } else {
                (name in setOf("identity", "client_id", "BACKENDID3", "js_logged_in") ||
                    name.startsWith("_fs", ignoreCase = true) || name.startsWith("cf_", ignoreCase = true)) && value.length >= 4
            }
            else -> false
        }
    }

    fun isAuthenticatedRedditTokenV2(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        val parts = value.split('.')
        if (parts.size != 3 || parts[1].length < 4) return false
        val decodedBytes = decodeBase64Url(parts[1]) ?: return false
        val json = runCatching { String(decodedBytes, Charsets.UTF_8) }.getOrNull() ?: return false
        return runCatching {
            val obj = org.json.JSONObject(json)
            if (obj.has("logged_in")) {
                return@runCatching obj.optBoolean("logged_in", false)
            }
            val sub = obj.optString("sub").trim()
            if (sub.isEmpty() || sub == "t2_0" || sub.startsWith("lo_", ignoreCase = true) ||
                sub.startsWith("loid", ignoreCase = true)
            ) {
                return@runCatching false
            }
            sub.startsWith("t2_") || !obj.has("loid")
        }.getOrDefault(false)
    }

    private fun decodeBase64Url(input: String): ByteArray? {
        val clean = input.trim().trimEnd('=')
        if (clean.isEmpty()) return null
        val out = ByteArray((clean.length * 3) / 4 + 2)
        var outLen = 0
        var buf = 0
        var bits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '-', '+' -> 62
                '_', '/' -> 63
                else -> return null
            }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[outLen++] = ((buf ushr bits) and 0xFF).toByte()
            }
        }
        return out.copyOf(outLen)
    }

    fun hasAuthCookies(cookieHeaders: Collection<String>, x: Boolean): Boolean {
        for (header in cookieHeaders) {
            for (part in header.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (value.isEmpty()) continue
                if (x && name == "auth_token") return true
                if (!x && name in YOUTUBE_AUTH_KEYS) return true
            }
        }
        return false
    }

    fun hasExternalAuthCookies(platform: BridgePlatform, cookieHeaders: Collection<String>): Boolean {
        if (platform !in externalSpecs) return false
        for (header in cookieHeaders) {
            for (part in header.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (isExternalAuthCookie(platform, name, value, strict = true)) return true
            }
        }
        return false
    }

    fun fromExternalWebViewCookies(
        platform: BridgePlatform,
        domainHeaders: List<Pair<String, String>>,
        now: Long = System.currentTimeMillis() / 1000,
        webViewConfirmedLogin: Boolean = false,
    ): String {
        if (platform !in externalSpecs) throw BiliException("${platform.label} 暂不支持会话登录。")
        val merged = linkedMapOf<Pair<String, String>, String>()
        var hasAuth = false
        var hasRelaxedAuth = false
        for ((domain, header) in domainHeaders) {
            val cleanDomain = domain.trim().trimStart('.').lowercase()
            if (cleanDomain.isEmpty()) continue
            for (part in header.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (name.isEmpty() || value.isEmpty() || name.any(Char::isISOControl) || value.any(Char::isISOControl)) continue
                merged[cleanDomain to name] = value
                if (isExternalAuthCookie(platform, name, value, strict = true)) hasAuth = true
                if (isExternalAuthCookie(platform, name, value, strict = false)) hasRelaxedAuth = true
            }
        }
        if (!hasAuth && !(webViewConfirmedLogin && hasRelaxedAuth)) {
            throw BiliException("尚未检测到 ${platform.label} 登录状态，请先完成网页登录。")
        }
        val raw = merged.entries.joinToString("\n") { (key, value) ->
            val (host, name) = key
            ".$host\tTRUE\t/\tTRUE\t0\t$name\t$value"
        }
        return filterExternal(platform, raw, now)
    }

    fun filterExternal(platform: BridgePlatform, text: String, now: Long = System.currentTimeMillis() / 1000): String {
        val spec = externalSpecs[platform] ?: throw BiliException("${platform.label} 暂不支持会话导入。")
        return filterDomains(text, spec.domains, platform.label, now)
    }

    fun fromWebViewCookies(
        domainHeaders: List<Pair<String, String>>,
        x: Boolean,
        now: Long = System.currentTimeMillis() / 1000,
    ): String {
        val merged = linkedMapOf<Pair<String, String>, String>()
        for ((domain, header) in domainHeaders) {
            val cleanDomain = domain.trim().trimStart('.').lowercase()
            if (cleanDomain.isEmpty()) continue
            for (part in header.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (name.isEmpty() || value.isEmpty() || name.any(Char::isISOControl) || value.any(Char::isISOControl)) continue
                merged[cleanDomain to name] = value
            }
        }
        if (!hasAuthCookies(domainHeaders.map { it.second }, x)) {
            throw BiliException(
                if (x) "尚未检测到 X 登录状态，请先完成网页登录。" else "尚未检测到 YouTube 登录状态，请先完成网页登录。",
                if (x) BiliErrorKind.XSession else BiliErrorKind.YoutubeSession,
            )
        }
        val raw = merged.entries.joinToString("\n") { (key, value) ->
            val (host, name) = key
            ".$host\tTRUE\t/\tTRUE\t0\t$name\t$value"
        }
        return filter(raw, now, x)
    }

    fun filter(text: String, now: Long = System.currentTimeMillis() / 1000, x: Boolean = false): String =
        filterDomains(text, if (x) listOf("twitter.com", "x.com") else listOf("youtube.com"), if (x) "X" else "YouTube", now)

    private fun filterDomains(text: String, domains: List<String>, label: String, now: Long): String {
        val rows = text.lineSequence().mapNotNull { line ->
            val fields = line.removePrefix("#HttpOnly_").split('\t').toMutableList()
            if (fields.size != 7 || fields.any { it.any(Char::isISOControl) }) return@mapNotNull null
            val host = fields[0].trimStart('.').lowercase()
            val expires = fields[4].toLongOrNull() ?: return@mapNotNull null
            if (domains.none { host == it || host.endsWith(".$it") } ||
                fields[1] !in setOf("TRUE", "FALSE") || fields[3] !in setOf("TRUE", "FALSE") ||
                !fields[2].startsWith("/") || fields[5].isEmpty() || fields[6].isEmpty() ||
                (expires != 0L && expires <= now)) return@mapNotNull null
            fields[0] = if (fields[1] == "TRUE") ".$host" else host
            fields.joinToString("\t")
        }.toList()
        if (rows.isEmpty()) throw BiliException("文件中没有有效的 $label 会话记录。")
        return "# Netscape HTTP Cookie File\n" + rows.joinToString("\n") + "\n"
    }
}
