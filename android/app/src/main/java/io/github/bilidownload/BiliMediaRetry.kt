package io.github.bilidownload

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException

private const val BILI_MEDIA_RESUME_RETRIES = 3
private const val BILI_MEDIA_RESUME_DELAY_MS = 250L

internal fun isBiliMediaInterruption(error: IOException): Boolean = when (error) {
    is ConnectException, is NoRouteToHostException -> false
    is EOFException, is SocketException, is SocketTimeoutException -> true
    is ProtocolException -> error.message.orEmpty().contains("unexpected end of stream", ignoreCase = true)
    else -> false
}

internal suspend fun transferBiliMediaCandidates(
    urls: List<String>,
    downloadedBytes: () -> Long,
    onFailure: (url: String, error: IOException, bytes: Long) -> Unit,
    shouldResume: (IOException) -> Boolean,
    backoff: suspend (Long) -> Unit = { delay(it) },
    attemptTransfer: suspend (String) -> Unit,
) {
    var lastFailure: IOException? = null
    for (url in urls) {
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val beforeBytes = downloadedBytes()
            try {
                attemptTransfer(url)
                return
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                val afterBytes = downloadedBytes()
                onFailure(url, failure, afterBytes)
                lastFailure = failure
                if (afterBytes <= beforeBytes || retries >= BILI_MEDIA_RESUME_RETRIES || !shouldResume(failure)) break

                backoff(BILI_MEDIA_RESUME_DELAY_MS shl retries)
                retries++
            }
        }
    }
    throw lastFailure ?: IOException("没有可用媒体源")
}
