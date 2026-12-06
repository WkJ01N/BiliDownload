package io.github.bilidownload

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.atomic.AtomicBoolean

private const val MAX_BILI_MEDIA_REDIRECTS = 5
private val biliMediaRedirectStatuses = setOf(301, 302, 303, 307, 308)

internal class MediaHttpException(val status: Int, val endpoint: String, val detail: String? = null) :
    IOException("HTTP $status" + if (detail == null) "" else "（$detail）")

internal class BiliMediaUrlException(message: String) : IOException(message)

internal fun biliMediaEndpoint(uri: URI): String {
    val prefix = uri.rawPath.orEmpty().trimStart('/').substringBefore('/').take(48)
    return uri.host.orEmpty().ifBlank { "未知节点" } + if (prefix.isEmpty()) "" else "/$prefix"
}

internal fun biliMediaEndpoint(rawUrl: String): String = parseBiliMediaUri(rawUrl)?.let(::biliMediaEndpoint) ?: "未知节点"

private fun parseBiliMediaUri(rawUrl: String): URI? = try {
    URI(rawUrl.trim())
} catch (_: URISyntaxException) {
    null
}

internal suspend fun <T> withBiliMediaConnection(
    rawUrl: String,
    openConnection: (URI) -> HttpURLConnection,
    configure: (HttpURLConnection) -> Unit,
    onEndpoint: (URI) -> Unit = {},
    consume: suspend (HttpURLConnection, status: Int, uri: URI) -> T,
): T {
    val initialUri = parseBiliMediaUri(rawUrl)
    var currentUri = initialUri?.let(::biliMediaHttpsUri)
        ?: throw BiliMediaUrlException("媒体地址不支持安全 HTTPS 连接")
    val coroutine = currentCoroutineContext()
    var redirects = 0
    while (true) {
        coroutine.ensureActive()
        onEndpoint(currentUri)
        val connection = openConnection(currentUri)
        val disconnected = AtomicBoolean(false)
        fun disconnect() {
            if (disconnected.compareAndSet(false, true)) runCatching { connection.disconnect() }
        }
        // Each monitor owns one connection, including the connection blocked on response headers.
        val cancelMonitor = CoroutineScope(coroutine).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                disconnect()
            }
        }
        try {
            coroutine.ensureActive()
            connection.instanceFollowRedirects = false
            configure(connection)
            coroutine.ensureActive()
            val status = connection.responseCode
            coroutine.ensureActive()
            if (status !in biliMediaRedirectStatuses) {
                val result = consume(connection, status, currentUri)
                coroutine.ensureActive()
                return result
            }

            val endpoint = biliMediaEndpoint(currentUri)
            if (redirects >= MAX_BILI_MEDIA_REDIRECTS) throw MediaHttpException(status, endpoint, "重定向次数过多")
            val location = connection.getHeaderField("Location")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw MediaHttpException(status, endpoint, "重定向响应缺少 Location")
            val target = try {
                // URI.resolve treats a query-only reference as a path relative to the directory.
                val resolved = if (location.startsWith('?')) {
                    URI.create(currentUri.toString().substringBefore('#').substringBefore('?') + location)
                } else {
                    currentUri.resolve(location)
                }
                biliMediaHttpsUri(resolved)
            } catch (_: IllegalArgumentException) {
                null
            }
            currentUri = target ?: throw MediaHttpException(status, endpoint, "重定向目标不支持安全 HTTPS 连接")
            redirects++
        } catch (error: IOException) {
            coroutine.ensureActive()
            throw error
        } finally {
            disconnect()
            cancelMonitor.cancel()
        }
    }
}
