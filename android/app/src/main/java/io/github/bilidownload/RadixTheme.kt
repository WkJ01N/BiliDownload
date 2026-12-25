package io.github.bilidownload

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

enum class AccentPreset(val key: String, val label: String, val swatchColor: Color) {
    Pink("Pink", "B 站粉", Color(0xFFFB7299)),
    Blue("Blue", "海盐蓝", Color(0xFF0090FF)),
    Jade("Jade", "翡翠绿", Color(0xFF29A383)),
    Amber("Amber", "琥珀金", Color(0xFFF5A623)),
    Dynamic("Dynamic", "动态取色", Color(0xFFFB7299));

    companion object {
        const val CUSTOM_PREFIX = "Custom:#"

        fun fromKey(key: String?): AccentPreset = entries.firstOrNull { it.key == key } ?: Pink

        fun isCustom(key: String?): Boolean = parseCustomRgb(key) != null

        fun parseCustomRgb(key: String?): Int? {
            if (key == null) return null
            val raw = when {
                key.startsWith(CUSTOM_PREFIX, ignoreCase = true) -> key.substring(CUSTOM_PREFIX.length)
                key.startsWith("#") -> key.substring(1)
                else -> return null
            }.trim()
            if (raw.length != 6) return null
            return raw.toIntOrNull(16)
        }

        fun formatCustomKey(rgb: Int): String =
            CUSTOM_PREFIX + (rgb and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()

        fun displayLabel(key: String?): String = when {
            key == Dynamic.key -> "动态取色（自定义）"
            isCustom(key) -> "自定义 #${(parseCustomRgb(key)!! and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()}"
            else -> fromKey(key).label
        }
    }
}

internal object CustomAccentGenerator {
    fun hslToColor(hDeg: Float, s: Float, l: Float): Color {
        val h = ((hDeg % 360f) + 360f) % 360f
        val sat = s.coerceIn(0f, 1f)
        val lig = l.coerceIn(0f, 1f)
        val c = (1f - kotlin.math.abs(2f * lig - 1f)) * sat
        val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
        val m = lig - c / 2f
        val (r1, g1, b1) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return Color(
            red = (r1 + m).coerceIn(0f, 1f),
            green = (g1 + m).coerceIn(0f, 1f),
            blue = (b1 + m).coerceIn(0f, 1f),
            alpha = 1f,
        )
    }

    fun hslToRgb(h: Float, s: Float, l: Float): Int {
        val c = hslToColor(h, s, l)
        val r = (c.red * 255f).toInt().coerceIn(0, 255)
        val g = (c.green * 255f).toInt().coerceIn(0, 255)
        val b = (c.blue * 255f).toInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }

    fun contrastOnColor(bg: Color): Color {
        val rgb = ((bg.red * 255f).toInt().coerceIn(0, 255) shl 16) or
            ((bg.green * 255f).toInt().coerceIn(0, 255) shl 8) or
            (bg.blue * 255f).toInt().coerceIn(0, 255)
        return if (relativeLuminance(rgb) > 0.52f) Color(0xFF1F1D24) else Color(0xFFFCFCFC)
    }

    fun rgbToHsl(rgb: Int): FloatArray {
        val r = ((rgb ushr 16) and 0xFF) / 255f
        val g = ((rgb ushr 8) and 0xFF) / 255f
        val b = (rgb and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val l = (max + min) / 2f
        val d = max - min
        if (d < 0.0001f) return floatArrayOf(0f, 0f, l)
        val s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
        val h = when (max) {
            r -> ((g - b) / d + (if (g < b) 6f else 0f)) * 60f
            g -> ((b - r) / d + 2f) * 60f
            else -> ((r - g) / d + 4f) * 60f
        }
        return floatArrayOf(h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
    }

    fun relativeLuminance(rgb: Int): Float {
        fun lin(c: Int): Float {
            val v = c / 255f
            return if (v <= 0.03928f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
        }
        return 0.2126f * lin((rgb ushr 16) and 0xFF) +
            0.7152f * lin((rgb ushr 8) and 0xFF) +
            0.0722f * lin(rgb and 0xFF)
    }

    fun colorScheme(dark: Boolean, rgb: Int): ColorScheme {
        val (h, s, l) = rgbToHsl(rgb)
        val clampedS = s.coerceIn(0.28f, 0.92f)
        val primary = if (dark) {
            hslToColor(h, clampedS, l.coerceIn(0.56f, 0.72f))
        } else {
            hslToColor(h, clampedS, l.coerceIn(0.42f, 0.58f))
        }
        val onPrimary = if (relativeLuminance(
                ((primary.red * 255).toInt() shl 16) or ((primary.green * 255).toInt() shl 8) or (primary.blue * 255).toInt(),
            ) > 0.52f
        ) Color(0xFF1F1D24) else Color(0xFFFCFCFC)
        val softFg = if (dark) hslToColor(h, clampedS, 0.78f) else hslToColor(h, clampedS, 0.36f)
        val container = if (dark) hslToColor(h, (clampedS * 0.72f).coerceAtLeast(0.25f), 0.19f)
        else hslToColor(h, (clampedS * 0.85f).coerceAtLeast(0.30f), 0.92f)
        val secondaryStageHue = (h + 44f) % 360f
        val tertiary = if (dark) hslToColor(secondaryStageHue, 0.86f, 0.68f) else hslToColor(secondaryStageHue, 0.86f, 0.48f)

        return if (!dark) lightColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = container,
            onPrimaryContainer = softFg,
            inversePrimary = softFg,
            secondary = Color(0xFF65636D),
            onSecondary = Color(0xFFFCFCFC),
            secondaryContainer = Color(0xFFE3DFE6),
            onSecondaryContainer = Color(0xFF211F26),
            tertiary = tertiary,
            onTertiary = Color(0xFFFCFCFC),
            tertiaryContainer = hslToColor(secondaryStageHue, 0.82f, 0.94f),
            onTertiaryContainer = hslToColor(secondaryStageHue, 0.82f, 0.34f),
            background = Color(0xFFF2EFF3),
            onBackground = Color(0xFF211F26),
            surface = Color(0xFFFDFCFD),
            onSurface = Color(0xFF211F26),
            surfaceVariant = Color(0xFFF2EFF3),
            onSurfaceVariant = Color(0xFF65636D),
            surfaceTint = Color(0xFFFDFCFD),
            inverseSurface = Color(0xFF211F26),
            inverseOnSurface = Color(0xFFF2EFF3),
            outline = Color(0xFFD0CDD7),
            outlineVariant = Color(0xFFE3DFE6),
            error = Color(0xFFCA244D),
            onError = Color(0xFFFCFCFC),
            errorContainer = Color(0xFFFEEAED),
            onErrorContainer = Color(0xFFCA244D),
            surfaceBright = Color(0xFFFDFCFD),
            surfaceDim = Color(0xFFFAF9FB),
            surfaceContainer = Color(0xFFFAF9FB),
            surfaceContainerHigh = Color(0xFFF2EFF3),
            surfaceContainerHighest = Color(0xFFEAE7EC),
            surfaceContainerLow = Color(0xFFFAF9FB),
            surfaceContainerLowest = Color(0xFFFDFCFD),
            scrim = Color(0xFF211F26),
        ) else darkColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = container,
            onPrimaryContainer = softFg,
            inversePrimary = softFg,
            secondary = Color(0xFFB5B2BC),
            onSecondary = Color(0xFFFCFCFC),
            secondaryContainer = Color(0xFF323035),
            onSecondaryContainer = Color(0xFFEEEEF0),
            tertiary = tertiary,
            onTertiary = Color(0xFF1F1D24),
            tertiaryContainer = hslToColor(secondaryStageHue, 0.55f, 0.20f),
            onTertiaryContainer = tertiary,
            background = Color(0xFF121113),
            onBackground = Color(0xFFEEEEF0),
            surface = Color(0xFF1A191B),
            onSurface = Color(0xFFEEEEF0),
            surfaceVariant = Color(0xFF232225),
            onSurfaceVariant = Color(0xFFB5B2BC),
            surfaceTint = Color(0xFF1A191B),
            inverseSurface = Color(0xFFEEEEF0),
            inverseOnSurface = Color(0xFF121113),
            outline = Color(0xFF49474E),
            outlineVariant = Color(0xFF323035),
            error = Color(0xFFFF949D),
            onError = Color(0xFFFCFCFC),
            errorContainer = Color(0xFF3A141E),
            onErrorContainer = Color(0xFFFF949D),
            surfaceBright = Color(0xFF1A191B),
            surfaceDim = Color(0xFF232225),
            surfaceContainer = Color(0xFF1A191B),
            surfaceContainerHigh = Color(0xFF232225),
            surfaceContainerHighest = Color(0xFF2B292D),
            surfaceContainerLow = Color(0xFF232225),
            surfaceContainerLowest = Color(0xFF1A191B),
            scrim = Color(0xFF000000),
        )
    }

    fun softBg(dark: Boolean, rgb: Int): Color {
        val (h, s, _) = rgbToHsl(rgb)
        val clampedS = s.coerceIn(0.28f, 0.90f)
        return if (dark) hslToColor(h, clampedS * 0.65f, 0.16f) else hslToColor(h, clampedS * 0.85f, 0.95f)
    }

    fun softFg(dark: Boolean, rgb: Int): Color {
        val (h, s, _) = rgbToHsl(rgb)
        val clampedS = s.coerceIn(0.28f, 0.92f)
        return if (dark) hslToColor(h, clampedS, 0.78f) else hslToColor(h, clampedS, 0.38f)
    }

    fun secondaryStage(dark: Boolean, rgb: Int): Color {
        val (h, _, _) = rgbToHsl(rgb)
        val compHue = (h + 44f) % 360f
        return if (dark) hslToColor(compHue, 0.88f, 0.68f) else hslToColor(compHue, 0.86f, 0.48f)
    }
}

@Immutable
data class SaltExtendedColors(
    val isDark: Boolean,
    val canvas: Color,
    val card: Color,
    val subCard: Color,
    val subtleBorder: Color,
    val accentSoftBg: Color,
    val accentSoftFg: Color,
    val secondaryStage: Color,
    val success: Color,
    val successBg: Color,
    val warning: Color,
    val warningBg: Color,
    val error: Color,
    val errorBg: Color,
    val info: Color,
    val infoBg: Color,
)

internal fun radixScheme(dark: Boolean, scale: String): ColorScheme {
    return if (!dark) when (scale) {
        "blue" -> lightColorScheme(
        primary = Color(0xFF0090FF),
        onPrimary = Color(0xFFFCFCFC),
        primaryContainer = Color(0xFFC2E5FF),
        onPrimaryContainer = Color(0xFF0D74CE),
        inversePrimary = Color(0xFF0D74CE),
        secondary = Color(0xFF65636D),
        onSecondary = Color(0xFFFCFCFC),
        secondaryContainer = Color(0xFFE3DFE6),
        onSecondaryContainer = Color(0xFF211F26),
        tertiary = Color(0xFF0D74CE),
        onTertiary = Color(0xFFFCFCFC),
        tertiaryContainer = Color(0xFFE6F4FE),
        onTertiaryContainer = Color(0xFF0D74CE),
        background = Color(0xFFF2EFF3),
        onBackground = Color(0xFF211F26),
        surface = Color(0xFFFDFCFD),
        onSurface = Color(0xFF211F26),
        surfaceVariant = Color(0xFFF2EFF3),
        onSurfaceVariant = Color(0xFF65636D),
        surfaceTint = Color(0xFFFDFCFD),
        inverseSurface = Color(0xFF211F26),
        inverseOnSurface = Color(0xFFF2EFF3),
        outline = Color(0xFFD0CDD7),
        outlineVariant = Color(0xFFE3DFE6),
        error = Color(0xFFCA244D),
        onError = Color(0xFFFCFCFC),
        errorContainer = Color(0xFFFEEAED),
        onErrorContainer = Color(0xFFCA244D),
        surfaceBright = Color(0xFFFDFCFD),
        surfaceDim = Color(0xFFFAF9FB),
        surfaceContainer = Color(0xFFFAF9FB),
        surfaceContainerHigh = Color(0xFFF2EFF3),
        surfaceContainerHighest = Color(0xFFEAE7EC),
        surfaceContainerLow = Color(0xFFFAF9FB),
        surfaceContainerLowest = Color(0xFFFDFCFD),
        scrim = Color(0xFF211F26),
        )
        "jade" -> lightColorScheme(
        primary = Color(0xFF29A383),
        onPrimary = Color(0xFFFCFCFC),
        primaryContainer = Color(0xFFC3E9D7),
        onPrimaryContainer = Color(0xFF208368),
        inversePrimary = Color(0xFF208368),
        secondary = Color(0xFF65636D),
        onSecondary = Color(0xFFFCFCFC),
        secondaryContainer = Color(0xFFE3DFE6),
        onSecondaryContainer = Color(0xFF211F26),
        tertiary = Color(0xFF208368),
        onTertiary = Color(0xFFFCFCFC),
        tertiaryContainer = Color(0xFFE6F7ED),
        onTertiaryContainer = Color(0xFF208368),
        background = Color(0xFFF2EFF3),
        onBackground = Color(0xFF211F26),
        surface = Color(0xFFFDFCFD),
        onSurface = Color(0xFF211F26),
        surfaceVariant = Color(0xFFF2EFF3),
        onSurfaceVariant = Color(0xFF65636D),
        surfaceTint = Color(0xFFFDFCFD),
        inverseSurface = Color(0xFF211F26),
        inverseOnSurface = Color(0xFFF2EFF3),
        outline = Color(0xFFD0CDD7),
        outlineVariant = Color(0xFFE3DFE6),
        error = Color(0xFFCA244D),
        onError = Color(0xFFFCFCFC),
        errorContainer = Color(0xFFFEEAED),
        onErrorContainer = Color(0xFFCA244D),
        surfaceBright = Color(0xFFFDFCFD),
        surfaceDim = Color(0xFFFAF9FB),
        surfaceContainer = Color(0xFFFAF9FB),
        surfaceContainerHigh = Color(0xFFF2EFF3),
        surfaceContainerHighest = Color(0xFFEAE7EC),
        surfaceContainerLow = Color(0xFFFAF9FB),
        surfaceContainerLowest = Color(0xFFFDFCFD),
        scrim = Color(0xFF211F26),
        )
        "amber" -> lightColorScheme(
        primary = Color(0xFFAB6400),
        onPrimary = Color(0xFFFCFCFC),
        primaryContainer = Color(0xFFFBE577),
        onPrimaryContainer = Color(0xFFAB6400),
        inversePrimary = Color(0xFFAB6400),
        secondary = Color(0xFF65636D),
        onSecondary = Color(0xFFFCFCFC),
        secondaryContainer = Color(0xFFE3DFE6),
        onSecondaryContainer = Color(0xFF211F26),
        tertiary = Color(0xFFAB6400),
        onTertiary = Color(0xFFFCFCFC),
        tertiaryContainer = Color(0xFFFFF7C2),
        onTertiaryContainer = Color(0xFFAB6400),
        background = Color(0xFFF2EFF3),
        onBackground = Color(0xFF211F26),
        surface = Color(0xFFFDFCFD),
        onSurface = Color(0xFF211F26),
        surfaceVariant = Color(0xFFF2EFF3),
        onSurfaceVariant = Color(0xFF65636D),
        surfaceTint = Color(0xFFFDFCFD),
        inverseSurface = Color(0xFF211F26),
        inverseOnSurface = Color(0xFFF2EFF3),
        outline = Color(0xFFD0CDD7),
        outlineVariant = Color(0xFFE3DFE6),
        error = Color(0xFFCA244D),
        onError = Color(0xFFFCFCFC),
        errorContainer = Color(0xFFFEEAED),
        onErrorContainer = Color(0xFFCA244D),
        surfaceBright = Color(0xFFFDFCFD),
        surfaceDim = Color(0xFFFAF9FB),
        surfaceContainer = Color(0xFFFAF9FB),
        surfaceContainerHigh = Color(0xFFF2EFF3),
        surfaceContainerHighest = Color(0xFFEAE7EC),
        surfaceContainerLow = Color(0xFFFAF9FB),
        surfaceContainerLowest = Color(0xFFFDFCFD),
        scrim = Color(0xFF211F26),
        )
        else -> lightColorScheme(
        primary = Color(0xFFFB7299),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFFFDCE6),
        onPrimaryContainer = Color(0xFFC73866),
        inversePrimary = Color(0xFFC73866),
        secondary = Color(0xFF65636D),
        onSecondary = Color(0xFFFCFCFC),
        secondaryContainer = Color(0xFFE3DFE6),
        onSecondaryContainer = Color(0xFF211F26),
        tertiary = Color(0xFFF59E0B),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFF0F4),
        onTertiaryContainer = Color(0xFFC73866),
        background = Color(0xFFF2EFF3),
        onBackground = Color(0xFF211F26),
        surface = Color(0xFFFDFCFD),
        onSurface = Color(0xFF211F26),
        surfaceVariant = Color(0xFFF2EFF3),
        onSurfaceVariant = Color(0xFF65636D),
        surfaceTint = Color(0xFFFDFCFD),
        inverseSurface = Color(0xFF211F26),
        inverseOnSurface = Color(0xFFF2EFF3),
        outline = Color(0xFFD0CDD7),
        outlineVariant = Color(0xFFE3DFE6),
        error = Color(0xFFCA244D),
        onError = Color(0xFFFCFCFC),
        errorContainer = Color(0xFFFEEAED),
        onErrorContainer = Color(0xFFCA244D),
        surfaceBright = Color(0xFFFDFCFD),
        surfaceDim = Color(0xFFFAF9FB),
        surfaceContainer = Color(0xFFFAF9FB),
        surfaceContainerHigh = Color(0xFFF2EFF3),
        surfaceContainerHighest = Color(0xFFEAE7EC),
        surfaceContainerLow = Color(0xFFFAF9FB),
        surfaceContainerLowest = Color(0xFFFDFCFD),
        scrim = Color(0xFF211F26),
        )
    } else when (scale) {
        "blue" -> darkColorScheme(
        primary = Color(0xFF0090FF),
        onPrimary = Color(0xFFFCFCFC),
        primaryContainer = Color(0xFF003362),
        onPrimaryContainer = Color(0xFF70B8FF),
        inversePrimary = Color(0xFF70B8FF),
        secondary = Color(0xFFB5B2BC),
        onSecondary = Color(0xFFFCFCFC),
        secondaryContainer = Color(0xFF323035),
        onSecondaryContainer = Color(0xFFEEEEF0),
        tertiary = Color(0xFF70B8FF),
        onTertiary = Color(0xFFFCFCFC),
        tertiaryContainer = Color(0xFF0D2847),
        onTertiaryContainer = Color(0xFF70B8FF),
        background = Color(0xFF121113),
        onBackground = Color(0xFFEEEEF0),
        surface = Color(0xFF1A191B),
        onSurface = Color(0xFFEEEEF0),
        surfaceVariant = Color(0xFF232225),
        onSurfaceVariant = Color(0xFFB5B2BC),
        surfaceTint = Color(0xFF1A191B),
        inverseSurface = Color(0xFFEEEEF0),
        inverseOnSurface = Color(0xFF121113),
        outline = Color(0xFF49474E),
        outlineVariant = Color(0xFF323035),
        error = Color(0xFFFF949D),
        onError = Color(0xFFFCFCFC),
        errorContainer = Color(0xFF3A141E),
        onErrorContainer = Color(0xFFFF949D),
        surfaceBright = Color(0xFF1A191B),
        surfaceDim = Color(0xFF232225),
        surfaceContainer = Color(0xFF1A191B),
        surfaceContainerHigh = Color(0xFF232225),
        surfaceContainerHighest = Color(0xFF2B292D),
        surfaceContainerLow = Color(0xFF232225),
        surfaceContainerLowest = Color(0xFF1A191B),
        scrim = Color(0xFF000000),
        )
        "jade" -> darkColorScheme(
        primary = Color(0xFF29A383),
        onPrimary = Color(0xFFFCFCFC),
        primaryContainer = Color(0xFF0B3B2C),
        onPrimaryContainer = Color(0xFF1FD8A4),
        inversePrimary = Color(0xFF1FD8A4),
        secondary = Color(0xFFB5B2BC),
        onSecondary = Color(0xFFFCFCFC),
        secondaryContainer = Color(0xFF323035),
        onSecondaryContainer = Color(0xFFEEEEF0),
        tertiary = Color(0xFF1FD8A4),
        onTertiary = Color(0xFFFCFCFC),
        tertiaryContainer = Color(0xFF0F2E22),
        onTertiaryContainer = Color(0xFF1FD8A4),
        background = Color(0xFF121113),
        onBackground = Color(0xFFEEEEF0),
        surface = Color(0xFF1A191B),
        onSurface = Color(0xFFEEEEF0),
        surfaceVariant = Color(0xFF232225),
        onSurfaceVariant = Color(0xFFB5B2BC),
        surfaceTint = Color(0xFF1A191B),
        inverseSurface = Color(0xFFEEEEF0),
        inverseOnSurface = Color(0xFF121113),
        outline = Color(0xFF49474E),
        outlineVariant = Color(0xFF323035),
        error = Color(0xFFFF949D),
        onError = Color(0xFFFCFCFC),
        errorContainer = Color(0xFF3A141E),
        onErrorContainer = Color(0xFFFF949D),
        surfaceBright = Color(0xFF1A191B),
        surfaceDim = Color(0xFF232225),
        surfaceContainer = Color(0xFF1A191B),
        surfaceContainerHigh = Color(0xFF232225),
        surfaceContainerHighest = Color(0xFF2B292D),
        surfaceContainerLow = Color(0xFF232225),
        surfaceContainerLowest = Color(0xFF1A191B),
        scrim = Color(0xFF000000),
        )
        "amber" -> darkColorScheme(
        primary = Color(0xFFFFC53D),
        onPrimary = Color(0xFF211F26),
        primaryContainer = Color(0xFF3F2700),
        onPrimaryContainer = Color(0xFFFFCA16),
        inversePrimary = Color(0xFFFFCA16),
        secondary = Color(0xFFB5B2BC),
        onSecondary = Color(0xFFFCFCFC),
        secondaryContainer = Color(0xFF323035),
        onSecondaryContainer = Color(0xFFEEEEF0),
        tertiary = Color(0xFFFFCA16),
        onTertiary = Color(0xFFFCFCFC),
        tertiaryContainer = Color(0xFF302008),
        onTertiaryContainer = Color(0xFFFFCA16),
        background = Color(0xFF121113),
        onBackground = Color(0xFFEEEEF0),
        surface = Color(0xFF1A191B),
        onSurface = Color(0xFFEEEEF0),
        surfaceVariant = Color(0xFF232225),
        onSurfaceVariant = Color(0xFFB5B2BC),
        surfaceTint = Color(0xFF1A191B),
        inverseSurface = Color(0xFFEEEEF0),
        inverseOnSurface = Color(0xFF121113),
        outline = Color(0xFF49474E),
        outlineVariant = Color(0xFF323035),
        error = Color(0xFFFF949D),
        onError = Color(0xFFFCFCFC),
        errorContainer = Color(0xFF3A141E),
        onErrorContainer = Color(0xFFFF949D),
        surfaceBright = Color(0xFF1A191B),
        surfaceDim = Color(0xFF232225),
        surfaceContainer = Color(0xFF1A191B),
        surfaceContainerHigh = Color(0xFF232225),
        surfaceContainerHighest = Color(0xFF2B292D),
        surfaceContainerLow = Color(0xFF232225),
        surfaceContainerLowest = Color(0xFF1A191B),
        scrim = Color(0xFF000000),
        )
        else -> darkColorScheme(
        primary = Color(0xFFFB7299),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFF4C192C),
        onPrimaryContainer = Color(0xFFFF85A8),
        inversePrimary = Color(0xFFFF85A8),
        secondary = Color(0xFFB5B2BC),
        onSecondary = Color(0xFFFCFCFC),
        secondaryContainer = Color(0xFF323035),
        onSecondaryContainer = Color(0xFFEEEEF0),
        tertiary = Color(0xFFFFB74D),
        onTertiary = Color(0xFF211F26),
        tertiaryContainer = Color(0xFF381826),
        onTertiaryContainer = Color(0xFFFF85A8),
        background = Color(0xFF121113),
        onBackground = Color(0xFFEEEEF0),
        surface = Color(0xFF1A191B),
        onSurface = Color(0xFFEEEEF0),
        surfaceVariant = Color(0xFF232225),
        onSurfaceVariant = Color(0xFFB5B2BC),
        surfaceTint = Color(0xFF1A191B),
        inverseSurface = Color(0xFFEEEEF0),
        inverseOnSurface = Color(0xFF121113),
        outline = Color(0xFF49474E),
        outlineVariant = Color(0xFF323035),
        error = Color(0xFFFF949D),
        onError = Color(0xFFFCFCFC),
        errorContainer = Color(0xFF3A141E),
        onErrorContainer = Color(0xFFFF949D),
        surfaceBright = Color(0xFF1A191B),
        surfaceDim = Color(0xFF232225),
        surfaceContainer = Color(0xFF1A191B),
        surfaceContainerHigh = Color(0xFF232225),
        surfaceContainerHighest = Color(0xFF2B292D),
        surfaceContainerLow = Color(0xFF232225),
        surfaceContainerLowest = Color(0xFF1A191B),
        scrim = Color(0xFF000000),
        )
    }
}

private fun buildSaltColors(dark: Boolean, scheme: ColorScheme, scale: String, customRgb: Int? = null): SaltExtendedColors {
    val canvas = if (dark) Color(0xFF121113) else Color(0xFFF2EFF3)
    val card = if (dark) Color(0xFF1A191B) else Color(0xFFFDFCFD)
    val subCard = if (dark) Color(0xFF232225) else Color(0xFFFAF9FB)
    val subtleBorder = if (dark) Color(0xFF323035) else Color(0xFFE3DFE6)
    val accentSoftBg = when {
        customRgb != null -> CustomAccentGenerator.softBg(dark, customRgb)
        scale == "dynamic" -> scheme.primaryContainer.copy(alpha = 0.55f)
        scale == "blue" -> if (dark) Color(0xFF0D2847) else Color(0xFFE6F4FE)
        scale == "jade" -> if (dark) Color(0xFF0F2E22) else Color(0xFFE6F7ED)
        scale == "amber" -> if (dark) Color(0xFF302008) else Color(0xFFFFF7C2)
        else -> if (dark) Color(0xFF381826) else Color(0xFFFFF0F4)
    }
    val accentSoftFg = when {
        customRgb != null -> CustomAccentGenerator.softFg(dark, customRgb)
        scale == "dynamic" -> scheme.onPrimaryContainer
        scale == "blue" -> if (dark) Color(0xFF70B8FF) else Color(0xFF0D74CE)
        scale == "jade" -> if (dark) Color(0xFF1FD8A4) else Color(0xFF208368)
        scale == "amber" -> if (dark) Color(0xFFFFCA16) else Color(0xFFAB6400)
        else -> if (dark) Color(0xFFFF85A8) else Color(0xFFC73866)
    }
    val secondaryStage = when {
        customRgb != null -> CustomAccentGenerator.secondaryStage(dark, customRgb)
        scale == "dynamic" -> scheme.tertiary
        scale == "blue" -> if (dark) Color(0xFF34D399) else Color(0xFF10B981)
        scale == "jade" -> if (dark) Color(0xFFFBBF24) else Color(0xFFE59A24)
        scale == "amber" -> if (dark) Color(0xFF4DA6FF) else Color(0xFF0090FF)
        else -> if (dark) Color(0xFFFFB74D) else Color(0xFFF59E0B)
    }
    return SaltExtendedColors(
        isDark = dark,
        canvas = canvas,
        card = card,
        subCard = subCard,
        subtleBorder = subtleBorder,
        accentSoftBg = accentSoftBg,
        accentSoftFg = accentSoftFg,
        secondaryStage = secondaryStage,
        success = if (dark) Color(0xFF1FD8A4) else Color(0xFF208368),
        successBg = if (dark) Color(0xFF0F2E22) else Color(0xFFE6F7ED),
        warning = if (dark) Color(0xFFFFCA16) else Color(0xFFAB6400),
        warningBg = if (dark) Color(0xFF302008) else Color(0xFFFFF7C2),
        error = if (dark) Color(0xFFFF949D) else Color(0xFFCA244D),
        errorBg = if (dark) Color(0xFF3A141E) else Color(0xFFFEEAED),
        info = if (dark) Color(0xFF70B8FF) else Color(0xFF0D74CE),
        infoBg = if (dark) Color(0xFF0D2847) else Color(0xFFE6F4FE),
    )
}

private val body = TextStyle(fontSize = 14.sp, lineHeight = 20.sp)
private val label = TextStyle(fontSize = 12.sp, lineHeight = 16.sp)
private val titleLargeStyle = TextStyle(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold)
private val headlineStyle = TextStyle(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold)
private val titleMediumStyle = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
private val typography = Typography(
    displayLarge = headlineStyle, displayMedium = headlineStyle, displaySmall = headlineStyle,
    headlineLarge = headlineStyle, headlineMedium = headlineStyle, headlineSmall = headlineStyle,
    titleLarge = titleLargeStyle, titleMedium = titleMediumStyle, titleSmall = body.copy(fontWeight = FontWeight.SemiBold),
    bodyLarge = body, bodyMedium = body, bodySmall = label,
    labelLarge = body.copy(fontWeight = FontWeight.Medium), labelMedium = label, labelSmall = label,
)

private val LocalFocus = staticCompositionLocalOf { Color(0xFFDD93C2) }
private val LocalSaltColors = staticCompositionLocalOf {
    buildSaltColors(false, radixScheme(false, "pink"), "pink")
}

@Composable fun radixFocusColor() = LocalFocus.current
@Composable fun saltColors() = LocalSaltColors.current

private class SaltHighlightIndication(private val color: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        SaltHighlightNode(interactionSource, color)

    override fun equals(other: Any?): Boolean =
        this === other || (other is SaltHighlightIndication && color == other.color)

    override fun hashCode(): Int = color.hashCode()

    private class SaltHighlightNode(
        private val interactionSource: InteractionSource,
        private val color: Color,
    ) : Modifier.Node(), DrawModifierNode {
        private val alphaAnim = Animatable(0f)
        private var pressCount = 0

        override fun onAttach() {
            coroutineScope.launch {
                interactionSource.interactions.collect { interaction ->
                    when (interaction) {
                        is PressInteraction.Press -> {
                            pressCount++
                            launch {
                                alphaAnim.animateTo(1f, tween(70)) { invalidateDraw() }
                            }
                        }
                        is PressInteraction.Release, is PressInteraction.Cancel -> {
                            pressCount = (pressCount - 1).coerceAtLeast(0)
                            if (pressCount == 0) {
                                launch {
                                    alphaAnim.animateTo(0f, tween(180)) { invalidateDraw() }
                                }
                            }
                        }
                    }
                }
            }
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            val progress = alphaAnim.value
            if (progress > 0.001f) {
                drawRect(color = color.copy(alpha = color.alpha * progress))
            }
        }
    }
}

private val saltShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun BiliTheme(dark: Boolean, accent: String = "Pink", content: @Composable () -> Unit) {
    val customRgb = remember(accent) { AccentPreset.parseCustomRgb(accent) }
    val preset = AccentPreset.fromKey(accent)
    val scale = if (customRgb != null) "custom" else preset.key.lowercase()
    val context = LocalContext.current
    val useDynamic = customRgb == null && preset == AccentPreset.Dynamic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val scheme = remember(dark, scale, customRgb, useDynamic, context) {
        when {
            customRgb != null -> CustomAccentGenerator.colorScheme(dark, customRgb)
            useDynamic -> {
                val base = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
                base.copy(
                    background = if (dark) Color(0xFF121113) else Color(0xFFF2EFF3),
                    surface = if (dark) Color(0xFF1A191B) else Color(0xFFFDFCFD),
                    scrim = if (dark) Color.Black else base.scrim,
                )
            }
            else -> radixScheme(dark, scale)
        }
    }
    val focusColor = when {
        customRgb != null -> scheme.primary.copy(alpha = 0.72f)
        useDynamic -> scheme.primary
        scale == "blue" -> if (dark) Color(0xFF2870BD) else Color(0xFF5EB1EF)
        scale == "jade" -> if (dark) Color(0xFF2A7E68) else Color(0xFF56BA9F)
        scale == "amber" -> if (dark) Color(0xFF8F6424) else Color(0xFFE2A336)
        else -> if (dark) Color(0xFFB8426A) else Color(0xFFFCA5BF)
    }
    val salt = remember(dark, scheme, scale, customRgb) { buildSaltColors(dark, scheme, scale, customRgb) }
    val highlightIndication = remember(dark) {
        SaltHighlightIndication(
            if (dark) Color.White.copy(alpha = 0.065f) else Color.Black.copy(alpha = 0.045f),
        )
    }
    CompositionLocalProvider(LocalFocus provides focusColor, LocalSaltColors provides salt) {
        MaterialTheme(
            colorScheme = scheme,
            typography = typography,
            shapes = saltShapes,
        ) {
            CompositionLocalProvider(
                LocalRippleConfiguration provides null,
                LocalIndication provides highlightIndication,
            ) {
                content()
            }
        }
    }
}
