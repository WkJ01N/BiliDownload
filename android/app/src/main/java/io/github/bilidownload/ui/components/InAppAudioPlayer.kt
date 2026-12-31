package io.github.bilidownload.ui.components

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import io.github.bilidownload.Cover
import io.github.bilidownload.CoverDecodeSize
import io.github.bilidownload.DownloadEntry
import io.github.bilidownload.R
import io.github.bilidownload.saltColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Stable
class InAppAudioPlayerController(private val appContext: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: MediaPlayer? = null
    private var ticker: Job? = null
    private var seekTargetMs: Int = -1
    private var seekGuardUntilMs: Long = 0L

    var currentEntry by mutableStateOf<DownloadEntry?>(null)
        private set
    var isPreparing by mutableStateOf(false)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var positionMs by mutableIntStateOf(0)
        private set
    var durationMs by mutableIntStateOf(0)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    fun play(entry: DownloadEntry) {
        val uriText = entry.uri
        if (uriText.isNullOrBlank()) {
            errorMessage = "找不到本地音频文件。"
            return
        }
        if (currentEntry?.id == entry.id && player != null && !isPreparing && errorMessage == null) {
            togglePlayPause()
            return
        }
        resetPlayer()
        currentEntry = entry
        isPreparing = true
        isPlaying = false
        positionMs = 0
        durationMs = 0
        errorMessage = null

        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build(),
            )
            mp.setDataSource(appContext, uriText.toUri())
            mp.setOnPreparedListener { ready ->
                if (player !== ready) return@setOnPreparedListener
                isPreparing = false
                durationMs = ready.duration.coerceAtLeast(0)
                positionMs = 0
                seekTargetMs = -1
                seekGuardUntilMs = 0L
                ready.start()
                isPlaying = true
                startTicker()
            }
            mp.setOnSeekCompleteListener { ready ->
                if (player !== ready) return@setOnSeekCompleteListener
                if (seekTargetMs >= 0) {
                    val settled = runCatching { ready.currentPosition.coerceAtLeast(0) }.getOrDefault(seekTargetMs)
                    positionMs = settled.coerceIn(0, durationMs.coerceAtLeast(0))
                    seekTargetMs = -1
                    seekGuardUntilMs = 0L
                    if (isPlaying) startTicker()
                }
            }
            mp.setOnCompletionListener { done ->
                if (player !== done) return@setOnCompletionListener
                isPlaying = false
                positionMs = durationMs
                ticker?.cancel()
            }
            mp.setOnErrorListener { failed, _, _ ->
                if (player !== failed) return@setOnErrorListener true
                isPreparing = false
                isPlaying = false
                ticker?.cancel()
                errorMessage = "无法在应用内解码此音频，可点击右侧按钮用外部应用打开。"
                true
            }
            mp.prepareAsync()
        } catch (_: Exception) {
            isPreparing = false
            isPlaying = false
            errorMessage = "无法读取该音频文件，请确认文件未被移除。"
            runCatching { mp.release() }
            if (player === mp) player = null
        }
    }

    fun togglePlayPause() {
        val mp = player ?: return
        if (isPreparing) return
        try {
            if (mp.isPlaying) {
                mp.pause()
                isPlaying = false
                ticker?.cancel()
            } else {
                if (durationMs > 0 && positionMs >= durationMs) {
                    mp.seekTo(0)
                    positionMs = 0
                }
                mp.start()
                isPlaying = true
                startTicker()
            }
        } catch (_: Exception) {
            isPlaying = false
        }
    }

    fun seekTo(targetMs: Int) {
        val mp = player ?: return
        if (isPreparing) return
        val clamped = targetMs.coerceIn(0, durationMs.coerceAtLeast(0))
        runCatching {
            seekTargetMs = clamped
            seekGuardUntilMs = SystemClock.elapsedRealtime() + 650L
            positionMs = clamped
            mp.seekTo(clamped)
            if (isPlaying) startTicker()
        }
    }

    fun stop() {
        resetPlayer()
        currentEntry = null
        isPreparing = false
        isPlaying = false
        positionMs = 0
        durationMs = 0
        errorMessage = null
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            var anchorPos = positionMs
            var anchorClock = SystemClock.elapsedRealtime()
            var lastRawPos = -1
            while (isActive) {
                val mp = player
                if (mp == null || !isPlaying) break
                runCatching {
                    val dur = mp.duration
                    if (dur > 0) durationMs = dur
                    val raw = mp.currentPosition.coerceAtLeast(0)
                    val now = SystemClock.elapsedRealtime()
                    val pendingSeek = seekTargetMs
                    if (pendingSeek >= 0) {
                        if (kotlin.math.abs(raw - pendingSeek) < 350 || now >= seekGuardUntilMs) {
                            seekTargetMs = -1
                            seekGuardUntilMs = 0L
                            anchorPos = raw
                            anchorClock = now
                            lastRawPos = raw
                        }
                    } else {
                        val interpolated = (anchorPos + (now - anchorClock).toInt()).coerceAtLeast(0)
                        // Re-anchor smoothly when MediaPlayer advances or drifts by >220ms
                        if (raw != lastRawPos && (kotlin.math.abs(raw - interpolated) > 220 || raw < anchorPos)) {
                            anchorPos = raw
                            anchorClock = now
                        } else if (raw != lastRawPos && raw > interpolated) {
                            anchorPos = raw
                            anchorClock = now
                        }
                        lastRawPos = raw
                    }
                    val smooth = (anchorPos + (now - anchorClock).toInt()).coerceIn(0, durationMs.coerceAtLeast(0))
                    positionMs = smooth
                }
                delay(16L)
            }
        }
    }

    private fun resetPlayer() {
        ticker?.cancel()
        ticker = null
        seekTargetMs = -1
        seekGuardUntilMs = 0L
        val old = player
        player = null
        if (old != null) {
            runCatching {
                if (old.isPlaying) old.stop()
            }
            runCatching { old.release() }
        }
    }
}

private fun formatAudioClock(ms: Int): String {
    val totalSeconds = (ms.coerceAtLeast(0)) / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

@Composable
fun InAppAudioPlayerBar(
    controller: InAppAudioPlayerController,
    onOpenExternal: (DownloadEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val entry = controller.currentEntry
    var lastEntry by remember { mutableStateOf<DownloadEntry?>(null) }
    if (entry != null) lastEntry = entry

    AnimatedVisibility(
        visible = entry != null,
        modifier = modifier,
        enter = slideInVertically(spring(dampingRatio = 0.86f, stiffness = 420f)) { it / 2 } + fadeIn(tween(180, easing = FastOutSlowInEasing)),
        exit = slideOutVertically(tween(200, easing = FastOutSlowInEasing)) { it / 2 } + fadeOut(tween(160, easing = FastOutSlowInEasing)),
    ) {
        val displayEntry = entry ?: lastEntry ?: return@AnimatedVisibility
        var dragging by remember(displayEntry.id) { mutableStateOf(false) }
        var dragFraction by remember(displayEntry.id) { mutableFloatStateOf(0f) }
        val duration = controller.durationMs.coerceAtLeast(1)
        val liveFraction = (controller.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
        val displayFraction = if (dragging) dragFraction else liveFraction
        val displayPositionMs = if (dragging) (dragFraction * controller.durationMs).toInt() else controller.positionMs

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = saltColors().card,
            border = BorderStroke(1.dp, saltColors().subtleBorder),
            shadowElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AnimatedContent(
                        targetState = displayEntry,
                        contentKey = { it.id },
                        transitionSpec = {
                            (slideInVertically(tween(210, easing = FastOutSlowInEasing)) { it / 3 } +
                                fadeIn(tween(200, easing = FastOutSlowInEasing))) togetherWith
                                (slideOutVertically(tween(160, easing = FastOutSlowInEasing)) { -it / 3 } +
                                    fadeOut(tween(140, easing = FastOutSlowInEasing)))
                        },
                        modifier = Modifier.weight(1f),
                        label = "audioPlayerTrackSwitch",
                    ) { shownEntry ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Cover(
                                url = shownEntry.item.cover,
                                modifier = Modifier.size(40.dp),
                                cornerRadius = 10.dp,
                                decodeSize = CoverDecodeSize.Thumb,
                                notifyBackdrop = false,
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = shownEntry.finalFileName?.substringBeforeLast('.')
                                        ?: shownEntry.item.title,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    maxLines = 1,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                                        .drawWithContent {
                                            drawContent()
                                            val fadePx = 14.dp.toPx()
                                            if (size.width > fadePx * 2f) {
                                                drawRect(
                                                    brush = Brush.horizontalGradient(
                                                        0f to Color.Black,
                                                        ((size.width - fadePx) / size.width).coerceIn(0f, 1f) to Color.Black,
                                                        1f to Color.Transparent,
                                                    ),
                                                    blendMode = BlendMode.DstIn,
                                                )
                                            }
                                        }
                                        .basicMarquee(
                                            iterations = Int.MAX_VALUE,
                                            animationMode = MarqueeAnimationMode.Immediately,
                                            repeatDelayMillis = 2200,
                                            initialDelayMillis = 1200,
                                            spacing = MarqueeSpacing(28.dp),
                                            velocity = 26.dp,
                                        ),
                                )
                                val subtitle = controller.errorMessage
                                    ?: if (controller.isPreparing) {
                                        "正在加载音频…"
                                    } else {
                                        "${formatAudioClock(displayPositionMs)} / ${formatAudioClock(controller.durationMs)}"
                                    }
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (controller.errorMessage != null) saltColors().error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    SaltIconButton(
                        onClick = {
                            if (controller.errorMessage != null) controller.play(displayEntry)
                            else controller.togglePlayPause()
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        if (controller.isPreparing) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            AnimatedContent(
                                targetState = controller.isPlaying,
                                transitionSpec = { fadeIn(tween(130)) togetherWith fadeOut(tween(100)) },
                                label = "audioPlayPauseIcon",
                            ) { playing ->
                                Icon(
                                    painter = painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                                    contentDescription = if (playing) "暂停" else "播放",
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                    SaltIconButton(
                        onClick = { onOpenExternal(displayEntry) },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_open_external),
                            contentDescription = "用外部播放器打开",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    SaltIconButton(
                        onClick = { controller.stop() },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_clear),
                            contentDescription = "关闭播放器",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                if (controller.errorMessage == null) {
                    val seekEnabled = !controller.isPreparing && controller.durationMs > 0
                    SaltSmoothSlider(
                        value = displayFraction,
                        valueRange = 0f..1f,
                        step = 0f,
                        enabled = seekEnabled,
                        hapticTicks = false,
                        smoothContinuousFollow = true,
                        onValueChange = { target ->
                            dragging = true
                            dragFraction = target
                        },
                        onValueChangeFinished = { target ->
                            dragFraction = target
                            controller.seekTo((target * controller.durationMs).toInt())
                            dragging = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
