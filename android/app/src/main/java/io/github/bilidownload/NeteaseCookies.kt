package io.github.bilidownload

import java.security.SecureRandom
import java.io.InputStream

internal fun readCookieText(input: InputStream): String {
    val limit = 128 * 1024
    val bytes = ByteArray(limit + 1)
    var count = 0
    while (count <= limit) {
        val n = input.read(bytes, count, bytes.size - count)
        if (n < 0) return String(bytes, 0, count, Charsets.UTF_8)
        if (n == 0) throw BiliException("无法读取会话文件。")
        count += n
    }
    throw BiliException("会话文件超过 128 KiB，请仅导出对应网站的记录。")
}

/**
 * Cookie helpers for NetEase Cloud Music (research §C.1).
 *
 * Pure JVM on purpose: all of this is covered by [NeteaseTest]. The client owns the mutable
 * cookie jar; this object only parses / filters / serializes raw headers and cookie files.
 */
object NeteaseCookies {
    const val MUSIC_U = "MUSIC_U"
    const val CSRF = "__csrf"
    const val REMEMBER_ME = "__remember_me"

    /** Cookie names that belong to the NetEase web session; everything else is dropped on import. */
    private val KNOWN_NAMES = setOf(
        MUSIC_U, "MUSIC_A", CSRF, "NMTID", "_ntes_nuid", "_ntes_nnid",
        REMEMBER_ME, "os", "appver", "osver", "deviceId", "channel", "requestId",
        "JSESSIONID", "ntes_kaola_ad", "WNMCID", "P_INFO", "__snaker__id"
    )

    private val COOKIE_NAME = Regex("[A-Za-z0-9_.\\-]+")
    private val HEX = "0123456789abcdef".toCharArray()

    /** Parse a raw `Cookie:` header ("a=1; b=2") into ordered pairs, skipping malformed entries. */
    fun pairs(raw: String): List<Pair<String, String>> = raw.split(';').mapNotNull { part ->
        val piece = part.trim()
        if (piece.isEmpty()) return@mapNotNull null
        val index = piece.indexOf('=')
        if (index <= 0) return@mapNotNull null
        val name = piece.substring(0, index).trim()
        if (!COOKIE_NAME.matches(name)) return@mapNotNull null
        name to piece.substring(index + 1).trim()
    }

    fun serialize(pairs: List<Pair<String, String>>): String = pairs
        .filter { it.first.isNotBlank() }
        .joinToString("; ") { "${it.first}=${it.second}" }

    /** True for cookies that are safe to replay to `*.music.163.com`. */
    fun isKnownName(name: String): Boolean =
        name in KNOWN_NAMES || name.startsWith("MUSIC_") || name.startsWith("_ntes")

    /**
     * Parse, filter and de-duplicate a raw cookie header. Later duplicates win so that freshly
     * merged Set-Cookie values override the session copy.
     */
    fun header(raw: String): String {
        val merged = LinkedHashMap<String, String>()
        for ((name, value) in pairs(raw)) {
            if (!isKnownName(name)) continue
            if (value.isEmpty() && name != REMEMBER_ME) continue
            merged[name] = value
        }
        return serialize(merged.map { it.key to it.value })
    }

    /** Import a Netscape-format `cookies.txt` (used by the optional cookie-file import path). */
    fun fromNetscape(text: String): String {
        val now = System.currentTimeMillis() / 1000L
        val merged = LinkedHashMap<String, String>()
        for (line in text.lineSequence()) {
            val raw = line.trimEnd('\r').trim()
            if (raw.isEmpty()) continue
            val row = raw.removePrefix("#HttpOnly_")
            if (row.startsWith("#")) continue
            val fields = row.split('\t')
            if (fields.size < 7) continue
            val domain = fields[0].trimStart('.').lowercase()
            if (!(domain == "163.com" || domain == "music.163.com" || domain.endsWith(".163.com"))) continue
            val expires = fields[4].trim().toLongOrNull() ?: 0L
            if (expires > 0L && expires <= now) continue
            val name = fields[5].trim()
            val value = fields[6].trim()
            if (name.isBlank() || value.isEmpty() || !isKnownName(name)) continue
            merged[name] = value
        }
        return serialize(merged.map { it.key to it.value })
    }

    fun hasAuth(cookieHeader: String): Boolean = pairs(cookieHeader).any { it.first == MUSIC_U && it.second.isNotBlank() }

    fun musicU(cookieHeader: String): String? = pairs(cookieHeader).firstOrNull { it.first == MUSIC_U }?.second?.takeIf { it.isNotBlank() }

    fun csrf(cookieHeader: String): String = pairs(cookieHeader).firstOrNull { it.first == CSRF }?.second.orEmpty()

    /** Merge two raw headers: [override] wins on name conflicts. */
    fun merge(base: String, override: String): String {
        val merged = LinkedHashMap<String, String>()
        for ((name, value) in pairs(base)) merged[name] = value
        for ((name, value) in pairs(override)) merged[name] = value
        return serialize(merged.map { it.key to it.value })
    }

    /** First-run anonymous cookie set (no login): `__remember_me=true; NMTID=<hex>; _ntes_nuid=<hex>`. */
    fun anonymous(random: SecureRandom = SecureRandom()): String =
        "$REMEMBER_ME=true; NMTID=${randomHex(16, random)}; _ntes_nuid=${randomHex(16, random)}"

    fun randomHex(byteCount: Int, random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        val out = StringBuilder(byteCount * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return out.toString()
    }
}
