package io.github.bilidownload.ui.screens

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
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
    pageAnimStyle: String,
    pageAnimDurationMs: Int,
    pageAnimDamping: Float,
    pageAnimIntensity: Float,
    navFollowSpeed: Float,
    navBounciness: Float,
    navLiquidDeform: Float,
    navDockPressScale: Float,
    expandRelated: Boolean,
    detectClipboard: Boolean,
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
    onPageAnimStyleChange: (String) -> Unit,
    onPageAnimDurationChange: (Int) -> Unit,
    onPageAnimDampingChange: (Float) -> Unit,
    onPageAnimIntensityChange: (Float) -> Unit,
    onResetPageAnim: () -> Unit,
    onNavFollowSpeedChange: (Float) -> Unit,
    onNavBouncinessChange: (Float) -> Unit,
    onNavLiquidDeformChange: (Float) -> Unit,
    onNavDockPressScaleChange: (Float) -> Unit,
    onResetNavAnim: () -> Unit,
    onExpandChange: (Boolean) -> Unit,
    onDetectChange: (Boolean) -> Unit,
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
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onPickDirectory: () -> Unit,
    onResetDirectory: () -> Unit,
    onNamingDraftChange: (String) -> Unit,
    onSaveNaming: () -> Unit,
    onResetNaming: () -> Unit,
    onOpenGithub: () -> Unit,
) {
    var showNamingVariables by remember { mutableStateOf(false) }
    var namingPreviewSample by rememberSaveable { mutableStateOf("video") }
    var showPageAnimParams by remember { mutableStateOf(false) }
    var showNavAnimParams by remember { mutableStateOf(false) }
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
            if (forward) {
                (slideInHorizontally(tween(240)) { it / 4 } + fadeIn(tween(220)))
                    .togetherWith(slideOutHorizontally(tween(200)) { -it / 8 } + fadeOut(tween(160)))
            } else {
                (slideInHorizontally(tween(240)) { -it / 4 } + fadeIn(tween(220)))
                    .togetherWith(slideOutHorizontally(tween(200)) { it / 4 } + fadeOut(tween(160)))
            }
        },
        label = "settingsSubPage",
    ) { page ->
        when (page) {
            "Accounts" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 36.dp),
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
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 36.dp),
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
                    }
                }

                item(key = "appearance_motion", contentType = "card") {
                    SaltSectionTitle("交互与动效")
                    SaltCard {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                SaltLeadingIconBox(iconRes = R.drawable.ic_refresh)
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("页面切换动画", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "选择翻页动效风格并可展开微调参数",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            SaltSegmentedControl(
                                options = listOf("SharedAxis" to "轴向滑移", "Parallax" to "视差推拉", "BreathFade" to "呼吸淡入"),
                                selectedValue = pageAnimStyle,
                                onSelect = onPageAnimStyleChange,
                            )

                            val pageChevronRotation by animateFloatAsState(
                                targetValue = if (showPageAnimParams) 90f else 0f,
                                label = "pageAnimChevron",
                            )
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(saltColors().subCard),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { showPageAnimParams = !showPageAnimParams }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("高级参数微调", style = MaterialTheme.typography.labelLarge)
                                        Text(
                                            text = "${pageAnimDurationMs}ms · 阻尼 ${String.format(Locale.US, "%.2f", pageAnimDamping)} · ${String.format(Locale.US, "%.1fx", pageAnimIntensity)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = if (showPageAnimParams) "收起" else "展开",
                                        modifier = Modifier
                                            .size(18.dp)
                                            .rotate(pageChevronRotation),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }

                                AnimatedVisibility(
                                    visible = showPageAnimParams,
                                    enter = expandVertically(spring(dampingRatio = 0.88f, stiffness = 420f)) + fadeIn(tween(180)),
                                    exit = shrinkVertically(spring(dampingRatio = 0.92f, stiffness = 460f)) + fadeOut(tween(140)),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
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
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            SaltTextButton(
                                                onClick = onResetPageAnim,
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            ) {
                                                Text("恢复默认", style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        SaltInsetDivider()

                        val navChevronRotation by animateFloatAsState(
                            targetValue = if (showNavAnimParams) 90f else 0f,
                            label = "navAnimChevron",
                        )
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showNavAnimParams = !showNavAnimParams }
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
                                        .rotate(navChevronRotation),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            AnimatedVisibility(
                                visible = showNavAnimParams,
                                enter = expandVertically(spring(dampingRatio = 0.88f, stiffness = 420f)) + fadeIn(tween(180)),
                                exit = shrinkVertically(spring(dampingRatio = 0.92f, stiffness = 460f)) + fadeOut(tween(140)),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(saltColors().subCard)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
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
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        SaltTextButton(
                                            onClick = onResetNavAnim,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text("恢复默认", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            "Network" -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 36.dp),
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
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 36.dp),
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
                        Row(
                            modifier = Modifier.padding(start = 66.dp, end = 16.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SaltTonalButton(onClick = onPickDirectory, shape = RoundedCornerShape(10.dp)) {
                                Text("选择目录")
                            }
                            SaltTextButton(onClick = onResetDirectory) {
                                Text("恢复默认")
                            }
                        }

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

                item(key = "download_subtitles", contentType = "card") {
                    SaltCard {
                        SaltSwitchRow(
                            iconRes = R.drawable.ic_download,
                            title = "同时下载外挂字幕（.srt）",
                            checked = downloadVideoSubtitles,
                            onCheckedChange = onDownloadVideoSubtitlesChange,
                        )
                        SaltInsetDivider()
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("下载 B 站视频时同步保存弹幕", style = MaterialTheme.typography.titleMedium)
                            var danmakuMenuOpen by remember { mutableStateOf(false) }
                            Box(Modifier.fillMaxWidth()) {
                                SaltTonalButton(onClick = { danmakuMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                                    Text(biliDanmakuFormat.label, modifier = Modifier.weight(1f))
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
                            if (biliDanmakuFormat == BiliDanmakuFormat.EmbedMkv) {
                                Text("输出 MKV，可在支持 ASS 的播放器中开关弹幕。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else if (directory == null && biliDanmakuFormat != BiliDanmakuFormat.Off) {
                                Text("含弹幕的视频默认与弹幕同存于 Download/BiliDownload",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                    contentPadding = PaddingValues(horizontal = 4.dp),
                                ) {
                                    Text(if (showNamingVariables) "收起命名变量" else "展开并插入命名变量")
                                    Spacer(Modifier.width(4.dp))
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(14.dp)
                                            .rotate(namingChevronRotation),
                                    )
                                }

                                AnimatedVisibility(
                                    visible = showNamingVariables,
                                    enter = expandVertically(spring(dampingRatio = 0.88f, stiffness = 420f)) + fadeIn(tween(180)),
                                    exit = shrinkVertically(spring(dampingRatio = 0.92f, stiffness = 460f)) + fadeOut(tween(140)),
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
                                        modifier = Modifier.padding(top = 6.dp),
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

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SaltButton(
                                    enabled = namingError == null,
                                    onClick = onSaveNaming,
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text("保存命名设置")
                                }
                                SaltTextButton(onClick = onResetNaming) {
                                    Text("恢复默认")
                                }
                            }
                        }
                    }
                }

                item(key = "download_backup", contentType = "card") {
                    SaltSectionTitle("配置与清单")
                    SaltCard {
                        SaltItemRow(
                            iconRes = R.drawable.ic_folder,
                            title = "导出配置与待下载清单（JSON）",
                            onClick = onExportBackup.takeUnless { transferringFiles },
                        )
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

            else -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 104.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "overview_title", contentType = "title") {
                    Text(
                        text = "设置",
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                    )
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
                            subtitle = if (loggedPlatforms.isEmpty()) "管理 B 站、YouTube、X 与网易云音乐登录状态" else "已登录：${loggedPlatforms.joinToString(" · ")}",
                            badgeText = if (loggedPlatforms.isEmpty()) null else "${loggedPlatforms.size}/4",
                            badgeTone = BadgeTone.Success,
                            onClick = { onSubPageChange("Accounts") },
                        )

                        SaltInsetDivider()

                        val themeLabel = when (theme) {
                            "Light" -> "浅色"
                            "Dark" -> "深色"
                            else -> "跟随系统"
                        }
                        val densityLabel = when (listDensity) {
                            "Compact" -> "紧凑"
                            "Comfortable" -> "宽松"
                            else -> "标准"
                        }
                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_palette,
                            title = "外观与交互动效",
                            subtitle = "$themeLabel · ${AccentPreset.fromKey(accent).label} · $densityLabel",
                            onClick = { onSubPageChange("Appearance") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_folder,
                            title = "下载与存储",
                            subtitle = "${if (directory == null) "默认存储目录" else "自定义目录"} · 剪贴板${if (detectClipboard) "已开启" else "已关闭"}",
                            onClick = { onSubPageChange("Download") },
                        )

                        SaltInsetDivider()

                        SettingsOverviewEntry(
                            iconRes = R.drawable.ic_link,
                            title = "网络与代理",
                            subtitle = networkSettings.mode.label(),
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
                                subtitle = "旧版独立扩展已不再需要，点击可卸载清理",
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
            }
        }
    }
}

@Composable
internal fun PortableImportDialog(
    pendingCount: Int,
    completedCount: Int,
    onDismiss: () -> Unit,
    onImport: (parse: Boolean, includeCompleted: Boolean) -> Unit,
) {
    var includeCompleted by remember(pendingCount, completedCount) {
        mutableStateOf(pendingCount == 0 && completedCount > 0)
    }
    val hasLinks = pendingCount > 0 || includeCompleted
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        containerColor = saltColors().card,
        title = { Text("导入配置与清单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("将更新本机的对应设置。")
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
            SaltTextButton(onClick = { onImport(hasLinks, includeCompleted) }) {
                Text(if (hasLinks) "导入并解析" else "导入配置")
            }
        },
        dismissButton = {
            SaltTextButton(onClick = onDismiss) { Text("取消") }
            if (hasLinks) SaltTextButton(onClick = { onImport(false, false) }) { Text("仅导入配置") }
        },
    )
}

@Composable
private fun NetworkSettingsControls(settings: NetworkSettings, onSave: (NetworkSettings) -> Unit) {
    var mode by remember(settings) { mutableStateOf(settings.mode) }
    var address by remember(settings) { mutableStateOf(settings.proxyAddress) }
    var realIp by remember(settings) { mutableStateOf(settings.neteaseRealIp) }
    var error by remember(settings) { mutableStateOf<String?>(null) }
    val focusManager = LocalFocusManager.current

    SaltCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("代理模式", style = MaterialTheme.typography.titleMedium)
            SaltSegmentedControl(
                options = ProxyMode.entries.map { it.name to it.label() },
                selectedValue = mode.name,
                onSelect = { mode = ProxyMode.valueOf(it); error = null },
                modifier = Modifier.fillMaxWidth(),
            )
            if (mode == ProxyMode.Custom) {
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it; error = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("代理地址") },
                    placeholder = { Text("http://127.0.0.1:8080") },
                    supportingText = { Text("支持 http:// 和 socks5://，请输入不含用户名或密码的地址。") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                )
            }
            OutlinedTextField(
                value = realIp,
                onValueChange = { realIp = it; error = null },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("网易云 X-Real-IP") },
                placeholder = { Text("国内 IPv4（可选）") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            SaltButton(onClick = {
                val proxyAddress = if (mode == ProxyMode.Custom) address else settings.proxyAddress
                val validated = try {
                    NetworkSettings.validate(mode, proxyAddress, realIp)
                } catch (invalid: IllegalArgumentException) {
                    error = invalid.message
                    null
                }
                if (validated != null) {
                    focusManager.clearFocus()
                    onSave(validated)
                }
            }) {
                Text("保存网络设置")
            }
        }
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
    subtitle: String,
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
private fun SettingsParamSlider(
    label: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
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
            modifier = Modifier.fillMaxWidth().height(28.dp),
        )
    }
}
