package io.github.bilidownload.ui.components

import android.os.Build
import android.view.WindowManager
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationEndReason
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FloatSpringSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy as LayerCompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.bilidownload.R
import io.github.bilidownload.radixFocusColor
import io.github.bilidownload.saltColors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class BadgeTone { Accent, Success, Warning, Error, Info, Neutral }

@Stable
private data class SaltPressBounceResult(
    val modifier: Modifier,
    val highlightAlpha: () -> Float,
)

@Composable
private fun rememberSaltPressBounce(
    interactionSource: MutableInteractionSource? = null,
    enabled: Boolean = true,
    pressedScale: Float = 0.88f,
    pressedAlpha: Float = 0.84f,
    highlightAlpha: Float = 0.11f,
    immediatePointer: Boolean = true,
): SaltPressBounceResult {
    val scope = rememberCoroutineScope()
    val scaleAnim = remember { Animatable(1f) }
    val alphaAnim = remember { Animatable(1f) }
    val highlightAnim = remember { Animatable(0f) }
    val latestPressedScale by rememberUpdatedState(pressedScale)
    val latestPressedAlpha by rememberUpdatedState(pressedAlpha)
    val latestHighlightAlpha by rememberUpdatedState(highlightAlpha)
    val latestEnabled by rememberUpdatedState(enabled)

    if (!immediatePointer && interactionSource != null) {
        LaunchedEffect(interactionSource) {
            var pressJob: Job? = null
            var releaseJob: Job? = null
            var pressStartNanos = 0L
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        if (!latestEnabled) return@collect
                        releaseJob?.cancel()
                        pressJob?.cancel()
                        pressStartNanos = System.nanoTime()
                        pressJob = launch {
                            launch {
                                scaleAnim.animateTo(
                                    targetValue = latestPressedScale,
                                    animationSpec = tween(durationMillis = 60, easing = FastOutSlowInEasing),
                                )
                            }
                            launch {
                                alphaAnim.animateTo(
                                    targetValue = latestPressedAlpha,
                                    animationSpec = tween(durationMillis = 50),
                                )
                            }
                            if (latestHighlightAlpha > 0f) {
                                highlightAnim.animateTo(
                                    targetValue = latestHighlightAlpha,
                                    animationSpec = tween(durationMillis = 50),
                                )
                            }
                        }
                    }
                    is PressInteraction.Release, is PressInteraction.Cancel -> {
                        releaseJob?.cancel()
                        val elapsedMs = (System.nanoTime() - pressStartNanos) / 1_000_000L
                        releaseJob = launch {
                            if (interaction is PressInteraction.Release && latestEnabled && elapsedMs < 65L) {
                                pressJob?.join()
                            } else {
                                pressJob?.cancel()
                            }
                            launch {
                                scaleAnim.animateTo(
                                    targetValue = 1f,
                                    animationSpec = spring(dampingRatio = 0.48f, stiffness = 460f),
                                )
                            }
                            launch {
                                alphaAnim.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(durationMillis = 150),
                                )
                            }
                            highlightAnim.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(durationMillis = 160),
                            )
                        }
                    }
                }
            }
        }
    }

    val pointerMod = if (immediatePointer) {
        Modifier.pointerInput(Unit) {
            val touchSlop = viewConfiguration.touchSlop
            var pressJob: Job? = null
            var releaseJob: Job? = null
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (!latestEnabled) return@awaitEachGesture
                releaseJob?.cancel()
                pressJob?.cancel()
                val pressStartNanos = System.nanoTime()
                pressJob = scope.launch {
                    launch {
                        scaleAnim.animateTo(
                            targetValue = latestPressedScale,
                            animationSpec = tween(durationMillis = 55, easing = FastOutSlowInEasing),
                        )
                    }
                    launch {
                        alphaAnim.animateTo(
                            targetValue = latestPressedAlpha,
                            animationSpec = tween(durationMillis = 45),
                        )
                    }
                    if (latestHighlightAlpha > 0f) {
                        highlightAnim.animateTo(
                            targetValue = latestHighlightAlpha,
                            animationSpec = tween(durationMillis = 45),
                        )
                    }
                }

                var canceled = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                    if (change == null) {
                        canceled = true
                        break
                    }
                    if (!change.pressed) {
                        break
                    }
                    val pos = change.position
                    val dx = pos.x - down.position.x
                    val dy = pos.y - down.position.y
                    val outOfBounds = pos.x < -touchSlop || pos.y < -touchSlop ||
                        pos.x > size.width + touchSlop || pos.y > size.height + touchSlop
                    if (dx * dx + dy * dy > touchSlop * touchSlop || outOfBounds) {
                        canceled = true
                        break
                    }
                }

                val elapsedMs = (System.nanoTime() - pressStartNanos) / 1_000_000L
                releaseJob?.cancel()
                releaseJob = scope.launch {
                    if (!canceled && latestEnabled && elapsedMs < 72L) {
                        pressJob?.join()
                    } else {
                        pressJob?.cancel()
                    }
                    launch {
                        scaleAnim.animateTo(
                            targetValue = 1f,
                            animationSpec = spring(dampingRatio = 0.44f, stiffness = 460f),
                        )
                    }
                    launch {
                        alphaAnim.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 150),
                        )
                    }
                    highlightAnim.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = 160),
                    )
                }
            }
        }
    } else {
        Modifier
    }

    val motionModifier = pointerMod.graphicsLayer {
        scaleX = scaleAnim.value
        scaleY = scaleAnim.value
        alpha = alphaAnim.value
    }
    return SaltPressBounceResult(modifier = motionModifier, highlightAlpha = { highlightAnim.value })
}

@Composable
fun Modifier.saltPressBounce(
    interactionSource: MutableInteractionSource? = null,
    enabled: Boolean = true,
    pressedScale: Float = 0.88f,
    pressedAlpha: Float = 0.84f,
    highlightAlpha: Float = 0f,
    immediatePointer: Boolean = true,
): Modifier {
    val result = rememberSaltPressBounce(
        interactionSource = interactionSource,
        enabled = enabled,
        pressedScale = pressedScale,
        pressedAlpha = pressedAlpha,
        highlightAlpha = highlightAlpha,
        immediatePointer = immediatePointer,
    )
    return this.then(result.modifier)
}

@Composable
fun SaltAnimatedAction(
    visible: Boolean,
    modifier: Modifier = Modifier,
    startSpacing: Dp = 0.dp,
    endSpacing: Dp = 0.dp,
    animateWidth: Boolean = true,
    content: @Composable () -> Unit,
) {
    val enterAnim = if (animateWidth) {
        expandHorizontally(
            animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f),
            expandFrom = Alignment.Start,
        ) + scaleIn(
            initialScale = 0.84f,
            animationSpec = spring(dampingRatio = 0.68f, stiffness = 500f),
        ) + fadeIn(tween(150))
    } else {
        scaleIn(
            initialScale = 0.86f,
            animationSpec = spring(dampingRatio = 0.72f, stiffness = 500f),
        ) + fadeIn(tween(170))
    }
    val exitAnim = if (animateWidth) {
        shrinkHorizontally(
            animationSpec = spring(dampingRatio = 0.90f, stiffness = 500f),
            shrinkTowards = Alignment.Start,
        ) + scaleOut(
            targetScale = 0.84f,
            animationSpec = tween(120),
        ) + fadeOut(tween(110))
    } else {
        scaleOut(
            targetScale = 0.86f,
            animationSpec = tween(120),
        ) + fadeOut(tween(110))
    }
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = enterAnim,
        exit = exitAnim,
    ) {
        Box(modifier = Modifier.padding(start = startSpacing, end = endSpacing)) {
            content()
        }
    }
}

@Composable
fun Modifier.pressScale(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return this
        .saltPressBounce(
            interactionSource = interactionSource,
            enabled = enabled,
            pressedScale = 0.97f,
            pressedAlpha = 0.95f,
            highlightAlpha = 0f,
            immediatePointer = false,
        )
        .clickable(
            enabled = enabled,
            interactionSource = interactionSource,
            indication = null,
            onClick = onClick,
        )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.saltCombinedPressBounce(
    enabled: Boolean = true,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return this
        .saltPressBounce(
            interactionSource = interactionSource,
            enabled = enabled,
            pressedScale = 0.97f,
            pressedAlpha = 0.95f,
            highlightAlpha = 0f,
            immediatePointer = false,
        )
        .combinedClickable(
            enabled = enabled,
            interactionSource = interactionSource,
            indication = null,
            onClick = onClick,
            onLongClick = onLongClick,
        )
}

@Composable
private fun SaltSurfaceButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    shape: Shape,
    colors: ButtonColors,
    border: BorderStroke?,
    contentPadding: PaddingValues,
    minWidth: Dp,
    minHeight: Dp,
    pressedScale: Float,
    pressedAlpha: Float,
    highlightAlpha: Float,
    highlightColor: Color,
    content: @Composable RowScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val press = rememberSaltPressBounce(
        interactionSource = interactionSource,
        enabled = enabled,
        pressedScale = pressedScale,
        pressedAlpha = pressedAlpha,
        highlightAlpha = highlightAlpha,
    )
    val containerColor = if (enabled) colors.containerColor else colors.disabledContainerColor
    val contentColor = if (enabled) colors.contentColor else colors.disabledContentColor
    Surface(
        onClick = onClick,
        modifier = modifier
            .semantics { role = Role.Button }
            .then(press.modifier),
        enabled = enabled,
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        border = border,
        interactionSource = interactionSource,
    ) {
        ProvideTextStyle(value = MaterialTheme.typography.labelLarge) {
            Row(
                modifier = Modifier
                    .defaultMinSize(minWidth = minWidth, minHeight = minHeight)
                    .drawBehind {
                        val a = press.highlightAlpha()
                        if (a > 0.001f) {
                            drawRect(highlightColor.copy(alpha = a))
                        }
                    }
                    .padding(contentPadding),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}

@Composable
fun SaltButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(12.dp),
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    SaltSurfaceButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        colors = colors,
        border = null,
        contentPadding = contentPadding,
        minWidth = ButtonDefaults.MinWidth,
        minHeight = ButtonDefaults.MinHeight,
        pressedScale = 0.89f,
        pressedAlpha = 0.88f,
        highlightAlpha = 0.16f,
        highlightColor = Color.White,
        content = content,
    )
}

@Composable
fun SaltTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(12.dp),
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val highlightColor = if (saltColors().isDark) Color.White else Color.Black
    SaltSurfaceButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        colors = colors,
        border = null,
        contentPadding = contentPadding,
        minWidth = ButtonDefaults.MinWidth,
        minHeight = ButtonDefaults.MinHeight,
        pressedScale = 0.88f,
        pressedAlpha = 0.84f,
        highlightAlpha = 0.11f,
        highlightColor = highlightColor,
        content = content,
    )
}

@Composable
fun SaltOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(12.dp),
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val highlightColor = if (saltColors().isDark) Color.White else Color.Black
    SaltSurfaceButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        colors = colors,
        border = border ?: ButtonDefaults.outlinedButtonBorder(enabled),
        contentPadding = contentPadding,
        minWidth = ButtonDefaults.MinWidth,
        minHeight = ButtonDefaults.MinHeight,
        pressedScale = 0.88f,
        pressedAlpha = 0.84f,
        highlightAlpha = 0.11f,
        highlightColor = highlightColor,
        content = content,
    )
}

@Composable
fun SaltTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
    shape: Shape = RoundedCornerShape(10.dp),
    colors: ButtonColors = ButtonDefaults.textButtonColors(),
    contentPadding: PaddingValues = if (compact) PaddingValues(horizontal = 8.dp, vertical = 4.dp) else ButtonDefaults.TextButtonContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val highlightColor = if (saltColors().isDark) Color.White else Color.Black
    val button: @Composable () -> Unit = {
        SaltSurfaceButton(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            shape = shape,
            colors = colors,
            border = null,
            contentPadding = contentPadding,
            minWidth = if (compact) 48.dp else ButtonDefaults.MinWidth,
            minHeight = if (compact) 32.dp else ButtonDefaults.MinHeight,
            pressedScale = 0.87f,
            pressedAlpha = 0.72f,
            highlightAlpha = 0.10f,
            highlightColor = highlightColor,
            content = content,
        )
    }
    if (compact) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified, content = button)
    } else {
        button()
    }
}

@Composable
fun SaltButtonRow(
    modifier: Modifier = Modifier,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (maxWidth < 300.dp || fontScale >= 1.25f) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                first(Modifier.weight(1f))
                second(Modifier.weight(1f))
            }
        }
    }
}

@Composable
fun SaltIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(),
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val highlightColor = if (saltColors().isDark) Color.White else Color.Black
    val press = rememberSaltPressBounce(
        interactionSource = interactionSource,
        enabled = enabled,
        pressedScale = 0.78f,
        pressedAlpha = 0.76f,
        highlightAlpha = 0.14f,
    )
    val containerColor = if (enabled) colors.containerColor else colors.disabledContainerColor
    val contentColor = if (enabled) colors.contentColor else colors.disabledContentColor
    Surface(
        onClick = onClick,
        modifier = modifier
            .semantics { role = Role.Button }
            .then(press.modifier),
        enabled = enabled,
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        interactionSource = interactionSource,
    ) {
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 40.dp, minHeight = 40.dp)
                .drawBehind {
                    val a = press.highlightAlpha()
                    if (a > 0.001f) {
                        drawRect(highlightColor.copy(alpha = a))
                    }
                },
            contentAlignment = Alignment.Center,
            content = { content() },
        )
    }
}

internal enum class HomeQuickFabStep(@param:DrawableRes val iconRes: Int, val description: String) {
    Paste(R.drawable.ic_paste, "粘贴链接"),
    Parse(R.drawable.ic_link, "解析链接"),
    Download(R.drawable.ic_download, "开始下载"),
}

@Composable
internal fun SaltQuickActionFab(
    step: HomeQuickFabStep,
    loading: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val displayedStep = step.takeUnless { loading }
    val (targetBackground, targetForeground) = when (displayedStep) {
        HomeQuickFabStep.Paste -> salt.card to colors.primary
        HomeQuickFabStep.Parse -> colors.primary to colors.onPrimary
        HomeQuickFabStep.Download -> salt.success to if (salt.isDark) salt.successBg else Color.White
        null -> colors.primaryContainer to colors.onPrimaryContainer
    }
    val background by animateColorAsState(targetBackground, tween(220), label = "quickFabBackground")
    val foreground by animateColorAsState(targetForeground, tween(220), label = "quickFabForeground")
    val highlight by animateColorAsState(
        targetValue = if (displayedStep == HomeQuickFabStep.Paste) colors.primary.copy(alpha = 0.38f)
            else Color.White.copy(alpha = 0.32f),
        animationSpec = tween(220),
        label = "quickFabHighlight",
    )

    val pulse = remember { Animatable(1f) }
    var previousStep by remember { mutableStateOf(displayedStep) }
    LaunchedEffect(displayedStep) {
        if (previousStep == displayedStep) return@LaunchedEffect
        previousStep = displayedStep
        pulse.animateTo(1.10f, spring(dampingRatio = 0.78f, stiffness = 900f))
        pulse.animateTo(1f, spring(dampingRatio = 0.58f, stiffness = 580f))
    }

    val interactionSource = remember { MutableInteractionSource() }
    val haptic = LocalHapticFeedback.current
    Surface(
        onClick = {
            if (step != HomeQuickFabStep.Paste) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        },
        modifier = modifier
            .size(56.dp)
            .semantics {
                role = Role.Button
                contentDescription = displayedStep?.description ?: "解析中"
            }
            .graphicsLayer {
                scaleX = pulse.value
                scaleY = pulse.value
            }
            .saltPressBounce(
                interactionSource = interactionSource,
                enabled = enabled && !loading,
                pressedScale = 0.86f,
                pressedAlpha = 1f,
            ),
        enabled = enabled && !loading,
        shape = CircleShape,
        color = background,
        contentColor = foreground,
        shadowElevation = 7.dp,
        border = BorderStroke(
            1.dp,
            Brush.verticalGradient(listOf(highlight, highlight.copy(alpha = highlight.alpha * 0.28f))),
        ),
        interactionSource = interactionSource,
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AnimatedContent(
                targetState = displayedStep,
                contentAlignment = Alignment.Center,
                transitionSpec = {
                    (scaleIn(tween(200, easing = FastOutSlowInEasing), initialScale = 0.76f) + fadeIn(tween(180))) togetherWith
                        (scaleOut(tween(150, easing = FastOutSlowInEasing), targetScale = 0.76f) + fadeOut(tween(140)))
                },
                label = "quickFabGlyph",
            ) { visibleStep ->
                val rotation by transition.animateFloat(
                    transitionSpec = { tween(200, easing = FastOutSlowInEasing) },
                    label = "quickFabGlyphRotation",
                ) { phase ->
                    when (phase) {
                        EnterExitState.PreEnter -> -24f
                        EnterExitState.Visible -> 0f
                        EnterExitState.PostExit -> 14f
                    }
                }
                Box(
                    modifier = Modifier.size(26.dp).graphicsLayer { rotationZ = rotation },
                    contentAlignment = Alignment.Center,
                ) {
                    if (visibleStep == null) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), color = foreground, strokeWidth = 2.dp)
                    } else {
                        Icon(painterResource(visibleStep.iconRes), contentDescription = null, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

internal val LocalFloatingBarHeight = compositionLocalOf { 0.dp }
private val FloatingActionGap = 10.dp
private val ScrollToTopSize = 48.dp
private val FloatingActionEnter = scaleIn(
    initialScale = 0.72f,
    animationSpec = spring(dampingRatio = 0.66f, stiffness = 460f),
) + slideInVertically { it / 2 } + fadeIn(tween(180))
private val FloatingActionExit = scaleOut(
    targetScale = 0.72f,
    animationSpec = tween(150, easing = FastOutSlowInEasing),
) + slideOutVertically { it / 2 } + fadeOut(tween(140))

@Composable
internal fun saltPagePadding(hasFloatingBar: Boolean = true, showScrollToTop: Boolean = false): PaddingValues {
    val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bar = if (hasFloatingBar) LocalFloatingBarHeight.current else 0.dp
    return pageListPadding(navigationBottom, bar, showScrollToTop)
}

internal fun pageListPadding(navigationBottom: Dp, barHeight: Dp, showScrollToTop: Boolean = false): PaddingValues {
    val action = if (showScrollToTop) ScrollToTopSize + FloatingActionGap else 0.dp
    return PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = navigationBottom + barHeight + action + 12.dp)
}

@Composable
internal fun SaltBottomFloatingAction(
    visible: Boolean,
    position: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val horizontalBias by animateFloatAsState(
        targetValue = when (position) {
            "Left" -> -1f
            "Center" -> 0f
            else -> 1f
        },
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "saltFloatingActionPosition",
    )
    Box(
        modifier = modifier.fillMaxSize().navigationBarsPadding()
            .padding(start = 18.dp, end = 18.dp, bottom = LocalFloatingBarHeight.current + FloatingActionGap),
        contentAlignment = BiasAlignment(horizontalBias = horizontalBias, verticalBias = 1f),
    ) {
        AnimatedVisibility(visible = visible, enter = FloatingActionEnter, exit = FloatingActionExit) {
            content()
        }
    }
}

@Composable
private fun SaltSecondaryFab(
    visible: Boolean,
    size: Dp,
    label: String,
    iconColor: Color,
    onClick: () -> Unit,
    enabled: Boolean = true,
    icon: @Composable () -> Unit,
) {
    val salt = saltColors()
    val interactionSource = remember { MutableInteractionSource() }
    val haptic = LocalHapticFeedback.current
    val semanticsModifier = if (visible) Modifier.semantics {
        role = Role.Button
        contentDescription = label
    } else Modifier.clearAndSetSemantics { }
    Surface(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        },
        modifier = Modifier.size(size).then(semanticsModifier).saltPressBounce(
            interactionSource = interactionSource,
            enabled = visible && enabled,
            pressedScale = 0.86f,
        ),
        enabled = visible && enabled,
        shape = CircleShape,
        color = salt.card,
        contentColor = iconColor,
        border = BorderStroke(1.dp, salt.subtleBorder),
        shadowElevation = 6.dp,
        interactionSource = interactionSource,
    ) {
        Box(contentAlignment = Alignment.Center) { icon() }
    }
}

@Composable
internal fun SaltQuickCloseFab(visible: Boolean, enabled: Boolean, onClick: () -> Unit) {
    AnimatedVisibility(visible = visible, enter = FloatingActionEnter, exit = FloatingActionExit) {
        SaltSecondaryFab(
            visible = visible,
            size = 44.dp,
            label = "关闭解析结果",
            iconColor = saltColors().error,
            onClick = onClick,
            enabled = enabled,
        ) {
            Icon(painterResource(R.drawable.ic_clear), contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
fun SaltScrollToTopButton(
    visible: Boolean,
    position: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SaltBottomFloatingAction(visible = visible, position = position, modifier = modifier) {
        SaltSecondaryFab(
            visible = visible,
            size = ScrollToTopSize,
            label = "回到顶部",
            iconColor = MaterialTheme.colorScheme.primary,
            onClick = onClick,
        ) {
            Icon(
                painterResource(R.drawable.ic_arrow_back),
                contentDescription = null,
                modifier = Modifier.size(22.dp).rotate(90f),
            )
        }
    }
}

@Composable
fun SaltPageTitleHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        // Give every title the same content height as the queue's 40 dp menu button.
        modifier = modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp).heightIn(min = 40.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.weight(1f).semantics { heading() },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing?.invoke(this)
    }
}

@Composable
fun SaltSectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge.copy(
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 6.dp, top = 6.dp, bottom = 6.dp),
    )
}

@Composable
fun SaltCard(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val salt = saltColors()
    val borderColor by animateColorAsState(
        targetValue = if (highlighted) MaterialTheme.colorScheme.primary else salt.subtleBorder,
        animationSpec = tween(180),
        label = "cardBorder",
    )
    val baseModifier = modifier
        .fillMaxWidth()
        .let { if (onClick != null) it.pressScale(onClick = onClick) else it }

    Surface(
        modifier = baseModifier,
        shape = RoundedCornerShape(16.dp),
        color = salt.card,
        border = BorderStroke(if (highlighted) 1.5.dp else 1.dp, borderColor),
        tonalElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
fun SaltSettingsSubpanel(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    outerPadding: PaddingValues = PaddingValues(start = 16.dp, end = 16.dp, bottom = 14.dp),
    innerPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = expanded,
        modifier = modifier,
        enter = expandVertically(spring(dampingRatio = 0.88f, stiffness = 420f)) +
            fadeIn(tween(180, easing = FastOutSlowInEasing)),
        exit = shrinkVertically(spring(dampingRatio = 0.92f, stiffness = 460f)) +
            fadeOut(tween(140, easing = FastOutSlowInEasing)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .padding(outerPadding)
                .clip(RoundedCornerShape(12.dp))
                .background(saltColors().subCard)
                .padding(innerPadding),
            content = content,
        )
    }
}

@Composable
fun SaltInsetDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(horizontal = 16.dp),
        thickness = 0.5.dp,
        color = saltColors().subtleBorder,
    )
}

@Composable
fun SaltLeadingIconBox(
    @DrawableRes iconRes: Int,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    containerColor: Color = saltColors().subCard,
) {
    Box(
        modifier = modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = tint,
        )
    }
}

@Composable
fun SaltItemRow(
    @DrawableRes iconRes: Int,
    title: String,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val rowModifier = Modifier
        .fillMaxWidth()
        .let { if (onClick != null) it.clickable(onClick = onClick) else it }
        .padding(horizontal = 16.dp, vertical = 14.dp)

    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SaltLeadingIconBox(iconRes = iconRes)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            trailing()
        } else if (onClick != null) {
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun SaltSwitch(checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val progress = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = 560f),
        label = "saltSwitchProgress",
    )
    val strokeWidth = with(LocalDensity.current) { 1.dp.toPx() }
    val trackStroke = remember(strokeWidth) { Stroke(width = strokeWidth) }
    val opacity = if (enabled) 1f else 0.38f
    val shadow = Color.Black.copy(alpha = opacity * if (salt.isDark) 0.19f else 0.14f)
    val softShadow = shadow.copy(alpha = shadow.alpha * 0.45f)

    Box(
        modifier = modifier.size(width = 50.dp, height = 28.dp).drawBehind {
            val trackRadius = size.minDimension / 2f
            if (trackRadius <= 0f) return@drawBehind

            val position = progress.value
            val clamped = position.coerceIn(0f, 1f)
            val trackColor = lerp(salt.subCard, colors.primary, clamped)
            val borderColor = lerp(salt.subtleBorder, Color.Transparent, clamped)
            val thumbColor = lerp(colors.onSurfaceVariant, colors.onPrimary, clamped)
            drawRoundRect(
                color = trackColor.copy(alpha = trackColor.alpha * opacity),
                cornerRadius = CornerRadius(trackRadius),
            )
            val halfStroke = strokeWidth / 2f
            if (borderColor.alpha > 0f && trackRadius > halfStroke) {
                drawRoundRect(
                    color = borderColor.copy(alpha = borderColor.alpha * opacity),
                    topLeft = Offset(halfStroke, halfStroke),
                    size = Size(size.width - strokeWidth, size.height - strokeWidth),
                    cornerRadius = CornerRadius(trackRadius - halfStroke),
                    style = trackStroke,
                )
            }

            val thumbRadius = minOf(10.dp.toPx(), trackRadius * 0.75f)
            val stretch = if (clamped > 0f && clamped < 1f) kotlin.math.sin(Math.PI.toFloat() * clamped) else 0f
            val thumbWidth = 2f * thumbRadius + minOf(3.dp.toPx(), thumbRadius * 0.3f) * stretch
            val fraction = if (layoutDirection == LayoutDirection.Ltr) position else 1f - position
            val halfWidth = thumbWidth / 2f
            val edge = halfWidth + trackRadius * 0.1f
            val centerX = (trackRadius + (size.width - 2f * trackRadius) * fraction).coerceIn(edge, size.width - edge)
            val thumbTopLeft = Offset(centerX - halfWidth, center.y - thumbRadius)
            val thumbSize = Size(thumbWidth, thumbRadius * 2f)
            val shadowOffset = trackRadius * 0.07f
            // Two translucent shapes soften the shadow without a blur layer.
            drawRoundRect(
                color = softShadow,
                topLeft = thumbTopLeft + Offset(-shadowOffset, shadowOffset / 2f),
                size = Size(thumbWidth + 2f * shadowOffset, thumbSize.height + shadowOffset),
                cornerRadius = CornerRadius(thumbRadius + shadowOffset / 2f),
            )
            drawRoundRect(
                color = shadow,
                topLeft = thumbTopLeft + Offset(0f, shadowOffset),
                size = thumbSize,
                cornerRadius = CornerRadius(thumbRadius),
            )
            drawRoundRect(
                color = thumbColor.copy(alpha = thumbColor.alpha * opacity),
                topLeft = thumbTopLeft,
                size = thumbSize,
                cornerRadius = CornerRadius(thumbRadius),
            )
        },
    )
}

@Composable
fun SaltSwitchRow(
    @DrawableRes iconRes: Int,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch) { value ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCheckedChange(value)
            }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SaltLeadingIconBox(iconRes = iconRes)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        SaltSwitch(checked = checked)
    }
}

@Composable
fun SaltStatusBadge(text: String, tone: BadgeTone = BadgeTone.Neutral) {
    val salt = saltColors()
    val (targetBg, targetFg) = when (tone) {
        BadgeTone.Accent -> salt.accentSoftBg to salt.accentSoftFg
        BadgeTone.Success -> salt.successBg to salt.success
        BadgeTone.Warning -> salt.warningBg to salt.warning
        BadgeTone.Error -> salt.errorBg to salt.error
        BadgeTone.Info -> salt.infoBg to salt.info
        BadgeTone.Neutral -> salt.subCard to MaterialTheme.colorScheme.onSurfaceVariant
    }
    val bg by animateColorAsState(targetValue = targetBg, animationSpec = tween(180), label = "badgeBg")
    val fg by animateColorAsState(targetValue = targetFg, animationSpec = tween(180), label = "badgeFg")
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
fun SaltPlatformChip(
    name: String,
    active: Boolean,
    badge: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    val chipModifier = if (onClick != null) {
        val interactionSource = remember { MutableInteractionSource() }
        Modifier.saltPressBounce(interactionSource = interactionSource, pressedScale = 0.94f, pressedAlpha = 0.86f)
            .clip(shape)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
    } else {
        Modifier.clip(shape)
    }
    val bg by animateColorAsState(
        targetValue = if (active) salt.accentSoftBg else salt.subCard,
        animationSpec = tween(160),
        label = "chipBg",
    )
    val border by animateColorAsState(
        targetValue = if (active) colors.primary.copy(alpha = 0.35f) else salt.subtleBorder,
        animationSpec = tween(160),
        label = "chipBorder",
    )
    val fg by animateColorAsState(
        targetValue = if (active) salt.accentSoftFg else colors.onSurfaceVariant,
        animationSpec = tween(160),
        label = "chipFg",
    )
    Row(
        modifier = chipModifier
            .background(bg)
            .border(1.dp, border, shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (active) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(colors.primary),
            )
        }
        Text(
            text = name,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg,
        )
        if (!badge.isNullOrBlank()) {
            Text(
                text = badge,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = colors.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }
    }
}

@Composable
fun SaltTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    label: String? = null,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    showClear: Boolean = false,
    singleLine: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val salt = saltColors()
    val borderColor by animateColorAsState(
        targetValue = if (focused) radixFocusColor() else salt.subtleBorder,
        animationSpec = tween(150),
        label = "fieldBorder",
    )

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(salt.subCard)
                .border(if (focused) 1.5.dp else 1.dp, borderColor, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = if (minLines > 1) Alignment.Top else Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    singleLine = singleLine,
                    minLines = minLines,
                    maxLines = maxLines,
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (singleLine) Modifier.semantics { contentDescription = placeholder } else Modifier)
                        .onFocusChanged { focused = it.isFocused },
                )
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = showClear && value.isNotEmpty(),
                enter = scaleIn(spring(dampingRatio = 0.65f, stiffness = 520f)) + fadeIn(tween(120)),
                exit = scaleOut(tween(100)) + fadeOut(tween(100)),
            ) {
                val clearInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .saltPressBounce(interactionSource = clearInteraction, pressedScale = 0.85f, pressedAlpha = 0.75f)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(colors.outlineVariant.copy(alpha = 0.5f))
                        .clickable(interactionSource = clearInteraction, indication = null) { onValueChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_clear),
                        contentDescription = "清空",
                        modifier = Modifier.size(14.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
fun SaltSegmentedControl(
    options: List<Pair<String, String>>,
    selectedValue: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (options.isEmpty()) return
    val count = options.size
    val selectedIndex = options.indexOfFirst { it.first == selectedValue }.coerceAtLeast(0)
    val haptic = LocalHapticFeedback.current
    val viewConfig = LocalViewConfiguration.current
    val colors = MaterialTheme.colorScheme

    var targetPos by remember { mutableFloatStateOf(selectedIndex.toFloat()) }
    var pillPos by remember { mutableFloatStateOf(selectedIndex.toFloat()) }
    var pillVel by remember { mutableFloatStateOf(0f) }
    var isPressed by remember { mutableStateOf(false) }
    var isDragging by remember { mutableStateOf(false) }

    LaunchedEffect(selectedIndex) {
        if (!isPressed && !isDragging) {
            targetPos = selectedIndex.toFloat()
        }
    }

    // Permanent VSync 2nd-order Spring-Damper physics loop: fast launch, smooth ease-out & gentle Q-bounce settle
    LaunchedEffect(Unit) {
        while (true) {
            snapshotFlow {
                isPressed ||
                    isDragging ||
                    abs(targetPos - pillPos) >= 0.0005f ||
                    abs(pillVel) >= 0.002f
            }.first { it }

            var lastNanos = 0L
            while (true) {
                val done = withFrameNanos { frameNanos ->
                    if (lastNanos == 0L) {
                        lastNanos = frameNanos
                        return@withFrameNanos false
                    }
                    val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
                    lastNanos = frameNanos

                    val omega = if (isDragging) 28f else 19.5f
                    val zeta = if (isDragging) 0.86f else 0.65f
                    val stiffness = omega * omega
                    val damping = 2f * zeta * omega

                    val subDt = dt * 0.5f
                    var p = pillPos
                    var v = pillVel
                    repeat(2) {
                        val accel = stiffness * (targetPos - p) - damping * v
                        v += accel * subDt
                        p += v * subDt
                    }
                    pillPos = p
                    pillVel = v

                    !isPressed &&
                        !isDragging &&
                        abs(targetPos - p) < 0.0005f &&
                        abs(v) < 0.002f
                }
                if (done) {
                    pillPos = targetPos
                    pillVel = 0f
                    break
                }
            }
        }
    }

    val pressProgress by animateFloatAsState(
        targetValue = if (isPressed || isDragging) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
        label = "segPress",
    )

    val density = LocalDensity.current
    val pillShape = RoundedCornerShape(9.dp)
    var trackWidthPx by remember { mutableIntStateOf(0) }
    val slotWidthPx = if (trackWidthPx > 0) (trackWidthPx.toFloat() / count).coerceAtLeast(1f) else 0f
    val slotWidth = with(density) { slotWidthPx.toDp() }
    val latestOptions by rememberUpdatedState(options)
    val latestSelectedIndex by rememberUpdatedState(selectedIndex)
    val latestSlotWidthPx by rememberUpdatedState(slotWidthPx)
    val latestOnSelect by rememberUpdatedState(onSelect)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(saltColors().subCard)
            .padding(4.dp)
            .onSizeChanged { trackWidthPx = it.width },
    ) {
        if (trackWidthPx > 0) {
            Box(
                modifier = Modifier
                    .width(slotWidth)
                    .height(36.dp)
                    .graphicsLayer {
                        val velStretch = (abs(pillVel) * 0.012f).coerceIn(0f, 0.055f)
                        val pressShrink = 1f - 0.03f * pressProgress.coerceIn(0f, 1f)
                        translationX = pillPos * slotWidthPx
                        scaleX = pressShrink * (1f + velStretch)
                        scaleY = pressShrink / sqrt((1f + velStretch * 0.6f).coerceAtLeast(0.9f))
                    }
                    .shadow(elevation = 1.dp, shape = pillShape, clip = false)
                    .clip(pillShape)
                    .background(saltColors().card),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .pointerInput(count) {
                    val maxIdx = (count - 1).toFloat()
                    val touchSlop = viewConfig.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        isPressed = true
                        var dragging = false
                        var canceled = false
                        val initialSlotPx = latestSlotWidthPx.coerceAtLeast(1f)
                        val tappedSlot = (down.position.x / initialSlotPx).toInt().coerceIn(0, count - 1)
                        var lastHapticSlot = tappedSlot

                        while (true) {
                            val event = awaitPointerEvent()
                            val activeChange = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                            if (activeChange == null) {
                                canceled = true
                                break
                            }
                            if (!dragging && activeChange.isConsumed) {
                                canceled = true
                                break
                            }
                            if (!activeChange.pressed) {
                                break
                            }
                            val dx = activeChange.position.x - down.position.x
                            val dy = activeChange.position.y - down.position.y
                            if (!dragging && abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                                canceled = true
                                break
                            }
                            if (!dragging && abs(dx) > touchSlop && abs(dx) >= abs(dy)) {
                                dragging = true
                                isDragging = true
                            }
                            if (dragging) {
                                activeChange.consume()
                                val slotPx = latestSlotWidthPx.coerceAtLeast(1f)
                                val rawPos = activeChange.position.x / slotPx - 0.5f
                                targetPos = when {
                                    rawPos < 0f -> rawPos * 0.25f
                                    rawPos > maxIdx -> maxIdx + (rawPos - maxIdx) * 0.25f
                                    else -> rawPos
                                }.coerceIn(-0.18f, maxIdx + 0.18f)
                                val nearest = rawPos.roundToInt().coerceIn(0, count - 1)
                                if (nearest != lastHapticSlot) {
                                    lastHapticSlot = nearest
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                        }

                        if (canceled) {
                            targetPos = latestSelectedIndex.toFloat()
                        } else {
                            val finalIdx = if (dragging) targetPos.roundToInt().coerceIn(0, count - 1) else tappedSlot
                            targetPos = finalIdx.toFloat()
                            if (finalIdx != latestSelectedIndex) {
                                if (!dragging) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                latestOnSelect(latestOptions[finalIdx].first)
                            }
                        }
                        isPressed = false
                        isDragging = false
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val highlightedIndex by remember(count) {
                derivedStateOf { pillPos.roundToInt().coerceIn(0, count - 1) }
            }
            options.forEachIndexed { index, (value, label) ->
                val isSelected = value == selectedValue
                val isHighlighted = highlightedIndex == index
                val labelColor by animateColorAsState(
                    targetValue = if (isHighlighted) colors.primary else colors.onSurfaceVariant,
                    animationSpec = tween(140),
                    label = "segColor_$index",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .semantics {
                            role = Role.Tab
                            selected = isSelected
                            onClick {
                                if (index != latestSelectedIndex) latestOnSelect(value)
                                true
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = labelColor,
                        maxLines = 1,
                        modifier = Modifier.graphicsLayer {
                            val proximity = (1f - abs(pillPos - index)).coerceIn(0f, 1f)
                            val s = 1f + 0.03f * proximity
                            scaleX = s
                            scaleY = s
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun SaltCheckbox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val bg by animateColorAsState(
        targetValue = if (checked) colors.primary else Color.Transparent,
        animationSpec = tween(140),
        label = "checkBg",
    )
    val border by animateColorAsState(
        targetValue = if (!enabled) colors.outline.copy(alpha = 0.4f) else if (checked) colors.primary else colors.outline,
        animationSpec = tween(140),
        label = "checkBorder",
    )
    Box(
        modifier = Modifier
            .size(36.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                interactionSource = interactionSource,
                indication = null,
                onValueChange = onCheckedChange,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .saltPressBounce(interactionSource = interactionSource, enabled = enabled, pressedScale = 0.86f, pressedAlpha = 0.86f)
                .size(20.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(bg)
                .border(1.5.dp, border, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedVisibility(
                visible = checked,
                enter = scaleIn(spring(dampingRatio = 0.65f, stiffness = 560f)) + fadeIn(tween(120)),
                exit = scaleOut(tween(110)) + fadeOut(tween(100)),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = colors.onPrimary,
                )
            }
        }
    }
}

@Composable
fun SaltAlertBanner(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
    countdownProgress: (() -> Float)? = null,
    elevated: Boolean = false,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val salt = saltColors()
    val bg = if (isError) salt.errorBg else salt.infoBg
    val fg = if (isError) salt.error else salt.info

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = bg,
        shadowElevation = if (elevated) 8.dp else 0.dp,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.25f)),
    ) {
        Box(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            if (countdownProgress != null) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            scaleX = countdownProgress().coerceIn(0f, 1f)
                            transformOrigin = TransformOrigin(0f, 0.5f)
                        }
                        .background(fg.copy(alpha = 0.14f)),
                )
            }
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_info),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = fg,
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    val closeInteraction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .saltPressBounce(interactionSource = closeInteraction, pressedScale = 0.85f, pressedAlpha = 0.75f)
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(interactionSource = closeInteraction, indication = null, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_clear),
                            contentDescription = "关闭提示",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (actions != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), content = actions)
                }
            }
        }
    }
}

@Composable
fun SaltAnimatedAlertBanner(
    visible: Boolean,
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    autoDismissMs: Long? = null,
    floating: Boolean = false,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    var displayMessage by remember { mutableStateOf("") }
    var displayError by remember { mutableStateOf(false) }
    if (visible && message.isNotBlank()) {
        displayMessage = message
        displayError = isError
    }
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val shouldAutoDismiss = visible && message.isNotBlank() && autoDismissMs != null && autoDismissMs > 0L && actions == null && !isError
    val countdown = remember { Animatable(1f) }
    LaunchedEffect(visible, message, autoDismissMs, isError, actions != null) {
        if (visible && message.isNotBlank() && autoDismissMs != null && autoDismissMs > 0L && actions == null && !isError) {
            countdown.snapTo(1f)
            val result = countdown.animateTo(0f, animationSpec = tween(autoDismissMs.toInt(), easing = LinearEasing))
            if (result.endReason == AnimationEndReason.Finished) {
                latestOnDismiss()
            }
        } else {
            countdown.snapTo(1f)
        }
    }
    val enterAnim = if (floating) {
        slideInVertically(spring(dampingRatio = 0.84f, stiffness = 440f)) { -it - 24 } + fadeIn(tween(160))
    } else {
        expandVertically(spring(dampingRatio = 0.88f, stiffness = 420f)) +
            slideInVertically(tween(200)) { -it / 3 } + fadeIn(tween(180))
    }
    val exitAnim = if (floating) {
        slideOutVertically(tween(180, easing = FastOutSlowInEasing)) { -it - 24 } + fadeOut(tween(140))
    } else {
        shrinkVertically(spring(dampingRatio = 0.92f, stiffness = 460f)) +
            slideOutVertically(tween(180)) { -it / 3 } + fadeOut(tween(140))
    }
    AnimatedVisibility(
        visible = visible && message.isNotBlank(),
        modifier = modifier,
        enter = enterAnim,
        exit = exitAnim,
    ) {
        Box(modifier = Modifier.padding(contentPadding)) {
            SaltAlertBanner(
                message = displayMessage,
                isError = displayError,
                onDismiss = onDismiss,
                countdownProgress = if (shouldAutoDismiss) ({ countdown.value }) else null,
                elevated = floating,
                actions = actions,
            )
        }
    }
}

@Composable
fun SaltEmptyState(
    @DrawableRes iconRes: Int,
    title: String,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val salt = saltColors()
    SaltCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(salt.accentSoftBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(26.dp),
                    tint = salt.accentSoftFg,
                )
            }
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Spacer(Modifier.height(4.dp))
                SaltTonalButton(
                    onClick = onAction,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}

private data class NavEntry(val label: String, @param:DrawableRes val icon: Int)

private const val DockBlurDownscale = 0.25f

@Composable
private fun SaltFrostedDockBackdrop(
    shape: Shape,
    cornerRadius: Dp,
    elevation: Dp,
    baseBorderBrush: Brush,
    pressedBorderBrush: Brush?,
    isDark: Boolean,
    backdropLayer: GraphicsLayer?,
    backdropCoords: LayoutCoordinates?,
    modifier: Modifier = Modifier,
    pressProgress: () -> Float = { 0f },
    observeBackdrop: () -> Unit = {},
) {
    val activeBackdrop = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) backdropLayer else null
    val realBlurActive = activeBackdrop != null
    val tintBrush = remember(isDark, realBlurActive) {
        when {
            realBlurActive && isDark -> Brush.verticalGradient(
                listOf(Color(0xFF2B2B34).copy(alpha = 0.56f), Color(0xFF17171D).copy(alpha = 0.46f)),
            )
            realBlurActive -> Brush.verticalGradient(
                listOf(Color.White.copy(alpha = 0.64f), Color(0xFFF3F3F7).copy(alpha = 0.48f)),
            )
            isDark -> Brush.verticalGradient(
                0f to Color(0xFF34343F).copy(alpha = 0.96f),
                0.42f to Color(0xFF26262E).copy(alpha = 0.94f),
                1f to Color(0xFF19191F).copy(alpha = 0.94f),
            )
            else -> Brush.verticalGradient(
                0f to Color.White.copy(alpha = 0.98f),
                0.42f to Color(0xFFF9F9FD).copy(alpha = 0.96f),
                1f to Color(0xFFEEEEF5).copy(alpha = 0.94f),
            )
        }
    }
    val density = LocalDensity.current
    var dockCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val cornerRadiusPx = with(density) { cornerRadius.toPx() }
    val borderStrokePx = with(density) { 1.dp.toPx() }

    Box(
        modifier = modifier
            .onGloballyPositioned { dockCoords = it }
            .shadow(
                elevation = elevation,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = if (isDark) 0.45f else 0.14f),
                spotColor = Color.Black.copy(alpha = if (isDark) 0.55f else 0.18f),
            )
            .clip(shape),
    ) {
        if (activeBackdrop != null) {
            val canvasBackground = MaterialTheme.colorScheme.background
            val scaledBlurRadiusPx = with(density) { 22.dp.toPx() } * DockBlurDownscale
            val blurEffect = remember(scaledBlurRadiusPx) {
                BlurEffect(scaledBlurRadiusPx, scaledBlurRadiusPx, TileMode.Clamp)
            }
            val sliceLayer = rememberGraphicsLayer()
            val blurLayer = rememberGraphicsLayer()
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawBehind {
                        observeBackdrop()
                        val dockW = size.width
                        val dockH = size.height
                        if (dockW <= 0f || dockH <= 0f) return@drawBehind
                        val b = backdropCoords
                        val d = dockCoords
                        if (b == null || !b.isAttached || d == null || !d.isAttached ||
                            activeBackdrop.size.width <= 0 || activeBackdrop.size.height <= 0
                        ) {
                            drawRect(canvasBackground)
                            return@drawBehind
                        }
                        val offset = try {
                            b.localPositionOf(d, Offset.Zero)
                        } catch (_: IllegalArgumentException) {
                            drawRect(canvasBackground)
                            return@drawBehind
                        }
                        val downscale = DockBlurDownscale
                        val invScale = 1f / downscale
                        val padScaled = ceil(scaledBlurRadiusPx).toInt().coerceAtLeast(1)
                        val scaledW = ceil(dockW * downscale).toInt().coerceAtLeast(1)
                        val scaledH = ceil(dockH * downscale).toInt().coerceAtLeast(1)
                        val paddedSize = IntSize(scaledW + padScaled * 2, scaledH + padScaled * 2)
                        val padUnscaled = padScaled * invScale
                        // Stage 1: flatten & downsample into a compact 0.25x offscreen texture (~16x fewer pixels)
                        sliceLayer.compositingStrategy = LayerCompositingStrategy.Offscreen
                        sliceLayer.clip = true
                        sliceLayer.record(size = paddedSize) {
                            drawRect(canvasBackground)
                            scale(scaleX = downscale, scaleY = downscale, pivot = Offset.Zero) {
                                translate(left = -(offset.x - padUnscaled), top = -(offset.y - padUnscaled)) {
                                    drawLayer(activeBackdrop)
                                }
                            }
                        }
                        // Stage 2: hardware BlurEffect at 0.25x radius (~64x less GPU ALU & bandwidth)
                        blurLayer.compositingStrategy = LayerCompositingStrategy.Auto
                        blurLayer.clip = true
                        blurLayer.renderEffect = blurEffect
                        blurLayer.record(size = paddedSize) {
                            drawLayer(sliceLayer)
                        }
                        translate(left = -padUnscaled, top = -padUnscaled) {
                            scale(scaleX = invScale, scaleY = invScale, pivot = Offset.Zero) {
                                drawLayer(blurLayer)
                            }
                        }
                    },
            )
        }
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawBehind {
                    drawRect(tintBrush)
                    val halfStroke = borderStrokePx * 0.5f
                    val insetSize = Size(
                        (size.width - borderStrokePx).coerceAtLeast(0f),
                        (size.height - borderStrokePx).coerceAtLeast(0f),
                    )
                    val cr = CornerRadius((cornerRadiusPx - halfStroke).coerceAtLeast(0f))
                    val stroke = Stroke(width = borderStrokePx)
                    drawRoundRect(
                        brush = baseBorderBrush,
                        topLeft = Offset(halfStroke, halfStroke),
                        size = insetSize,
                        cornerRadius = cr,
                        style = stroke,
                    )
                    if (pressedBorderBrush != null) {
                        val p = pressProgress().coerceIn(0f, 1f)
                        if (p > 0.001f) {
                            drawRoundRect(
                                brush = pressedBorderBrush,
                                topLeft = Offset(halfStroke, halfStroke),
                                size = insetSize,
                                cornerRadius = cr,
                                alpha = p,
                                style = stroke,
                            )
                        }
                    }
                },
        )
    }
}

@Composable
fun SaltFloatingNavBar(
    currentPage: Int,
    activeDownloadCount: Int,
    onSelect: (Int) -> Unit,
    onReselect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    followSpeed: Float = 22.5f,
    bounciness: Float = 0.20f,
    liquidDeform: Float = 1.15f,
    dockPressScale: Float = 1.04f,
    backdropLayer: GraphicsLayer? = null,
    backdropCoords: LayoutCoordinates? = null,
    observeBackdrop: () -> Unit = {},
) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val isDark = salt.isDark
    val haptic = LocalHapticFeedback.current
    val entries = remember {
        listOf(
            NavEntry("解析", R.drawable.ic_link),
            NavEntry("下载", R.drawable.ic_download),
            NavEntry("已完成", R.drawable.ic_complete),
            NavEntry("设置", R.drawable.ic_settings),
        )
    }

    val tabCount = entries.size
    var targetPos by remember { mutableFloatStateOf(currentPage.toFloat()) }
    var lensPos by remember { mutableFloatStateOf(currentPage.toFloat()) }
    var lensVel by remember { mutableFloatStateOf(0f) }
    var jellyDeform by remember { mutableFloatStateOf(0f) }
    var jellyVel by remember { mutableFloatStateOf(0f) }
    var isPressed by remember { mutableStateOf(false) }
    var isDragging by remember { mutableStateOf(false) }

    val latestFollowSpeed by rememberUpdatedState(followSpeed.coerceIn(14f, 34f))
    val latestBounciness by rememberUpdatedState(bounciness.coerceIn(0f, 1f))
    val latestLiquidDeform by rememberUpdatedState(liquidDeform.coerceIn(0.3f, 2.0f))

    val liftProgressState = animateFloatAsState(
        targetValue = if (isPressed || isDragging) 1f else 0f,
        animationSpec = spring(
            dampingRatio = (0.72f - 0.24f * bounciness).coerceIn(0.46f, 0.72f),
            stiffness = 460f,
        ),
        label = "lensLift",
    )
    val dockPressProgressState = animateFloatAsState(
        targetValue = if (isPressed || isDragging) 1f else 0f,
        animationSpec = spring(
            dampingRatio = (0.76f - 0.30f * bounciness).coerceIn(0.46f, 0.76f),
            stiffness = 420f,
        ),
        label = "dockPress",
    )

    LaunchedEffect(currentPage) {
        if (!isPressed && !isDragging) {
            targetPos = currentPage.toFloat()
        }
    }

    // Permanent VSync 2nd-order Spring-Damper physics loop: parks via snapshotFlow at 0% CPU when settled, never deadlocks
    LaunchedEffect(Unit) {
        while (true) {
            snapshotFlow {
                isPressed ||
                    isDragging ||
                    abs(targetPos - lensPos) >= 0.0005f ||
                    abs(lensVel) >= 0.002f ||
                    abs(jellyDeform) >= 0.001f ||
                    abs(jellyVel) >= 0.003f
            }.first { it }

            var lastNanos = 0L
            while (true) {
                val done = withFrameNanos { frameNanos ->
                    if (lastNanos == 0L) {
                        lastNanos = frameNanos
                        return@withFrameNanos false
                    }
                    val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
                    lastNanos = frameNanos

                    val activeTouch = isPressed || isDragging
                    val b = latestBounciness
                    val omega = if (activeTouch) latestFollowSpeed else (latestFollowSpeed * 1.08f).coerceAtLeast(22f)
                    val zeta = if (activeTouch) {
                        (0.88f - 0.24f * b).coerceIn(0.58f, 0.88f)
                    } else {
                        (0.88f - 0.48f * b).coerceIn(0.38f, 0.88f)
                    }
                    val stiffness = omega * omega
                    val damping = 2f * zeta * omega

                    val omegaJ = 26f
                    val zetaJ = (0.56f - 0.26f * b).coerceIn(0.28f, 0.56f)
                    val stiffnessJ = omegaJ * omegaJ
                    val dampingJ = 2f * zetaJ * omegaJ
                    val deformScale = latestLiquidDeform

                    val subDt = dt * 0.5f
                    var p = lensPos
                    var v = lensVel
                    var j = jellyDeform
                    var jv = jellyVel
                    repeat(2) {
                        val accel = stiffness * (targetPos - p) - damping * v
                        v += accel * subDt
                        p += v * subDt

                        val velStretch = (abs(v) * 0.032f * deformScale).coerceIn(0f, 0.36f)
                        val brakeSquash = if (v * accel < 0f) {
                            (-abs(accel) * 0.00055f * deformScale).coerceIn(-0.15f, 0f)
                        } else {
                            0f
                        }
                        val jellyTarget = (velStretch + brakeSquash).coerceIn(-0.16f, 0.38f)
                        val jAccel = stiffnessJ * (jellyTarget - j) - dampingJ * jv
                        jv += jAccel * subDt
                        j = (j + jv * subDt).coerceIn(-0.22f, 0.42f)
                    }
                    lensPos = p
                    lensVel = v
                    jellyDeform = j
                    jellyVel = jv

                    !activeTouch &&
                        abs(targetPos - p) < 0.0005f &&
                        abs(v) < 0.002f &&
                        abs(j) < 0.001f &&
                        abs(jv) < 0.003f
                }
                if (done) {
                    lensPos = targetPos
                    lensVel = 0f
                    jellyDeform = 0f
                    jellyVel = 0f
                    break
                }
            }
        }
    }

    val dockShape = remember { RoundedCornerShape(30.dp) }
    val dockBaseBorderBrush = remember(isDark, salt.subtleBorder) {
        if (isDark) {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.08f)))
        } else {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.96f), salt.subtleBorder.copy(alpha = 0.55f)))
        }
    }
    val dockPressedBorderBrush = remember(isDark, salt.subtleBorder) {
        if (isDark) {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.14f), Color.White.copy(alpha = 0.06f)))
        } else {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.04f), salt.subtleBorder.copy(alpha = 0.18f)))
        }
    }

    Box(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        // Whole-dock press-swell magnification & subtle edge rubber-band push around exact center of the dock
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    val maxPos = (tabCount - 1).toFloat()
                    val overscroll = when {
                        lensPos < 0f -> lensPos
                        lensPos > maxPos -> lensPos - maxPos
                        else -> 0f
                    }
                    val dockPressProgress = dockPressProgressState.value
                    val deltaScale = (dockPressScale - 1f).coerceIn(0f, 0.08f)
                    scaleX = 1f + deltaScale * dockPressProgress + abs(overscroll) * 0.06f
                    scaleY = 1f + deltaScale * 1.45f * dockPressProgress
                    translationX = (overscroll * 24.dp.toPx()).coerceIn(-5.dp.toPx(), 5.dp.toPx())
                },
        ) {
            SaltFrostedDockBackdrop(
                shape = dockShape,
                cornerRadius = 30.dp,
                elevation = 16.dp,
                baseBorderBrush = dockBaseBorderBrush,
                pressedBorderBrush = dockPressedBorderBrush,
                pressProgress = { dockPressProgressState.value },
                isDark = isDark,
                backdropLayer = backdropLayer,
                backdropCoords = backdropCoords,
                observeBackdrop = observeBackdrop,
                modifier = Modifier.matchParentSize(),
            )

            val density = LocalDensity.current
            var trackWidthPx by remember { mutableIntStateOf(0) }
            val tabWidthPx = if (trackWidthPx > 0) (trackWidthPx.toFloat() / tabCount).coerceAtLeast(1f) else 0f
            val tabWidth = with(density) { tabWidthPx.toDp() }

            val highlightedTab by remember {
                derivedStateOf {
                    lensPos.roundToInt().coerceIn(0, tabCount - 1)
                }
            }

            val latestCurrentPage by rememberUpdatedState(currentPage)
            val latestTabWidthPx by rememberUpdatedState(tabWidthPx)
            val latestOnSelect by rememberUpdatedState(onSelect)
            val latestOnReselect by rememberUpdatedState(onReselect)

            val lensShape = remember { RoundedCornerShape(24.dp) }
            val restingFill = salt.accentSoftBg
            val liftedFill = remember(isDark, colors.primary) {
                if (isDark) colors.primary.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.62f)
            }
            // Single full-height gradient with explicit color stops so there is never a hard horizontal seam
            val lensSheenBrush = remember(isDark, colors.primary) {
                Brush.verticalGradient(
                    0.00f to Color.White.copy(alpha = if (isDark) 0.18f else 0.46f),
                    0.45f to Color.Transparent,
                    0.78f to Color.Transparent,
                    1.00f to (if (isDark) Color.White else colors.primary).copy(alpha = if (isDark) 0.08f else 0.10f),
                )
            }
            val rimTopBrush = remember(isDark) {
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = if (isDark) 0.36f else 0.88f),
                        Color.Transparent,
                    ),
                )
            }
            val rimBottomBrush = remember(colors.primary) {
                Brush.verticalGradient(
                    listOf(
                        Color.Transparent,
                        colors.primary.copy(alpha = 0.30f),
                    ),
                )
            }
            val lensCornerPx = with(density) { 24.dp.toPx() }
            val lensStrokePx = with(density) { 1.dp.toPx() }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(6.dp)
                    .onSizeChanged { trackWidthPx = it.width },
            ) {
                // Lifted Liquid-Glass Lens rendered strictly in graphicsLayer + drawBehind (0 recompositions per frame)
                if (trackWidthPx > 0) {
                    Box(
                        modifier = Modifier
                            .width(tabWidth)
                            .height(52.dp)
                            .graphicsLayer {
                                val j = jellyDeform.coerceIn(-0.20f, 0.38f)
                                val lift = liftProgressState.value
                                val baseScaleX = 1f + 0.08f * lift
                                val baseScaleY = 1f + 0.14f * lift
                                translationX = lensPos * tabWidthPx
                                scaleX = baseScaleX * (1f + j)
                                scaleY = baseScaleY / sqrt((1f + j * 0.90f).coerceAtLeast(0.62f))
                                shadowElevation = (10f * lift.coerceIn(0f, 1f)).dp.toPx()
                                shape = lensShape
                                clip = true
                                ambientShadowColor = colors.primary.copy(alpha = (0.25f * lift.coerceIn(0f, 1f)).coerceIn(0f, 1f))
                                spotShadowColor = Color.Black.copy(alpha = if (isDark) 0.45f else 0.18f)
                            }
                            .drawBehind {
                                val safeLift = liftProgressState.value.coerceIn(0f, 1f)
                                drawRect(lerp(restingFill, liftedFill, safeLift))
                                if (!isDark && safeLift > 0.01f) {
                                    drawRect(colors.primary.copy(alpha = (0.12f * safeLift).coerceIn(0f, 1f)))
                                }
                                if (safeLift > 0.01f) {
                                    drawRect(
                                        brush = lensSheenBrush,
                                        alpha = safeLift,
                                    )
                                }
                                val halfStroke = lensStrokePx * 0.5f
                                val insetSize = Size(
                                    (size.width - lensStrokePx).coerceAtLeast(0f),
                                    (size.height - lensStrokePx).coerceAtLeast(0f),
                                )
                                val cr = CornerRadius((lensCornerPx - halfStroke).coerceAtLeast(0f))
                                val stroke = Stroke(width = lensStrokePx)
                                drawRoundRect(
                                    brush = rimTopBrush,
                                    topLeft = Offset(halfStroke, halfStroke),
                                    size = insetSize,
                                    cornerRadius = cr,
                                    alpha = (0.22f + 0.78f * safeLift).coerceIn(0f, 1f),
                                    style = stroke,
                                )
                                if (safeLift > 0.01f) {
                                    drawRoundRect(
                                        brush = rimBottomBrush,
                                        topLeft = Offset(halfStroke, halfStroke),
                                        size = insetSize,
                                        cornerRadius = cr,
                                        alpha = safeLift,
                                        style = stroke,
                                    )
                                }
                            },
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .pointerInput(tabCount) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                isPressed = true
                                jellyVel -= 2.0f * latestLiquidDeform
                                val downX = down.position.x
                                val startTab = (downX.coerceIn(0f, latestTabWidthPx * tabCount) / latestTabWidthPx)
                                    .toInt()
                                    .coerceIn(0, tabCount - 1)
                                // Pressing on a non-active tab glides the lens smoothly to the finger instead of teleporting
                                targetPos = startTab.toFloat()
                                if (startTab != latestCurrentPage) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                var dragged = false
                                var lastHovered = startTab
                                var finishedNormally = false
                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull() ?: break
                                        if (!change.pressed) {
                                            finishedNormally = true
                                            break
                                        }
                                        val x = change.position.x
                                        if (!dragged && abs(x - downX) > viewConfiguration.touchSlop * 0.45f) {
                                            dragged = true
                                            isDragging = true
                                        }
                                        if (dragged) {
                                            change.consume()
                                            val maxPos = (tabCount - 1).toFloat()
                                            val rawPos = (x / latestTabWidthPx) - 0.5f
                                            val bandedPos = when {
                                                rawPos < 0f -> -ln(1f + (-rawPos) * 2.5f) * 0.16f
                                                rawPos > maxPos -> maxPos + ln(1f + (rawPos - maxPos) * 2.5f) * 0.16f
                                                else -> rawPos
                                            }
                                            targetPos = bandedPos
                                            val hovered = (x.coerceIn(0f, latestTabWidthPx * tabCount) / latestTabWidthPx)
                                                .toInt()
                                                .coerceIn(0, tabCount - 1)
                                            if (hovered != lastHovered) {
                                                lastHovered = hovered
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        }
                                    }
                                    val finalTarget = if (finishedNormally) {
                                        if (dragged) lastHovered else startTab
                                    } else {
                                        if (dragged) lastHovered else latestCurrentPage
                                    }
                                    if (finishedNormally && !dragged) {
                                        jellyVel += 1.6f * latestLiquidDeform
                                    }
                                    targetPos = finalTarget.toFloat()
                                    if (finishedNormally) {
                                        if (dragged) {
                                            if (finalTarget != latestCurrentPage) {
                                                latestOnSelect(finalTarget)
                                            }
                                        } else {
                                            if (finalTarget == latestCurrentPage) {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                latestOnReselect(finalTarget)
                                            } else {
                                                latestOnSelect(finalTarget)
                                            }
                                        }
                                    } else if (dragged && finalTarget != latestCurrentPage) {
                                        latestOnSelect(finalTarget)
                                    }
                                } finally {
                                    isPressed = false
                                    isDragging = false
                                }
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    entries.forEachIndexed { index, entry ->
                        val isHighlighted = highlightedTab == index
                        val fg by animateColorAsState(
                            targetValue = if (isHighlighted) salt.accentSoftFg else colors.onSurfaceVariant,
                            animationSpec = tween(140),
                            label = "navFg$index",
                        )

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                modifier = Modifier.graphicsLayer {
                                    val proximity = (1f - abs(lensPos - index)).coerceIn(0f, 1f)
                                    val mag = 1f + (0.06f + 0.08f * liftProgressState.value) * proximity
                                    scaleX = mag
                                    scaleY = mag
                                },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Box {
                                    Icon(
                                        painter = painterResource(entry.icon),
                                        contentDescription = entry.label,
                                        modifier = Modifier.size(20.dp),
                                        tint = fg,
                                    )
                                    androidx.compose.animation.AnimatedVisibility(
                                        visible = index == 1 && activeDownloadCount > 0,
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .offset(x = 8.dp, y = (-4).dp),
                                        enter = scaleIn(spring(dampingRatio = 0.58f, stiffness = 520f)) + fadeIn(tween(140)),
                                        exit = scaleOut(tween(120)) + fadeOut(tween(110)),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .defaultMinSize(minWidth = 15.dp, minHeight = 15.dp)
                                                .clip(CircleShape)
                                                .background(colors.primary)
                                                .padding(horizontal = 3.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            AnimatedContent(
                                                targetState = if (activeDownloadCount > 99) "99+" else activeDownloadCount.toString(),
                                                transitionSpec = {
                                                    (scaleIn(initialScale = 0.78f, animationSpec = spring(dampingRatio = 0.65f, stiffness = 560f)) + fadeIn(tween(120)))
                                                        .togetherWith(scaleOut(targetScale = 0.78f, animationSpec = tween(90)) + fadeOut(tween(90)))
                                                },
                                                label = "navBadgeCount",
                                            ) { countText ->
                                                Text(
                                                    text = countText,
                                                    color = colors.onPrimary,
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                            }
                                        }
                                    }
                                }
                                Text(
                                    text = entry.label,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 11.sp,
                                        fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = fg,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SaltBatchActionBar(
    selectedCount: Int,
    allSelected: Boolean,
    onToggleSelectAll: () -> Unit,
    onBatchShare: () -> Unit,
    onBatchDelete: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    selectAllEnabled: Boolean = true,
    backdropLayer: GraphicsLayer? = null,
    backdropCoords: LayoutCoordinates? = null,
    observeBackdrop: () -> Unit = {},
) {
    val salt = saltColors()
    val isDark = salt.isDark
    val dockShape = remember { RoundedCornerShape(30.dp) }
    val dockBorderBrush = remember(isDark, salt.subtleBorder) {
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = if (isDark) 0.26f else 0.94f),
                salt.subtleBorder.copy(alpha = if (isDark) 0.3f else 0.6f),
            ),
        )
    }
    Box(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        SaltFrostedDockBackdrop(
            shape = dockShape,
            cornerRadius = 30.dp,
            elevation = 14.dp,
            baseBorderBrush = dockBorderBrush,
            pressedBorderBrush = null,
            isDark = isDark,
            backdropLayer = backdropLayer,
            backdropCoords = backdropCoords,
            observeBackdrop = observeBackdrop,
            modifier = Modifier.matchParentSize(),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SaltIconButton(onClick = onToggleSelectAll, enabled = selectAllEnabled, modifier = Modifier.size(38.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_select_all),
                    contentDescription = if (allSelected) "取消全选" else "全选",
                    modifier = Modifier.size(19.dp),
                    tint = if (allSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "已选 $selectedCount 项",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            SaltTonalButton(
                enabled = selectedCount > 0,
                onClick = onBatchShare,
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.height(36.dp),
            ) {
                Icon(painterResource(R.drawable.ic_share), contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("分享", style = MaterialTheme.typography.labelMedium)
            }
            SaltTonalButton(
                enabled = selectedCount > 0,
                onClick = onBatchDelete,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = salt.errorBg,
                    contentColor = salt.error,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.height(36.dp),
            ) {
                Icon(painterResource(R.drawable.ic_delete), contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("删除", style = MaterialTheme.typography.labelMedium)
            }
            SaltTextButton(
                onClick = onExit,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                modifier = Modifier.height(36.dp),
            ) {
                Text("完成", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
fun SaltBottomSheetDragHandle(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxWidth().padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = 36.dp, height = 4.dp).background(
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f),
                shape = CircleShape,
            ),
        )
    }
}

@Stable
class SaltDialogScope internal constructor(private val requestDismiss: (() -> Unit) -> Boolean) {
    /** Queues the first close action to run after the exit animation. */
    fun dismissWithAnimation(action: () -> Unit): Boolean = requestDismiss(action)
}

private val SaltDialogEnterEasing = run {
    val springSpec = FloatSpringSpec(dampingRatio = 0.72f, visibilityThreshold = 0.005f)
    val durationNanos = springSpec.getDurationNanos(0f, 1f, 0f)
    // Fit the spring's motion to the same 240 ms as the scrim fade.
    Easing { fraction ->
        if (fraction == 1f) 1f
        else springSpec.getValueFromNanos((durationNanos * fraction).toLong(), 0f, 1f, 0f)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SaltDialog(
    onDismissRequest: () -> Unit,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    confirmButton: @Composable SaltDialogScope.() -> Unit,
    dismissButton: (@Composable SaltDialogScope.() -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    val salt = saltColors()
    val scrim = MaterialTheme.colorScheme.scrim
    val scale = remember { Animatable(0.92f) }
    val opacity = remember { Animatable(0f) }
    val latestOnDismissRequest by rememberUpdatedState(onDismissRequest)
    var closeAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val dialogScope = remember {
        SaltDialogScope { action ->
            if (closeAction != null) false
            else {
                closeAction = action
                true
            }
        }
    }
    val dismiss: () -> Unit = remember(dialogScope) {
        { dialogScope.dismissWithAnimation { latestOnDismissRequest() } }
    }
    val isClosing = closeAction != null

    LaunchedEffect(isClosing) {
        val duration = if (isClosing) 160 else 240
        coroutineScope {
            launch {
                scale.animateTo(
                    targetValue = if (isClosing) 0.95f else 1f,
                    animationSpec = tween(duration, easing = if (isClosing) FastOutSlowInEasing else SaltDialogEnterEasing),
                )
            }
            opacity.animateTo(
                targetValue = if (isClosing) 0f else 1f,
                animationSpec = tween(duration, easing = FastOutSlowInEasing),
            )
        }
        if (isClosing) closeAction?.invoke()
    }

    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(
            dismissOnBackPress = properties.dismissOnBackPress,
            dismissOnClickOutside = false,
            securePolicy = properties.securePolicy,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            windowTitle = properties.windowTitle,
        ),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window) {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window?.setWindowAnimations(0)
            onDispose { }
        }

        Box(
            Modifier.fillMaxSize()
                .onPreviewKeyEvent { isClosing }
                .drawBehind { drawRect(scrim.copy(alpha = 0.42f * opacity.value)) },
        ) {
            if (properties.dismissOnClickOutside) {
                Box(Modifier.matchParentSize().pointerInput(dismiss) { detectTapGestures { dismiss() } })
            }
            Box(
                modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth().graphicsLayer {
                        scaleX = scale.value
                        scaleY = scale.value
                        alpha = opacity.value
                    },
                    shape = RoundedCornerShape(22.dp),
                    color = salt.card,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    border = BorderStroke(1.dp, salt.subtleBorder),
                    tonalElevation = 0.dp,
                    shadowElevation = 12.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (title != null) {
                            ProvideTextStyle(MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)) {
                                title()
                            }
                        }
                        if (text != null) {
                            Box(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                                    ProvideTextStyle(MaterialTheme.typography.bodyMedium, content = text)
                                }
                            }
                        }
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            dismissButton?.invoke(dialogScope)
                            confirmButton(dialogScope)
                        }
                    }
                }
            }
            if (isClosing) {
                Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { } })
            }
        }
    }
}

private class SaltDropdownPlacementRef(initialAlignEnd: Boolean) {
    var openUpwards: Boolean = false
    var pivotX: Float = if (initialAlignEnd) 0.85f else 0.15f
    var lastOffset: IntOffset? = null
    var isClosing: Boolean = false
}

private val LocalSaltDropdownDispatch = compositionLocalOf<((() -> Unit) -> Unit)?> { null }

private class SaltDropdownPositionProvider(
    private val verticalGapPx: Int,
    private val marginPx: Int,
    private val shadowPadPx: Int,
    private val alignEnd: Boolean,
    private val placementRef: SaltDropdownPlacementRef,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        if (placementRef.isClosing) {
            placementRef.lastOffset?.let { return it }
        }

        val visibleWidth = (popupContentSize.width - shadowPadPx * 2).coerceAtLeast(1)
        val visibleHeight = (popupContentSize.height - shadowPadPx * 2).coerceAtLeast(1)

        val spaceBelow = windowSize.height - anchorBounds.bottom - verticalGapPx - marginPx
        val spaceAbove = anchorBounds.top - verticalGapPx - marginPx
        val openUpwards = spaceBelow < visibleHeight && spaceAbove > spaceBelow

        val rawVisibleY = if (openUpwards) {
            anchorBounds.top - verticalGapPx - visibleHeight
        } else {
            anchorBounds.bottom + verticalGapPx
        }
        val maxVisibleY = (windowSize.height - visibleHeight - marginPx).coerceAtLeast(marginPx)
        val visibleY = rawVisibleY.coerceIn(marginPx, maxVisibleY)

        val rawVisibleX = if (alignEnd) {
            anchorBounds.right - visibleWidth
        } else {
            anchorBounds.left
        }
        val maxVisibleX = (windowSize.width - visibleWidth - marginPx).coerceAtLeast(marginPx)
        val visibleX = rawVisibleX.coerceIn(marginPx, maxVisibleX)

        val anchorCenterX = (anchorBounds.left + anchorBounds.right) * 0.5f
        val pivotX = ((anchorCenterX - visibleX) / visibleWidth).coerceIn(0.15f, 0.85f)

        val offset = IntOffset(
            x = visibleX - shadowPadPx,
            y = visibleY - shadowPadPx,
        )
        placementRef.openUpwards = openUpwards
        placementRef.pivotX = pivotX
        placementRef.lastOffset = offset
        return offset
    }
}

@Composable
fun SaltDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    alignEnd: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val progress = remember { Animatable(0f) }
    var keepMounted by remember { mutableStateOf(false) }
    if (expanded) {
        keepMounted = true
    }

    val placementRef = remember(alignEnd) { SaltDropdownPlacementRef(alignEnd) }
    val scope = rememberCoroutineScope()
    var itemActionPending by remember { mutableStateOf(false) }
    val latestExpanded by rememberUpdatedState(expanded)

    LaunchedEffect(expanded) {
        if (expanded) {
            itemActionPending = false
            placementRef.isClosing = false
            progress.animateTo(
                targetValue = 1f,
                animationSpec = spring(dampingRatio = 0.76f, stiffness = 540f),
            )
        } else if (keepMounted) {
            placementRef.isClosing = true
            val remainingMs = (135f * progress.value.coerceIn(0f, 1f)).roundToInt().coerceIn(55, 135)
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = remainingMs, easing = FastOutSlowInEasing),
            )
            keepMounted = false
            placementRef.lastOffset = null
            placementRef.isClosing = false
        }
    }

    if (!expanded && !keepMounted) return

    val density = LocalDensity.current
    val salt = saltColors()
    val isDark = salt.isDark

    val verticalGapPx = with(density) { 6.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }
    val shadowPadDp = 10.dp
    val shadowPadPx = with(density) { shadowPadDp.roundToPx() }
    val slideOffsetPx = with(density) { 8.dp.toPx() }

    val positionProvider = remember(verticalGapPx, marginPx, shadowPadPx, alignEnd, placementRef) {
        SaltDropdownPositionProvider(
            verticalGapPx = verticalGapPx,
            marginPx = marginPx,
            shadowPadPx = shadowPadPx,
            alignEnd = alignEnd,
            placementRef = placementRef,
        )
    }

    val borderColor = if (isDark) Color.White.copy(alpha = 0.11f) else salt.subtleBorder
    val dispatchItemClick: (() -> Unit) -> Unit = remember(scope) {
        { action ->
            if (latestExpanded && !itemActionPending) {
                itemActionPending = true
                scope.launch {
                    // Let the tapped item finish its crisp press-down & rebound animation before dismissing
                    delay(145L)
                    action()
                }
            }
        }
    }

    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = { if (expanded && !itemActionPending) onDismissRequest() },
        properties = PopupProperties(focusable = true),
    ) {
        Box(
            modifier = Modifier
                .padding(shadowPadDp)
                .graphicsLayer {
                    val p = progress.value
                    val clampedP = p.coerceIn(0f, 1f)
                    val s = 0.86f + 0.14f * p
                    scaleX = s
                    scaleY = s
                    alpha = clampedP
                    val shift = slideOffsetPx * (1f - clampedP)
                    translationY = if (placementRef.openUpwards) shift else -shift
                    transformOrigin = TransformOrigin(placementRef.pivotX, if (placementRef.openUpwards) 1f else 0f)
                },
        ) {
            Surface(
                modifier = modifier
                    .width(IntrinsicSize.Max)
                    .widthIn(min = 168.dp, max = 280.dp)
                    .heightIn(max = 320.dp),
                shape = RoundedCornerShape(16.dp),
                color = salt.card,
                tonalElevation = 0.dp,
                shadowElevation = 12.dp,
                border = BorderStroke(1.dp, borderColor),
            ) {
                CompositionLocalProvider(LocalSaltDropdownDispatch provides dispatchItemClick) {
                    Column(
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

@Composable
fun SaltDropdownMenuItem(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    trailingText: String? = null,
    destructive: Boolean = false,
    enabled: Boolean = true,
) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val highlightColor = if (salt.isDark) Color.White else Color.Black
    val interactionSource = remember { MutableInteractionSource() }
    val dispatch = LocalSaltDropdownDispatch.current
    val latestEnabled by rememberUpdatedState(enabled)
    val press = rememberSaltPressBounce(
        interactionSource = interactionSource,
        enabled = enabled,
        pressedScale = 0.94f,
        pressedAlpha = 0.88f,
        highlightAlpha = 0.11f,
    )
    val baseBg = if (selected) salt.accentSoftBg else Color.Transparent
    val fg = when {
        destructive -> salt.error
        selected -> salt.accentSoftFg
        else -> colors.onSurface
    }
    val contentAlpha = if (enabled) 1f else 0.38f
    val itemShape = remember { RoundedCornerShape(10.dp) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(press.modifier)
            .clip(itemShape)
            .drawBehind {
                if (baseBg != Color.Transparent) drawRect(baseBg)
                val a = if (enabled) press.highlightAlpha() else 0f
                if (a > 0.001f) drawRect(highlightColor.copy(alpha = a))
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = {
                    if (dispatch != null) {
                        dispatch { if (latestEnabled) onClick() }
                    } else {
                        onClick()
                    }
                },
            )
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg.copy(alpha = fg.alpha * contentAlpha),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = true),
        )
        if (!trailingText.isNullOrBlank()) {
            val trailingColor = if (selected) salt.accentSoftFg.copy(alpha = 0.85f) else colors.onSurfaceVariant
            Text(
                text = trailingText,
                style = MaterialTheme.typography.labelSmall,
                color = trailingColor.copy(alpha = trailingColor.alpha * contentAlpha),
                maxLines = 1,
            )
        }
        if (selected) {
            Icon(
                painter = painterResource(R.drawable.ic_check),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = salt.accentSoftFg.copy(alpha = contentAlpha),
            )
        }
    }
}
