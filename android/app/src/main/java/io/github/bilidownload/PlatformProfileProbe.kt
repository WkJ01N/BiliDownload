package io.github.bilidownload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

internal object PlatformProfileProbe {
    private const val YOUTUBE_ORIGIN = "https://www.youtube.com"
    private const val X_ORIGIN = "https://x.com"
    // Public X web client bearer token used by x.com first-party web requests.
    private const val X_WEB_BEARER =
        "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"
    private const val INSTAGRAM_WEB_APP_ID = "936619743392459"
    private const val INSTAGRAM_MOBILE_UA =
        "Instagram 275.0.0.27.98 Android (33/13; 420dpi; 1080x2400; Google; Pixel 7; panther; panther; en_US; 458229258)"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val MOBILE_BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val YT_HANDLE_REGEX = Regex("\"channelHandle\":\\{\"simpleText\":\"((?:\\\\.|[^\"\\\\])*)\"")
    private val YT_HANDLE_RUNS_REGEX = Regex("\"channelHandle\":\\{\"runs\":\\[\\{\"text\":\"((?:\\\\.|[^\"\\\\])*)\"")
    private val YT_NAME_REGEX = Regex("\"accountName\":\\{\"simpleText\":\"((?:\\\\.|[^\"\\\\])*)\"")
    private val YT_NAME_RUNS_REGEX = Regex("\"accountName\":\\{\"runs\":\\[\\{\"text\":\"((?:\\\\.|[^\"\\\\])*)\"")
    private val YT_HEADER_HANDLE_REGEX = Regex("\"handle\":\\{\"content\":\"(@(?:\\\\.|[^\"\\\\])+)\"")
    private val YT_METADATA_HANDLE_REGEX = Regex("\"metadataParts\":\\[\\{\"text\":\\{\"content\":\"(@(?:\\\\.|[^\"\\\\])+)\"")
    private val YT_PAGE_TITLE_REGEX = Regex("\"pageHeaderViewModel\":\\{\"pageTitle\":\"((?:\\\\.|[^\"\\\\]){1,80})\"")
    private val YT_PAGE_HEADER_TITLE_REGEX = Regex("\"pageHeaderViewModel\":\\{[\\s\\S]{0,600}?\"dynamicTextViewModel\":\\{\"text\":\\{\"content\":\"((?:\\\\.|[^\"\\\\]){1,80})\"")
    private val YT_ACCOUNT_BYLINE_REGEX = Regex("\"accountByline\":\\{\"simpleText\":\"((?:\\\\.|[^\"\\\\]){1,80})\"")
    private val YT_EMAIL_SIMPLE_REGEX = Regex("\"email\":\\{\"simpleText\":\"((?:\\\\.|[^\"\\\\]){3,80}@[^\"\\\\]{2,80})\"")
    private val X_HANDLE_IN_PARENS = Regex("\\(@([A-Za-z0-9_]{1,32})\\)$")
    private val X_BARE_HANDLE = Regex("^[A-Za-z0-9_]{1,32}$")
    private val DOUYIN_TITLE_REGEX = Regex("^(.+?)的(?:抖音|主页)\\s*[-–—]\\s*抖音$")
    private val DOUYIN_EMBEDDED_NICK = Regex("\"(?:screen_name|nickname)\":\"((?:\\\\.|[^\"\\\\]){1,60})\"")
    private val IG_VIEWER_USERNAME = Regex("\"viewer\":\\{[^\\}]{0,500}\"username\":\"((?:\\\\.|[^\"\\\\]){1,40})\"")
    private val DIGITS_AFTER_EQ = Regex("=(\\d{4,})")
    private val OSU_CURRENT_USER_REGEX = Regex("<script[^>]+id=[\"']json-current-user[\"'][^>]*>(.*?)</script>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val OSU_USER_SCRIPT_REGEX = Regex("<script[^>]+id=[\"']json-user[\"'][^>]*>(.*?)</script>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val OSU_DATA_ATTR_REGEX = Regex("data-(?:current-user|initial-data)=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val OSU_CURRENT_USER_INLINE_REGEX = Regex("(?:current_user|currentUser)[\"'\\s:=]+\\{[^\\}]{0,500}\"username\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\]){1,40})\"")
    private val OSU_PLAYER_TITLE_REGEX = Regex("^(.+?)\\s*[·•|\\-]\\s*(?:player info|玩家信息|玩家資訊|プレイヤー情報)(?:\\s*\\|\\s*osu!)?$", RegexOption.IGNORE_CASE)
    private val OSU_OG_TITLE_REGEX = Regex("<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val OSU_META_USER_ID_REGEX = Regex("<meta[^>]+name=[\"']current-user-id[\"'][^>]+content=[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE)
    private val OSU_DATA_USER_ID_REGEX = Regex("data-user-id=[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE)
    private val OSU_CURRENT_USER_ID_INLINE_REGEX = Regex("(?:current_user|currentUser)[\"'\\s:=]+\\{[^\\}]{0,300}\"id\"\\s*:\\s*(\\d+)")
    private val OSU_AVATAR_USER_LINK_REGEX = Regex("js-current-user-avatar[^>]{0,200}users/(\\d+)", RegexOption.IGNORE_CASE)
    private val OSU_AVATAR_USER_LINK_REVERSE_REGEX = Regex("users/(\\d+)[^>]{0,200}js-current-user-avatar", RegexOption.IGNORE_CASE)
    private val OSU_USER_URL_ID_REGEX = Regex("^/users/(\\d+)(?:/|$)", RegexOption.IGNORE_CASE)
    private val FB_VIEWER_ACTOR_REGEX = Regex("\"viewer\"\\s*:\\s*\\{\\s*\"actor\"\\s*:\\s*\\{[^\\}]{0,400}\"name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\]){1,80})\"")
    private val HTML_TITLE_REGEX = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun parseNetscapeCookies(netscape: String?, nowSeconds: Long = System.currentTimeMillis() / 1000L): Map<String, String> {
        if (netscape.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (rawLine in netscape.split('\n')) {
            var line = rawLine.trimEnd('\r').trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#HttpOnly_", ignoreCase = true)) {
                line = line.substring("#HttpOnly_".length)
            } else if (line.startsWith("#")) {
                continue
            }
            val cols = line.split('\t')
            if (cols.size < 7) continue
            val name = cols[5].trim()
            val value = cols[6].trim()
            if (name.isEmpty() || value.isEmpty()) continue
            val expires = cols[4].toLongOrNull() ?: 0L
            if (expires > 0L && expires <= nowSeconds) continue
            result[name] = value
        }
        return result
    }

    fun buildYoutubeSapisidHash(
        sapisid: String,
        unixSeconds: Long,
        origin: String = YOUTUBE_ORIGIN,
        scheme: String = "SAPISIDHASH",
    ): String {
        val payload = "$unixSeconds $sapisid $origin"
        val digest = MessageDigest.getInstance("SHA-1").digest(payload.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "$scheme ${unixSeconds}_$hex"
    }

    fun buildYoutubeAuthorizationHeader(
        cookies: Map<String, String>,
        unixSeconds: Long,
        origin: String = YOUTUBE_ORIGIN,
    ): String? {
        val tokens = mutableListOf<String>()
        cookies["SAPISID"]?.takeIf { it.isNotEmpty() }?.let {
            tokens += buildYoutubeSapisidHash(it, unixSeconds, origin, "SAPISIDHASH")
        }
        cookies["__Secure-1PAPISID"]?.takeIf { it.isNotEmpty() }?.let {
            tokens += buildYoutubeSapisidHash(it, unixSeconds, origin, "SAPISID1PHASH")
        }
        cookies["__Secure-3PAPISID"]?.takeIf { it.isNotEmpty() }?.let {
            if (tokens.isEmpty()) tokens += buildYoutubeSapisidHash(it, unixSeconds, origin, "SAPISIDHASH")
            tokens += buildYoutubeSapisidHash(it, unixSeconds, origin, "SAPISID3PHASH")
        }
        return tokens.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    fun parseYoutubeAccountMenuUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        val trimmed = json.trimStart().let { s ->
            if (s.startsWith(")]}'")) {
                val nl = s.indexOf('\n')
                if (nl >= 0) s.substring(nl + 1) else s.substring(4)
            } else s
        }
        return runCatching {
            val root = JSONObject(trimmed)
            findObjectByKey(root, "activeAccountHeaderRenderer")?.let { header ->
                val resolved = cleanUsername(readYoutubeText(header.optJSONObject("accountName")))
                    ?: cleanUsername(readYoutubeText(header.optJSONObject("channelHandle")))
                    ?: cleanUsername(readYoutubeText(header.optJSONObject("email")))
                if (resolved != null) return@runCatching resolved
            }
            findObjectByKey(root, "googleAccountHeaderRenderer")?.let { header ->
                val resolved = cleanUsername(readYoutubeText(header.optJSONObject("name")))
                    ?: cleanUsername(readYoutubeText(header.optJSONObject("email")))
                if (resolved != null) return@runCatching resolved
            }
            findAccountItemUsername(root)
        }.getOrNull()
    }

    fun parseYoutubeHtmlUsername(html: String?): String? {
        if (html.isNullOrBlank()) return null
        for (regex in listOf(
            YT_HANDLE_REGEX,
            YT_HANDLE_RUNS_REGEX,
            YT_METADATA_HANDLE_REGEX,
            YT_HEADER_HANDLE_REGEX,
            YT_NAME_REGEX,
            YT_NAME_RUNS_REGEX,
            YT_PAGE_HEADER_TITLE_REGEX,
            YT_PAGE_TITLE_REGEX,
            YT_ACCOUNT_BYLINE_REGEX,
            YT_EMAIL_SIMPLE_REGEX,
        )) {
            regex.find(html)?.groupValues?.getOrNull(1)?.let { raw ->
                cleanUsername(decodeJsonString(raw))?.let { return it }
            }
        }
        return null
    }

    fun normalizeXUsername(raw: String?): String? {
        val clean = cleanUsername(raw) ?: return null
        X_HANDLE_IN_PARENS.find(clean)?.groupValues?.getOrNull(1)?.let { return "@$it" }
        val trimmed = clean.trimStart('@')
        return if (X_BARE_HANDLE.matches(trimmed)) "@$trimmed" else clean
    }

    fun parseXAccountUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            formatHandleOnly(root.optString("screen_name"))
        }.getOrNull()
    }

    fun extractXUserId(twidCookie: String?): String? {
        if (twidCookie.isNullOrBlank()) return null
        val decoded = runCatching { URLDecoder.decode(twidCookie, "UTF-8") }.getOrDefault(twidCookie)
        return DIGITS_AFTER_EQ.find(decoded)?.groupValues?.getOrNull(1)
    }

    fun parseXHomeHtmlUsername(html: String?, twidCookie: String? = null): String? {
        if (html.isNullOrBlank()) return null
        val uid = extractXUserId(twidCookie)
        if (!uid.isNullOrEmpty()) {
            val idx = html.indexOf("\"$uid\":{")
            if (idx >= 0) {
                val slice = html.substring(idx, minOf(idx + 4096, html.length))
                val formatted = formatHandleOnly(extractJsonField(slice, "screen_name"))
                if (formatted != null) return formatted
            }
        }
        return formatHandleOnly(extractJsonField(html, "screen_name"))
    }

    fun parseDouyinAccountUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            if (root.has("error_code") && root.optInt("error_code", 0) != 0) return@runCatching null
            if (root.has("status_code") && root.optInt("status_code", 0) != 0) return@runCatching null
            root.optJSONObject("data")?.let { data ->
                if (data.has("error_code") && data.optInt("error_code", 0) != 0) return@runCatching null
                if (data.has("is_login") && !data.optBoolean("is_login", true)) return@runCatching null
                if (data.has("not_logged_in") && data.optInt("not_logged_in", 0) != 0) return@runCatching null
                val candidate = cleanUsername(data.optString("screen_name"))
                    ?: cleanUsername(data.optString("nickname"))
                    ?: cleanUsername(data.optString("name"))
                    ?: cleanUsername(data.optString("unique_id"))
                if (candidate != null) return@runCatching candidate
            }
            root.optJSONObject("user")?.let { user ->
                val candidate = cleanUsername(user.optString("nickname"))
                    ?: cleanUsername(user.optString("screen_name"))
                    ?: cleanUsername(user.optString("unique_id"))
                if (candidate != null) return@runCatching candidate
            }
            null
        }.getOrNull()
    }

    fun parseDouyinHtmlUsername(html: String?): String? {
        if (html.isNullOrBlank()) return null
        HTML_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()?.let { title ->
            DOUYIN_TITLE_REGEX.find(title)?.groupValues?.getOrNull(1)?.let { name ->
                cleanUsername(name)?.let { return it }
            }
        }
        DOUYIN_EMBEDDED_NICK.find(html)?.groupValues?.getOrNull(1)?.let { raw ->
            cleanUsername(decodeJsonString(raw))?.let { return it }
        }
        return null
    }

    fun parseXiaohongshuAccountUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            if (root.has("success") && !root.optBoolean("success", true)) return@runCatching null
            val data = root.optJSONObject("data") ?: return@runCatching null
            if (data.optBoolean("guest", false)) return@runCatching null
            cleanUsername(data.optString("nickname")) ?: cleanUsername(data.optString("red_id"))
        }.getOrNull()
    }

    fun parseInstagramAccountUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            root.optJSONObject("form_data")?.let { form ->
                formatNameAndHandle(form.optString("first_name"), form.optString("username"))?.let { return@runCatching it }
            }
            val user = root.optJSONObject("user") ?: root
            formatNameAndHandle(user.optString("full_name"), user.optString("username"))
        }.getOrNull()
    }

    fun parseInstagramHtmlUsername(html: String?): String? {
        if (html.isNullOrBlank()) return null
        val idx = html.indexOf("PolarisViewer")
        if (idx >= 0) {
            val slice = html.substring(idx, minOf(idx + 2048, html.length))
            val username = extractJsonField(slice, "username")
            val fullName = extractJsonField(slice, "full_name")
            formatNameAndHandle(fullName, username)?.let { return it }
        }
        IG_VIEWER_USERNAME.find(html)?.groupValues?.getOrNull(1)?.let { raw ->
            formatHandleOnly(decodeJsonString(raw))?.let { return it }
        }
        return null
    }

    fun extractPixivUserId(phpSessionId: String?): String? {
        if (!YoutubeCookies.isAuthenticatedPixivSessionId(phpSessionId)) return null
        val sep = phpSessionId!!.indexOf('_')
        return if (sep > 0) phpSessionId.substring(0, sep) else null
    }

    fun parsePixivAccountUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            if (root.optBoolean("error", false)) return@runCatching null
            val body = root.optJSONObject("body") ?: return@runCatching null
            body.optJSONObject("user_status")?.let { status ->
                if (status.has("is_logged_in") && !status.optBoolean("is_logged_in", true)) return@runCatching null
                return@runCatching cleanUsername(status.optString("user_name"))
                    ?: cleanUsername(status.optString("user_account"))
            }
            cleanUsername(body.optString("name")) ?: cleanUsername(body.optString("user_name"))
        }.getOrNull()
    }

    fun cleanUsername(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val clean = buildString(minOf(raw.length, 80)) {
            for (ch in raw.trim()) {
                if (length >= 80) break
                if (ch.isISOControl()) continue
                append(ch)
            }
        }.trim()
        if (clean.isEmpty()) return null
        if (clean.equals("Sign in", ignoreCase = true) ||
            clean == "登录" ||
            clean.equals("Log in", ignoreCase = true) ||
            clean.equals("Log Into Facebook", ignoreCase = true) ||
            clean.equals("Facebook", ignoreCase = true) ||
            clean.equals("YouTube", ignoreCase = true) ||
            clean.equals("Instagram", ignoreCase = true) ||
            clean.equals("TikTok", ignoreCase = true) ||
            clean.equals("osu!", ignoreCase = true) ||
            clean == "抖音" ||
            clean == "小红书" ||
            clean == "错误" ||
            clean == "出错了" ||
            clean == "发生错误" ||
            clean.equals("Error", ignoreCase = true) ||
            clean.equals("Not Found", ignoreCase = true) ||
            clean.equals("Page Not Found", ignoreCase = true) ||
            clean == "404" ||
            clean.equals("Home", ignoreCase = true) ||
            clean == "首页" ||
            clean.equals("Avatar", ignoreCase = true) ||
            clean.equals("Avatar image", ignoreCase = true) ||
            clean == "头像" ||
            clean == "头像图片" ||
            clean == "我"
        ) return null
        return clean
    }

    private fun formatHandleOnly(rawHandle: String?): String? {
        val handle = cleanUsername(rawHandle)?.trimStart('@')
        return if (handle.isNullOrEmpty()) null else "@$handle"
    }

    private fun formatNameAndHandle(rawName: String?, rawHandle: String?): String? {
        val handle = cleanUsername(rawHandle)?.trimStart('@')
        val name = cleanUsername(rawName)
        return when {
            !name.isNullOrEmpty() && !handle.isNullOrEmpty() ->
                if (name.equals(handle, ignoreCase = true)) "@$handle" else "$name (@$handle)"
            !handle.isNullOrEmpty() -> "@$handle"
            else -> name
        }
    }

    suspend fun fetchYoutubeUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val now = System.currentTimeMillis() / 1000L
        val auth = buildYoutubeAuthorizationHeader(cookies, now, YOUTUBE_ORIGIN)
        if (auth != null) {
            val apiTargets = listOf(
                arrayOf("https://www.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false", YOUTUBE_ORIGIN, "1", "WEB", "2.20251101.00.00"),
                arrayOf("https://music.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false", "https://music.youtube.com", "67", "WEB_REMIX", "1.20251101.03.00"),
            )
            for (t in apiTargets) {
                val reqAuth = if (t[1] == YOUTUBE_ORIGIN) auth else buildYoutubeAuthorizationHeader(cookies, now, t[1]) ?: continue
                val conn = BiliApplication.networkSettings.current.openConnection(URI(t[0]))
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 7_000
                    conn.readTimeout = 7_000
                    conn.doOutput = true
                    conn.setRequestProperty("User-Agent", BROWSER_UA)
                    conn.setRequestProperty("Accept", "*/*")
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Origin", t[1])
                    conn.setRequestProperty("Referer", "${t[1]}/")
                    conn.setRequestProperty("X-Origin", t[1])
                    conn.setRequestProperty("X-Goog-AuthUser", "0")
                    conn.setRequestProperty("X-Youtube-Bootstrap-Logged-In", "true")
                    conn.setRequestProperty("X-Youtube-Client-Name", t[2])
                    conn.setRequestProperty("X-Youtube-Client-Version", t[4])
                    conn.setRequestProperty("Sec-Fetch-Site", "same-origin")
                    conn.setRequestProperty("Sec-Fetch-Mode", "cors")
                    conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    conn.setRequestProperty("Authorization", reqAuth)
                    conn.setRequestProperty("Cookie", cookieHeader)
                    val payload = """{"context":{"client":{"clientName":"${t[3]}","clientVersion":"${t[4]}","hl":"zh-CN"}}}"""
                    conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    if (conn.responseCode in 200..299) {
                        val body = conn.inputStream.use { it.readApiText(limit = 2 * 1024 * 1024) }
                        parseYoutubeAccountMenuUsername(body)?.let { return@withContext it }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                } finally {
                    conn.disconnect()
                }
            }
        }
        val swConn = BiliApplication.networkSettings.current.openConnection(URI("https://www.youtube.com/getAccountSwitcherEndpoint"))
        try {
            swConn.requestMethod = "GET"
            swConn.connectTimeout = 7_000
            swConn.readTimeout = 7_000
            swConn.setRequestProperty("User-Agent", BROWSER_UA)
            swConn.setRequestProperty("Accept", "*/*")
            swConn.setRequestProperty("Referer", "$YOUTUBE_ORIGIN/")
            swConn.setRequestProperty("X-Youtube-Client-Name", "1")
            swConn.setRequestProperty("X-Youtube-Client-Version", "2.20251101.00.00")
            if (auth != null) swConn.setRequestProperty("Authorization", auth)
            swConn.setRequestProperty("Cookie", cookieHeader)
            if (swConn.responseCode in 200..299) {
                val swBody = swConn.inputStream.use { it.readApiText(limit = 2 * 1024 * 1024) }
                parseYoutubeAccountMenuUsername(swBody)?.let { return@withContext it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        } finally {
            swConn.disconnect()
        }
        for ((pageUrl, ua) in listOf(
            "https://m.youtube.com/feed/you" to MOBILE_BROWSER_UA,
            "https://www.youtube.com/channel_switcher?next=%2F" to BROWSER_UA,
            "https://www.youtube.com/feed/you" to BROWSER_UA,
            "https://www.youtube.com/account" to BROWSER_UA,
        )) {
            val htmlConn = BiliApplication.networkSettings.current.openConnection(URI(pageUrl))
            try {
                htmlConn.requestMethod = "GET"
                htmlConn.connectTimeout = 7_000
                htmlConn.readTimeout = 7_000
                htmlConn.setRequestProperty("User-Agent", ua)
                htmlConn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                htmlConn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                htmlConn.setRequestProperty("Cookie", cookieHeader)
                if (htmlConn.responseCode !in 200..299) continue
                val html = htmlConn.inputStream.use { it.readApiText(limit = 6 * 1024 * 1024) }
                parseYoutubeHtmlUsername(html)?.let { return@withContext it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                htmlConn.disconnect()
            }
        }
        null
    }

    suspend fun fetchXUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        val authToken = cookies["auth_token"]
        if (authToken.isNullOrEmpty()) return@withContext null
        val ct0 = cookies["ct0"]
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        if (!ct0.isNullOrEmpty()) {
            val endpoints = listOf(
                "https://x.com/i/api/1.1/account/verify_credentials.json?skip_status=true&include_entities=false",
                "https://x.com/i/api/1.1/account/settings.json",
                "https://api.x.com/1.1/account/verify_credentials.json?skip_status=true&include_entities=false",
            )
            for (endpoint in endpoints) {
                val conn = BiliApplication.networkSettings.current.openConnection(URI(endpoint))
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 7_000
                    conn.readTimeout = 7_000
                    conn.setRequestProperty("User-Agent", BROWSER_UA)
                    conn.setRequestProperty("Accept", "*/*")
                    conn.setRequestProperty("Authorization", "Bearer $X_WEB_BEARER")
                    conn.setRequestProperty("x-csrf-token", ct0)
                    conn.setRequestProperty("x-twitter-auth-type", "OAuth2Session")
                    conn.setRequestProperty("x-twitter-active-user", "yes")
                    conn.setRequestProperty("x-twitter-client-language", "en")
                    conn.setRequestProperty("Origin", X_ORIGIN)
                    conn.setRequestProperty("Referer", "$X_ORIGIN/home")
                    conn.setRequestProperty("Cookie", cookieHeader)
                    if (conn.responseCode !in 200..299) continue
                    val body = conn.inputStream.use { it.readApiText(limit = 512 * 1024) }
                    val username = parseXAccountUsername(body)
                    if (!username.isNullOrBlank()) return@withContext username
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Try fallback endpoint
                } finally {
                    conn.disconnect()
                }
            }
        }
        val homeConn = BiliApplication.networkSettings.current.openConnection(URI("https://x.com/home"))
        try {
            homeConn.requestMethod = "GET"
            homeConn.connectTimeout = 7_000
            homeConn.readTimeout = 7_000
            homeConn.setRequestProperty("User-Agent", BROWSER_UA)
            homeConn.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            homeConn.setRequestProperty("Cookie", cookieHeader)
            if (homeConn.responseCode !in 200..299) return@withContext null
            val html = homeConn.inputStream.use { it.readApiText(limit = 2 * 1024 * 1024) }
            parseXHomeHtmlUsername(html, cookies["twid"])
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            homeConn.disconnect()
        }
    }

    suspend fun fetchExternalUsername(platform: BridgePlatform, netscapeCookies: String): String? = when (platform) {
        BridgePlatform.Douyin -> fetchDouyinUsername(netscapeCookies)
        BridgePlatform.Xiaohongshu -> fetchXiaohongshuUsername(netscapeCookies)
        BridgePlatform.Instagram -> fetchInstagramUsername(netscapeCookies)
        BridgePlatform.Pixiv -> fetchPixivUsername(netscapeCookies)
        BridgePlatform.Osu -> fetchOsuUsername(netscapeCookies)
        BridgePlatform.NicoNico -> fetchNicoNicoUsername(netscapeCookies)
        BridgePlatform.Facebook -> fetchFacebookUsername(netscapeCookies)
        BridgePlatform.TikTok -> fetchTikTokUsername(netscapeCookies)
        BridgePlatform.Twitch -> fetchTwitchUsername(netscapeCookies)
        BridgePlatform.Reddit -> fetchRedditUsername(netscapeCookies)
        BridgePlatform.Bandcamp -> fetchBandcampUsername(netscapeCookies)
        else -> null
    }

    suspend fun fetchDouyinUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val endpoints = listOf(
            "https://www.douyin.com/passport/web/account/info/?aid=6383&account_sdk_source=web&device_platform=webapp",
            "https://sso.douyin.com/passport/web/account/info/?aid=6383&account_sdk_source=web",
            "https://www.douyin.com/passport/web/account/info/",
            "https://www.douyin.com/aweme/v1/web/user/profile/self/?device_platform=webapp&aid=6383",
        )
        for (endpoint in endpoints) {
            val conn = BiliApplication.networkSettings.current.openConnection(URI(endpoint))
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 7_000
                conn.readTimeout = 7_000
                conn.setRequestProperty("User-Agent", BROWSER_UA)
                conn.setRequestProperty("Accept", "application/json, text/plain, */*")
                conn.setRequestProperty("Origin", "https://www.douyin.com")
                conn.setRequestProperty("Referer", "https://www.douyin.com/")
                conn.setRequestProperty("Cookie", cookieHeader)
                if (conn.responseCode !in 200..299) continue
                val body = conn.inputStream.use { it.readApiText(limit = 512 * 1024) }
                parseDouyinAccountUsername(body)?.let { return@withContext it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                conn.disconnect()
            }
        }
        val pageConn = BiliApplication.networkSettings.current.openConnection(URI("https://www.douyin.com/user/self"))
        try {
            pageConn.requestMethod = "GET"
            pageConn.connectTimeout = 7_000
            pageConn.readTimeout = 7_000
            pageConn.setRequestProperty("User-Agent", BROWSER_UA)
            pageConn.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            pageConn.setRequestProperty("Referer", "https://www.douyin.com/")
            pageConn.setRequestProperty("Cookie", cookieHeader)
            if (pageConn.responseCode in 200..299) {
                val html = pageConn.inputStream.use { it.readApiText(limit = 1024 * 1024) }
                parseDouyinHtmlUsername(html)?.let { return@withContext it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        } finally {
            pageConn.disconnect()
        }
        null
    }

    suspend fun fetchXiaohongshuUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val conn = BiliApplication.networkSettings.current.openConnection(URI("https://edith.xiaohongshu.com/api/sns/web/v2/user/me"))
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 7_000
            conn.readTimeout = 7_000
            conn.setRequestProperty("User-Agent", BROWSER_UA)
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Origin", "https://www.xiaohongshu.com")
            conn.setRequestProperty("Referer", "https://www.xiaohongshu.com/")
            conn.setRequestProperty("Cookie", cookieHeader)
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.use { it.readApiText(limit = 512 * 1024) }
            parseXiaohongshuAccountUsername(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    suspend fun fetchInstagramUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val csrf = cookies["csrftoken"]
        val dsUserId = cookies["ds_user_id"]
        val endpoints = buildList {
            add(Triple("https://www.instagram.com/api/v1/accounts/edit/web_form_data/", "https://www.instagram.com/accounts/edit/", BROWSER_UA))
            add(Triple("https://www.instagram.com/api/v1/accounts/current_user/?edit=true", "https://www.instagram.com/", BROWSER_UA))
            if (!dsUserId.isNullOrEmpty() && dsUserId.all { it in '0'..'9' }) {
                add(Triple("https://i.instagram.com/api/v1/users/$dsUserId/info/", "https://www.instagram.com/", INSTAGRAM_MOBILE_UA))
            }
        }
        for ((endpoint, referer, ua) in endpoints) {
            val conn = BiliApplication.networkSettings.current.openConnection(URI(endpoint))
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 7_000
                conn.readTimeout = 7_000
                conn.setRequestProperty("User-Agent", ua)
                conn.setRequestProperty("Accept", "*/*")
                conn.setRequestProperty("x-ig-app-id", INSTAGRAM_WEB_APP_ID)
                conn.setRequestProperty("x-requested-with", "XMLHttpRequest")
                conn.setRequestProperty("Sec-Fetch-Site", "same-origin")
                conn.setRequestProperty("Sec-Fetch-Mode", "cors")
                if (!csrf.isNullOrEmpty()) conn.setRequestProperty("x-csrftoken", csrf)
                conn.setRequestProperty("Referer", referer)
                conn.setRequestProperty("Cookie", cookieHeader)
                if (conn.responseCode !in 200..299) continue
                val body = conn.inputStream.use { it.readApiText(limit = 512 * 1024) }
                parseInstagramAccountUsername(body)?.let { return@withContext it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                conn.disconnect()
            }
        }
        val homeConn = BiliApplication.networkSettings.current.openConnection(URI("https://www.instagram.com/"))
        try {
            homeConn.requestMethod = "GET"
            homeConn.connectTimeout = 7_000
            homeConn.readTimeout = 7_000
            homeConn.setRequestProperty("User-Agent", BROWSER_UA)
            homeConn.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            homeConn.setRequestProperty("Sec-Fetch-Mode", "navigate")
            homeConn.setRequestProperty("Cookie", cookieHeader)
            if (homeConn.responseCode in 200..299) {
                val html = homeConn.inputStream.use { it.readApiText(limit = 1536 * 1024) }
                parseInstagramHtmlUsername(html)?.let { return@withContext it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        } finally {
            homeConn.disconnect()
        }
        null
    }

    suspend fun fetchPixivUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val uid = extractPixivUserId(cookies["PHPSESSID"])
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val endpoints = buildList {
            add("https://www.pixiv.net/touch/ajax/user/self/status")
            if (!uid.isNullOrEmpty()) add("https://www.pixiv.net/ajax/user/$uid")
        }
        for (endpoint in endpoints) {
            val conn = BiliApplication.networkSettings.current.openConnection(URI(endpoint))
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 7_000
                conn.readTimeout = 7_000
                conn.setRequestProperty("User-Agent", BROWSER_UA)
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Referer", "https://www.pixiv.net/")
                conn.setRequestProperty("Cookie", cookieHeader)
                if (conn.responseCode !in 200..299) continue
                val body = conn.inputStream.use { it.readApiText(limit = 512 * 1024) }
                parsePixivAccountUsername(body)?.let { return@withContext it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                conn.disconnect()
            }
        }
        null
    }

    fun parseOsuHomeHtmlUsername(html: String?): String? {
        if (html.isNullOrBlank()) return null
        fun unescapeHtml(s: String) = s
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&amp;", "&")
            .replace("&#39;", "'")
        for (regex in listOf(OSU_CURRENT_USER_REGEX, OSU_USER_SCRIPT_REGEX)) {
            val match = regex.find(html) ?: continue
            runCatching {
                val obj = JSONObject(unescapeHtml(match.groupValues[1]))
                cleanUsername(obj.optString("username"))
            }.getOrNull()?.let { return it }
        }
        for (attrMatch in OSU_DATA_ATTR_REGEX.findAll(html)) {
            runCatching {
                val obj = JSONObject(unescapeHtml(attrMatch.groupValues[1]))
                cleanUsername(obj.optString("username"))
                    ?: obj.optJSONObject("current_user")?.let { cleanUsername(it.optString("username")) }
                    ?: obj.optJSONObject("user")?.let { cleanUsername(it.optString("username")) }
            }.getOrNull()?.let { return it }
        }
        parseOsuBalancedCurrentUser(html)?.let { return it }
        OSU_CURRENT_USER_INLINE_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { raw ->
            cleanUsername(decodeJsonString(raw))?.let { return it }
        }
        HTML_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()?.let { title ->
            parseOsuPlayerTitleCandidate(unescapeHtml(title))?.let { return it }
        }
        OSU_OG_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()?.let { og ->
            parseOsuPlayerTitleCandidate(unescapeHtml(og))?.let { return it }
        }
        return null
    }

    private fun parseOsuPlayerTitleCandidate(title: String): String? {
        val candidate = OSU_PLAYER_TITLE_REGEX.find(title)?.groupValues?.getOrNull(1)?.trim() ?: return null
        if (candidate.equals("home", ignoreCase = true) ||
            candidate.equals("dashboard", ignoreCase = true) ||
            candidate.equals("welcome", ignoreCase = true) ||
            candidate.equals("beatmap listing", ignoreCase = true) ||
            candidate.equals("account settings", ignoreCase = true)
        ) return null
        return cleanUsername(candidate)
    }

    fun extractOsuUserIdFromHtml(html: String?): String? {
        if (html.isNullOrBlank()) return null
        extractOsuBalancedCurrentUserId(html)?.let { return it }
        for (regex in listOf(
            OSU_META_USER_ID_REGEX,
            OSU_DATA_USER_ID_REGEX,
            OSU_CURRENT_USER_ID_INLINE_REGEX,
            OSU_AVATAR_USER_LINK_REGEX,
            OSU_AVATAR_USER_LINK_REVERSE_REGEX,
        )) {
            val id = regex.find(html)?.groupValues?.getOrNull(1)
            if (!id.isNullOrEmpty() && id != "0") return id
        }
        return null
    }

    private val OSU_CURRENT_USER_MARKERS = listOf(
        "var currentUser",
        "window.currentUser",
        "let currentUser",
        "const currentUser",
        "\"current_user\"",
        "\"currentUser\"",
    )

    private fun parseOsuBalancedCurrentUser(html: String): String? {
        for (jsonObj in extractJsonObjectsAfterMarkers(html, OSU_CURRENT_USER_MARKERS)) {
            runCatching {
                cleanUsername(JSONObject(jsonObj).optString("username"))
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun extractOsuBalancedCurrentUserId(html: String): String? {
        for (jsonObj in extractJsonObjectsAfterMarkers(html, OSU_CURRENT_USER_MARKERS)) {
            runCatching {
                val obj = JSONObject(jsonObj)
                val id = obj.optString("id")
                if (id.isNotEmpty() && id != "0" && id.all { it in '0'..'9' }) id else null
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun extractJsonObjectsAfterMarkers(text: String, markers: List<String>): List<String> {
        val maxObjectLength = 65536
        val results = mutableListOf<String>()
        for (marker in markers) {
            var searchFrom = 0
            while (searchFrom < text.length) {
                val idx = text.indexOf(marker, searchFrom)
                if (idx < 0) break
                searchFrom = idx + marker.length
                var i = searchFrom
                val sepLimit = minOf(text.length, searchFrom + 16)
                while (i < sepLimit && (text[i].isWhitespace() || text[i] == '=' || text[i] == ':')) i++
                if (i >= text.length || text[i] != '{') continue
                val start = i
                var depth = 0
                var inString = false
                var escaped = false
                val limit = minOf(text.length, start + maxObjectLength)
                while (i < limit) {
                    val ch = text[i]
                    if (inString) {
                        if (escaped) { escaped = false }
                        else if (ch == '\\') { escaped = true }
                        else if (ch == '"') { inString = false }
                    } else {
                        when (ch) {
                            '"' -> inString = true
                            '{' -> depth++
                            '}' -> {
                                depth--
                                if (depth == 0) {
                                    results += text.substring(start, i + 1)
                                    searchFrom = i + 1
                                    break
                                }
                            }
                        }
                    }
                    i++
                }
            }
        }
        return results
    }

    fun extractOsuUserIdFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val path = runCatching { URI(url).path }.getOrNull() ?: return null
        val id = OSU_USER_URL_ID_REGEX.find(path)?.groupValues?.getOrNull(1)
        return id?.takeIf { it != "0" }
    }

    suspend fun fetchOsuUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        var discoveredUserId: String? = null
        for (endpoint in listOf(
            "https://osu.ppy.sh/home",
            "https://osu.ppy.sh/home/account/edit",
            "https://osu.ppy.sh/u/me",
            "https://osu.ppy.sh/users/me",
        )) {
            val conn = BiliApplication.networkSettings.current.openConnection(URI(endpoint))
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 7_000
                conn.readTimeout = 7_000
                conn.setRequestProperty("User-Agent", BROWSER_UA)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                conn.setRequestProperty("Sec-Fetch-Dest", "document")
                conn.setRequestProperty("Sec-Fetch-Mode", "navigate")
                conn.setRequestProperty("Sec-Fetch-Site", "same-origin")
                conn.setRequestProperty("Upgrade-Insecure-Requests", "1")
                conn.setRequestProperty("Referer", "https://osu.ppy.sh/")
                conn.setRequestProperty("Cookie", cookieHeader)
                val code = conn.responseCode
                if (discoveredUserId == null) discoveredUserId = extractOsuUserIdFromUrl(conn.url?.toString())
                if (code !in 200..299) continue
                val html = conn.inputStream.use { it.readApiText(limit = 4 * 1024 * 1024) }
                parseOsuHomeHtmlUsername(html)?.let { return@withContext it }
                if (discoveredUserId == null) discoveredUserId = extractOsuUserIdFromHtml(html)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
            finally { conn.disconnect() }
        }
        val uid = discoveredUserId
        if (!uid.isNullOrEmpty()) {
            val profileConn = BiliApplication.networkSettings.current.openConnection(URI("https://osu.ppy.sh/users/$uid"))
            try {
                profileConn.requestMethod = "GET"
                profileConn.connectTimeout = 7_000
                profileConn.readTimeout = 7_000
                profileConn.setRequestProperty("User-Agent", BROWSER_UA)
                profileConn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                profileConn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                profileConn.setRequestProperty("Sec-Fetch-Dest", "document")
                profileConn.setRequestProperty("Sec-Fetch-Mode", "navigate")
                profileConn.setRequestProperty("Sec-Fetch-Site", "same-origin")
                if (profileConn.responseCode in 200..299) {
                    val html = profileConn.inputStream.use { it.readApiText(limit = 4 * 1024 * 1024) }
                    parseOsuHomeHtmlUsername(html)?.let { return@withContext it }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
            finally { profileConn.disconnect() }
        }
        null
    }

    fun parseNicoNicoAccountUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val user = JSONObject(json).optJSONObject("data")?.optJSONObject("user") ?: return@runCatching null
            cleanUsername(user.optString("nickname"))
        }.getOrNull()
    }

    suspend fun fetchNicoNicoUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val conn = BiliApplication.networkSettings.current.openConnection(URI("https://nvapi.nicovideo.jp/v1/users/me"))
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 7_000
            conn.readTimeout = 7_000
            conn.setRequestProperty("User-Agent", BROWSER_UA)
            conn.setRequestProperty("X-Frontend-Id", "6")
            conn.setRequestProperty("X-Frontend-Version", "0")
            conn.setRequestProperty("Referer", "https://www.nicovideo.jp/")
            conn.setRequestProperty("Cookie", cookieHeader)
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.use { it.readApiText(limit = 512 * 1024) }
            parseNicoNicoAccountUsername(body)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        finally { conn.disconnect() }
    }

    fun parseFacebookHtmlUsername(html: String?): String? {
        if (html.isNullOrBlank()) return null
        val idx = html.indexOf("CurrentUserInitialData")
        if (idx >= 0) {
            val slice = html.substring(idx, minOf(idx + 1536, html.length))
            val uid = extractJsonField(slice, "USER_ID")
            if (uid != "0") {
                val name = cleanUsername(extractJsonField(slice, "NAME"))
                    ?: cleanUsername(extractJsonField(slice, "SHORT_NAME"))
                if (name != null) return name
            }
        }
        FB_VIEWER_ACTOR_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { raw ->
            cleanUsername(decodeJsonString(raw))?.let { return it }
        }
        return null
    }

    suspend fun fetchFacebookUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        for (endpoint in listOf("https://www.facebook.com/", "https://www.facebook.com/me")) {
            val conn = BiliApplication.networkSettings.current.openConnection(URI(endpoint))
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 7_000
                conn.readTimeout = 7_000
                conn.setRequestProperty("User-Agent", BROWSER_UA)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                conn.setRequestProperty("Sec-Fetch-Dest", "document")
                conn.setRequestProperty("Sec-Fetch-Mode", "navigate")
                conn.setRequestProperty("Sec-Fetch-Site", "none")
                conn.setRequestProperty("Cookie", cookieHeader)
                if (conn.responseCode !in 200..299) continue
                val html = conn.inputStream.use { it.readApiText(limit = 2 * 1024 * 1024) }
                parseFacebookHtmlUsername(html)?.let { return@withContext it }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
            finally { conn.disconnect() }
        }
        null
    }

    suspend fun fetchTikTokUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val conn = BiliApplication.networkSettings.current.openConnection(URI("https://www.tiktok.com/passport/web/account/info/"))
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 7_000
            conn.readTimeout = 7_000
            conn.setRequestProperty("User-Agent", BROWSER_UA)
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Referer", "https://www.tiktok.com/")
            conn.setRequestProperty("Cookie", cookieHeader)
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.use { it.readApiText(limit = 512 * 1024) }
            val data = JSONObject(body).optJSONObject("data") ?: return@withContext null
            if (data.has("error_code") && data.optInt("error_code", 0) != 0) return@withContext null
            formatNameAndHandle(data.optString("screen_name"), data.optString("username"))
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        finally { conn.disconnect() }
    }

    fun parseTwitchUserCookie(twilightUserCookie: String?, loginCookie: String?): String? {
        if (!twilightUserCookie.isNullOrBlank()) {
            runCatching {
                val decoded = URLDecoder.decode(twilightUserCookie, "UTF-8")
                val obj = JSONObject(decoded)
                formatNameAndHandle(obj.optString("displayName"), obj.optString("login"))
            }.getOrNull()?.let { return it }
        }
        return cleanUsername(loginCookie)
    }

    suspend fun fetchTwitchUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        parseTwitchUserCookie(cookies["twilight-user"], cookies["login"])?.let { return@withContext it }
        val token = cookies["auth-token"] ?: return@withContext null
        val conn = BiliApplication.networkSettings.current.openConnection(URI("https://gql.twitch.tv/gql"))
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 7_000
            conn.readTimeout = 7_000
            conn.doOutput = true
            conn.setRequestProperty("User-Agent", BROWSER_UA)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Client-Id", "kimne78kx3ncx6brgo4mv6wki5h1ko")
            conn.setRequestProperty("Authorization", "OAuth $token")
            conn.outputStream.use { it.write("""{"query":"{ currentUser { displayName login } }"}""".toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.use { it.readApiText(limit = 256 * 1024) }
            val user = JSONObject(body).optJSONObject("data")?.optJSONObject("currentUser") ?: return@withContext null
            formatNameAndHandle(user.optString("displayName"), user.optString("login"))
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        finally { conn.disconnect() }
    }

    fun parseRedditMeJsonUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            val obj = root.optJSONObject("data") ?: root
            val name = cleanUsername(obj.optString("name")) ?: return@runCatching null
            if (name.startsWith("u/", ignoreCase = true)) name else "u/$name"
        }.getOrNull()
    }

    suspend fun fetchRedditUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val conn = BiliApplication.networkSettings.current.openConnection(URI("https://old.reddit.com/api/me.json"))
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 7_000
            conn.readTimeout = 7_000
            conn.setRequestProperty("User-Agent", BROWSER_UA)
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Referer", "https://old.reddit.com/")
            conn.setRequestProperty("Cookie", cookieHeader)
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.use { it.readApiText(limit = 256 * 1024) }
            val root = JSONObject(body)
            val data = root.optJSONObject("data") ?: root
            parseRedditMeJsonUsername(data.toString())
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        finally { conn.disconnect() }
    }

    fun parseBandcampCollectionSummaryUsername(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            val summary = root.optJSONObject("collection_summary") ?: root
            cleanUsername(summary.optString("username"))
                ?: cleanUsername(summary.optString("name"))
                ?: summary.optString("url").takeIf { it.isNotBlank() }?.let { url ->
                    runCatching { URI(url).path?.trim('/')?.substringBefore('/') }.getOrNull()?.let(::cleanUsername)
                }
        }.getOrNull()
    }

    fun parseBandcampHtmlUsername(html: String?): String? {
        if (html.isNullOrBlank()) return null
        val blobRegex = Regex("""data-blob=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (match in blobRegex.findAll(html)) {
            val raw = match.groupValues[1]
                .replace("&quot;", "\"")
                .replace("&#34;", "\"")
                .replace("&amp;", "&")
                .replace("&#39;", "'")
            runCatching {
                val obj = JSONObject(raw)
                val fan = obj.optJSONObject("identities")?.optJSONObject("fan")
                    ?: obj.optJSONObject("fan_data")
                    ?: obj.optJSONObject("current_fan")
                if (fan != null) {
                    cleanUsername(fan.optString("name"))
                        ?: cleanUsername(fan.optString("username"))
                } else null
            }.getOrNull()?.let { return it }
        }
        return null
    }

    suspend fun fetchBandcampUsername(netscapeCookies: String): String? = withContext(Dispatchers.IO) {
        val cookies = parseNetscapeCookies(netscapeCookies)
        if (cookies.isEmpty()) return@withContext null
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val apiConn = BiliApplication.networkSettings.current.openConnection(URI("https://bandcamp.com/api/fan/2/collection_summary"))
        try {
            apiConn.requestMethod = "GET"
            apiConn.connectTimeout = 7_000
            apiConn.readTimeout = 7_000
            apiConn.setRequestProperty("User-Agent", BROWSER_UA)
            apiConn.setRequestProperty("Accept", "application/json")
            apiConn.setRequestProperty("Referer", "https://bandcamp.com/")
            apiConn.setRequestProperty("Cookie", cookieHeader)
            if (apiConn.responseCode in 200..299) {
                val body = apiConn.inputStream.use { it.readApiText(limit = 256 * 1024) }
                parseBandcampCollectionSummaryUsername(body)?.let { return@withContext it }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { }
        finally { apiConn.disconnect() }

        val htmlConn = BiliApplication.networkSettings.current.openConnection(URI("https://bandcamp.com/"))
        try {
            htmlConn.requestMethod = "GET"
            htmlConn.connectTimeout = 7_000
            htmlConn.readTimeout = 7_000
            htmlConn.setRequestProperty("User-Agent", BROWSER_UA)
            htmlConn.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            htmlConn.setRequestProperty("Cookie", cookieHeader)
            if (htmlConn.responseCode in 200..299) {
                val html = htmlConn.inputStream.use { it.readApiText(limit = 1024 * 1024) }
                parseBandcampHtmlUsername(html)?.let { return@withContext it }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { }
        finally { htmlConn.disconnect() }
        null
    }

    private fun findAccountItemUsername(root: Any?): String? {
        var selected: String? = null
        var fallback: String? = null
        fun walk(node: Any?) {
            if (selected != null || node == null) return
            when (node) {
                is JSONObject -> {
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = node.opt(k)
                        if (k == "accountItemRenderer" && v is JSONObject) {
                            val resolved = cleanUsername(readYoutubeText(v.optJSONObject("accountName")))
                                ?: cleanUsername(readYoutubeText(v.optJSONObject("channelHandle")))
                                ?: cleanUsername(readYoutubeText(v.optJSONObject("accountByline")))
                            if (resolved != null) {
                                if (v.optBoolean("isSelected", false)) {
                                    selected = resolved
                                    return
                                }
                                if (fallback == null) fallback = resolved
                            }
                        } else {
                            walk(v)
                            if (selected != null) return
                        }
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        walk(node.opt(i))
                        if (selected != null) return
                    }
                }
            }
        }
        walk(root)
        return selected ?: fallback
    }

    private fun findObjectByKey(node: Any?, key: String): JSONObject? {
        return when (node) {
            is JSONObject -> {
                node.optJSONObject(key)?.let { return it }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val found = findObjectByKey(node.opt(keys.next()), key)
                    if (found != null) return found
                }
                null
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findObjectByKey(node.opt(i), key)
                    if (found != null) return found
                }
                null
            }
            else -> null
        }
    }

    private fun readYoutubeText(obj: JSONObject?): String? {
        if (obj == null) return null
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        val runs = obj.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun extractJsonField(text: String, fieldName: String): String? {
        val token = "\"$fieldName\":\""
        val start = text.indexOf(token)
        if (start < 0) return null
        val begin = start + token.length
        val sb = StringBuilder()
        var escaped = false
        val limit = minOf(text.length, begin + 256)
        for (i in begin until limit) {
            val ch = text[i]
            if (escaped) {
                sb.append('\\').append(ch)
                escaped = false
                continue
            }
            if (ch == '\\') { escaped = true; continue }
            if (ch == '"') break
            sb.append(ch)
        }
        return decodeJsonString(sb.toString())
    }

    private fun decodeJsonString(raw: String): String? = runCatching {
        JSONArray("[\"$raw\"]").optString(0)
    }.getOrDefault(raw)
}
