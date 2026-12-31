package io.github.bilidownload.ui.screens

import android.os.Bundle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.bilidownload.*
import io.github.bilidownload.R
import io.github.bilidownload.ui.components.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val HomeExpandSpec = spring<IntSize>(dampingRatio = 0.88f, stiffness = 420f)
private val HomeShrinkSpec = spring<IntSize>(dampingRatio = 0.92f, stiffness = 460f)
private val HomeHeroExpand = expandVertically(HomeExpandSpec) + fadeIn(tween(180))
private val HomeHeroShrink = shrinkVertically(HomeShrinkSpec) + fadeOut(tween(130))

private enum class HomeHeroActionMode { Parse, Search, SearchDetails }

private data class HomeHeroActionState(
    val mode: HomeHeroActionMode,
    val loading: Boolean,
    val showBusyVisual: Boolean,
    val canSubmit: Boolean,
    val showRestoreInput: Boolean,
)

private class HomeHeroSnapshot(
    var linkInput: String,
    var searchInput: String,
    var showRestoreInput: Boolean,
    var showNextBatch: Boolean,
    var linkAction: HomeHeroActionState,
    var searchAction: HomeHeroActionState,
)

private fun AnimatedContentTransitionScope<Boolean>.heroPanelTransition(): ContentTransform {
    val direction = if (targetState) 1 else -1
    val enter = fadeIn(tween(200, delayMillis = 35, easing = FastOutSlowInEasing)) +
        slideInHorizontally(tween(230, easing = FastOutSlowInEasing)) { width ->
            direction * (width / 16)
        }
    val exit = fadeOut(tween(130, easing = FastOutSlowInEasing)) +
        slideOutHorizontally(tween(160, easing = FastOutSlowInEasing)) { width ->
            -direction * (width / 16)
        }
    return (enter togetherWith exit).using(SizeTransform(clip = true) { _, _ -> HomeExpandSpec })
}

private fun AnimatedContentTransitionScope<*>.heroModeTransition(): ContentTransform {
    val enter = fadeIn(tween(180, easing = FastOutSlowInEasing)) +
        scaleIn(tween(180, easing = FastOutSlowInEasing), initialScale = 0.98f)
    val exit = fadeOut(tween(130, easing = FastOutSlowInEasing)) +
        scaleOut(tween(130, easing = FastOutSlowInEasing), targetScale = 0.98f)
    return (enter togetherWith exit).using(SizeTransform(clip = false) { _, _ -> HomeExpandSpec })
}

internal data class HomeSearchContent(
    val active: Boolean,
    val kind: NeteaseSearchKind,
    val collections: List<NeteaseSearchCollection>,
    val expandedTitle: String?,
    val noResults: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeScreen(
    listState: LazyListState,
    isActive: Boolean,
    input: String,
    parsedInput: String?,
    quickFabEnabled: Boolean,
    quickFabPosition: String,
    scrubberStyle: QuickScrubberStyle,
    scrubberKeepOpen: Boolean = true,
    showQuickClose: Boolean,
    isLinkParsing: Boolean,
    isQuickBusy: Boolean,
    autoDownloadArmed: Boolean,
    quickFabPulseTrigger: Int,
    guideExpanded: Boolean,
    onToggleGuideExpanded: () -> Unit,
    onInputChange: (String) -> Unit,
    search: HomeSearchContent,
    onToggleSearch: (Boolean) -> Unit,
    onSelectSearchKind: (NeteaseSearchKind) -> Unit,
    onOpenSearchCollection: (NeteaseSearchCollection) -> Unit,
    onBackToSearchResults: () -> Unit,
    loading: Boolean,
    media: List<MediaItem>,
    selected: Set<String>,
    mode: Int,
    onModeChange: (Int) -> Unit,
    mp3: Boolean,
    onMp3Change: (Boolean) -> Unit,
    bitrate: Int,
    onBitrateChange: (Int) -> Unit,
    variants: List<Variant>,
    sizeLimit: Variant?,
    onQualityCapSelect: (Int) -> Unit,
    neteaseQualityOptions: List<Variant> = emptyList(),
    neteaseQuality: Int = 0,
    neteaseLoggedIn: Boolean = false,
    onNeteaseQualitySelect: (Int) -> Unit = {},
    localAudio: AudioToolboxActions,
    onCompressVideos: () -> Unit = {},
    sizes: Map<String, Variant?>,
    sizeLoading: Boolean,
    gifIds: Set<String>,
    onToggleGif: (String, Boolean) -> Unit,
    audioCache: Map<String, List<AudioTrack>>,
    trackIds: Bundle,
    onSelectTrack: (String, String?) -> Unit,
    audioMode: (MediaItem) -> Boolean,
    videoMode: (MediaItem) -> Boolean,
    outputFor: (MediaItem) -> AudioOutput?,
    extFor: (MediaItem) -> String,
    namingTemplate: String,
    namingQualityFor: (MediaItem) -> Int?,
    customNames: Map<String, String>,
    canDownload: Boolean,
    hasMorePages: Boolean,
    cachedInput: String? = null,
    onRestoreCachedInput: () -> Unit = {},
    onRefreshParse: () -> Unit = {},
    onLoadMore: () -> Unit,
    onParse: () -> Unit,
    onCancelParse: () -> Unit,
    onImportLinkFile: () -> Unit,
    importingLinkFile: Boolean,
    remainingImportedLinks: Int,
    onParseImportedBatch: () -> Unit,
    onPaste: () -> Unit,
    onQuickFabClick: () -> Unit,
    onCancelAutoDownload: () -> Unit,
    onSelectAll: () -> Unit,
    onSelectNone: () -> Unit,
    onCloseResults: () -> Unit,
    onToggleItem: (String, Boolean) -> Unit,
    onSwitchAssetGroup: (Set<String>, String) -> Unit = { _, _ -> },
    onRenameItem: (MediaItem, String) -> Unit,
    onDownloadSelected: () -> Unit,
    biliDanmakuFormat: BiliDanmakuFormat = BiliDanmakuFormat.Off,
    includeRegularDanmaku: Boolean = false,
    includeAdvancedDanmaku: Boolean = false,
    includeBvidIntro: Boolean = true,
    onExpandDanmakuSplit: () -> Unit = {},
    onToggleRegularDanmaku: () -> Unit = {},
    onToggleAdvancedDanmaku: () -> Unit = {},
    onIncludeBvidIntroChange: (Boolean) -> Unit = {},
    compressVideo: Boolean = false,
    compressVideoPreset: VideoCompressionPreset = VideoCompressionPreset.Balanced,
    onToggleCompressVideo: () -> Unit = {},
    onSelectCompressVideoPreset: (VideoCompressionPreset) -> Unit = {},
) {
    var toolboxOpen by remember(isActive) { mutableStateOf(false) }
    val sortedMedia = remember(media, mode) {
        // This is a stable two-way partition. Avoid repeatedly calling audioMode from a comparator.
        val (audio, other) = media.partition(audioMode)
        if (audio.isEmpty() || other.isEmpty()) media else other + audio
    }
    // Collapse multi-asset single-work platforms (e.g., osu! beatmapset) into one card with a file-type dropdown.
    val displayCards = remember(sortedMedia) {
        val out = ArrayList<Pair<String, List<MediaItem>>>(sortedMedia.size)
        val osuIndexByKey = HashMap<String, Int>()
        for (item in sortedMedia) {
            if (item.externalPlatform == BridgePlatform.Osu) {
                val groupKey = "osu:${item.sourceUrl ?: item.title}"
                val existingIdx = osuIndexByKey[groupKey]
                if (existingIdx != null) {
                    val (k, list) = out[existingIdx]
                    out[existingIdx] = k to (list + item)
                } else {
                    osuIndexByKey[groupKey] = out.size
                    out += groupKey to listOf(item)
                }
            } else {
                out += item.id to listOf(item)
            }
        }
        out
    }
    val hasModeChoice = remember(media) {
        media.any { it.netease == null && !it.isExternalDirectMedia && !it.isExternalAudioItem && (it.x == null || it.x.audio) }
    }
    val hasAudio = remember(media, mode) { media.any(audioMode) }
    val hasVideo = remember(media, mode) { media.any(videoMode) }
    val hasNetease = remember(media) { media.any { it.netease != null } }
    val quickStep = when {
        input.isBlank() -> HomeQuickFabStep.Paste
        !loading && canDownload && media.isNotEmpty() && selected.isNotEmpty() &&
            input.trim() == parsedInput?.trim() -> HomeQuickFabStep.Download
        else -> HomeQuickFabStep.Parse
    }
    var showLinkParsingVisual by remember { mutableStateOf(false) }
    LaunchedEffect(isLinkParsing) {
        if (!isLinkParsing) {
            showLinkParsingVisual = false
        } else {
            delay(HomeQuickPipeline.VISUAL_BUSY_GRACE_MS)
            showLinkParsingVisual = true
        }
    }
    var showSearchBusyVisual by remember { mutableStateOf(false) }
    val isSearchLoading = search.active && loading
    LaunchedEffect(isSearchLoading) {
        if (!isSearchLoading) {
            showSearchBusyVisual = false
        } else {
            delay(HomeQuickPipeline.VISUAL_BUSY_GRACE_MS)
            showSearchBusyVisual = true
        }
    }
    var showFabSpinnerVisual by remember { mutableStateOf(false) }
    LaunchedEffect(isQuickBusy) {
        if (!isQuickBusy) {
            showFabSpinnerVisual = false
        } else {
            delay(HomeQuickPipeline.VISUAL_BUSY_GRACE_MS)
            showFabSpinnerVisual = true
        }
    }
    var showAutoDownloadCancelVisual by remember { mutableStateOf(false) }
    LaunchedEffect(autoDownloadArmed) {
        if (!autoDownloadArmed) {
            showAutoDownloadCancelVisual = false
        } else if (HomeQuickPipeline.shouldShowCancelQueuedImmediately(showFabSpinnerVisual)) {
            showAutoDownloadCancelVisual = true
        } else {
            delay(HomeQuickPipeline.BUFFERED_SECONDARY_GRACE_MS)
            showAutoDownloadCancelVisual = true
        }
    }
    val secondaryFabMode = HomeQuickPipeline.resolveSecondaryFabMode(
        autoDownloadArmed = autoDownloadArmed,
        showAutoDownloadCancelVisual = showAutoDownloadCancelVisual,
        showQuickClose = showQuickClose,
        isBusy = isQuickBusy,
    )
    val fabEnabledOnHome = isActive && quickFabEnabled && !search.active
    val haptics = LocalAppHaptics.current
    val homeScope = rememberCoroutineScope()
    val awayFromTopOnHome by rememberScrollAwayFromTop(listState = listState, thresholdIndex = 3)
    val homeScrollProgress by rememberLazyListScrollProgress(
        listState = listState,
        headerCount = 3,
        resetKey = listOf(search.active, sortedMedia.size),
    )

    if (isActive && toolboxOpen) {
        HomeToolboxSheet(
            canImport = !importingLinkFile && !loading,
            onImport = onImportLinkFile,
            onCompressVideos = onCompressVideos,
            localAudio = localAudio,
            onDismiss = { toolboxOpen = false },
        )
    }

    val listContent: LazyListScope.() -> Unit = {
        item(key = "home_title", contentType = "title") {
            SaltPageTitleHeader("解析") {
                SaltTonalButton(
                    onClick = { if (isActive) toolboxOpen = true },
                    modifier = Modifier.height(34.dp),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(painterResource(R.drawable.ic_settings), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("工具箱", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        // Hero Card
        item(key = "home_hero", contentType = "hero") {
            val currentShowRestore = !search.active && !cachedInput.isNullOrBlank() && cachedInput != input
            val currentShowNextBatch = !search.active && remainingImportedLinks > 0
            val actionState = HomeHeroActionState(
                mode = when {
                    !search.active -> HomeHeroActionMode.Parse
                    search.expandedTitle != null -> HomeHeroActionMode.SearchDetails
                    else -> HomeHeroActionMode.Search
                },
                loading = if (search.active) loading else isLinkParsing,
                showBusyVisual = if (search.active) showSearchBusyVisual else showLinkParsingVisual,
                canSubmit = !search.active || input.isNotBlank(),
                showRestoreInput = currentShowRestore,
            )
            val snapshot = remember {
                HomeHeroSnapshot(
                    linkInput = if (!search.active) input else "",
                    searchInput = if (search.active) input else "",
                    showRestoreInput = currentShowRestore,
                    showNextBatch = currentShowNextBatch,
                    linkAction = actionState.copy(mode = HomeHeroActionMode.Parse),
                    searchAction = actionState.copy(
                        mode = if (search.expandedTitle != null) HomeHeroActionMode.SearchDetails else HomeHeroActionMode.Search,
                    ),
                )
            }
            if (search.active) {
                snapshot.searchInput = input
                snapshot.searchAction = actionState
            } else {
                snapshot.linkInput = input
                snapshot.showRestoreInput = currentShowRestore
                snapshot.showNextBatch = currentShowNextBatch
                snapshot.linkAction = actionState
            }
            val latestSearchActive by rememberUpdatedState(search.active)
            val latestActionMode by rememberUpdatedState(actionState.mode)
            val latestShowRestore by rememberUpdatedState(currentShowRestore)
            var lastRemainingCount by remember { mutableIntStateOf(remainingImportedLinks) }
            if (remainingImportedLinks > 0) {
                SideEffect { lastRemainingCount = remainingImportedLinks }
            }
            Column(modifier = Modifier.fillMaxWidth()) {
            SaltCard {
                Column(modifier = Modifier.padding(top = 16.dp)) {
                    SaltSegmentedControl(
                        options = listOf("link" to "链接解析", "search" to "网易云搜索"),
                        selectedValue = if (search.active) "search" else "link",
                        onSelect = { onToggleSearch(it == "search") },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    )
                    AnimatedContent(
                        targetState = search.active,
                        modifier = Modifier.fillMaxWidth(),
                        transitionSpec = { heroPanelTransition() },
                        contentAlignment = Alignment.TopStart,
                        label = "homeHeroPanel",
                    ) { isSearchMode ->
                        val isCurrent = isSearchMode == search.active
                        val panelSemantics = if (isCurrent) Modifier else Modifier.clearAndSetSemantics { }
                        if (isSearchMode) {
                            val fieldValue = if (isCurrent) input else snapshot.searchInput
                            val searchActionState = if (isCurrent) actionState else snapshot.searchAction
                            Column(
                                modifier = panelSemantics
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 16.dp),
                            ) {
                                SaltSegmentedControl(
                                    options = listOf(
                                        NeteaseSearchKind.Song.name to "单曲",
                                        NeteaseSearchKind.Album.name to "专辑",
                                        NeteaseSearchKind.Playlist.name to "歌单",
                                        NeteaseSearchKind.Artist.name to "歌手",
                                    ),
                                    selectedValue = search.kind.name,
                                    onSelect = { if (latestSearchActive) onSelectSearchKind(NeteaseSearchKind.valueOf(it)) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(Modifier.height(12.dp))
                                SaltTextField(
                                    value = fieldValue,
                                    onValueChange = { if (latestSearchActive) onInputChange(it) },
                                    placeholder = "搜索歌曲、专辑、歌单或歌手",
                                    minLines = 1,
                                    maxLines = 1,
                                    showClear = true,
                                    singleLine = true,
                                )
                                Spacer(Modifier.height(12.dp))
                                AnimatedContent(
                                    targetState = searchActionState,
                                    modifier = Modifier.fillMaxWidth(),
                                    transitionSpec = { heroModeTransition() },
                                    contentKey = { it.mode },
                                    label = "homeHeroActions",
                                ) { state ->
                                    val actionSemantics = if (isCurrent && state.mode == searchActionState.mode) {
                                        Modifier
                                    } else {
                                        Modifier.clearAndSetSemantics { }
                                    }
                                    val submit: @Composable (Modifier) -> Unit = { modifier ->
                                        HomeHeroSubmitButton(
                                            state = state,
                                            onClick = { if (latestSearchActive && state.mode == latestActionMode) onParse() },
                                            modifier = modifier,
                                        )
                                    }
                                    Box(modifier = actionSemantics.fillMaxWidth()) {
                                        when (state.mode) {
                                            HomeHeroActionMode.SearchDetails -> SaltButtonRow(
                                                first = submit,
                                                second = { modifier ->
                                                    SaltTextButton(
                                                        onClick = {
                                                            if (latestSearchActive && state.mode == latestActionMode) {
                                                                onBackToSearchResults()
                                                            }
                                                        },
                                                        modifier = modifier.heightIn(min = 48.dp),
                                                    ) { Text("返回搜索结果") }
                                                },
                                            )
                                            else -> submit(Modifier.fillMaxWidth())
                                        }
                                    }
                                }
                            }
                        } else {
                            val fieldValue = if (isCurrent) input else snapshot.linkInput
                            val linkActionState = if (isCurrent) actionState else snapshot.linkAction
                            val showRestore = if (isCurrent) currentShowRestore else snapshot.showRestoreInput
                            val showNextBatch = if (isCurrent) currentShowNextBatch else snapshot.showNextBatch
                            val linkBottomPadding by animateDpAsState(
                                targetValue = if (showRestore || showNextBatch) 8.dp else 16.dp,
                                animationSpec = tween(180, easing = FastOutSlowInEasing),
                                label = "heroBottomPadding",
                            )
                            Column(
                                modifier = panelSemantics
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = linkBottomPadding),
                            ) {
                                SaltTextField(
                                    value = fieldValue,
                                    onValueChange = { if (!latestSearchActive) onInputChange(it) },
                                    placeholder = "粘贴分享链接，多条可换行",
                                    modifier = Modifier.animateContentSize(HomeExpandSpec),
                                    minLines = 3,
                                    maxLines = 6,
                                    showClear = true,
                                    singleLine = false,
                                )
                                Spacer(Modifier.height(12.dp))
                                SaltButtonRow(
                                    first = { modifier ->
                                        HomeHeroSubmitButton(
                                            state = linkActionState,
                                            onClick = { if (!latestSearchActive) onParse() },
                                            modifier = modifier,
                                        )
                                    },
                                    second = { modifier ->
                                        val salt = saltColors()
                                        val showCancelAction = isCurrent && showLinkParsingVisual
                                        val cancelContainerColor by animateColorAsState(
                                            targetValue = if (showCancelAction) salt.errorBg else MaterialTheme.colorScheme.secondaryContainer,
                                            animationSpec = tween(190, easing = FastOutSlowInEasing),
                                            label = "pasteCancelContainer",
                                        )
                                        val cancelContentColor by animateColorAsState(
                                            targetValue = if (showCancelAction) salt.error else MaterialTheme.colorScheme.onSecondaryContainer,
                                            animationSpec = tween(190, easing = FastOutSlowInEasing),
                                            label = "pasteCancelContent",
                                        )
                                        SaltTonalButton(
                                            onClick = {
                                                if (!latestSearchActive) {
                                                    if (isLinkParsing) onCancelParse() else onPaste()
                                                }
                                            },
                                            modifier = modifier.heightIn(min = 48.dp),
                                            colors = ButtonDefaults.filledTonalButtonColors(
                                                containerColor = cancelContainerColor,
                                                contentColor = cancelContentColor,
                                            ),
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                        ) {
                                            AnimatedContent(
                                                targetState = showCancelAction,
                                                transitionSpec = {
                                                    (fadeIn(tween(160, easing = FastOutSlowInEasing)) +
                                                        scaleIn(tween(160, easing = FastOutSlowInEasing), initialScale = 0.90f))
                                                        .togetherWith(
                                                            fadeOut(tween(110, easing = FastOutSlowInEasing)) +
                                                                scaleOut(tween(110, easing = FastOutSlowInEasing), targetScale = 0.90f),
                                                        )
                                                },
                                                label = "pasteOrCancelLabel",
                                            ) { cancelling ->
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Icon(
                                                        painter = painterResource(if (cancelling) R.drawable.ic_clear else R.drawable.ic_paste),
                                                        contentDescription = null,
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                    Spacer(Modifier.width(6.dp))
                                                    Text(if (cancelling) "取消解析" else "粘贴")
                                                }
                                            }
                                        }
                                    },
                                )
                                AnimatedVisibility(
                                    visible = showRestore,
                                    modifier = Modifier.align(Alignment.End),
                                    enter = HomeHeroExpand,
                                    exit = HomeHeroShrink,
                                ) {
                                    SaltTextButton(
                                        onClick = {
                                            if (!latestSearchActive && latestShowRestore) onRestoreCachedInput()
                                        },
                                        compact = true,
                                        modifier = Modifier.padding(top = 6.dp),
                                    ) { Text("填回上次链接") }
                                }
                                AnimatedVisibility(
                                    visible = showNextBatch,
                                    enter = HomeHeroExpand,
                                    exit = HomeHeroShrink,
                                ) {
                                    val visibleCount = remainingImportedLinks.takeIf { it > 0 } ?: lastRemainingCount
                                    SaltTextButton(
                                        enabled = if (isCurrent) {
                                            !loading && !importingLinkFile && remainingImportedLinks > 0
                                        } else {
                                            !linkActionState.loading && !importingLinkFile && lastRemainingCount > 0
                                        },
                                        compact = true,
                                        onClick = { if (!latestSearchActive && remainingImportedLinks > 0) onParseImportedBatch() },
                                        modifier = Modifier.padding(top = 6.dp),
                                    ) {
                                        Text("解析下一批（剩余 $visibleCount 条）")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            AnimatedVisibility(
                visible = !search.active && media.isEmpty() && !hasMorePages,
                enter = expandVertically(HomeExpandSpec) + fadeIn(tween(180, delayMillis = 30)),
                exit = fadeOut(tween(100)) + shrinkVertically(tween(180, delayMillis = 65, easing = FastOutSlowInEasing)),
            ) {
                val chevronRotation by animateFloatAsState(
                    targetValue = if (guideExpanded) 90f else 0f,
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 480f),
                    label = "guideChevronRotation",
                )
                val headerInteraction = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 4.dp, end = 4.dp, top = 16.dp, bottom = 2.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(
                                interactionSource = headerInteraction,
                                indication = null,
                            ) {
                                haptics.perform(AppHapticKind.SubtleTick)
                                onToggleGuideExpanded()
                            }
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "使用步骤",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            AnimatedContent(
                                targetState = guideExpanded,
                                transitionSpec = {
                                    val dir = if (targetState) 1 else -1
                                    (fadeIn(tween(160, easing = FastOutSlowInEasing)) +
                                        slideInVertically(tween(160, easing = FastOutSlowInEasing)) { dir * it / 2 })
                                        .togetherWith(
                                            fadeOut(tween(110, easing = FastOutSlowInEasing)) +
                                                slideOutVertically(tween(110, easing = FastOutSlowInEasing)) { -dir * it / 2 },
                                        )
                                        .using(SizeTransform(clip = false))
                                },
                                label = "guideToggleLabel",
                            ) { expanded ->
                                Text(
                                    text = if (expanded) "收起" else "展开",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                painter = painterResource(R.drawable.ic_chevron_right),
                                contentDescription = if (guideExpanded) "收起使用步骤" else "展开使用步骤",
                                modifier = Modifier.size(16.dp).rotate(chevronRotation),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    AnimatedVisibility(
                        visible = guideExpanded,
                        enter = HomeHeroExpand,
                        exit = HomeHeroShrink,
                    ) {
                        Column(
                            modifier = Modifier.padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            GuideStep("01", "多平台导入", "粘贴链接、短链、BV/av 号或通过系统分享直接导入")
                            SaltInsetDivider(Modifier.padding(vertical = 1.dp))
                            GuideStep("02", "音画与格式", "自由勾选条目，支持视频画质、原音/MP3 导出与动图格式切换")
                            SaltInsetDivider(Modifier.padding(vertical = 1.dp))
                            GuideStep("03", "下载与分享", "后台下载混流并自动写入音乐标签与封面，完成后一键分享")
                        }
                    }
                }
            }
            }
        }

        if (search.active && search.noResults && !loading) {
            item(key = "home_empty_search", contentType = "search_status") {
                SaltCard(modifier = Modifier.animateItem()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 18.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "没有找到匹配的结果",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (search.active && search.expandedTitle == null) {
            if (media.isEmpty() && search.collections.isNotEmpty()) {
                item(key = "home_search_summary", contentType = "summary") {
                    SaltCard(modifier = Modifier.animateItem()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("搜索结果", style = MaterialTheme.typography.titleMedium)
                            HomeResultsDismissButton(false, onSelectNone, onCloseResults)
                        }
                    }
                }
            }
            items(search.collections, key = { "search:${search.kind.name}:${it.id}" }, contentType = { "search_collection" }) { collection ->
                SaltCard(modifier = Modifier.animateItem(), onClick = if (loading) null else ({ onOpenSearchCollection(collection) })) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (collection.cover.isNotBlank()) {
                            Cover(collection.cover, modifier = Modifier.size(52.dp), cornerRadius = 8.dp,
                                decodeSize = CoverDecodeSize.Thumb, notifyBackdrop = false)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(collection.title, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            val details = listOfNotNull(collection.subtitle.takeIf { it.isNotBlank() },
                                collection.trackCount.takeIf { it > 0 }?.let { "$it 首" }).joinToString("  ")
                            if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null,
                            modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        if (media.isNotEmpty()) {
            item(key = "home_summary", contentType = "summary") {
                SaltCard(modifier = Modifier.animateItem()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f))
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val showCountBadge = maxWidth >= 280.dp && LocalDensity.current.fontScale < 1.30f
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val summaryTitle = search.expandedTitle ?: if (search.active) "搜索结果" else "解析结果"
                                    AnimatedContent(
                                        targetState = summaryTitle,
                                        modifier = Modifier.weight(1f, fill = false),
                                        transitionSpec = {
                                            (fadeIn(tween(180, easing = FastOutSlowInEasing)) +
                                                slideInVertically(tween(180, easing = FastOutSlowInEasing)) { it / 4 })
                                                .togetherWith(
                                                    fadeOut(tween(120, easing = FastOutSlowInEasing)) +
                                                        slideOutVertically(tween(120, easing = FastOutSlowInEasing)) { -it / 4 },
                                                )
                                                .using(SizeTransform(clip = false))
                                        },
                                        label = "homeSummaryTitle",
                                    ) { titleText ->
                                        Text(
                                            titleText,
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (showCountBadge) {
                                        AnimatedContent(
                                            targetState = media.size,
                                            transitionSpec = {
                                                (fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.90f))
                                                    .togetherWith(fadeOut(tween(110)))
                                                    .using(SizeTransform(clip = false))
                                            },
                                            label = "homeSummaryBadge",
                                        ) { count ->
                                            SaltStatusBadge(text = "找到 $count 项", tone = BadgeTone.Accent)
                                        }
                                    }
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    SaltIconButton(
                                        enabled = !loading,
                                        onClick = onRefreshParse,
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_refresh),
                                            contentDescription = if (search.active) "刷新结果" else "重新解析",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    SaltTextButton(
                                        onClick = onSelectAll,
                                        compact = true,
                                    ) { Text("全选") }
                                    HomeResultsDismissButton(selected.isNotEmpty(), onSelectNone, onCloseResults)
                                }
                            }
                        }

                        SaltInsetDivider()

                        HomeResultOptions(
                            isActive = isActive,
                            showModeMenu = hasModeChoice,
                            showAudioFormat = hasAudio,
                            mode = mode,
                            mp3 = mp3,
                            bitrate = bitrate,
                            variants = variants.takeIf { hasVideo }.orEmpty(),
                            sizeLimit = sizeLimit,
                            neteaseVariants = neteaseQualityOptions.takeIf { hasNetease }.orEmpty(),
                            neteaseQuality = neteaseQuality,
                            neteaseLoggedIn = neteaseLoggedIn,
                            onModeChange = onModeChange,
                            onMp3Change = onMp3Change,
                            onBitrateChange = onBitrateChange,
                            onQualityCapSelect = onQualityCapSelect,
                            onNeteaseQualitySelect = onNeteaseQualitySelect,
                        )

                        val hasBiliVideo = remember(media, selected, mode) {
                            !search.active && media.any { item ->
                                item.cid > 0 && !item.usesBridge && item.netease == null && videoMode(item)
                            }
                        }
                        AnimatedVisibility(
                            visible = hasBiliVideo,
                            enter = HomeHeroExpand,
                            exit = HomeHeroShrink,
                        ) {
                            HomeDanmakuSplitRow(
                                includeRegular = includeRegularDanmaku,
                                includeAdvanced = includeAdvancedDanmaku,
                                includeBvidIntro = includeBvidIntro,
                                onExpand = {
                                    haptics.perform(AppHapticKind.Toggle)
                                    onExpandDanmakuSplit()
                                },
                                onToggleRegular = {
                                    haptics.perform(AppHapticKind.Toggle)
                                    onToggleRegularDanmaku()
                                },
                                onToggleAdvanced = {
                                    haptics.perform(AppHapticKind.Toggle)
                                    onToggleAdvancedDanmaku()
                                },
                                onToggleBvidIntro = {
                                    haptics.perform(AppHapticKind.Toggle)
                                    onIncludeBvidIntroChange(!includeBvidIntro)
                                },
                            )
                        }

                        AnimatedVisibility(
                            visible = !search.active && hasVideo,
                            enter = HomeHeroExpand,
                            exit = HomeHeroShrink,
                        ) {
                            HomeVideoCompressSplitRow(
                                enabled = compressVideo,
                                preset = compressVideoPreset,
                                onToggleEnabled = {
                                    haptics.perform(AppHapticKind.Toggle)
                                    onToggleCompressVideo()
                                },
                                onSelectPreset = { next ->
                                    haptics.perform(AppHapticKind.Toggle)
                                    onSelectCompressVideoPreset(next)
                                },
                            )
                        }

                        val estimateText = remember(
                            media,
                            selected,
                            mode,
                            mp3,
                            bitrate,
                            sizes,
                            sizeLoading,
                            audioCache.size,
                            trackIds,
                            neteaseQuality,
                            biliDanmakuFormat,
                            includeRegularDanmaku,
                            includeAdvancedDanmaku,
                            compressVideo,
                            compressVideoPreset,
                        ) {
                            if (sizeLoading) {
                                "正在估算大小…"
                            } else {
                                val entries = media.filter { it.id in selected }.map { item ->
                                    if (audioMode(item)) {
                                        SelectionSizeEntry(normalBytes = outputFor(item)?.estimatedBytes)
                                    } else {
                                        val variant = sizes[item.id]
                                        val burnProfile = if (videoMode(item) && variant != null) {
                                            MediaSize.resolveBurnProfile(
                                                item,
                                                biliDanmakuFormat,
                                                includeRegularDanmaku,
                                                includeAdvancedDanmaku,
                                            )
                                        } else {
                                            DanmakuBurnProfile.None
                                        }
                                        if (burnProfile != DanmakuBurnProfile.None) {
                                            SelectionSizeEntry(
                                                normalBytes = variant?.estimatedBytes,
                                                burnEstimate = variant?.estimateBurn(burnProfile),
                                                burnProfile = burnProfile,
                                            )
                                        } else {
                                            SelectionSizeEntry(normalBytes = variant?.estimatedBytes ?: item.x?.bytes)
                                        }
                                    }
                                }
                                val base = MediaSize.formatSelectionSummary(entries)
                                if (compressVideo && media.any { it.id in selected && videoMode(it) }) {
                                    val videoOrig = entries.filter { !it.isBurn && (it.normalBytes ?: 0L) > 0L }
                                        .sumOf { it.normalBytes ?: 0L }
                                    val range = VideoCompressionPolicy.estimateCompressedRange(
                                        videoOrig.takeIf { it > 0L },
                                        compressVideoPreset,
                                        AndroidGpuVideoCompressor.isHevcHardwareEncoderAvailable,
                                    )
                                    if (range != null) {
                                        "$base · ${compressVideoPreset.label}压缩约 ${MediaSize.formatRange(range.first, range.second)}"
                                    } else {
                                        "$base · 已开启${compressVideoPreset.label}压缩"
                                    }
                                } else {
                                    base
                                }
                            }
                        }
                        val estimateAlpha by animateFloatAsState(
                            targetValue = if (selected.isNotEmpty() || sizeLoading) 1f else 0.56f,
                            animationSpec = tween(180, easing = FastOutSlowInEasing),
                            label = "homeEstimateAlpha",
                        )
                        AnimatedContent(
                            targetState = estimateText,
                            modifier = Modifier.fillMaxWidth(),
                            transitionSpec = {
                                (fadeIn(tween(170, easing = FastOutSlowInEasing)) +
                                    slideInVertically(tween(170, easing = FastOutSlowInEasing)) { it / 3 })
                                    .togetherWith(
                                        fadeOut(tween(115, easing = FastOutSlowInEasing)) +
                                            slideOutVertically(tween(115, easing = FastOutSlowInEasing)) { -it / 3 },
                                    )
                                    .using(SizeTransform(clip = false))
                            },
                            contentAlignment = Alignment.Center,
                            label = "homeEstimateText",
                        ) { text ->
                            Text(
                                text = text,
                                modifier = Modifier.fillMaxWidth().graphicsLayer { alpha = estimateAlpha },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        val colors = MaterialTheme.colorScheme
                        val downloadBtnContainer by animateColorAsState(
                            targetValue = if (canDownload) colors.primary else colors.onSurface.copy(alpha = 0.12f),
                            animationSpec = tween(210, easing = FastOutSlowInEasing),
                            label = "homeDownloadBtnContainer",
                        )
                        val downloadBtnContent by animateColorAsState(
                            targetValue = if (canDownload) colors.onPrimary else colors.onSurface.copy(alpha = 0.38f),
                            animationSpec = tween(210, easing = FastOutSlowInEasing),
                            label = "homeDownloadBtnContent",
                        )
                        val downloadBtnScale by animateFloatAsState(
                            targetValue = if (canDownload) 1f else 0.985f,
                            animationSpec = spring(dampingRatio = 0.80f, stiffness = 460f),
                            label = "homeDownloadBtnScale",
                        )
                        SaltButton(
                            enabled = canDownload,
                            onClick = onDownloadSelected,
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer {
                                    scaleX = downloadBtnScale
                                    scaleY = downloadBtnScale
                                },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = downloadBtnContainer,
                                contentColor = downloadBtnContent,
                                disabledContainerColor = downloadBtnContainer,
                                disabledContentColor = downloadBtnContent,
                            ),
                            contentPadding = PaddingValues(vertical = 12.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_download),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("下载选中内容 (", fontWeight = FontWeight.SemiBold)
                                AnimatedContent(
                                    targetState = selected.size,
                                    transitionSpec = {
                                        val dir = if (targetState >= initialState) 1 else -1
                                        (slideInVertically(tween(170, easing = FastOutSlowInEasing)) { dir * it * 2 / 3 } +
                                            fadeIn(tween(150, easing = FastOutSlowInEasing)))
                                            .togetherWith(
                                                slideOutVertically(tween(125, easing = FastOutSlowInEasing)) { -dir * it * 2 / 3 } +
                                                    fadeOut(tween(110, easing = FastOutSlowInEasing)),
                                            )
                                            .using(SizeTransform(clip = false))
                                    },
                                    label = "homeDownloadBtnCount",
                                ) { count ->
                                    Text(count.toString(), fontWeight = FontWeight.SemiBold)
                                }
                                Text(")", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            items(displayCards, key = { it.first }, contentType = { "media_card" }) { (cardKey, groupItems) ->
                val isAssetGroup = groupItems.size > 1
                var rememberedAssetId by remember(cardKey) { mutableStateOf(groupItems.first().id) }
                val selectedGroupAssets = if (isAssetGroup) groupItems.filter { it.id in selected } else emptyList()
                val activeFromSelected = selectedGroupAssets.firstOrNull()
                if (activeFromSelected != null && rememberedAssetId != activeFromSelected.id) {
                    rememberedAssetId = activeFromSelected.id
                }
                val item = activeFromSelected ?: groupItems.firstOrNull { it.id == rememberedAssetId } ?: groupItems.first()
                val isSelected = if (isAssetGroup) selectedGroupAssets.isNotEmpty() else item.id in selected
                val enabled = item.x?.available != false
                val customName = customNames[item.id]
                val output = outputFor(item)
                val ext = output?.extension ?: extFor(item)
                val namingQuality = namingQualityFor(item)
                val renderedName = remember(item, namingTemplate, customName, ext, namingQuality, output) {
                    FileNaming.render(item, namingTemplate, customName, ext, namingQuality, output)
                }
                val platformLabel = when {
                    item.netease != null -> "网易云音乐"
                    item.x != null -> "X"
                    item.externalPlatform != null -> item.externalPlatform.label
                    item.music -> "YT Music"
                    item.youtubeId != null -> "YouTube"
                    else -> "Bilibili"
                }
                val kindLabel = when {
                    item.x?.kind == "markdown" -> "正文"
                    item.x?.kind == "image" || item.isExternalImage -> "图片"
                    item.x?.kind == "gif" || item.isExternalUgoira -> "动图"
                    item.isExternalFile -> when (item.externalExtension?.lowercase()) {
                        ".osz" -> "谱面"
                        ".mp3", ".ogg", ".flac", ".wav", ".m4a" -> "音频"
                        ".mp4", ".mkv", ".webm", ".avi" -> "视频"
                        else -> "文件"
                    }
                    item.externalMediaKind == "audio" -> "音频"
                    item.x?.kind == "video" || item.externalMediaKind == "video" -> "视频"
                    item.music -> "音乐"
                    item.usesBridge -> "视频"
                    item.kind == "bangumi" -> "番剧"
                    item.kind == "course" -> "课程"
                    else -> "投稿"
                }

                SaltCard(
                    modifier = Modifier.animateItem(),
                    highlighted = isSelected,
                    onClick = if (enabled) ({
                        if (isAssetGroup) {
                            if (isSelected) groupItems.forEach { if (it.id in selected) onToggleItem(it.id, false) }
                            else onToggleItem(item.id, true)
                        } else {
                            onToggleItem(item.id, !isSelected)
                        }
                    }) else null,
                ) {
                    Column {
                        if (item.cover.isNotBlank()) {
                            Box(modifier = Modifier.padding(10.dp, 10.dp, 10.dp, 0.dp)) {
                                Cover(
                                    url = item.cover,
                                    modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                                    cornerRadius = 12.dp,
                                    decodeSize = CoverDecodeSize.Banner,
                                )
                                Row(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SaltPlatformBadge(platformLabel)
                                    SaltStatusBadge(kindLabel, BadgeTone.Neutral)
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SaltPlatformBadge(platformLabel)
                                SaltStatusBadge(kindLabel, BadgeTone.Neutral)
                            }
                        }

                        Row(
                            modifier = Modifier.padding(12.dp, 10.dp, 12.dp, 8.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SaltCheckbox(
                                checked = isSelected,
                                enabled = enabled,
                                onCheckedChange = { checked ->
                                    if (isAssetGroup) {
                                        if (checked) onToggleItem(item.id, true)
                                        else groupItems.forEach { if (it.id in selected) onToggleItem(it.id, false) }
                                    } else {
                                        onToggleItem(item.id, checked)
                                    }
                                },
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(item.title, style = MaterialTheme.typography.titleMedium)
                                if (isAssetGroup) {
                                    OsuAssetMultiSelectChips(
                                        groupItems = groupItems,
                                        selected = selected,
                                        onToggleAsset = { opt, checked ->
                                            if (checked) rememberedAssetId = opt.id
                                            onToggleItem(opt.id, checked)
                                        },
                                        modifier = Modifier.padding(top = 8.dp),
                                    )
                                } else if (item.partTitle.isNotBlank() && item.partTitle != item.title) {
                                    Text(
                                        text = item.partTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                }
                                if (item.x?.available == false) {
                                    Box(modifier = Modifier.padding(top = 6.dp)) {
                                        SaltStatusBadge("没有可下载的 MP4 格式", BadgeTone.Warning)
                                    }
                                }
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = item.x?.kind == "gif" && isSelected,
                                    enter = expandVertically(HomeExpandSpec) + fadeIn(tween(170)),
                                    exit = shrinkVertically(HomeShrinkSpec) + fadeOut(tween(130)),
                                ) {
                                    Box(modifier = Modifier.padding(top = 6.dp)) {
                                        ChoiceMenu("格式", listOf("MP4", "GIF"), if (item.id in gifIds) 1 else 0) { option ->
                                            onToggleGif(item.id, option == 1)
                                        }
                                    }
                                }
                                val doc = item.x?.document
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = doc != null && isSelected,
                                    enter = expandVertically(HomeExpandSpec) + fadeIn(tween(170)),
                                    exit = shrinkVertically(HomeShrinkSpec) + fadeOut(tween(130)),
                                ) {
                                    if (doc != null) {
                                        Surface(
                                            modifier = Modifier.padding(top = 6.dp),
                                            shape = RoundedCornerShape(10.dp),
                                            color = saltColors().subCard,
                                        ) {
                                            Column(
                                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Text(
                                                    text = doc.text,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    maxLines = 4,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (doc.truncated) {
                                                    Text(
                                                        text = "正文可能不完整",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                val isAudioSelected = isSelected && audioMode(item)
                                val isVideoSelected = isSelected && !audioMode(item) && videoMode(item)
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = isAudioSelected,
                                    enter = expandVertically(HomeExpandSpec) + fadeIn(tween(170)),
                                    exit = shrinkVertically(HomeShrinkSpec) + fadeOut(tween(130)),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(top = 6.dp),
                                    ) {
                                        val tracks = audioCache[item.id].orEmpty()
                                        if (item.netease != null) {
                                            val itemOptions = NeteaseQuality.variants(item)
                                            val selectedCode = namingQuality
                                            Box(modifier = Modifier.padding(bottom = 6.dp)) {
                                                ChoiceMenu(
                                                    if (mp3) "源音质" else "音质",
                                                    itemOptions.map { it.label },
                                                    itemOptions.indexOfFirst { it.quality == selectedCode }.coerceAtLeast(0),
                                                    trailingText = { MediaSize.format(itemOptions[it].estimatedBytes) },
                                                ) { index ->
                                                    onNeteaseQualitySelect(itemOptions[index].quality)
                                                }
                                            }
                                        } else {
                                            androidx.compose.animation.AnimatedVisibility(
                                                visible = tracks.isNotEmpty(),
                                                enter = expandVertically(HomeExpandSpec) + fadeIn(tween(160)),
                                                exit = shrinkVertically(HomeShrinkSpec) + fadeOut(tween(120)),
                                            ) {
                                                Box(modifier = Modifier.padding(bottom = 6.dp)) {
                                                    ChoiceMenu(
                                                        "音质",
                                                        listOf("自动最高") + tracks.map { it.label },
                                                        tracks.indexOfFirst { it.id == trackIds.getString(item.id) } + 1,
                                                    ) { index ->
                                                        onSelectTrack(item.id, if (index == 0) null else tracks[index - 1].id)
                                                    }
                                                }
                                            }
                                        }
                                        val audioSummary = if (item.netease != null && output != null && output.mp3Kbps > 0) {
                                            "MP3 ${output.mp3Kbps} kb/s  ${MediaSize.format(output.estimatedBytes)}"
                                        } else output?.summary
                                        var stableAudioSummary by remember(item.id) { mutableStateOf(audioSummary) }
                                        if (audioSummary != null) {
                                            stableAudioSummary = audioSummary
                                        }
                                        androidx.compose.animation.AnimatedVisibility(
                                            visible = audioSummary != null,
                                            enter = expandVertically(HomeExpandSpec) + fadeIn(tween(160)),
                                            exit = shrinkVertically(HomeShrinkSpec) + fadeOut(tween(120)),
                                        ) {
                                            stableAudioSummary?.let { summary ->
                                                SaltStatusBadge(summary, BadgeTone.Info)
                                            }
                                        }
                                    }
                                }
                                val liveSizeLabel = when {
                                    !isVideoSelected -> null
                                    sizeLoading || item.id !in sizes -> "正在估算…"
                                    else -> sizes[item.id]?.let { variant ->
                                        val burnProfile = MediaSize.resolveBurnProfile(
                                            item,
                                            biliDanmakuFormat,
                                            includeRegularDanmaku,
                                            includeAdvancedDanmaku,
                                        )
                                        if (burnProfile != DanmakuBurnProfile.None) {
                                            val prefix = MediaSize.burnProfileBadgePrefix(burnProfile)
                                            val burnText = variant.estimateBurn(burnProfile)?.let { "${prefix}约 ${MediaSize.format(it.nominalBytes)}" } ?: "${prefix}大小未知"
                                            "${variant.label}  $burnText"
                                        } else {
                                            "${variant.label}  ${MediaSize.format(variant.estimatedBytes)}"
                                        }
                                    } ?: "没有兼容画质，可选择音频"
                                }
                                var stableSizeLabel by remember(item.id) { mutableStateOf(liveSizeLabel ?: "正在估算…") }
                                if (liveSizeLabel != null) {
                                    stableSizeLabel = liveSizeLabel
                                }
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = isVideoSelected,
                                    enter = expandVertically(HomeExpandSpec) + fadeIn(tween(170)),
                                    exit = shrinkVertically(HomeShrinkSpec) + fadeOut(tween(130)),
                                ) {
                                    Box(modifier = Modifier.padding(top = 6.dp)) {
                                        SaltStatusBadge(stableSizeLabel, BadgeTone.Info)
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val displaySummary = if (isAssetGroup && selectedGroupAssets.size > 1) {
                                        val parts = selectedGroupAssets.joinToString("、") { opt ->
                                            opt.partTitle.ifBlank { opt.externalExtension.orEmpty() }
                                        }
                                        "已选 ${selectedGroupAssets.size} 项：$parts"
                                    } else {
                                        renderedName
                                    }
                                    Text(
                                        text = displaySummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (!(isAssetGroup && selectedGroupAssets.size > 1)) {
                                        SaltTextButton(
                                            onClick = { onRenameItem(item, renderedName.substringBeforeLast('.')) },
                                            compact = true,
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_edit),
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp),
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text("改名", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

        }
        if (hasMorePages) {
            item(key = "home_load_more", contentType = "load_more") {
                SaltTonalButton(
                    enabled = !loading,
                    onClick = onLoadMore,
                    modifier = Modifier.fillMaxWidth().animateItem(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    AnimatedContent(
                        targetState = if (loading) "加载中…" else if (search.active) "加载更多" else "加载更多视频",
                        transitionSpec = {
                            fadeIn(tween(160, easing = FastOutSlowInEasing)) togetherWith
                                fadeOut(tween(110, easing = FastOutSlowInEasing))
                        },
                        label = "homeLoadMoreLabel",
                    ) { label ->
                        Text(label)
                    }
                }
            }
        }
        item(key = "home_footer", contentType = "footer") {
            AnimatedVisibility(
                visible = !search.active,
                enter = fadeIn(tween(180, delayMillis = 60, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(65, easing = FastOutSlowInEasing)),
            ) {
                HomeCheersFooter()
            }
        }
    }

    val homeFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) homeFocusManager.clearFocus(force = false)
    }
    SaltTapOutsideToClearFocus(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = saltPagePadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = listContent,
        )
        HomeQuickAction(
            listState = listState,
            enabled = fabEnabledOnHome,
            position = quickFabPosition,
            step = quickStep,
            showParsingVisual = showFabSpinnerVisual,
            keepVisible = isQuickBusy || autoDownloadArmed,
            autoDownloadArmed = autoDownloadArmed,
            pulseTrigger = quickFabPulseTrigger,
            secondaryMode = secondaryFabMode,
            onCancelQueuedDownload = onCancelAutoDownload,
            onCloseResults = onCloseResults,
            onClick = onQuickFabClick,
        )
        val showHomeScrollFab = isActive && sortedMedia.size >= 4 && awayFromTopOnHome
        val homeScrollBottomOffset by animateDpAsState(
            targetValue = when {
                !fabEnabledOnHome -> 0.dp
                secondaryFabMode != HomeSecondaryFabMode.None -> 120.dp
                else -> 66.dp
            },
            animationSpec = spring(dampingRatio = 0.86f, stiffness = 440f),
            label = "homeScrollFabOffset",
        )
        SaltScrollProgressFab(
            visible = showHomeScrollFab,
            position = quickFabPosition,
            progress = homeScrollProgress,
            scrubberStyle = scrubberStyle,
            keepOpen = scrubberKeepOpen,
            enableQuickScrub = sortedMedia.size >= 5,
            indicatorForProgress = { p ->
                if (sortedMedia.isEmpty()) null
                else {
                    val idx = ScrollScrubberMath.progressToDataIndex(p, sortedMedia.size)
                    val target = sortedMedia[idx]
                    ScrollScrubIndicator(
                        primary = ScrollScrubberMath.formatTitleInitial(target.title),
                        secondary = "${idx + 1} / ${sortedMedia.size}",
                    )
                }
            },
            landmarksProvider = {
                ScrollScrubberMath.sampleDialLandmarks(sortedMedia.size) { idx ->
                    ScrollScrubberMath.formatTitleInitial(sortedMedia[idx].title) to "#${idx + 1}"
                }
            },
            isListScrolling = listState.isScrollInProgress,
            onScrollToTop = { homeScope.launch { smoothScrollToTop(listState) } },
            onScrubToProgress = { p ->
                if (sortedMedia.isNotEmpty()) {
                    val dataIdx = ScrollScrubberMath.progressToDataIndex(p, sortedMedia.size)
                    homeScope.launch { listState.scrollToItem(3 + dataIdx) }
                }
            },
            bottomExtraOffset = homeScrollBottomOffset,
        )
    }
}

@Composable
private fun HomeResultsDismissButton(hasSelection: Boolean, onSelectNone: () -> Unit, onCloseResults: () -> Unit) {
    val label = if (hasSelection) "取消" else "关闭"
    SaltTextButton(
        onClick = if (hasSelection) onSelectNone else onCloseResults,
        compact = true,
        modifier = Modifier.semantics { contentDescription = label },
    ) {
        AnimatedContent(
            targetState = !hasSelection,
            modifier = Modifier.clearAndSetSemantics { },
            transitionSpec = { heroModeTransition() },
            label = "homeResultsDismissAction",
        ) { closing ->
            Text(
                text = if (closing) "关闭" else "取消",
                color = if (closing) saltColors().error else LocalContentColor.current,
            )
        }
    }
}

private sealed interface HomePrimaryResultOption {
    data class Quality(val options: List<Variant>, val limit: Variant?) : HomePrimaryResultOption
    data class Format(val mp3: Boolean) : HomePrimaryResultOption
}

@Composable
private fun HomeResultOptions(
    isActive: Boolean,
    showModeMenu: Boolean,
    showAudioFormat: Boolean,
    mode: Int,
    mp3: Boolean,
    bitrate: Int,
    variants: List<Variant>,
    sizeLimit: Variant?,
    neteaseVariants: List<Variant>,
    neteaseQuality: Int,
    neteaseLoggedIn: Boolean,
    onModeChange: (Int) -> Unit,
    onMp3Change: (Boolean) -> Unit,
    onBitrateChange: (Int) -> Unit,
    onQualityCapSelect: (Int) -> Unit,
    onNeteaseQualitySelect: (Int) -> Unit,
) {
    val primaryOption = when {
        variants.isNotEmpty() -> HomePrimaryResultOption.Quality(variants, sizeLimit)
        showAudioFormat -> HomePrimaryResultOption.Format(mp3)
        else -> null
    }
    val showAdditionalFormat = showAudioFormat && primaryOption is HomePrimaryResultOption.Quality
    val showBitrate = mp3 && showAudioFormat
    if (!showModeMenu && primaryOption == null && neteaseVariants.isEmpty()) return

    var lastPrimaryOption by remember { mutableStateOf(primaryOption) }
    if (primaryOption != null) {
        SideEffect { lastPrimaryOption = primaryOption }
    }
    val showPrimary = primaryOption != null
    val primaryFraction by animateFloatAsState(
        targetValue = if (showPrimary) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.90f, stiffness = 440f),
        label = "homePrimaryOptionFraction",
    )

    val modeMenu: @Composable (Modifier) -> Unit = { modifier ->
        ChoiceMenu("内容", listOf("按链接类型", "视频", "音频"), mode, modifier = modifier, active = isActive, choose = onModeChange)
    }
    val primaryMenu: @Composable (Modifier, HomePrimaryResultOption?) -> Unit = { modifier, displayOption ->
        AnimatedContent(
            targetState = displayOption,
            modifier = modifier,
            transitionSpec = { heroModeTransition() },
            contentKey = { it?.javaClass ?: Unit },
            label = "homePrimaryResultOption",
        ) { option ->
            val active = isActive && showPrimary && option?.javaClass == primaryOption?.javaClass
            when (option) {
                is HomePrimaryResultOption.Quality -> HomeResultQualityMenu(
                    label = "画质",
                    variants = option.options,
                    selectedQuality = option.limit?.quality,
                    selectedValue = option.limit?.label,
                    active = active,
                    onSelect = onQualityCapSelect,
                )
                is HomePrimaryResultOption.Format -> HomeResultFormatMenu(option.mp3, active, onMp3Change)
                null -> Unit
            }
        }
    }

    val useLargeText = LocalDensity.current.fontScale >= 1.30f
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val containerWidth = maxWidth
        val canSideBySide = showModeMenu && containerWidth >= 260.dp && !useLargeText
        val hasPrimaryRow = showModeMenu || showPrimary
        Column {
            if (canSideBySide) {
                val p = primaryFraction.coerceIn(0f, 1f)
                val gap = 8.dp * p
                val halfWidth = ((containerWidth - 8.dp) / 2f).coerceAtLeast(0.dp)
                val rightWidth = halfWidth * p
                val leftWidth = (containerWidth - rightWidth - gap).coerceAtLeast(0.dp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    modeMenu(Modifier.width(leftWidth))
                    if (gap > 0.2.dp) Spacer(Modifier.width(gap))
                    if (rightWidth > 0.5.dp && (primaryOption ?: lastPrimaryOption) != null) {
                        val rightAlpha = (p * p * (3f - 2f * p)).coerceIn(0f, 1f)
                        Box(
                            modifier = Modifier
                                .width(rightWidth)
                                .clipToBounds()
                                .graphicsLayer {
                                    alpha = rightAlpha
                                    val s = 0.92f + 0.08f * p
                                    scaleX = s
                                    scaleY = s
                                    transformOrigin = TransformOrigin(1f, 0.5f)
                                },
                        ) {
                            primaryMenu(Modifier.requiredWidth(halfWidth), primaryOption ?: lastPrimaryOption)
                        }
                    }
                }
            } else {
                if (showModeMenu) modeMenu(Modifier.fillMaxWidth())
                AnimatedVisibility(
                    visible = showPrimary,
                    enter = HomeHeroExpand,
                    exit = HomeHeroShrink,
                ) {
                    Box(Modifier.padding(top = if (showModeMenu) 8.dp else 0.dp)) {
                        primaryMenu(Modifier.fillMaxWidth(), primaryOption ?: lastPrimaryOption)
                    }
                }
            }

            AnimatedVisibility(visible = showAdditionalFormat, enter = HomeHeroExpand, exit = HomeHeroShrink) {
                Box(Modifier.padding(top = if (hasPrimaryRow) 8.dp else 0.dp)) {
                    HomeResultFormatMenu(mp3, isActive && showAdditionalFormat, onMp3Change)
                }
            }
            AnimatedVisibility(visible = showBitrate, enter = HomeHeroExpand, exit = HomeHeroShrink) {
                val rates = AudioOutput.mp3Rates
                ChoiceMenu(
                    "码率", rates.map { "$it kb/s" }, rates.indexOf(bitrate).coerceAtLeast(0),
                    modifier = Modifier.fillMaxWidth().padding(top = if (hasPrimaryRow || showAdditionalFormat) 8.dp else 0.dp),
                    active = isActive && showBitrate,
                ) { onBitrateChange(rates[it]) }
            }
            if (neteaseVariants.isNotEmpty()) {
                val quality = neteaseQuality.takeIf { it > 0 } ?: neteaseVariants.first().quality
                Column(
                    modifier = Modifier.padding(top = if (hasPrimaryRow || showAdditionalFormat || showBitrate) 8.dp else 0.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    HomeResultQualityMenu(
                        label = if (mp3) "源音质" else "音质",
                        variants = neteaseVariants,
                        selectedQuality = quality,
                        selectedValue = NeteaseQuality.label(quality),
                        active = isActive,
                        onSelect = onNeteaseQualitySelect,
                    )
                    if (!neteaseLoggedIn) {
                        Text("登录后可下载会员与无损音质", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeResultFormatMenu(mp3: Boolean, active: Boolean, onSelect: (Boolean) -> Unit) {
    ChoiceMenu(
        "格式", listOf("保留原格式", "MP3"), if (mp3) 1 else 0,
        modifier = Modifier.fillMaxWidth(), alignEnd = true, active = active,
    ) { onSelect(it == 1) }
}

@Composable
private fun HomeResultQualityMenu(
    label: String,
    variants: List<Variant>,
    selectedQuality: Int?,
    selectedValue: String?,
    active: Boolean,
    onSelect: (Int) -> Unit,
) {
    ChoiceMenu(
        label = label,
        choices = variants.map { it.label },
        selected = variants.indexOfFirst { it.quality == selectedQuality },
        selectedValue = selectedValue,
        modifier = Modifier.fillMaxWidth(),
        alignEnd = true,
        active = active,
        trailingText = { MediaSize.format(variants[it].estimatedBytes) },
    ) { onSelect(variants[it].quality) }
}

@Composable
private fun HomeQuickAction(
    listState: LazyListState,
    enabled: Boolean,
    position: String,
    step: HomeQuickFabStep,
    showParsingVisual: Boolean,
    keepVisible: Boolean,
    autoDownloadArmed: Boolean,
    pulseTrigger: Int,
    secondaryMode: HomeSecondaryFabMode,
    onCancelQueuedDownload: () -> Unit,
    onCloseResults: () -> Unit,
    onClick: () -> Unit,
) {
    var visibleWhileScrolling by remember(listState, enabled, step) { mutableStateOf(true) }
    LaunchedEffect(listState, enabled, step) {
        if (!enabled) return@LaunchedEffect
        var anchor: Pair<Int, Int>? = null
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { current ->
                val previous = anchor
                val (index, offset) = current
                if (previous == null || (index == 0 && offset < 24)) {
                    visibleWhileScrolling = true
                    anchor = current
                } else if (index != previous.first || abs(offset - previous.second) >= 12) {
                    visibleWhileScrolling = index < previous.first ||
                        (index == previous.first && offset < previous.second)
                    anchor = current
                }
            }
    }

    val visible = enabled && (visibleWhileScrolling || keepVisible)
    SaltBottomFloatingAction(visible = visible, position = position) {
        Column(
            modifier = if (visible) Modifier else Modifier.clearAndSetSemantics { },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SaltHomeSecondaryFab(
                mode = secondaryMode,
                enabled = visible,
                onCancelQueuedDownload = onCancelQueuedDownload,
                onCloseResults = onCloseResults,
            )
            SaltQuickActionFab(
                step = step,
                showParsingVisual = showParsingVisual,
                autoDownloadArmed = autoDownloadArmed,
                pulseTrigger = pulseTrigger,
                onClick = onClick,
                enabled = visible,
            )
        }
    }
}

@Composable
private fun HomeDanmakuSplitRow(
    includeRegular: Boolean,
    includeAdvanced: Boolean,
    includeBvidIntro: Boolean,
    onExpand: () -> Unit,
    onToggleRegular: () -> Unit,
    onToggleAdvanced: () -> Unit,
    onToggleBvidIntro: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val expanded = includeRegular || includeAdvanced
    val splitProgress by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 460f),
        label = "homeDanmakuSplitProgress",
    )
    val density = LocalDensity.current
    val gapPx = with(density) { 8.dp.roundToPx() }
    val rowHeightPx = with(density) { 38.dp.roundToPx() }

    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            HomeOptionToggleBox(
                label = if (expanded) "普通弹幕" else "附带 B 站弹幕",
                checked = expanded && includeRegular,
                animateLabel = true,
                onClick = {
                    if (expanded) onToggleRegular() else onExpand()
                },
            )
            HomeOptionToggleBox(
                label = "高级弹幕",
                checked = expanded && includeAdvanced,
                enabled = expanded,
                onClick = {
                    if (expanded && splitProgress > 0.35f) onToggleAdvanced()
                },
                modifier = Modifier.graphicsLayer {
                    val t = splitProgress.coerceIn(0f, 1f)
                    alpha = ((t - 0.10f) / 0.90f).coerceIn(0f, 1f)
                    scaleY = 0.94f + 0.06f * t
                    clip = true
                },
            )
            HomeOptionToggleBox(
                label = if (expanded) "BV 号" else "原视频 BV 号",
                checked = includeBvidIntro,
                animateLabel = true,
                onClick = onToggleBvidIntro,
            )
        },
    ) { measurables, constraints ->
        val totalW = constraints.maxWidth.coerceAtLeast(0)
        val t = splitProgress.coerceIn(0f, 1f)
        val wTwo = ((totalW - gapPx) / 2f).coerceAtLeast(0f)
        val wThree = ((totalW - 2 * gapPx) / 3f).coerceAtLeast(0f)
        val w1 = (wTwo + (wThree - wTwo) * t).roundToInt().coerceAtLeast(0)
        val w3 = (wTwo + (wThree - wTwo) * t).roundToInt().coerceAtLeast(0)
        val gap12 = (gapPx * t).roundToInt().coerceAtLeast(0)
        val w2 = (totalW - w1 - w3 - gap12 - gapPx).coerceAtLeast(0)

        val p1 = measurables[0].measure(Constraints.fixed(w1, rowHeightPx))
        val p2 = if (t > 0.01f && w2 > 1) measurables[1].measure(Constraints.fixed(w2, rowHeightPx)) else null
        val p3 = measurables[2].measure(Constraints.fixed(w3, rowHeightPx))

        layout(totalW, rowHeightPx) {
            p1.placeRelative(0, 0)
            p2?.placeRelative(w1 + gap12, 0)
            p3.placeRelative((totalW - w3).coerceAtLeast(0), 0)
        }
    }
}

@Composable
private fun HomeVideoCompressSplitRow(
    enabled: Boolean,
    preset: VideoCompressionPreset,
    onToggleEnabled: () -> Unit,
    onSelectPreset: (VideoCompressionPreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val splitProgress by animateFloatAsState(
        targetValue = if (enabled) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 460f),
        label = "homeCompressSplitProgress",
    )
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val rowHeightPx = with(density) { 38.dp.roundToPx() }
    val presets = listOf(
        VideoCompressionPreset.Light,
        VideoCompressionPreset.Balanced,
        VideoCompressionPreset.Compact,
    )

    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            HomeOptionToggleBox(
                label = if (enabled) "压缩体积" else "压缩视频体积（尽量保持原画质）",
                checked = enabled,
                animateLabel = true,
                onClick = onToggleEnabled,
            )
            for (option in presets) {
                HomeOptionToggleBox(
                    label = option.label,
                    checked = enabled && preset == option,
                    enabled = enabled,
                    onClick = {
                        if (enabled && splitProgress > 0.35f) onSelectPreset(option)
                    },
                    modifier = Modifier.graphicsLayer {
                        val t = splitProgress.coerceIn(0f, 1f)
                        alpha = ((t - 0.10f) / 0.90f).coerceIn(0f, 1f)
                        scaleY = 0.94f + 0.06f * t
                        clip = true
                    },
                )
            }
        },
    ) { measurables, constraints ->
        val totalW = constraints.maxWidth.coerceAtLeast(0)
        val t = splitProgress.coerceIn(0f, 1f)
        val wFour = ((totalW - 3 * gapPx) / 4f).coerceAtLeast(0f)
        val wToggle = (totalW + (wFour - totalW) * t).roundToInt().coerceAtLeast(0)
        val gapScaled = (gapPx * t).roundToInt().coerceAtLeast(0)
        val remaining = (totalW - wToggle - gapScaled).coerceAtLeast(0)
        val wPreset = if (t > 0.01f) ((remaining - 2 * gapScaled) / 3).coerceAtLeast(0) else 0

        val pToggle = measurables[0].measure(Constraints.fixed(wToggle, rowHeightPx))
        val pPresets = if (t > 0.01f && wPreset > 1) {
            listOf(1, 2, 3).map { idx -> measurables[idx].measure(Constraints.fixed(wPreset, rowHeightPx)) }
        } else emptyList()

        layout(totalW, rowHeightPx) {
            pToggle.placeRelative(0, 0)
            pPresets.forEachIndexed { idx, placeable ->
                placeable.placeRelative(wToggle + gapScaled + idx * (wPreset + gapScaled), 0)
            }
        }
    }
}

@Composable
private fun HomeOptionToggleBox(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    animateLabel: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val salt = saltColors()
    val containerColor by animateColorAsState(
        targetValue = when {
            !enabled -> salt.subCard.copy(alpha = 0.65f)
            checked -> colors.primary.copy(alpha = if (salt.isDark) 0.22f else 0.13f)
            else -> salt.subCard
        },
        animationSpec = tween(170, easing = FastOutSlowInEasing),
        label = "homeOptToggleBg",
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            !enabled -> salt.subtleBorder.copy(alpha = 0.55f)
            checked -> colors.primary.copy(alpha = 0.72f)
            else -> salt.subtleBorder
        },
        animationSpec = tween(170, easing = FastOutSlowInEasing),
        label = "homeOptToggleBorder",
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            !enabled -> colors.onSurfaceVariant.copy(alpha = 0.45f)
            checked -> colors.primary
            else -> colors.onSurfaceVariant
        },
        animationSpec = tween(170, easing = FastOutSlowInEasing),
        label = "homeOptToggleFg",
    )
    SaltOutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 38.dp),
        enabled = enabled,
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = containerColor,
            disabledContentColor = contentColor,
        ),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 7.dp),
    ) {
        if (animateLabel) {
            AnimatedContent(
                targetState = label,
                transitionSpec = {
                    (fadeIn(tween(150, easing = FastOutSlowInEasing)) +
                        slideInVertically(tween(150, easing = FastOutSlowInEasing)) { it / 4 })
                        .togetherWith(
                            fadeOut(tween(100, easing = FastOutSlowInEasing)) +
                                slideOutVertically(tween(100, easing = FastOutSlowInEasing)) { -it / 4 },
                        )
                        .using(SizeTransform(clip = false))
                },
                contentAlignment = Alignment.Center,
                label = "homeOptToggleLabel",
            ) { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HomeCheersFooter() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = PageFooters.HOME_CHEERS_TEXT,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
            textAlign = TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeToolboxSheet(
    canImport: Boolean,
    onImport: () -> Unit,
    onCompressVideos: () -> Unit,
    localAudio: AudioToolboxActions,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val latestCanImport by rememberUpdatedState(canImport)
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var dismissed by remember { mutableStateOf(false) }

    fun finishDismiss() {
        if (dismissed || sheetState.isVisible || !scope.isActive) return
        dismissed = true
        onDismiss()
        pendingAction?.invoke()
    }

    fun dismissThen(action: () -> Unit) {
        if (dismissed || pendingAction != null || sheetState.targetValue == SheetValue.Hidden) return
        pendingAction = action
        scope.launch {
            try {
                sheetState.hide()
                finishDismiss()
            } finally {
                if (!dismissed && sheetState.targetValue != SheetValue.Hidden) pendingAction = null
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = ::finishDismiss,
        sheetState = sheetState,
        containerColor = saltColors().card,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { SaltBottomSheetDragHandle() },
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = pendingAction == null),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        ) {
            SaltCard {
                Box(modifier = if (canImport) Modifier else Modifier.alpha(0.55f).semantics { disabled() }) {
                    SaltItemRow(
                        iconRes = R.drawable.ic_download,
                        title = "导入链接文件（.txt）",
                        subtitle = "从文本文件批量导入多条下载链接",
                        onClick = if (canImport) ({ dismissThen { if (latestCanImport) onImport() } }) else null,
                    )
                }
                SaltInsetDivider()
                SaltItemRow(
                    iconRes = R.drawable.ic_video_placeholder,
                    title = "视频文件大小压缩",
                    subtitle = "尽量保持原画质音质，硬件加速压缩本地视频体积",
                    onClick = { dismissThen(onCompressVideos) },
                )
                SaltInsetDivider()
                SaltItemRow(
                    iconRes = R.drawable.ic_folder,
                    title = "解锁本地音频",
                    subtitle = "解密本地加密音频文件（NCM / QMC / KGM 等）",
                    onClick = { dismissThen(localAudio.unlock) },
                )
                SaltInsetDivider()
                SaltItemRow(
                    iconRes = R.drawable.ic_refresh,
                    title = "批量转码",
                    subtitle = "将多个本地音频统一转换格式与码率",
                    onClick = { dismissThen(localAudio.transcode) },
                )
                SaltInsetDivider()
                SaltItemRow(
                    iconRes = R.drawable.ic_edit,
                    title = "编辑标签与封面",
                    subtitle = "修改本地音频标题、歌手、专辑与封面",
                    onClick = { dismissThen(localAudio.editTags) },
                )
            }
        }
    }
}

@Composable
private fun HomeHeroSubmitButton(
    state: HomeHeroActionState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val searching = state.mode != HomeHeroActionMode.Parse
    SaltButton(
        enabled = !state.loading && state.canSubmit,
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    ) {
        AnimatedContent(
            targetState = state.showBusyVisual,
            transitionSpec = {
                (fadeIn(tween(150)) + scaleIn(initialScale = 0.90f, animationSpec = spring(dampingRatio = 0.72f, stiffness = 500f)))
                    .togetherWith(fadeOut(tween(110)) + scaleOut(targetScale = 0.90f, animationSpec = tween(100)))
            },
            label = "parseBtnContent",
        ) { isBusy ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(if (searching) "加载中…" else "解析中…")
                } else {
                    Text(if (searching) "搜索" else "解析链接")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OsuAssetMultiSelectChips(
    groupItems: List<MediaItem>,
    selected: Set<String>,
    onToggleAsset: (MediaItem, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val salt = saltColors()
    val haptics = LocalAppHaptics.current
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        groupItems.forEach { opt ->
            val checked = opt.id in selected
            val interactionSource = remember(opt.id) { MutableInteractionSource() }
            val bg by animateColorAsState(
                targetValue = if (checked) salt.accentSoftBg else salt.subCard,
                animationSpec = tween(180, easing = FastOutSlowInEasing),
                label = "osuChipBg",
            )
            val border by animateColorAsState(
                targetValue = if (checked) MaterialTheme.colorScheme.primary else salt.subtleBorder,
                animationSpec = tween(180, easing = FastOutSlowInEasing),
                label = "osuChipBorder",
            )
            val borderWidth by animateDpAsState(
                targetValue = if (checked) 1.5.dp else 1.dp,
                animationSpec = tween(160, easing = FastOutSlowInEasing),
                label = "osuChipBorderWidth",
            )
            val fg by animateColorAsState(
                targetValue = if (checked) salt.accentSoftFg else MaterialTheme.colorScheme.onSurfaceVariant,
                animationSpec = tween(180, easing = FastOutSlowInEasing),
                label = "osuChipFg",
            )
            val compactTitle = opt.partTitle.ifBlank { opt.title }
                .removePrefix("谱面")
                .ifBlank { "谱面" }
                .let { if (it == "文件") "谱面" else it }
            val ext = opt.externalExtension.orEmpty()
            val label = if (ext.isNotBlank() && !compactTitle.contains(ext, ignoreCase = true)) "$compactTitle ($ext)" else compactTitle
            val shape = RoundedCornerShape(9.dp)
            Surface(
                shape = shape,
                color = bg,
                border = BorderStroke(borderWidth, border),
                modifier = Modifier
                    .saltPressBounce(
                        interactionSource = interactionSource,
                        pressedScale = 0.93f,
                    )
                    .clip(shape)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = ripple(bounded = true),
                    ) {
                        haptics.perform(AppHapticKind.SubtleTick)
                        onToggleAsset(opt, !checked)
                    },
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = fg,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun GuideStep(step: String, title: String, desc: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SaltStatusBadge(step, BadgeTone.Accent)
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
