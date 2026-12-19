package io.github.bilidownload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

private const val COVER_LIMIT = 6 * 1024 * 1024
private const val COVER_TIMEOUT_MS = 4_000

internal fun audioCoverMime(bytes: ByteArray): String? = when {
    bytes.size <= 8 -> null
    bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() -> "image/jpeg"
    bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "image/png"
    else -> null
}

private fun openAudioCover(uri: URI) = BiliApplication.networkSettings.current.openConnection(uri)

internal suspend fun youtubeAudioCover(
    url: String,
    timeoutMs: Long = COVER_TIMEOUT_MS.toLong(),
    cached: (String) -> ByteArray? = { cachedCoverBytes(it, COVER_LIMIT) },
    open: (URI) -> HttpURLConnection = ::openAudioCover,
): ByteArray? = withTimeoutOrNull(timeoutMs) {
    downloadAudioCover(url, cached, open)
}

internal suspend fun downloadAudioCover(
    url: String,
    cached: (String) -> ByteArray? = { null },
    open: (URI) -> HttpURLConnection = ::openAudioCover,
): ByteArray? {
    val secure = url.replaceFirst("http://", "https://")
    if (!secure.startsWith("https://")) return null
    // DNS and some platform socket reads can outlive disconnect(). Never make the export join that I/O.
    return suspendCancellableCoroutine { request ->
        val io = Dispatchers.IO.asExecutor()
        io.execute {
            if (!request.isActive) return@execute
            val result = try {
                val hit = cached(url)
                if (hit != null && hit.size <= COVER_LIMIT && audioCoverMime(hit) != null) {
                    request.resume(hit)
                    return@execute
                }
                if (!request.isActive) return@execute
                val uri = biliMediaHttpsUri(URI(secure)) ?: return@execute request.resume(null)
                val connection = open(uri)
                val closed = AtomicBoolean()
                fun disconnect() {
                    if (closed.compareAndSet(false, true)) connection.disconnect()
                }
                try {
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = COVER_TIMEOUT_MS
                    connection.readTimeout = COVER_TIMEOUT_MS
                    request.invokeOnCancellation { io.execute { runCatching { disconnect() } } }
                    if (!request.isActive) return@execute
                    connection.readCover { request.isActive }
                } finally {
                    disconnect()
                }
            } catch (e: CancellationException) {
                request.cancel(e)
                return@execute
            } catch (_: Exception) {
                null
            }
            request.resume(result)
        }
    }
}

private inline fun HttpURLConnection.readCover(active: () -> Boolean): ByteArray? = inputStream.use { input ->
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (active()) {
        val count = input.read(buffer)
        if (count < 0) return@use bytes.toByteArray()
        if (bytes.size() + count > COVER_LIMIT) break
        bytes.write(buffer, 0, count)
    }
    null
}
