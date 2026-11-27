package tools.hulauncher.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.domain.ClockTick
import tools.hulauncher.domain.TextTintMode

val NAVBAR_SAFE_BOTTOM_DP = 52.dp

@Immutable
data class LacettiPalette(
    val isNight: Boolean,
    val wallpaperEnabled: Boolean,
    val accent: Color,
    val accentText: Color,
    val accentSecondary: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val background: Color,
    val backgroundDeep: Color,
    val cardBg: Color,
    val cardElevated: Color,
    val cardBorder: Color,
    val textHero: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val danger: Color,
    val onDanger: Color,
    val success: Color,
    val warning: Color,
    val cold: Color = Color(0xFF5CC8FF)
)

val LocalLacettiPalette = compositionLocalOf {
    buildLacettiPalette(
        isNight = true,
        wallpaperEnabled = true,
        accentHue = 205f,
        textTintMode = TextTintMode.DEFAULT,
        textHue = 195f
    )
}

/** True while dashboard widgets are visible (false when occluded by an opaque full-screen overlay). */
val LocalDashboardActive = compositionLocalOf { true }

/** Process-wide minute/timezone/ACC-wake clock tick stream owned by [tools.hulauncher.LacettiApp]. */
val LocalClockTickFlow = compositionLocalOf<StateFlow<ClockTick>?> { null }

fun hsvColor(hue: Float, saturation: Float, value: Float, alpha: Float = 1f): Color {
    val safeHue = if (hue.isFinite()) hue else 205f
    val safeSat = if (saturation.isFinite()) saturation else 0.8f
    val safeVal = if (value.isFinite()) value else 0.9f
    val safeAlpha = if (alpha.isFinite()) alpha else 1f
    val normHue = ((safeHue % 360f) + 360f) % 360f
    return Color.hsv(
        hue = normHue,
        saturation = safeSat.coerceIn(0f, 1f),
        value = safeVal.coerceIn(0f, 1f),
        alpha = safeAlpha.coerceIn(0f, 1f)
    )
}

private val DARK_CONTRAST_INK = Color(0xFF030509)
private val LIGHT_CONTRAST_INK = Color(0xFFFFFFFF)

/**
 * Computes WCAG 2.1 contrast ratio (`1.0..21.0`) between two opaque sRGB colors.
 */
fun wcagContrastRatio(a: Color, b: Color): Float {
    val l1 = a.luminance()
    val l2 = b.luminance()
    val bright = maxOf(l1, l2)
    val dark = minOf(l1, l2)
    return (bright + 0.05f) / (dark + 0.05f)
}

/**
 * Picks the higher-contrast ink (`#030509` vs `#FFFFFF`) over [background],
 * mathematically guaranteeing WCAG AA (`>= 4.5:1`) across all 360° hues and luminances.
 */
fun highContrastOnColor(background: Color): Color =
    if (wcagContrastRatio(background, DARK_CONTRAST_INK) >= wcagContrastRatio(background, LIGHT_CONTRAST_INK)) {
        DARK_CONTRAST_INK
    } else {
        LIGHT_CONTRAST_INK
    }

private fun compositeOverOpaque(fg: Color, bg: Color): Color {
    val a = fg.alpha
    val inv = 1f - a
    return Color(
        red = fg.red * a + bg.red * inv,
        green = fg.green * a + bg.green * inv,
        blue = fg.blue * a + bg.blue * inv,
        alpha = 1f
    )
}

/**
 * Lifts dark-surface accent text luminance dynamically so EVERY hue `0..359°` passes WCAG AA
 * (`>= 4.7:1`) on `cardBg`, `cardElevated`, AND `accentSoft`-tinted chips while preserving
 * vivid automotive chroma on naturally bright hues.
 */
private fun nightLegibleAccentText(hue: Float, worstDarkSurface: Color): Color {
    val minLum = (4.7f * (worstDarkSurface.luminance() + 0.05f) - 0.05f).coerceAtLeast(0.33f)
    val vivid = hsvColor(hue, 0.72f, 0.99f)
    if (vivid.luminance() >= minLum) return vivid
    var lo = 0.0f
    var hi = 0.72f
    repeat(10) {
        val mid = (lo + hi) * 0.5f
        if (hsvColor(hue, mid, 0.99f).luminance() >= minLum) lo = mid else hi = mid
    }
    return hsvColor(hue, lo, 0.99f)
}

fun buildLacettiPalette(
    isNight: Boolean,
    wallpaperEnabled: Boolean,
    accentHue: Float,
    textTintMode: TextTintMode,
    textHue: Float
): LacettiPalette {
    val accent = if (isNight) {
        hsvColor(accentHue, 0.78f, 0.96f)
    } else {
        hsvColor(accentHue, 0.84f, 0.72f)
    }
    val accentSecondary = if (isNight) {
        hsvColor(accentHue + 38f, 0.76f, 0.88f)
    } else {
        hsvColor(accentHue + 38f, 0.80f, 0.64f)
    }
    val accentSoft = accent.copy(alpha = if (isNight) 0.16f else 0.14f)
    val nightCardElevatedOpaque = if (wallpaperEnabled) Color(0xFF1A2538) else Color(0xFF151C28)
    // AA-legible accent text across all 360° hues on both dark Night cards/chips and bright Day cards
    val accentText = if (isNight) {
        nightLegibleAccentText(accentHue, compositeOverOpaque(accentSoft, nightCardElevatedOpaque))
    } else {
        hsvColor(accentHue, 0.88f, 0.40f)
    }
    val onAccent = highContrastOnColor(accent)
    val danger = if (isNight) Color(0xFFFF5E6C) else Color(0xFFD32F2F)
    val onDanger = highContrastOnColor(danger)

    val activeTextHue = when (textTintMode) {
        TextTintMode.DEFAULT -> accentHue
        TextTintMode.ACCENT_TINTED -> accentHue
        TextTintMode.CUSTOM_HUE -> textHue
    }

    val textHero: Color
    val textPrimary: Color
    val textSecondary: Color
    val textMuted: Color

    if (isNight) {
        textHero = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFFF6F9FF)
            TextTintMode.ACCENT_TINTED -> hsvColor(activeTextHue, 0.42f, 0.99f)
            TextTintMode.CUSTOM_HUE -> hsvColor(activeTextHue, 0.46f, 0.99f)
        }
        textPrimary = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFFEAF0FA)
            TextTintMode.ACCENT_TINTED -> hsvColor(activeTextHue, 0.22f, 0.97f)
            TextTintMode.CUSTOM_HUE -> hsvColor(activeTextHue, 0.42f, 0.98f)
        }
        textSecondary = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFFA8B9D0)
            TextTintMode.ACCENT_TINTED -> hsvColor(activeTextHue, 0.24f, 0.82f)
            TextTintMode.CUSTOM_HUE -> hsvColor(activeTextHue, 0.34f, 0.84f)
        }
        textMuted = Color(0xFF8193AD)
    } else {
        // High-contrast sunlit daylight palette tailored for glossy 9" windshield-glare glass
        textHero = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFF0B1324)
            TextTintMode.ACCENT_TINTED -> hsvColor(activeTextHue, 0.84f, 0.40f)
            TextTintMode.CUSTOM_HUE -> hsvColor(activeTextHue, 0.88f, 0.40f)
        }
        textPrimary = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFF152036)
            TextTintMode.ACCENT_TINTED -> hsvColor(activeTextHue, 0.72f, 0.32f)
            TextTintMode.CUSTOM_HUE -> hsvColor(activeTextHue, 0.78f, 0.34f)
        }
        textSecondary = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFF42526E)
            TextTintMode.ACCENT_TINTED -> hsvColor(activeTextHue, 0.46f, 0.38f)
            TextTintMode.CUSTOM_HUE -> hsvColor(activeTextHue, 0.50f, 0.38f)
        }
        textMuted = Color(0xFF53637D)
    }

    val background = when {
        isNight && !wallpaperEnabled -> Color(0xFF000000)
        isNight -> Color(0xFF080D16)
        !wallpaperEnabled -> Color(0xFFEAF0F7)
        else -> Color(0xFFE7EEF7)
    }
    val backgroundDeep = when {
        isNight && !wallpaperEnabled -> Color(0xFF000000)
        isNight -> Color(0xFF04070D)
        !wallpaperEnabled -> Color(0xFFEAF0F7)
        else -> Color(0xFFDCE6F4)
    }
    val cardBg = when {
        isNight && !wallpaperEnabled -> Color(0xFF0D1119)
        isNight -> Color(0xCC111927)
        else -> Color(0xFFFFFFFF)
    }
    val cardElevated = when {
        isNight && !wallpaperEnabled -> Color(0xFF151C28)
        isNight -> Color(0xE01A2538)
        else -> Color(0xFFEFF4FB)
    }
    val cardBorder = if (isNight) {
        Color(0xFFFFFFFF).copy(alpha = 0.11f)
    } else {
        Color(0xFF0E1B33).copy(alpha = 0.11f)
    }

    return LacettiPalette(
        isNight = isNight,
        wallpaperEnabled = wallpaperEnabled,
        accent = accent,
        accentText = accentText,
        accentSecondary = accentSecondary,
        accentSoft = accentSoft,
        onAccent = onAccent,
        background = background,
        backgroundDeep = backgroundDeep,
        cardBg = cardBg,
        cardElevated = cardElevated,
        cardBorder = cardBorder,
        textHero = textHero,
        textPrimary = textPrimary,
        textSecondary = textSecondary,
        textMuted = textMuted,
        danger = danger,
        onDanger = onDanger,
        success = if (isNight) Color(0xFF39D98A) else Color(0xFF15803D),
        warning = if (isNight) Color(0xFFFFB547) else Color(0xFFB45309),
        cold = if (isNight) Color(0xFF5CC8FF) else Color(0xFF0369A1)
    )
}

@Composable
fun LacettiTheme(
    isNight: Boolean,
    wallpaperEnabled: Boolean,
    accentHue: Float,
    textTintMode: TextTintMode,
    textHue: Float,
    content: @Composable () -> Unit
) {
    val palette = remember(isNight, wallpaperEnabled, accentHue, textTintMode, textHue) {
        buildLacettiPalette(
            isNight = isNight,
            wallpaperEnabled = wallpaperEnabled,
            accentHue = accentHue,
            textTintMode = textTintMode,
            textHue = textHue
        )
    }
    CompositionLocalProvider(LocalLacettiPalette provides palette) {
        content()
    }
}
