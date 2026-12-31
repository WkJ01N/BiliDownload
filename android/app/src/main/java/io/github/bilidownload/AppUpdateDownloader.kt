package io.github.bilidownload

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.Locale

internal enum class UpdateDownloadChannel(val label: String) {
    Auto("自动优选（镜像 / 代理）"),
    Direct("GitHub 官方（跟随代理设置）"),
    GhProxy("gh-proxy 镜像站"),
    GhFast("ghfast 镜像站"),
    GhProxyNet("ghproxy 镜像站"),
    CustomMirror("自定义镜像站"),
}

internal data class UpdateDownloadRoute(
    val id: String,
    val label: String,
    val url: String,
    val isMirror: Boolean,
)

internal data class UpdateDownloadProgress(
    val fraction: Float?,
    val receivedBytes: Long,
    val totalBytes: Long?,
    val bytesPerSecond: Double,
    val routeLabel: String,
    val stage: String,
)

internal data class UpdateDownloadResult(
    val apkFile: File,
    val fileBytes: Long,
    val routeLabel: String,
)

internal object AppUpdateDownloader {
    private const val MAX_APK_BYTES = 256L * 1024L * 1024L
    private const val DEFAULT_MIN_APK_BYTES = 512L * 1024L
    private const val PROBE_TIMEOUT_MS = 3_500L
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 14_000
    private val GITHUB_ORIGIN = URI("https://github.com/")

    internal data class BuiltInMirror(val id: String, val label: String, val prefix: String)

    internal val builtInMirrors: List<BuiltInMirror> = listOf(
        BuiltInMirror("gh-proxy", "gh-proxy 镜像加速", "https://gh-proxy.com/"),
        BuiltInMirror("ghfast", "ghfast 镜像加速", "https://ghfast.top/"),
        BuiltInMirror("ghproxy-net", "ghproxy 镜像加速", "https://ghproxy.net/"),
    )

    internal fun resolveAndroidApkAsset(
        release: AppReleaseInfo,
        supportedAbis: List<String>,
    ): Pair<String, String> {
        val version = AppUpdateChecker.normalizeVersion(release.version)
        val validUrl = AppUpdateChecker.validateGithubUrl(release.downloadUrl)
        if (validUrl != null && validUrl.endsWith(".apk", ignoreCase = true)) {
            val fileName = release.assetName.ifBlank {
                runCatching { URI(validUrl).path.substringAfterLast('/') }.getOrDefault("")
            }.ifBlank { "BiliDownload-$version-arm64-v8a.apk" }
            return validUrl to Links.safeName(fileName)
        }
        val preferredAbi = supportedAbis.firstOrNull { it == "arm64-v8a" || it == "armeabi-v7a" } ?: "arm64-v8a"
        val canonicalName = "BiliDownload-$version-$preferredAbi.apk"
        val tag = if (version.isBlank()) "latest" else "v$version"
        val canonicalUrl = "https://github.com/${AppUpdateChecker.REPO_OWNER}/${AppUpdateChecker.REPO_NAME}/releases/download/$tag/$canonicalName"
        return canonicalUrl to canonicalName
    }

    internal fun hasActiveProxy(
        network: NetworkSettings,
        selector: ProxySelector? = ProxySelector.getDefault(),
    ): Boolean {
        val route = network.resolveRoute(GITHUB_ORIGIN)
        if (route.kind == ResolvedRouteKind.Custom || route.kind == ResolvedRouteKind.PlatformOverride) {
            return route.proxyAddress.isNotBlank()
        }
        if (route.kind != ResolvedRouteKind.System) return false
        return runCatching {
            val selected = selector?.select(GITHUB_ORIGIN)?.firstOrNull()
            selected != null && selected.type() != Proxy.Type.DIRECT && selected.address() != null
        }.getOrDefault(false)
    }

    internal fun describeCurrentNetworkMode(network: NetworkSettings): String {
        val route = network.resolveRoute(GITHUB_ORIGIN)
        return when (route.kind) {
            ResolvedRouteKind.Custom, ResolvedRouteKind.PlatformOverride ->
                "当前代理：${NetworkSettings.maskProxyAddress(route.proxyAddress)}"
            ResolvedRouteKind.Direct, ResolvedRouteKind.PlatformDirect, ResolvedRouteKind.DomesticDirect ->
                "当前网络：直连（推荐自动优选镜像）"
            ResolvedRouteKind.System ->
                if (hasActiveProxy(network)) "当前网络：已检测到系统代理"
                else "当前网络：系统直连（推荐自动优选镜像）"
        }
    }

    internal fun normalizeMirrorPrefix(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
        return if (trimmed.endsWith('/')) trimmed else "$trimmed/"
    }

    internal fun buildRoutes(
        assetUrl: String,
        channel: UpdateDownloadChannel,
        customMirrorPrefix: String?,
        network: NetworkSettings,
        proxyActiveOverride: Boolean? = null,
    ): List<UpdateDownloadRoute> {
        val validAsset = AppUpdateChecker.validateGithubUrl(assetUrl)
            ?: throw BiliException("更新包下载地址无效或不在受信任的 GitHub 域名内。")
        val proxyActive = proxyActiveOverride ?: hasActiveProxy(network)
        val directRoute = UpdateDownloadRoute(
            id = "github-direct",
            label = if (proxyActive) "GitHub 官方（当前代理）" else "GitHub 官方直连",
            url = validAsset,
            isMirror = false,
        )
        val mirrorRoutes = builtInMirrors.map { m ->
            UpdateDownloadRoute(m.id, m.label, m.prefix + validAsset, isMirror = true)
        }
        return when (channel) {
            UpdateDownloadChannel.Direct -> listOf(directRoute)
            UpdateDownloadChannel.GhProxy -> listOf(mirrorRoutes[0])
            UpdateDownloadChannel.GhFast -> listOf(mirrorRoutes[1])
            UpdateDownloadChannel.GhProxyNet -> listOf(mirrorRoutes[2])
            UpdateDownloadChannel.CustomMirror -> {
                val prefix = normalizeMirrorPrefix(customMirrorPrefix)
                    ?: throw BiliException("请输入有效的 HTTPS 自定义镜像站前缀（例如 https://gh-proxy.com/）。")
                val host = runCatching { URI(prefix).host }.getOrNull().orEmpty()
                listOf(UpdateDownloadRoute("custom-mirror", "自定义镜像（$host）", prefix + validAsset, isMirror = true))
            }
            UpdateDownloadChannel.Auto ->
                if (proxyActive) listOf(directRoute) + mirrorRoutes
                else mirrorRoutes + directRoute
        }
    }

    suspend fun download(
        context: Context,
        release: AppReleaseInfo,
        supportedAbis: List<String>,
        channel: UpdateDownloadChannel = UpdateDownloadChannel.Auto,
        customMirrorPrefix: String? = null,
        network: NetworkSettings = BiliApplication.networkSettings.current,
        onProgress: (UpdateDownloadProgress) -> Unit = {},
    ): UpdateDownloadResult = withContext(Dispatchers.IO) {
        val (assetUrl, fileName) = resolveAndroidApkAsset(release, supportedAbis)
        val routes = buildRoutes(assetUrl, channel, customMirrorPrefix, network)
        val ua = "BiliDownload/${AppUpdateChecker.normalizeVersion(release.version)}"
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val finalFile = File(updatesDir, fileName)
        val partFile = File(updatesDir, "$fileName.part")

        val orderedRoutes = if (channel == UpdateDownloadChannel.Auto && routes.size > 1) {
            onProgress(UpdateDownloadProgress(null, 0L, release.assetBytes, 0.0, "自动测速中", "正在并行探测最快线路（镜像 / 代理）…"))
            prioritizeFastestRoute(routes, network, ua)
        } else routes

        var lastError: Exception? = null
        try {
            for ((index, route) in orderedRoutes.withIndex()) {
                currentCoroutineContext().ensureActive()
                val stage = if (index == 0) "正在连接 ${route.label}…"
                else "当前线路不可用，已切换至 ${route.label}…"
                onProgress(UpdateDownloadProgress(null, 0L, release.assetBytes, 0.0, route.label, stage))
                runCatching { partFile.delete() }
                try {
                    val bytes = downloadFromRoute(route, partFile, network, ua, release.assetBytes, onProgress)
                    onProgress(UpdateDownloadProgress(1f, bytes, bytes, 0.0, route.label, "正在校验 APK 安装包完整性…"))
                    verifyDownloadedApk(context, partFile, bytes)
                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }
                    cleanupOldApks(updatesDir, finalFile)
                    onProgress(UpdateDownloadProgress(1f, bytes, bytes, 0.0, route.label, "下载完成，校验通过"))
                    return@withContext UpdateDownloadResult(finalFile, bytes, route.label)
                } catch (e: CancellationException) {
                    runCatching { partFile.delete() }
                    throw e
                } catch (e: Exception) {
                    runCatching { partFile.delete() }
                    lastError = e
                }
            }
            throw BiliException(
                (lastError as? BiliException)?.message
                    ?: "所有下载线路均失败或超时，请切换镜像站、检查代理或前往发布页手动下载。",
            )
        } finally {
            runCatching { partFile.delete() }
        }
    }

    private suspend fun prioritizeFastestRoute(
        routes: List<UpdateDownloadRoute>,
        network: NetworkSettings,
        userAgent: String,
    ): List<UpdateDownloadRoute> = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
        coroutineScope {
            val jobs = routes.map { route ->
                async(Dispatchers.IO) {
                    if (probeRoute(route, network, userAgent)) route else null
                }
            }
            val remaining = jobs.toMutableList()
            var winner: UpdateDownloadRoute? = null
            while (remaining.isNotEmpty()) {
                val candidate = select<Pair<kotlinx.coroutines.Deferred<UpdateDownloadRoute?>, UpdateDownloadRoute?>> {
                    for (job in remaining) {
                        job.onAwait { job to it }
                    }
                }
                remaining.remove(candidate.first)
                if (candidate.second != null) {
                    winner = candidate.second
                    coroutineContext.cancelChildren()
                    break
                }
            }
            if (winner == null) routes else listOf(winner) + routes.filterNot { it.id == winner.id }
        }
    } ?: routes

    private fun probeRoute(route: UpdateDownloadRoute, network: NetworkSettings, userAgent: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = openFollowingRedirects(URI(route.url), network, userAgent, rangeHeader = "bytes=0-0", connectMs = 3_000, readMs = 3_000)
            val code = conn.responseCode
            val contentType = conn.contentType.orEmpty().lowercase(Locale.ROOT)
            code in 200..299 && !contentType.contains("text/html")
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun downloadFromRoute(
        route: UpdateDownloadRoute,
        partFile: File,
        network: NetworkSettings,
        userAgent: String,
        expectedTotalBytes: Long?,
        onProgress: (UpdateDownloadProgress) -> Unit,
    ): Long {
        val coroutine = currentCoroutineContext()
        val conn = openFollowingRedirects(URI(route.url), network, userAgent, rangeHeader = null, connectMs = CONNECT_TIMEOUT_MS, readMs = READ_TIMEOUT_MS)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw BiliException("${route.label} 返回 HTTP $code。")
            val contentType = conn.contentType.orEmpty().lowercase(Locale.ROOT)
            if (contentType.contains("text/html")) throw BiliException("${route.label} 返回了网页而非 APK 安装包。")

            val contentLength = conn.contentLengthLong.takeIf { it > 0L }
            val totalBytes = contentLength ?: expectedTotalBytes
            if (totalBytes != null && totalBytes > MAX_APK_BYTES) throw BiliException("更新包体积超出安全限制。")

            var received = 0L
            var speedWindowStartMs = SystemClock.elapsedRealtime()
            var speedWindowBytes = 0L
            var smoothedSpeed = 0.0
            var lastReportMs = 0L
            val buffer = ByteArray(65_536)

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        coroutine.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue

                        if (received == 0L && read >= 4) {
                            if (buffer[0] != 'P'.code.toByte() || buffer[1] != 'K'.code.toByte() ||
                                buffer[2] != 3.toByte() || buffer[3] != 4.toByte()
                            ) {
                                throw BiliException("${route.label} 返回的文件不是有效的 APK 归档。")
                            }
                        }

                        received += read
                        if (received > MAX_APK_BYTES) throw BiliException("更新包体积超出安全限制。")
                        output.write(buffer, 0, read)
                        speedWindowBytes += read

                        val now = SystemClock.elapsedRealtime()
                        if (now - speedWindowStartMs >= 350L) {
                            val instant = speedWindowBytes * 1000.0 / (now - speedWindowStartMs).coerceAtLeast(1L)
                            smoothedSpeed = if (smoothedSpeed <= 0.0) instant else smoothedSpeed * 0.65 + instant * 0.35
                            speedWindowStartMs = now
                            speedWindowBytes = 0L
                        }
                        if (now - lastReportMs >= 80L || (totalBytes != null && received >= totalBytes)) {
                            lastReportMs = now
                            val frac = totalBytes?.takeIf { it > 0L }?.let { (received.toDouble() / it.toDouble()).toFloat().coerceIn(0f, 1f) }
                            onProgress(UpdateDownloadProgress(frac, received, totalBytes, smoothedSpeed, route.label, "正在通过 ${route.label} 下载…"))
                        }
                    }
                    output.flush()
                }
            }

            if (contentLength != null && received != contentLength) {
                throw BiliException("${route.label} 下载不完整（已接收 $received / $contentLength 字节）。")
            }
            if (received < DEFAULT_MIN_APK_BYTES) {
                throw BiliException("${route.label} 返回的文件过小，可能已损坏。")
            }
            return received
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(
        initialUri: URI,
        network: NetworkSettings,
        userAgent: String,
        rangeHeader: String?,
        connectMs: Int,
        readMs: Int,
    ): HttpURLConnection {
        var current = initialUri
        repeat(8) {
            val conn = network.openConnection(current).apply {
                requestMethod = "GET"
                connectTimeout = connectMs
                readTimeout = readMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", userAgent)
                if (rangeHeader != null) setRequestProperty("Range", rangeHeader)
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw BiliException("下载重定向地址无效。")
                val next = current.resolve(loc)
                if (!next.scheme.equals("https", ignoreCase = true)) {
                    throw BiliException("已拦截非 HTTPS 的不安全重定向。")
                }
                current = next
            } else {
                return conn
            }
        }
        throw BiliException("下载重定向次数过多。")
    }

    private fun verifyDownloadedApk(context: Context, apkFile: File, bytes: Long) {
        if (bytes < DEFAULT_MIN_APK_BYTES) throw BiliException("APK 文件不完整，请重试。")
        val header = ByteArray(4)
        apkFile.inputStream().use { input ->
            if (input.read(header) < 4) throw BiliException("APK 文件头无效。")
        }
        if (header[0] != 'P'.code.toByte() || header[1] != 'K'.code.toByte() ||
            header[2] != 3.toByte() || header[3] != 4.toByte()
        ) {
            throw BiliException("安装包校验失败：非有效的 APK 文件。")
        }
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(apkFile.path, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apkFile.path, 0)
        } ?: throw BiliException("安装包校验失败：系统无法解析该 APK。")
        if (pkgInfo.packageName != context.packageName) {
            throw BiliException("安装包校验失败：包名不匹配（${pkgInfo.packageName}），已阻止安装。")
        }
    }

    fun installApk(context: Context, apkFile: File) {
        val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun cleanupOldApks(dir: File, keepFile: File) {
        runCatching {
            val keepPath = keepFile.canonicalPath
            dir.listFiles()?.forEach { file ->
                if (file.canonicalPath != keepPath) runCatching { file.delete() }
            }
        }
    }
}
