package io.github.bilidownload

import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object AppDiagnosticsLog {
    private const val MAX_LINES = 1500
    private val lock = Any()
    private val buffer = ArrayDeque<String>(256)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val SECRET_REGEX = Regex(
        """(?i)(cookie|sessdata|bili_jct|music_u|auth_token|reddit_session|token_v2|phpsessid|sessionid|authorization|bearer|password|token)\s*[:=]\s*[^\s,;'"&}]+""",
    )
    private val COOKIE_NAMES_REGEX = Regex("""cookieNames=\[[^]]*]""")
    private val USERNAME_REGEX = Regex("""username=[^\s,;)]+""")
    private val DEVICE_REGEX = Regex("""device=[^)]+""")
    private val URL_CREDS_REGEX = Regex("""(https?|socks5h?)://[^/\s@]+@""")
    private val IPV4_REGEX = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val PATH_REGEX = Regex("""(?:[A-Za-z]:\\[^\s,;'"()]+|/(?:storage|data|sdcard|Users|home)/[^\s,;'"()]+)""")

    @Volatile
    private var started = false

    fun recordLaunch() {
        if (started) return
        started = true
        val abis = runCatching { Build.SUPPORTED_ABIS.joinToString(",") }.getOrDefault("unknown")
        val sdk = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0)
        val model = runCatching { "${Build.MANUFACTURER} ${Build.MODEL}" }.getOrDefault("unknown")
        info("App", "启动 BiliDownload v${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}, API=$sdk, ABI=$abis, device=$model)")
    }

    fun info(tag: String, message: String) = append("I", tag, message)

    fun warn(tag: String, message: String) = append("W", tag, message)

    fun error(tag: String, message: String, throwable: Throwable? = null) {
        val suffix = throwable?.let { " | ${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.orEmpty()
        append("E", tag, message + suffix)
    }

    fun count(): Int = synchronized(lock) { buffer.size }

    fun clear() = synchronized(lock) {
        buffer.clear()
        appendLocked("I", "Log", "已清空运行日志")
    }

    fun exportText(desensitized: Boolean = false): String = synchronized(lock) {
        if (buffer.isEmpty()) return "（暂无运行日志）"
        val raw = buffer.joinToString("\n")
        if (desensitized) desensitize(raw) else raw
    }

    private fun append(level: String, tag: String, rawMessage: String) {
        synchronized(lock) {
            appendLocked(level, tag, rawMessage)
        }
    }

    private fun appendLocked(level: String, tag: String, rawMessage: String) {
        val clean = normalizeLine(rawMessage)
        val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
        if (buffer.size >= MAX_LINES) buffer.removeFirst()
        buffer.addLast("$ts [$level/$tag] $clean")
    }

    private fun normalizeLine(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').trim().take(600)

    internal fun desensitize(text: String): String {
        var out = SECRET_REGEX.replace(text) { match -> "${match.groupValues[1]}=<redacted>" }
        out = COOKIE_NAMES_REGEX.replace(out) { match ->
            val inner = match.value.removePrefix("cookieNames=[").removeSuffix("]")
            val count = inner.split(',').count { it.isNotBlank() }
            "cookieNames=[<$count items>]"
        }
        out = USERNAME_REGEX.replace(out, "username=<redacted>")
        out = DEVICE_REGEX.replace(out, "device=<redacted>")
        out = URL_CREDS_REGEX.replace(out) { match -> "${match.groupValues[1]}://<redacted>@" }
        out = IPV4_REGEX.replace(out, "<ip>")
        out = PATH_REGEX.replace(out, "<path>")
        return out
    }

    internal fun sanitize(raw: String): String = desensitize(normalizeLine(raw))
}
