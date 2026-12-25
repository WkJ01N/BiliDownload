package io.github.bilidownload

import android.content.SharedPreferences
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf

internal enum class PerformancePreset(val key: String, val label: String, val description: String) {
    Low("Low", "省电流畅", "关闭实时模糊与复杂入场弹簧，降低 GPU 与内存开销"),
    Balanced("Balanced", "均衡", "兼顾流畅度与视觉质感，开启滑轨边缘柔化模糊"),
    High("High", "极致视觉", "全开实时毛玻璃模糊、完整动效与高清封面解码"),
    Custom("Custom", "自定义", "按当前自定义单项配置运行"),
    ;

    companion object {
        fun selectableEntries(): List<PerformancePreset> = listOf(Low, Balanced, High)
    }
}

internal enum class CoverQualityPreset(val key: String, val label: String, val scaleFactor: Float) {
    Low("Low", "省内存", 0.65f),
    Balanced("Balanced", "均衡", 1.0f),
    High("High", "高清", 1.35f),
    ;

    companion object {
        fun fromPref(raw: String?): CoverQualityPreset = entries.firstOrNull { it.key == raw } ?: Balanced
        fun fromKey(raw: String?): CoverQualityPreset = fromPref(raw)
    }
}

@Immutable
internal data class VisualPerformanceSettings(
    val navRealtimeBlur: Boolean = DEFAULT_NAV_REALTIME_BLUR,
    val scrubberSoftBlur: Boolean = true,
    val richListAnimations: Boolean = true,
    val coverQuality: CoverQualityPreset = CoverQualityPreset.Balanced,
) {
    fun matchingPreset(sdkInt: Int = Build.VERSION.SDK_INT): PerformancePreset {
        val supportsNavBlur = sdkInt >= Build.VERSION_CODES.S
        fun matches(target: VisualPerformanceSettings): Boolean =
            (!supportsNavBlur || navRealtimeBlur == target.navRealtimeBlur) &&
                scrubberSoftBlur == target.scrubberSoftBlur &&
                richListAnimations == target.richListAnimations &&
                coverQuality == target.coverQuality

        return when {
            matches(forPreset(PerformancePreset.Low)) -> PerformancePreset.Low
            matches(forPreset(PerformancePreset.Balanced)) -> PerformancePreset.Balanced
            matches(forPreset(PerformancePreset.High)) -> PerformancePreset.High
            else -> PerformancePreset.Custom
        }
    }

    companion object {
        val DEFAULT_NAV_REALTIME_BLUR: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val DEFAULT = VisualPerformanceSettings()

        private const val KEY_NAV_BLUR = "navRealtimeBlur"
        private const val KEY_SCRUBBER_SOFT_BLUR = "scrubberSoftBlur"
        private const val KEY_RICH_LIST_ANIM = "richListAnimations"
        private const val KEY_COVER_QUALITY = "coverQualityPreset"

        fun forPreset(preset: PerformancePreset): VisualPerformanceSettings = when (preset) {
            PerformancePreset.Low -> VisualPerformanceSettings(
                navRealtimeBlur = false,
                scrubberSoftBlur = false,
                richListAnimations = false,
                coverQuality = CoverQualityPreset.Low,
            )
            PerformancePreset.Balanced -> VisualPerformanceSettings(
                navRealtimeBlur = false,
                scrubberSoftBlur = true,
                richListAnimations = true,
                coverQuality = CoverQualityPreset.Balanced,
            )
            PerformancePreset.High -> VisualPerformanceSettings(
                navRealtimeBlur = true,
                scrubberSoftBlur = true,
                richListAnimations = true,
                coverQuality = CoverQualityPreset.High,
            )
            PerformancePreset.Custom -> DEFAULT
        }

        fun load(prefs: SharedPreferences): VisualPerformanceSettings = VisualPerformanceSettings(
            navRealtimeBlur = prefs.getBoolean(KEY_NAV_BLUR, DEFAULT_NAV_REALTIME_BLUR),
            scrubberSoftBlur = prefs.getBoolean(KEY_SCRUBBER_SOFT_BLUR, true),
            richListAnimations = prefs.getBoolean(KEY_RICH_LIST_ANIM, true),
            coverQuality = CoverQualityPreset.fromPref(prefs.getString(KEY_COVER_QUALITY, null)),
        )

        fun save(prefs: SharedPreferences, settings: VisualPerformanceSettings) {
            prefs.edit()
                .putBoolean(KEY_NAV_BLUR, settings.navRealtimeBlur)
                .putBoolean(KEY_SCRUBBER_SOFT_BLUR, settings.scrubberSoftBlur)
                .putBoolean(KEY_RICH_LIST_ANIM, settings.richListAnimations)
                .putString(KEY_COVER_QUALITY, settings.coverQuality.key)
                .apply()
        }
    }
}

internal val LocalVisualPerformance = staticCompositionLocalOf { VisualPerformanceSettings.DEFAULT }
