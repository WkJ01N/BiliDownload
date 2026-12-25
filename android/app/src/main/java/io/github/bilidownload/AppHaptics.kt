package io.github.bilidownload

import android.annotation.SuppressLint
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

internal enum class HapticFeedbackLevel(
    val key: String,
    val label: String,
    val description: String,
) {
    Off("Off", "关闭", "所有交互均不触发震动反馈"),
    Light("Light", "少量", "仅在开关、勾选、导航切页、快捷按钮、长按与数值确认时轻震"),
    Full("Full", "开启", "全面触感反馈，额外包含滑条步进刻度、定位滑轨与常规操作按钮"),
    ;

    companion object {
        val DEFAULT = Off

        fun fromPref(raw: String?): HapticFeedbackLevel = when (raw?.trim()) {
            "Light" -> Light
            "Full" -> Full
            else -> Off
        }
    }
}

internal enum class AppHapticKind {
    /** Switch, checkbox, or state toggle. */
    Toggle,
    /** Bottom nav tab switch (tap or drag cross-tab). */
    NavSwitch,
    /** Home quick FAB / secondary cancel / close button. */
    QuickFab,
    /** Long-press into multi-select or long-press open scroll scrubber. */
    LongPress,
    /** Dialog confirm, slider boundary hit, or download enqueue confirmation. */
    Confirm,
    /** Input validation error or reject feedback. */
    Reject,
    /** Slider drag step detent (throttled). */
    SliderTick,
    /** Quick scrubber drag group detent (throttled). */
    ScrubberTick,
    /** Segmented control switch or accent swatch tap. */
    Segment,
    /** Standard primary/tonal/icon/menu button tap. */
    ButtonClick,
    /** Subtle light tap (dropdown item, scroll-to-top click, kaomoji footer). */
    SubtleTick,
}

internal object AppHapticPolicy {
    fun shouldFire(level: HapticFeedbackLevel, kind: AppHapticKind): Boolean = when (level) {
        HapticFeedbackLevel.Off -> false
        HapticFeedbackLevel.Light -> when (kind) {
            AppHapticKind.Toggle,
            AppHapticKind.NavSwitch,
            AppHapticKind.QuickFab,
            AppHapticKind.LongPress,
            AppHapticKind.Confirm,
            AppHapticKind.Reject -> true
            AppHapticKind.SliderTick,
            AppHapticKind.ScrubberTick,
            AppHapticKind.Segment,
            AppHapticKind.ButtonClick,
            AppHapticKind.SubtleTick -> false
        }
        HapticFeedbackLevel.Full -> true
    }

    fun isThrottled(kind: AppHapticKind): Boolean =
        kind == AppHapticKind.SliderTick || kind == AppHapticKind.ScrubberTick

    @SuppressLint("InlinedApi") // Every API 30+/34+ constant below is strictly gated on sdkInt.
    fun resolveConstant(kind: AppHapticKind, sdkInt: Int): Int = when (kind) {
        AppHapticKind.Toggle,
        AppHapticKind.Segment -> if (sdkInt >= Build.VERSION_CODES.M) {
            HapticFeedbackConstants.CONTEXT_CLICK
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        AppHapticKind.NavSwitch,
        AppHapticKind.QuickFab,
        AppHapticKind.ButtonClick -> if (sdkInt >= Build.VERSION_CODES.M) {
            HapticFeedbackConstants.CONTEXT_CLICK
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        AppHapticKind.LongPress -> HapticFeedbackConstants.LONG_PRESS
        AppHapticKind.Confirm -> if (sdkInt >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else if (sdkInt >= Build.VERSION_CODES.M) {
            HapticFeedbackConstants.CONTEXT_CLICK
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        }
        AppHapticKind.Reject -> if (sdkInt >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        AppHapticKind.SliderTick,
        AppHapticKind.ScrubberTick -> if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        AppHapticKind.SubtleTick -> HapticFeedbackConstants.CLOCK_TICK
    }
}

@Stable
internal class AppHapticsController(
    val level: HapticFeedbackLevel,
    private val view: View?,
) {
    private var lastTickMs = 0L

    fun perform(kind: AppHapticKind) {
        if (!AppHapticPolicy.shouldFire(level, kind)) return
        val target = view ?: return
        if (AppHapticPolicy.isThrottled(kind)) {
            val now = SystemClock.uptimeMillis()
            if (now - lastTickMs < MIN_TICK_INTERVAL_MS) return
            lastTickMs = now
        }
        target.performHapticFeedback(AppHapticPolicy.resolveConstant(kind, Build.VERSION.SDK_INT))
    }

    /** Sample haptic pulse when the user switches haptic level in Settings so they immediately feel the tier. */
    fun previewLevel(selected: HapticFeedbackLevel) {
        val target = view ?: return
        when (selected) {
            HapticFeedbackLevel.Off -> Unit
            HapticFeedbackLevel.Light -> target.performHapticFeedback(
                AppHapticPolicy.resolveConstant(AppHapticKind.Toggle, Build.VERSION.SDK_INT),
            )
            HapticFeedbackLevel.Full -> target.performHapticFeedback(
                AppHapticPolicy.resolveConstant(AppHapticKind.Confirm, Build.VERSION.SDK_INT),
            )
        }
    }

    companion object {
        private const val MIN_TICK_INTERVAL_MS = 28L
    }
}

internal val LocalAppHaptics = compositionLocalOf { AppHapticsController(HapticFeedbackLevel.Off, null) }

@Composable
internal fun rememberAppHaptics(level: HapticFeedbackLevel): AppHapticsController {
    val view = LocalView.current
    return remember(level, view) { AppHapticsController(level, view) }
}
