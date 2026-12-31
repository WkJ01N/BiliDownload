package io.github.bilidownload

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.util.Locale

internal data class AppReleaseInfo(
    val version: String,
    val title: String,
    val notes: String,
    val releaseUrl: String,
    val downloadUrl: String,
    val publishedAt: String?,
    val assetName: String = "",
    val assetBytes: Long? = null,
)

internal sealed interface AppUpdateCheckState {
    data object Idle : AppUpdateCheckState
    data object Checking : AppUpdateCheckState
    data class UpToDate(val currentVersion: String, val latestVersion: String, val releaseUrl: String) : AppUpdateCheckState
    data class UpdateAvailable(val currentVersion: String, val latest: AppReleaseInfo) : AppUpdateCheckState
    data class Failed(val message: String) : AppUpdateCheckState
}

internal object AppUpdatePromptPolicy {
    const val PREF_DISMISSED_UPDATE_VERSION = "dismissedUpdateVersion"

    fun shouldShowStartupBanner(
        state: AppUpdateCheckState,
        dismissedVersion: String?,
    ): AppReleaseInfo? {
        val available = state as? AppUpdateCheckState.UpdateAvailable ?: return null
        val latest = AppUpdateChecker.normalizeVersion(available.latest.version)
        if (latest.isEmpty()) return null
        val dismissed = AppUpdateChecker.normalizeVersion(dismissedVersion)
        return available.latest.takeIf { !latest.equals(dismissed, ignoreCase = true) }
    }
}

internal object AppUpdateChecker {
    const val REPO_OWNER = "WkJ01N"
    const val REPO_NAME = "BiliDownload"
    const val RELEASES_PAGE_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val LATEST_RELEASE_WEB_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"

    internal enum class RouteKind { ApiJson, WebLatestRedirect }
    internal data class UpdateRoute(val name: String, val url: String, val kind: RouteKind)

    private const val CONNECT_TIMEOUT_MS = 4_500
    private const val READ_TIMEOUT_MS = 5_500
    private const val MAX_RESPONSE_BYTES = 256 * 1024
    private val RELEASE_TAG_REGEX = Regex("/releases/tag/([^/?#\"'\\s<>]+)")

    internal val routes: List<UpdateRoute> = listOf(
        UpdateRoute("github-api", LATEST_RELEASE_API_URL, RouteKind.ApiJson),
        UpdateRoute("gh-proxy-api", "https://gh-proxy.com/$LATEST_RELEASE_API_URL", RouteKind.ApiJson),
        UpdateRoute("ghfast-api", "https://ghfast.top/$LATEST_RELEASE_API_URL", RouteKind.ApiJson),
        UpdateRoute("ghproxy-net-api", "https://ghproxy.net/$LATEST_RELEASE_API_URL", RouteKind.ApiJson),
        UpdateRoute("github-web", LATEST_RELEASE_WEB_URL, RouteKind.WebLatestRedirect),
        UpdateRoute("gh-proxy-web", "https://gh-proxy.com/$LATEST_RELEASE_WEB_URL", RouteKind.WebLatestRedirect),
        UpdateRoute("ghfast-web", "https://ghfast.top/$LATEST_RELEASE_WEB_URL", RouteKind.WebLatestRedirect),
    )

    suspend fun check(
        currentVersion: String,
        supportedAbis: List<String>,
        network: NetworkSettings = BiliApplication.networkSettings.current,
    ): AppUpdateCheckState = withContext(Dispatchers.IO) {
        var sawNotFound = false
        var sawRateLimit = false
        var lastHttpError: Int? = null
        val ua = "BiliDownload/${normalizeVersion(currentVersion)}"

        for (route in routes) {
            currentCoroutineContext().ensureActive()
            val outcome = tryRoute(route, currentVersion, supportedAbis, network, ua)
            when (outcome) {
                is RouteOutcome.Success -> return@withContext outcome.state
                RouteOutcome.NotFound -> sawNotFound = true
                RouteOutcome.RateLimited -> sawRateLimit = true
                is RouteOutcome.HttpError -> lastHttpError = outcome.code
                RouteOutcome.NetworkOrParseError -> Unit
            }
        }

        when {
            sawNotFound && !sawRateLimit && lastHttpError == null ->
                AppUpdateCheckState.Failed("尚未找到已发布的版本信息。")
            sawRateLimit ->
                AppUpdateCheckState.Failed("所有检查更新线路均受限或超时，请稍后重试或配置代理。")
            else ->
                AppUpdateCheckState.Failed("所有检查更新线路均超时或不可用，请检查网络或代理设置后重试。")
        }
    }

    private sealed interface RouteOutcome {
        data class Success(val state: AppUpdateCheckState) : RouteOutcome
        data object NotFound : RouteOutcome
        data object RateLimited : RouteOutcome
        data class HttpError(val code: Int) : RouteOutcome
        data object NetworkOrParseError : RouteOutcome
    }

    private fun tryRoute(
        route: UpdateRoute,
        currentVersion: String,
        supportedAbis: List<String>,
        network: NetworkSettings,
        userAgent: String,
    ): RouteOutcome {
        val connection = try {
            network.openConnection(URI(route.url)).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = route.kind == RouteKind.ApiJson
                setRequestProperty(
                    "Accept",
                    if (route.kind == RouteKind.ApiJson) "application/vnd.github+json" else "application/json",
                )
                setRequestProperty("User-Agent", userAgent)
            }
        } catch (_: Exception) {
            return RouteOutcome.NetworkOrParseError
        }

        return try {
            val code = connection.responseCode
            if (route.kind == RouteKind.WebLatestRedirect && code in 300..399) {
                val location = connection.getHeaderField("Location")
                val parsed = parseReleaseRedirectLocation(location, currentVersion)
                return if (parsed != null) RouteOutcome.Success(parsed) else RouteOutcome.NetworkOrParseError
            }
            when {
                code == 404 -> RouteOutcome.NotFound
                code == 403 || code == 429 -> RouteOutcome.RateLimited
                code !in 200..299 -> RouteOutcome.HttpError(code)
                else -> {
                    if (route.kind == RouteKind.WebLatestRedirect) {
                        val finalUrl = connection.url?.toString()
                        parseReleaseRedirectLocation(finalUrl, currentVersion)?.let {
                            return RouteOutcome.Success(it)
                        }
                    }
                    val body = connection.inputStream.use { input ->
                        val out = ByteArrayOutputStream(8192)
                        val buf = ByteArray(4096)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_RESPONSE_BYTES) return RouteOutcome.NetworkOrParseError
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                    val state = if (body.trimStart().startsWith("{")) {
                        parseReleaseJson(body, currentVersion, supportedAbis)
                    } else if (route.kind == RouteKind.WebLatestRedirect) {
                        parseReleaseRedirectLocation(body, currentVersion)
                            ?: AppUpdateCheckState.Failed("无法解析最新版本信息。")
                    } else {
                        AppUpdateCheckState.Failed("无法解析最新版本信息。")
                    }
                    if (state is AppUpdateCheckState.Failed) RouteOutcome.NetworkOrParseError
                    else RouteOutcome.Success(state)
                }
            }
        } catch (_: IOException) {
            RouteOutcome.NetworkOrParseError
        } catch (_: Exception) {
            RouteOutcome.NetworkOrParseError
        } finally {
            connection.disconnect()
        }
    }

    internal fun parseReleaseRedirectLocation(
        locationOrText: String?,
        currentVersion: String,
    ): AppUpdateCheckState? {
        if (locationOrText.isNullOrBlank()) return null
        val match = RELEASE_TAG_REGEX.find(locationOrText) ?: return null
        val rawTag = match.groupValues.getOrNull(1)?.trim().orEmpty()
        val latestVersion = normalizeVersion(rawTag)
        if (latestVersion.isEmpty()) return null
        val canonicalTag = if (rawTag.startsWith("v", ignoreCase = true)) rawTag else "v$latestVersion"
        val releaseUrl = validateGithubUrl("https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$canonicalTag")
            ?: RELEASES_PAGE_URL
        val normalizedCurrent = normalizeVersion(currentVersion)
        return if (compareVersions(latestVersion, normalizedCurrent) > 0) {
            AppUpdateCheckState.UpdateAvailable(
                currentVersion = normalizedCurrent,
                latest = AppReleaseInfo(
                    version = latestVersion,
                    title = canonicalTag,
                    notes = "",
                    releaseUrl = releaseUrl,
                    downloadUrl = releaseUrl,
                    publishedAt = null,
                ),
            )
        } else {
            AppUpdateCheckState.UpToDate(
                currentVersion = normalizedCurrent,
                latestVersion = latestVersion,
                releaseUrl = releaseUrl,
            )
        }
    }

    internal fun parseReleaseJson(
        json: String,
        currentVersion: String,
        supportedAbis: List<String> = emptyList(),
    ): AppUpdateCheckState {
        val root = JSONObject(json)
        val latestVersion = normalizeVersion(root.optString("tag_name"))
        if (latestVersion.isEmpty()) return AppUpdateCheckState.Failed("无法解析最新版本信息。")

        val title = root.optString("name").trim().ifEmpty { "v$latestVersion" }
        val notes = root.optString("body").trim()
        val releaseUrl = validateGithubUrl(root.optString("html_url")) ?: RELEASES_PAGE_URL
        val publishedAt = root.optString("published_at").trim().takeIf { it.isNotEmpty() }

        val assets = mutableListOf<Triple<String, String, Long?>>()
        val assetsArray = root.optJSONArray("assets")
        if (assetsArray != null) {
            for (i in 0 until assetsArray.length()) {
                val asset = assetsArray.optJSONObject(i) ?: continue
                val name = asset.optString("name").trim()
                val url = validateGithubUrl(asset.optString("browser_download_url")) ?: continue
                val size = asset.optLong("size", 0L).takeIf { it > 0L }
                if (name.isNotEmpty()) assets += Triple(name, url, size)
            }
        }

        val apkAssets = assets.filter { it.first.endsWith(".apk", ignoreCase = true) }
        val preferredAbi = supportedAbis.firstOrNull { abi ->
            apkAssets.any { it.first.contains(abi, ignoreCase = true) }
        }
        val pickedApk = when {
            preferredAbi != null -> apkAssets.first { it.first.contains(preferredAbi, ignoreCase = true) }
            apkAssets.any { it.first.contains("arm64-v8a", ignoreCase = true) } ->
                apkAssets.first { it.first.contains("arm64-v8a", ignoreCase = true) }
            apkAssets.isNotEmpty() -> apkAssets.first()
            else -> null
        }
        val downloadUrl = pickedApk?.second ?: releaseUrl

        val normalizedCurrent = normalizeVersion(currentVersion)
        return if (compareVersions(latestVersion, normalizedCurrent) > 0) {
            AppUpdateCheckState.UpdateAvailable(
                currentVersion = normalizedCurrent,
                latest = AppReleaseInfo(
                    version = latestVersion,
                    title = title,
                    notes = notes,
                    releaseUrl = releaseUrl,
                    downloadUrl = downloadUrl,
                    publishedAt = publishedAt,
                    assetName = pickedApk?.first.orEmpty(),
                    assetBytes = pickedApk?.third,
                ),
            )
        } else {
            AppUpdateCheckState.UpToDate(
                currentVersion = normalizedCurrent,
                latestVersion = latestVersion,
                releaseUrl = releaseUrl,
            )
        }
    }

    internal fun normalizeVersion(raw: String?): String {
        var text = raw.orEmpty().trim()
        if (text.startsWith("v", ignoreCase = true)) text = text.substring(1)
        val plus = text.indexOf('+')
        if (plus >= 0) text = text.substring(0, plus)
        return text.trim()
    }

    internal fun compareVersions(left: String, right: String): Int {
        val (leftCore, leftPre) = splitVersion(left)
        val (rightCore, rightPre) = splitVersion(right)
        val maxLen = maxOf(leftCore.size, rightCore.size)
        for (i in 0 until maxLen) {
            val a = leftCore.getOrElse(i) { 0 }
            val b = rightCore.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        if (leftPre.isEmpty() && rightPre.isEmpty()) return 0
        if (leftPre.isEmpty()) return 1
        if (rightPre.isEmpty()) return -1
        return leftPre.lowercase(Locale.ROOT).compareTo(rightPre.lowercase(Locale.ROOT))
    }

    private fun splitVersion(raw: String): Pair<List<Int>, String> {
        val normalized = normalizeVersion(raw)
        val dash = normalized.indexOf('-')
        val core = if (dash >= 0) normalized.substring(0, dash) else normalized
        val pre = if (dash >= 0) normalized.substring(dash + 1) else ""
        val numbers = core.split('.').filter { it.isNotEmpty() }.map { it.toIntOrNull()?.coerceAtLeast(0) ?: 0 }
        return numbers to pre
    }

    internal fun validateGithubUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host != "github.com" && !host.endsWith(".githubusercontent.com")) return null
        return uri.toASCIIString()
    }
}
