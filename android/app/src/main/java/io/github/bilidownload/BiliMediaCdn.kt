package io.github.bilidownload

import java.net.URI
import java.net.InetAddress
import java.net.URISyntaxException
import java.util.Locale

private val biliUposMirrorHosts = listOf(
    "upos-sz-mirrorcos.bilivideo.com",
    "upos-sz-mirrorali.bilivideo.com",
    "upos-sz-mirrorhw.bilivideo.com",
)

private fun isRemoteMediaHost(host: String): Boolean {
    val name = host.lowercase(Locale.ROOT).trimEnd('.')
    if (':' in name) {
        // Only parse literals here. A DNS lookup could block and could differ from the proxy's answer.
        if (!name.startsWith('[') || '%' in name) return false
        val bytes = runCatching { InetAddress.getByName(name).address }.getOrNull() ?: return false
        return bytes.size == 16 && (bytes[0].toInt() and 0xe0) == 0x20
    }
    if ('.' !in name || name.endsWith(".localhost") || name.endsWith(".local") || name.endsWith(".internal")) return false
    val labels = name.split('.')
    if (labels.any { it.startsWith("0x") } && labels.all { label ->
            label.all { it in '0'..'9' } || label.startsWith("0x") && label.drop(2).all { it in "0123456789abcdef" }
        }) return false
    if (name.any { it !in '0'..'9' && it != '.' }) return true
    if (labels.size != 4 || labels.any { it.length > 1 && it[0] == '0' || it.toIntOrNull() !in 0..255 }) return false
    val a = labels[0].toInt()
    val b = labels[1].toInt()
    return a in 1..223 && a != 10 && a != 127 && !(a == 100 && b in 64..127 || a == 169 && b == 254 ||
        a == 172 && b in 16..31 || a == 192 && b == 168)
}

internal fun biliMediaHttpsUri(uri: URI): URI? {
    if (uri.host == null || uri.rawUserInfo != null || uri.rawAuthority.endsWith(':') ||
        (uri.port != -1 && uri.port !in 1..65535) || !isRemoteMediaHost(uri.host)
    ) return null

    return when (uri.scheme?.lowercase(Locale.ROOT)) {
        "https" -> uri
        "http" -> when (uri.port) {
            -1 -> httpsMediaUri(uri, uri.rawAuthority)
            80 -> httpsMediaUri(uri, uri.rawAuthority.substringBeforeLast(':'))
            else -> null
        }
        else -> null
    }
}

internal fun prioritizeBiliMediaUrls(primary: String, backups: List<String>): List<String> {
    val candidates = (listOf(primary) + backups).mapNotNull { address ->
        val trimmed = address.trim()
        if (trimmed.isEmpty()) return@mapNotNull null
        val uri = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            return@mapNotNull null
        }
        biliMediaHttpsUri(uri)
    }.distinctBy(URI::toString).sortedBy(::biliMediaPriority)

    val mirrorSource = candidates.firstOrNull { uri ->
        val host = uri.mediaHost()
        host.startsWith("upos-") && host.endsWith(".bilivideo.com") && uri.rawPath.startsWith("/upgcxcode/")
    } ?: return candidates.map(URI::toString)

    val existingHosts = candidates.mapTo(HashSet()) { it.mediaHost() }
    val mirrors = biliUposMirrorHosts.filterNot(existingHosts::contains)
        .map { host -> httpsMediaUri(mirrorSource, host) }
    return (candidates + mirrors).map(URI::toString)
}

private fun biliMediaPriority(uri: URI): Int {
    val host = uri.mediaHost()
    val nonstandardPort = uri.port != -1 && uri.port != 443
    val ipLiteral = ':' in host || host.all { it in '0'..'9' || it == '.' }
    if (nonstandardPort || ipLiteral || "mcdn" in host || host == "szbdyd.com" || host.endsWith(".szbdyd.com") ||
        host.startsWith("pcdn.") || ".pcdn." in host
    ) return 3

    val bilivideo = host.endsWith(".bilivideo.com")
    val akamai = host.endsWith(".akamaized.net")
    return when {
        (host.startsWith("upos-") && (bilivideo || akamai)) || (host.startsWith("cn-") && bilivideo) -> 0
        bilivideo || akamai || host.endsWith(".hdslb.com") -> 1
        else -> 2
    }
}

private fun URI.mediaHost(): String = host.lowercase(Locale.ROOT).removeSuffix(".")

// Build from raw components so encoded path and query bytes remain intact across host or scheme changes.
private fun httpsMediaUri(original: URI, authority: String): URI = URI(buildString {
    append("https://").append(authority).append(original.rawPath)
    original.rawQuery?.let { append('?').append(it) }
    original.rawFragment?.let { append('#').append(it) }
})
