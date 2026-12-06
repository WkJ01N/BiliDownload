package io.github.bilidownload

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

private val biliUposMirrorHosts = listOf(
    "upos-sz-mirrorcos.bilivideo.com",
    "upos-sz-mirrorali.bilivideo.com",
    "upos-sz-mirrorhw.bilivideo.com",
)

internal fun biliMediaHttpsUri(uri: URI): URI? {
    if (uri.host == null || uri.rawUserInfo != null || uri.rawAuthority.endsWith(':') ||
        (uri.port != -1 && uri.port !in 1..65535)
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
