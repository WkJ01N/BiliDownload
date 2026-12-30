package io.github.bilidownload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.SocketTimeoutException
import java.net.URI

internal enum class NetworkProbeStatus { Reachable, Restricted, Timeout, Failed }

internal data class NetworkProbeResult(
    val platformKey: String,
    val platformLabel: String,
    val routeLabel: String,
    val status: NetworkProbeStatus,
    val httpStatusCode: Int?,
    val latencyMs: Long,
    val detail: String,
)

internal object NetworkProbe {
    private const val PROBE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    val targets: List<Triple<String, String, URI>> = listOf(
        Triple("bilibili", "Bilibili", URI("https://api.bilibili.com/x/web-interface/nav")),
        Triple("netease", "网易云", URI("https://music.163.com/")),
        Triple("youtube", "YouTube", URI("https://www.youtube.com/generate_204")),
        Triple("x", "X", URI("https://x.com/robots.txt")),
        Triple("instagram", "Instagram", URI("https://www.instagram.com/accounts/login/")),
        Triple("pixiv", "Pixiv", URI("https://www.pixiv.net/robots.txt")),
        Triple("osu", "osu!", URI("https://osu.ppy.sh/robots.txt")),
    )

    suspend fun probeAll(settings: NetworkSettings): List<NetworkProbeResult> = coroutineScope {
        val timeoutMs = settings.connectTimeoutSeconds.coerceIn(5, 15) * 1000
        targets.map { (key, label, target) ->
            async(Dispatchers.IO) { probeOne(settings, key, label, target, timeoutMs) }
        }.awaitAll()
    }

    private fun probeOne(
        settings: NetworkSettings,
        key: String,
        label: String,
        target: URI,
        timeoutMs: Int,
    ): NetworkProbeResult {
        val route = settings.resolveRoute(target)
        val startNanos = System.nanoTime()
        val conn = settings.openConnection(target)
        try {
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = true
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", PROBE_UA)
            conn.setRequestProperty("Accept", "*/*")
            settings.neteaseHeaderIp(target)?.let { ip ->
                conn.setRequestProperty("X-Real-IP", ip)
                conn.setRequestProperty("X-Forwarded-For", ip)
            }
            val code = conn.responseCode
            val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
            return when {
                code in 200..399 -> NetworkProbeResult(
                    key, label, route.label, NetworkProbeStatus.Reachable, code, latencyMs, "${latencyMs} ms",
                )
                code in setOf(401, 403, 429, 451) -> NetworkProbeResult(
                    key, label, route.label, NetworkProbeStatus.Restricted, code, latencyMs, "HTTP $code（可能受限或需登录）",
                )
                else -> NetworkProbeResult(
                    key, label, route.label, NetworkProbeStatus.Failed, code, latencyMs, "HTTP $code",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SocketTimeoutException) {
            val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
            return NetworkProbeResult(key, label, route.label, NetworkProbeStatus.Timeout, null, latencyMs, "连接超时")
        } catch (e: Exception) {
            val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
            val msg = (e.message ?: e.javaClass.simpleName).trim()
            val shortMsg = if (msg.length > 36) msg.take(36) + "..." else msg
            return NetworkProbeResult(
                key, label, route.label, NetworkProbeStatus.Failed, null, latencyMs, shortMsg.ifEmpty { "连接失败" },
            )
        } finally {
            conn.disconnect()
        }
    }
}
