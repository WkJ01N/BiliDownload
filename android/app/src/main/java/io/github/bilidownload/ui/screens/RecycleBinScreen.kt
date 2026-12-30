package io.github.bilidownload.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bilidownload.*
import io.github.bilidownload.R
import io.github.bilidownload.ui.components.*
import kotlinx.coroutines.launch

private val BinExpandSpec = spring<IntSize>(dampingRatio = 0.88f, stiffness = 440f)
private val BinShrinkSpec = spring<IntSize>(dampingRatio = 0.92f, stiffness = 480f)
private val BinItemFadeSpec = tween<Float>(180, easing = FastOutSlowInEasing)
private val BinItemPlacementSpec = spring<IntOffset>(dampingRatio = 0.86f, stiffness = 460f)
private val BinBtnShape = RoundedCornerShape(9.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecycleBinScreen(
    isActive: Boolean,
    entries: List<RecycledEntry>,
    visible: List<RecycledEntry>,
    query: String,
    filter: RecycleBinFilterState,
    autoDeleteDays: Int,
    listDensity: String,
    quickFabPosition: String,
    completedFileStates: Map<String?, CompletedFileState>,
    completedFileSizes: Map<String?, Long?>,
    completedFileRevision: Int,
    scrubberStyle: QuickScrubberStyle,
    scrubberKeepOpen: Boolean = true,
    onCheckCompletedFile: suspend (DownloadEntry) -> Unit,
    selectionMode: Boolean,
    selectedIds: Set<String>,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onFilterChange: (RecycleBinFilterState) -> Unit,
    onAutoDeleteDaysChange: (Int) -> Unit,
    onEnterSelection: (String?) -> Unit,
    onToggleSelect: (String) -> Unit,
    onExitSelection: () -> Unit,
    onRestore: (RecycledEntry) -> Unit,
    onPermanentDelete: (RecycledEntry) -> Unit,
    onClearAll: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    val haptics = LocalAppHaptics.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var filterSheetOpen by remember(isActive) { mutableStateOf(false) }
    var isScrubbing by remember { mutableStateOf(false) }
    var retentionExpanded by rememberSaveable { mutableStateOf(false) }
    var customDaysDialogOpen by remember { mutableStateOf(false) }
    var headerItemHeightPx by remember { mutableIntStateOf(0) }
    val collapseRangePx = remember(density) { with(density) { 112.dp.toPx() } }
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
        headerCount = 3,
        resetKey = listOf(listDensity, visible.size, filter.sortOrder),
    )
    val nowMs = remember(entries.size, autoDeleteDays, isActive) { System.currentTimeMillis() }

    if (isActive && selectionMode) {
        BackHandler { onExitSelection() }
    }

    if (isActive && filterSheetOpen) {
        RecycleBinFilterSheet(
            filter = filter,
            matchingCount = visible.size,
            totalCount = entries.size,
            onFilterChange = onFilterChange,
            onDismiss = { filterSheetOpen = false },
        )
    }

    if (isActive && customDaysDialogOpen) {
        CustomAutoDeleteDaysDialog(
            initialDays = autoDeleteDays.takeIf { it > 0 } ?: 30,
            onDismiss = { customDaysDialogOpen = false },
            onConfirm = { days ->
                customDaysDialogOpen = false
                onAutoDeleteDaysChange(days)
            },
        )
    }

    val itemGap = when (listDensity) {
        "Compact" -> 8.dp
        "Comfortable" -> 12.dp
        else -> 10.dp
    }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) focusManager.clearFocus(force = false)
    }
    val showScrollToTop = visible.isNotEmpty() && awayFromTop && !selectionMode

    SaltTapOutsideToClearFocus(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = saltPagePadding(hasFloatingBar = selectionMode),
            verticalArrangement = Arrangement.spacedBy(itemGap),
        ) {
            item(key = "bin_header", contentType = "header") {
                val inlineHeaderAlpha by animateFloatAsState(
                    targetValue = if (selectionMode) 0f else 1f,
                    animationSpec = tween(if (selectionMode) 135 else 190, easing = FastOutSlowInEasing),
                    label = "binInlineHeaderAlpha",
                )
                Box(
                    modifier = Modifier
                        .onSizeChanged { if (it.height > 0) headerItemHeightPx = it.height }
                        .graphicsLayer {
                            alpha = inlineHeaderAlpha
                            translationY = (1f - inlineHeaderAlpha) * (-8.dp.toPx())
                        }
                        .then(if (selectionMode) Modifier.clearAndSetSemantics { } else Modifier),
                ) {
                    RecycleBinHeader(
                        selectionMode = false,
                        selectedCount = selectedIds.size,
                        totalCount = entries.size,
                        visibleCount = visible.size,
                        hasFilter = hasFilter,
                        onBack = { if (!selectionMode) onBack() },
                        onToggleSelection = { if (!selectionMode) onEnterSelection(null) },
                        onClearAll = { if (!selectionMode) onClearAll() },
                    )
                }
            }

            item(key = "bin_retention", contentType = "retention") {
                RecycleBinRetentionCard(
                    autoDeleteDays = autoDeleteDays,
                    expanded = retentionExpanded,
                    onToggleExpanded = { retentionExpanded = !retentionExpanded },
                    onSelectPreset = onAutoDeleteDaysChange,
                    onOpenCustom = { customDaysDialogOpen = true },
                )
            }

            item(key = "bin_filters", contentType = "filters") {
                var searchHeightPx by remember { mutableIntStateOf(0) }
                val searchHeight = if (searchHeightPx == 0) 44.dp else with(LocalDensity.current) { searchHeightPx.toDp() }
                val filterMorphModifier = if (selectionMode) {
                    Modifier.graphicsLayer {
                        val raw = ((selectionScrollCollapse - 0.16f) / 0.62f).coerceIn(0f, 1f)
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
                    RecycleBinFilterButton(activeCount = filter.activeFilterCount, height = searchHeight) {
                        if (isActive) {
                            focusManager.clearFocus()
                            filterSheetOpen = true
                        }
                    }
                }
            }

            if (visible.isEmpty()) {
                item(key = "bin_empty", contentType = "empty") {
                    SaltEmptyState(
                        modifier = Modifier.animateItem(
                            fadeInSpec = tween(220, delayMillis = 60, easing = FastOutSlowInEasing),
                            placementSpec = spring(dampingRatio = 0.88f, stiffness = 420f),
                            fadeOutSpec = tween(140, easing = FastOutSlowInEasing),
                        ),
                        iconRes = R.drawable.ic_delete,
                        title = if (hasFilter) "没有符合筛选条件的回收站记录" else "回收站为空",
                        subtitle = if (hasFilter) {
                            "可清除关键词或筛选条件查看全部记录"
                        } else {
                            "删除已完成记录后会暂存在这里（当前策略：${RecycleBinPolicy.autoDeleteLabel(autoDeleteDays)}）"
                        },
                        actionLabel = if (hasFilter) "清除筛选" else null,
                        onAction = if (hasFilter) ({
                            onQueryChange("")
                            onFilterChange(RecycleBinFilterState())
                        }) else null,
                    )
                }
            }

            items(visible, key = { it.entry.id }, contentType = { "bin_card_$listDensity" }) { recycled ->
                val entry = recycled.entry
                val fileMissing = RecycleBinPolicy.isEntryFileMissing(entry, completedFileStates)
                val fileSizeBytes = CompletedVideoFiles.totalDisplaySizeBytes(entry, completedFileStates, completedFileSizes)
                if (isActive && !isScrubbing && filter.fileFilter == CompletedFileFilter.All) {
                    LaunchedEffect(entry.uri, entry.danmakuVideoUri, completedFileRevision) { onCheckCompletedFile(entry) }
                }
                val isSelected = selectionMode && entry.id in selectedIds
                val platformLabel = when {
                    entry.item.netease != null -> "网易云音乐"
                    entry.item.x != null -> "X"
                    entry.item.externalPlatform != null -> entry.item.externalPlatform.label
                    entry.item.music -> "YT Music"
                    entry.item.youtubeId != null -> "YouTube"
                    else -> "Bilibili"
                }
                val fileName = entry.finalFileName ?: entry.outputFileName
                val deletedLabel = remember(recycled.deletedAtMs, nowMs) {
                    RecycleBinPolicy.formatDeletedAt(recycled.deletedAtMs, nowMs)
                }
                val remainingDays = remember(recycled.deletedAtMs, autoDeleteDays, nowMs) {
                    RecycleBinPolicy.remainingDays(recycled.deletedAtMs, autoDeleteDays, nowMs)
                }

                SaltCard(
                    modifier = Modifier
                        .saltCombinedPressBounce(
                            onClick = { if (selectionMode) onToggleSelect(entry.id) },
                            onLongClick = {
                                if (!selectionMode) {
                                    haptics.perform(AppHapticKind.LongPress)
                                    onEnterSelection(entry.id)
                                }
                            },
                        )
                        .animateItem(
                            fadeInSpec = BinItemFadeSpec,
                            placementSpec = BinItemPlacementSpec,
                            fadeOutSpec = BinItemFadeSpec,
                        ),
                    highlighted = isSelected,
                ) {
                    RecycleBinCardContent(
                        entry = entry,
                        listDensity = listDensity,
                        platformLabel = platformLabel,
                        fileName = fileName,
                        fileMissing = fileMissing,
                        fileSizeBytes = fileSizeBytes,
                        deletedLabel = deletedLabel,
                        remainingDays = remainingDays,
                        selectionMode = selectionMode,
                        isSelected = isSelected,
                        onToggleSelect = { onToggleSelect(entry.id) },
                        onRestore = { onRestore(recycled) },
                        onPermanentDelete = { onPermanentDelete(recycled) },
                    )
                }
            }
        }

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
                    val sizeBytes = CompletedVideoFiles.totalDisplaySizeBytes(target.entry, completedFileStates, completedFileSizes)
                    val primary = when (filter.sortOrder) {
                        RecycleBinSortOrder.TitleAsc -> ScrollScrubberMath.formatTitleInitial(target.entry.item.title)
                        RecycleBinSortOrder.SizeDesc, RecycleBinSortOrder.SizeAsc -> ScrollScrubberMath.formatSizeBubble(sizeBytes)
                        RecycleBinSortOrder.DeletedNewest, RecycleBinSortOrder.DeletedOldest ->
                            ScrollScrubberMath.formatTimeBubble(target.deletedAtMs, nowMs)
                    }
                    ScrollScrubIndicator(primary = primary, secondary = "${idx + 1} / ${visible.size}")
                }
            },
            landmarksProvider = {
                ScrollScrubberMath.sampleDialLandmarks(visible.size) { idx ->
                    val target = visible[idx]
                    val sizeBytes = CompletedVideoFiles.totalDisplaySizeBytes(target.entry, completedFileStates, completedFileSizes)
                    val label = when (filter.sortOrder) {
                        RecycleBinSortOrder.TitleAsc -> ScrollScrubberMath.formatTitleInitial(target.entry.item.title)
                        RecycleBinSortOrder.SizeDesc, RecycleBinSortOrder.SizeAsc -> ScrollScrubberMath.formatSizeBubble(sizeBytes)
                        RecycleBinSortOrder.DeletedNewest, RecycleBinSortOrder.DeletedOldest ->
                            ScrollScrubberMath.formatTimeShort(target.deletedAtMs, nowMs)
                    }
                    label to "#${idx + 1}"
                }
            },
            isListScrolling = listState.isScrollInProgress,
            onScrollToTop = { scope.launch { smoothScrollToTop(listState) } },
            onScrubToProgress = { p ->
                if (visible.isNotEmpty()) {
                    val dataIdx = ScrollScrubberMath.progressToDataIndex(p, visible.size)
                    scope.launch { listState.scrollToItem(3 + dataIdx) }
                }
            },
            onScrubbingChange = { isScrubbing = it },
        )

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

@Composable
private fun RecycleBinHeader(
    selectionMode: Boolean,
    selectedCount: Int,
    totalCount: Int,
    visibleCount: Int,
    hasFilter: Boolean,
    onBack: () -> Unit,
    onToggleSelection: () -> Unit,
    onClearAll: () -> Unit,
) {
    val salt = saltColors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 10.dp)
            .heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SaltIconButton(onClick = onBack, modifier = Modifier.size(38.dp)) {
            Icon(
                painter = painterResource(if (selectionMode) R.drawable.ic_clear else R.drawable.ic_arrow_back),
                contentDescription = if (selectionMode) "退出多选" else "返回设置",
                modifier = Modifier.size(20.dp),
            )
        }
        AnimatedContent(
            targetState = selectionMode,
            modifier = Modifier.weight(1f),
            transitionSpec = {
                val dir = if (targetState) 1 else -1
                (slideInVertically(tween(210, easing = FastOutSlowInEasing)) { dir * it / 2 } +
                    fadeIn(tween(190, easing = FastOutSlowInEasing)))
                    .togetherWith(
                        slideOutVertically(tween(150, easing = FastOutSlowInEasing)) { -dir * it / 2 } +
                            fadeOut(tween(120, easing = FastOutSlowInEasing)),
                    )
                    .using(SizeTransform(clip = false))
            },
            label = "recycleBinTitle",
        ) { isSelecting ->
            if (isSelecting) {
                var displayedCount by remember { mutableIntStateOf(selectedCount) }
                if (selectionMode) {
                    SideEffect { displayedCount = selectedCount }
                }
                val color = MaterialTheme.colorScheme.primary
                val style = MaterialTheme.typography.headlineSmall
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.semantics(mergeDescendants = true) { heading() },
                ) {
                    Text(text = "已选 ", style = style, color = color, maxLines = 1)
                    AnimatedContent(
                        targetState = displayedCount,
                        transitionSpec = {
                            val dir = if (targetState >= initialState) 1 else -1
                            (slideInVertically(tween(170, easing = FastOutSlowInEasing)) { dir * it * 2 / 3 } +
                                fadeIn(tween(150, easing = FastOutSlowInEasing)))
                                .togetherWith(
                                    slideOutVertically(tween(130, easing = FastOutSlowInEasing)) { -dir * it * 2 / 3 } +
                                        fadeOut(tween(110, easing = FastOutSlowInEasing)),
                                )
                                .using(SizeTransform(clip = false))
                        },
                        label = "recycleBinTitleCount",
                    ) { count ->
                        Text(text = count.toString(), style = style, color = color, maxLines = 1)
                    }
                    Text(text = " 项", style = style, color = color, maxLines = 1)
                }
            } else {
                Text(
                    text = "回收站",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        SaltAnimatedAction(visible = !selectionMode && totalCount > 0) {
            val badge = if (hasFilter) "$visibleCount/$totalCount" else "$totalCount 项"
            SaltStatusBadge(badge, BadgeTone.Neutral)
        }

        val selectionAvailable = visibleCount > 0 || selectionMode
        SaltAnimatedAction(visible = selectionAvailable) {
            SaltTonalButton(
                onClick = onToggleSelection,
                enabled = selectionAvailable,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.height(32.dp),
            ) {
                Icon(
                    painter = painterResource(if (selectionMode) R.drawable.ic_clear else R.drawable.ic_checklist),
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(if (selectionMode) "取消" else "多选", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }

        SaltAnimatedAction(visible = !selectionMode) {
            SaltTonalButton(
                onClick = onClearAll,
                enabled = totalCount > 0,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = salt.errorBg,
                    contentColor = salt.error,
                ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.height(32.dp),
            ) {
                Text("清空全部", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecycleBinRetentionCard(
    autoDeleteDays: Int,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSelectPreset: (Int) -> Unit,
    onOpenCustom: () -> Unit,
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        label = "binRetentionChevron",
    )
    val isCustom = autoDeleteDays > 0 && autoDeleteDays !in RecycleBinPolicy.PRESET_DAYS
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    SaltCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onToggleExpanded)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SaltLeadingIconBox(
                iconRes = R.drawable.ic_refresh,
                tint = if (autoDeleteDays > 0) salt.accentSoftFg else colors.onSurfaceVariant,
                containerColor = if (autoDeleteDays > 0) salt.accentSoftBg else salt.subCard,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("自动清理周期", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                Text(
                    text = RecycleBinPolicy.autoDeleteLabel(autoDeleteDays) + "（仅清理记录，不删本地文件）",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = if (expanded) "收起" else "展开",
                modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = chevronRotation },
                tint = colors.onSurfaceVariant,
            )
        }
        SaltSettingsSubpanel(
            expanded = expanded,
            outerPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 12.dp),
            innerPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (days in RecycleBinPolicy.PRESET_DAYS) {
                    val selected = autoDeleteDays == days
                    RetentionChoiceChip(
                        label = if (days == 0) "从不" else "$days 天",
                        selected = selected,
                        onClick = { onSelectPreset(days) },
                    )
                }
                RetentionChoiceChip(
                    label = if (isCustom) "自定义（$autoDeleteDays 天）" else "自定义…",
                    selected = isCustom,
                    onClick = onOpenCustom,
                )
            }
        }
    }
}

@Composable
private fun RetentionChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val haptics = LocalAppHaptics.current
    val interaction = remember { MutableInteractionSource() }
    val fill by animateColorAsState(if (selected) salt.accentSoftBg else salt.subCard, label = "retentionFill")
    val tint by animateColorAsState(if (selected) salt.accentSoftFg else colors.onSurfaceVariant, label = "retentionTint")
    val outline by animateColorAsState(if (selected) colors.primary.copy(alpha = 0.5f) else salt.subtleBorder, label = "retentionBorder")
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Surface(
            selected = selected,
            onClick = {
                haptics.perform(AppHapticKind.SubtleTick)
                onClick()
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
                    text = label,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun CustomAutoDeleteDaysDialog(
    initialDays: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var draft by remember { mutableStateOf(initialDays.toString()) }
    val parsed = draft.toIntOrNull()
    val valid = parsed != null && parsed in RecycleBinPolicy.MIN_CUSTOM_DAYS..RecycleBinPolicy.MAX_CUSTOM_DAYS
    val focusManager = LocalFocusManager.current
    SaltDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义自动清理天数") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "超过设定天数的回收站记录会自动移除，已保留在本地的媒体文件不受影响。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = { value ->
                        if (value.length <= 4 && value.all { it in '0'..'9' }) draft = value
                    },
                    label = { Text("保留天数") },
                    supportingText = {
                        Text(
                            if (draft.isNotEmpty() && !valid) {
                                "请输入 ${RecycleBinPolicy.MIN_CUSTOM_DAYS}–${RecycleBinPolicy.MAX_CUSTOM_DAYS} 之间的整数"
                            } else {
                                "范围：${RecycleBinPolicy.MIN_CUSTOM_DAYS}–${RecycleBinPolicy.MAX_CUSTOM_DAYS} 天"
                            },
                        )
                    },
                    isError = draft.isNotEmpty() && !valid,
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    modifier = Modifier.fillMaxWidth().saltTrackFocusedInput(),
                )
            }
        },
        confirmButton = {
            SaltTextButton(
                enabled = valid,
                onClick = {
                    val value = parsed ?: return@SaltTextButton
                    dismissWithAnimation { onConfirm(value) }
                },
            ) { Text("确定") }
        },
        dismissButton = {
            SaltTextButton(onClick = { dismissWithAnimation(onDismiss) }) { Text("取消") }
        },
    )
}

@Composable
private fun RecycleBinCardContent(
    entry: DownloadEntry,
    listDensity: String,
    platformLabel: String,
    fileName: String?,
    fileMissing: Boolean,
    fileSizeBytes: Long?,
    deletedLabel: String,
    remainingDays: Int?,
    selectionMode: Boolean,
    isSelected: Boolean,
    onToggleSelect: () -> Unit,
    onRestore: () -> Unit,
    onPermanentDelete: () -> Unit,
) {
    val compact = listDensity == "Compact"
    val comfortable = listDensity == "Comfortable"
    val salt = saltColors()
    Column(
        modifier = Modifier.padding(
            horizontal = if (compact) 10.dp else if (comfortable) 14.dp else 12.dp,
            vertical = if (compact) 8.dp else if (comfortable) 14.dp else 10.dp,
        ),
    ) {
        Row(verticalAlignment = if (comfortable) Alignment.Top else Alignment.CenterVertically) {
            AnimatedVisibility(
                visible = selectionMode,
                enter = expandHorizontally(BinExpandSpec) + fadeIn(tween(150)),
                exit = shrinkHorizontally(BinShrinkSpec) + fadeOut(tween(120)),
            ) {
                Box(modifier = Modifier.padding(end = if (comfortable) 12.dp else 10.dp)) {
                    SaltCheckbox(checked = isSelected, onCheckedChange = { onToggleSelect() })
                }
            }
            Cover(
                url = entry.item.cover,
                modifier = Modifier
                    .width(if (compact) 56.dp else if (comfortable) 92.dp else 72.dp)
                    .height(if (compact) 38.dp else if (comfortable) 58.dp else 46.dp),
                cornerRadius = if (compact) 8.dp else if (comfortable) 10.dp else 9.dp,
                decodeSize = CoverDecodeSize.Thumb,
            )
            Spacer(Modifier.width(if (comfortable) 12.dp else 10.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SaltPlatformBadge(platformLabel, compact = compact, abbreviate = compact || selectionMode)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompletedFileSizeBadge(fileSizeBytes, fileMissing)
                        if (remainingDays != null) {
                            val label = if (remainingDays <= 0) "即将清理" else "剩余 $remainingDays 天"
                            SaltStatusBadge(label, if (remainingDays <= 2) BadgeTone.Warning else BadgeTone.Neutral)
                        }
                        AnimatedContent(
                            targetState = if (fileMissing) DeletedCompletedFileBadge to BadgeTone.Error else "文件保留" to BadgeTone.Success,
                            transitionSpec = {
                                (fadeIn(tween(170)) + scaleIn(tween(170), initialScale = 0.90f)) togetherWith
                                    (fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.90f))
                            },
                            label = "recycleFileStateBadge",
                        ) { (badgeLabel, badgeTone) ->
                            SaltStatusBadge(text = badgeLabel, tone = badgeTone)
                        }
                    }
                }
                Text(
                    text = entry.item.title,
                    style = if (comfortable) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = if (comfortable) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = listOfNotNull(
                    deletedLabel,
                    fileName?.takeIf { it.isNotBlank() && !compact },
                ).joinToString("  ")
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (compact) {
                AnimatedVisibility(
                    visible = !selectionMode,
                    enter = expandHorizontally(BinExpandSpec) + fadeIn(tween(150)),
                    exit = shrinkHorizontally(BinShrinkSpec) + fadeOut(tween(120)),
                ) {
                    Row(modifier = Modifier.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        SaltIconButton(onClick = onRestore, modifier = Modifier.size(34.dp)) {
                            Icon(
                                painterResource(R.drawable.ic_refresh),
                                contentDescription = "恢复记录",
                                modifier = Modifier.size(17.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        SaltIconButton(onClick = onPermanentDelete, modifier = Modifier.size(34.dp)) {
                            Icon(
                                painterResource(R.drawable.ic_delete),
                                contentDescription = "彻底删除",
                                modifier = Modifier.size(17.dp),
                                tint = salt.error,
                            )
                        }
                    }
                }
            }
        }

        if (!compact) {
            AnimatedVisibility(
                visible = !selectionMode,
                enter = expandVertically(BinExpandSpec) + fadeIn(tween(160)),
                exit = shrinkVertically(BinShrinkSpec) + fadeOut(tween(130)),
            ) {
                Column(modifier = Modifier.padding(top = if (comfortable) 10.dp else 8.dp)) {
                    if (comfortable) {
                        SaltInsetDivider(Modifier.padding(horizontal = 0.dp))
                        Spacer(Modifier.height(10.dp))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SaltButton(
                            onClick = onRestore,
                            shape = BinBtnShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_refresh), contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("恢复", style = MaterialTheme.typography.labelMedium)
                        }
                        Spacer(Modifier.weight(1f))
                        SaltTonalButton(
                            onClick = onPermanentDelete,
                            shape = BinBtnShape,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = salt.errorBg,
                                contentColor = salt.error,
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_delete), contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("彻底删除", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecycleBinFilterButton(activeCount: Int, height: Dp, onClick: () -> Unit) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val active = activeCount > 0
    val label = if (active) "筛选与排序，已启用 $activeCount 项筛选条件" else "筛选与排序"
    val fill by animateColorAsState(if (active) salt.accentSoftBg else salt.subCard, label = "binFilterFill")
    val tint by animateColorAsState(if (active) salt.accentSoftFg else colors.onSurfaceVariant, label = "binFilterTint")
    val outline by animateColorAsState(if (active) colors.primary else salt.subtleBorder, label = "binFilterBorder")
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RecycleBinFilterSheet(
    filter: RecycleBinFilterState,
    matchingCount: Int,
    totalCount: Int,
    onFilterChange: (RecycleBinFilterState) -> Unit,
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
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("平台 / 来源", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (option in QueuePlatform.entries) {
                            val selected = if (option == QueuePlatform.All) platforms.isEmpty() else option in platforms
                            RetentionChoiceChip(label = option.label, selected = selected) {
                                val next = when {
                                    option == QueuePlatform.All -> emptySet()
                                    option in platforms -> platforms - option
                                    else -> platforms + option
                                }
                                onFilterChange(filter.copy(platforms = next))
                            }
                        }
                    }
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("媒体类型", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (option in QueueMediaType.entries) {
                            RetentionChoiceChip(label = option.label, selected = option == filter.mediaType) {
                                onFilterChange(filter.copy(mediaType = option))
                            }
                        }
                    }
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("本地文件状态", style = MaterialTheme.typography.labelLarge)
                    SaltSegmentedControl(
                        options = CompletedFileFilter.entries.map { it.name to it.label },
                        selectedValue = filter.fileFilter.name,
                        onSelect = { name -> onFilterChange(filter.copy(fileFilter = CompletedFileFilter.valueOf(name))) },
                    )
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("排序方式", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (option in RecycleBinSortOrder.entries) {
                            RetentionChoiceChip(label = option.label, selected = option == filter.sortOrder) {
                                onFilterChange(filter.copy(sortOrder = option))
                            }
                        }
                    }
                }
            }
            SaltButtonRow(
                first = { buttonModifier ->
                    SaltOutlinedButton(
                        onClick = { onFilterChange(RecycleBinFilterState()) },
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
