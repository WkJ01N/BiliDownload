package io.github.bilidownload

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.ViewGroup
import android.webkit.*
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.bilidownload.ui.components.SaltAnimatedAlertBanner
import io.github.bilidownload.ui.components.SaltButton
import io.github.bilidownload.ui.components.SaltIconButton
import io.github.bilidownload.ui.components.SaltOutlinedButton
import io.github.bilidownload.ui.components.SaltTonalButton
import kotlinx.coroutines.*
import java.net.URI

enum class LoginPlatform {
    Bilibili, YouTube, X, Netease, Douyin, Xiaohongshu, Instagram, Pixiv,
    Osu, NicoNico, Facebook, TikTok, Twitch, Reddit, Bandcamp,
}

data class LoginLaunchRequest(
    val platform: LoginPlatform,
    val verifyMode: Boolean = false,
    val targetUrl: String? = null,
)

class LoginActivity : ComponentActivity() {
    class Contract : ActivityResultContract<LoginLaunchRequest, LoginResult>() {
        override fun createIntent(context: Context, input: LoginLaunchRequest) =
            Intent(context, LoginActivity::class.java)
                .putExtra("platform", input.platform.name)
                .putExtra("verifyMode", input.verifyMode)
                .apply { input.targetUrl?.let { putExtra("targetUrl", it) } }

        override fun parseResult(resultCode: Int, intent: Intent?) = when (resultCode) {
            RESULT_OK -> LoginResult(LoginOutcome.Success)
            RESULT_FIRST_USER -> LoginResult(LoginOutcome.Failed, intent?.getStringExtra("message"))
            else -> LoginResult(LoginOutcome.Canceled)
        }
    }

    private var web: WebView? = null
    private var popupWeb: WebView? = null
    private var popupHost: FrameLayout? = null

    companion object {
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val DOUYIN_LOGIN_URL = "https://www.douyin.com/user/self"
        private const val XHS_LOGIN_URL = "https://www.xiaohongshu.com/explore"
        private val GOOGLE_AUTH_DOMAINS = setOf(
            "google.com", "googleapis.com", "gstatic.com", "googleusercontent.com",
            "gvt1.com", "accounts.youtube.com",
        )
    }

    private fun isCurrent(view: WebView?): Boolean =
        view != null && view === web && !isFinishing && !isDestroyed

    private fun releasePopupWebView() {
        val child = popupWeb ?: return
        popupWeb = null
        (child.parent as? ViewGroup)?.removeView(child)
        child.destroy()
    }

    private fun releaseWebView(view: WebView) {
        releasePopupWebView()
        if (web !== view) return
        web = null
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
    }

    private fun isGoogleAuthUrl(url: String?): Boolean = runCatching {
        if (url.isNullOrBlank()) return false
        val uri = URI(url)
        val host = uri.host.orEmpty().lowercase()
        host == "accounts.google.com" || host.endsWith(".accounts.google.com") ||
            (host == "accounts.youtube.com")
    }.getOrDefault(false)

    private fun externalBrowserUrl(platform: LoginPlatform): String = when (platform) {
        LoginPlatform.Bilibili -> "https://passport.bilibili.com/login"
        LoginPlatform.YouTube -> "https://www.youtube.com/"
        LoginPlatform.X -> "https://x.com/i/flow/login"
        LoginPlatform.Netease -> "https://music.163.com/"
        LoginPlatform.Douyin -> DOUYIN_LOGIN_URL
        LoginPlatform.Xiaohongshu -> XHS_LOGIN_URL
        LoginPlatform.Instagram -> "https://www.instagram.com/accounts/login/"
        LoginPlatform.Pixiv -> "https://accounts.pixiv.net/login"
        LoginPlatform.Osu -> "https://osu.ppy.sh/home"
        LoginPlatform.NicoNico -> "https://account.nicovideo.jp/login"
        LoginPlatform.Facebook -> "https://www.facebook.com/login/"
        LoginPlatform.TikTok -> "https://www.tiktok.com/login"
        LoginPlatform.Twitch -> "https://www.twitch.tv/login"
        LoginPlatform.Reddit -> "https://www.reddit.com/login/"
        LoginPlatform.Bandcamp -> "https://bandcamp.com/"
    }

    private fun toBridgePlatform(platform: LoginPlatform): BridgePlatform? = when (platform) {
        LoginPlatform.Douyin -> BridgePlatform.Douyin
        LoginPlatform.Xiaohongshu -> BridgePlatform.Xiaohongshu
        LoginPlatform.Instagram -> BridgePlatform.Instagram
        LoginPlatform.Pixiv -> BridgePlatform.Pixiv
        LoginPlatform.Osu -> BridgePlatform.Osu
        LoginPlatform.NicoNico -> BridgePlatform.NicoNico
        LoginPlatform.Facebook -> BridgePlatform.Facebook
        LoginPlatform.TikTok -> BridgePlatform.TikTok
        LoginPlatform.Twitch -> BridgePlatform.Twitch
        LoginPlatform.Reddit -> BridgePlatform.Reddit
        LoginPlatform.Bandcamp -> BridgePlatform.Bandcamp
        else -> null
    }

    private fun isDouyinAppDownloadUrl(url: String): Boolean = runCatching {
        val uri = URI(url)
        val host = uri.host.orEmpty().lowercase()
        val path = uri.path.orEmpty().lowercase()
        host == "d.douyin.com" ||
            host == "app.douyin.com" ||
            host == "m.douyin.com" ||
            host == "z.douyin.com" ||
            path.startsWith("/download") ||
            path.startsWith("/app") ||
            path.startsWith("/falcon/webcast_opensec")
    }.getOrDefault(false)

    private fun isXiaohongshuAppDownloadUrl(url: String): Boolean = runCatching {
        val uri = URI(url)
        val host = uri.host.orEmpty().lowercase()
        val path = uri.path.orEmpty().lowercase()
        host == "download.xiaohongshu.com" || path.startsWith("/download")
    }.getOrDefault(false)

    private fun isAllowedLoginUrl(url: String, platform: LoginPlatform): Boolean {
        if (platform != LoginPlatform.Bilibili && isAllowedHttpsHost(url, GOOGLE_AUTH_DOMAINS)) return true
        return when (platform) {
            LoginPlatform.Bilibili -> Links.allowed(url)
            LoginPlatform.YouTube -> isAllowedHttpsHost(url, setOf("youtube.com", "youtu.be"))
            LoginPlatform.X -> isAllowedHttpsHost(
                url,
                setOf("x.com", "twitter.com", "twimg.com", "arkoselabs.com", "funcaptcha.com", "appleid.apple.com"),
            )
            LoginPlatform.Netease -> isAllowedHttpsHost(
                url,
                setOf("music.163.com", "163.com", "163cn.tv", "126.net", "127.net", "netease.com", "ntes.com"),
            )
            LoginPlatform.Douyin -> isAllowedHttpsHost(
                url,
                setOf("douyin.com", "iesdouyin.com", "bytedance.com", "byteimg.com", "zjcdn.com", "snssdk.com", "amemv.com", "douyincdn.com", "volces.com", "pstatp.com"),
            )
            LoginPlatform.Xiaohongshu -> isAllowedHttpsHost(
                url,
                setOf("xiaohongshu.com", "xhscdn.com", "xhslink.com", "fengkongcloud.com", "geetest.com"),
            )
            LoginPlatform.Instagram -> isAllowedHttpsHost(
                url,
                setOf("instagram.com", "facebook.com", "fbcdn.net", "cdninstagram.com", "meta.com"),
            )
            LoginPlatform.Pixiv -> isAllowedHttpsHost(
                url,
                setOf("pixiv.net", "pximg.net", "recaptcha.net", "hcaptcha.com", "appleid.apple.com"),
            )
            LoginPlatform.Osu -> isAllowedHttpsHost(
                url,
                setOf("osu.ppy.sh", "ppy.sh", "hcaptcha.com", "cloudflare.com", "challenges.cloudflare.com"),
            )
            LoginPlatform.NicoNico -> isAllowedHttpsHost(
                url,
                setOf("nicovideo.jp", "nico.ms", "nimg.jp", "appleid.apple.com", "hcaptcha.com", "recaptcha.net"),
            )
            LoginPlatform.Facebook -> isAllowedHttpsHost(
                url,
                setOf("facebook.com", "fb.com", "fbcdn.net", "fbsbx.com", "meta.com", "messenger.com"),
            )
            LoginPlatform.TikTok -> isAllowedHttpsHost(
                url,
                setOf("tiktok.com", "tiktokcdn.com", "tiktokv.com", "bytedance.com", "byteoversea.com", "ibytedtos.com", "appleid.apple.com"),
            )
            LoginPlatform.Twitch -> isAllowedHttpsHost(
                url,
                setOf("twitch.tv", "ttvnw.net", "jtvnw.net", "twitchcdn.net", "amazon.com", "arkoselabs.com", "funcaptcha.com"),
            )
            LoginPlatform.Reddit -> isAllowedHttpsHost(
                url,
                setOf("reddit.com", "redditstatic.com", "redd.it", "redditmedia.com", "appleid.apple.com", "hcaptcha.com", "recaptcha.net"),
            )
            LoginPlatform.Bandcamp -> isAllowedHttpsHost(
                url,
                setOf("bandcamp.com", "bcbits.com", "fastly.net", "hcaptcha.com", "recaptcha.net", "cloudflare.com", "challenges.cloudflare.com"),
            )
        }
    }

    private fun isAllowedHttpsHost(url: String, domains: Set<String>): Boolean = runCatching {
        val uri = URI(url)
        val host = uri.host.orEmpty().lowercase()
        uri.scheme == "https" && uri.port == -1 && domains.any { host == it || host.endsWith(".$it") }
    }.getOrDefault(false)

    private fun readBilibiliCookie(cm: CookieManager): String {
        val origins = listOf(
            "https://www.bilibili.com/",
            "https://m.bilibili.com/",
            "https://passport.bilibili.com/",
        )
        for (origin in origins) {
            val cookie = cm.getCookie(origin).orEmpty()
            if (cookie.contains("SESSDATA=")) return cookie
        }
        return ""
    }

    /** NetEase auth cookies can live on either the desktop or the mobile web origin. */
    private fun readNeteaseCookie(cm: CookieManager): String {
        var header = ""
        for (origin in listOf("https://music.163.com/", "https://y.music.163.com/", "https://interface.music.163.com/")) {
            header = NeteaseCookies.merge(header, cm.getCookie(origin).orEmpty())
        }
        return header
    }

    private fun hasDetectedSession(platform: LoginPlatform): Boolean {
        val cm = CookieManager.getInstance()
        return when (platform) {
            LoginPlatform.Bilibili -> readBilibiliCookie(cm).isNotEmpty()
            LoginPlatform.YouTube -> YoutubeCookies.hasAuthCookies(
                listOfNotNull(
                    cm.getCookie("https://www.youtube.com/"),
                    cm.getCookie("https://m.youtube.com/"),
                    cm.getCookie("https://music.youtube.com/"),
                ),
                x = false,
            )
            LoginPlatform.X -> YoutubeCookies.hasAuthCookies(
                listOfNotNull(
                    cm.getCookie("https://x.com/"),
                    cm.getCookie("https://twitter.com/"),
                ),
                x = true,
            )
            LoginPlatform.Netease -> NeteaseCookies.hasAuth(readNeteaseCookie(cm))
            LoginPlatform.Douyin -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Douyin,
                listOfNotNull(cm.getCookie("https://www.douyin.com/"), cm.getCookie("https://www.iesdouyin.com/")),
            )
            LoginPlatform.Xiaohongshu -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Xiaohongshu,
                listOfNotNull(cm.getCookie("https://www.xiaohongshu.com/")),
            )
            LoginPlatform.Instagram -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Instagram,
                listOfNotNull(cm.getCookie("https://www.instagram.com/")),
            )
            LoginPlatform.Pixiv -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Pixiv,
                listOfNotNull(cm.getCookie("https://www.pixiv.net/")),
            )
            LoginPlatform.Osu -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Osu,
                listOfNotNull(cm.getCookie("https://osu.ppy.sh/")),
            )
            LoginPlatform.NicoNico -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.NicoNico,
                listOfNotNull(cm.getCookie("https://www.nicovideo.jp/"), cm.getCookie("https://account.nicovideo.jp/")),
            )
            LoginPlatform.Facebook -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Facebook,
                listOfNotNull(cm.getCookie("https://www.facebook.com/"), cm.getCookie("https://m.facebook.com/")),
            )
            LoginPlatform.TikTok -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.TikTok,
                listOfNotNull(cm.getCookie("https://www.tiktok.com/")),
            )
            LoginPlatform.Twitch -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Twitch,
                listOfNotNull(cm.getCookie("https://www.twitch.tv/")),
            )
            LoginPlatform.Reddit -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Reddit,
                listOfNotNull(cm.getCookie("https://www.reddit.com/"), cm.getCookie("https://old.reddit.com/")),
            )
            LoginPlatform.Bandcamp -> YoutubeCookies.hasExternalAuthCookies(
                BridgePlatform.Bandcamp,
                listOfNotNull(cm.getCookie("https://bandcamp.com/")),
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val platform = LoginPlatform.entries.firstOrNull { it.name == intent.getStringExtra("platform") }
            ?: LoginPlatform.Bilibili
        val verifyMode = intent.getBooleanExtra("verifyMode", false)
        val customTargetUrl = intent.getStringExtra("targetUrl")?.takeIf { isAllowedLoginUrl(it, platform) }

        val title = when (platform) {
            LoginPlatform.Bilibili -> "登录 B 站"
            LoginPlatform.YouTube -> "登录 YouTube"
            LoginPlatform.X -> "登录 X"
            LoginPlatform.Netease -> "登录网易云音乐"
            LoginPlatform.Douyin -> "登录抖音"
            LoginPlatform.Xiaohongshu -> "登录小红书"
            LoginPlatform.Instagram -> "登录 Instagram"
            LoginPlatform.Pixiv -> "登录 Pixiv"
            LoginPlatform.Osu -> "登录 osu!"
            LoginPlatform.NicoNico -> "登录 NicoNico"
            LoginPlatform.Facebook -> "登录 Facebook"
            LoginPlatform.TikTok -> "登录 TikTok"
            LoginPlatform.Twitch -> "登录 Twitch"
            LoginPlatform.Reddit -> "登录 Reddit"
            LoginPlatform.Bandcamp -> if (verifyMode) "Bandcamp 人机验证" else "登录 Bandcamp"
        }
        val startUrl = when (platform) {
            LoginPlatform.Bilibili -> "https://passport.bilibili.com/login"
            LoginPlatform.YouTube -> "https://accounts.google.com/ServiceLogin?service=youtube&passive=true&continue=https%3A%2F%2Fwww.youtube.com%2F"
            LoginPlatform.X -> "https://x.com/i/flow/login"
            LoginPlatform.Netease -> NeteaseClient.LOGIN_URL
            LoginPlatform.Douyin -> DOUYIN_LOGIN_URL
            LoginPlatform.Xiaohongshu -> XHS_LOGIN_URL
            LoginPlatform.Instagram -> "https://www.instagram.com/accounts/login/"
            LoginPlatform.Pixiv -> "https://accounts.pixiv.net/login"
            LoginPlatform.Osu -> "https://osu.ppy.sh/home"
            LoginPlatform.NicoNico -> "https://account.nicovideo.jp/login"
            LoginPlatform.Facebook -> "https://www.facebook.com/login/"
            LoginPlatform.TikTok -> "https://www.tiktok.com/login"
            LoginPlatform.Twitch -> "https://www.twitch.tv/login"
            LoginPlatform.Reddit -> "https://www.reddit.com/login/"
            LoginPlatform.Bandcamp -> if (verifyMode) (customTargetUrl ?: "https://bandcamp.com/") else "https://bandcamp.com/login"
        }

        setContent {
            val prefs = getSharedPreferences("settings", MODE_PRIVATE)
            val theme = prefs.getString("theme", "Default")
            val accent = prefs.getString("accent", "Pink") ?: "Pink"
            val dark = theme == "Dark" || theme == "Default" && isSystemInDarkTheme()

            DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT) else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
                    navigationBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT) else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
                )
                onDispose {}
            }

            BiliTheme(dark = dark, accent = accent) {
                var message by remember { mutableStateOf("") }
                var authReady by remember { mutableStateOf(false) }
                var googleNoticeVisible by remember { mutableStateOf(platform == LoginPlatform.YouTube) }
                var hasPopup by remember { mutableStateOf(false) }
                var verifying by remember { mutableStateOf(false) }
                var completed by remember { mutableStateOf(false) }
                var pageProgress by remember { mutableIntStateOf(0) }
                var canGoBack by remember { mutableStateOf(false) }
                val scope = rememberCoroutineScope()
                val supportsCookieImport = platform != LoginPlatform.Bilibili && platform != LoginPlatform.Netease

                val importCookiesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri == null || completed || verifying) return@rememberLauncherForActivityResult
                    scope.launch {
                        verifying = true
                        try {
                            when (platform) {
                                LoginPlatform.YouTube -> {
                                    BiliApplication.youtube.import(uri, x = false)
                                    val cookies = withContext(Dispatchers.IO) { BiliApplication.youtube.session.get() }
                                    val name = withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchYoutubeUsername(cookies) }
                                    if (!name.isNullOrBlank()) BiliApplication.youtube.session.updateProfile(name)
                                }
                                LoginPlatform.X -> {
                                    BiliApplication.youtube.import(uri, x = true)
                                    val cookies = withContext(Dispatchers.IO) { BiliApplication.youtube.xSession.get() }
                                    val name = withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchXUsername(cookies) }
                                    if (!name.isNullOrBlank()) BiliApplication.youtube.xSession.updateProfile(name)
                                }
                                else -> {
                                    val ext = toBridgePlatform(platform) ?: throw BiliException("当前平台暂不支持导入 cookies.txt。")
                                    BiliApplication.youtube.importExternal(uri, ext)
                                    val sess = BiliApplication.youtube.externalSession(ext)
                                    val cookies = withContext(Dispatchers.IO) { sess?.get().orEmpty() }
                                    val name = withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchExternalUsername(ext, cookies) }
                                    if (!name.isNullOrBlank()) sess?.updateProfile(name)
                                }
                            }
                            completed = true
                            message = ""
                            setResult(RESULT_OK)
                            CookieManager.getInstance().removeAllCookies { if (!isFinishing && !isDestroyed) finish() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message = if (e is BiliException) e.message.orEmpty() else "导入 cookies.txt 失败，请确认文件格式。"
                        } finally {
                            verifying = false
                        }
                    }
                }

                suspend fun detectCurrentSession(view: WebView): Boolean {
                    if (!isCurrent(view)) return false
                    if (platform == LoginPlatform.Xiaohongshu) {
                        val state = checkXiaohongshuWebViewLoginState(view)
                        if (state == false) return false
                        if (state == true) return true
                    }
                    if (platform == LoginPlatform.Reddit) {
                        val state = checkRedditWebViewLoginState(view)
                        if (state == true) return true
                        if (state == false) return false
                    }
                    if (platform == LoginPlatform.Bandcamp && verifyMode) {
                        val tralbum = extractBandcampTralbumJson(view)
                        if (!tralbum.isNullOrBlank()) return true
                    }
                    return hasDetectedSession(platform)
                }

                suspend fun completeLogin(autoTriggered: Boolean) {
                    val current = web ?: return
                    if (!isCurrent(current) || verifying || completed) return
                    verifying = true
                    try {
                        val cm = CookieManager.getInstance()
                        when (platform) {
                            LoginPlatform.Bilibili -> {
                                val cookie = readBilibiliCookie(cm)
                                if (cookie.isEmpty()) throw BiliException("还没有获取到登录信息，请先完成网页登录。")
                                val nav = BiliApplication.api.api("https://api.bilibili.com/x/web-interface/nav", cookie)
                                if (!isCurrent(current)) return
                                if (!nav.optBoolean("isLogin")) throw BiliException("登录验证未通过，请重试。")
                                BiliApplication.session.save(cookie, nav.optString("uname"))
                                BiliApplication.session.state = SessionState.Authenticated
                            }
                            LoginPlatform.YouTube -> {
                                val pairs = listOf(
                                    "youtube.com" to "https://www.youtube.com/",
                                    "m.youtube.com" to "https://m.youtube.com/",
                                    "music.youtube.com" to "https://music.youtube.com/",
                                ).mapNotNull { (domain, url) ->
                                    cm.getCookie(url)?.let { domain to it }
                                }
                                val netscape = YoutubeCookies.fromWebViewCookies(pairs, x = false)
                                val username = extractWebViewUsername(current, LoginPlatform.YouTube)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchYoutubeUsername(netscape) }
                                BiliApplication.youtube.session.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.X -> {
                                val pairs = listOf(
                                    "x.com" to "https://x.com/",
                                    "twitter.com" to "https://twitter.com/",
                                ).mapNotNull { (domain, url) ->
                                    cm.getCookie(url)?.let { domain to it }
                                }
                                val netscape = YoutubeCookies.fromWebViewCookies(pairs, x = true)
                                val username = extractWebViewUsername(current, LoginPlatform.X)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchXUsername(netscape) }
                                BiliApplication.youtube.xSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Netease -> {
                                var cookie = readNeteaseCookie(cm)
                                var tries = 0
                                while (cookie.isEmpty() && tries++ < 12) {
                                    delay(300L)
                                    if (!isCurrent(current)) return
                                    cookie = readNeteaseCookie(cm)
                                }
                                if (cookie.isEmpty()) throw BiliException("还没有获取到登录信息，请先完成网页登录。")
                                BiliApplication.netease.validateAndSave(cookie)
                            }
                            LoginPlatform.Douyin -> {
                                val pairs = listOf(
                                    "douyin.com" to "https://www.douyin.com/",
                                    "iesdouyin.com" to "https://www.iesdouyin.com/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.Douyin, pairs)
                                val username = extractWebViewUsername(current, LoginPlatform.Douyin)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchDouyinUsername(netscape) }
                                BiliApplication.youtube.douyinSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Xiaohongshu -> {
                                val xhsState = checkXiaohongshuWebViewLoginState(current)
                                if (xhsState == false) {
                                    throw BiliException("尚未检测到小红书登录状态，请先完成网页登录。")
                                }
                                val pairs = listOf(
                                    "xiaohongshu.com" to "https://www.xiaohongshu.com/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(
                                    BridgePlatform.Xiaohongshu,
                                    pairs,
                                    webViewConfirmedLogin = xhsState == true,
                                )
                                val username = extractWebViewUsername(current, LoginPlatform.Xiaohongshu)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchXiaohongshuUsername(netscape) }
                                BiliApplication.youtube.xiaohongshuSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Instagram -> {
                                val pairs = listOf(
                                    "instagram.com" to "https://www.instagram.com/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.Instagram, pairs)
                                val username = extractWebViewUsername(current, LoginPlatform.Instagram)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchInstagramUsername(netscape) }
                                BiliApplication.youtube.instagramSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Pixiv -> {
                                val pairs = listOf(
                                    "pixiv.net" to "https://www.pixiv.net/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.Pixiv, pairs)
                                val username = extractWebViewUsername(current, LoginPlatform.Pixiv)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchPixivUsername(netscape) }
                                BiliApplication.youtube.pixivSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Osu -> {
                                val pairs = listOf(
                                    "osu.ppy.sh" to "https://osu.ppy.sh/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.Osu, pairs)
                                val username = extractWebViewUsername(current, LoginPlatform.Osu)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchOsuUsername(netscape) }
                                BiliApplication.youtube.osuSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.NicoNico -> {
                                val pairs = listOf(
                                    "nicovideo.jp" to "https://www.nicovideo.jp/",
                                    "account.nicovideo.jp" to "https://account.nicovideo.jp/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.NicoNico, pairs)
                                val username = extractWebViewUsername(current, LoginPlatform.NicoNico)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchNicoNicoUsername(netscape) }
                                BiliApplication.youtube.niconicoSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Facebook -> {
                                val pairs = listOf(
                                    "facebook.com" to "https://www.facebook.com/",
                                    "m.facebook.com" to "https://m.facebook.com/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.Facebook, pairs)
                                val username = extractWebViewUsername(current, LoginPlatform.Facebook)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchFacebookUsername(netscape) }
                                BiliApplication.youtube.facebookSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.TikTok -> {
                                val pairs = listOf(
                                    "tiktok.com" to "https://www.tiktok.com/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.TikTok, pairs)
                                val username = extractWebViewUsername(current, LoginPlatform.TikTok)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchTikTokUsername(netscape) }
                                BiliApplication.youtube.tiktokSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Twitch -> {
                                val pairs = listOf(
                                    "twitch.tv" to "https://www.twitch.tv/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.Twitch, pairs)
                                val username = extractWebViewUsername(current, LoginPlatform.Twitch)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchTwitchUsername(netscape) }
                                BiliApplication.youtube.twitchSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Reddit -> {
                                val redditState = checkRedditWebViewLoginState(current)
                                val pairs = listOf(
                                    "reddit.com" to "https://www.reddit.com/",
                                    "old.reddit.com" to "https://old.reddit.com/",
                                ).mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val cookieNames = pairs.flatMap { (_, h) ->
                                    h.split(';').mapNotNull { it.substringBefore('=').trim().takeIf(String::isNotEmpty) }
                                }.distinct().joinToString(",")
                                AppDiagnosticsLog.info("Login", "Reddit completeLogin: domState=$redditState, cookieNames=[$cookieNames]")
                                val netscape = YoutubeCookies.fromExternalWebViewCookies(
                                    BridgePlatform.Reddit,
                                    pairs,
                                    webViewConfirmedLogin = redditState == true,
                                )
                                val username = extractWebViewUsername(current, LoginPlatform.Reddit)
                                    ?: withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchRedditUsername(netscape) }
                                AppDiagnosticsLog.info("Login", "Reddit saved session, username=${username ?: "<none>"}")
                                BiliApplication.youtube.redditSession.save(netscape, username.orEmpty())
                            }
                            LoginPlatform.Bandcamp -> {
                                val pairs = buildList {
                                    add("bandcamp.com" to "https://bandcamp.com/")
                                    customTargetUrl?.let { target ->
                                        runCatching { URI(target).host?.lowercase() }.getOrNull()?.let { h ->
                                            if (h != "bandcamp.com") add(h to "https://$h/")
                                        }
                                    }
                                    current.url?.let { cur ->
                                        runCatching { URI(cur).host?.lowercase() }.getOrNull()?.let { h ->
                                            if (h != "bandcamp.com" && none { it.first == h }) add(h to "https://$h/")
                                        }
                                    }
                                }.mapNotNull { (domain, url) -> cm.getCookie(url)?.let { domain to it } }
                                val cookieNames = pairs.flatMap { (_, h) ->
                                    h.split(';').mapNotNull { it.substringBefore('=').trim().takeIf(String::isNotEmpty) }
                                }.distinct().joinToString(",")
                                val tralbumJson = if (verifyMode) extractBandcampTralbumJson(current) else null
                                if (!tralbumJson.isNullOrBlank()) {
                                    BandcampVerifiedCache.put(customTargetUrl ?: current.url, tralbumJson)
                                    BandcampVerifiedCache.put(current.url, tralbumJson)
                                }
                                AppDiagnosticsLog.info("Login", "Bandcamp completeLogin: verifyMode=$verifyMode, hasTralbum=${!tralbumJson.isNullOrBlank()}, cookieNames=[$cookieNames]")
                                val existingCookies = BiliApplication.youtube.bandcampSession.get()
                                val existingUser = BiliApplication.youtube.bandcampSession.account.value.username.orEmpty()
                                val freshNetscape = runCatching {
                                    YoutubeCookies.fromExternalWebViewCookies(
                                        BridgePlatform.Bandcamp,
                                        pairs,
                                        webViewConfirmedLogin = verifyMode,
                                    )
                                }.getOrElse { err ->
                                    if (verifyMode && !tralbumJson.isNullOrBlank()) "" else throw err
                                }
                                val mergedNetscape = if (verifyMode && existingCookies.isNotBlank() && freshNetscape.isNotBlank()) {
                                    val byKey = LinkedHashMap<Pair<String, String>, String>()
                                    for (block in listOf(existingCookies, freshNetscape)) {
                                        for (line in block.lineSequence()) {
                                            val cols = line.removePrefix("#HttpOnly_").split('\t')
                                            if (cols.size == 7) byKey[cols[0] to cols[5]] = line
                                        }
                                    }
                                    "# Netscape HTTP Cookie File\n" + byKey.values.joinToString("\n") + "\n"
                                } else {
                                    freshNetscape.ifBlank { existingCookies }
                                }
                                val username = extractWebViewUsername(current, LoginPlatform.Bandcamp)
                                    ?: existingUser.takeIf { it.isNotBlank() }
                                    ?: mergedNetscape.takeIf { it.isNotBlank() }?.let {
                                        withTimeoutOrNull(4_500L) { PlatformProfileProbe.fetchBandcampUsername(it) }
                                    }
                                AppDiagnosticsLog.info("Login", "Bandcamp saved session, username=${username ?: "<none>"}")
                                if (mergedNetscape.isNotBlank()) {
                                    BiliApplication.youtube.bandcampSession.save(mergedNetscape, username.orEmpty())
                                }
                            }
                        }
                        if (!isCurrent(current)) return
                        completed = true
                        message = ""
                        setResult(RESULT_OK)
                        cm.removeAllCookies { if (isCurrent(current)) finish() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!autoTriggered && isCurrent(current)) {
                            message = if (e is BiliException) e.message.orEmpty() else "登录验证失败，请检查网络后重试。"
                            setResult(RESULT_FIRST_USER, Intent().putExtra("message", message))
                        }
                    } finally {
                        verifying = false
                    }
                }

                // SPA logins often set auth cookies via XHR without full page reload
                LaunchedEffect(platform) {
                    while (!completed) {
                        delay(800L)
                        if (isFinishing || isDestroyed || completed) break
                        val current = web ?: continue
                        if (!verifying) {
                            val detected = detectCurrentSession(current)
                            authReady = detected
                            if (detected && (platform == LoginPlatform.Bilibili || platform == LoginPlatform.Netease)) {
                                completeLogin(autoTriggered = true)
                            }
                        }
                    }
                }

                BackHandler(enabled = hasPopup || canGoBack) {
                    if (hasPopup) {
                        val child = popupWeb
                        if (child?.canGoBack() == true) {
                            child.goBack()
                        } else {
                            releasePopupWebView()
                            hasPopup = false
                        }
                    } else {
                        web?.goBack()
                    }
                }

                Surface(modifier = Modifier.fillMaxSize(), color = saltColors().card) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .imePadding(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SaltIconButton(onClick = { setResult(RESULT_CANCELED); finish() }) {
                                Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "返回")
                            }
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.weight(1f),
                            )
                            SaltIconButton(onClick = { web?.reload() }) {
                                Icon(painterResource(R.drawable.ic_refresh), contentDescription = "刷新")
                            }
                            SaltButton(
                                enabled = !verifying && !completed,
                                shape = RoundedCornerShape(12.dp),
                                onClick = { scope.launch { completeLogin(autoTriggered = false) } },
                            ) {
                                Text(
                                    when {
                                        verifying || completed -> "验证中…"
                                        platform == LoginPlatform.Bandcamp && verifyMode -> "完成验证"
                                        else -> "完成登录"
                                    },
                                )
                            }
                        }

                        Box(modifier = Modifier.fillMaxWidth()) {
                            HorizontalDivider(thickness = 0.5.dp, color = saltColors().subtleBorder)
                            androidx.compose.animation.AnimatedVisibility(
                                visible = pageProgress in 1..99,
                                enter = fadeIn(tween(150)),
                                exit = fadeOut(tween(220)),
                            ) {
                                LinearProgressIndicator(
                                    progress = { pageProgress / 100f },
                                    modifier = Modifier.fillMaxWidth().height(2.dp),
                                )
                            }
                        }

                        val bannerText = when {
                            message.isNotEmpty() -> message
                            platform == LoginPlatform.Bilibili && (verifying || completed) -> "检测到登录成功，正在验证并保存…"
                            platform == LoginPlatform.Netease && (verifying || completed) -> "检测到登录成功，正在验证并保存…"
                            authReady -> if (platform == LoginPlatform.Bandcamp && verifyMode) {
                                "已检测到验证状态，点击右上角「完成验证」即可保存并重试。"
                            } else {
                                "已检测到登录状态，点击右上角「完成登录」即可保存。"
                            }
                            platform == LoginPlatform.Bandcamp && verifyMode -> "请在页面中完成人机验证，页面正常打开后点击右上角「完成验证」并自动重试。"
                            else -> ""
                        }
                        SaltAnimatedAlertBanner(
                            visible = bannerText.isNotEmpty(),
                            message = bannerText,
                            isError = message.isNotEmpty(),
                            dismissible = message.isNotEmpty(),
                            onDismiss = {
                                if (message.isNotEmpty()) message = ""
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        )

                        AnimatedVisibility(
                            visible = googleNoticeVisible && !authReady,
                            enter = expandVertically(tween(180)) + fadeIn(tween(160)),
                            exit = shrinkVertically(tween(160)) + fadeOut(tween(120)),
                        ) {
                            val salt = saltColors()
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(salt.subCard)
                                    .border(1.dp, salt.subtleBorder, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = if (platform == LoginPlatform.YouTube) {
                                        "Google 禁止在应用内置浏览器中登录账号。请用系统浏览器登录 YouTube 后导出并导入 cookies.txt。"
                                    } else {
                                        "Google 禁止在应用内置浏览器中登录。建议直接用站内账号密码/扫码登录，或在系统浏览器登录后导入 cookies.txt。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    SaltOutlinedButton(
                                        onClick = {
                                            runCatching {
                                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(externalBrowserUrl(platform))))
                                            }
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    ) {
                                        Text("系统浏览器打开", style = MaterialTheme.typography.labelMedium)
                                    }
                                    if (supportsCookieImport) {
                                        SaltTonalButton(
                                            enabled = !verifying && !completed,
                                            onClick = { importCookiesLauncher.launch(arrayOf("text/plain", "application/octet-stream", "*/*")) },
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        ) {
                                            Text("导入 cookies.txt", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }

                        Box(modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                            AndroidView(
                                factory = { context ->
                                    FrameLayout(context).also { host ->
                                        popupHost = host
                                        val mainView = WebView(context).apply {
                                            web = this
                                            layoutParams = FrameLayout.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                            )
                                            ViewCompat.setOnApplyWindowInsetsListener(this) { _, _ ->
                                                WindowInsetsCompat.CONSUMED
                                            }
                                            val cm = CookieManager.getInstance()
                                            cm.setAcceptCookie(true)
                                            cm.setAcceptThirdPartyCookies(this, true)
                                            settings.javaScriptEnabled = true
                                            settings.domStorageEnabled = true
                                            settings.useWideViewPort = true
                                            settings.loadWithOverviewMode = true
                                            settings.textZoom = 100
                                            settings.setSupportZoom(true)
                                            settings.builtInZoomControls = true
                                            settings.displayZoomControls = false
                                            settings.javaScriptCanOpenWindowsAutomatically = true
                                            settings.setSupportMultipleWindows(true)
                                            settings.allowFileAccess = false
                                            settings.allowContentAccess = false
                                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                            if (platform == LoginPlatform.Netease) {
                                                // The mobile login page only renders correctly for a phone UA.
                                                settings.userAgentString = NeteaseClient.MOBILE_UA
                                            } else if (platform == LoginPlatform.Douyin || platform == LoginPlatform.Xiaohongshu || platform == LoginPlatform.TikTok) {
                                                // Douyin, Xiaohongshu, and TikTok hide web login or redirect to app download on mobile UA.
                                                settings.userAgentString = DESKTOP_UA
                                            } else if (platform != LoginPlatform.Bilibili) {
                                                settings.userAgentString = settings.userAgentString
                                                    .replace("; wv", "")
                                                    .replace(Regex("Version/\\d+\\.\\d+\\s+"), "")
                                            }
                                            fun checkSessionNow() {
                                                if (!isCurrent(this) || completed || verifying) return
                                                scope.launch {
                                                    val detected = detectCurrentSession(this@apply)
                                                    if (!isCurrent(this@apply) || completed || verifying) return@launch
                                                    authReady = detected
                                                    if (detected && (platform == LoginPlatform.Bilibili || platform == LoginPlatform.Netease)) {
                                                        completeLogin(autoTriggered = true)
                                                    }
                                                }
                                            }
                                            webChromeClient = object : WebChromeClient() {
                                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                    if (isCurrent(view)) pageProgress = newProgress
                                                }

                                                override fun onCreateWindow(
                                                    view: WebView?,
                                                    isDialog: Boolean,
                                                    isUserGesture: Boolean,
                                                    resultMsg: Message?,
                                                ): Boolean {
                                                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                                    val container = popupHost ?: return false
                                                    releasePopupWebView()
                                                    val child = WebView(context).apply {
                                                        layoutParams = FrameLayout.LayoutParams(
                                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                                        )
                                                        cm.setAcceptCookie(true)
                                                        cm.setAcceptThirdPartyCookies(this, true)
                                                        settings.javaScriptEnabled = true
                                                        settings.domStorageEnabled = true
                                                        settings.useWideViewPort = true
                                                        settings.loadWithOverviewMode = true
                                                        settings.javaScriptCanOpenWindowsAutomatically = true
                                                        settings.allowFileAccess = false
                                                        settings.allowContentAccess = false
                                                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                                        settings.userAgentString = view?.settings?.userAgentString ?: DESKTOP_UA
                                                        webChromeClient = object : WebChromeClient() {
                                                            override fun onCloseWindow(window: WebView?) {
                                                                releasePopupWebView()
                                                                hasPopup = false
                                                                checkSessionNow()
                                                            }
                                                        }
                                                        webViewClient = object : WebViewClient() {
                                                            override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                                                                val u = req.url.toString()
                                                                if (isGoogleAuthUrl(u)) googleNoticeVisible = true
                                                                return !isAllowedLoginUrl(u, platform)
                                                            }

                                                            override fun onPageFinished(v: WebView?, url: String?) {
                                                                if (isGoogleAuthUrl(url)) googleNoticeVisible = true
                                                                checkSessionNow()
                                                            }
                                                        }
                                                    }
                                                    popupWeb = child
                                                    container.addView(child)
                                                    hasPopup = true
                                                    transport.webView = child
                                                    resultMsg.sendToTarget()
                                                    return true
                                                }

                                                override fun onCloseWindow(window: WebView?) {
                                                    releasePopupWebView()
                                                    hasPopup = false
                                                    checkSessionNow()
                                                }
                                            }
                                            webViewClient = object : WebViewClient() {
                                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                                    if (!isCurrent(view)) return true
                                                    if (!request.isForMainFrame) return false
                                                    val targetUrl = request.url.toString()
                                                    if (isGoogleAuthUrl(targetUrl)) googleNoticeVisible = true
                                                    if (platform == LoginPlatform.Douyin && isDouyinAppDownloadUrl(targetUrl)) {
                                                        view.loadUrl(DOUYIN_LOGIN_URL)
                                                        return true
                                                    }
                                                    if (platform == LoginPlatform.Xiaohongshu && isXiaohongshuAppDownloadUrl(targetUrl)) {
                                                        view.loadUrl(XHS_LOGIN_URL)
                                                        return true
                                                    }
                                                    return !isAllowedLoginUrl(targetUrl, platform)
                                                }

                                                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                                    val active = isCurrent(view)
                                                    releaseWebView(view)
                                                    if (active) {
                                                        if (!completed) {
                                                            completed = true
                                                            setResult(RESULT_FIRST_USER, Intent().putExtra("message", "登录页面已停止运行，请重新登录。"))
                                                        }
                                                        finish()
                                                    }
                                                    return true
                                                }

                                                override fun onPageFinished(view: WebView?, url: String?) {
                                                    if (!isCurrent(view)) return
                                                    super.onPageFinished(view, url)
                                                    canGoBack = view?.canGoBack() == true
                                                    if (isGoogleAuthUrl(url)) googleNoticeVisible = true
                                                    if (platform == LoginPlatform.Douyin && url != null && isDouyinAppDownloadUrl(url)) {
                                                        view?.loadUrl(DOUYIN_LOGIN_URL)
                                                        return
                                                    }
                                                    if (platform == LoginPlatform.Xiaohongshu && url != null && isXiaohongshuAppDownloadUrl(url)) {
                                                        view?.loadUrl(XHS_LOGIN_URL)
                                                        return
                                                    }
                                                    if (view != null && (platform == LoginPlatform.Douyin || platform == LoginPlatform.Xiaohongshu)) {
                                                        injectDesktopViewport(view)
                                                    }
                                                    checkSessionNow()
                                                }

                                                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                                    if (!isCurrent(view)) return
                                                    super.doUpdateVisitedHistory(view, url, isReload)
                                                    canGoBack = view?.canGoBack() == true
                                                    if (isGoogleAuthUrl(url)) googleNoticeVisible = true
                                                    if (platform == LoginPlatform.Douyin && url != null && isDouyinAppDownloadUrl(url)) {
                                                        view?.loadUrl(DOUYIN_LOGIN_URL)
                                                        return
                                                    }
                                                    checkSessionNow()
                                                }
                                            }
                                            cm.removeAllCookies { if (isCurrent(this)) loadUrl(startUrl) }
                                        }
                                        host.addView(mainView)
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                                onReset = null,
                                onRelease = { host ->
                                    popupHost = null
                                    web?.let(::releaseWebView)
                                    host.removeAllViews()
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun injectDesktopViewport(view: WebView) {
        val script = """
            (() => {
              try {
                const targetWidth = 1180;
                const sw = Math.max(320, window.screen && window.screen.width ? window.screen.width : 390);
                const scale = Math.min(1, Math.max(0.25, +(sw / targetWidth).toFixed(3)));
                let meta = document.querySelector('meta[name="viewport"]');
                if (!meta && document.head) {
                  meta = document.createElement('meta');
                  meta.name = 'viewport';
                  document.head.appendChild(meta);
                }
                if (meta) {
                  meta.setAttribute('content', 'width=' + targetWidth + ', initial-scale=' + scale + ', minimum-scale=0.25, maximum-scale=3.0, user-scalable=yes');
                }
              } catch {}
            })();
        """.trimIndent()
        view.evaluateJavascript(script, null)
    }

    private suspend fun checkRedditWebViewLoginState(view: WebView): Boolean? = withTimeoutOrNull(1_200L) {
        if (!isCurrent(view)) return@withTimeoutOrNull null
        val script = """
            (() => {
              try {
                const path = (location && location.pathname || '').toLowerCase();
                if (path.startsWith('/login') || path.startsWith('/register')) return 'false';
                const app = document.querySelector('shreddit-app');
                if (app) {
                  if (app.hasAttribute('is-logged-in') || app.getAttribute('user-id')) return 'true';
                  if (app.getAttribute('is-logged-in') === 'false') return 'false';
                }
                if (document.querySelector('#expand-user-drawer-button, [data-testid="user-drawer-button"], faceplate-tracker[noun="user_drawer"], button[aria-label*="profile" i], span.user a[href*="/user/"]')) {
                  return 'true';
                }
                if (document.querySelector('a[href*="/login"], #login-button, [data-testid="login-button"]')) {
                  return 'false';
                }
              } catch {}
              return '';
            })()
        """.trimIndent()
        when (evaluateJsString(view, script)) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private suspend fun checkXiaohongshuWebViewLoginState(view: WebView): Boolean? = withTimeoutOrNull(1_000L) {
        if (!isCurrent(view)) return@withTimeoutOrNull null
        val script = """
            (() => {
              try {
                const st = window.__INITIAL_STATE__;
                const user = st && st.user;
                const rawInfo = user && (user.userInfo && (user.userInfo._rawValue || user.userInfo.value || user.userInfo));
                if (user && user.loggedIn === true) return 'true';
                if (rawInfo && rawInfo.guest === false && (rawInfo.userId || rawInfo.user_id || rawInfo.nickname)) return 'true';
                if (rawInfo && rawInfo.guest === true) return 'false';
                if (user && user.loggedIn === false) return 'false';
              } catch {}
              return '';
            })()
        """.trimIndent()
        val raw = evaluateJsString(view, script)
        when (raw) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private suspend fun extractWebViewUsername(view: WebView, platform: LoginPlatform): String? = withTimeoutOrNull(1_800L) {
        if (!isCurrent(view)) return@withTimeoutOrNull null
        val script = when (platform) {
            LoginPlatform.X -> """
                (() => {
                  try {
                    const st = window.__INITIAL_STATE__;
                    const twidMatch = (document.cookie || '').match(/(?:^|;\s*)twid=([^;]+)/);
                    let uid = st && st.session && st.session.user_id;
                    if (!uid && twidMatch) {
                      const dec = decodeURIComponent(twidMatch[1]);
                      const m = dec.match(/(\d{4,})/);
                      if (m) uid = m[1];
                    }
                    const users = st && st.entities && st.entities.users && st.entities.users.entities;
                    const u = (uid && users && users[uid]) || null;
                    if (u && u.screen_name) {
                      const sn = String(u.screen_name).replace(/^@/, '').trim();
                      if (sn) return '@' + sn;
                    }
                    const link = document.querySelector('a[data-testid="AppTabBar_Profile_Link"]');
                    const href = link && link.getAttribute('href');
                    if (href && /^\/[A-Za-z0-9_]{1,32}$/.test(href)) return '@' + href.slice(1);
                    const btn = document.querySelector('[data-testid="SideNav_AccountSwitcher_Button"]');
                    if (btn) {
                      const match = (btn.innerText || '').match(/@[A-Za-z0-9_]{1,32}/);
                      if (match) return match[0];
                    }
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.YouTube -> """
                (() => {
                  try {
                    const findObj = (node, key, depth) => {
                      if (!node || typeof node !== 'object' || depth > 12) return null;
                      if (Object.prototype.hasOwnProperty.call(node, key) && node[key] && typeof node[key] === 'object') return node[key];
                      const vals = Array.isArray(node) ? node : Object.values(node);
                      for (let i = 0; i < vals.length; i++) {
                        const found = findObj(vals[i], key, depth + 1);
                        if (found) return found;
                      }
                      return null;
                    };
                    const readText = (obj) => {
                      if (!obj) return '';
                      if (typeof obj === 'string') return obj.trim();
                      if (typeof obj.simpleText === 'string' && obj.simpleText.trim()) return obj.simpleText.trim();
                      if (typeof obj.content === 'string' && obj.content.trim()) return obj.content.trim();
                      if (Array.isArray(obj.runs)) return obj.runs.map(r => r && r.text || '').join('').trim();
                      return '';
                    };
                    const header = findObj(window.ytInitialData, 'activeAccountHeaderRenderer', 0)
                      || findObj(window.ytInitialData, 'googleAccountHeaderRenderer', 0)
                      || findObj(window.ytInitialData, 'accountItemRenderer', 0);
                    if (header) {
                      const name = readText(header.accountName) || readText(header.channelHandle) || readText(header.name) || readText(header.email);
                      if (name) return name;
                    }
                    const img = document.querySelector('#avatar-btn img, button#avatar-btn img, ytd-topbar-menu-button-renderer img#img, ytm-topbar-menu-button-renderer img');
                    const alt = img && img.getAttribute('alt');
                    if (alt && alt.trim().length > 0 && !/^(Avatar|Avatar image|头像|头像图片)/i.test(alt.trim())) return alt.trim();
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Douyin -> """
                (() => {
                  try {
                    const rdEl = document.getElementById('RENDER_DATA');
                    if (rdEl && rdEl.textContent) {
                      const data = JSON.parse(decodeURIComponent(rdEl.textContent));
                      for (const v of Object.values(data || {})) {
                        const info = v && (v.user && v.user.user || v.user && v.user.info || v.userInfo);
                        if (info && info.nickname && String(info.nickname).trim()) return String(info.nickname).trim();
                      }
                    }
                    const h1 = document.querySelector('[data-e2e="user-info"] h1, [data-e2e="user-detail"] h1, main h1, h1');
                    if (h1 && h1.textContent && h1.textContent.trim() && h1.textContent.trim().length <= 40) return h1.textContent.trim();
                    const tm = (document.title || '').match(/^(.+?)的(?:抖音|主页)\s*[-–—]\s*抖音$/);
                    if (tm && tm[1] && tm[1].trim()) return tm[1].trim();
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Xiaohongshu -> """
                (() => {
                  try {
                    const st = window.__INITIAL_STATE__;
                    const user = st && st.user;
                    const rawInfo = user && (user.userInfo && (user.userInfo._rawValue || user.userInfo.value || user.userInfo));
                    if (rawInfo && rawInfo.guest !== true) {
                      const name = (rawInfo.nickname || rawInfo.redId || rawInfo.red_id || '').trim();
                      if (name) return name;
                    }
                    const el = document.querySelector('.side-bar-component .user .channel, .user-name');
                    const text = el && el.textContent ? el.textContent.trim() : '';
                    if (text && text !== '我' && text !== '登录') return text;
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Instagram -> """
                (() => {
                  try {
                    const scripts = document.querySelectorAll('script[type="application/json"]');
                    for (const sc of scripts) {
                      const txt = sc.textContent || '';
                      if (txt.includes('PolarisViewer')) {
                        const m = txt.match(/"PolarisViewer"[\s\S]{0,1200}?"username"\s*:\s*"([A-Za-z0-9._]{1,30})"/);
                        if (m && m[1]) return '@' + m[1];
                      }
                    }
                    const navLinks = document.querySelectorAll('a[href^="/"]');
                    for (const a of navLinks) {
                      const href = a.getAttribute('href') || '';
                      const hm = href.match(/^\/([A-Za-z0-9._]{2,30})\/$/);
                      if (!hm) continue;
                      const seg = hm[1].toLowerCase();
                      if (['explore', 'reels', 'direct', 'accounts', 'stories', 'p', 'reel', 'notifications'].includes(seg)) continue;
                      const txt = (a.innerText || '').trim();
                      if (a.querySelector('img') || /^(Profile|主页|个人主页)$/i.test(txt)) return '@' + hm[1];
                    }
                    const imgs = document.querySelectorAll('img[alt]');
                    for (const img of imgs) {
                      const alt = (img.getAttribute('alt') || '').trim();
                      let m = alt.match(/^([A-Za-z0-9._]{1,30})'s profile picture$/i);
                      if (m) return '@' + m[1];
                      m = alt.match(/^([A-Za-z0-9._]{1,30})的头像$/);
                      if (m) return '@' + m[1];
                    }
                    const viewer = window._sharedData && window._sharedData.config && window._sharedData.config.viewer;
                    if (viewer && viewer.username) return '@' + viewer.username;
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Pixiv -> """
                (() => {
                  try {
                    if (window.pixiv && window.pixiv.user && window.pixiv.user.name) return String(window.pixiv.user.name);
                    const meta = document.querySelector('meta[name="global-data"]');
                    if (meta && meta.content) {
                      const g = JSON.parse(meta.content);
                      const ud = g && g.userData;
                      if (ud && (ud.name || ud.pixivId)) return String(ud.name || ud.pixivId);
                    }
                    const nextEl = document.getElementById('__NEXT_DATA__');
                    if (nextEl && nextEl.textContent) {
                      const nd = JSON.parse(nextEl.textContent);
                      const ga = nd && nd.props && nd.props.pageProps && nd.props.pageProps.gaUserData;
                      if (ga && ga.userName) return String(ga.userName);
                    }
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Osu -> """
                (() => {
                  try {
                    if (typeof currentUser !== 'undefined' && currentUser && currentUser.username) return String(currentUser.username);
                    if (window.currentUser && window.currentUser.username) return String(window.currentUser.username);
                    const el = document.getElementById('json-current-user') || document.getElementById('json-user');
                    if (el && el.textContent) {
                      const u = JSON.parse(el.textContent);
                      if (u && u.username) return String(u.username);
                    }
                    const dataEl = document.querySelector('[data-current-user], [data-initial-data]');
                    if (dataEl) {
                      const u = JSON.parse(dataEl.getAttribute('data-current-user') || dataEl.getAttribute('data-initial-data') || '{}');
                      const name = (u && (u.username || (u.current_user && u.current_user.username) || (u.user && u.user.username))) || '';
                      if (name) return String(name);
                    }
                    const av = document.querySelector('.js-current-user-avatar, .avatar--nav, .nav2__col--avatar a, .nav2__col--avatar img');
                    const avName = av && (av.getAttribute('title') || av.getAttribute('alt') || av.getAttribute('data-username'));
                    if (avName && avName.trim()) return avName.trim();
                    const tm = (document.title || '').match(/^(.+?)\s*[·•|\-]\s*(?:player info|玩家信息|玩家資訊|プレイヤー情報)\s*\|\s*osu!$/i);
                    if (tm && tm[1] && tm[1].trim()) return tm[1].trim();
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.NicoNico -> """
                (() => {
                  try {
                    const el = document.querySelector('[data-testid="header-user-name"], .common-header-user-name, .UserHeader-name');
                    if (el && el.textContent && el.textContent.trim()) return el.textContent.trim();
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Facebook -> """
                (() => {
                  try {
                    const scripts = document.querySelectorAll('script');
                    for (const sc of scripts) {
                      const txt = sc.textContent || '';
                      if (txt.includes('CurrentUserInitialData')) {
                        const uid = txt.match(/"CurrentUserInitialData"[\s\S]{0,600}?"USER_ID"\s*:\s*"(\d+)"/);
                        if (uid && uid[1] && uid[1] !== '0') {
                          const nm = txt.match(/"CurrentUserInitialData"[\s\S]{0,600}?"NAME"\s*:\s*"((?:\\.|[^"\\])+)"/)
                            || txt.match(/"CurrentUserInitialData"[\s\S]{0,600}?"SHORT_NAME"\s*:\s*"((?:\\.|[^"\\])+)"/);
                          if (nm && nm[1]) return JSON.parse('"' + nm[1] + '"');
                        }
                      }
                    }
                    const span = document.querySelector('a[href*="/me"] span, [aria-label="Your profile"] span, [aria-label="你的主页"] span');
                    if (span && span.textContent && span.textContent.trim()) return span.textContent.trim();
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.TikTok -> """
                (() => {
                  try {
                    const el = document.getElementById('__UNIVERSAL_DATA_FOR_REHYDRATION__');
                    if (el && el.textContent) {
                      const data = JSON.parse(el.textContent);
                      const ctx = data && data.__DEFAULT_SCOPE__ && data.__DEFAULT_SCOPE__['webapp.app-context'];
                      const u = ctx && ctx.user;
                      if (u && (u.uniqueId || u.nickName)) return u.uniqueId ? '@' + u.uniqueId : String(u.nickName);
                    }
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Twitch -> """
                (() => {
                  try {
                    const m = (document.cookie || '').match(/(?:^|;\s*)twilight-user=([^;]+)/);
                    if (m) {
                      const obj = JSON.parse(decodeURIComponent(m[1]));
                      if (obj && (obj.displayName || obj.login)) return String(obj.displayName || obj.login);
                    }
                    const lm = (document.cookie || '').match(/(?:^|;\s*)login=([^;]+)/);
                    if (lm && lm[1]) return decodeURIComponent(lm[1]);
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Reddit -> """
                (() => {
                  try {
                    const app = document.querySelector('shreddit-app');
                    const attrUser = app && (app.getAttribute('user-name') || app.getAttribute('username'));
                    if (attrUser && attrUser.trim()) return 'u/' + attrUser.trim().replace(/^u\//i, '');
                    const link = document.querySelector('a[href^="/user/"][data-testid], span.user a[href*="/user/"], faceplate-tracker[noun="profile"] a[href*="/user/"]');
                    const href = link && link.getAttribute('href');
                    if (href) {
                      const m = href.match(/\/user\/([A-Za-z0-9_-]{2,40})/);
                      if (m && m[1]) return 'u/' + m[1];
                    }
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            LoginPlatform.Bandcamp -> """
                (() => {
                  try {
                    const el = document.getElementById('menubar-vm') || document.querySelector('[data-blob]');
                    if (el && el.getAttribute('data-blob')) {
                      const blob = JSON.parse(el.getAttribute('data-blob'));
                      const fan = (blob && blob.identities && blob.identities.fan) || blob.fan_data || blob.current_fan;
                      if (fan && (fan.name || fan.username)) return String(fan.name || fan.username);
                    }
                  } catch {}
                  return '';
                })()
            """.trimIndent()
            else -> return@withTimeoutOrNull null
        }
        PlatformProfileProbe.cleanUsername(evaluateJsString(view, script))
    }

    private suspend fun extractBandcampTralbumJson(view: WebView): String? = withTimeoutOrNull(2_000L) {
        val raw = evaluateJsString(
            view,
            """
            (() => {
              try {
                const el = document.querySelector('[data-tralbum]');
                if (!el) return '';
                const val = el.getAttribute('data-tralbum') || '';
                return val.trim().startsWith('{') ? val : '';
              } catch { return ''; }
            })()
            """.trimIndent(),
        )
        raw?.trim()?.takeIf { it.startsWith("{") && it.endsWith("}") }
    }

    private suspend fun evaluateJsString(view: WebView, script: String): String? =
        suspendCancellableCoroutine { cont ->
            view.evaluateJavascript(script) { raw ->
                val parsed = runCatching {
                    if (raw.isNullOrBlank() || raw == "null") null
                    else org.json.JSONArray("[$raw]").optString(0)
                }.getOrNull()
                if (cont.isActive) cont.resume(parsed) { _, _, _ -> }
            }
        }

    override fun onDestroy() {
        web?.let(::releaseWebView)
        CookieManager.getInstance().removeAllCookies(null)
        super.onDestroy()
    }
}
