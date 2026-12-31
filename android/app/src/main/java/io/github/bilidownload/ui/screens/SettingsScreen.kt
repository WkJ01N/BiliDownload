package io.github.bilidownload.ui.screens

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.bilidownload.*
import io.github.bilidownload.R
import io.github.bilidownload.ui.components.*
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsScreen(
    listState: LazyListState,
    subPage: String,
    onSubPageChange: (String) -> Unit,
    account: AccountInfo,
    ytAccount: AccountInfo,
    xAccount: AccountInfo,
    neteaseAccount: AccountInfo = AccountInfo(SessionState.Guest),
    douyinAccount: AccountInfo = AccountInfo(SessionState.Guest),
    xhsAccount: AccountInfo = AccountInfo(SessionState.Guest),
    instagramAccount: AccountInfo = AccountInfo(SessionState.Guest),
    pixivAccount: AccountInfo = AccountInfo(SessionState.Guest),
    osuAccount: AccountInfo = AccountInfo(SessionState.Guest),
    niconicoAccount: AccountInfo = AccountInfo(SessionState.Guest),
    facebookAccount: AccountInfo = AccountInfo(SessionState.Guest),
    tiktokAccount: AccountInfo = AccountInfo(SessionState.Guest),
    twitchAccount: AccountInfo = AccountInfo(SessionState.Guest),
    redditAccount: AccountInfo = AccountInfo(SessionState.Guest),
    bandcampAccount: AccountInfo = AccountInfo(SessionState.Guest),
    componentState: ComponentState,
    legacyComponents: List<LegacyComponent>,
    theme: String,
    accent: String,
    listDensity: String,
    pageAnimStyle: String,
    pageAnimDurationMs: Int,
    pageAnimDamping: Float,
    pageAnimIntensity: Float,
    subPageAnimStyle: String,
    subPageAnimDurationMs: Int,
    subPageAnimDamping: Float,
    subPageAnimIntensity: Float,
    navFollowSpeed: Float,
    navBounciness: Float,
    navLiquidDeform: Float,
    navDockPressScale: Float,
    navRealtimeBlur: Boolean,
    visualPerformance: VisualPerformanceSettings = VisualPerformanceSettings.DEFAULT,
    expandRelated: Boolean,
    detectClipboard: Boolean,
    autoJumpQueueOnDownload: Boolean,
    autoJumpCompletedOnFinish: Boolean,
    quickFabEnabled: Boolean,
    quickFabPosition: String,
    quickScrubberStyle: QuickScrubberStyle,
    quickScrubberKeepOpen: Boolean,
    preciseSliderStep: Boolean = false,
    hapticFeedbackLevel: HapticFeedbackLevel = HapticFeedbackLevel.DEFAULT,
    xGrouped: Boolean,
    autoCollectionDirectory: Boolean,
    saveNeteaseLyrics: Boolean,
    embedNeteaseLyrics: Boolean,
    downloadVideoSubtitles: Boolean,
    biliDanmakuFormat: BiliDanmakuFormat,
    danmakuStyle: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
    downloadPerformance: DownloadPerformanceSettings,
    networkSettings: NetworkSettings,
    directory: String?,
    namingDraft: String,
    onLogin: () -> Unit,
    onLogout: () -> Unit,
    onRefreshBiliAccount: () -> Unit = {},
    onLoginYoutube: () -> Unit,
    onImportYoutubeCookies: () -> Unit,
    onClearYoutubeSession: () -> Unit,
    onLoginX: () -> Unit,
    onImportXCookies: () -> Unit,
    onClearXSession: () -> Unit,
    onLoginNetease: () -> Unit = {},
    onImportNeteaseCookies: () -> Unit = {},
    onClearNeteaseSession: () -> Unit = {},
    onLoginExternal: (BridgePlatform) -> Unit = {},
    onImportExternalCookies: (BridgePlatform) -> Unit = {},
    onClearExternalSession: (BridgePlatform) -> Unit = {},
    onOpenComponentDialog: () -> Unit,
    onUninstallLegacy: (LegacyComponent) -> Unit,
    onThemeChange: (String) -> Unit,
    onAccentChange: (String) -> Unit,
    onListDensityChange: (String) -> Unit,
    onPageAnimStyleChange: (String) -> Unit,
    onPageAnimDurationChange: (Int) -> Unit,
    onPageAnimDampingChange: (Float) -> Unit,
    onPageAnimIntensityChange: (Float) -> Unit,
    onResetPageAnim: () -> Unit,
    onSubPageAnimStyle: (String) -> Unit,
    onSubPageAnimDurationMs: (Int) -> Unit,
    onSubPageAnimDamping: (Float) -> Unit,
    onSubPageAnimIntensity: (Float) -> Unit,
    onResetSubPageAnim: () -> Unit,
    onNavFollowSpeedChange: (Float) -> Unit,
    onNavBouncinessChange: (Float) -> Unit,
    onNavLiquidDeformChange: (Float) -> Unit,
    onNavDockPressScaleChange: (Float) -> Unit,
    onNavRealtimeBlur: (Boolean) -> Unit,
    onVisualPerformanceChange: (VisualPerformanceSettings) -> Unit = {},
    onResetNavAnim: () -> Unit,
    onExpandChange: (Boolean) -> Unit,
    onDetectChange: (Boolean) -> Unit,
    onAutoJumpQueueOnDownloadChange: (Boolean) -> Unit,
    onAutoJumpCompletedOnFinishChange: (Boolean) -> Unit,
    onQuickFabEnabledChange: (Boolean) -> Unit,
    onQuickFabPositionChange: (String) -> Unit,
    onQuickScrubberStyleChange: (QuickScrubberStyle) -> Unit,
    onQuickScrubberKeepOpenChange: (Boolean) -> Unit,
    onPreciseSliderStepChange: (Boolean) -> Unit = {},
    onHapticFeedbackLevelChange: (HapticFeedbackLevel) -> Unit = {},
    onXGroupedChange: (Boolean) -> Unit,
    onAutoCollectionDirectoryChange: (Boolean) -> Unit,
    onSaveNeteaseLyricsChange: (Boolean) -> Unit,
    onEmbedNeteaseLyricsChange: (Boolean) -> Unit,
    onDownloadVideoSubtitlesChange: (Boolean) -> Unit,
    onBiliDanmakuFormatChange: (BiliDanmakuFormat) -> Unit,
    onDanmakuStyleChange: (DanmakuStyleSettings) -> Unit = {},
    onConcurrentDownloadsChange: (Int) -> Unit,
    onDownloadThreadsChange: (Int) -> Unit,
    onTaskSpeedLimitChange: (Int) -> Unit,
    onSaveNetworkSettings: (NetworkSettings) -> Unit,
    transferringFiles: Boolean,
    onExportBackup: (schemaVersion: Int) -> Unit,
    onImportBackup: () -> Unit,
    onPickDirectory: () -> Unit,
    onResetDirectory: () -> Unit,
    onNamingDraftChange: (String) -> Unit,
    onSaveNaming: () -> Unit,
    onResetNaming: () -> Unit,
    onOpenGithub: () -> Unit,
    onResetAppearancePage: () -> Unit = {},
    onResetNetworkPage: () -> Unit = {},
    onResetDownloadPage: () -> Unit = {},
    onCopyLogs: (String, Boolean) -> Unit = { _, _ -> },
    appUpdateState: AppUpdateCheckState = AppUpdateCheckState.Idle,
    onCheckAppUpdate: () -> Unit = {},
    recycleBinCount: Int = 0,
    recycleBinAutoDeleteDays: Int = RecycleBinPolicy.DISABLED_DAYS,
    recycleBinContent: @Composable () -> Unit = {},
) {
    var showNamingVariables by rememberSaveable { mutableStateOf(false) }
    var namingPreviewSample by rememberSaveable { mutableStateOf("video") }
    var showPageAnimParams by rememberSaveable { mutableStateOf(false) }
    var showNavAnimParams by rememberSaveable { mutableStateOf(false) }
    var showDanmakuStylePanel by rememberSaveable { mutableStateOf(false) }
    var showCustomAccentDialog by rememberSaveable { mutableStateOf(false) }
    var showDiagnosticsLogDialog by remember { mutableStateOf(false) }
    var pendingResetPage by remember { mutableStateOf<String?>(null) }
    var biliMenuOpen by remember { mutableStateOf(false) }
    var ytMenuOpen by remember { mutableStateOf(false) }
    var xMenuOpen by remember { mutableStateOf(false) }
    var neteaseMenuOpen by remember { mutableStateOf(false) }
    var douyinMenuOpen by remember { mutableStateOf(false) }
    var xhsMenuOpen by remember { mutableStateOf(false) }
    var instagramMenuOpen by remember { mutableStateOf(false) }
    var pixivMenuOpen by remember { mutableStateOf(false) }
    var osuMenuOpen by remember { mutableStateOf(false) }
    var niconicoMenuOpen by remember { mutableStateOf(false) }
    var facebookMenuOpen by remember { mutableStateOf(false) }
    var tiktokMenuOpen by remember { mutableStateOf(false) }
    var twitchMenuOpen by remember { mutableStateOf(false) }
    var redditMenuOpen by remember { mutableStateOf(false) }
    var bandcampMenuOpen by remember { mutableStateOf(false) }
    var pendingLoginNotice by remember { mutableStateOf<BridgePlatform?>(null) }
    val namingError = remember(namingDraft) { runCatching { FileNaming.validate(namingDraft) }.exceptionOrNull()?.message }
    val previewName = remember(namingDraft, namingPreviewSample) {
        if (namingError == null) {
            val music = namingPreviewSample == "music"
            val sample = if (music) {
                MediaItem("ne:123", "示例歌曲", "示例歌手", "video", 0, "", 0, 0, 2,
                    partCount = 3, playlistId = "ne:album:1", collectionTitle = "示例专辑",
                    netease = NeteaseSong(123, "示例歌手", "示例专辑"))
            } else {
                MediaItem("video:123", "示例视频", "第二部分", "video", 1, "BV1xx411c7mD", 123, 0, 2,
                    partCount = 3, collectionTitle = "示例合集")
            }
            "预览：" + FileNaming.render(sample, namingDraft, extension = if (music) ".flac" else ".mp4",
                quality = if (music) NeteaseQuality.lossless.code else 80)
        } else {
            namingError
        }
    }

    if (showCustomAccentDialog) {
        CustomAccentColorDialog(
            currentAccent = accent,
            onDismiss = { showCustomAccentDialog = false },
            onApply = { newKey ->
                showCustomAccentDialog = false
                onAccentChange(newKey)
            },
        )
    }

    if (showDiagnosticsLogDialog) {
        var desensitized by remember { mutableStateOf(false) }
        var logSnapshot by remember { mutableStateOf(AppDiagnosticsLog.exportText(desensitized = false)) }
        var logCount by remember { mutableIntStateOf(AppDiagnosticsLog.count()) }
        SaltDialog(
            onDismissRequest = { showDiagnosticsLogDialog = false },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("运行日志")
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AnimatedVisibility(
                            visible = desensitized,
                            enter = fadeIn(tween(170)) + scaleIn(tween(170), initialScale = 0.88f),
                            exit = fadeOut(tween(130)) + scaleOut(tween(130), targetScale = 0.88f),
                        ) {
                            SaltStatusBadge("已脱敏", BadgeTone.Success)
                        }
                        SaltStatusBadge("$logCount 条", BadgeTone.Neutral)
                    }
                }
            },
            text = {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = saltColors().subCard,
                    border = BorderStroke(1.dp, saltColors().subtleBorder),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 360.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                    ) {
                        AnimatedContent(
                            targetState = logSnapshot,
                            transitionSpec = {
                                fadeIn(tween(170)) togetherWith fadeOut(tween(120))
                            },
                            label = "diagnosticsLogSnapshot",
                        ) { shown ->
                            Text(
                                text = shown,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                SaltTextButton(
                    onClick = {
                        onCopyLogs(logSnapshot, desensitized)
                        dismissWithAnimation { showDiagnosticsLogDialog = false }
                    },
                    compact = true,
                ) { Text("一键复制") }
            },
            dismissButton = {
                SaltTextButton(
                    onClick = {
                        AppDiagnosticsLog.clear()
                        logSnapshot = AppDiagnosticsLog.exportText(desensitized = desensitized)
                        logCount = AppDiagnosticsLog.count()
                    },
                    compact = true,
                ) { Text("清空") }
                SaltTextButton(
                    onClick = {
                        desensitized = !desensitized
                        logSnapshot = AppDiagnosticsLog.exportText(desensitized = desensitized)
                    },
                    compact = true,
                ) { SaltAnimatedButtonText(if (desensitized) "还原" else "脱敏") }
                SaltTextButton(
                    onClick = { dismissWithAnimation { showDiagnosticsLogDialog = false } },
                    compact = true,
                ) { Text("关闭") }
            },
        )
    }

    pendingResetPage?.let { targetPage ->
        val (pageTitle, pageDesc) = when (targetPage) {
            "Appearance" -> "外观与交互" to "将恢复主题、强调色、列表密度、页面/导航栏动效、快捷悬浮按钮与震动反馈为默认设置。"
            "Network" -> "网络与代理" to "将恢复代理模式、超时、重试次数与 IPv4 偏好为默认设置。"
            else -> "下载与存储" to "将恢复并发任务数、线程数、限速、保存位置、文件命名模板、弹幕与字幕选项为默认设置。"
        }
        SaltDialog(
            onDismissRequest = { pendingResetPage = null },
            title = { Text("恢复「$pageTitle」默认设置？") },
            text = {
                Text(
                    text = pageDesc,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                SaltTextButton(onClick = {
                    val resetTarget = targetPage
                    dismissWithAnimation {
                        pendingResetPage = null
                        when (resetTarget) {
                            "Appearance" -> onResetAppearancePage()
                            "Network" -> onResetNetworkPage()
                            "Download" -> onResetDownloadPage()
                        }
                    }
                }) {
                    Text("恢复默认", color = saltColors().error)
                }
            },
            dismissButton = {
                SaltTextButton(onClick = { dismissWithAnimation { pendingResetPage = null } }) { Text("取消") }
            },
        )
    }

    pendingLoginNotice?.let { noticePlatform ->
        SaltDialog(
            onDismissRequest = { pendingLoginNotice = null },
            title = {
                Text(
                    if (noticePlatform == BridgePlatform.Instagram) "Instagram 登录提示" else "抖音登录提示",
                )
            },
            text = {
                val body = if (noticePlatform == BridgePlatform.Instagram) {
                    buildAnnotatedString {
                        append("若无Instagram账户，请使用")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("干净") }
                        append("的支持地区的网络环境，并在官方")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("应用内") }
                        append("进行注册，否则账号可能会被风控")
                    }
                } else {
                    buildAnnotatedString {
                        append("登录后若遇到扫描二维码验证，")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("请将二维码发送至其他设备") }
                        append("，然后使用已登录抖音的设备进行扫描")
                    }
                }
                Text(text = body, style = MaterialTheme.typography.bodyMedium)
            },
            confirmButton = {
                SaltButton(
                    onClick = {
                        val target = noticePlatform
                        dismissWithAnimation {
                            pendingLoginNotice = null
                            onLoginExternal(target)
                        }
                    },
                ) { Text("继续登录") }
            },
            dismissButton = {
                SaltTextButton(
                    onClick = { dismissWithAnimation { pendingLoginNotice = null } },
                ) { Text("取消") }
            },
        )
    }

    BackHandler(enabled = subPage != "Overview") {
        onSubPageChange(if (subPage == "Performance") "Appearance" else "Overview")
    }

    SaltTapOutsideToClearFocus(Modifier.fillMaxSize()) {
    AnimatedContent(
        targetState = subPage,
        transitionSpec = {
            fun pageDepth(p: String): Int = when (p) {
                "Overview" -> 0
                "Performance" -> 2
                else -> 1
            }
            val forward = pageDepth(targetState) >= pageDepth(initialState)
            val enterMs = if (forward) subPageAnimDurationMs else SubPageAnimationSettings.backDurationMs(subPageAnimDurationMs)
            val exitMs = if (forward) (enterMs * 0.80f).roundToInt() else enterMs
            val dampingRange = SubPageAnimationSettings.DAMPING_RANGE
            val softness = (subPageAnimDamping - dampingRange.start) / (dampingRange.endInclusive - dampingRange.start)
            val enterEasing = CubicBezierEasing(
                a = 0.32f + 0.08f * softness,
                b = 0f,
                c = 0.24f - 0.04f * softness,
                d = 1f + 0.10f * (1f - softness),
            )
            val exitEasing = CubicBezierEasing(
                a = 0.32f + 0.08f * softness,
                b = 0f,
                c = 0.24f - 0.04f * softness,
                d = 1f,
            )
            val (enterMotion, exitMotion) = when (subPageAnimStyle) {
                SubPageAnimationSettings.SCALE_FADE -> {
                    scaleIn(tween(enterMs, easing = enterEasing), initialScale = 1f - 0.055f * subPageAnimIntensity) to
                        scaleOut(tween(exitMs, easing = exitEasing), targetScale = 1f - 0.030f * subPageAnimIntensity)
                }
                SubPageAnimationSettings.FADE -> {
                    val breathScale = 1f - 0.018f * subPageAnimIntensity
                    scaleIn(tween(enterMs, easing = enterEasing), initialScale = breathScale) to
                        scaleOut(tween(exitMs, easing = exitEasing), targetScale = breathScale)
                }
                else -> {
                    val enterOffset = if (forward) 0.24f else -0.10f
                    val exitOffset = if (forward) -0.10f else 0.24f
                    slideInHorizontally(tween(enterMs, easing = enterEasing)) { width ->
                        (width * enterOffset * subPageAnimIntensity).roundToInt()
                    } to slideOutHorizontally(tween(exitMs, easing = exitEasing)) { width ->
                        (width * exitOffset * subPageAnimIntensity).roundToInt()
                    }
                }
            }
            (enterMotion + fadeIn(tween(enterMs, easing = FastOutSlowInEasing))) togetherWith
                (exitMotion + fadeOut(tween(exitMs, easing = FastOutSlowInEasing)))
        },
        label = "settingsSubPage",
    ) { page ->
        val pagePadding = saltPagePadding(hasFloatingBar = page == "Overview")
        when (page) {
            "RecycleBin" -> recycleBinContent()
            "Accounts" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "accounts_header", contentType = "sub_header") { SettingsSubHeader("账号与平台会话", onBack = { onSubPageChange("Overview") }) }
                item(key = "accounts_card", contentType = "card") {
                    SaltSectionTitle("平台账号")
                    val salt = saltColors()
                    val biliBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("Bilibili", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val ytBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("YouTube", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val xBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("X", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val neteaseBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("网易云", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val douyinBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("抖音", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val xhsBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("小红书", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val instagramBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("Instagram", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val pixivBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("Pixiv", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val osuBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("osu!", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val niconicoBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("NicoNico", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val facebookBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("Facebook", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val tiktokBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("TikTok", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val twitchBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("Twitch", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val redditBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("Reddit", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    val bandcampBrand = remember(salt.isDark, salt.accentSoftBg, salt.accentSoftFg) {
                        PlatformBrandPalette.resolve("Bandcamp", salt.isDark, salt.accentSoftBg, salt.accentSoftFg)
                    }
                    SaltCard {
                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_bilibili,
                            iconTint = biliBrand.foreground,
                            iconContainerColor = biliBrand.background,
                            iconBorderColor = biliBrand.borderColor,
                            title = "Bilibili",
                            subtitle = when {
                                account.loggedIn -> account.username?.takeIf { it.isNotBlank() } ?: "已登录"
                                account.state == SessionState.Expired -> "登录已过期"
                                else -> "登录后可下载高画质与大会员视频"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = onLogin,
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        AnimatedContent(
                                            targetState = if (account.loggedIn) "重新登录" else "登录",
                                            transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(100))) },
                                            label = "biliAuthLabel",
                                        ) { text -> Text(text) }
                                    }
                                    Box {
                                        SaltIconButton(
                                            onClick = { biliMenuOpen = true },
                                            modifier = Modifier.size(34.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_more_vert),
                                                contentDescription = "更多选项",
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                        SaltDropdownMenu(
                                            expanded = biliMenuOpen,
                                            onDismissRequest = { biliMenuOpen = false },
                                            alignEnd = true,
                                        ) {
                                            SaltDropdownMenuItem(
                                                text = "刷新登录状态",
                                                onClick = { biliMenuOpen = false; onRefreshBiliAccount() },
                                            )
                                            if (account.loggedIn) {
                                                SaltDropdownMenuItem(
                                                    text = "退出登录（移除会话）",
                                                    destructive = true,
                                                    onClick = { biliMenuOpen = false; onLogout() },
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_youtube,
                            iconTint = ytBrand.foreground,
                            iconContainerColor = ytBrand.background,
                            iconBorderColor = ytBrand.borderColor,
                            title = "YouTube",
                            subtitle = if (ytAccount.loggedIn) {
                                PlatformProfileProbe.cleanUsername(ytAccount.username) ?: "已登录"
                            } else {
                                "点击登录以访问会员或受限视频"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = onLoginYoutube,
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        AnimatedContent(
                                            targetState = if (ytAccount.loggedIn) "重新登录" else "登录",
                                            transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(100))) },
                                            label = "ytAuthLabel",
                                        ) { text -> Text(text) }
                                    }
                                    Box {
                                        SaltIconButton(
                                            onClick = { ytMenuOpen = true },
                                            modifier = Modifier.size(34.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_more_vert),
                                                contentDescription = "更多选项",
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                        SaltDropdownMenu(
                                            expanded = ytMenuOpen,
                                            onDismissRequest = { ytMenuOpen = false },
                                            alignEnd = true,
                                        ) {
                                            SaltDropdownMenuItem(
                                                text = "导入 cookies.txt",
                                                onClick = { ytMenuOpen = false; onImportYoutubeCookies() },
                                            )
                                            if (ytAccount.loggedIn) {
                                                SaltDropdownMenuItem(
                                                    text = "退出登录（移除会话）",
                                                    destructive = true,
                                                    onClick = { ytMenuOpen = false; onClearYoutubeSession() },
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_x,
                            iconTint = xBrand.foreground,
                            iconContainerColor = xBrand.background,
                            iconBorderColor = xBrand.borderColor,
                            title = "X（Twitter）",
                            subtitle = if (xAccount.loggedIn) {
                                PlatformProfileProbe.normalizeXUsername(xAccount.username) ?: "已登录"
                            } else {
                                "点击登录以解析受限或需验证帖子"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = onLoginX,
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        AnimatedContent(
                                            targetState = if (xAccount.loggedIn) "重新登录" else "登录",
                                            transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(100))) },
                                            label = "xAuthLabel",
                                        ) { text -> Text(text) }
                                    }
                                    Box {
                                        SaltIconButton(
                                            onClick = { xMenuOpen = true },
                                            modifier = Modifier.size(34.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_more_vert),
                                                contentDescription = "更多选项",
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                        SaltDropdownMenu(
                                            expanded = xMenuOpen,
                                            onDismissRequest = { xMenuOpen = false },
                                            alignEnd = true,
                                        ) {
                                            SaltDropdownMenuItem(
                                                text = "导入 cookies.txt",
                                                onClick = { xMenuOpen = false; onImportXCookies() },
                                            )
                                            if (xAccount.loggedIn) {
                                                SaltDropdownMenuItem(
                                                    text = "退出登录（移除会话）",
                                                    destructive = true,
                                                    onClick = { xMenuOpen = false; onClearXSession() },
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_netease,
                            iconTint = neteaseBrand.foreground,
                            iconContainerColor = neteaseBrand.background,
                            iconBorderColor = neteaseBrand.borderColor,
                            title = "网易云音乐",
                            subtitle = if (neteaseAccount.loggedIn) {
                                neteaseAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "点击登录以下载会员、无损或 Hi-Res 音质"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = onLoginNetease,
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        AnimatedContent(
                                            targetState = if (neteaseAccount.loggedIn) "重新登录" else "登录",
                                            transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(100))) },
                                            label = "neteaseAuthLabel",
                                        ) { text -> Text(text) }
                                    }
                                    Box {
                                        SaltIconButton(
                                            onClick = { neteaseMenuOpen = true },
                                            modifier = Modifier.size(34.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_more_vert),
                                                contentDescription = "更多选项",
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                        SaltDropdownMenu(
                                            expanded = neteaseMenuOpen,
                                            onDismissRequest = { neteaseMenuOpen = false },
                                            alignEnd = true,
                                        ) {
                                            SaltDropdownMenuItem(
                                                text = "导入 cookies.txt",
                                                onClick = { neteaseMenuOpen = false; onImportNeteaseCookies() },
                                            )
                                            if (neteaseAccount.loggedIn) {
                                                SaltDropdownMenuItem(
                                                    text = "退出登录（移除会话）",
                                                    destructive = true,
                                                    onClick = { neteaseMenuOpen = false; onClearNeteaseSession() },
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_douyin,
                            iconTint = douyinBrand.foreground,
                            iconContainerColor = douyinBrand.background,
                            iconBorderColor = douyinBrand.borderColor,
                            title = "抖音",
                            subtitle = if (douyinAccount.loggedIn) {
                                douyinAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可避免风控拦截并获取高画质"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { pendingLoginNotice = BridgePlatform.Douyin },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (douyinAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { douyinMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = douyinMenuOpen, onDismissRequest = { douyinMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { douyinMenuOpen = false; onImportExternalCookies(BridgePlatform.Douyin) })
                                            if (douyinAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { douyinMenuOpen = false; onClearExternalSession(BridgePlatform.Douyin) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_xiaohongshu,
                            iconTint = xhsBrand.foreground,
                            iconContainerColor = xhsBrand.background,
                            iconBorderColor = xhsBrand.borderColor,
                            title = "小红书",
                            subtitle = if (xhsAccount.loggedIn) {
                                xhsAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可解析无令牌或需登录笔记"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.Xiaohongshu) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (xhsAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { xhsMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = xhsMenuOpen, onDismissRequest = { xhsMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { xhsMenuOpen = false; onImportExternalCookies(BridgePlatform.Xiaohongshu) })
                                            if (xhsAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { xhsMenuOpen = false; onClearExternalSession(BridgePlatform.Xiaohongshu) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_instagram,
                            iconTint = instagramBrand.foreground,
                            iconContainerColor = instagramBrand.background,
                            iconBorderColor = instagramBrand.borderColor,
                            title = "Instagram",
                            subtitle = if (instagramAccount.loggedIn) {
                                instagramAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可绕过登录墙解析 Reels 与视频"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { pendingLoginNotice = BridgePlatform.Instagram },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (instagramAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { instagramMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = instagramMenuOpen, onDismissRequest = { instagramMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { instagramMenuOpen = false; onImportExternalCookies(BridgePlatform.Instagram) })
                                            if (instagramAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { instagramMenuOpen = false; onClearExternalSession(BridgePlatform.Instagram) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_pixiv,
                            iconTint = pixivBrand.foreground,
                            iconContainerColor = pixivBrand.background,
                            iconBorderColor = pixivBrand.borderColor,
                            title = "Pixiv",
                            subtitle = if (pixivAccount.loggedIn) {
                                pixivAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可下载 R-18 与受限原图/动图"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.Pixiv) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (pixivAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { pixivMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = pixivMenuOpen, onDismissRequest = { pixivMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { pixivMenuOpen = false; onImportExternalCookies(BridgePlatform.Pixiv) })
                                            if (pixivAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { pixivMenuOpen = false; onClearExternalSession(BridgePlatform.Pixiv) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_osu,
                            iconTint = osuBrand.foreground,
                            iconContainerColor = osuBrand.background,
                            iconBorderColor = osuBrand.borderColor,
                            title = "osu!",
                            subtitle = if (osuAccount.loggedIn) {
                                osuAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可直接从官方服务器下载谱面"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.Osu) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (osuAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { osuMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = osuMenuOpen, onDismissRequest = { osuMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { osuMenuOpen = false; onImportExternalCookies(BridgePlatform.Osu) })
                                            if (osuAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { osuMenuOpen = false; onClearExternalSession(BridgePlatform.Osu) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_niconico,
                            iconTint = niconicoBrand.foreground,
                            iconContainerColor = niconicoBrand.background,
                            iconBorderColor = niconicoBrand.borderColor,
                            title = "NicoNico",
                            subtitle = if (niconicoAccount.loggedIn) {
                                niconicoAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可获取更高画质与会员限定视频"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.NicoNico) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (niconicoAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { niconicoMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = niconicoMenuOpen, onDismissRequest = { niconicoMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { niconicoMenuOpen = false; onImportExternalCookies(BridgePlatform.NicoNico) })
                                            if (niconicoAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { niconicoMenuOpen = false; onClearExternalSession(BridgePlatform.NicoNico) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_facebook,
                            iconTint = facebookBrand.foreground,
                            iconContainerColor = facebookBrand.background,
                            iconBorderColor = facebookBrand.borderColor,
                            title = "Facebook",
                            subtitle = if (facebookAccount.loggedIn) {
                                PlatformProfileProbe.cleanUsername(facebookAccount.username) ?: "已登录"
                            } else {
                                "登录后可解析需登录或受限公开视频"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.Facebook) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (facebookAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { facebookMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = facebookMenuOpen, onDismissRequest = { facebookMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { facebookMenuOpen = false; onImportExternalCookies(BridgePlatform.Facebook) })
                                            if (facebookAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { facebookMenuOpen = false; onClearExternalSession(BridgePlatform.Facebook) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_tiktok,
                            iconTint = tiktokBrand.foreground,
                            iconContainerColor = tiktokBrand.background,
                            iconBorderColor = tiktokBrand.borderColor,
                            title = "TikTok",
                            subtitle = if (tiktokAccount.loggedIn) {
                                tiktokAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可绕过风控并解析受限视频"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.TikTok) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (tiktokAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { tiktokMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = tiktokMenuOpen, onDismissRequest = { tiktokMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { tiktokMenuOpen = false; onImportExternalCookies(BridgePlatform.TikTok) })
                                            if (tiktokAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { tiktokMenuOpen = false; onClearExternalSession(BridgePlatform.TikTok) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_twitch,
                            iconTint = twitchBrand.foreground,
                            iconContainerColor = twitchBrand.background,
                            iconBorderColor = twitchBrand.borderColor,
                            title = "Twitch",
                            subtitle = if (twitchAccount.loggedIn) {
                                twitchAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可减少广告并访问订阅者回放"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.Twitch) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (twitchAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { twitchMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = twitchMenuOpen, onDismissRequest = { twitchMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { twitchMenuOpen = false; onImportExternalCookies(BridgePlatform.Twitch) })
                                            if (twitchAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { twitchMenuOpen = false; onClearExternalSession(BridgePlatform.Twitch) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_reddit,
                            iconTint = redditBrand.foreground,
                            iconContainerColor = redditBrand.background,
                            iconBorderColor = redditBrand.borderColor,
                            title = "Reddit",
                            subtitle = if (redditAccount.loggedIn) {
                                redditAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可解析需登录、NSFW 或受限帖子视频"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.Reddit) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (redditAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { redditMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = redditMenuOpen, onDismissRequest = { redditMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { redditMenuOpen = false; onImportExternalCookies(BridgePlatform.Reddit) })
                                            if (redditAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { redditMenuOpen = false; onClearExternalSession(BridgePlatform.Reddit) })
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_brand_bandcamp,
                            iconTint = bandcampBrand.foreground,
                            iconContainerColor = bandcampBrand.background,
                            iconBorderColor = bandcampBrand.borderColor,
                            title = "Bandcamp",
                            subtitle = if (bandcampAccount.loggedIn) {
                                bandcampAccount.username?.takeIf { it.isNotBlank() } ?: "已登录"
                            } else {
                                "登录后可访问已购专辑与受限音频"
                            },
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltTonalButton(
                                        onClick = { onLoginExternal(BridgePlatform.Bandcamp) },
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        SaltAnimatedButtonText(if (bandcampAccount.loggedIn) "重新登录" else "登录")
                                    }
                                    Box {
                                        SaltIconButton(onClick = { bandcampMenuOpen = true }, modifier = Modifier.size(34.dp)) {
                                            Icon(painter = painterResource(R.drawable.ic_more_vert), contentDescription = "更多选项", modifier = Modifier.size(18.dp))
                                        }
                                        SaltDropdownMenu(expanded = bandcampMenuOpen, onDismissRequest = { bandcampMenuOpen = false }, alignEnd = true) {
                                            SaltDropdownMenuItem(text = "导入 cookies.txt", onClick = { bandcampMenuOpen = false; onImportExternalCookies(BridgePlatform.Bandcamp) })
                                            if (bandcampAccount.loggedIn) {
                                                SaltDropdownMenuItem(text = "退出登录（移除会话）", destructive = true, onClick = { bandcampMenuOpen = false; onClearExternalSession(BridgePlatform.Bandcamp) })
                                            }
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }

            "Appearance" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "appearance_header", contentType = "sub_header") {
                    SettingsSubHeader(
                        title = "外观与交互",
                        onBack = { onSubPageChange("Overview") },
                        trailing = {
                            SaltIconButton(
                                onClick = { pendingResetPage = "Appearance" },
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_refresh),
                                    contentDescription = "恢复外观与交互默认设置",
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        },
                    )
                }
                item(key = "appearance_theme", contentType = "card") {
                    SaltSectionTitle("主题与显示")
                    SaltCard {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                AnimatedThemeModeIcon(isDark = saltColors().isDark)
                                Text("深浅模式", style = MaterialTheme.typography.titleMedium)
                            }

                            SaltSegmentedControl(
                                options = listOf("Default" to "跟随系统", "Light" to "浅色", "Dark" to "深色"),
                                selectedValue = theme,
                                onSelect = onThemeChange,
                            )
                        }

                        SaltInsetDivider()

                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                SaltLeadingIconBox(
                                    iconRes = R.drawable.ic_palette,
                                    tint = saltColors().accentSoftFg,
                                    containerColor = saltColors().accentSoftBg,
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("主题强调色", style = MaterialTheme.typography.titleMedium)
                                    AnimatedContent(
                                        targetState = AccentPreset.displayLabel(accent),
                                        transitionSpec = {
                                            fadeIn(tween(170, easing = FastOutSlowInEasing)) togetherWith
                                                fadeOut(tween(110, easing = FastOutSlowInEasing))
                                        },
                                        label = "accentSubtitleLabel",
                                    ) { shown ->
                                        Text(
                                            text = shown,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                listOf(AccentPreset.Pink, AccentPreset.Blue, AccentPreset.Jade, AccentPreset.Amber).forEach { preset ->
                                    val selected = accent == preset.key
                                    val swatchHaptics = LocalAppHaptics.current
                                    val swatchInteraction = remember { MutableInteractionSource() }
                                    val swatchPressed by swatchInteraction.collectIsPressedAsState()
                                    val swatchScale by animateFloatAsState(
                                        targetValue = when {
                                            swatchPressed -> 0.90f
                                            selected -> 1.08f
                                            else -> 1.0f
                                        },
                                        animationSpec = spring(dampingRatio = 0.60f, stiffness = 480f),
                                        label = "swatchScale_${preset.key}",
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .graphicsLayer {
                                                scaleX = swatchScale
                                                scaleY = swatchScale
                                            }
                                            .clip(CircleShape)
                                            .background(preset.swatchColor)
                                            .then(
                                                if (selected) Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                                else Modifier,
                                            )
                                            .clickable(interactionSource = swatchInteraction, indication = null) {
                                                swatchHaptics.perform(AppHapticKind.Segment)
                                                onAccentChange(preset.key)
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        androidx.compose.animation.AnimatedVisibility(
                                            visible = selected,
                                            enter = scaleIn(spring(dampingRatio = 0.62f, stiffness = 520f)) + fadeIn(tween(130)),
                                            exit = scaleOut(tween(110)) + fadeOut(tween(100)),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_check),
                                                contentDescription = preset.label,
                                                modifier = Modifier.size(16.dp),
                                                tint = CustomAccentGenerator.contrastOnColor(preset.swatchColor),
                                            )
                                        }
                                    }
                                }

                                val customOrDynamicSelected = AccentPreset.isCustom(accent) || accent == AccentPreset.Dynamic.key
                                val customRgb = AccentPreset.parseCustomRgb(accent)
                                val customHaptics = LocalAppHaptics.current
                                val customInteraction = remember { MutableInteractionSource() }
                                val customPressed by customInteraction.collectIsPressedAsState()
                                val customScale by animateFloatAsState(
                                    targetValue = when {
                                        customPressed -> 0.90f
                                        customOrDynamicSelected -> 1.08f
                                        else -> 1.0f
                                    },
                                    animationSpec = spring(dampingRatio = 0.60f, stiffness = 480f),
                                    label = "swatchScale_Custom",
                                )
                                val rainbowBrush = remember {
                                    Brush.sweepGradient(
                                        listOf(
                                            Color(0xFFFB7299),
                                            Color(0xFFE79A3A),
                                            Color(0xFF289668),
                                            Color(0xFF2B7CE9),
                                            Color(0xFF9C5BFF),
                                            Color(0xFFFB7299),
                                        ),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .graphicsLayer {
                                            scaleX = customScale
                                            scaleY = customScale
                                        }
                                        .clip(CircleShape)
                                        .then(
                                            if (customRgb != null) Modifier.background(Color(0xFF000000 or customRgb.toLong()))
                                            else Modifier.background(rainbowBrush),
                                        )
                                        .then(
                                            if (customOrDynamicSelected) Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                            else Modifier,
                                        )
                                        .clickable(interactionSource = customInteraction, indication = null) {
                                            customHaptics.perform(AppHapticKind.SubtleTick)
                                            showCustomAccentDialog = true
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(if (customOrDynamicSelected) R.drawable.ic_edit else R.drawable.ic_palette),
                                        contentDescription = "自定义强调色",
                                        modifier = Modifier.size(16.dp),
                                        tint = Color.White,
                                    )
                                }
                            }
                        }

                        SaltInsetDivider()

                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                SaltLeadingIconBox(iconRes = R.drawable.ic_density)
                                Text("列表显示密度", style = MaterialTheme.typography.titleMedium)
                            }

                            SaltSegmentedControl(
                                options = listOf("Compact" to "紧凑", "Standard" to "标准", "Comfortable" to "宽松"),
                                selectedValue = listDensity,
                                onSelect = onListDensityChange,
                            )
                        }

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_speed,
                            title = "性能与视觉",
                            subtitle = "预设档位、实时模糊、柔化读数与封面画质",
                            badgeText = visualPerformance.matchingPreset().label,
                            badgeTone = BadgeTone.Accent,
                            onClick = { onSubPageChange("Performance") },
                        )
                    }
                }

                item(key = "appearance_motion", contentType = "card") {
                    SaltSectionTitle("交互与动效")
                    SaltCard {
                        SettingsMotionHeader(
                            title = "页面切换动画",
                            options = listOf("SharedAxis" to "轴向滑移", "Parallax" to "视差推拉", "BreathFade" to "呼吸淡入"),
                            selectedValue = pageAnimStyle,
                            onSelect = onPageAnimStyleChange,
                        )
                        SettingsParamExpander(
                            title = "高级参数微调",
                            expanded = showPageAnimParams,
                            onClick = { showPageAnimParams = !showPageAnimParams },
                            summary = "${pageAnimDurationMs}ms  阻尼 ${String.format(Locale.US, "%.2f", pageAnimDamping)}  ${String.format(Locale.US, "%.1fx", pageAnimIntensity)}",
                        )
                        SettingsMotionParamPanel(expanded = showPageAnimParams, onReset = onResetPageAnim) {
                            SettingsParamSlider(
                                label = "动画时长",
                                valueLabel = "$pageAnimDurationMs ms",
                                value = pageAnimDurationMs.toFloat(),
                                valueRange = 200f..520f,
                                step = if (preciseSliderStep) 1f else 20f,
                                inputUnit = "ms",
                                inputDecimals = 0,
                                onValueChange = { onPageAnimDurationChange(it.roundToInt().coerceIn(200, 520)) },
                            )
                            val hint = when {
                                pageAnimDamping >= 0.96f -> "顺滑"
                                pageAnimDamping <= 0.80f -> "弹性"
                                else -> "柔和"
                            }
                            SettingsParamSlider(
                                label = "弹簧阻尼",
                                valueLabel = "${String.format(Locale.US, "%.2f", pageAnimDamping)} $hint",
                                value = pageAnimDamping,
                                valueRange = 0.72f..1.00f,
                                step = if (preciseSliderStep) 0.01f else 0.02f,
                                inputDecimals = 2,
                                onValueChange = { onPageAnimDampingChange(((it * 100f).roundToInt() / 100f).coerceIn(0.72f, 1.00f)) },
                            )
                            SettingsParamSlider(
                                label = "动效幅度",
                                valueLabel = String.format(Locale.US, "%.1fx", pageAnimIntensity),
                                value = pageAnimIntensity,
                                valueRange = 0.5f..1.6f,
                                step = 0.1f,
                                inputUnit = "x",
                                inputDecimals = 1,
                                onValueChange = { onPageAnimIntensityChange(((it * 10f).roundToInt() / 10f).coerceIn(0.5f, 1.6f)) },
                            )
                        }

                        SaltInsetDivider()

                        SubPageMotionSettings(
                            style = subPageAnimStyle,
                            durationMs = subPageAnimDurationMs,
                            damping = subPageAnimDamping,
                            intensity = subPageAnimIntensity,
                            preciseSliderStep = preciseSliderStep,
                            onStyleChange = onSubPageAnimStyle,
                            onDurationChange = onSubPageAnimDurationMs,
                            onDampingChange = onSubPageAnimDamping,
                            onIntensityChange = onSubPageAnimIntensity,
                            onReset = onResetSubPageAnim,
                        )

                        SaltInsetDivider()

                        val navChevronRotation by animateFloatAsState(
                            targetValue = if (showNavAnimParams) 90f else 0f,
                            label = "navAnimChevron",
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Button) { showNavAnimParams = !showNavAnimParams }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            SaltLeadingIconBox(iconRes = R.drawable.ic_motion)
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("悬浮导航栏动效", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "拖动跟手度、Q 弹液态形变与按下放大",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                painter = painterResource(R.drawable.ic_chevron_right),
                                contentDescription = if (showNavAnimParams) "收起" else "展开",
                                modifier = Modifier
                                    .size(18.dp)
                                    .graphicsLayer { rotationZ = navChevronRotation },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        SettingsMotionParamPanel(expanded = showNavAnimParams, onReset = onResetNavAnim) {
                            val followHint = when {
                                navFollowSpeed <= 17.5f -> "慵懒"
                                navFollowSpeed >= 27f -> "紧跟"
                                else -> "平衡"
                            }
                            SettingsParamSlider(
                                label = "跟手速度",
                                valueLabel = "${String.format(Locale.US, "%.1f", navFollowSpeed)} $followHint",
                                value = navFollowSpeed,
                                valueRange = 14f..34f,
                                step = if (preciseSliderStep) 0.1f else 0.5f,
                                inputDecimals = 1,
                                onValueChange = { onNavFollowSpeedChange(((it * 10f).roundToInt() / 10f).coerceIn(14f, 34f)) },
                            )
                            SettingsParamSlider(
                                label = "Q 弹程度",
                                valueLabel = "${(navBounciness * 100f).roundToInt()}%",
                                value = navBounciness,
                                valueRange = 0f..1f,
                                step = if (preciseSliderStep) 0.01f else 0.02f,
                                inputUnit = "%",
                                inputScale = 100f,
                                inputDecimals = 0,
                                onValueChange = { onNavBouncinessChange(((it * 100f).roundToInt() / 100f).coerceIn(0f, 1f)) },
                            )
                            SettingsParamSlider(
                                label = "液态形变",
                                valueLabel = String.format(Locale.US, "%.2fx", navLiquidDeform),
                                value = navLiquidDeform,
                                valueRange = 0.3f..2.0f,
                                step = if (preciseSliderStep) 0.01f else 0.05f,
                                inputUnit = "x",
                                inputDecimals = 2,
                                onValueChange = { onNavLiquidDeformChange(((it * 100f).roundToInt() / 100f).coerceIn(0.3f, 2.0f)) },
                            )
                            SettingsParamSlider(
                                label = "按下放大",
                                valueLabel = if (navDockPressScale <= 1.0005f) {
                                    "关闭"
                                } else {
                                    String.format(Locale.US, "+%.1f%%", (navDockPressScale - 1f) * 100f)
                                },
                                value = navDockPressScale,
                                valueRange = 1.00f..1.08f,
                                step = if (preciseSliderStep) 0.001f else 0.005f,
                                inputUnit = "%",
                                inputScale = 100f,
                                inputOffset = 1f,
                                inputDecimals = 1,
                                onValueChange = { onNavDockPressScaleChange(((it * 1000f).roundToInt() / 1000f).coerceIn(1.00f, 1.08f)) },
                            )
                        }

                        SaltInsetDivider()

                        SaltSwitchRow(
                            iconRes = R.drawable.ic_tune,
                            title = "滑条精细调节",
                            subtitle = "步进与精度一致",
                            checked = preciseSliderStep,
                            onCheckedChange = onPreciseSliderStepChange,
                        )

                        SaltInsetDivider()

                        val hapticsPreview = LocalAppHaptics.current
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("震动反馈", style = MaterialTheme.typography.titleMedium)
                            AnimatedContent(
                                targetState = hapticFeedbackLevel.description,
                                transitionSpec = {
                                    (fadeIn(tween(170, easing = FastOutSlowInEasing)) togetherWith
                                        fadeOut(tween(110, easing = FastOutSlowInEasing)))
                                        .using(SizeTransform(clip = false))
                                },
                                label = "hapticDescText",
                            ) { desc ->
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            SaltSegmentedControl(
                                options = HapticFeedbackLevel.entries.map { it.key to it.label },
                                selectedValue = hapticFeedbackLevel.key,
                                onSelect = { key ->
                                    val next = HapticFeedbackLevel.fromPref(key)
                                    onHapticFeedbackLevelChange(next)
                                    hapticsPreview.previewLevel(next)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                item(key = "appearance_fab", contentType = "card") {
                    SaltSectionTitle("悬浮操作按钮")
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_bolt,
                            title = "解析页快捷悬浮按钮",
                            subtitle = "一键粘贴、解析并下载",
                            checked = quickFabEnabled,
                            onCheckedChange = onQuickFabEnabledChange,
                        )
                        SaltInsetDivider()
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("快捷操作与回到顶部按钮位置", style = MaterialTheme.typography.titleMedium)
                            SaltSegmentedControl(
                                options = listOf("Left" to "左下角", "Center" to "居中", "Right" to "右下角"),
                                selectedValue = quickFabPosition,
                                onSelect = onQuickFabPositionChange,
                            )
                        }
                        SaltInsetDivider()
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("长按回到顶部快速定位样式", style = MaterialTheme.typography.titleMedium)
                            AnimatedContent(
                                targetState = quickScrubberStyle.description,
                                transitionSpec = {
                                    (fadeIn(tween(170, easing = FastOutSlowInEasing)) togetherWith
                                        fadeOut(tween(110, easing = FastOutSlowInEasing)))
                                        .using(SizeTransform(clip = false))
                                },
                                label = "scrubberDescText",
                            ) { desc ->
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            SaltSegmentedControl(
                                options = QuickScrubberStyle.entries.map { it.key to it.label },
                                selectedValue = quickScrubberStyle.key,
                                onSelect = { onQuickScrubberStyleChange(QuickScrubberStyle.fromPref(it)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_pin,
                            title = "长按松手后保持滑轨显示",
                            subtitle = "松手保留滑轨，点触他处直接操作并收回",
                            checked = quickScrubberKeepOpen,
                            onCheckedChange = onQuickScrubberKeepOpenChange,
                        )
                    }
                }
            }

            "Performance" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "perf_header", contentType = "sub_header") {
                    SettingsSubHeader("性能与视觉", onBack = { onSubPageChange("Appearance") })
                }
                item(key = "perf_preset", contentType = "card") {
                    val matchedPreset = visualPerformance.matchingPreset()
                    SaltSectionTitle("一键性能预设")
                    SaltCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("视觉档位", style = MaterialTheme.typography.titleMedium)
                                AnimatedContent(
                                    targetState = matchedPreset,
                                    transitionSpec = {
                                        (fadeIn(tween(170)) + scaleIn(tween(170), initialScale = 0.90f)) togetherWith
                                            (fadeOut(tween(110)) + scaleOut(tween(110), targetScale = 0.90f))
                                    },
                                    label = "perfPresetBadge",
                                ) { preset ->
                                    SaltStatusBadge(
                                        text = preset.label,
                                        tone = if (preset == PerformancePreset.Custom) BadgeTone.Neutral else BadgeTone.Accent,
                                    )
                                }
                            }
                            SaltSegmentedControl(
                                options = listOf(
                                    PerformancePreset.Low.key to PerformancePreset.Low.label,
                                    PerformancePreset.Balanced.key to PerformancePreset.Balanced.label,
                                    PerformancePreset.High.key to PerformancePreset.High.label,
                                ),
                                selectedValue = matchedPreset.key,
                                onSelect = { key ->
                                    val preset = when (key) {
                                        PerformancePreset.Low.key -> PerformancePreset.Low
                                        PerformancePreset.High.key -> PerformancePreset.High
                                        else -> PerformancePreset.Balanced
                                    }
                                    onVisualPerformanceChange(VisualPerformanceSettings.forPreset(preset))
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            AnimatedContent(
                                targetState = matchedPreset.description,
                                transitionSpec = {
                                    (fadeIn(tween(170, easing = FastOutSlowInEasing)) togetherWith
                                        fadeOut(tween(110, easing = FastOutSlowInEasing)))
                                        .using(SizeTransform(clip = false))
                                },
                                label = "perfPresetDesc",
                            ) { desc ->
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                item(key = "perf_details", contentType = "card") {
                    SaltSectionTitle("分项视觉开关")
                    SaltCard {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            SaltSwitchRow(
                                iconRes = R.drawable.ic_blur,
                                title = "悬浮栏实时模糊",
                                subtitle = "关闭改用渐变玻璃底色以降低 GPU 开销",
                                checked = visualPerformance.navRealtimeBlur,
                                onCheckedChange = { checked ->
                                    onVisualPerformanceChange(visualPerformance.copy(navRealtimeBlur = checked))
                                },
                            )
                            SaltInsetDivider()
                        }
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_gradient,
                            title = "滑轨读数边缘柔化模糊",
                            subtitle = "关闭改用纯色无模糊胶囊",
                            checked = visualPerformance.scrubberSoftBlur,
                            onCheckedChange = { checked ->
                                onVisualPerformanceChange(visualPerformance.copy(scrubberSoftBlur = checked))
                            },
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_animation,
                            title = "列表与卡片弹簧动效",
                            subtitle = "长列表筛选或增删时的平滑重排动画",
                            checked = visualPerformance.richListAnimations,
                            onCheckedChange = { checked ->
                                onVisualPerformanceChange(visualPerformance.copy(richListAnimations = checked))
                            },
                        )
                        SaltInsetDivider()
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("封面解码画质", style = MaterialTheme.typography.titleMedium)
                            SaltSegmentedControl(
                                options = CoverQualityPreset.entries.map { it.key to it.label },
                                selectedValue = visualPerformance.coverQuality.key,
                                onSelect = { key ->
                                    onVisualPerformanceChange(
                                        visualPerformance.copy(coverQuality = CoverQualityPreset.fromKey(key)),
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            "Network" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "network_header", contentType = "sub_header") {
                    SettingsSubHeader(
                        title = "网络与代理",
                        onBack = { onSubPageChange("Overview") },
                        trailing = {
                            SaltIconButton(
                                onClick = { pendingResetPage = "Network" },
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_refresh),
                                    contentDescription = "恢复网络与代理默认设置",
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        },
                    )
                }
                item(key = "network_controls", contentType = "card") {
                    NetworkSettingsControls(networkSettings, onSaveNetworkSettings)
                }
            }

            "Download" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "download_header", contentType = "sub_header") {
                    SettingsSubHeader(
                        title = "下载与存储",
                        onBack = { onSubPageChange("Overview") },
                        trailing = {
                            SaltIconButton(
                                onClick = { pendingResetPage = "Download" },
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_refresh),
                                    contentDescription = "恢复下载与存储默认设置",
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        },
                    )
                }
                item(key = "download_performance", contentType = "card") {
                    SaltSectionTitle("下载任务")
                    DownloadPerformanceControls(
                        downloadPerformance,
                        onConcurrentDownloadsChange,
                        onDownloadThreadsChange,
                        onTaskSpeedLimitChange,
                    )
                }
                item(key = "download_storage", contentType = "card") {
                    SaltSectionTitle("存储位置")
                    SaltCard {
                        SaltItemRow(
                            iconRes = R.drawable.ic_folder,
                            title = "保存位置",
                            subtitle = directory ?: "视频 Movies/BiliDownload，音频 Music/BiliDownload",
                            onClick = onPickDirectory,
                        )
                        SaltButtonRow(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                            first = { modifier ->
                                SaltTonalButton(onClick = onPickDirectory, modifier = modifier) { Text("选择目录") }
                            },
                            second = { modifier ->
                                SaltOutlinedButton(onClick = onResetDirectory, modifier = modifier) { Text("恢复默认") }
                            },
                        )

                        SaltInsetDivider()

                        SaltSwitchRow(
                            iconRes = R.drawable.ic_folder_grouped,
                            title = "X 按帖子保存到独立文件夹",
                            subtitle = "关闭则按图片、视频、音频和正文类型分类保存",
                            checked = xGrouped,
                            onCheckedChange = onXGroupedChange,
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_create_folder,
                            title = "合集 / 歌单 / 专辑自动建子目录",
                            checked = autoCollectionDirectory,
                            onCheckedChange = onAutoCollectionDirectoryChange,
                        )
                    }
                }

                item(key = "download_navigation", contentType = "card") {
                    SaltSectionTitle("页面自动跳转")
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_download,
                            title = "开始下载后自动跳转到下载队列",
                            checked = autoJumpQueueOnDownload,
                            onCheckedChange = onAutoJumpQueueOnDownloadChange,
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_complete,
                            title = "下载完成后自动跳转到已完成",
                            checked = autoJumpCompletedOnFinish,
                            onCheckedChange = onAutoJumpCompletedOnFinishChange,
                        )
                    }
                }

                item(key = "download_subtitles", contentType = "card") {
                    SaltSectionTitle("视频字幕与弹幕")
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_subtitles,
                            title = "同时下载外挂字幕（.srt）",
                            checked = downloadVideoSubtitles,
                            onCheckedChange = onDownloadVideoSubtitlesChange,
                        )
                        SaltInsetDivider()
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                "下载 B 站视频时同步保存弹幕",
                                modifier = Modifier.padding(bottom = 8.dp),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            var danmakuMenuOpen by remember { mutableStateOf(false) }
                            Box(Modifier.fillMaxWidth()) {
                                SaltTonalButton(onClick = { danmakuMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                                    SaltAnimatedButtonText(biliDanmakuFormat.label, modifier = Modifier.weight(1f))
                                    Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null,
                                        modifier = Modifier.size(16.dp).rotate(90f))
                                }
                                SaltDropdownMenu(expanded = danmakuMenuOpen, onDismissRequest = { danmakuMenuOpen = false }) {
                                    for (format in BiliDanmakuFormat.entries) {
                                        SaltDropdownMenuItem(
                                            text = format.label,
                                            selected = format == biliDanmakuFormat,
                                            onClick = {
                                                danmakuMenuOpen = false
                                                onBiliDanmakuFormatChange(format)
                                            },
                                        )
                                    }
                                }
                            }
                            val danmakuHint = when {
                                biliDanmakuFormat == BiliDanmakuFormat.BurnMp4 ->
                                    "使用 Android 原生 GPU 硬件管线直接烧录进 MP4，系统相册、微信和任意播放器打开都能看到清晰弹幕（支持彩色 Emoji，自动拉取全片分段弹幕）。"
                                biliDanmakuFormat == BiliDanmakuFormat.EmbedMkv ->
                                    "无损封装 MKV 弹幕轨，可在 MPV / MX Player / VLC 等播放器中随时开关弹幕。"
                                directory == null && biliDanmakuFormat != BiliDanmakuFormat.Off ->
                                    "含弹幕的视频默认与弹幕同存于 Download/BiliDownload"
                                else -> null
                            }
                            var lastDanmakuHint by remember { mutableStateOf(danmakuHint.orEmpty()) }
                            SideEffect {
                                if (danmakuHint != null) lastDanmakuHint = danmakuHint
                            }
                            SaltSettingsSubpanel(
                                expanded = danmakuHint != null,
                                outerPadding = PaddingValues(top = 8.dp),
                            ) {
                                AnimatedContent(
                                    targetState = danmakuHint ?: lastDanmakuHint,
                                    transitionSpec = {
                                        (fadeIn(tween(180, easing = FastOutSlowInEasing)) togetherWith
                                            fadeOut(tween(140, easing = FastOutSlowInEasing)))
                                            .using(SizeTransform(clip = false))
                                    },
                                    label = "danmakuHint",
                                ) { hint ->
                                    Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        SaltInsetDivider()
                        SettingsParamExpander(
                            title = "弹幕外观与过滤设置",
                            expanded = showDanmakuStylePanel,
                            onClick = { showDanmakuStylePanel = !showDanmakuStylePanel },
                            summary = "不透明度 ${(danmakuStyle.opacity * 100f).roundToInt()}%  字号 ${String.format(Locale.US, "%.2fx", danmakuStyle.fontScale)}  区域 ${(danmakuStyle.displayAreaRatio * 100f).roundToInt()}%",
                        )
                        SettingsMotionParamPanel(
                            expanded = showDanmakuStylePanel,
                            onReset = { onDanmakuStyleChange(DanmakuStyleSettings.DEFAULT) },
                        ) {
                            val dmHaptics = LocalAppHaptics.current
                            DanmakuStylePreviewCard(style = danmakuStyle)
                            SettingsParamSlider(
                                label = "弹幕不透明度",
                                valueLabel = "${(danmakuStyle.opacity * 100f).roundToInt()}%",
                                value = danmakuStyle.opacity,
                                valueRange = 0.25f..1.0f,
                                step = if (preciseSliderStep) 0.01f else 0.05f,
                                inputUnit = "%",
                                inputScale = 100f,
                                inputDecimals = 0,
                                onValueChange = { onDanmakuStyleChange(danmakuStyle.copy(opacity = ((it * 100f).roundToInt() / 100f).coerceIn(0.25f, 1.0f))) },
                            )
                            SettingsParamSlider(
                                label = "字号缩放",
                                valueLabel = String.format(Locale.US, "%.2fx", danmakuStyle.fontScale),
                                value = danmakuStyle.fontScale,
                                valueRange = 0.6f..1.5f,
                                step = if (preciseSliderStep) 0.01f else 0.05f,
                                inputUnit = "x",
                                inputDecimals = 2,
                                onValueChange = { onDanmakuStyleChange(danmakuStyle.copy(fontScale = ((it * 100f).roundToInt() / 100f).coerceIn(0.6f, 1.5f))) },
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("弹幕显示区域（避开底部字幕）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                SaltSegmentedControl(
                                    options = listOf("0.25" to "1/4 屏", "0.5" to "半屏", "0.75" to "3/4 屏", "1.0" to "全屏"),
                                    selectedValue = when {
                                        danmakuStyle.displayAreaRatio <= 0.37f -> "0.25"
                                        danmakuStyle.displayAreaRatio <= 0.62f -> "0.5"
                                        danmakuStyle.displayAreaRatio <= 0.87f -> "0.75"
                                        else -> "1.0"
                                    },
                                    onSelect = { key ->
                                        key.toFloatOrNull()?.let { ratio ->
                                            onDanmakuStyleChange(danmakuStyle.copy(displayAreaRatio = ratio))
                                        }
                                    },
                                )
                            }
                            SettingsParamSlider(
                                label = "滚动时长（越小越快）",
                                valueLabel = "${String.format(Locale.US, "%.1f", danmakuStyle.scrollDurationSec)} 秒",
                                value = danmakuStyle.scrollDurationSec,
                                valueRange = 4.5f..13.0f,
                                step = if (preciseSliderStep) 0.1f else 0.5f,
                                inputUnit = "秒",
                                inputDecimals = 1,
                                onValueChange = { onDanmakuStyleChange(danmakuStyle.copy(scrollDurationSec = ((it * 10f).roundToInt() / 10f).coerceIn(4.5f, 13.0f))) },
                            )
                            SettingsParamSlider(
                                label = "描边粗细",
                                valueLabel = String.format(Locale.US, "%.1f px", danmakuStyle.outlineWidth),
                                value = danmakuStyle.outlineWidth,
                                valueRange = 0.5f..3.0f,
                                step = if (preciseSliderStep) 0.1f else 0.5f,
                                inputUnit = "px",
                                inputDecimals = 1,
                                onValueChange = { onDanmakuStyleChange(danmakuStyle.copy(outlineWidth = ((it * 10f).roundToInt() / 10f).coerceIn(0.5f, 3.0f))) },
                            )
                            SettingsParamSlider(
                                label = "智能权重过滤（0 关闭）",
                                valueLabel = if (danmakuStyle.minWeight <= 0) "关闭" else "≥ ${danmakuStyle.minWeight}",
                                value = danmakuStyle.minWeight.toFloat(),
                                valueRange = 0f..10f,
                                step = 1f,
                                inputDecimals = 0,
                                onValueChange = { onDanmakuStyleChange(danmakuStyle.copy(minWeight = it.roundToInt().coerceIn(0, 10))) },
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    dmHaptics.perform(AppHapticKind.Toggle)
                                    onDanmakuStyleChange(danmakuStyle.copy(bold = !danmakuStyle.bold))
                                }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("粗体弹幕文字", style = MaterialTheme.typography.bodyMedium)
                                SaltSwitch(checked = danmakuStyle.bold)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    dmHaptics.perform(AppHapticKind.Toggle)
                                    onDanmakuStyleChange(danmakuStyle.copy(mergeDuplicates = !danmakuStyle.mergeDuplicates))
                                }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("合并短时刷屏重复弹幕", style = MaterialTheme.typography.bodyMedium)
                                    Text("将相同内容自动合并为「哈哈哈 ×N」", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                SaltSwitch(checked = danmakuStyle.mergeDuplicates)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    dmHaptics.perform(AppHapticKind.Toggle)
                                    onDanmakuStyleChange(danmakuStyle.copy(showSourceBvidIntro = !danmakuStyle.showSourceBvidIntro))
                                }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "默认开启片头原视频 BV 号弹幕",
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                SaltSwitch(checked = danmakuStyle.showSourceBvidIntro)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    dmHaptics.perform(AppHapticKind.Toggle)
                                    onDanmakuStyleChange(danmakuStyle.copy(includeAdvancedDanmaku = !danmakuStyle.includeAdvancedDanmaku))
                                }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("支持高级弹幕（Mode 7 / BAS 矢量动画）", style = MaterialTheme.typography.bodyMedium)
                                    Text("解析并渲染 B 站 Mode 7 定位特效与 Mode 9 BAS 矢量动画", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                SaltSwitch(checked = danmakuStyle.includeAdvancedDanmaku)
                            }
                        }
                    }
                }

                item(key = "download_lyrics", contentType = "card") {
                    SaltSectionTitle("网易云音乐歌词")
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_lyrics,
                            title = "同时保存 .lrc 歌词文件",
                            checked = saveNeteaseLyrics,
                            onCheckedChange = onSaveNeteaseLyricsChange,
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_tag,
                            title = "将歌词写入音频标签（TagLib LYRICS）",
                            checked = embedNeteaseLyrics,
                            onCheckedChange = onEmbedNeteaseLyricsChange,
                        )
                    }
                }

                item(key = "download_naming", contentType = "card") {
                    SaltSectionTitle("文件命名模板")
                    SaltCard {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SaltTextField(
                                value = namingDraft,
                                onValueChange = onNamingDraftChange,
                                label = "默认文件名模板",
                                placeholder = FileNaming.DEFAULT,
                            )

                            SaltSegmentedControl(
                                options = listOf("video" to "视频样例", "music" to "音乐样例"),
                                selectedValue = namingPreviewSample,
                                onSelect = { namingPreviewSample = it },
                            )

                            val previewBg by animateColorAsState(
                                targetValue = if (namingError == null) saltColors().subCard else saltColors().errorBg,
                                animationSpec = tween(180),
                                label = "namingPreviewBg",
                            )
                            val previewFg by animateColorAsState(
                                targetValue = if (namingError == null) MaterialTheme.colorScheme.onSurfaceVariant else saltColors().error,
                                animationSpec = tween(180),
                                label = "namingPreviewFg",
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(previewBg)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = previewName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = previewFg,
                                )
                            }

                            Column(modifier = Modifier.fillMaxWidth()) {
                                val namingChevronRotation by animateFloatAsState(
                                    targetValue = if (showNamingVariables) 90f else 0f,
                                    animationSpec = spring(dampingRatio = 0.72f, stiffness = 480f),
                                    label = "namingChevron",
                                )
                                SaltTextButton(
                                    onClick = { showNamingVariables = !showNamingVariables },
                                    compact = true,
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    AnimatedContent(
                                        targetState = showNamingVariables,
                                        transitionSpec = {
                                            fadeIn(tween(160, easing = FastOutSlowInEasing)) togetherWith
                                                fadeOut(tween(110, easing = FastOutSlowInEasing))
                                        },
                                        label = "namingVarToggleText",
                                    ) { expanded ->
                                        SaltAnimatedButtonText(if (expanded) "收起命名变量" else "展开并插入命名变量")
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(14.dp)
                                            .graphicsLayer { rotationZ = namingChevronRotation },
                                    )
                                }

                                SaltSettingsSubpanel(
                                    expanded = showNamingVariables,
                                    outerPadding = PaddingValues(0.dp),
                                ) {
                                    val variableLabels = remember {
                                        mapOf(
                                            "name" to "默认名称",
                                            "title" to "标题",
                                            "part" to "分项标题",
                                            "index" to "序号",
                                            "bvid" to "BV号",
                                            "id" to "编号",
                                            "artist" to "歌手",
                                            "album" to "专辑",
                                            "platform" to "平台",
                                            "quality" to "画质 / 音质",
                                            "collection" to "合集",
                                        )
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        FileNaming.variables.forEach { variable ->
                                            val chipInteraction = remember { MutableInteractionSource() }
                                            SuggestionChip(
                                                onClick = { onNamingDraftChange("$namingDraft{$variable}") },
                                                label = { Text(variableLabels.getValue(variable)) },
                                                shape = RoundedCornerShape(10.dp),
                                                interactionSource = chipInteraction,
                                                modifier = Modifier.saltPressBounce(chipInteraction, pressedScale = 0.93f, pressedAlpha = 0.85f),
                                            )
                                        }
                                    }
                                }
                            }

                            SaltButtonRow(
                                first = { modifier ->
                                    SaltButton(enabled = namingError == null, onClick = onSaveNaming, modifier = modifier) {
                                        Text("保存命名设置")
                                    }
                                },
                                second = { modifier ->
                                    SaltOutlinedButton(onClick = onResetNaming, modifier = modifier) { Text("恢复默认") }
                                },
                            )
                        }
                    }
                }

                item(key = "download_backup", contentType = "card") {
                    SaltSectionTitle("配置与清单")
                    SaltCard {
                        Box {
                            var exportMenuOpen by remember { mutableStateOf(false) }
                            SaltItemRow(
                                iconRes = R.drawable.ic_export,
                                title = "导出配置与清单（JSON）",
                                onClick = if (transferringFiles) null else ({ exportMenuOpen = true }),
                            )
                            SaltDropdownMenu(expanded = exportMenuOpen, onDismissRequest = { exportMenuOpen = false }) {
                                SaltDropdownMenuItem(text = "v2（包含界面偏好）", onClick = {
                                    exportMenuOpen = false
                                    onExportBackup(2)
                                })
                                SaltDropdownMenuItem(text = "v1（兼容旧版，不含界面偏好）", onClick = {
                                    exportMenuOpen = false
                                    onExportBackup(1)
                                })
                            }
                        }
                        SaltInsetDivider()
                        SaltItemRow(
                            iconRes = R.drawable.ic_import,
                            title = "导入配置与清单",
                            onClick = onImportBackup.takeUnless { transferringFiles },
                        )
                    }
                }

                item(key = "download_behavior", contentType = "card") {
                    SaltSectionTitle("解析与剪贴板行为")
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_playlist,
                            title = "展开 YouTube 播放列表",
                            checked = expandRelated,
                            onCheckedChange = onExpandChange,
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_clipboard,
                            title = "切回应用时识别剪贴板",
                            checked = detectClipboard,
                            onCheckedChange = onDetectChange,
                        )
                    }
                }
            }

            "About" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "about_header", contentType = "sub_header") {
                    SettingsSubHeader("关于 BiliDownload", onBack = { onSubPageChange("Overview") })
                }

                item(key = "about_app", contentType = "card") {
                    SaltSectionTitle("应用信息")
                    SaltCard {
                        SaltItemRow(
                            iconRes = R.drawable.ic_info,
                            title = "BiliDownload",
                            subtitle = "Android ${BuildConfig.VERSION_NAME}",
                            trailing = {
                                val badge = when (appUpdateState) {
                                    is AppUpdateCheckState.UpdateAvailable -> "v${appUpdateState.latest.version}" to BadgeTone.Accent
                                    is AppUpdateCheckState.UpToDate -> "已是最新" to BadgeTone.Success
                                    else -> null
                                }
                                SaltAnimatedAction(visible = badge != null) {
                                    if (badge != null) SaltStatusBadge(badge.first, badge.second)
                                }
                            },
                        )
                        SaltInsetDivider()
                        val checkingUpdate = appUpdateState is AppUpdateCheckState.Checking
                        val updateSubtitle = when (appUpdateState) {
                            is AppUpdateCheckState.Idle -> "检查 GitHub Releases 最新版本"
                            is AppUpdateCheckState.Checking -> "正在检查更新…"
                            is AppUpdateCheckState.UpToDate -> "当前已是最新版本（v${appUpdateState.currentVersion}）"
                            is AppUpdateCheckState.UpdateAvailable -> "发现新版本 v${appUpdateState.latest.version}，点击查看并下载"
                            is AppUpdateCheckState.Failed -> appUpdateState.message
                        }
                        SaltItemRow(
                            iconRes = R.drawable.ic_update,
                            title = "检查更新",
                            subtitle = updateSubtitle,
                            onClick = if (checkingUpdate) null else onCheckAppUpdate,
                            trailing = {
                                AnimatedContent(
                                    targetState = checkingUpdate,
                                    transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(110))) },
                                    label = "aboutUpdateCheckTrailing",
                                ) { busy ->
                                    if (busy) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    } else {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_chevron_right),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                        )
                        SaltInsetDivider()
                        SaltItemRow(
                            iconRes = R.drawable.ic_link,
                            title = "GitHub 仓库",
                            subtitle = "github.com/WkJ01N/BiliDownload",
                            onClick = onOpenGithub,
                        )
                        SaltInsetDivider()
                        SaltItemRow(
                            iconRes = R.drawable.ic_info,
                            title = "运行日志",
                            subtitle = "查看本次启动以来的日志",
                            onClick = { showDiagnosticsLogDialog = true },
                            trailing = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_chevron_right),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                        )
                    }
                }

                item(key = "about_platforms", contentType = "card") {
                    SaltSectionTitle("支持的平台")
                    SaltCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SaltPlatformChip(name = "Bilibili", active = true, showDot = false, iconRes = PlatformBrandPalette.iconRes("Bilibili"))
                                SaltPlatformChip(name = "YouTube / Music", active = true, showDot = false, iconRes = PlatformBrandPalette.iconRes("YouTube"))
                                SaltPlatformChip(name = "X（Twitter）", active = true, showDot = false, iconRes = PlatformBrandPalette.iconRes("X"))
                                SaltPlatformChip(name = "网易云音乐", active = true, showDot = false, iconRes = PlatformBrandPalette.iconRes("网易云"))
                                BridgePlatform.entries.forEach { platform ->
                                    SaltPlatformChip(
                                        name = platform.label,
                                        active = true,
                                        showDot = false,
                                        iconRes = PlatformBrandPalette.iconRes(platform.label),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            else -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "overview_title", contentType = "title") {
                    SaltPageTitleHeader("设置")
                }

                item(key = "overview_prefs", contentType = "card") {
                    SaltSectionTitle("偏好设置")
                    SaltCard {
                        val loggedPlatforms = remember(
                            account.loggedIn, ytAccount.loggedIn, xAccount.loggedIn, neteaseAccount.loggedIn,
                            douyinAccount.loggedIn, xhsAccount.loggedIn, instagramAccount.loggedIn, pixivAccount.loggedIn,
                            osuAccount.loggedIn, niconicoAccount.loggedIn, facebookAccount.loggedIn,
                            tiktokAccount.loggedIn, twitchAccount.loggedIn,
                            redditAccount.loggedIn, bandcampAccount.loggedIn,
                        ) {
                            buildList {
                                if (account.loggedIn) add("B 站")
                                if (ytAccount.loggedIn) add("YouTube")
                                if (xAccount.loggedIn) add("X")
                                if (neteaseAccount.loggedIn) add("网易云音乐")
                                if (douyinAccount.loggedIn) add("抖音")
                                if (xhsAccount.loggedIn) add("小红书")
                                if (instagramAccount.loggedIn) add("Instagram")
                                if (pixivAccount.loggedIn) add("Pixiv")
                                if (osuAccount.loggedIn) add("osu!")
                                if (niconicoAccount.loggedIn) add("NicoNico")
                                if (facebookAccount.loggedIn) add("Facebook")
                                if (tiktokAccount.loggedIn) add("TikTok")
                                if (twitchAccount.loggedIn) add("Twitch")
                                if (redditAccount.loggedIn) add("Reddit")
                                if (bandcampAccount.loggedIn) add("Bandcamp")
                            }
                        }
                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_account,
                            title = "账号与平台会话",
                            subtitle = null,
                            badgeText = if (loggedPlatforms.isEmpty()) null else "${loggedPlatforms.size}/15",
                            badgeTone = BadgeTone.Success,
                            onClick = { onSubPageChange("Accounts") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_palette,
                            title = "外观与交互",
                            subtitle = null,
                            onClick = { onSubPageChange("Appearance") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_folder,
                            title = "下载与存储",
                            subtitle = null,
                            onClick = { onSubPageChange("Download") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_globe,
                            title = "网络与代理",
                            subtitle = null,
                            onClick = { onSubPageChange("Network") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_delete,
                            title = "回收站",
                            subtitle = null,
                            badgeText = if (recycleBinCount > 0) "$recycleBinCount" else null,
                            badgeTone = BadgeTone.Neutral,
                            onClick = { onSubPageChange("RecycleBin") },
                        )
                    }
                }

                item(key = "overview_components", contentType = "card") {
                    SaltSectionTitle("组件与扩展")
                    SaltCard {
                        MediaComponentSetting(componentState, onOpenComponentDialog)
                        legacyComponents.forEach { legacy ->
                            SaltInsetDivider()
                            SaltItemRow(
                                iconRes = R.drawable.ic_delete,
                                title = legacy.removalLabel,
                                subtitle = null,
                                onClick = { onUninstallLegacy(legacy) },
                            )
                        }
                    }
                }

                item(key = "overview_about", contentType = "card") {
                    SaltSectionTitle("关于")
                    SaltCard {
                        SaltItemRow(
                            iconRes = R.drawable.ic_info,
                            title = "BiliDownload",
                            subtitle = null,
                            trailing = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "v${BuildConfig.VERSION_NAME}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            onClick = { onSubPageChange("About") },
                        )
                    }
                }
            }
        }
    }
    }
}

@Composable
internal fun PortableImportDialog(
    pendingCount: Int,
    completedCount: Int,
    network: NetworkSettings,
    currentNetwork: NetworkSettings,
    onDismiss: () -> Unit,
    onImport: (parse: Boolean, includeCompleted: Boolean) -> Unit,
) {
    var includeCompleted by remember(pendingCount, completedCount) {
        mutableStateOf(pendingCount == 0 && completedCount > 0)
    }
    val hasLinks = pendingCount > 0 || includeCompleted
    SaltDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入配置与清单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("将更新本机的对应设置。")
                network.importPreview(currentNetwork)?.let { Text(it, color = MaterialTheme.colorScheme.onSurface) }
                Text("待下载链接 $pendingCount 条，已完成链接 $completedCount 条")
                if (completedCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .toggleable(value = includeCompleted, role = Role.Checkbox, onValueChange = { includeCompleted = it })
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Checkbox(checked = includeCompleted, onCheckedChange = null)
                        Text("包含已完成链接")
                    }
                }
            }
        },
        confirmButton = {
            SaltTextButton(onClick = {
                val importCompleted = includeCompleted
                dismissWithAnimation { onImport(hasLinks, importCompleted) }
            }) {
                SaltAnimatedButtonText(if (hasLinks) "导入并解析" else "导入配置")
            }
        },
        dismissButton = {
            SaltTextButton(onClick = { dismissWithAnimation(onDismiss) }) { Text("取消") }
            if (hasLinks) {
                SaltTextButton(onClick = { dismissWithAnimation { onImport(false, false) } }) {
                    Text("仅导入配置")
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NetworkSettingsControls(settings: NetworkSettings, onSave: (NetworkSettings) -> Unit) {
    var mode by remember(settings) { mutableStateOf(settings.mode) }
    var address by remember(settings) { mutableStateOf(settings.proxyAddress) }
    var realIp by remember(settings) { mutableStateOf(settings.neteaseRealIp) }
    var routingMode by remember(settings) { mutableStateOf(settings.routingMode) }
    var preferIpv4 by remember(settings) { mutableStateOf(settings.preferIpv4) }
    var connectTimeout by remember(settings) { mutableIntStateOf(settings.connectTimeoutSeconds) }
    var retryCount by remember(settings) { mutableIntStateOf(settings.retryCount) }
    var platformProxies by remember(settings) { mutableStateOf(settings.platformProxies) }
    var presets by remember(settings) { mutableStateOf(settings.presets) }

    var selectedOverridePlatform by remember { mutableStateOf(NetworkSettings.configurablePlatforms.first().first) }
    var overrideMenuExpanded by remember { mutableStateOf(false) }
    var overrideInput by remember { mutableStateOf("") }
    var presetNameInput by remember { mutableStateOf("") }

    var addressFocused by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var showError by remember(settings) { mutableStateOf(false) }

    var probing by remember { mutableStateOf(false) }
    var probeResults by remember { mutableStateOf<List<NetworkProbeResult>>(emptyList()) }
    var probeSummary by remember { mutableStateOf("") }

    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme

    fun buildValidated(): NetworkSettings? {
        val proxyAddress = if (mode == ProxyMode.Custom) address else settings.proxyAddress
        return try {
            NetworkSettings.validate(
                mode = mode,
                address = proxyAddress,
                realIp = realIp,
                routingMode = routingMode,
                platformProxies = platformProxies,
                preferIpv4 = preferIpv4,
                connectTimeoutSeconds = connectTimeout,
                retryCount = retryCount,
                presets = presets,
            ).also { showError = false }
        } catch (invalid: IllegalArgumentException) {
            val message = invalid.message
            if (message != null) error = message
            showError = message != null
            null
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            SaltSectionTitle("代理与分流")
            SaltCard {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "代理模式",
                        modifier = Modifier.padding(bottom = 10.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SaltSegmentedControl(
                        options = ProxyMode.entries.map { it.name to it.label() },
                        selectedValue = mode.name,
                        onSelect = {
                            val selectedMode = ProxyMode.valueOf(it)
                            if (addressFocused && selectedMode != ProxyMode.Custom) focusManager.clearFocus()
                            mode = selectedMode
                            showError = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SaltSettingsSubpanel(
                        expanded = mode == ProxyMode.Custom,
                        outerPadding = PaddingValues(top = 10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = address,
                                onValueChange = {
                                    address = it
                                    showError = false
                                },
                                modifier = Modifier.fillMaxWidth().saltTrackFocusedInput().onFocusChanged { addressFocused = it.isFocused },
                                readOnly = mode != ProxyMode.Custom,
                                label = { Text("代理地址") },
                                placeholder = { Text("http://127.0.0.1:7890 或 socks5h://user:pass@host:port") },
                                supportingText = { Text("支持 http://、socks5://、socks5h:// 及用户名密码鉴权；导出便携备份时自动剔除账密。") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                            )
                            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    for ((label, url) in listOf(
                                        "Clash 7890" to "http://127.0.0.1:7890",
                                        "HTTP 10809" to "http://127.0.0.1:10809",
                                        "SOCKS5 10808" to "socks5h://127.0.0.1:10808",
                                    )) {
                                        Surface(
                                            onClick = {
                                                address = url
                                                showError = false
                                            },
                                            shape = RoundedCornerShape(8.dp),
                                            color = salt.subCard,
                                            border = BorderStroke(1.dp, salt.subtleBorder),
                                        ) {
                                            Text(
                                                label,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "平台分流",
                        modifier = Modifier.padding(bottom = 8.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SaltSegmentedControl(
                        options = ProxyRoutingMode.entries.map { it.name to it.label() },
                        selectedValue = routingMode.name,
                        onSelect = {
                            routingMode = ProxyRoutingMode.valueOf(it)
                            showError = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = realIp,
                        onValueChange = {
                            realIp = it
                            showError = false
                        },
                        modifier = Modifier.fillMaxWidth().saltTrackFocusedInput(),
                        label = { Text("网易云 X-Real-IP") },
                        placeholder = { Text("国内 IPv4（可选）") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                    )
                }
            }
        }

        Column {
            SaltSectionTitle("连接与稳定性")
            SaltCard {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .toggleable(value = preferIpv4, role = Role.Switch, onValueChange = { preferIpv4 = it })
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("优先使用 IPv4", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            Text(
                                "绕过部分宽带或代理环境下的 IPv6 黑洞卡顿",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        SaltSwitch(checked = preferIpv4)
                    }
                    HorizontalDivider(color = salt.subtleBorder)
                    SettingsParamSlider(
                        label = "连接超时",
                        valueLabel = "$connectTimeout 秒",
                        value = connectTimeout.toFloat(),
                        valueRange = NetworkSettings.SLIDER_MIN_CONNECT_TIMEOUT_SECONDS.toFloat()..NetworkSettings.SLIDER_MAX_CONNECT_TIMEOUT_SECONDS.toFloat(),
                        step = 1f,
                        inputUnit = "秒",
                        inputDecimals = 0,
                        inputMin = NetworkSettings.MIN_CONNECT_TIMEOUT_SECONDS.toFloat(),
                        inputMax = NetworkSettings.MAX_CONNECT_TIMEOUT_SECONDS.toFloat(),
                        onValueChange = { connectTimeout = it.roundToInt().coerceIn(NetworkSettings.MIN_CONNECT_TIMEOUT_SECONDS, NetworkSettings.MAX_CONNECT_TIMEOUT_SECONDS) },
                    )
                    SettingsParamSlider(
                        label = "失败自动重试次数",
                        valueLabel = "$retryCount 次",
                        value = retryCount.toFloat(),
                        valueRange = 0f..NetworkSettings.SLIDER_MAX_RETRY_COUNT.toFloat(),
                        step = 1f,
                        inputUnit = "次",
                        inputDecimals = 0,
                        inputMin = 0f,
                        inputMax = NetworkSettings.MAX_RETRY_COUNT.toFloat(),
                        onValueChange = { retryCount = it.roundToInt().coerceIn(0, NetworkSettings.MAX_RETRY_COUNT) },
                    )
                }
            }
        }

        Column {
            SaltSectionTitle("单平台独立代理覆盖")
            SaltCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "可为 Instagram、Pixiv 等敏感平台单独绑定干净住宅代理，或填 direct 强制直连。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box {
                            val currentLabel = NetworkSettings.configurablePlatforms
                                .firstOrNull { it.first == selectedOverridePlatform }?.second ?: selectedOverridePlatform
                            SaltOutlinedButton(
                                onClick = { overrideMenuExpanded = true },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                shape = RoundedCornerShape(10.dp),
                            ) { SaltAnimatedButtonText(currentLabel) }
                            SaltDropdownMenu(expanded = overrideMenuExpanded, onDismissRequest = { overrideMenuExpanded = false }) {
                                for ((key, label) in NetworkSettings.configurablePlatforms) {
                                    SaltDropdownMenuItem(
                                        text = label,
                                        selected = key == selectedOverridePlatform,
                                        onClick = {
                                            selectedOverridePlatform = key
                                            overrideMenuExpanded = false
                                        },
                                    )
                                }
                            }
                        }
                        SaltOutlinedButton(
                            onClick = {
                                overrideInput = NetworkSettings.DIRECT_OVERRIDE_VALUE
                                showError = false
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("填直连") }
                        Spacer(Modifier.weight(1f))
                        SaltButton(
                            onClick = {
                                try {
                                    val normalized = NetworkSettings.validatePlatformProxyValue(overrideInput)
                                    platformProxies = platformProxies.toMutableMap().apply {
                                        if (normalized.isEmpty()) remove(selectedOverridePlatform)
                                        else put(selectedOverridePlatform, normalized)
                                    }
                                    overrideInput = ""
                                    showError = false
                                } catch (e: IllegalArgumentException) {
                                    error = e.message ?: "代理地址格式无效。"
                                    showError = true
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("添加") }
                    }
                    OutlinedTextField(
                        value = overrideInput,
                        onValueChange = {
                            overrideInput = it
                            showError = false
                        },
                        modifier = Modifier.fillMaxWidth().saltTrackFocusedInput(),
                        label = { Text("独立代理地址或 direct") },
                        placeholder = { Text("http://user:pass@host:port 或 direct") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                    )
                    AnimatedContent(
                        targetState = platformProxies.isEmpty(),
                        transitionSpec = {
                            fadeIn(tween(180)) togetherWith fadeOut(tween(130))
                        },
                        label = "platformProxyOverridesState",
                    ) { empty ->
                        if (empty) {
                            Text(
                                "当前未配置单平台独立代理覆盖。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        } else {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f)),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                for ((key, label) in NetworkSettings.configurablePlatforms) {
                                    val raw = platformProxies[key]
                                    AnimatedVisibility(
                                        visible = raw != null,
                                        enter = expandVertically(spring(dampingRatio = 0.86f, stiffness = 420f)) + fadeIn(tween(170)),
                                        exit = shrinkVertically(spring(dampingRatio = 0.90f, stiffness = 460f)) + fadeOut(tween(130)),
                                    ) {
                                        if (raw != null) {
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                color = salt.subCard,
                                                border = BorderStroke(1.dp, salt.subtleBorder),
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                                    Text(
                                                        NetworkSettings.maskProxyAddress(raw),
                                                        modifier = Modifier.weight(1f),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = colors.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    SaltOutlinedButton(
                                                        onClick = { platformProxies = platformProxies - key },
                                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                        shape = RoundedCornerShape(8.dp),
                                                    ) { Text("移除") }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Column {
            SaltSectionTitle("代理预设档位")
            SaltCard {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = presetNameInput,
                            onValueChange = {
                                presetNameInput = it
                                showError = false
                            },
                            modifier = Modifier.weight(1f).saltTrackFocusedInput(),
                            placeholder = { Text("输入预设名") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                        )
                        SaltButton(
                            onClick = {
                                val name = presetNameInput.trim()
                                if (name.isEmpty() || name.length > 40) {
                                    error = "请输入 1 到 40 个字符的预设名称。"
                                    showError = true
                                    return@SaltButton
                                }
                                val validated = buildValidated() ?: return@SaltButton
                                val nextPreset = ProxyPreset(
                                    name = name,
                                    mode = validated.mode,
                                    proxyAddress = validated.proxyAddress,
                                    routingMode = validated.routingMode,
                                    neteaseRealIp = validated.neteaseRealIp,
                                )
                                val updated = presets.toMutableList()
                                val idx = updated.indexOfFirst { it.name.equals(name, ignoreCase = true) }
                                if (idx >= 0) updated[idx] = nextPreset
                                else if (updated.size >= NetworkSettings.MAX_PRESETS) {
                                    error = "最多保存 ${NetworkSettings.MAX_PRESETS} 组预设档位。"
                                    showError = true
                                    return@SaltButton
                                } else updated += nextPreset
                                presets = updated
                                presetNameInput = ""
                                showError = false
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("存为预设") }
                    }
                    if (presets.isEmpty()) {
                        Text(
                            "尚未保存预设档位，输入名称后可将当前代理方案存为快捷档位。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (preset in presets) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = salt.subCard,
                                    border = BorderStroke(1.dp, salt.subtleBorder),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(preset.name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                            val desc = when (preset.mode) {
                                                ProxyMode.Custom -> NetworkSettings.maskProxyAddress(preset.proxyAddress)
                                                ProxyMode.Disabled -> "关闭代理"
                                                ProxyMode.System -> "跟随系统"
                                            } + if (preset.routingMode == ProxyRoutingMode.OverseasOnly) " | 仅海外走代理" else ""
                                            Text(
                                                desc,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        SaltOutlinedButton(
                                            onClick = {
                                                mode = preset.mode
                                                if (preset.proxyAddress.isNotEmpty()) address = preset.proxyAddress
                                                routingMode = preset.routingMode
                                                realIp = preset.neteaseRealIp
                                                showError = false
                                                val applied = runCatching {
                                                    NetworkSettings.validate(
                                                        mode = preset.mode,
                                                        address = if (preset.mode == ProxyMode.Custom) preset.proxyAddress else address,
                                                        realIp = preset.neteaseRealIp,
                                                        routingMode = preset.routingMode,
                                                        platformProxies = platformProxies,
                                                        preferIpv4 = preferIpv4,
                                                        connectTimeoutSeconds = connectTimeout,
                                                        retryCount = retryCount,
                                                        presets = presets,
                                                    )
                                                }.getOrNull()
                                                if (applied != null) onSave(applied)
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            shape = RoundedCornerShape(8.dp),
                                        ) { Text("应用") }
                                        SaltOutlinedButton(
                                            onClick = { presets = presets.filterNot { it.name.equals(preset.name, ignoreCase = true) } },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            shape = RoundedCornerShape(8.dp),
                                        ) { Text("删除") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Column {
            SaltSectionTitle("检测与保存")
            SaltCard {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AnimatedVisibility(
                        visible = showError,
                        enter = expandVertically(spring(dampingRatio = 0.88f, stiffness = 420f)) + fadeIn(tween(180, easing = FastOutSlowInEasing)),
                        exit = shrinkVertically(spring(dampingRatio = 0.92f, stiffness = 460f)) + fadeOut(tween(140, easing = FastOutSlowInEasing)),
                    ) {
                        Text(
                            error,
                            color = colors.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    SaltButtonRow(
                        first = { mod ->
                            SaltOutlinedButton(
                                onClick = {
                                    val validated = buildValidated() ?: return@SaltOutlinedButton
                                    focusManager.clearFocus()
                                    probing = true
                                    probeSummary = "正在并行检测 7 个主要平台的连通性与延迟..."
                                    scope.launch {
                                        try {
                                            val results = NetworkProbe.probeAll(validated)
                                            probeResults = results
                                            val okCount = results.count { it.status == NetworkProbeStatus.Reachable }
                                            probeSummary = "检测完成：$okCount/${results.size} 个平台直通可达"
                                        } finally {
                                            probing = false
                                        }
                                    }
                                },
                                modifier = mod,
                                enabled = !probing,
                                shape = RoundedCornerShape(12.dp),
                            ) { SaltAnimatedButtonText(if (probing) "检测中..." else "检测连通性") }
                        },
                        second = { mod ->
                            SaltButton(
                                onClick = {
                                    val validated = buildValidated() ?: return@SaltButton
                                    focusManager.clearFocus()
                                    onSave(validated)
                                },
                                modifier = mod,
                                shape = RoundedCornerShape(12.dp),
                            ) { Text("保存网络设置") }
                        },
                    )
                    if (probeSummary.isNotEmpty()) {
                        Text(probeSummary, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    if (probeResults.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = salt.subCard,
                            border = BorderStroke(1.dp, salt.subtleBorder),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (r in probeResults) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            r.platformLabel,
                                            modifier = Modifier.width(74.dp),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            r.routeLabel,
                                            modifier = Modifier.width(64.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                        val statusColor = when (r.status) {
                                            NetworkProbeStatus.Reachable -> if (salt.isDark) Color(0xFF4ADE80) else Color(0xFF15803D)
                                            NetworkProbeStatus.Restricted -> if (salt.isDark) Color(0xFFFBBF24) else Color(0xFFB45309)
                                            NetworkProbeStatus.Timeout, NetworkProbeStatus.Failed -> colors.error
                                        }
                                        val prefix = when (r.status) {
                                            NetworkProbeStatus.Reachable -> "可达 "
                                            NetworkProbeStatus.Restricted -> "受限 "
                                            NetworkProbeStatus.Timeout -> "超时 "
                                            NetworkProbeStatus.Failed -> "失败 "
                                        }
                                        Text(
                                            prefix + r.detail,
                                            modifier = Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = statusColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AnimatedThemeModeIcon(isDark: Boolean) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    // Single continuous spring progress [0f = Sun, 1f = Moon] so rapid toggles interrupt with velocity preserved.
    val darkProgress by animateFloatAsState(
        targetValue = if (isDark) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.70f, stiffness = 360f),
        label = "themeModeIconProgress",
    )
    val t = darkProgress.coerceIn(0f, 1f)
    val sunAlpha = (1f - t * 1.45f).coerceIn(0f, 1f)
    val moonAlpha = ((t - 0.30f) / 0.70f).coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(salt.subCard),
        contentAlignment = Alignment.Center,
    ) {
        if (sunAlpha > 0.005f) {
            Icon(
                painter = painterResource(R.drawable.ic_light_mode),
                contentDescription = null,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer {
                        alpha = sunAlpha
                        val s = 1f - 0.35f * t
                        scaleX = s
                        scaleY = s
                        rotationZ = 90f * t
                    },
                tint = colors.onSurfaceVariant,
            )
        }
        if (moonAlpha > 0.005f) {
            Icon(
                painter = painterResource(R.drawable.ic_dark_mode),
                contentDescription = null,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer {
                        alpha = moonAlpha
                        val s = 0.65f + 0.35f * t
                        scaleX = s
                        scaleY = s
                        rotationZ = -90f * (1f - t)
                    },
                tint = colors.onSurfaceVariant,
            )
        }
    }
}

internal fun NetworkSettings.importPreview(current: NetworkSettings): String? {
    if (mode == current.mode && proxyAddress == current.proxyAddress && neteaseRealIp == current.neteaseRealIp) return null
    return buildString {
        append("代理模式  ").append(mode.label())
        append(if (mode == ProxyMode.Custom) "\n代理地址  " else "\n已存代理地址  ")
        append(proxyAddress.ifBlank { "无" })
        if (neteaseRealIp != current.neteaseRealIp) append("\n网易云地区 IP  ").append(neteaseRealIp.ifBlank { "无" })
    }
}

private fun ProxyMode.label(): String = when (this) {
    ProxyMode.System -> "跟随系统"
    ProxyMode.Disabled -> "关闭代理"
    ProxyMode.Custom -> "自定义代理"
}

private fun ProxyRoutingMode.label(): String = when (this) {
    ProxyRoutingMode.All -> "全部走代理"
    ProxyRoutingMode.OverseasOnly -> "仅海外走代理"
}

@Composable
private fun DownloadPerformanceControls(
    settings: DownloadPerformanceSettings,
    onConcurrentDownloadsChange: (Int) -> Unit,
    onDownloadThreadsChange: (Int) -> Unit,
    onTaskSpeedLimitChange: (Int) -> Unit,
) {
    var rateText by rememberSaveable { mutableStateOf(settings.taskSpeedLimitKbPerSecond.toString()) }
    var rateFocused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(settings.taskSpeedLimitKbPerSecond, rateFocused) {
        if (!rateFocused) rateText = settings.taskSpeedLimitKbPerSecond.toString()
    }
    val invalidRate = rateText.isNotEmpty() && rateText.toIntOrNull() == null

    SaltCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("同时下载数量", style = MaterialTheme.typography.titleMedium)
            SaltSegmentedControl(
                options = (1..4).map { it.toString() to it.toString() },
                selectedValue = settings.concurrentDownloads.toString(),
                onSelect = { onConcurrentDownloadsChange(it.toInt()) },
                modifier = Modifier.fillMaxWidth(),
            )
            SaltInsetDivider()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("单任务分片线程数", style = MaterialTheme.typography.titleMedium)
                Text(
                    "大文件多线程分片加速，默认 4 线程",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            SaltSegmentedControl(
                options = listOf("1" to "1 线程", "2" to "2 线程", "4" to "4 线程", "6" to "6 线程"),
                selectedValue = settings.downloadThreadsPerTask.toString(),
                onSelect = { onDownloadThreadsChange(it.toInt()) },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = rateText,
                onValueChange = { value ->
                    if (value.length <= 10 && value.all { it in '0'..'9' }) {
                        rateText = value
                        (if (value.isEmpty()) 0 else value.toIntOrNull())?.let(onTaskSpeedLimitChange)
                    }
                },
                modifier = Modifier.fillMaxWidth().saltTrackFocusedInput().onFocusChanged { rateFocused = it.isFocused },
                label = { Text("单任务限速") },
                supportingText = { Text(if (invalidRate) "请输入 0–2147483647 的整数" else "KB/s，0 表示不限速") },
                isError = invalidRate,
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
            )
        }
    }
}

@Composable
private fun SettingsSubHeader(
    title: String,
    onBack: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SaltIconButton(onClick = onBack, modifier = Modifier.size(38.dp)) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_back),
                contentDescription = "返回设置",
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

@Composable
private fun SettingsOverviewEntry(
    @DrawableRes iconRes: Int,
    title: String,
    subtitle: String?,
    badgeText: String? = null,
    badgeTone: BadgeTone = BadgeTone.Accent,
    onClick: () -> Unit,
) {
    SaltItemRow(
        iconRes = iconRes,
        title = title,
        subtitle = subtitle,
        onClick = onClick,
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SaltAnimatedAction(
                    visible = badgeText != null,
                    endSpacing = 8.dp,
                ) {
                    if (badgeText != null) {
                        SaltStatusBadge(badgeText, badgeTone)
                    }
                }
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
private fun SubPageMotionSettings(
    style: String,
    durationMs: Int,
    damping: Float,
    intensity: Float,
    preciseSliderStep: Boolean,
    onStyleChange: (String) -> Unit,
    onDurationChange: (Int) -> Unit,
    onDampingChange: (Float) -> Unit,
    onIntensityChange: (Float) -> Unit,
    onReset: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsMotionHeader(
        title = "二级页面切换动画",
        options = listOf(
            SubPageAnimationSettings.SLIDE to "横向滑移",
            SubPageAnimationSettings.SCALE_FADE to "缩放淡入",
            SubPageAnimationSettings.FADE to "柔和淡入",
        ),
        selectedValue = style,
        onSelect = onStyleChange,
    )
    SettingsParamExpander(
        title = "高级参数微调",
        expanded = expanded,
        onClick = { expanded = !expanded },
        summary = "${durationMs}ms  柔和度 ${String.format(Locale.US, "%.2f", damping)}  ${String.format(Locale.US, "%.1fx", intensity)}",
    )
    SettingsMotionParamPanel(expanded = expanded, onReset = onReset) {
        val durationRange = SubPageAnimationSettings.DURATION_RANGE
        val dampingRange = SubPageAnimationSettings.DAMPING_RANGE
        val intensityRange = SubPageAnimationSettings.INTENSITY_RANGE
        SettingsParamSlider(
            label = "动画时长",
            valueLabel = "$durationMs ms",
            value = durationMs.toFloat(),
            valueRange = durationRange.first.toFloat()..durationRange.last.toFloat(),
            step = if (preciseSliderStep) 1f else SubPageAnimationSettings.DURATION_STEP_MS.toFloat(),
            inputUnit = "ms",
            inputDecimals = 0,
            onValueChange = { onDurationChange(SubPageAnimationSettings.normalizeDurationMs(it.roundToInt())) },
        )
        val dampingHint = when {
            damping >= 0.96f -> "顺滑"
            damping <= 0.80f -> "弹性"
            else -> "柔和"
        }
        SettingsParamSlider(
            label = "柔和度",
            valueLabel = "${String.format(Locale.US, "%.2f", damping)} $dampingHint",
            value = damping,
            valueRange = dampingRange,
            step = if (preciseSliderStep) 0.01f else 0.02f,
            inputDecimals = 2,
            onValueChange = { onDampingChange(SubPageAnimationSettings.normalizeDamping(it)) },
        )
        SettingsParamSlider(
            label = "动效幅度",
            valueLabel = String.format(Locale.US, "%.1fx", intensity),
            value = intensity,
            valueRange = intensityRange,
            step = 0.1f,
            inputUnit = "x",
            inputDecimals = 1,
            onValueChange = { onIntensityChange(SubPageAnimationSettings.normalizeIntensity(it)) },
        )
    }
}

@Composable
private fun SettingsMotionHeader(
    title: String,
    options: List<Pair<String, String>>,
    selectedValue: String,
    onSelect: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SaltLeadingIconBox(iconRes = R.drawable.ic_page_transition)
            Text(title, style = MaterialTheme.typography.titleMedium)
        }
        SaltSegmentedControl(options = options, selectedValue = selectedValue, onSelect = onSelect)
    }
}

@Composable
private fun DanmakuStylePreviewCard(style: DanmakuStyleSettings) {
    val accent = MaterialTheme.colorScheme.primary
    val sampleComments = remember { DanmakuLayoutEngine.samplePreviewComments() }
    val previewSource = remember(sampleComments, style.showSourceBvidIntro, style.includeAdvancedDanmaku) {
        DanmakuLayoutEngine.withSampleAdvancedPreview(
            DanmakuLayoutEngine.withSourceBvidIntro(sampleComments, DanmakuLayoutEngine.SAMPLE_PREVIEW_BVID, style),
            style,
        )
    }
    val placed = remember(style, previewSource) { DanmakuLayoutEngine.layout(previewSource, 1920, 1080, style) }
    val strokePaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.style = android.graphics.Paint.Style.STROKE
            strokeJoin = android.graphics.Paint.Join.ROUND
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
    }
    val fillPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.style = android.graphics.Paint.Style.FILL
        }
    }
    val boldTypeface = remember { android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD) }
    val normalTypeface = remember { android.graphics.Typeface.DEFAULT }
    val scratchPath = remember { android.graphics.Path() }
    val scratchMatrix = remember { android.graphics.Matrix() }
    val fontMetrics = remember { android.graphics.Paint.FontMetrics() }
    val previewCamera = remember { android.graphics.Camera() }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(14.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF1A1E2E), Color(0xFF28223A), Color(0xFF141824)),
                ),
            )
            .border(1.dp, saltColors().subtleBorder, RoundedCornerShape(14.dp)),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val scaleX = size.width / 1920f
            val scaleY = size.height / 1080f
            val scale = minOf(scaleX, scaleY)
            // Subtle display-area limit line
            if (style.displayAreaRatio < 0.99f) {
                val limitY = size.height * style.displayAreaRatio
                drawLine(
                    color = accent.copy(alpha = 0.45f),
                    start = androidx.compose.ui.geometry.Offset(0f, limitY),
                    end = androidx.compose.ui.geometry.Offset(size.width, limitY),
                    strokeWidth = 1.2.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                )
            }
            val previewTimeMs = 2600
            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                for (item in placed) {
                    val x: Float
                    val y: Float
                    if (item.isAdvanced) {
                        val (px, py) = item.currentPosition(previewTimeMs)
                        x = px * scaleX
                        y = py * scaleY
                    } else {
                        x = if (item.isFixed) {
                            item.startX * scaleX
                        } else {
                            ((item.currentX(previewTimeMs) + 1920f) % 1920f - item.widthPx * 0.25f) * scaleX
                        }
                        y = item.topY * scaleY
                    }
                    AndroidGpuDanmakuBurner.drawDanmakuItem(
                        canvas = native,
                        item = item,
                        x = x,
                        topY = y,
                        fontPx = item.fontPx * scale,
                        outlinePx = item.outlinePx * scale,
                        strokePaint = strokePaint,
                        fillPaint = fillPaint,
                        boldTypeface = boldTypeface,
                        normalTypeface = normalTypeface,
                        scratchPath = scratchPath,
                        scratchMatrix = scratchMatrix,
                        fontMetrics = fontMetrics,
                        opacityOverride = item.currentOpacity(previewTimeMs),
                        camera = previewCamera,
                    )
                }
            }
        }
        val basePlacedCount = placed.count { !it.isAdvanced && it.text != "原视频：${DanmakuLayoutEngine.SAMPLE_PREVIEW_BVID}" }
        Text(
            text = if (style.includeAdvancedDanmaku) {
                "实时预览 16:9  $basePlacedCount/${sampleComments.size} 条 + 高级"
            } else {
                "实时预览 16:9  $basePlacedCount/${sampleComments.size} 条"
            },
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.62f),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(horizontal = 8.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun SettingsParamExpander(
    title: String,
    expanded: Boolean,
    onClick: () -> Unit,
    summary: String? = null,
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        label = "settingsParamChevron",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            if (summary != null) {
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = if (expanded) "收起" else "展开",
            modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = chevronRotation },
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SettingsMotionParamPanel(
    expanded: Boolean,
    onReset: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    SaltSettingsSubpanel(expanded = expanded) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            content()
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                SaltTextButton(
                    onClick = onReset,
                    compact = true,
                ) {
                    Text("恢复默认", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun SettingsParamSlider(
    label: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    step: Float = 0f,
    inputUnit: String = "",
    inputScale: Float = 1f,
    inputOffset: Float = 0f,
    inputDecimals: Int = 0,
    inputMin: Float = valueRange.start,
    inputMax: Float = valueRange.endInclusive,
    onValueChange: (Float) -> Unit,
) {
    val salt = saltColors()
    val haptics = LocalAppHaptics.current
    var dialogOpen by remember { mutableStateOf(false) }

    fun formatDisplayNum(v: Float): String {
        val disp = (v - inputOffset) * inputScale
        return if (inputDecimals <= 0) {
            disp.roundToInt().toString()
        } else {
            String.format(Locale.US, "%.${inputDecimals}f", disp)
        }
    }

    if (dialogOpen) {
        var draft by remember(value) { mutableStateOf(formatDisplayNum(value)) }
        var errorText by remember { mutableStateOf<String?>(null) }
        val minDisp = (inputMin - inputOffset) * inputScale
        val maxDisp = (inputMax - inputOffset) * inputScale
        val unitSuffix = if (inputUnit.isNotEmpty()) " $inputUnit" else ""
        val rangeHint = "${formatDisplayNum(inputMin)} – ${formatDisplayNum(inputMax)}$unitSuffix"

        SaltDialog(
            onDismissRequest = { dialogOpen = false },
            title = { Text("调整 $label") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = rangeHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { raw ->
                            val filtered = raw.filter { it in '0'..'9' || (inputDecimals > 0 && it == '.') }
                            if (filtered.length <= 10) {
                                draft = filtered
                                errorText = null
                            }
                        },
                        modifier = Modifier.fillMaxWidth().saltTrackFocusedInput(),
                        singleLine = true,
                        isError = errorText != null,
                        suffix = if (inputUnit.isNotEmpty()) ({ Text(inputUnit) }) else null,
                        supportingText = errorText?.let { err -> { Text(err) } },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (inputDecimals > 0) KeyboardType.Decimal else KeyboardType.Number,
                            imeAction = ImeAction.Done,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    )
                }
            },
            confirmButton = {
                SaltTextButton(onClick = {
                    val parsed = draft.trim().toFloatOrNull()
                    val eps = 0.0005f
                    if (parsed == null || parsed < minDisp - eps || parsed > maxDisp + eps) {
                        errorText = "请输入 $rangeHint 内的有效数值"
                        haptics.perform(AppHapticKind.Reject)
                    } else {
                        val target = (parsed / inputScale + inputOffset).coerceIn(inputMin, inputMax)
                        haptics.perform(AppHapticKind.Confirm)
                        dismissWithAnimation {
                            dialogOpen = false
                            onValueChange(target)
                        }
                    }
                }) { Text("确定") }
            },
            dismissButton = {
                SaltTextButton(onClick = { dismissWithAnimation { dialogOpen = false } }) { Text("取消") }
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(salt.accentSoftBg)
                    .clickable(role = Role.Button) {
                        haptics.perform(AppHapticKind.SubtleTick)
                        dialogOpen = true
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = valueLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = salt.accentSoftFg,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        SaltSmoothSlider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            valueRange = valueRange,
            step = step,
            onValueChange = onValueChange,
        )
    }
}

@Composable
private fun CustomAccentColorDialog(
    currentAccent: String,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
) {
    val supportsDynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val initialDynamic = supportsDynamic && currentAccent == AccentPreset.Dynamic.key
    val initialRgb = AccentPreset.parseCustomRgb(currentAccent)
        ?: when (AccentPreset.fromKey(currentAccent)) {
            AccentPreset.Blue -> 0x0090FF
            AccentPreset.Jade -> 0x29A383
            AccentPreset.Amber -> 0xF5A623
            else -> 0xFB7299
        }
    val initialHsl = remember(initialRgb) { CustomAccentGenerator.rgbToHsl(initialRgb) }
    var useDynamic by remember { mutableStateOf(initialDynamic) }
    var hue by remember { mutableFloatStateOf(initialHsl[0]) }
    var sat by remember { mutableFloatStateOf(initialHsl[1].coerceIn(0.15f, 1.0f)) }
    var light by remember { mutableFloatStateOf(initialHsl[2].coerceIn(0.25f, 0.72f)) }
    val currentRgb = remember(hue, sat, light) { CustomAccentGenerator.hslToRgb(hue, sat, light) }
    var hexText by remember { mutableStateOf(String.format(Locale.US, "%06X", initialRgb)) }
    var hexError by remember { mutableStateOf<String?>(null) }
    val haptics = LocalAppHaptics.current

    fun syncHexFromSliders(h: Float, s: Float, l: Float) {
        val rgb = CustomAccentGenerator.hslToRgb(h, s, l)
        hexText = String.format(Locale.US, "%06X", rgb)
        hexError = null
    }

    SaltDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义主题色") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (supportsDynamic) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                haptics.perform(AppHapticKind.Toggle)
                                useDynamic = !useDynamic
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("动态取色", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "跟随系统壁纸 Material You 配色",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        SaltSwitch(checked = useDynamic)
                    }
                }

                AnimatedVisibility(
                    visible = !useDynamic,
                    enter = expandVertically(
                        animationSpec = spring(dampingRatio = 1.0f, stiffness = 420f),
                        expandFrom = Alignment.Top,
                    ) + fadeIn(tween(180, easing = FastOutSlowInEasing)),
                    exit = shrinkVertically(
                        animationSpec = spring(dampingRatio = 1.0f, stiffness = 460f),
                        shrinkTowards = Alignment.Top,
                    ) + fadeOut(tween(120, easing = FastOutSlowInEasing)),
                ) {
                    val previewColor = Color(0xFF000000 or currentRgb.toLong())
                    val onPreview = CustomAccentGenerator.contrastOnColor(previewColor)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = if (supportsDynamic) 10.dp else 0.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(previewColor),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "#${String.format(Locale.US, "%06X", currentRgb)}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = onPreview,
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("色相", style = MaterialTheme.typography.labelMedium)
                                Text("${hue.roundToInt()}°", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            SaltSmoothSlider(
                                value = hue,
                                valueRange = 0f..360f,
                                step = 1f,
                                onValueChange = { next ->
                                    hue = next.coerceIn(0f, 360f)
                                    syncHexFromSliders(hue, sat, light)
                                },
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("饱和度", style = MaterialTheme.typography.labelMedium)
                                Text("${(sat * 100f).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            SaltSmoothSlider(
                                value = sat,
                                valueRange = 0.15f..1.0f,
                                step = 0.01f,
                                onValueChange = { next ->
                                    sat = next.coerceIn(0.15f, 1.0f)
                                    syncHexFromSliders(hue, sat, light)
                                },
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("亮度", style = MaterialTheme.typography.labelMedium)
                                Text("${(light * 100f).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            SaltSmoothSlider(
                                value = light,
                                valueRange = 0.25f..0.72f,
                                step = 0.01f,
                                onValueChange = { next ->
                                    light = next.coerceIn(0.25f, 0.72f)
                                    syncHexFromSliders(hue, sat, light)
                                },
                            )
                        }

                        OutlinedTextField(
                            value = hexText,
                            onValueChange = { raw ->
                                val clean = raw.uppercase(Locale.US).filter { it in '0'..'9' || it in 'A'..'F' }.take(6)
                                hexText = clean
                                if (clean.length == 6) {
                                    val parsed = clean.toIntOrNull(16)
                                    if (parsed != null) {
                                        val hsl = CustomAccentGenerator.rgbToHsl(parsed)
                                        hue = hsl[0]
                                        sat = hsl[1].coerceIn(0.15f, 1.0f)
                                        light = hsl[2].coerceIn(0.25f, 0.72f)
                                        hexError = null
                                    } else {
                                        hexError = "请输入 6 位十六进制色值"
                                    }
                                } else {
                                    hexError = null
                                }
                            },
                            modifier = Modifier.fillMaxWidth().saltTrackFocusedInput(),
                            prefix = { Text("#") },
                            label = { Text("HEX 色值") },
                            singleLine = true,
                            isError = hexError != null,
                            supportingText = hexError?.let { err -> { Text(err) } },
                            shape = RoundedCornerShape(12.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            SaltTextButton(onClick = {
                if (useDynamic) {
                    haptics.perform(AppHapticKind.Confirm)
                    dismissWithAnimation { onApply(AccentPreset.Dynamic.key) }
                } else {
                    val parsed = hexText.takeIf { it.length == 6 }?.toIntOrNull(16) ?: currentRgb
                    haptics.perform(AppHapticKind.Confirm)
                    dismissWithAnimation { onApply(AccentPreset.formatCustomKey(parsed)) }
                }
            }) { Text("应用") }
        },
        dismissButton = {
            SaltTextButton(onClick = { dismissWithAnimation(onDismiss) }) { Text("取消") }
        },
    )
}
