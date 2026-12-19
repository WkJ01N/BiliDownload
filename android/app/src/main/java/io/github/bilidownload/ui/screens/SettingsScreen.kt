package io.github.bilidownload.ui.screens

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.bilidownload.*
import io.github.bilidownload.R
import io.github.bilidownload.ui.components.*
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
    componentState: ComponentState,
    legacyComponents: List<LegacyComponent>,
    theme: String,
    accent: String,
    listDensity: String,
    showSettingsDescriptions: Boolean,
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
    expandRelated: Boolean,
    detectClipboard: Boolean,
    autoJumpQueueOnDownload: Boolean,
    autoJumpCompletedOnFinish: Boolean,
    quickFabEnabled: Boolean,
    quickFabPosition: String,
    xGrouped: Boolean,
    autoCollectionDirectory: Boolean,
    saveNeteaseLyrics: Boolean,
    embedNeteaseLyrics: Boolean,
    downloadVideoSubtitles: Boolean,
    biliDanmakuFormat: BiliDanmakuFormat,
    downloadPerformance: DownloadPerformanceSettings,
    networkSettings: NetworkSettings,
    directory: String?,
    namingDraft: String,
    onLogin: () -> Unit,
    onLogout: () -> Unit,
    onLoginYoutube: () -> Unit,
    onImportYoutubeCookies: () -> Unit,
    onClearYoutubeSession: () -> Unit,
    onLoginX: () -> Unit,
    onImportXCookies: () -> Unit,
    onClearXSession: () -> Unit,
    onLoginNetease: () -> Unit = {},
    onImportNeteaseCookies: () -> Unit = {},
    onClearNeteaseSession: () -> Unit = {},
    onOpenComponentDialog: () -> Unit,
    onUninstallLegacy: (LegacyComponent) -> Unit,
    onThemeChange: (String) -> Unit,
    onAccentChange: (String) -> Unit,
    onListDensityChange: (String) -> Unit,
    onShowSettingsDescriptionsChange: (Boolean) -> Unit,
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
    onResetNavAnim: () -> Unit,
    onExpandChange: (Boolean) -> Unit,
    onDetectChange: (Boolean) -> Unit,
    onAutoJumpQueueOnDownloadChange: (Boolean) -> Unit,
    onAutoJumpCompletedOnFinishChange: (Boolean) -> Unit,
    onQuickFabEnabledChange: (Boolean) -> Unit,
    onQuickFabPositionChange: (String) -> Unit,
    onXGroupedChange: (Boolean) -> Unit,
    onAutoCollectionDirectoryChange: (Boolean) -> Unit,
    onSaveNeteaseLyricsChange: (Boolean) -> Unit,
    onEmbedNeteaseLyricsChange: (Boolean) -> Unit,
    onDownloadVideoSubtitlesChange: (Boolean) -> Unit,
    onBiliDanmakuFormatChange: (BiliDanmakuFormat) -> Unit,
    onConcurrentDownloadsChange: (Int) -> Unit,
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
) {
    var showNamingVariables by rememberSaveable { mutableStateOf(false) }
    var namingPreviewSample by rememberSaveable { mutableStateOf("video") }
    var showPageAnimParams by rememberSaveable { mutableStateOf(false) }
    var showNavAnimParams by rememberSaveable { mutableStateOf(false) }
    var ytMenuOpen by remember { mutableStateOf(false) }
    var xMenuOpen by remember { mutableStateOf(false) }
    var neteaseMenuOpen by remember { mutableStateOf(false) }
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

    BackHandler(enabled = subPage != "Overview") {
        onSubPageChange("Overview")
    }

    AnimatedContent(
        targetState = subPage,
        transitionSpec = {
            val forward = targetState != "Overview"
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
            "Accounts" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "accounts_header", contentType = "sub_header") { SettingsSubHeader("账号与平台会话", onBack = { onSubPageChange("Overview") }) }
                item(key = "accounts_card", contentType = "card") {
                    SaltCard {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            SaltLeadingIconBox(
                                iconRes = R.drawable.ic_account,
                                tint = saltColors().accentSoftFg,
                                containerColor = saltColors().accentSoftBg,
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text("Bilibili 账号", style = MaterialTheme.typography.titleMedium)
                                    SaltStatusBadge("B 站", BadgeTone.Accent)
                                }
                                Text(
                                    account.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            AnimatedContent(
                                targetState = account.loggedIn,
                                transitionSpec = {
                                    (scaleIn(initialScale = 0.86f, animationSpec = spring(dampingRatio = 0.68f, stiffness = 500f)) + fadeIn(tween(160)))
                                        .togetherWith(scaleOut(targetScale = 0.86f, animationSpec = tween(110)) + fadeOut(tween(110)))
                                },
                                label = "biliAuthBtn",
                            ) { loggedIn ->
                                if (!loggedIn) {
                                    SaltButton(onClick = onLogin, shape = RoundedCornerShape(10.dp)) {
                                        Text("登录 B 站")
                                    }
                                } else {
                                    SaltTonalButton(onClick = onLogout, shape = RoundedCornerShape(10.dp)) {
                                        Text("退出登录")
                                    }
                                }
                            }
                        }

                        SaltInsetDivider()

                        SaltItemRow(
                            iconRes = R.drawable.ic_play,
                            title = "YouTube 账号",
                            subtitle = if (ytAccount.loggedIn) "已登录" else "未登录 · 点击登录以访问会员或受限视频",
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
                            iconRes = R.drawable.ic_link,
                            title = "X（Twitter）账号",
                            subtitle = if (xAccount.loggedIn) "已登录" else "未登录 · 点击登录以解析受限或需验证帖子",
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
                            iconRes = R.drawable.ic_play,
                            title = "网易云音乐账号",
                            subtitle = if (neteaseAccount.loggedIn) {
                                "已登录" + (neteaseAccount.username?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "")
                            } else {
                                "未登录 · 点击登录以下载会员、无损或 Hi-Res 音质"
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
                    }
                }
            }

            "Appearance" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "appearance_header", contentType = "sub_header") { SettingsSubHeader("外观与交互动效", onBack = { onSubPageChange("Overview") }) }
                item(key = "appearance_theme", contentType = "card") {
                    SaltSectionTitle("主题与显示")
                    SaltCard {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                SaltLeadingIconBox(iconRes = R.drawable.ic_palette)
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("深浅模式", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "切换浅色、深色或跟随系统设置",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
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
                                    Text(
                                        text = AccentPreset.fromKey(accent).label,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                listOf(AccentPreset.Pink, AccentPreset.Blue, AccentPreset.Jade, AccentPreset.Amber).forEach { preset ->
                                    val selected = accent == preset.key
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
                                                tint = Color.White,
                                            )
                                        }
                                    }
                                }

                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    Spacer(Modifier.weight(1f))
                                    val dynamicSelected = accent == AccentPreset.Dynamic.key
                                    val chipInteraction = remember { MutableInteractionSource() }
                                    FilterChip(
                                        selected = dynamicSelected,
                                        onClick = { onAccentChange(if (dynamicSelected) AccentPreset.Pink.key else AccentPreset.Dynamic.key) },
                                        label = { Text("动态取色") },
                                        shape = RoundedCornerShape(20.dp),
                                        interactionSource = chipInteraction,
                                        modifier = Modifier.saltPressBounce(chipInteraction, pressedScale = 0.93f, pressedAlpha = 0.85f),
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
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("列表显示密度", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "调整下载队列与已完成卡片高度与信息密度",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            SaltSegmentedControl(
                                options = listOf("Compact" to "紧凑", "Standard" to "标准", "Comfortable" to "宽松"),
                                selectedValue = listDensity,
                                onSelect = onListDensityChange,
                            )
                        }

                        SaltInsetDivider()

                        SaltSwitchRow(
                            iconRes = R.drawable.ic_info,
                            title = "显示设置主页说明",
                            subtitle = "关闭后设置主页切换为极简单行样式",
                            checked = showSettingsDescriptions,
                            onCheckedChange = onShowSettingsDescriptionsChange,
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
                            summary = "${pageAnimDurationMs}ms · 阻尼 ${String.format(Locale.US, "%.2f", pageAnimDamping)} · ${String.format(Locale.US, "%.1fx", pageAnimIntensity)}",
                        )
                        SettingsMotionParamPanel(expanded = showPageAnimParams, onReset = onResetPageAnim) {
                            SettingsParamSlider(
                                label = "动画时长",
                                valueLabel = "$pageAnimDurationMs ms",
                                value = pageAnimDurationMs.toFloat(),
                                valueRange = 200f..520f,
                                onValueChange = { onPageAnimDurationChange(((it / 20f).roundToInt() * 20).coerceIn(200, 520)) },
                            )
                            val hint = when {
                                pageAnimDamping >= 0.96f -> "顺滑"
                                pageAnimDamping <= 0.80f -> "弹性"
                                else -> "柔和"
                            }
                            SettingsParamSlider(
                                label = "弹簧阻尼",
                                valueLabel = "${String.format(Locale.US, "%.2f", pageAnimDamping)} · $hint",
                                value = pageAnimDamping,
                                valueRange = 0.72f..1.00f,
                                onValueChange = { onPageAnimDampingChange((it * 100f).roundToInt() / 100f) },
                            )
                            SettingsParamSlider(
                                label = "动效幅度",
                                valueLabel = String.format(Locale.US, "%.1fx", pageAnimIntensity),
                                value = pageAnimIntensity,
                                valueRange = 0.5f..1.6f,
                                onValueChange = { onPageAnimIntensityChange((it * 10f).roundToInt() / 10f) },
                            )
                        }

                        SaltInsetDivider()

                        SubPageMotionSettings(
                            style = subPageAnimStyle,
                            durationMs = subPageAnimDurationMs,
                            damping = subPageAnimDamping,
                            intensity = subPageAnimIntensity,
                            onStyleChange = onSubPageAnimStyle,
                            onDurationChange = onSubPageAnimDurationMs,
                            onDampingChange = onSubPageAnimDamping,
                            onIntensityChange = onSubPageAnimIntensity,
                            onReset = onResetSubPageAnim,
                        )

                        SaltInsetDivider()

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            SaltSwitchRow(
                                iconRes = R.drawable.ic_palette,
                                title = "悬浮栏实时模糊",
                                subtitle = "关闭后改用渐变玻璃底色以降低 GPU 开销",
                                checked = navRealtimeBlur,
                                onCheckedChange = onNavRealtimeBlur,
                            )
                            SaltInsetDivider()
                        }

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
                            SaltLeadingIconBox(iconRes = R.drawable.ic_settings)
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
                                valueLabel = "${String.format(Locale.US, "%.1f", navFollowSpeed)} · $followHint",
                                value = navFollowSpeed,
                                valueRange = 14f..34f,
                                onValueChange = { onNavFollowSpeedChange(((it * 2f).roundToInt() / 2f).coerceIn(14f, 34f)) },
                            )
                            SettingsParamSlider(
                                label = "Q 弹程度",
                                valueLabel = "${(navBounciness * 100f).roundToInt()}%",
                                value = navBounciness,
                                valueRange = 0f..1f,
                                onValueChange = { onNavBouncinessChange(((it * 50f).roundToInt() / 50f).coerceIn(0f, 1f)) },
                            )
                            SettingsParamSlider(
                                label = "液态形变",
                                valueLabel = String.format(Locale.US, "%.2fx", navLiquidDeform),
                                value = navLiquidDeform,
                                valueRange = 0.3f..2.0f,
                                onValueChange = { onNavLiquidDeformChange(((it * 20f).roundToInt() / 20f).coerceIn(0.3f, 2.0f)) },
                            )
                            SettingsParamSlider(
                                label = "按下放大",
                                valueLabel = if (navDockPressScale <= 1.001f) {
                                    "关闭"
                                } else {
                                    String.format(Locale.US, "+%.1f%%", (navDockPressScale - 1f) * 100f)
                                },
                                value = navDockPressScale,
                                valueRange = 1.00f..1.08f,
                                onValueChange = { onNavDockPressScaleChange(((it * 200f).roundToInt() / 200f).coerceIn(1.00f, 1.08f)) },
                            )
                        }
                    }
                }

                item(key = "appearance_fab", contentType = "card") {
                    SaltSectionTitle("悬浮操作按钮")
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_paste,
                            title = "解析页快捷悬浮按钮",
                            subtitle = "一键依次执行粘贴剪贴板链接、解析与下载",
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
                    }
                }
            }

            "Network" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = pagePadding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "network_header", contentType = "sub_header") {
                    SettingsSubHeader("网络与代理", onBack = { onSubPageChange("Overview") })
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
                item(key = "download_header", contentType = "sub_header") { SettingsSubHeader("下载与存储", onBack = { onSubPageChange("Overview") }) }
                item(key = "download_performance", contentType = "card") {
                    DownloadPerformanceControls(downloadPerformance, onConcurrentDownloadsChange, onTaskSpeedLimitChange)
                }
                item(key = "download_storage", contentType = "card") {
                    SaltSectionTitle("存储位置")
                    SaltCard {
                        SaltItemRow(
                            iconRes = R.drawable.ic_folder,
                            title = "保存位置",
                            subtitle = directory ?: "视频 Movies/BiliDownload · 音频 Music/BiliDownload",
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
                            iconRes = R.drawable.ic_folder,
                            title = "X 按帖子保存到独立文件夹",
                            subtitle = "关闭则按图片、视频、音频和正文类型分类保存",
                            checked = xGrouped,
                            onCheckedChange = onXGroupedChange,
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_folder,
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
                            subtitle = "加入下载队列后自动切换到下载页查看进度",
                            checked = autoJumpQueueOnDownload,
                            onCheckedChange = onAutoJumpQueueOnDownloadChange,
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_complete,
                            title = "下载完成后自动跳转到已完成",
                            subtitle = "停留在下载页且任务全部完成后自动切换到已完成页",
                            checked = autoJumpCompletedOnFinish,
                            onCheckedChange = onAutoJumpCompletedOnFinishChange,
                        )
                    }
                }

                item(key = "download_subtitles", contentType = "card") {
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_download,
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
                                    Text(biliDanmakuFormat.label, modifier = Modifier.weight(1f))
                                    Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null,
                                        modifier = Modifier.size(16.dp).rotate(90f))
                                }
                                SaltDropdownMenu(expanded = danmakuMenuOpen, onDismissRequest = { danmakuMenuOpen = false }) {
                                    for (format in BiliDanmakuFormat.entries) {
                                        if (format == BiliDanmakuFormat.BurnMp4 && format != biliDanmakuFormat) continue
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
                                    "Android 暂不支持烧录，下载时改为 MKV 内嵌弹幕。若设备不支持内嵌，将另存 ASS。导出时保留 Windows 烧录设置。"
                                biliDanmakuFormat == BiliDanmakuFormat.EmbedMkv ->
                                    "输出 MKV，可在支持 ASS 的播放器中开关弹幕。"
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
                    }
                }

                item(key = "download_lyrics", contentType = "card") {
                    SaltSectionTitle("网易云音乐歌词")
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_download,
                            title = "同时保存 .lrc 歌词文件",
                            checked = saveNeteaseLyrics,
                            onCheckedChange = onSaveNeteaseLyricsChange,
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_edit,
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
                                    Text(if (showNamingVariables) "收起命名变量" else "展开并插入命名变量")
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
                                iconRes = R.drawable.ic_folder,
                                title = "导出配置与清单（JSON）",
                                onClick = if (transferringFiles) null else ({ exportMenuOpen = true }),
                            )
                            SaltDropdownMenu(expanded = exportMenuOpen, onDismissRequest = { exportMenuOpen = false }) {
                                SaltDropdownMenuItem(text = "v2 · 包含界面偏好", onClick = {
                                    exportMenuOpen = false
                                    onExportBackup(2)
                                })
                                SaltDropdownMenuItem(text = "v1 · 兼容旧版，不含界面偏好", onClick = {
                                    exportMenuOpen = false
                                    onExportBackup(1)
                                })
                            }
                        }
                        SaltInsetDivider()
                        SaltItemRow(
                            iconRes = R.drawable.ic_download,
                            title = "导入配置与清单",
                            onClick = onImportBackup.takeUnless { transferringFiles },
                        )
                    }
                }

                item(key = "download_behavior", contentType = "card") {
                    SaltSectionTitle("解析与剪贴板行为")
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_play,
                            title = "展开 YouTube 播放列表",
                            subtitle = "链接包含播放列表时展开列表供批量选择",
                            checked = expandRelated,
                            onCheckedChange = onExpandChange,
                        )
                        SaltInsetDivider()
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_clipboard,
                            title = "切回应用时识别剪贴板",
                            subtitle = "回到应用前台时自动提取剪贴板中的可下载链接",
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
                    SaltCard {
                        SaltItemRow(
                            iconRes = R.drawable.ic_info,
                            title = "BiliDownload",
                            subtitle = "Android ${BuildConfig.VERSION_NAME}",
                        )
                        SaltInsetDivider()
                        SaltItemRow(
                            iconRes = R.drawable.ic_link,
                            title = "GitHub 仓库",
                            subtitle = "github.com/WkJ01N/BiliDownload",
                            onClick = onOpenGithub,
                        )
                    }
                }

                item(key = "about_platforms", contentType = "card") {
                    SaltSectionTitle("支持的平台与链接")
                    SaltCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SaltPlatformChip(name = "Bilibili", active = true)
                                SaltPlatformChip(name = "YouTube / Music", active = true)
                                SaltPlatformChip(name = "X（Twitter）", active = true)
                                SaltPlatformChip(name = "网易云音乐", active = true)
                                BridgePlatform.entries.forEach { platform ->
                                    SaltPlatformChip(name = platform.label, active = true)
                                }
                            }
                            Text(
                                text = "支持分享短链、B 站合集与分 P、YouTube 播放列表和网易云歌单。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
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
                        val loggedPlatforms = remember(account.loggedIn, ytAccount.loggedIn, xAccount.loggedIn, neteaseAccount.loggedIn) {
                            buildList {
                                if (account.loggedIn) add("B 站")
                                if (ytAccount.loggedIn) add("YouTube")
                                if (xAccount.loggedIn) add("X")
                                if (neteaseAccount.loggedIn) add("网易云音乐")
                            }
                        }
                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_account,
                            title = "账号与平台会话",
                            subtitle = if (showSettingsDescriptions) "B 站、YouTube、X 与网易云登录" else null,
                            badgeText = if (loggedPlatforms.isEmpty()) null else "${loggedPlatforms.size}/4",
                            badgeTone = BadgeTone.Success,
                            onClick = { onSubPageChange("Accounts") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_palette,
                            title = "外观与交互动效",
                            subtitle = if (showSettingsDescriptions) "主题配色、密度、动效与悬浮按钮" else null,
                            onClick = { onSubPageChange("Appearance") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_folder,
                            title = "下载与存储",
                            subtitle = if (showSettingsDescriptions) "目录、并发限速、弹幕命名与自动跳转" else null,
                            onClick = { onSubPageChange("Download") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_link,
                            title = "网络与代理",
                            subtitle = if (showSettingsDescriptions) "代理模式与网易云地区 IP" else null,
                            onClick = { onSubPageChange("Network") },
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
                                subtitle = if (showSettingsDescriptions) "旧版独立扩展已不再需要，点击可卸载清理" else null,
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
                            subtitle = if (showSettingsDescriptions) "支持的平台与开源仓库" else null,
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
                Text("待下载链接 $pendingCount 条 · 已完成链接 $completedCount 条")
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
                Text(if (hasLinks) "导入并解析" else "导入配置")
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

@Composable
private fun NetworkSettingsControls(settings: NetworkSettings, onSave: (NetworkSettings) -> Unit) {
    var mode by remember(settings) { mutableStateOf(settings.mode) }
    var address by remember(settings) { mutableStateOf(settings.proxyAddress) }
    var realIp by remember(settings) { mutableStateOf(settings.neteaseRealIp) }
    var addressFocused by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var showError by remember(settings) { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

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
                OutlinedTextField(
                    value = address,
                    onValueChange = {
                        address = it
                        showError = false
                    },
                    modifier = Modifier.fillMaxWidth().onFocusChanged { addressFocused = it.isFocused },
                    readOnly = mode != ProxyMode.Custom,
                    label = { Text("代理地址") },
                    placeholder = { Text("http://127.0.0.1:8080") },
                    supportingText = { Text("支持 http:// 和 socks5://，请输入不含用户名或密码的地址。") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = realIp,
                onValueChange = {
                    realIp = it
                    showError = false
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("网易云 X-Real-IP") },
                placeholder = { Text("国内 IPv4（可选）") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
            )
            AnimatedVisibility(
                visible = showError,
                enter = expandVertically(spring(dampingRatio = 0.88f, stiffness = 420f)) + fadeIn(tween(180, easing = FastOutSlowInEasing)),
                exit = shrinkVertically(spring(dampingRatio = 0.92f, stiffness = 460f)) + fadeOut(tween(140, easing = FastOutSlowInEasing)),
            ) {
                Text(
                    error,
                    modifier = Modifier.padding(top = 10.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(10.dp))
            SaltButton(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                onClick = {
                    val proxyAddress = if (mode == ProxyMode.Custom) address else settings.proxyAddress
                    val validated = try {
                        NetworkSettings.validate(mode, proxyAddress, realIp)
                    } catch (invalid: IllegalArgumentException) {
                        val message = invalid.message
                        if (message != null) error = message
                        showError = message != null
                        null
                    }
                    if (validated != null) {
                        showError = false
                        focusManager.clearFocus()
                        onSave(validated)
                    }
                },
            ) {
                Text("保存网络设置")
            }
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

@Composable
private fun DownloadPerformanceControls(
    settings: DownloadPerformanceSettings,
    onConcurrentDownloadsChange: (Int) -> Unit,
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
            OutlinedTextField(
                value = rateText,
                onValueChange = { value ->
                    if (value.length <= 10 && value.all { it in '0'..'9' }) {
                        rateText = value
                        (if (value.isEmpty()) 0 else value.toIntOrNull())?.let(onTaskSpeedLimitChange)
                    }
                },
                modifier = Modifier.fillMaxWidth().onFocusChanged { rateFocused = it.isFocused },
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
private fun SettingsSubHeader(title: String, onBack: () -> Unit) {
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
        )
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
        summary = "${durationMs}ms · 柔和度 ${String.format(Locale.US, "%.2f", damping)} · ${String.format(Locale.US, "%.1fx", intensity)}",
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
            onValueChange = { onDurationChange(SubPageAnimationSettings.normalizeDurationMs(it.roundToInt())) },
        )
        val dampingHint = when {
            damping >= 0.96f -> "顺滑"
            damping <= 0.80f -> "弹性"
            else -> "柔和"
        }
        SettingsParamSlider(
            label = "柔和度",
            valueLabel = "${String.format(Locale.US, "%.2f", damping)} · $dampingHint",
            value = damping,
            valueRange = dampingRange,
            onValueChange = { onDampingChange(SubPageAnimationSettings.normalizeDamping(it)) },
        )
        SettingsParamSlider(
            label = "动效幅度",
            valueLabel = String.format(Locale.US, "%.1fx", intensity),
            value = intensity,
            valueRange = intensityRange,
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
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SaltLeadingIconBox(iconRes = R.drawable.ic_refresh)
            Text(title, style = MaterialTheme.typography.titleMedium)
        }
        SaltSegmentedControl(options = options, selectedValue = selectedValue, onSelect = onSelect)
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
            .padding(horizontal = 16.dp, vertical = 14.dp),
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
    steps: Int = 0,
    onValueChange: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.fillMaxWidth().height(28.dp),
        )
    }
}
