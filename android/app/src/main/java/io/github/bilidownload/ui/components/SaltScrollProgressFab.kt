package io.github.bilidownload.ui.components

import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.os.Build
import io.github.bilidownload.AppHapticKind
import io.github.bilidownload.DialLandmark
import io.github.bilidownload.LocalAppHaptics
import io.github.bilidownload.LocalVisualPerformance
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.draw.drawBehind
import io.github.bilidownload.QuickScrubberStyle
import io.github.bilidownload.R
import io.github.bilidownload.ScrollScrubIndicator
import io.github.bilidownload.ScrollScrubberMath
import io.github.bilidownload.saltColors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val ScrubberFabSize = 48.dp
private val MorphSpringSpec = spring<Float>(dampingRatio = 0.84f, stiffness = 420f)
private val RevealEnterSpec = spring<Float>(dampingRatio = 0.80f, stiffness = 440f)
private val RevealExitSpec = spring<Float>(dampingRatio = 1.0f, stiffness = 360f)

private fun lerpFloat(start: Float, end: Float, t: Float): Float = start + (end - start) * t

/**
 * Non-blocking screen-level touch coordinator for pinned quick scrubbers.
 * Children inside a pinned scrubber call [markInsideScrubberDown] during Main pass;
 * the root container invokes [onRootDown] at the end of Main pass without consuming the event,
 * so any tap or scroll outside the scrubber passes straight through to the screen while also
 * dismissing the pinned scrubber cleanly.
 */
internal class ScrubberOutsideTouchSignal {
    private var insideScrubberDown = false
    private val listeners = LinkedHashSet<() -> Unit>()

    fun markInsideScrubberDown() {
        insideScrubberDown = true
    }

    fun onRootDown() {
        val inside = insideScrubberDown
        insideScrubberDown = false
        if (!inside && listeners.isNotEmpty()) {
            listeners.toList().forEach { it() }
        }
    }

    fun register(onOutsideDown: () -> Unit): () -> Unit {
        listeners += onOutsideDown
        return { listeners -= onOutsideDown }
    }
}

internal val LocalScrubberOutsideTouchSignal = staticCompositionLocalOf<ScrubberOutsideTouchSignal?> { null }

/**
 * osu!-inspired Scroll-to-Top FAB with a jitter-free outer circular scroll-progress ring.
 * - Short tap: gentle two-phase smooth return to top.
 * - Long press (230 ms): seamlessly morphs into the chosen quick-scrubber style:
 *   - Linear: vertical pill rail with compact adaptive indicator bubble.
 *   - Radial: concentric 360° orbital ring lifted cleanly above the floating dock.
 *   - FocusDial: bottom curved camera zoom wheel.
 * - When [keepOpen] is enabled, releasing the finger keeps any of the three modes open for
 *   multi-stroke scrubbing while touches/scrolls outside the scrubber bounds pass directly
 *   through to the underlying page and smoothly collapse the scrubber.
 */
@Composable
internal fun SaltScrollProgressFab(
    visible: Boolean,
    position: String,
    progress: Float,
    scrubberStyle: QuickScrubberStyle,
    keepOpen: Boolean = true,
    enableQuickScrub: Boolean,
    indicatorForProgress: (Float) -> ScrollScrubIndicator?,
    landmarksProvider: () -> List<DialLandmark> = { emptyList() },
    isListScrolling: Boolean = false,
    onScrollToTop: () -> Unit,
    onScrubToProgress: (Float) -> Unit,
    onScrubbingChange: (Boolean) -> Unit = {},
    bottomExtraOffset: Dp = 0.dp,
    modifier: Modifier = Modifier,
) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val haptics = LocalAppHaptics.current
    val density = LocalDensity.current
    val outsideTouchSignal = LocalScrubberOutsideTouchSignal.current

    var scrubbing by remember { mutableStateOf(false) }
    var pinned by remember { mutableStateOf(false) }
    var pinnedDragging by remember { mutableStateOf(false) }
    var scrubProgress by remember { mutableFloatStateOf(progress.coerceIn(0f, 1f)) }
    var lastHapticGroup by remember { mutableStateOf<String?>(null) }
    var lastHapticMs by remember { mutableLongStateOf(0L) }
    var lastScrolledProgress by remember { mutableFloatStateOf(-1f) }
    var pressed by remember { mutableStateOf(false) }
    var cachedIndicator by remember { mutableStateOf<ScrollScrubIndicator?>(null) }
    var cachedLandmarks by remember { mutableStateOf<List<DialLandmark>>(emptyList()) }

    val latestProgress by rememberUpdatedState(progress.coerceIn(0f, 1f))
    val latestStyle by rememberUpdatedState(scrubberStyle)
    val latestKeepOpen by rememberUpdatedState(keepOpen)
    val latestEnableScrub by rememberUpdatedState(enableQuickScrub)
    val latestIndicator by rememberUpdatedState(indicatorForProgress)
    val latestLandmarks by rememberUpdatedState(landmarksProvider)
    val latestScrollToTop by rememberUpdatedState(onScrollToTop)
    val latestScrubTo by rememberUpdatedState(onScrubToProgress)
    val latestScrubbingChange by rememberUpdatedState(onScrubbingChange)

    // Clear pinned state if user changes style, disables keep-open, or disables scrubbing.
    LaunchedEffect(scrubberStyle, keepOpen, enableQuickScrub) {
        if (!keepOpen || !enableQuickScrub) {
            pinned = false
            pinnedDragging = false
        }
    }

    // Dismiss pinned scrubber automatically when the user manually scrolls the list.
    LaunchedEffect(isListScrolling) {
        if (isListScrolling && pinned && !scrubbing && !pinnedDragging) {
            pinned = false
        }
    }

    // Dismiss pinned scrubber automatically whenever the user touches outside its bounds
    // (without blocking or consuming that touch!).
    DisposableEffect(outsideTouchSignal, pinned) {
        if (outsideTouchSignal != null && pinned) {
            val unregister = outsideTouchSignal.register {
                if (!scrubbing && !pinnedDragging) {
                    pinned = false
                }
            }
            onDispose { unregister() }
        } else {
            onDispose { }
        }
    }

    val isExpanded = scrubbing || (keepOpen && pinned)
    val effectiveVisible = visible || isExpanded
    var mounted by remember { mutableStateOf(effectiveVisible) }
    if (effectiveVisible && !mounted) {
        mounted = true
    }

    if (pinned && keepOpen) {
        BackHandler { pinned = false }
    }

    LaunchedEffect(isExpanded) {
        latestScrubbingChange(isExpanded)
    }

    val morph = remember { Animatable(0f) }
    val reveal = remember { Animatable(if (effectiveVisible) 1f else 0f) }

    LaunchedEffect(isExpanded) {
        if (isExpanded) {
            cachedLandmarks = latestLandmarks()
            cachedIndicator = latestIndicator(scrubProgress)
        }
        morph.animateTo(
            targetValue = if (isExpanded) 1f else 0f,
            animationSpec = MorphSpringSpec,
        )
        if (!isExpanded && morph.value < 0.01f) {
            cachedIndicator = null
        }
    }

    LaunchedEffect(effectiveVisible) {
        if (effectiveVisible) {
            mounted = true
            reveal.animateTo(1f, animationSpec = RevealEnterSpec)
        } else {
            reveal.animateTo(0f, animationSpec = RevealExitSpec)
            if (!visible && !isExpanded && morph.value <= 0.004f) {
                mounted = false
            }
        }
    }

    LaunchedEffect(mounted, effectiveVisible, morph.isRunning, reveal.isRunning) {
        if (mounted && !effectiveVisible && !morph.isRunning && !reveal.isRunning &&
            morph.value <= 0.004f && reveal.value <= 0.004f
        ) {
            mounted = false
        }
    }

    val pressScale by animateFloatAsState(
        targetValue = if (pressed && !isExpanded) 0.90f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
        label = "scrollFabPressScale",
    )
    val horizontalBias by animateFloatAsState(
        targetValue = when (position) {
            "Left" -> -1f
            "Center" -> 0f
            else -> 1f
        },
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "scrollFabPosBias",
    )

    if (!mounted) return

    val isRightSide = position != "Left"
    val statusBarTopPx = WindowInsets.statusBars.getTop(density).toFloat()
    val navBarBottomPx = WindowInsets.navigationBars.getBottom(density).toFloat()
    val floatingBarHeightPx = with(density) { LocalFloatingBarHeight.current.toPx() }
    val audioPlayerHeightPx = with(density) { LocalAudioPlayerHeight.current.toPx() }
    val bottomExtraPx = with(density) { bottomExtraOffset.toPx() }
    val edgeMarginPx = with(density) { 18.dp.toPx() }
    val fabSizePx = with(density) { ScrubberFabSize.toPx() }
    val fabRadiusPx = fabSizePx / 2f
    val baseLinearHeightPx = with(density) { 226.dp.toPx() }
    val linearWidthPx = with(density) { 26.dp.toPx() }
    val radialExpandedRadiusPx = with(density) { 74.dp.toPx() }
    // Lift 360° ring high enough that its bottom edge stays cleanly 20dp+ above the floating dock!
    val radialLiftYPx = radialExpandedRadiusPx - fabRadiusPx + with(density) { 12.dp.toPx() }
    val focusWheelSpanPx = with(density) { 260.dp.toPx() }
    val maxRevealDropPx = with(density) { 22.dp.toPx() }
    val baseDomeVisibleHeightPx = with(density) { 172.dp.toPx() } + navBarBottomPx + audioPlayerHeightPx

    val liveIndicator = if (isExpanded) {
        latestIndicator(scrubProgress).also { if (it != null) cachedIndicator = it }
    } else {
        cachedIndicator
    }

    fun triggerDetentHaptic(groupKey: String?) {
        val now = System.nanoTime() / 1_000_000L
        if (groupKey != null && groupKey != lastHapticGroup && now - lastHapticMs >= 36L) {
            lastHapticGroup = groupKey
            lastHapticMs = now
            haptics.perform(AppHapticKind.ScrubberTick)
        }
    }

    fun applyScrubProgress(nextProgress: Float) {
        val clamped = nextProgress.coerceIn(0f, 1f)
        // Always update scrubProgress with ZERO deadband so even ultra-slow 0.2px/frame motion stays 1:1!
        scrubProgress = clamped
        val ind = latestIndicator(clamped)
        if (ind != null) cachedIndicator = ind
        if (abs(clamped - lastScrolledProgress) >= 0.0005f) {
            lastScrolledProgress = clamped
            latestScrubTo(clamped)
        }
        val fallbackTick = "${(clamped * 28f).roundToInt()}"
        triggerDetentHaptic(ind?.groupKey ?: fallbackTick)
    }

    val morphProvider: () -> Float = { morph.value.coerceIn(0f, 1f) }
    val revealProvider: () -> Float = { reveal.value.coerceIn(0f, 1f) }
    val progressProvider: () -> Float = {
        if (isExpanded || morph.value > 0.01f) scrubProgress else latestProgress
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val heightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)

        val minCenterX = edgeMarginPx + fabRadiusPx
        val maxCenterX = (widthPx - edgeMarginPx - fabRadiusPx).coerceAtLeast(minCenterX)
        val anchorCenterX = lerpFloat(minCenterX, maxCenterX, (horizontalBias + 1f) / 2f)
        val bottomInsetPx = navBarBottomPx + floatingBarHeightPx + with(density) { 10.dp.toPx() } + bottomExtraPx
        val anchorCenterY = (heightPx - bottomInsetPx - fabRadiusPx).coerceAtLeast(fabRadiusPx + edgeMarginPx)
        val maxLinearAboveAnchorPx = (anchorCenterY + fabRadiusPx - statusBarTopPx - with(density) { 64.dp.toPx() })
            .coerceAtLeast(with(density) { 128.dp.toPx() })
        val linearHeightPx = minOf(baseLinearHeightPx, maxLinearAboveAnchorPx)
        val domeVisibleHeightPx = minOf(baseDomeVisibleHeightPx, heightPx * 0.56f)

        // 1. Visual Morph Layer — draw-phase Animatables, zero full-screen FBO allocation
        Box(modifier = Modifier.fillMaxSize()) {
            when (latestStyle) {
                QuickScrubberStyle.Linear -> MorphingLinearScrubber(
                    anchorCenterX = anchorCenterX,
                    anchorCenterY = anchorCenterY,
                    fabSizePx = fabSizePx,
                    expandedWidthPx = linearWidthPx,
                    expandedHeightPx = linearHeightPx,
                    maxRevealDropPx = maxRevealDropPx,
                    morphProvider = morphProvider,
                    revealProvider = revealProvider,
                    pressScale = pressScale,
                    progressProvider = progressProvider,
                    isRightSide = isRightSide,
                    indicator = liveIndicator,
                    cardColor = salt.card,
                    trackBgColor = salt.subCard,
                    borderColor = salt.subtleBorder,
                    accentColor = colors.primary,
                    onSurfaceVariant = colors.onSurfaceVariant,
                )

                QuickScrubberStyle.Radial -> MorphingRadialScrubber(
                    anchorCenterX = anchorCenterX,
                    anchorCenterY = anchorCenterY,
                    screenWidthPx = widthPx,
                    fabRadiusPx = fabRadiusPx,
                    expandedRadiusPx = radialExpandedRadiusPx,
                    liftYPx = radialLiftYPx,
                    maxRevealDropPx = maxRevealDropPx,
                    morphProvider = morphProvider,
                    revealProvider = revealProvider,
                    pressScale = pressScale,
                    progressProvider = progressProvider,
                    indicator = liveIndicator,
                    cardColor = salt.card,
                    accentColor = colors.primary,
                    onSurfaceVariant = colors.onSurfaceVariant,
                    onSurface = colors.onSurface,
                )

                QuickScrubberStyle.FocusDial -> MorphingCameraFocusDial(
                    anchorCenterX = anchorCenterX,
                    anchorCenterY = anchorCenterY,
                    screenWidthPx = widthPx,
                    screenHeightPx = heightPx,
                    domeVisibleHeightPx = domeVisibleHeightPx,
                    fabRadiusPx = fabRadiusPx,
                    maxRevealDropPx = maxRevealDropPx,
                    morphProvider = morphProvider,
                    revealProvider = revealProvider,
                    pressScale = pressScale,
                    progressProvider = progressProvider,
                    indicator = liveIndicator,
                    landmarks = cachedLandmarks,
                    isDarkSurface = salt.isDark,
                    cardColor = salt.card,
                    borderColor = salt.subtleBorder,
                    accentColor = colors.primary,
                    onSurface = colors.onSurface,
                    onSurfaceVariant = colors.onSurfaceVariant,
                )
            }

            // Up-arrow icon (20x20dp) smoothly tracks reveal & morph
            val arrowSizePx = with(density) { 20.dp.toPx() }
            Box(
                modifier = Modifier
                    .offset {
                        val dropY = lerpFloat(maxRevealDropPx, 0f, revealProvider())
                        IntOffset(
                            x = (anchorCenterX - arrowSizePx / 2f).roundToInt(),
                            y = (anchorCenterY + dropY - arrowSizePx / 2f).roundToInt(),
                        )
                    }
                    .size(20.dp)
                    .graphicsLayer {
                        val r = revealProvider()
                        val m = morphProvider()
                        val arrowFade = (1f - m * 3.1f).coerceIn(0f, 1f)
                        alpha = r * arrowFade
                        val s = lerpFloat(0.72f, 1f, r) * lerpFloat(1f, 0.52f, (m * 2.5f).coerceIn(0f, 1f)) * pressScale
                        scaleX = s
                        scaleY = s
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp).rotate(-90f),
                    tint = colors.primary,
                )
            }
        }

        // 2. Tight Pinned Interactive Layer (ONLY covers the active scrubber shape; everything outside
        // passes straight through to the underlying page/list/buttons and auto-dismisses the scrubber!)
        if (pinned && keepOpen && !scrubbing) {
            when (latestStyle) {
                QuickScrubberStyle.Linear -> {
                    val railHitWidthPx = with(density) { 48.dp.toPx() }
                    val railBottomY = anchorCenterY + fabRadiusPx
                    val railTopY = railBottomY - linearHeightPx
                    Box(
                        modifier = Modifier
                            .offset {
                                IntOffset(
                                    x = (anchorCenterX - railHitWidthPx / 2f).roundToInt(),
                                    y = railTopY.roundToInt(),
                                )
                            }
                            .size(
                                width = with(density) { railHitWidthPx.toDp() },
                                height = with(density) { linearHeightPx.toDp() },
                            )
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    outsideTouchSignal?.markInsideScrubberDown()
                                    down.consume()
                                    pinnedDragging = true
                                    try {
                                        applyScrubProgress(
                                            ScrollScrubberMath.linearDragProgress(
                                                touchYFromTrackTopPx = down.position.y,
                                                trackHeightPx = linearHeightPx,
                                            ),
                                        )
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!change.pressed) break
                                            change.consume()
                                            applyScrubProgress(
                                                ScrollScrubberMath.linearDragProgress(
                                                    touchYFromTrackTopPx = change.position.y,
                                                    trackHeightPx = linearHeightPx,
                                                ),
                                            )
                                        }
                                    } finally {
                                        pinnedDragging = false
                                    }
                                }
                            },
                    )
                }

                QuickScrubberStyle.Radial -> {
                    val inwardShift = (radialExpandedRadiusPx - fabRadiusPx + with(density) { 6.dp.toPx() })
                    val centerShiftX = when {
                        anchorCenterX + radialExpandedRadiusPx > widthPx - edgeMarginPx -> -inwardShift
                        anchorCenterX - radialExpandedRadiusPx < edgeMarginPx -> inwardShift
                        else -> 0f
                    }
                    val radialCenterX = anchorCenterX + centerShiftX
                    val radialCenterY = anchorCenterY - radialLiftYPx
                    val discSizePx = radialExpandedRadiusPx * 2f
                    val discHalfPx = radialExpandedRadiusPx
                    Box(
                        modifier = Modifier
                            .offset {
                                IntOffset(
                                    x = (radialCenterX - discHalfPx).roundToInt(),
                                    y = (radialCenterY - discHalfPx).roundToInt(),
                                )
                            }
                            .size(with(density) { discSizePx.toDp() })
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    outsideTouchSignal?.markInsideScrubberDown()
                                    down.consume()
                                    pinnedDragging = true
                                    try {
                                        applyScrubProgress(
                                            ScrollScrubberMath.radialAngleProgress(
                                                dxPx = down.position.x - discHalfPx,
                                                dyPx = down.position.y - discHalfPx,
                                                previousProgress = scrubProgress,
                                            ),
                                        )
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!change.pressed) break
                                            change.consume()
                                            applyScrubProgress(
                                                ScrollScrubberMath.radialAngleProgress(
                                                    dxPx = change.position.x - discHalfPx,
                                                    dyPx = change.position.y - discHalfPx,
                                                    previousProgress = scrubProgress,
                                                ),
                                            )
                                        }
                                    } finally {
                                        pinnedDragging = false
                                    }
                                }
                            },
                    )
                }

                QuickScrubberStyle.FocusDial -> {
                    val domeHeightDp = with(density) { domeVisibleHeightPx.toDp() }
                    val playerClearanceDp = with(density) {
                        if (audioPlayerHeightPx > 0f) (navBarBottomPx + floatingBarHeightPx).toDp() else 0.dp
                    }
                    val interactiveHeightDp = (domeHeightDp - playerClearanceDp).coerceAtLeast(96.dp)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = playerClearanceDp)
                            .fillMaxWidth()
                            .height(interactiveHeightDp)
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    outsideTouchSignal?.markInsideScrubberDown()
                                    down.consume()
                                    pinnedDragging = true
                                    var lastX = down.position.x
                                    var lastTimeMs = System.nanoTime() / 1_000_000L
                                    try {
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!change.pressed) break
                                            change.consume()
                                            val nowMs = System.nanoTime() / 1_000_000L
                                            val dtSec = ((nowMs - lastTimeMs).coerceAtLeast(4L)) / 1000f
                                            val dx = change.position.x - lastX
                                            lastX = change.position.x
                                            lastTimeMs = nowMs
                                            if (dx != 0f) {
                                                val next = ScrollScrubberMath.focusDialHorizontalStep(
                                                    currentProgress = scrubProgress,
                                                    deltaXPx = dx,
                                                    wheelSpanPx = focusWheelSpanPx,
                                                    speedPxPerSec = dx / dtSec,
                                                    isRightAnchored = isRightSide,
                                                )
                                                applyScrubProgress(next)
                                            }
                                        }
                                    } finally {
                                        pinnedDragging = false
                                    }
                                }
                            },
                    )
                }
            }
        }

        // 3. Fixed Gesture Hit-Target pinned strictly at anchorCenter (hidden while a pinned scrubber's
        // dedicated tight hit area is active so it doesn't intercept touches inside the expanded rail/ring/dome)
        if (effectiveVisible && !(pinned && keepOpen && !scrubbing)) {
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            x = (anchorCenterX - fabRadiusPx).roundToInt(),
                            y = (anchorCenterY - fabRadiusPx).roundToInt(),
                        )
                    }
                    .size(ScrubberFabSize)
                    .semantics {
                        role = Role.Button
                        contentDescription = if (enableQuickScrub) "回到顶部，长按拖动可快速定位" else "回到顶部"
                    }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            outsideTouchSignal?.markInsideScrubberDown()
                            pressed = true
                            var isLongScrub = false
                            var lastMoveX = down.position.x
                            var lastMoveTimeMs = System.nanoTime() / 1_000_000L
                            val touchSlop = viewConfiguration.touchSlop

                            try {
                                if (latestEnableScrub) {
                                    var movedTooFar = false
                                    var releasedEarly = false
                                    try {
                                        withTimeout(230L) {
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                if (!change.pressed) {
                                                    if (!movedTooFar) {
                                                        haptics.perform(AppHapticKind.SubtleTick)
                                                        latestScrollToTop()
                                                    }
                                                    releasedEarly = true
                                                    break
                                                }
                                                val dist = (change.position - down.position).getDistance()
                                                if (dist > touchSlop * 1.4f) {
                                                    movedTooFar = true
                                                }
                                            }
                                        }
                                    } catch (_: PointerEventTimeoutCancellationException) {
                                        if (!movedTooFar) {
                                            isLongScrub = true
                                            if (morph.value < 0.05f) {
                                                scrubProgress = latestProgress
                                                lastScrolledProgress = latestProgress
                                            }
                                            scrubbing = true
                                            if (latestKeepOpen) {
                                                pinned = true
                                            }
                                            lastHapticGroup = latestIndicator(scrubProgress)?.groupKey
                                            lastHapticMs = System.nanoTime() / 1_000_000L
                                            haptics.perform(AppHapticKind.LongPress)
                                        }
                                    }
                                    if (releasedEarly) {
                                        pressed = false
                                        return@awaitEachGesture
                                    }
                                } else {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) {
                                            if ((change.position - down.position).getDistance() <= touchSlop * 1.4f) {
                                                haptics.perform(AppHapticKind.SubtleTick)
                                                latestScrollToTop()
                                            }
                                            pressed = false
                                            return@awaitEachGesture
                                        }
                                    }
                                }

                                while (isLongScrub) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    change.consume()

                                    val nowMs = System.nanoTime() / 1_000_000L
                                    val dtSec = ((nowMs - lastMoveTimeMs).coerceAtLeast(4L)) / 1000f
                                    val dx = change.position.x - lastMoveX
                                    val speedX = dx / dtSec
                                    lastMoveX = change.position.x
                                    lastMoveTimeMs = nowMs

                                    val relX = change.position.x - fabRadiusPx
                                    val relY = change.position.y - fabRadiusPx

                                    val nextProgress = when (latestStyle) {
                                        QuickScrubberStyle.Linear -> {
                                            val railTopLocal = fabSizePx - linearHeightPx
                                            ScrollScrubberMath.linearDragProgress(
                                                touchYFromTrackTopPx = change.position.y - railTopLocal,
                                                trackHeightPx = linearHeightPx,
                                            )
                                        }
                                        QuickScrubberStyle.Radial -> {
                                            val inwardShift = (radialExpandedRadiusPx - fabRadiusPx + with(density) { 6.dp.toPx() })
                                            val centerShiftX = when {
                                                anchorCenterX + radialExpandedRadiusPx > widthPx - edgeMarginPx -> -inwardShift
                                                anchorCenterX - radialExpandedRadiusPx < edgeMarginPx -> inwardShift
                                                else -> 0f
                                            }
                                            ScrollScrubberMath.radialAngleProgress(
                                                dxPx = relX - centerShiftX,
                                                dyPx = relY + radialLiftYPx,
                                                previousProgress = scrubProgress,
                                            )
                                        }
                                        QuickScrubberStyle.FocusDial -> {
                                            if (dx == 0f) scrubProgress else ScrollScrubberMath.focusDialHorizontalStep(
                                                currentProgress = scrubProgress,
                                                deltaXPx = dx,
                                                wheelSpanPx = focusWheelSpanPx,
                                                speedPxPerSec = speedX,
                                                isRightAnchored = isRightSide,
                                            )
                                        }
                                    }
                                    applyScrubProgress(nextProgress)
                                }
                            } finally {
                                pressed = false
                                if (isLongScrub) {
                                    scrubbing = false
                                }
                            }
                        }
                    },
            )
        }
    }
}

/**
 * Style 1 (Default): The 48x48 circular FAB stretches upward into a sleek vertical pill rail
 * paired with a compact content-hugging indicator bubble.
 */
@Composable
private fun MorphingLinearScrubber(
    anchorCenterX: Float,
    anchorCenterY: Float,
    fabSizePx: Float,
    expandedWidthPx: Float,
    expandedHeightPx: Float,
    maxRevealDropPx: Float,
    morphProvider: () -> Float,
    revealProvider: () -> Float,
    pressScale: Float,
    progressProvider: () -> Float,
    isRightSide: Boolean,
    indicator: ScrollScrubIndicator?,
    cardColor: Color,
    trackBgColor: Color,
    borderColor: Color,
    accentColor: Color,
    onSurfaceVariant: Color,
) {
    val density = LocalDensity.current
    val fabRadiusPx = fabSizePx / 2f
    var bubbleWidthPx by remember { mutableIntStateOf(with(density) { 84.dp.toPx().roundToInt() }) }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val reveal = revealProvider()
        if (reveal <= 0.002f) return@Canvas
        val morph = morphProvider()
        val progress = progressProvider()
        val dropY = lerpFloat(maxRevealDropPx, 0f, reveal)
        val revealScale = lerpFloat(0.72f, 1f, reveal)
        val effectiveScale = lerpFloat(pressScale * revealScale, revealScale, morph)

        val w = lerpFloat(fabSizePx, expandedWidthPx, morph) * effectiveScale
        val h = lerpFloat(fabSizePx, expandedHeightPx, morph) * effectiveScale
        val centerY = anchorCenterY + dropY
        val bottomY = centerY + fabRadiusPx * effectiveScale
        val left = anchorCenterX - w / 2f
        val top = bottomY - h
        val corner = w / 2f

        drawRoundRect(
            color = Color.Black.copy(alpha = lerpFloat(0.14f, 0.22f, morph) * reveal),
            topLeft = Offset(left, top + 2.dp.toPx()),
            size = Size(w, h),
            cornerRadius = CornerRadius(corner, corner),
        )
        drawRoundRect(
            color = cardColor.copy(alpha = reveal),
            topLeft = Offset(left, top),
            size = Size(w, h),
            cornerRadius = CornerRadius(corner, corner),
        )
        val outlineColor = if (morph > 0.05f) accentColor.copy(alpha = 0.24f * morph * reveal)
            else borderColor.copy(alpha = 0.45f * reveal)
        drawRoundRect(
            color = outlineColor,
            topLeft = Offset(left, top),
            size = Size(w, h),
            cornerRadius = CornerRadius(corner, corner),
            style = Stroke(width = 1.dp.toPx()),
        )

        val ringAlpha = (1f - morph * 2.8f).coerceIn(0f, 1f) * reveal
        if (ringAlpha > 0.01f) {
            val strokeW = 2.6.dp.toPx() * effectiveScale
            val inset = 2.dp.toPx() * effectiveScale + strokeW / 2f
            val arcDiam = (w - inset * 2f).coerceAtLeast(2f)
            val arcTopLeft = Offset(left + inset, top + inset)
            val arcSize = Size(arcDiam, arcDiam)
            drawArc(
                color = onSurfaceVariant.copy(alpha = 0.16f * ringAlpha),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )
            val sweep = (progress * 360f).coerceIn(0f, 360f)
            if (sweep > 0.5f) {
                drawArc(
                    color = accentColor.copy(alpha = ringAlpha),
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round),
                )
            }
        }

        val railAlpha = ((morph - 0.18f) / 0.82f).coerceIn(0f, 1f) * reveal
        if (railAlpha > 0.01f) {
            val grooveW = 5.dp.toPx()
            val vPad = 14.dp.toPx()
            val usableH = (h - vPad * 2f).coerceAtLeast(1f)
            val grooveLeft = anchorCenterX - grooveW / 2f
            val grooveTop = top + vPad

            drawRoundRect(
                color = trackBgColor.copy(alpha = railAlpha),
                topLeft = Offset(grooveLeft, grooveTop),
                size = Size(grooveW, usableH),
                cornerRadius = CornerRadius(grooveW / 2f, grooveW / 2f),
            )
            val fillH = (usableH * progress.coerceIn(0f, 1f)).coerceAtLeast(grooveW)
            drawRoundRect(
                color = accentColor.copy(alpha = 0.85f * railAlpha),
                topLeft = Offset(grooveLeft, grooveTop),
                size = Size(grooveW, fillH),
                cornerRadius = CornerRadius(grooveW / 2f, grooveW / 2f),
            )

            val thumbY = grooveTop + usableH * progress.coerceIn(0f, 1f)
            val thumbR = lerpFloat(4.dp.toPx(), 8.5.dp.toPx(), (railAlpha / reveal.coerceAtLeast(0.01f)).coerceIn(0f, 1f))
            drawCircle(
                color = accentColor.copy(alpha = 0.24f * railAlpha),
                radius = thumbR + 4.dp.toPx(),
                center = Offset(anchorCenterX, thumbY),
            )
            drawCircle(
                color = accentColor.copy(alpha = railAlpha),
                radius = thumbR,
                center = Offset(anchorCenterX, thumbY),
            )
            drawCircle(
                color = cardColor.copy(alpha = railAlpha),
                radius = thumbR * 0.42f,
                center = Offset(anchorCenterX, thumbY),
            )
        }
    }

    if (indicator != null) {
        val vPadPx = with(density) { 14.dp.toPx() }
        val bubbleHalfH = with(density) { 25.dp.toPx() }
        val gapFromRailCenter = with(density) { 24.dp.toPx() }
        ScrubIndicatorBubble(
            indicator = indicator,
            modifier = Modifier
                .offset {
                    val dropY = lerpFloat(maxRevealDropPx, 0f, revealProvider())
                    val railBottom = anchorCenterY + dropY + fabRadiusPx
                    val railTop = railBottom - expandedHeightPx
                    val thumbY = railTop + vPadPx + (expandedHeightPx - vPadPx * 2f) * progressProvider().coerceIn(0f, 1f)
                    val x = if (isRightSide) {
                        (anchorCenterX - gapFromRailCenter - bubbleWidthPx).roundToInt()
                    } else {
                        (anchorCenterX + gapFromRailCenter).roundToInt()
                    }
                    IntOffset(x = x, y = (thumbY - bubbleHalfH).roundToInt())
                }
                .onSizeChanged { if (it.width > 0) bubbleWidthPx = it.width }
                .graphicsLayer {
                    val m = ((morphProvider() - 0.16f) / 0.84f).coerceIn(0f, 1f)
                    val r = revealProvider()
                    alpha = m * r
                    val s = lerpFloat(0.84f, 1f, m) * lerpFloat(0.84f, 1f, r)
                    scaleX = s
                    scaleY = s
                },
        )
    }
}

/**
 * Style 2: The 48x48 circular FAB expands concentrically into a 360° graduated orbital dial,
 * lifted cleanly above the floating navigation bar so it never overlaps the dock.
 */
@Composable
private fun MorphingRadialScrubber(
    anchorCenterX: Float,
    anchorCenterY: Float,
    screenWidthPx: Float,
    fabRadiusPx: Float,
    expandedRadiusPx: Float,
    liftYPx: Float,
    maxRevealDropPx: Float,
    morphProvider: () -> Float,
    revealProvider: () -> Float,
    pressScale: Float,
    progressProvider: () -> Float,
    indicator: ScrollScrubIndicator?,
    cardColor: Color,
    accentColor: Color,
    onSurfaceVariant: Color,
    onSurface: Color,
) {
    val density = LocalDensity.current
    val edgePadPx = with(density) { 18.dp.toPx() }
    val inwardShift = (expandedRadiusPx - fabRadiusPx + with(density) { 6.dp.toPx() })
    val targetShiftX = when {
        anchorCenterX + expandedRadiusPx > screenWidthPx - edgePadPx -> -inwardShift
        anchorCenterX - expandedRadiusPx < edgePadPx -> inwardShift
        else -> 0f
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val reveal = revealProvider()
        if (reveal <= 0.002f) return@Canvas
        val morph = morphProvider()
        val progress = progressProvider()
        val dropY = lerpFloat(maxRevealDropPx, 0f, reveal)
        val revealScale = lerpFloat(0.72f, 1f, reveal)

        val curCenterX = anchorCenterX + targetShiftX * morph
        val curCenterY = anchorCenterY + dropY - liftYPx * morph
        val center = Offset(curCenterX, curCenterY)
        val curRadius = lerpFloat(fabRadiusPx * pressScale, expandedRadiusPx, morph) * revealScale

        drawCircle(
            color = Color.Black.copy(alpha = lerpFloat(0.14f, 0.24f, morph) * reveal),
            radius = curRadius,
            center = center + Offset(0f, 3.dp.toPx()),
        )
        drawCircle(
            color = cardColor.copy(alpha = 0.96f * reveal),
            radius = curRadius,
            center = center,
        )

        val ringStroke = lerpFloat(2.6.dp.toPx(), 6.dp.toPx(), morph) * revealScale
        val ringR = (curRadius - lerpFloat(3.5.dp.toPx(), 10.dp.toPx(), morph) * revealScale).coerceAtLeast(2f)
        val arcTopLeft = Offset(center.x - ringR, center.y - ringR)
        val arcSize = Size(ringR * 2f, ringR * 2f)

        drawArc(
            color = onSurfaceVariant.copy(alpha = lerpFloat(0.16f, 0.20f, morph) * reveal),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = arcTopLeft,
            size = arcSize,
            style = Stroke(width = ringStroke, cap = StrokeCap.Round),
        )

        val tickAlpha = ((morph - 0.25f) / 0.75f).coerceIn(0f, 1f) * reveal
        if (tickAlpha > 0.01f) {
            val tickOuter = ringR - 6.dp.toPx()
            for (i in 0 until 36) {
                val deg = i * 10f - 90f
                val rad = deg * PI / 180.0
                val major = i % 3 == 0
                val len = if (major) 7.dp.toPx() else 3.5.dp.toPx()
                val start = Offset(center.x + ((tickOuter - len) * cos(rad)).toFloat(), center.y + ((tickOuter - len) * sin(rad)).toFloat())
                val end = Offset(center.x + (tickOuter * cos(rad)).toFloat(), center.y + (tickOuter * sin(rad)).toFloat())
                drawLine(
                    color = onSurfaceVariant.copy(alpha = (if (major) 0.50f else 0.24f) * tickAlpha),
                    start = start,
                    end = end,
                    strokeWidth = if (major) 1.6.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }

        val sweep = (progress.coerceIn(0f, 1f) * 360f)
        if (sweep > 0.5f) {
            drawArc(
                color = accentColor.copy(alpha = reveal),
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = ringStroke, cap = StrokeCap.Round),
            )
        }

        val thumbAlpha = ((morph - 0.15f) / 0.85f).coerceIn(0f, 1f) * reveal
        if (thumbAlpha > 0.01f) {
            val rad = (-90f + sweep) * PI / 180.0
            val thumbPos = Offset(center.x + (ringR * cos(rad)).toFloat(), center.y + (ringR * sin(rad)).toFloat())
            val thumbR = 8.5.dp.toPx() * (thumbAlpha / reveal.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
            drawCircle(color = accentColor.copy(alpha = 0.26f * thumbAlpha), radius = thumbR + 4.dp.toPx(), center = thumbPos)
            drawCircle(color = accentColor.copy(alpha = thumbAlpha), radius = thumbR, center = thumbPos)
            drawCircle(color = cardColor.copy(alpha = thumbAlpha), radius = thumbR * 0.42f, center = thumbPos)
        }
    }

    if (indicator != null) {
        val boxW = with(density) { 104.dp.toPx() }
        val boxH = with(density) { 52.dp.toPx() }
        Box(
            modifier = Modifier
                .offset {
                    val m = morphProvider()
                    val dropY = lerpFloat(maxRevealDropPx, 0f, revealProvider())
                    val cx = anchorCenterX + targetShiftX * m
                    val cy = anchorCenterY + dropY - liftYPx * m
                    IntOffset((cx - boxW / 2f).roundToInt(), (cy - boxH / 2f).roundToInt())
                }
                .size(width = 104.dp, height = 52.dp)
                .graphicsLayer {
                    val m = ((morphProvider() - 0.30f) / 0.70f).coerceIn(0f, 1f)
                    val r = revealProvider()
                    alpha = m * r
                    val s = lerpFloat(0.82f, 1f, m) * lerpFloat(0.82f, 1f, r)
                    scaleX = s
                    scaleY = s
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = indicator.primary,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = accentColor,
                    maxLines = 1,
                )
                if (indicator.secondary.isNotBlank()) {
                    Text(
                        text = indicator.secondary,
                        style = MaterialTheme.typography.labelSmall,
                        color = onSurface.copy(alpha = 0.72f),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Style 3 (FocusDial): Flagship Camera Zoom Wheel — bottom curved semi-circular dome with
 * fixed 12-o'clock accent needle, high-contrast frosted readout pill directly above the needle,
 * rotating radial ticks, and two-line curved real landmarks.
 */
@Composable
private fun MorphingCameraFocusDial(
    anchorCenterX: Float,
    anchorCenterY: Float,
    screenWidthPx: Float,
    screenHeightPx: Float,
    domeVisibleHeightPx: Float,
    fabRadiusPx: Float,
    maxRevealDropPx: Float,
    morphProvider: () -> Float,
    revealProvider: () -> Float,
    pressScale: Float,
    progressProvider: () -> Float,
    indicator: ScrollScrubIndicator?,
    landmarks: List<DialLandmark>,
    isDarkSurface: Boolean,
    cardColor: Color,
    borderColor: Color,
    accentColor: Color,
    onSurface: Color,
    onSurfaceVariant: Color,
) {
    val density = LocalDensity.current
    val wheelRadiusPx = (screenWidthPx * 0.78f).coerceIn(with(density) { 260.dp.toPx() }, with(density) { 420.dp.toPx() })
    val wheelCenterX = screenWidthPx / 2f
    val domeTopY = screenHeightPx - domeVisibleHeightPx
    val wheelCenterY = domeTopY + wheelRadiusPx
    var readoutWidthPx by remember { mutableIntStateOf(with(density) { 140.dp.toPx().roundToInt() }) }
    var readoutHeightPx by remember { mutableIntStateOf(with(density) { 64.dp.toPx().roundToInt() }) }

    val primaryPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = with(density) { 12.5.sp.toPx() }
        }
    }
    val secondaryPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT
            textSize = with(density) { 9.5.sp.toPx() }
        }
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val reveal = revealProvider()
        if (reveal <= 0.002f) return@Canvas
        val morph = morphProvider()
        val progress = progressProvider()
        val dropY = lerpFloat(maxRevealDropPx, 0f, reveal)
        val revealScale = lerpFloat(0.72f, 1f, reveal)

        val fabPhase = (1f - morph * 2.2f).coerceIn(0f, 1f) * reveal
        if (fabPhase > 0.01f) {
            val slideT = (morph * 2.2f).coerceIn(0f, 1f)
            val cx = lerpFloat(anchorCenterX, wheelCenterX, slideT * 0.35f)
            val cy = lerpFloat(anchorCenterY + dropY, domeTopY + with(density) { 40.dp.toPx() }, slideT * 0.45f)
            val r = fabRadiusPx * lerpFloat(pressScale * revealScale, 1.25f * revealScale, slideT)
            val center = Offset(cx, cy)

            drawCircle(color = Color.Black.copy(alpha = 0.14f * fabPhase), radius = r, center = center + Offset(0f, 2.dp.toPx()))
            drawCircle(color = cardColor.copy(alpha = fabPhase), radius = r, center = center)
            val strokeW = 2.6.dp.toPx() * revealScale
            val arcR = (r - 2.dp.toPx() * revealScale - strokeW / 2f).coerceAtLeast(2f)
            val arcTopLeft = Offset(center.x - arcR, center.y - arcR)
            val arcSize = Size(arcR * 2f, arcR * 2f)
            drawArc(
                color = onSurfaceVariant.copy(alpha = 0.16f * fabPhase),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = strokeW, cap = StrokeCap.Round),
            )
            val sweep = (progress * 360f).coerceIn(0f, 360f)
            if (sweep > 0.5f) {
                drawArc(
                    color = accentColor.copy(alpha = fabPhase),
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round),
                )
            }
        }

        val dialT = ((morph - 0.06f) / 0.94f).coerceIn(0f, 1f) * reveal
        if (dialT > 0.005f) {
            val riseOffset = lerpFloat(with(density) { 116.dp.toPx() }, 0f, dialT)
            val dialCenter = Offset(wheelCenterX, wheelCenterY + riseOffset)

            // Soft feathered gradient scrim behind dome & readout for high readability on any background
            val scrimTop = (domeTopY - with(density) { 128.dp.toPx() }).coerceAtLeast(0f)
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        (if (isDarkSurface) Color.Black else Color(0xFF0E1320)).copy(alpha = (if (isDarkSurface) 0.60f else 0.24f) * dialT),
                    ),
                    startY = scrimTop,
                    endY = screenHeightPx,
                ),
                topLeft = Offset(0f, scrimTop),
                size = Size(screenWidthPx, screenHeightPx - scrimTop),
            )

            val domeFillBrush = Brush.radialGradient(
                colorStops = if (isDarkSurface) {
                    arrayOf(
                        0.0f to Color(0xF21C1E2A).copy(alpha = 0.96f * dialT),
                        0.72f to Color(0xEE151722).copy(alpha = 0.94f * dialT),
                        1.0f to Color(0xF80E1018).copy(alpha = 0.97f * dialT),
                    )
                } else {
                    arrayOf(
                        0.0f to cardColor.copy(alpha = 0.98f * dialT),
                        0.82f to cardColor.copy(alpha = 0.95f * dialT),
                        1.0f to borderColor.copy(alpha = 0.40f * dialT),
                    )
                },
                center = Offset(dialCenter.x, dialCenter.y - wheelRadiusPx * 0.72f),
                radius = wheelRadiusPx * 0.95f,
            )
            drawCircle(
                brush = domeFillBrush,
                radius = wheelRadiusPx,
                center = dialCenter,
            )

            drawArc(
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        (if (isDarkSurface) Color.White else accentColor).copy(alpha = (if (isDarkSurface) 0.22f else 0.30f) * dialT),
                        Color.Transparent,
                    ),
                    startX = dialCenter.x - wheelRadiusPx * 0.68f,
                    endX = dialCenter.x + wheelRadiusPx * 0.68f,
                ),
                startAngle = -142f,
                sweepAngle = 104f,
                useCenter = false,
                topLeft = Offset(dialCenter.x - wheelRadiusPx, dialCenter.y - wheelRadiusPx),
                size = Size(wheelRadiusPx * 2f, wheelRadiusPx * 2f),
                style = Stroke(width = 1.2.dp.toPx()),
            )

            val totalWheelSpanDeg = 96f
            val tickOuterR = wheelRadiusPx - 12.dp.toPx()
            val totalTicks = 60
            for (i in 0..totalTicks) {
                val frac = i.toFloat() / totalTicks.toFloat()
                val relDeg = (frac - progress) * totalWheelSpanDeg
                if (abs(relDeg) > 48f) continue
                val edgeFade = (1f - (abs(relDeg) / 48f).let { it * it }).coerceIn(0f, 1f)
                val isMajor = i % 10 == 0
                val isMedium = i % 5 == 0
                val tickLen = when {
                    isMajor -> 16.dp.toPx()
                    isMedium -> 11.dp.toPx()
                    else -> 7.dp.toPx()
                }
                val rad = (-90f + relDeg) * PI / 180.0
                val cosA = cos(rad).toFloat()
                val sinA = sin(rad).toFloat()
                val start = Offset(dialCenter.x + (tickOuterR - tickLen) * cosA, dialCenter.y + (tickOuterR - tickLen) * sinA)
                val end = Offset(dialCenter.x + tickOuterR * cosA, dialCenter.y + tickOuterR * sinA)
                val tickColor = if (isDarkSurface) Color.White else onSurface
                drawLine(
                    color = tickColor.copy(alpha = (if (isMajor) 0.88f else if (isMedium) 0.56f else 0.30f) * edgeFade * dialT),
                    start = start,
                    end = end,
                    strokeWidth = (if (isMajor) 1.8.dp.toPx() else 1.1.dp.toPx()),
                    cap = StrokeCap.Round,
                )
            }

            val primaryTextR = wheelRadiusPx - 44.dp.toPx()
            val secondaryTextR = wheelRadiusPx - 59.dp.toPx()
            val primaryBaseColor = if (isDarkSurface) Color.White else onSurface
            val secondaryBaseColor = if (isDarkSurface) Color(0xFFB8BCCB) else onSurfaceVariant
            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                for (lm in landmarks) {
                    val relDeg = (lm.progress - progress) * totalWheelSpanDeg
                    if (abs(relDeg) > 44f) continue
                    val edgeFade = (1f - (abs(relDeg) / 44f).let { it * it }).coerceIn(0f, 1f)
                    val nearCenter = (1f - (abs(relDeg) / 8f).coerceIn(0f, 1f))
                    val rad = (-90f + relDeg) * PI / 180.0
                    val cosA = cos(rad).toFloat()
                    val sinA = sin(rad).toFloat()

                    val pColor = if (nearCenter > 0.45f) accentColor else primaryBaseColor
                    primaryPaint.color = pColor.copy(alpha = (0.82f + 0.18f * nearCenter) * edgeFade * dialT).toArgb()
                    val px = dialCenter.x + primaryTextR * cosA
                    val py = dialCenter.y + primaryTextR * sinA

                    native.save()
                    native.translate(px, py)
                    native.rotate(relDeg)
                    native.drawText(lm.primary, 0f, 0f, primaryPaint)
                    native.restore()

                    if (lm.secondary.isNotBlank()) {
                        secondaryPaint.color = secondaryBaseColor.copy(alpha = 0.68f * edgeFade * dialT).toArgb()
                        val sx = dialCenter.x + secondaryTextR * cosA
                        val sy = dialCenter.y + secondaryTextR * sinA
                        native.save()
                        native.translate(sx, sy)
                        native.rotate(relDeg)
                        native.drawText(lm.secondary, 0f, 0f, secondaryPaint)
                        native.restore()
                    }
                }
            }

            val needleTop = dialCenter.y - wheelRadiusPx + 8.dp.toPx()
            val needleBottom = needleTop + 21.dp.toPx()
            drawLine(
                color = accentColor.copy(alpha = 0.28f * dialT),
                start = Offset(dialCenter.x, needleTop - 2.dp.toPx()),
                end = Offset(dialCenter.x, needleBottom + 2.dp.toPx()),
                strokeWidth = 7.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = accentColor.copy(alpha = dialT),
                start = Offset(dialCenter.x, needleTop),
                end = Offset(dialCenter.x, needleBottom),
                strokeWidth = 2.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }

    // Feathered soft-edge blur readout floating above the 12-o'clock needle (or crisp pill in low-perf mode)
    if (indicator != null) {
        val softBlurEnabled = LocalVisualPerformance.current.scrubberSoftBlur
        val maxRisePx = with(density) { 40.dp.toPx() }
        val gapAboveDomePx = with(density) { if (softBlurEnabled) 6.dp.toPx() else 12.dp.toPx() }
        val readoutModifier = Modifier
            .offset {
                val a = ((morphProvider() - 0.14f) / 0.86f).coerceIn(0f, 1f) * revealProvider()
                val readoutRise = lerpFloat(maxRisePx, 0f, a)
                val readoutBottomY = domeTopY - gapAboveDomePx + readoutRise
                IntOffset(
                    x = (wheelCenterX - readoutWidthPx / 2f).roundToInt(),
                    y = (readoutBottomY - readoutHeightPx).roundToInt(),
                )
            }
            .wrapContentWidth()
            .widthIn(min = 104.dp, max = 236.dp)
            .onSizeChanged {
                if (it.width > 0) readoutWidthPx = it.width
                if (it.height > 0) readoutHeightPx = it.height
            }
            .graphicsLayer {
                val a = ((morphProvider() - 0.14f) / 0.86f).coerceIn(0f, 1f) * revealProvider()
                alpha = a
                val s = lerpFloat(0.86f, 1f, a)
                scaleX = s
                scaleY = s
            }
        FeatheredScrubReadout(
            indicator = indicator,
            softBlurEnabled = softBlurEnabled,
            largeStyle = true,
            isDarkSurface = isDarkSurface,
            cardColor = cardColor,
            accentColor = accentColor,
            onSurfaceVariant = onSurfaceVariant,
            modifier = readoutModifier,
        )
    }
}

@Composable
private fun FeatheredScrubReadout(
    indicator: ScrollScrubIndicator,
    softBlurEnabled: Boolean,
    largeStyle: Boolean,
    isDarkSurface: Boolean,
    cardColor: Color,
    accentColor: Color,
    onSurfaceVariant: Color,
    modifier: Modifier = Modifier,
) {
    if (!softBlurEnabled) {
        val pillBg = if (largeStyle && isDarkSurface) Color(0xEB151722) else cardColor.copy(alpha = 0.96f)
        val pillBorder = accentColor.copy(alpha = if (isDarkSurface) 0.42f else 0.34f)
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(if (largeStyle) 18.dp else 14.dp),
            color = pillBg,
            border = BorderStroke(1.dp, pillBorder),
            shadowElevation = if (largeStyle) 12.dp else 8.dp,
        ) {
            Column(
                modifier = Modifier.padding(
                    horizontal = if (largeStyle) 16.dp else 12.dp,
                    vertical = if (largeStyle) 7.dp else 6.dp,
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = indicator.primary,
                    style = if (largeStyle) {
                        MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 19.sp)
                    } else {
                        MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                    },
                    color = accentColor,
                    maxLines = 1,
                )
                if (indicator.secondary.isNotBlank()) {
                    Text(
                        text = indicator.secondary,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        return
    }

    // True elliptical Gaussian-curve feathered mist: zero hard border & zero rectangular top/bottom cut.
    val mistCore = if (isDarkSurface) Color(0xFF0E0F17) else cardColor
    val coreAlpha = if (isDarkSurface) 0.90f else 0.94f
    val textShadowColor = if (isDarkSurface) Color.Black.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.80f)

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawBehind {
                    val rx = (size.width * 0.5f).coerceAtLeast(1f)
                    val ry = (size.height * 0.5f).coerceAtLeast(1f)
                    val cx = size.width * 0.5f
                    val cy = size.height * 0.5f
                    scale(scaleX = 1f, scaleY = ry / rx, pivot = Offset(cx, cy)) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                0.00f to mistCore.copy(alpha = coreAlpha),
                                0.28f to mistCore.copy(alpha = coreAlpha * 0.88f),
                                0.52f to mistCore.copy(alpha = coreAlpha * 0.52f),
                                0.74f to mistCore.copy(alpha = coreAlpha * 0.18f),
                                0.90f to mistCore.copy(alpha = coreAlpha * 0.04f),
                                1.00f to Color.Transparent,
                                center = Offset(cx, cy),
                                radius = rx,
                            ),
                            radius = rx,
                            center = Offset(cx, cy),
                        )
                    }
                },
        )
        Column(
            modifier = Modifier.padding(
                horizontal = if (largeStyle) 26.dp else 20.dp,
                vertical = if (largeStyle) 14.dp else 11.dp,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = indicator.primary,
                style = (if (largeStyle) {
                    MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 20.sp)
                } else {
                    MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }).copy(
                    shadow = Shadow(color = textShadowColor, offset = Offset(0f, 1.5f), blurRadius = 8f),
                ),
                color = accentColor,
                maxLines = 1,
            )
            if (indicator.secondary.isNotBlank()) {
                Text(
                    text = indicator.secondary,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        shadow = Shadow(color = textShadowColor, offset = Offset(0f, 1f), blurRadius = 6f),
                    ),
                    color = onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ScrubIndicatorBubble(
    indicator: ScrollScrubIndicator,
    modifier: Modifier = Modifier,
) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val softBlurEnabled = LocalVisualPerformance.current.scrubberSoftBlur
    FeatheredScrubReadout(
        indicator = indicator,
        softBlurEnabled = softBlurEnabled,
        largeStyle = false,
        isDarkSurface = salt.isDark,
        cardColor = salt.card,
        accentColor = colors.primary,
        onSurfaceVariant = colors.onSurfaceVariant,
        modifier = modifier
            .wrapContentWidth()
            .widthIn(min = 76.dp, max = 180.dp),
    )
}
