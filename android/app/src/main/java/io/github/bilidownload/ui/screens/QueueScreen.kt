package io.github.bilidownload.ui.screens

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bilidownload.*
import io.github.bilidownload.R
import io.github.bilidownload.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private val ActiveTaskStates = setOf("Queued", "Downloading", "Merging")
private val RetryableTaskStates = setOf("Paused", "Failed")
private val SessionFailureKinds = setOf("XSession", "YoutubeSession", "NeteaseSession")

private fun trackChangedLabel(entry: DownloadEntry) = if (entry.reparseAsAudio) "重选音轨" else "重新解析"

private fun sessionActionLabel(kind: String?): String = when (kind) {
    "XSession" -> "登录 X"
    "NeteaseSession" -> "登录网易云音乐"
    else -> "登录 YouTube"
}
private val QueueExpandSpec = spring<IntSize>(dampingRatio = 0.88f, stiffness = 440f)
private val QueueShrinkSpec = spring<IntSize>(dampingRatio = 0.92f, stiffness = 480f)
private val QueueItemFadeSpec = tween<Float>(180, easing = FastOutSlowInEasing)
private val QueueItemPlacementSpec = spring<IntOffset>(dampingRatio = 0.86f, stiffness = 460f)
private val CompactBtnShape = RoundedCornerShape(9.dp)
private val ComfortableBtnShape = RoundedCornerShape(10.dp)
private val ProgressClip2 = RoundedCornerShape(2.dp)
private val ProgressClip3 = RoundedCornerShape(3.dp)

@Composable
private fun QueuePercentText(progressProvider: () -> Float) {
    val pct by remember(progressProvider) {
        derivedStateOf { progressProvider().progressPercent() }
    }
    Text(
        text = "$pct%",
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun CompactQueueProgressStatusText(
    stateLabel: String,
    statusMessage: String,
    isFailed: Boolean,
    progressProvider: () -> Float,
    modifier: Modifier = Modifier,
) {
    val pct by remember(progressProvider) {
        derivedStateOf { progressProvider().progressPercent() }
    }
    Text(
        text = "$stateLabel $pct%  $statusMessage",
        style = MaterialTheme.typography.bodySmall,
        color = if (isFailed) saltColors().error else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QueueScreen(
    completedOnly: Boolean,
    isActive: Boolean,
    listState: LazyListState,
    quickFabPosition: String,
    entries: List<DownloadEntry>,
    visible: List<DownloadEntry>,
    progressFor: (DownloadEntry) -> StateFlow<DownloadEntry>?,
    observeProgress: Boolean,
    query: String,
    filter: QueueFilterState,
    onQueryChange: (String) -> Unit,
    onFilterChange: (QueueFilterState) -> Unit,
    batchInProgress: Boolean,
    onBatchAction: (QueueBatchAction) -> Unit,
    downloadMetrics: State<Map<String, DownloadTelemetry>>?,
    completedFileStates: Map<String?, CompletedFileState>,
    completedFileSizes: Map<String?, Long?>,
    completedFileRevision: Int,
    scrubberStyle: QuickScrubberStyle,
    scrubberKeepOpen: Boolean = true,
    onCheckCompletedFile: suspend (DownloadEntry) -> Unit,
    listDensity: String,
    selectionMode: Boolean,
    selectedIds: Set<String>,
    sessionState: SessionState,
    componentReady: Boolean,
    onEnterSelection: (String?) -> Unit,
    onToggleSelect: (String) -> Unit,
    onExitSelection: () -> Unit,
    onOpenFile: (DownloadEntry) -> Unit,
    onShare: (DownloadEntry) -> Unit,
    onReparseTrackChanged: (DownloadEntry) -> Unit,
    onRedownloadOther: (DownloadEntry) -> Unit,
    onPostBurnDanmaku: (DownloadEntry) -> Unit = {},
    onRedownload: (DownloadEntry) -> Unit,
    onManageSession: (String?) -> Unit,
    onLogin: (String) -> Unit,
    onRetryTask: (DownloadEntry) -> Unit,
    onPause: (String) -> Unit,
    onCancel: (String) -> Unit,
    onRemove: (String, Boolean) -> Unit,
    onGoHome: () -> Unit,
) {
    val haptics = LocalAppHaptics.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var filterSheetOpen by remember(isActive) { mutableStateOf(false) }
    var isScrubbing by remember { mutableStateOf(false) }
    var headerItemHeightPx by remember { mutableIntStateOf(0) }
    val collapseRangePx = remember(density) { with(density) { 104.dp.toPx() } }
    val selectionScrollCollapse by remember(listState, collapseRangePx) {
        derivedStateOf {
            computeSelectionHeaderCollapse(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                headerItemHeightPx = headerItemHeightPx,
                collapseRangePx = collapseRangePx,
            )
        }
    }
    val hasFilter = query.isNotBlank() || filter.hasActiveFilters
    val awayFromTop by rememberScrollAwayFromTop(listState = listState, thresholdIndex = 2)
    val scrollProgress by rememberLazyListScrollProgress(
        listState = listState,
        headerCount = 2,
        resetKey = listOf(completedOnly, listDensity, visible.size, filter.sortOrder),
    )
    val activeCount = remember(visible, completedOnly) {
        if (completedOnly) 0 else visible.count { it.state in ActiveTaskStates }
    }

    if (isActive && completedOnly && selectionMode) {
        BackHandler { onExitSelection() }
    }

    if (isActive && filterSheetOpen) {
        QueueFilterSheet(
            completedOnly = completedOnly,
            filter = filter,
            matchingCount = visible.size,
            totalCount = entries.size,
            onFilterChange = onFilterChange,
            onDismiss = { filterSheetOpen = false },
        )
    }

    val itemGap = when (listDensity) {
        "Compact" -> 8.dp
        "Comfortable" -> 12.dp
        else -> 10.dp
    }
    val cardContentType = remember(completedOnly, listDensity) {
        "card_${if (completedOnly) "done" else "queue"}_$listDensity"
    }

    val listContent: LazyListScope.() -> Unit = {
        item(key = "header", contentType = "header") {
            val isCompletedSelection = completedOnly && selectionMode
            val inlineHeaderAlpha by animateFloatAsState(
                targetValue = if (isCompletedSelection) 0f else 1f,
                animationSpec = tween(if (isCompletedSelection) 135 else 190, easing = FastOutSlowInEasing),
                label = "completedInlineHeaderAlpha",
            )
            val headerTitle = when {
                completedOnly -> "已完成"
                else -> "下载队列"
            }
            SaltPageTitleHeader(
                title = headerTitle,
                selectionMode = false,
                selectedCount = null,
                modifier = Modifier
                    .onSizeChanged { if (it.height > 0) headerItemHeightPx = it.height }
                    .graphicsLayer {
                        alpha = inlineHeaderAlpha
                        if (completedOnly) {
                            translationY = (1f - inlineHeaderAlpha) * (-8.dp.toPx())
                        }
                    }
                    .then(if (isCompletedSelection) Modifier.clearAndSetSemantics { } else Modifier),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (completedOnly) {
                        val badge = if (hasFilter) "共 ${visible.size}/${entries.size} 项" else "共 ${visible.size} 项"
                        SaltAnimatedAction(visible = !selectionMode) {
                            SaltStatusBadge(badge, if (visible.isNotEmpty()) BadgeTone.Success else BadgeTone.Neutral)
                        }
                        val selectionAvailable = visible.isNotEmpty() || selectionMode
                        SaltAnimatedAction(visible = selectionAvailable, startSpacing = 6.dp) {
                            val label = if (selectionMode) "取消" else "多选"
                            SaltTonalButton(
                                onClick = { if (!selectionMode) onEnterSelection(null) },
                                enabled = selectionAvailable && !selectionMode,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp).semantics { contentDescription = label },
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_checklist),
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text("多选", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }
                            }
                        }
                    } else {
                        SaltStatusBadge("进行中 $activeCount", if (activeCount > 0) BadgeTone.Info else BadgeTone.Neutral)
                        Spacer(Modifier.width(6.dp))
                        SaltStatusBadge(if (hasFilter) "队列 ${visible.size}/${entries.size}" else "队列 ${visible.size}", BadgeTone.Neutral)
                    }
                    SaltAnimatedAction(visible = !isCompletedSelection, startSpacing = 4.dp) {
                        QueueBatchMenu(completedOnly, entries, batchInProgress, onBatchAction)
                    }
                }
            }
        }

        item(key = "filters", contentType = "filters") {
            var searchHeightPx by remember { mutableIntStateOf(0) }
            val searchHeight = if (searchHeightPx == 0) 44.dp else with(LocalDensity.current) { searchHeightPx.toDp() }
            val filterMorphModifier = if (completedOnly && selectionMode) {
                Modifier.graphicsLayer {
                    val raw = ((selectionScrollCollapse - 0.12f) / 0.62f).coerceIn(0f, 1f)
                    val fade = 1f - (raw * raw * (3f - 2f * raw))
                    alpha = fade
                    val s = 0.90f + 0.10f * fade
                    scaleX = s
                    scaleY = s
                    translationX = (1f - fade) * 28.dp.toPx()
                    transformOrigin = TransformOrigin(1f, 0.5f)
                }
            } else {
                Modifier
            }
            Row(
                modifier = Modifier.fillMaxWidth().then(filterMorphModifier),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SaltTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = "搜索标题、歌手或文件名",
                    modifier = Modifier.weight(1f).onSizeChanged { searchHeightPx = it.height },
                    maxLines = 1,
                    showClear = true,
                    singleLine = true,
                )
                QueueFilterButton(activeCount = filter.activeFilterCount, height = searchHeight) {
                    if (isActive) {
                        focusManager.clearFocus()
                        filterSheetOpen = true
                    }
                }
            }
        }

        if (visible.isEmpty()) {
            item(key = "empty", contentType = "empty") {
                SaltEmptyState(
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(220, delayMillis = 60, easing = FastOutSlowInEasing),
                        placementSpec = spring(dampingRatio = 0.88f, stiffness = 420f),
                        fadeOutSpec = tween(140, easing = FastOutSlowInEasing),
                    ),
                    iconRes = if (completedOnly) R.drawable.ic_complete else R.drawable.ic_download,
                    title = when {
                        hasFilter && completedOnly -> "没有符合筛选条件的记录"
                        hasFilter -> "没有符合筛选条件的任务"
                        completedOnly -> "暂无已完成内容"
                        else -> "暂无下载任务"
                    },
                    actionLabel = if (hasFilter) "清除筛选" else "去解析链接",
                    onAction = if (hasFilter) ({
                        onQueryChange("")
                        onFilterChange(QueueFilterState())
                    }) else onGoHome,
                )
            }
        }

        items(visible, key = { it.id }, contentType = { cardContentType }) { row ->
            val stream = remember(row, progressFor) { if (completedOnly) null else progressFor(row) }
            val entry = if (observeProgress) stream?.collectAsStateWithLifecycle()?.value ?: row else stream?.value ?: row
            val fileMissing = completedOnly && (entry.uri.isNullOrBlank() || completedFileStates[entry.uri] == CompletedFileState.Missing)
            val fileSizeBytes = if (completedOnly) {
                CompletedVideoFiles.totalDisplaySizeBytes(entry, completedFileStates, completedFileSizes)
            } else null
            if (isActive && completedOnly && !isScrubbing && filter.fileFilter == CompletedFileFilter.All) {
                LaunchedEffect(entry.uri, entry.danmakuVideoUri, completedFileRevision) { onCheckCompletedFile(entry) }
            }
            val (stateLabel, tone) = when (entry.state) {
                "Downloading" -> "下载中" to BadgeTone.Info
                "Merging" -> (if (entry.audioOutput != null) "处理中" else "合并中") to BadgeTone.Info
                "Queued" -> "等待中" to BadgeTone.Neutral
                "Paused" -> "已暂停" to BadgeTone.Warning
                "Completed" -> "已完成" to BadgeTone.Success
                "Failed" -> "失败" to BadgeTone.Error
                "Canceled" -> "已取消" to BadgeTone.Neutral
                else -> entry.state to BadgeTone.Neutral
            }
            val platformLabel = when {
                entry.item.netease != null -> "网易云音乐"
                entry.item.x != null -> "X"
                entry.item.externalPlatform != null -> entry.item.externalPlatform.label
                entry.item.music -> "YT Music"
                entry.item.youtubeId != null -> "YouTube"
                else -> "Bilibili"
            }
            val isSecondStage = entry.state == "Merging"
            val progressProvider: () -> Float = if (completedOnly) {
                remember { { 1f } }
            } else {
                val latestProgress = rememberUpdatedState(entry.progress.coerceIn(0f, 1f))
                remember { { latestProgress.value } }
            }
            val fileName = entry.finalFileName ?: entry.outputFileName
            val downloadStatus = if (entry.state == "Downloading") {
                val telemetry by remember(entry.id, downloadMetrics) {
                    derivedStateOf { downloadMetrics?.value?.get(entry.id) }
                }
                remember(telemetry) { telemetry?.format() }
            } else null
            val statusMessage = if (entry.state == "Failed" && entry.message.contains("扩展")) {
                when (entry.failureKind) {
                    "YoutubeComponent", "YoutubeConnect", "XComponent" ->
                        if (componentReady) "组件已就绪，可重试。" else "需要下载媒体解析组件。"
                    "GifComponent", "AudioComponent", "AudioConnect" -> "处理组件已内置，可重试。"
                    else -> entry.message
                }
            } else {
                entry.message
            }
            val isSelected = completedOnly && selectionMode && entry.id in selectedIds
            val cardModifier = if (completedOnly) {
                Modifier.saltCombinedPressBounce(
                    onClick = {
                        if (selectionMode) onToggleSelect(entry.id)
                    },
                    onLongClick = {
                        if (!selectionMode) {
                            haptics.perform(AppHapticKind.LongPress)
                            onEnterSelection(entry.id)
                        }
                    },
                )
            } else {
                Modifier
            }

            val richListAnim = LocalVisualPerformance.current.richListAnimations
            SaltCard(
                modifier = if (richListAnim) {
                    cardModifier.animateItem(
                        fadeInSpec = QueueItemFadeSpec,
                        placementSpec = QueueItemPlacementSpec,
                        fadeOutSpec = QueueItemFadeSpec,
                    )
                } else {
                    cardModifier
                },
                highlighted = isSelected,
            ) {
                when (listDensity) {
                    "Compact" -> CompactQueueCardContent(
                        entry = entry,
                        completedOnly = completedOnly,
                        fileMissing = fileMissing,
                        fileSizeBytes = fileSizeBytes,
                        selectionMode = selectionMode,
                        isSelected = isSelected,
                        platformLabel = platformLabel,
                        stateLabel = stateLabel,
                        progressProvider = progressProvider,
                        fileName = fileName,
                        statusMessage = statusMessage,
                        downloadStatus = downloadStatus,
                        sessionState = sessionState,
                        onToggleSelect = { onToggleSelect(entry.id) },
                        onOpenFile = { onOpenFile(entry) },
                        onShare = { onShare(entry) },
                        onReparseTrackChanged = { onReparseTrackChanged(entry) },
                        onRedownloadOther = { onRedownloadOther(entry) },
                        onPostBurnDanmaku = { onPostBurnDanmaku(entry) },
                        onRedownload = { onRedownload(entry) },
                        onManageSession = { onManageSession(entry.failureKind) },
                        onLogin = { onLogin(entry.id) },
                        onRetryTask = { onRetryTask(entry) },
                        onPause = { onPause(entry.id) },
                        onRemove = { onRemove(entry.id, fileMissing) },
                    )

                    "Comfortable" -> ComfortableQueueCardContent(
                        entry = entry,
                        completedOnly = completedOnly,
                        fileMissing = fileMissing,
                        fileSizeBytes = fileSizeBytes,
                        selectionMode = selectionMode,
                        isSelected = isSelected,
                        platformLabel = platformLabel,
                        stateLabel = stateLabel,
                        tone = tone,
                        progressProvider = progressProvider,
                        fileName = fileName,
                        statusMessage = downloadStatus ?: statusMessage,
                        sessionState = sessionState,
                        onToggleSelect = { onToggleSelect(entry.id) },
                        onOpenFile = { onOpenFile(entry) },
                        onShare = { onShare(entry) },
                        onReparseTrackChanged = { onReparseTrackChanged(entry) },
                        onRedownloadOther = { onRedownloadOther(entry) },
                        onPostBurnDanmaku = { onPostBurnDanmaku(entry) },
                        onRedownload = { onRedownload(entry) },
                        onManageSession = { onManageSession(entry.failureKind) },
                        onLogin = { onLogin(entry.id) },
                        onRetryTask = { onRetryTask(entry) },
                        onPause = { onPause(entry.id) },
                        onCancel = { onCancel(entry.id) },
                        onRemove = { onRemove(entry.id, fileMissing) },
                    )

                    else -> StandardQueueCardContent(
                        entry = entry,
                        completedOnly = completedOnly,
                        fileMissing = fileMissing,
                        fileSizeBytes = fileSizeBytes,
                        selectionMode = selectionMode,
                        isSelected = isSelected,
                        platformLabel = platformLabel,
                        stateLabel = stateLabel,
                        tone = tone,
                        progressProvider = progressProvider,
                        fileName = fileName,
                        statusMessage = downloadStatus ?: statusMessage,
                        sessionState = sessionState,
                        onToggleSelect = { onToggleSelect(entry.id) },
                        onOpenFile = { onOpenFile(entry) },
                        onShare = { onShare(entry) },
                        onReparseTrackChanged = { onReparseTrackChanged(entry) },
                        onRedownloadOther = { onRedownloadOther(entry) },
                        onPostBurnDanmaku = { onPostBurnDanmaku(entry) },
                        onRedownload = { onRedownload(entry) },
                        onManageSession = { onManageSession(entry.failureKind) },
                        onLogin = { onLogin(entry.id) },
                        onRetryTask = { onRetryTask(entry) },
                        onPause = { onPause(entry.id) },
                        onCancel = { onCancel(entry.id) },
                        onRemove = { onRemove(entry.id, fileMissing) },
                    )
                }
                if (completedOnly && entry.publicationPending) {
                    Text(entry.message, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (completedOnly && entries.isNotEmpty()) {
            item(key = "completed_companion_footer", contentType = "footer") {
                CompletedCompanionFooter(savedCount = entries.size)
            }
        }
        if (!completedOnly) {
            item(key = "queue_tips_footer", contentType = "footer") {
                QueueTipsFooter()
            }
        }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) focusManager.clearFocus(force = false)
    }
    val showScrollToTop = visible.isNotEmpty() && awayFromTop
    SaltTapOutsideToClearFocus(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = saltPagePadding(),
            verticalArrangement = Arrangement.spacedBy(itemGap),
            content = listContent,
        )
        SaltScrollProgressFab(
            visible = isActive && showScrollToTop,
            position = quickFabPosition,
            progress = scrollProgress,
            scrubberStyle = scrubberStyle,
            keepOpen = scrubberKeepOpen,
            enableQuickScrub = visible.size >= 4,
            indicatorForProgress = { p ->
                if (visible.isEmpty()) null
                else {
                    val idx = ScrollScrubberMath.progressToDataIndex(p, visible.size)
                    val target = visible[idx]
                    val sizeBytes = CompletedVideoFiles.totalDisplaySizeBytes(target, completedFileStates, completedFileSizes)
                    val primary = when (filter.sortOrder) {
                        QueueSortOrder.TitleAsc -> ScrollScrubberMath.formatTitleInitial(target.item.title)
                        QueueSortOrder.SizeDesc, QueueSortOrder.SizeAsc -> ScrollScrubberMath.formatSizeBubble(sizeBytes)
                        QueueSortOrder.Newest, QueueSortOrder.Oldest -> {
                            val ts = target.completedAtMs.takeIf { it > 0L } ?: target.createdAtMs
                            ScrollScrubberMath.formatTimeBubble(ts)
                        }
                    }
                    ScrollScrubIndicator(primary = primary, secondary = "${idx + 1} / ${visible.size}")
                }
            },
            landmarksProvider = {
                ScrollScrubberMath.sampleDialLandmarks(visible.size) { idx ->
                    val target = visible[idx]
                    val sizeBytes = CompletedVideoFiles.totalDisplaySizeBytes(target, completedFileStates, completedFileSizes)
                    val label = when (filter.sortOrder) {
                        QueueSortOrder.TitleAsc -> ScrollScrubberMath.formatTitleInitial(target.item.title)
                        QueueSortOrder.SizeDesc, QueueSortOrder.SizeAsc -> ScrollScrubberMath.formatSizeBubble(sizeBytes)
                        QueueSortOrder.Newest, QueueSortOrder.Oldest -> {
                            val ts = target.completedAtMs.takeIf { it > 0L } ?: target.createdAtMs
                            ScrollScrubberMath.formatTimeShort(ts)
                        }
                    }
                    label to "#${idx + 1}"
                }
            },
            isListScrolling = listState.isScrollInProgress,
            onScrollToTop = { scope.launch { smoothScrollToTop(listState) } },
            onScrubToProgress = { p ->
                if (visible.isNotEmpty()) {
                    val dataIdx = ScrollScrubberMath.progressToDataIndex(p, visible.size)
                    scope.launch { listState.scrollToItem(2 + dataIdx) }
                }
            },
            onScrubbingChange = { isScrubbing = it },
        )
        if (completedOnly) {
            SaltSelectionFloatingTopBar(
                selectionMode = selectionMode,
                selectedCount = selectedIds.size,
                scrollCollapse = selectionScrollCollapse,
                query = query,
                onQueryChange = onQueryChange,
                activeFilterCount = filter.activeFilterCount,
                onOpenFilterSheet = {
                    if (isActive) {
                        focusManager.clearFocus()
                        filterSheetOpen = true
                    }
                },
                onExitSelection = onExitSelection,
                isListScrolling = listState.isScrollInProgress,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
}

@Composable
private fun QueueTipsFooter() {
    val haptics = LocalAppHaptics.current
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var clickableHintClicks by remember(prefs) {
        mutableIntStateOf(prefs.getInt(PageFooters.CLICKABLE_TIP_CLICKS_PREF_KEY, 0).coerceAtLeast(0))
    }
    var tipIndex by remember {
        mutableIntStateOf(PageFooters.pickInitialQueueTipIndex(clickableHintClicks))
    }
    var kaomojiIndex by remember {
        mutableIntStateOf(kotlin.random.Random.nextInt(PageFooters.queueKaomojis.size))
    }
    val tip = PageFooters.queueTips[tipIndex.coerceIn(0, PageFooters.queueTips.lastIndex)]
    val kaomoji = PageFooters.queueKaomojis[kaomojiIndex.coerceIn(0, PageFooters.queueKaomojis.lastIndex)]
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable {
                    haptics.perform(AppHapticKind.SubtleTick)
                    val nextClicks = if (PageFooters.isClickableHintTip(tipIndex)) {
                        (clickableHintClicks + 1).coerceAtMost(10).also { updated ->
                            clickableHintClicks = updated
                            prefs.edit().putInt(PageFooters.CLICKABLE_TIP_CLICKS_PREF_KEY, updated).apply()
                        }
                    } else {
                        clickableHintClicks
                    }
                    tipIndex = PageFooters.nextQueueTipIndex(tipIndex, nextClicks)
                    kaomojiIndex = PageFooters.nextDistinctIndex(kaomojiIndex, PageFooters.queueKaomojis.size)
                }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AnimatedContent(
                targetState = tip to kaomoji,
                transitionSpec = {
                    (fadeIn(tween(200, easing = FastOutSlowInEasing)) +
                        slideInVertically(tween(200, easing = FastOutSlowInEasing)) { it / 3 })
                        .togetherWith(
                            fadeOut(tween(130, easing = FastOutSlowInEasing)) +
                                slideOutVertically(tween(130, easing = FastOutSlowInEasing)) { -it / 3 },
                        )
                        .using(SizeTransform(clip = false))
                },
                label = "queueTipsFooter",
            ) { (currentTip, face) ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = currentTip,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.74f),
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = face,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.80f),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompletedCompanionFooter(savedCount: Int) {
    val haptics = LocalAppHaptics.current
    var kaomojiIndex by remember {
        mutableIntStateOf(kotlin.random.Random.nextInt(PageFooters.completedKaomojis.size))
    }
    val kaomoji = PageFooters.completedKaomojis[kaomojiIndex.coerceIn(0, PageFooters.completedKaomojis.lastIndex)]
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable {
                    haptics.perform(AppHapticKind.SubtleTick)
                    kaomojiIndex = PageFooters.nextDistinctIndex(kaomojiIndex, PageFooters.completedKaomojis.size)
                }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = PageFooters.completedCompanionLabel(savedCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                textAlign = TextAlign.Center,
            )
            AnimatedContent(
                targetState = kaomoji,
                transitionSpec = {
                    (fadeIn(tween(180, easing = FastOutSlowInEasing)) +
                        scaleIn(tween(180, easing = FastOutSlowInEasing), initialScale = 0.92f))
                        .togetherWith(
                            fadeOut(tween(120, easing = FastOutSlowInEasing)) +
                                scaleOut(tween(120, easing = FastOutSlowInEasing), targetScale = 0.92f),
                        )
                        .using(SizeTransform(clip = false))
                },
                label = "completedCompanionKaomoji",
            ) { face ->
                Text(
                    text = face,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.80f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
internal fun CompletedFileSizeBadge(bytes: Long?, deleted: Boolean, modifier: Modifier = Modifier) {
    val text = bytes?.takeIf { it > 0L }?.let(MediaSize::format) ?: return
    val textAlpha by animateFloatAsState(
        targetValue = if (deleted) 0.56f else 0.84f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "completedSizeAlpha",
    )
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(
            textDecoration = if (deleted) TextDecoration.LineThrough else TextDecoration.None,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = textAlpha),
        maxLines = 1,
        modifier = modifier,
    )
}

@Composable
private fun QueueFilterButton(activeCount: Int, height: Dp, onClick: () -> Unit) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val active = activeCount > 0
    val label = if (active) "筛选与排序，已启用 $activeCount 项筛选条件" else "筛选与排序"
    val fill by animateColorAsState(if (active) salt.accentSoftBg else salt.subCard, label = "queueFilterFill")
    val tint by animateColorAsState(if (active) salt.accentSoftFg else colors.onSurfaceVariant, label = "queueFilterTint")
    val outline by animateColorAsState(if (active) colors.primary else salt.subtleBorder, label = "queueFilterBorder")
    val interaction = remember { MutableInteractionSource() }
    Surface(
        onClick = onClick,
        modifier = Modifier.height(height)
            .semantics {
                role = Role.Button
                contentDescription = label
            }
            .saltPressBounce(interactionSource = interaction, pressedScale = 0.94f, pressedAlpha = 0.86f),
        shape = RoundedCornerShape(12.dp),
        color = fill,
        contentColor = tint,
        border = BorderStroke(1.dp, outline),
        interactionSource = interaction,
    ) {
        Row(
            modifier = Modifier.widthIn(min = 48.dp).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_filter), contentDescription = null, modifier = Modifier.size(20.dp))
            if (active) Text(activeCount.toString(), style = MaterialTheme.typography.labelMedium, modifier = Modifier.clearAndSetSemantics { })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QueueFilterSheet(
    completedOnly: Boolean,
    filter: QueueFilterState,
    matchingCount: Int,
    totalCount: Int,
    onFilterChange: (QueueFilterState) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var dismissing by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = saltColors().card,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { SaltBottomSheetDragHandle() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("筛选与排序", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Text(
                    "匹配 $matchingCount/$totalCount 项",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                val platforms = filter.platforms.takeUnless { QueuePlatform.All in it }.orEmpty()
                QueueFilterGroup("平台 / 来源") {
                    QueueFilterChips(
                        options = QueuePlatform.entries,
                        label = QueuePlatform::label,
                        isSelected = { if (it == QueuePlatform.All) platforms.isEmpty() else it in platforms },
                    ) { option ->
                        val next = when {
                            option == QueuePlatform.All -> emptySet()
                            option in platforms -> platforms - option
                            else -> platforms + option
                        }
                        onFilterChange(filter.copy(platforms = next))
                    }
                }
                QueueFilterGroup("媒体类型") {
                    QueueFilterChips(QueueMediaType.entries, QueueMediaType::label, { it == filter.mediaType }) {
                        onFilterChange(filter.copy(mediaType = it))
                    }
                }
                if (completedOnly) {
                    QueueFilterGroup("本地文件状态") {
                        QueueFilterSegments(CompletedFileFilter.entries, filter.fileFilter, CompletedFileFilter::label) {
                            onFilterChange(filter.copy(fileFilter = it))
                        }
                    }
                } else {
                    QueueFilterGroup("任务状态") {
                        QueueFilterChips(QueueTaskStateFilter.entries, QueueTaskStateFilter::label, { it == filter.taskState }) {
                            onFilterChange(filter.copy(taskState = it))
                        }
                    }
                }
                QueueFilterGroup("排序方式") {
                    if (completedOnly) {
                        QueueFilterChips(QueueSortOrder.entries, QueueSortOrder::label, { it == filter.sortOrder }) {
                            onFilterChange(filter.copy(sortOrder = it))
                        }
                    } else {
                        val queueSorts = remember { listOf(QueueSortOrder.Newest, QueueSortOrder.Oldest, QueueSortOrder.TitleAsc) }
                        QueueFilterSegments(queueSorts, filter.sortOrder, QueueSortOrder::label) {
                            onFilterChange(filter.copy(sortOrder = it))
                        }
                    }
                }
            }
            SaltButtonRow(
                first = { buttonModifier ->
                    SaltOutlinedButton(
                        onClick = { onFilterChange(QueueFilterState()) },
                        modifier = buttonModifier,
                        enabled = !filter.isDefault && !dismissing,
                    ) { Text("重置筛选") }
                },
                second = { buttonModifier ->
                    SaltButton(
                        onClick = {
                            if (dismissing) return@SaltButton
                            dismissing = true
                            scope.launch {
                                try {
                                    sheetState.hide()
                                    if (!sheetState.isVisible) onDismiss()
                                } finally {
                                    dismissing = false
                                }
                            }
                        },
                        modifier = buttonModifier,
                        enabled = !dismissing,
                    ) { Text("完成") }
                },
            )
        }
    }
}

@Composable
private fun QueueFilterGroup(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        content()
    }
}

@Composable
private fun <T : Enum<T>> QueueFilterSegments(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 264.dp || fontScale >= 1.25f) {
            QueueFilterChips(options, label, { it == selected }, onSelect)
        } else {
            SaltSegmentedControl(
                options = options.map { it.name to label(it) },
                selectedValue = selected.name,
                onSelect = { key -> onSelect(options.first { it.name == key }) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> QueueFilterChips(
    options: List<T>,
    label: (T) -> String,
    isSelected: (T) -> Boolean,
    onSelect: (T) -> Unit,
) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val haptics = LocalAppHaptics.current
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (option in options) {
                val selected = isSelected(option)
                val interaction = remember { MutableInteractionSource() }
                val fill by animateColorAsState(if (selected) salt.accentSoftBg else salt.subCard, label = "queueChipFill")
                val tint by animateColorAsState(if (selected) salt.accentSoftFg else colors.onSurfaceVariant, label = "queueChipTint")
                val outline by animateColorAsState(if (selected) colors.primary.copy(alpha = 0.45f) else salt.subtleBorder, label = "queueChipBorder")
                Surface(
                    selected = selected,
                    onClick = {
                        haptics.perform(AppHapticKind.SubtleTick)
                        onSelect(option)
                    },
                    modifier = Modifier
                        .heightIn(min = 34.dp)
                        .saltPressBounce(interactionSource = interaction, pressedScale = 0.94f, pressedAlpha = 0.86f),
                    shape = RoundedCornerShape(10.dp),
                    color = fill,
                    contentColor = tint,
                    border = BorderStroke(1.dp, outline),
                    interactionSource = interaction,
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label(option),
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueBatchMenu(completedOnly: Boolean, entries: List<DownloadEntry>, busy: Boolean,
                           onBatchAction: (QueueBatchAction) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val states = remember(entries) { entries.mapTo(HashSet()) { it.state } }
    val actions = if (completedOnly) listOf(QueueBatchAction.ClearCompleted) else listOf(
        QueueBatchAction.Pause, QueueBatchAction.Continue, QueueBatchAction.Retry, QueueBatchAction.ClearCanceled,
    )
    Box {
        SaltIconButton(
            onClick = { expanded = true },
            enabled = !busy && actions.any { action -> states.any(action::accepts) },
            modifier = Modifier.size(40.dp),
        ) {
            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = "批量操作")
        }
        SaltDropdownMenu(
            expanded = expanded && !busy,
            onDismissRequest = { expanded = false },
            alignEnd = true,
        ) {
            for (action in actions) {
                SaltDropdownMenuItem(
                    text = action.label,
                    enabled = states.any(action::accepts),
                    onClick = {
                        expanded = false
                        onBatchAction(action)
                    },
                )
            }
        }
    }
}

@Composable
private fun CompactQueueCardContent(
    entry: DownloadEntry,
    completedOnly: Boolean,
    fileMissing: Boolean,
    fileSizeBytes: Long?,
    selectionMode: Boolean,
    isSelected: Boolean,
    platformLabel: String,
    stateLabel: String,
    progressProvider: () -> Float,
    fileName: String?,
    statusMessage: String,
    downloadStatus: String?,
    sessionState: SessionState,
    onToggleSelect: () -> Unit,
    onOpenFile: () -> Unit,
    onShare: () -> Unit,
    onReparseTrackChanged: () -> Unit,
    onRedownloadOther: () -> Unit,
    onPostBurnDanmaku: () -> Unit = {},
    onRedownload: () -> Unit,
    onManageSession: () -> Unit,
    onLogin: () -> Unit,
    onRetryTask: () -> Unit,
    onPause: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (completedOnly) {
                AnimatedVisibility(
                    visible = selectionMode,
                    enter = expandHorizontally(QueueExpandSpec) + fadeIn(tween(150)),
                    exit = shrinkHorizontally(QueueShrinkSpec) + fadeOut(tween(120)),
                ) {
                    Box(modifier = Modifier.padding(end = 10.dp)) {
                        SaltCheckbox(checked = isSelected, onCheckedChange = { onToggleSelect() })
                    }
                }
            }
            Cover(
                url = entry.item.cover,
                modifier = Modifier.width(56.dp).height(38.dp),
                cornerRadius = 8.dp,
                decodeSize = CoverDecodeSize.Thumb,
            )
            Spacer(Modifier.width(10.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = entry.item.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SaltPlatformBadge(platformLabel, compact = true)
                    if (entry.state == "Completed") {
                        Text(
                            text = fileName ?: "已完成",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CompletedFileSizeBadge(fileSizeBytes, fileMissing)
                            AnimatedVisibility(
                                visible = fileMissing,
                                enter = expandHorizontally(QueueExpandSpec) + fadeIn(tween(170)),
                                exit = shrinkHorizontally(QueueShrinkSpec) + fadeOut(tween(120)),
                            ) {
                                Box(modifier = Modifier.padding(start = if (fileSizeBytes != null && fileSizeBytes > 0L) 6.dp else 0.dp)) {
                                    SaltStatusBadge(DeletedCompletedFileBadge, BadgeTone.Error)
                                }
                            }
                        }
                    } else {
                        CompactQueueProgressStatusText(
                            stateLabel = stateLabel,
                            statusMessage = statusMessage,
                            isFailed = entry.state == "Failed",
                            progressProvider = progressProvider,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = !(completedOnly && selectionMode),
                enter = expandHorizontally(QueueExpandSpec) + fadeIn(tween(150)),
                exit = shrinkHorizontally(QueueShrinkSpec) + fadeOut(tween(120)),
            ) {
                Row(
                    modifier = Modifier.padding(start = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (completedOnly) {
                        AnimatedContent(
                            targetState = fileMissing,
                            transitionSpec = {
                                (scaleIn(initialScale = 0.82f, animationSpec = spring(dampingRatio = 0.68f, stiffness = 500f)) + fadeIn(tween(160)))
                                    .togetherWith(scaleOut(targetScale = 0.82f, animationSpec = tween(110)) + fadeOut(tween(110)))
                            },
                            label = "compactCompletedPrimary",
                        ) { missing ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (missing) {
                                    Box(modifier = Modifier.padding(end = 2.dp)) {
                                        SaltIconButton(onClick = onRedownload, modifier = Modifier.size(34.dp)) {
                                            Icon(
                                                painterResource(R.drawable.ic_refresh),
                                                contentDescription = "重新下载",
                                                modifier = Modifier.size(17.dp),
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                } else {
                                    Box(modifier = Modifier.padding(end = 2.dp)) {
                                        SaltIconButton(onClick = onShare, modifier = Modifier.size(34.dp)) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_share),
                                                contentDescription = "分享",
                                                modifier = Modifier.size(17.dp),
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                    if (entry.canOpenFromCompleted) {
                                        Box(modifier = Modifier.padding(end = 2.dp)) {
                                            SaltIconButton(onClick = onOpenFile, modifier = Modifier.size(34.dp)) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_play),
                                                    contentDescription = if (entry.isAudioFile) "播放音频" else "打开文件",
                                                    modifier = Modifier.size(17.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val showOpen = entry.state == "Completed" && entry.canOpenFromCompleted
                        val showShare = entry.state == "Completed"
                        val compactRecovery = when {
                            entry.state == "Failed" && entry.failureKind == "TrackChanged" -> "reparse"
                            entry.state == "Failed" && entry.failureKind in SessionFailureKinds -> "session"
                            entry.state == "Failed" && AuthRecovery.needsLogin(entry.failureKind, sessionState) -> "bili"
                            else -> null
                        }
                        val compactPrimary = when {
                            entry.state == "Completed" -> null
                            entry.state in ActiveTaskStates -> "pause"
                            entry.state in RetryableTaskStates -> "retry"
                            else -> null
                        }

                        SaltAnimatedAction(visible = showShare, endSpacing = 2.dp) {
                            SaltIconButton(onClick = onShare, modifier = Modifier.size(34.dp)) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_share),
                                    contentDescription = "分享",
                                    modifier = Modifier.size(17.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        SaltAnimatedAction(visible = showOpen, endSpacing = 2.dp) {
                            SaltIconButton(onClick = onOpenFile, modifier = Modifier.size(34.dp)) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_play),
                                    contentDescription = if (entry.isAudioFile) "播放音频" else "打开文件",
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                        SaltAnimatedAction(visible = compactRecovery != null, endSpacing = 2.dp) {
                            when (compactRecovery) {
                                "reparse" -> SaltIconButton(onClick = onReparseTrackChanged, modifier = Modifier.size(34.dp)) {
                                    Icon(painterResource(R.drawable.ic_refresh), contentDescription = trackChangedLabel(entry), modifier = Modifier.size(17.dp))
                                }
                                "session" -> SaltIconButton(onClick = onManageSession, modifier = Modifier.size(34.dp)) {
                                    Icon(painterResource(R.drawable.ic_account), contentDescription = "登录", modifier = Modifier.size(17.dp))
                                }
                                "bili" -> SaltIconButton(onClick = onLogin, modifier = Modifier.size(34.dp)) {
                                    Icon(painterResource(R.drawable.ic_account), contentDescription = "登录 B 站", modifier = Modifier.size(17.dp))
                                }
                            }
                        }
                        SaltAnimatedAction(visible = compactPrimary != null, endSpacing = 2.dp) {
                            AnimatedContent(
                                targetState = compactPrimary,
                                transitionSpec = {
                                    (scaleIn(initialScale = 0.76f, animationSpec = spring(dampingRatio = 0.65f, stiffness = 520f)) + fadeIn(tween(150)))
                                        .togetherWith(scaleOut(targetScale = 0.76f, animationSpec = tween(110)) + fadeOut(tween(100)))
                                },
                                label = "compactPrimaryAction",
                            ) { action ->
                                when (action) {
                                    "pause" -> SaltIconButton(onClick = onPause, modifier = Modifier.size(34.dp)) {
                                        Icon(painterResource(R.drawable.ic_pause), contentDescription = "暂停", modifier = Modifier.size(17.dp))
                                    }
                                    "retry" -> SaltIconButton(onClick = onRetryTask, modifier = Modifier.size(34.dp)) {
                                        Icon(painterResource(R.drawable.ic_refresh), contentDescription = "重试", modifier = Modifier.size(17.dp))
                                    }
                                }
                            }
                        }
                    }
                    val canPostBurn = completedOnly && !fileMissing && entry.item.cid > 0 &&
                        !entry.item.usesBridge && entry.item.netease == null && entry.audioOutput == null
                    if (canPostBurn) {
                        Box(modifier = Modifier.padding(end = 2.dp)) {
                            SaltIconButton(onClick = onPostBurnDanmaku, modifier = Modifier.size(34.dp)) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_edit),
                                    contentDescription = "合成弹幕视频",
                                    modifier = Modifier.size(17.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                    Box(modifier = Modifier.padding(end = 2.dp)) {
                        SaltIconButton(onClick = onRedownloadOther, modifier = Modifier.size(34.dp)) {
                            Icon(
                                painter = painterResource(R.drawable.ic_download),
                                contentDescription = "下载其他格式",
                                modifier = Modifier.size(17.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    SaltIconButton(onClick = onRemove, modifier = Modifier.size(34.dp)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = "移除记录",
                            modifier = Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (!completedOnly) {
            androidx.compose.animation.AnimatedVisibility(
                visible = entry.state != "Completed",
                enter = expandVertically(QueueExpandSpec) + fadeIn(tween(160)),
                exit = shrinkVertically(QueueShrinkSpec) + fadeOut(tween(130)),
            ) {
                Column(modifier = Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SaltDualStageProgressBar(
                        progressProvider = progressProvider,
                        isSecondStage = entry.state == "Merging",
                        height = 4.dp,
                    )
                    if (downloadStatus != null) {
                        Text(downloadStatus, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StandardQueueCardContent(
    entry: DownloadEntry,
    completedOnly: Boolean,
    fileMissing: Boolean,
    fileSizeBytes: Long?,
    selectionMode: Boolean,
    isSelected: Boolean,
    platformLabel: String,
    stateLabel: String,
    tone: BadgeTone,
    progressProvider: () -> Float,
    fileName: String?,
    statusMessage: String,
    sessionState: SessionState,
    onToggleSelect: () -> Unit,
    onOpenFile: () -> Unit,
    onShare: () -> Unit,
    onReparseTrackChanged: () -> Unit,
    onRedownloadOther: () -> Unit,
    onPostBurnDanmaku: () -> Unit = {},
    onRedownload: () -> Unit,
    onManageSession: () -> Unit,
    onLogin: () -> Unit,
    onRetryTask: () -> Unit,
    onPause: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (completedOnly) {
                AnimatedVisibility(
                    visible = selectionMode,
                    enter = expandHorizontally(QueueExpandSpec) + fadeIn(tween(150)),
                    exit = shrinkHorizontally(QueueShrinkSpec) + fadeOut(tween(120)),
                ) {
                    Box(modifier = Modifier.padding(end = 10.dp)) {
                        SaltCheckbox(checked = isSelected, onCheckedChange = { onToggleSelect() })
                    }
                }
            }
            Cover(
                url = entry.item.cover,
                modifier = Modifier.width(72.dp).height(46.dp),
                cornerRadius = 9.dp,
                decodeSize = CoverDecodeSize.Thumb,
            )
            Spacer(Modifier.width(10.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SaltPlatformBadge(platformLabel, abbreviate = selectionMode)
                    val hasCompletedSize = completedOnly && fileSizeBytes != null && fileSizeBytes > 0L
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (completedOnly) CompletedFileSizeBadge(fileSizeBytes, fileMissing)
                        AnimatedVisibility(
                            visible = !(completedOnly && selectionMode && !fileMissing),
                            enter = fadeIn(tween(150)) + expandHorizontally(
                                animationSpec = spring(dampingRatio = 1.0f, stiffness = 460f),
                                expandFrom = Alignment.End,
                            ),
                            exit = fadeOut(tween(110)) + shrinkHorizontally(
                                animationSpec = spring(dampingRatio = 1.0f, stiffness = 480f),
                                shrinkTowards = Alignment.End,
                            ),
                        ) {
                            Box(modifier = Modifier.padding(start = if (hasCompletedSize) 6.dp else 0.dp)) {
                                AnimatedContent(
                                    targetState = if (fileMissing) DeletedCompletedFileBadge to BadgeTone.Error else stateLabel to tone,
                                    transitionSpec = {
                                        (fadeIn(tween(170)) + scaleIn(tween(170), initialScale = 0.90f)) togetherWith
                                            (fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.90f))
                                    },
                                    label = "standardStateBadge",
                                ) { (badgeLabel, badgeTone) ->
                                    SaltStatusBadge(badgeLabel, badgeTone)
                                }
                            }
                        }
                        if (!completedOnly && entry.state != "Completed") {
                            Box(modifier = Modifier.padding(start = 6.dp)) {
                                QueuePercentText(progressProvider)
                            }
                        }
                    }
                }
                Text(
                    text = entry.item.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = if (completedOnly) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = fileName?.takeIf { it.isNotBlank() }
                    ?: entry.item.partTitle.takeIf { it.isNotBlank() && it != entry.item.title }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (!completedOnly) {
            androidx.compose.animation.AnimatedVisibility(
                visible = entry.state != "Completed",
                enter = expandVertically(QueueExpandSpec) + fadeIn(tween(160)),
                exit = shrinkVertically(QueueShrinkSpec) + fadeOut(tween(130)),
            ) {
                Column(
                    modifier = Modifier.padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SaltDualStageProgressBar(
                        progressProvider = progressProvider,
                        isSecondStage = entry.state == "Merging",
                        height = 5.dp,
                    )
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (entry.state == "Failed") saltColors().error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        androidx.compose.animation.AnimatedVisibility(
            visible = !(completedOnly && selectionMode),
            enter = expandVertically(QueueExpandSpec) + fadeIn(tween(160)),
            exit = shrinkVertically(QueueShrinkSpec) + fadeOut(tween(130)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (completedOnly) {
                        AnimatedContent(
                            targetState = fileMissing,
                            transitionSpec = {
                                (scaleIn(initialScale = 0.88f, animationSpec = spring(dampingRatio = 0.72f, stiffness = 480f)) + fadeIn(tween(170)))
                                    .togetherWith(scaleOut(targetScale = 0.88f, animationSpec = tween(120)) + fadeOut(tween(110)))
                            },
                            label = "standardCompletedPrimary",
                        ) { missing ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (missing) {
                                    Box(modifier = Modifier.padding(end = 6.dp)) {
                                        SaltButton(
                                            onClick = onRedownload,
                                            shape = CompactBtnShape,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                            modifier = Modifier.height(34.dp),
                                        ) {
                                            Icon(painterResource(R.drawable.ic_refresh), contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("重新下载", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                } else {
                                    Box(modifier = Modifier.padding(end = 6.dp)) {
                                        SaltButton(
                                            onClick = onShare,
                                            shape = CompactBtnShape,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                            modifier = Modifier.height(34.dp),
                                        ) {
                                            Icon(painterResource(R.drawable.ic_share), contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("分享", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                    if (entry.canOpenFromCompleted) {
                                        Box(modifier = Modifier.padding(end = 6.dp)) {
                                            SaltTonalButton(
                                                onClick = onOpenFile,
                                                shape = CompactBtnShape,
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.height(34.dp),
                                            ) {
                                                Icon(painterResource(R.drawable.ic_play), contentDescription = null, modifier = Modifier.size(14.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(if (entry.isAudioFile) "播放" else "打开", style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val isCompleted = entry.state == "Completed"
                        val showOpen = isCompleted && entry.canOpenFromCompleted
                        val showReparse = !isCompleted && entry.state == "Failed" && entry.failureKind == "TrackChanged"
                        val showManageSession = !isCompleted && entry.state == "Failed" && entry.failureKind in SessionFailureKinds
                        val showLogin = !isCompleted && entry.state == "Failed" && !showManageSession && AuthRecovery.needsLogin(entry.failureKind, sessionState)
                        val primaryQueueAction = when {
                            isCompleted -> null
                            entry.state in ActiveTaskStates -> "pause"
                            entry.state in RetryableTaskStates -> "retry"
                            else -> null
                        }
                        val showCancel = !isCompleted && entry.state != "Canceled"

                        SaltAnimatedAction(visible = isCompleted, endSpacing = 6.dp) {
                            SaltButton(
                                onClick = onShare,
                                shape = CompactBtnShape,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Icon(painterResource(R.drawable.ic_share), contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("分享", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        SaltAnimatedAction(visible = showOpen, endSpacing = 6.dp) {
                            SaltTonalButton(
                                onClick = onOpenFile,
                                shape = CompactBtnShape,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Icon(painterResource(R.drawable.ic_play), contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (entry.isAudioFile) "播放" else "打开", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        SaltAnimatedAction(visible = showReparse, endSpacing = 6.dp) {
                            SaltTonalButton(
                                onClick = onReparseTrackChanged,
                                shape = CompactBtnShape,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Text(trackChangedLabel(entry), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        SaltAnimatedAction(visible = showManageSession, endSpacing = 6.dp) {
                            SaltTonalButton(
                                onClick = onManageSession,
                                shape = CompactBtnShape,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Text(sessionActionLabel(entry.failureKind), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        SaltAnimatedAction(visible = showLogin, endSpacing = 6.dp) {
                            SaltTonalButton(
                                onClick = onLogin,
                                shape = CompactBtnShape,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Text("登录 B 站", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        SaltAnimatedAction(visible = primaryQueueAction != null, endSpacing = 6.dp) {
                            AnimatedContent(
                                targetState = primaryQueueAction,
                                transitionSpec = {
                                    (scaleIn(initialScale = 0.84f, animationSpec = spring(dampingRatio = 0.68f, stiffness = 500f)) + fadeIn(tween(150)))
                                        .togetherWith(scaleOut(targetScale = 0.84f, animationSpec = tween(110)) + fadeOut(tween(100)))
                                },
                                label = "standardPrimaryAction",
                            ) { action ->
                                when (action) {
                                    "pause" -> SaltTonalButton(
                                        onClick = onPause,
                                        shape = CompactBtnShape,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.height(34.dp),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_pause), contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("暂停", style = MaterialTheme.typography.labelMedium)
                                    }
                                    "retry" -> SaltTonalButton(
                                        onClick = onRetryTask,
                                        shape = CompactBtnShape,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.height(34.dp),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_refresh), contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("重试", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                        SaltAnimatedAction(visible = showCancel, endSpacing = 6.dp) {
                            SaltTextButton(
                                onClick = onCancel,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Text("取消", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                    val canPostBurn = completedOnly && !fileMissing && entry.item.cid > 0 &&
                        !entry.item.usesBridge && entry.item.netease == null && entry.audioOutput == null
                    if (canPostBurn) {
                        Box(modifier = Modifier.padding(end = 6.dp)) {
                            SaltTonalButton(
                                onClick = onPostBurnDanmaku,
                                shape = CompactBtnShape,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Text("合成弹幕", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                    Box(modifier = Modifier.padding(end = 6.dp)) {
                        SaltTonalButton(
                            onClick = onRedownloadOther,
                            shape = CompactBtnShape,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("其他格式", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                SaltIconButton(onClick = onRemove, modifier = Modifier.size(34.dp)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = "移除记录",
                        modifier = Modifier.size(17.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComfortableQueueCardContent(
    entry: DownloadEntry,
    completedOnly: Boolean,
    fileMissing: Boolean,
    fileSizeBytes: Long?,
    selectionMode: Boolean,
    isSelected: Boolean,
    platformLabel: String,
    stateLabel: String,
    tone: BadgeTone,
    progressProvider: () -> Float,
    fileName: String?,
    statusMessage: String,
    sessionState: SessionState,
    onToggleSelect: () -> Unit,
    onOpenFile: () -> Unit,
    onShare: () -> Unit,
    onReparseTrackChanged: () -> Unit,
    onRedownloadOther: () -> Unit,
    onPostBurnDanmaku: () -> Unit = {},
    onRedownload: () -> Unit,
    onManageSession: () -> Unit,
    onLogin: () -> Unit,
    onRetryTask: () -> Unit,
    onPause: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.Top,
        ) {
            if (completedOnly) {
                AnimatedVisibility(
                    visible = selectionMode,
                    enter = expandHorizontally(QueueExpandSpec) + fadeIn(tween(150)),
                    exit = shrinkHorizontally(QueueShrinkSpec) + fadeOut(tween(120)),
                ) {
                    Box(modifier = Modifier.padding(end = 12.dp)) {
                        SaltCheckbox(checked = isSelected, onCheckedChange = { onToggleSelect() })
                    }
                }
            }
            Cover(
                url = entry.item.cover,
                modifier = Modifier.width(92.dp).height(58.dp),
                cornerRadius = 10.dp,
                decodeSize = CoverDecodeSize.Thumb,
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    SaltPlatformBadge(platformLabel, abbreviate = selectionMode)
                    val hasCompletedSize = completedOnly && fileSizeBytes != null && fileSizeBytes > 0L
                    Column(
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (completedOnly) CompletedFileSizeBadge(fileSizeBytes, fileMissing)
                            AnimatedVisibility(
                                visible = !(completedOnly && selectionMode && !fileMissing),
                                enter = fadeIn(tween(150)) + expandHorizontally(
                                    animationSpec = spring(dampingRatio = 1.0f, stiffness = 460f),
                                    expandFrom = Alignment.End,
                                ),
                                exit = fadeOut(tween(110)) + shrinkHorizontally(
                                    animationSpec = spring(dampingRatio = 1.0f, stiffness = 480f),
                                    shrinkTowards = Alignment.End,
                                ),
                            ) {
                                Box(modifier = Modifier.padding(start = if (hasCompletedSize) 6.dp else 0.dp)) {
                                    AnimatedContent(
                                        targetState = if (fileMissing) DeletedCompletedFileBadge to BadgeTone.Error else stateLabel to tone,
                                        transitionSpec = {
                                            (fadeIn(tween(170)) + scaleIn(tween(170), initialScale = 0.90f)) togetherWith
                                                (fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.90f))
                                        },
                                        label = "comfortableStateBadge",
                                    ) { (badgeLabel, badgeTone) ->
                                        SaltStatusBadge(badgeLabel, badgeTone)
                                    }
                                }
                            }
                        }
                        if (!completedOnly && entry.state != "Completed") {
                            QueuePercentText(progressProvider)
                        }
                    }
                }
                Text(
                    text = entry.item.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.item.partTitle.isNotBlank() && entry.item.partTitle != entry.item.title) {
                    Text(
                        text = entry.item.partTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!fileName.isNullOrBlank()) {
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (!completedOnly) {
            androidx.compose.animation.AnimatedVisibility(
                visible = entry.state != "Completed",
                enter = expandVertically(QueueExpandSpec) + fadeIn(tween(160)),
                exit = shrinkVertically(QueueShrinkSpec) + fadeOut(tween(130)),
            ) {
                Column(
                    modifier = Modifier.padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SaltDualStageProgressBar(
                        progressProvider = progressProvider,
                        isSecondStage = entry.state == "Merging",
                        height = 6.dp,
                    )
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (entry.state == "Failed") saltColors().error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        androidx.compose.animation.AnimatedVisibility(
            visible = !(completedOnly && selectionMode),
            enter = expandVertically(QueueExpandSpec) + fadeIn(tween(160)),
            exit = shrinkVertically(QueueShrinkSpec) + fadeOut(tween(130)),
        ) {
            Column(
                modifier = Modifier.padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SaltInsetDivider(Modifier.padding(horizontal = 0.dp))

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (completedOnly) {
                        AnimatedContent(
                            targetState = fileMissing,
                            transitionSpec = {
                                (scaleIn(initialScale = 0.88f, animationSpec = spring(dampingRatio = 0.72f, stiffness = 480f)) + fadeIn(tween(170)))
                                    .togetherWith(scaleOut(targetScale = 0.88f, animationSpec = tween(120)) + fadeOut(tween(110)))
                            },
                            label = "comfortableCompletedPrimary",
                        ) { missing ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (missing) {
                                    Box(modifier = Modifier.padding(end = 8.dp)) {
                                        SaltButton(
                                            onClick = onRedownload,
                                            shape = ComfortableBtnShape,
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                        ) {
                                            Icon(painterResource(R.drawable.ic_refresh), contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("重新下载")
                                        }
                                    }
                                } else {
                                    Box(modifier = Modifier.padding(end = 8.dp)) {
                                        SaltButton(
                                            onClick = onShare,
                                            shape = ComfortableBtnShape,
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                        ) {
                                            Icon(painterResource(R.drawable.ic_share), contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text(if (entry.isAudioFile) "分享音频" else if (entry.item.x != null || entry.item.isExternalDirectMedia) "分享文件" else "分享视频")
                                        }
                                    }
                                    if (entry.canOpenFromCompleted) {
                                        Box(modifier = Modifier.padding(end = 8.dp)) {
                                            SaltTonalButton(
                                                onClick = onOpenFile,
                                                shape = ComfortableBtnShape,
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                            ) {
                                                Icon(painterResource(R.drawable.ic_play), contentDescription = null, modifier = Modifier.size(15.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(if (entry.isAudioFile) "播放音频" else "打开文件")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val isCompleted = entry.state == "Completed"
                        val showOpen = isCompleted && entry.canOpenFromCompleted
                        val showReparse = !isCompleted && entry.state == "Failed" && entry.failureKind == "TrackChanged"
                        val showManageSession = !isCompleted && entry.state == "Failed" && entry.failureKind in SessionFailureKinds
                        val showLogin = !isCompleted && entry.state == "Failed" && !showManageSession && AuthRecovery.needsLogin(entry.failureKind, sessionState)
                        val primaryQueueAction = when {
                            isCompleted -> null
                            entry.state in ActiveTaskStates -> "pause"
                            entry.state in RetryableTaskStates -> "retry"
                            else -> null
                        }
                        val showCancel = !isCompleted && entry.state != "Canceled"

                        SaltAnimatedAction(visible = isCompleted, endSpacing = 8.dp) {
                            SaltButton(
                                onClick = onShare,
                                shape = ComfortableBtnShape,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            ) {
                                Icon(painterResource(R.drawable.ic_share), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (entry.isAudioFile) "分享音频" else if (entry.item.x != null || entry.item.isExternalDirectMedia) "分享文件" else "分享视频")
                            }
                        }
                        SaltAnimatedAction(visible = showOpen, endSpacing = 8.dp) {
                            SaltTonalButton(
                                onClick = onOpenFile,
                                shape = ComfortableBtnShape,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                Icon(painterResource(R.drawable.ic_play), contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (entry.isAudioFile) "播放音频" else "打开文件")
                            }
                        }
                        SaltAnimatedAction(visible = showReparse, endSpacing = 8.dp) {
                            SaltTonalButton(
                                onClick = onReparseTrackChanged,
                                shape = ComfortableBtnShape,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(trackChangedLabel(entry))
                            }
                        }
                        SaltAnimatedAction(visible = showManageSession, endSpacing = 8.dp) {
                            SaltTonalButton(
                                onClick = onManageSession,
                                shape = ComfortableBtnShape,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(sessionActionLabel(entry.failureKind))
                            }
                        }
                        SaltAnimatedAction(visible = showLogin, endSpacing = 8.dp) {
                            SaltTonalButton(
                                onClick = onLogin,
                                shape = ComfortableBtnShape,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("登录 B 站")
                            }
                        }
                        SaltAnimatedAction(visible = primaryQueueAction != null, endSpacing = 8.dp) {
                            AnimatedContent(
                                targetState = primaryQueueAction,
                                transitionSpec = {
                                    (scaleIn(initialScale = 0.84f, animationSpec = spring(dampingRatio = 0.68f, stiffness = 500f)) + fadeIn(tween(150)))
                                        .togetherWith(scaleOut(targetScale = 0.84f, animationSpec = tween(110)) + fadeOut(tween(100)))
                                },
                                label = "comfortablePrimaryAction",
                            ) { action ->
                                when (action) {
                                    "pause" -> SaltTonalButton(
                                        onClick = onPause,
                                        shape = ComfortableBtnShape,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_pause), contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("暂停")
                                    }
                                    "retry" -> SaltTonalButton(
                                        onClick = onRetryTask,
                                        shape = ComfortableBtnShape,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_refresh), contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("继续 / 重试")
                                    }
                                }
                            }
                        }
                        SaltAnimatedAction(visible = showCancel, endSpacing = 8.dp) {
                            SaltTextButton(onClick = onCancel) { Text("取消") }
                        }
                    }

                    val canPostBurn = completedOnly && !fileMissing && entry.item.cid > 0 &&
                        !entry.item.usesBridge && entry.item.netease == null && entry.audioOutput == null
                    if (canPostBurn) {
                        Box(modifier = Modifier.padding(end = 8.dp)) {
                            SaltTonalButton(
                                onClick = onPostBurnDanmaku,
                                shape = ComfortableBtnShape,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("合成弹幕")
                            }
                        }
                    }
                    Box(modifier = Modifier.padding(end = 8.dp)) {
                        SaltTonalButton(
                            onClick = onRedownloadOther,
                            shape = ComfortableBtnShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("下载其他格式")
                        }
                    }

                    SaltTextButton(onClick = onRemove) {
                        Icon(painterResource(R.drawable.ic_delete), contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("移除记录")
                    }
                }
            }
        }
    }
}

private sealed interface FormatLoadState<out T> {
    data object Idle : FormatLoadState<Nothing>
    data object Loading : FormatLoadState<Nothing>
    data class Ready<T>(val data: T) : FormatLoadState<T>
    data class Error(val message: String) : FormatLoadState<Nothing>
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RedownloadFormatSheet(
    entry: DownloadEntry,
    onDismiss: () -> Unit,
    onLoadVariants: suspend (MediaItem) -> List<Variant>,
    onLoadAudio: suspend (MediaItem) -> List<AudioTrack>,
    onLoadCollectionAssets: suspend (MediaItem) -> List<MediaItem> = { emptyList() },
    onOpenInParse: (Boolean) -> Unit,
    onEnqueue: (item: MediaItem, cap: Int, formatId: String?, audio: AudioOutput?, extension: String) -> Unit,
) {
    val item = entry.item
    val x = item.x
    val isGif = x?.kind == "gif"
    val isAssetCollection = item.externalPlatform == BridgePlatform.Osu ||
        item.isExternalDirectAttachment ||
        (x != null && (x.kind == "image" || x.kind == "markdown"))
    val canVideo = !isAssetCollection && item.netease == null && item.externalPlatform?.audioOnly != true &&
        !item.isExternalAudioItem && (x == null || x.kind == "video")
    val canAudio = !isAssetCollection && (item.netease != null || x == null || (x.kind == "video" && x.audio))
    val modeOptions = remember(entry.id) {
        when {
            isAssetCollection -> emptyList()
            isGif -> listOf("mp4" to "原始 MP4", "gif" to "动图 GIF")
            canVideo && canAudio -> listOf("video" to "视频", "audio" to "原音", "mp3" to "MP3")
            canVideo -> listOf("video" to "视频")
            canAudio -> listOf("audio" to "原音", "mp3" to "MP3")
            else -> emptyList()
        }
    }
    var selectedMode by rememberSaveable(entry.id) {
        mutableStateOf(
            when {
                isAssetCollection -> "assets"
                isGif -> if (entry.outputFileName?.endsWith(".gif", true) == true) "mp4" else "gif"
                canVideo && canAudio -> if (entry.audioOutput == null) "audio" else "video"
                modeOptions.isNotEmpty() -> modeOptions.first().first
                else -> "direct"
            },
        )
    }
    var videoState by remember(entry.id) { mutableStateOf<FormatLoadState<List<Variant>>>(FormatLoadState.Idle) }
    var audioState by remember(entry.id) { mutableStateOf<FormatLoadState<List<AudioTrack>>>(FormatLoadState.Idle) }
    var assetsState by remember(entry.id) { mutableStateOf<FormatLoadState<List<MediaItem>>>(FormatLoadState.Idle) }
    var selectedQuality by rememberSaveable(entry.id) { mutableStateOf<Int?>(null) }
    var selectedTrackId by rememberSaveable(entry.id) { mutableStateOf<String?>(null) }
    var selectedAssetId by rememberSaveable(entry.id) { mutableStateOf<String?>(null) }
    var mp3Bitrate by rememberSaveable(entry.id) { mutableIntStateOf(320) }
    var videoAttempt by remember(entry.id) { mutableIntStateOf(0) }
    var audioAttempt by remember(entry.id) { mutableIntStateOf(0) }
    var assetsAttempt by remember(entry.id) { mutableIntStateOf(0) }
    var sheetSettled by remember(entry.id) { mutableStateOf(false) }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    fun dismissSmoothly(after: () -> Unit = {}) {
        scope.launch {
            runCatching { sheetState.hide() }
            onDismiss()
            after()
        }
    }

    // Let the sheet slide-up finish cleanly at 120fps before kicking off first-open network/component work
    LaunchedEffect(entry.id) {
        delay(190L)
        sheetSettled = true
    }

    LaunchedEffect(entry.id, selectedMode == "assets", assetsAttempt, sheetSettled) {
        if (!sheetSettled || selectedMode != "assets") return@LaunchedEffect
        if (assetsState is FormatLoadState.Ready || assetsState is FormatLoadState.Loading) return@LaunchedEffect
        assetsState = FormatLoadState.Loading
        try {
            val loaded = onLoadCollectionAssets(item)
            if (loaded.isEmpty()) throw BiliException("未能获取可下载的文件类型，可点击「在解析页打开」。")
            if (loaded.none { it.id == selectedAssetId }) {
                val other = loaded.firstOrNull {
                    it.id != item.id && (item.externalAttachment == null || it.externalAttachment != item.externalAttachment)
                }
                selectedAssetId = (other ?: loaded.first()).id
            }
            assetsState = FormatLoadState.Ready(loaded)
        } catch (e: CancellationException) {
            if (assetsState is FormatLoadState.Loading) assetsState = FormatLoadState.Idle
            throw e
        } catch (e: Exception) {
            val msg = if (e is BiliException) e.message.orEmpty() else "无法获取可下载项，请重试或在解析页打开。"
            assetsState = FormatLoadState.Error(msg)
        }
    }

    LaunchedEffect(entry.id, selectedMode == "video", videoAttempt, sheetSettled) {
        if (!sheetSettled || selectedMode != "video") return@LaunchedEffect
        if (videoState is FormatLoadState.Ready || videoState is FormatLoadState.Loading) return@LaunchedEffect
        videoState = FormatLoadState.Loading
        try {
            val loaded = onLoadVariants(item)
            if (loaded.isEmpty()) throw BiliException("没有可用视频画质，可切换到音频。")
            if (loaded.none { it.quality == selectedQuality }) {
                selectedQuality = preferredQuality(loaded, null)
            }
            videoState = FormatLoadState.Ready(loaded)
        } catch (e: CancellationException) {
            if (videoState is FormatLoadState.Loading) videoState = FormatLoadState.Idle
            throw e
        } catch (e: Exception) {
            val msg = if (e is BiliException) e.message.orEmpty() else "无法获取可用画质，请重试或在解析页打开。"
            videoState = FormatLoadState.Error(msg)
        }
    }

    val needsAudioMode = selectedMode == "audio" || selectedMode == "mp3"
    LaunchedEffect(entry.id, needsAudioMode, audioAttempt, sheetSettled) {
        if (!sheetSettled || !needsAudioMode) return@LaunchedEffect
        if (audioState is FormatLoadState.Ready || audioState is FormatLoadState.Loading) return@LaunchedEffect
        audioState = FormatLoadState.Loading
        try {
            val loaded = onLoadAudio(item)
            if (loaded.isEmpty()) throw BiliException("当前没有可用音轨。")
            if (loaded.none { it.id == selectedTrackId }) {
                val preferredId = if (item.netease != null) {
                    "netease-" + (entry.quality.takeIf { it > 0 } ?: NeteaseQuality.defaultCode(item))
                } else null
                selectedTrackId = loaded.firstOrNull { it.id == preferredId }?.id ?: loaded.first().id
            }
            audioState = FormatLoadState.Ready(loaded)
        } catch (e: CancellationException) {
            if (audioState is FormatLoadState.Loading) audioState = FormatLoadState.Idle
            throw e
        } catch (e: Exception) {
            val msg = if (e is BiliException) e.message.orEmpty() else "无法获取可用音轨，请重试或在解析页打开。"
            audioState = FormatLoadState.Error(msg)
        }
    }

    val variants = (videoState as? FormatLoadState.Ready)?.data.orEmpty()
    val audioTracks = (audioState as? FormatLoadState.Ready)?.data.orEmpty()
    val collectionAssets = (assetsState as? FormatLoadState.Ready)?.data.orEmpty()
    val chosenVariant = variants.firstOrNull { it.quality == selectedQuality } ?: variants.firstOrNull()
    val chosenTrack = audioTracks.firstOrNull { it.id == selectedTrackId } ?: audioTracks.firstOrNull()
    val chosenAsset = collectionAssets.firstOrNull { it.id == selectedAssetId } ?: collectionAssets.firstOrNull()
    val chosenAudio = when (selectedMode) {
        "audio" -> chosenTrack?.let { AudioOutput(it, 0) }
        "mp3" -> chosenTrack?.let { AudioOutput(it, mp3Bitrate) }
        else -> null
    }

    // Derive display group & phase synchronously on Frame 0 so tab switches never flash an empty state
    val activeGroup = when {
        selectedMode == "assets" -> "assets"
        selectedMode == "video" -> "video"
        needsAudioMode -> "audio_group"
        isGif -> "gif"
        else -> "direct"
    }
    val activePhase = when (activeGroup) {
        "assets" -> when (assetsState) {
            is FormatLoadState.Ready -> "ready"
            is FormatLoadState.Error -> "error"
            else -> "loading"
        }
        "video" -> when (videoState) {
            is FormatLoadState.Ready -> "ready"
            is FormatLoadState.Error -> "error"
            else -> "loading"
        }
        "audio_group" -> when (audioState) {
            is FormatLoadState.Ready -> "ready"
            is FormatLoadState.Error -> "error"
            else -> "loading"
        }
        else -> "ready"
    }

    val canEnqueue = activePhase == "ready" && when (selectedMode) {
        "assets" -> chosenAsset != null
        "video" -> chosenVariant != null
        "audio", "mp3" -> chosenAudio != null
        else -> x?.available != false
    }
    val currentFormatLabel = when {
        entry.audioOutput != null -> entry.audioOutput.summary
        item.externalPlatform == BridgePlatform.Osu || item.isExternalDirectAttachment ->
            item.partTitle.ifBlank {
                when (item.externalMediaKind) {
                    "audio" -> "音频"
                    "image" -> "图片"
                    "ugoira" -> "动图"
                    "video" -> "视频"
                    else -> "文件"
                }
            }
        entry.outputFileName?.endsWith(".gif", true) == true -> "动图 GIF"
        x?.kind == "image" -> "图片"
        x?.document != null -> "正文 Markdown"
        entry.isAudioFile -> "音频"
        else -> "视频"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = saltColors().card,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { SaltBottomSheetDragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f))
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Cover(
                    url = item.cover,
                    modifier = Modifier.width(72.dp).height(46.dp),
                    cornerRadius = 9.dp,
                    decodeSize = CoverDecodeSize.Thumb,
                    notifyBackdrop = false,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "当前记录：$currentFormatLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (modeOptions.size > 1) {
                SaltSegmentedControl(
                    options = modeOptions,
                    selectedValue = selectedMode,
                    onSelect = { selectedMode = it },
                )
            }

            AnimatedContent(
                targetState = activeGroup to activePhase,
                transitionSpec = {
                    val (fromGroup, _) = initialState
                    val (toGroup, toPhase) = targetState
                    val sizeTransform = SizeTransform(clip = false) { _, _ ->
                        spring(dampingRatio = 0.86f, stiffness = 420f)
                    }
                    if (fromGroup != toGroup) {
                        fun order(g: String) = when (g) {
                            "video" -> 0
                            "audio_group" -> 1
                            "gif" -> 2
                            else -> 3
                        }
                        val dir = if (order(toGroup) >= order(fromGroup)) 1 else -1
                        (slideInHorizontally(spring(dampingRatio = 0.86f, stiffness = 460f)) { dir * it / 6 } +
                            fadeIn(tween(190)) +
                            scaleIn(initialScale = 0.97f, animationSpec = tween(190)))
                            .togetherWith(
                                slideOutHorizontally(tween(140)) { -dir * it / 8 } +
                                    fadeOut(tween(120)),
                            )
                            .using(sizeTransform)
                    } else if (toPhase == "ready" || toPhase == "error") {
                        (slideInVertically(spring(dampingRatio = 0.84f, stiffness = 440f)) { it / 8 } +
                            fadeIn(tween(220)) +
                            scaleIn(initialScale = 0.97f, animationSpec = tween(210)))
                            .togetherWith(
                                fadeOut(tween(130)) +
                                    scaleOut(targetScale = 0.98f, animationSpec = tween(130)),
                            )
                            .using(sizeTransform)
                    } else {
                        (fadeIn(tween(170)))
                            .togetherWith(fadeOut(tween(120)))
                            .using(sizeTransform)
                    }
                },
                label = "redownloadSheetContent",
            ) { (group, phase) ->
                when {
                    phase == "loading" -> {
                        val pulse = rememberInfiniteTransition(label = "sheetLoadingPulse")
                        val shimmerAlphaState = pulse.animateFloat(
                            initialValue = 0.45f,
                            targetValue = 0.92f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(750),
                                repeatMode = RepeatMode.Reverse,
                            ),
                            label = "shimmerAlpha",
                        )
                        val shimmerColor = saltColors().subCard
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 96.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = when (group) {
                                        "assets" -> if (item.externalPlatform == BridgePlatform.Osu) "正在获取谱面可用文件类型…" else "正在获取可用下载项…"
                                        "video" -> "正在获取可用画质…"
                                        else -> "正在获取可用音轨…"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(0.32f, 0.36f, 0.28f).forEach { w ->
                                    Box(
                                        modifier = Modifier
                                            .weight(w)
                                            .height(34.dp)
                                            .clip(ComfortableBtnShape)
                                            .drawBehind {
                                                drawRect(shimmerColor.copy(alpha = shimmerAlphaState.value))
                                            },
                                    )
                                }
                            }
                        }
                    }
                    phase == "error" -> {
                        val errMsg = when (group) {
                            "assets" -> (assetsState as? FormatLoadState.Error)?.message.orEmpty()
                            "video" -> (videoState as? FormatLoadState.Error)?.message.orEmpty()
                            else -> (audioState as? FormatLoadState.Error)?.message.orEmpty()
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 84.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(errMsg, style = MaterialTheme.typography.bodySmall, color = saltColors().error)
                            SaltTonalButton(
                                onClick = {
                                    when (group) {
                                        "assets" -> {
                                            assetsState = FormatLoadState.Idle
                                            assetsAttempt++
                                        }
                                        "video" -> {
                                            videoState = FormatLoadState.Idle
                                            videoAttempt++
                                        }
                                        else -> {
                                            audioState = FormatLoadState.Idle
                                            audioAttempt++
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("重新获取")
                            }
                        }
                    }
                    group == "assets" -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (item.externalPlatform == BridgePlatform.Osu) "选择谱面文件类型" else "选择可下载项",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                collectionAssets.forEach { asset ->
                                    val active = asset.id == chosenAsset?.id
                                    val isCurrent = asset.id == item.id ||
                                        (item.externalAttachment != null && asset.externalAttachment == item.externalAttachment)
                                    val extTag = asset.externalExtension ?: asset.x?.extension ?: ""
                                    val baseLabel = asset.partTitle.ifBlank { asset.title }
                                    val chipLabel = buildString {
                                        append(baseLabel)
                                        if (extTag.isNotBlank() && !baseLabel.contains(extTag, ignoreCase = true)) {
                                            append(" (").append(extTag).append(")")
                                        }
                                        if (isCurrent) append(" · 当前")
                                    }
                                    val borderWidth by animateDpAsState(
                                        targetValue = if (active) 1.5.dp else 1.dp,
                                        animationSpec = tween(160),
                                        label = "aBorderW_${asset.id}",
                                    )
                                    val borderColor by animateColorAsState(
                                        targetValue = if (active) MaterialTheme.colorScheme.primary else saltColors().subtleBorder,
                                        animationSpec = tween(160),
                                        label = "aBorderC_${asset.id}",
                                    )
                                    val containerColor by animateColorAsState(
                                        targetValue = if (active) saltColors().accentSoftBg else saltColors().subCard,
                                        animationSpec = tween(160),
                                        label = "aBg_${asset.id}",
                                    )
                                    val contentColor by animateColorAsState(
                                        targetValue = if (active) saltColors().accentSoftFg else MaterialTheme.colorScheme.onSurface,
                                        animationSpec = tween(160),
                                        label = "aFg_${asset.id}",
                                    )
                                    SaltOutlinedButton(
                                        onClick = { selectedAssetId = asset.id },
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(borderWidth, borderColor),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            containerColor = containerColor,
                                            contentColor = contentColor,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    ) {
                                        Text(
                                            text = chipLabel,
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    group == "video" -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("选择画质", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                variants.forEach { variant ->
                                    val active = variant.quality == chosenVariant?.quality
                                    val borderWidth by animateDpAsState(
                                        targetValue = if (active) 1.5.dp else 1.dp,
                                        animationSpec = tween(160),
                                        label = "vBorderW_${variant.quality}",
                                    )
                                    val borderColor by animateColorAsState(
                                        targetValue = if (active) MaterialTheme.colorScheme.primary else saltColors().subtleBorder,
                                        animationSpec = tween(160),
                                        label = "vBorderC_${variant.quality}",
                                    )
                                    val containerColor by animateColorAsState(
                                        targetValue = if (active) saltColors().accentSoftBg else saltColors().subCard,
                                        animationSpec = tween(160),
                                        label = "vBg_${variant.quality}",
                                    )
                                    val contentColor by animateColorAsState(
                                        targetValue = if (active) saltColors().accentSoftFg else MaterialTheme.colorScheme.onSurface,
                                        animationSpec = tween(160),
                                        label = "vFg_${variant.quality}",
                                    )
                                    SaltOutlinedButton(
                                        onClick = { selectedQuality = variant.quality },
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(borderWidth, borderColor),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            containerColor = containerColor,
                                            contentColor = contentColor,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    ) {
                                        Text(
                                            text = "${variant.label}  ${MediaSize.format(variant.estimatedBytes)}",
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    group == "audio_group" -> {
                        val expandSpec = spring<IntSize>(dampingRatio = 0.86f, stiffness = 420f)
                        val shrinkSpec = spring<IntSize>(dampingRatio = 0.90f, stiffness = 460f)
                        Column(modifier = Modifier.fillMaxWidth()) {
                            androidx.compose.animation.AnimatedVisibility(
                                visible = selectedMode == "mp3",
                                enter = expandVertically(expandSpec) + fadeIn(tween(180)),
                                exit = shrinkVertically(shrinkSpec) + fadeOut(tween(130)),
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text("MP3 码率", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    SaltSegmentedControl(
                                        options = AudioOutput.mp3Rates.map { it.toString() to "$it kb/s" },
                                        selectedValue = mp3Bitrate.toString(),
                                        onSelect = { mp3Bitrate = it.toIntOrNull() ?: 320 },
                                    )
                                }
                            }
                            androidx.compose.animation.AnimatedVisibility(
                                visible = audioTracks.size > 1,
                                enter = expandVertically(expandSpec) + fadeIn(tween(180)),
                                exit = shrinkVertically(shrinkSpec) + fadeOut(tween(130)),
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text("选择音轨", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        audioTracks.forEach { track ->
                                            val active = track.id == chosenTrack?.id
                                            val borderWidth by animateDpAsState(
                                                targetValue = if (active) 1.5.dp else 1.dp,
                                                animationSpec = tween(160),
                                                label = "tBorderW_${track.id}",
                                            )
                                            val borderColor by animateColorAsState(
                                                targetValue = if (active) MaterialTheme.colorScheme.primary else saltColors().subtleBorder,
                                                animationSpec = tween(160),
                                                label = "tBorderC_${track.id}",
                                            )
                                            val containerColor by animateColorAsState(
                                                targetValue = if (active) saltColors().accentSoftBg else saltColors().subCard,
                                                animationSpec = tween(160),
                                                label = "tBg_${track.id}",
                                            )
                                            val contentColor by animateColorAsState(
                                                targetValue = if (active) saltColors().accentSoftFg else MaterialTheme.colorScheme.onSurface,
                                                animationSpec = tween(160),
                                                label = "tFg_${track.id}",
                                            )
                                            SaltOutlinedButton(
                                                onClick = { selectedTrackId = track.id },
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(borderWidth, borderColor),
                                                colors = ButtonDefaults.outlinedButtonColors(
                                                    containerColor = containerColor,
                                                    contentColor = contentColor,
                                                ),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                            ) {
                                                Text(
                                                    text = track.label,
                                                    style = MaterialTheme.typography.labelMedium.copy(
                                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            chosenAudio?.let { audio ->
                                AnimatedContent(
                                    targetState = audio.summary,
                                    transitionSpec = {
                                        (fadeIn(tween(160)) + slideInVertically(tween(160)) { it / 4 })
                                            .togetherWith(fadeOut(tween(110)))
                                    },
                                    label = "audioSummaryBadge",
                                ) { summary ->
                                    SaltStatusBadge(summary, BadgeTone.Info)
                                }
                            }
                        }
                    }
                    group == "gif" -> {
                        AnimatedContent(
                            targetState = selectedMode == "gif",
                            transitionSpec = { fadeIn(tween(170)).togetherWith(fadeOut(tween(120))) },
                            label = "gifHint",
                        ) { exportGif ->
                            Text(
                                text = if (exportGif) "将转换为循环 GIF 动图导出。" else "将保留原始 MP4 动图文件下载。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    else -> {
                        Text(
                            text = "可直接重新加入下载队列，或在解析页重新解析整个帖子。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            SaltButtonRow(
                modifier = Modifier.padding(top = 4.dp),
                first = { buttonModifier ->
                    SaltOutlinedButton(
                        onClick = {
                            val preferAudio = selectedMode == "audio" || selectedMode == "mp3"
                            dismissSmoothly { onOpenInParse(preferAudio) }
                        },
                        modifier = buttonModifier,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(vertical = 12.dp),
                    ) {
                        Text("在解析页打开", textAlign = TextAlign.Center)
                    }
                },
                second = { buttonModifier ->
                    val primaryBg by animateColorAsState(
                        targetValue = if (canEnqueue) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                        animationSpec = tween(180),
                        label = "enqueueBtnBg",
                    )
                    val primaryFg by animateColorAsState(
                        targetValue = if (canEnqueue) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                        animationSpec = tween(180),
                        label = "enqueueBtnFg",
                    )
                    SaltButton(
                        enabled = canEnqueue,
                        onClick = {
                            when (selectedMode) {
                                "assets" -> {
                                    val target = chosenAsset ?: return@SaltButton
                                    val ext = target.externalExtension ?: target.x?.extension ?: ".mp4"
                                    dismissSmoothly { onEnqueue(target, 0, null, null, ext) }
                                }
                                "video" -> {
                                    val v = chosenVariant ?: return@SaltButton
                                    dismissSmoothly { onEnqueue(item, v.quality, v.formatId, null, x?.extension ?: ".mp4") }
                                }
                                "audio", "mp3" -> {
                                    val a = chosenAudio ?: return@SaltButton
                                    val cap = if (item.netease != null) {
                                        a.track.id.removePrefix("netease-").toIntOrNull() ?: NeteaseQuality.defaultCode(item)
                                    } else 0
                                    dismissSmoothly { onEnqueue(item, cap, a.track.id, a, a.extension) }
                                }
                                "gif" -> dismissSmoothly { onEnqueue(item, 0, null, null, ".gif") }
                                "mp4" -> dismissSmoothly { onEnqueue(item, 0, null, null, ".mp4") }
                                else -> dismissSmoothly { onEnqueue(item, entry.quality, entry.formatId, entry.audioOutput, x?.extension ?: item.externalExtension ?: ".mp4") }
                            }
                        },
                        modifier = buttonModifier,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = primaryBg,
                            contentColor = primaryFg,
                            disabledContainerColor = primaryBg,
                            disabledContentColor = primaryFg,
                        ),
                        contentPadding = PaddingValues(vertical = 12.dp),
                    ) {
                        SaltAnimatedButtonText(
                            text = if (activePhase == "loading") "正在获取…" else "加入下载队列",
                        )
                    }
                },
            )
        }
    }
}

@Composable
fun RedownloadSheetHost(
    targetEntry: DownloadEntry?,
    onDismiss: () -> Unit,
    onLoadVariants: suspend (MediaItem) -> List<Variant>,
    onLoadAudio: suspend (MediaItem) -> List<AudioTrack>,
    onLoadCollectionAssets: suspend (MediaItem) -> List<MediaItem> = { emptyList() },
    onOpenInParse: (DownloadEntry, Boolean) -> Unit,
    onEnqueue: (item: MediaItem, cap: Int, formatId: String?, audio: AudioOutput?, extension: String) -> Unit,
) {
    if (targetEntry == null) return
    RedownloadFormatSheet(
        entry = targetEntry,
        onDismiss = onDismiss,
        onLoadVariants = onLoadVariants,
        onLoadAudio = onLoadAudio,
        onLoadCollectionAssets = onLoadCollectionAssets,
        onOpenInParse = { preferAudio -> onOpenInParse(targetEntry, preferAudio) },
        onEnqueue = onEnqueue,
    )
}
