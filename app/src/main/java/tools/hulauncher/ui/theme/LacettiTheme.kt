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

/**
 * Centralized automotive ergonomics & geometry tokens for 1280×720 @ 213 dpi (YT5760B).
 */
object CockpitMetrics {
    val PRIMARY_TOUCH_MIN_DP = 48.dp
    val HEADER_CHIP_MIN_DP = 46.dp
    val COMPACT_TOUCH_MIN_DP = 44.dp
    val WIDGET_CHIP_MIN_DP = 36.dp
    val CARD_CORNER_DP = 22.dp
    val DOCK_HEIGHT_DP = 54.dp
    val DOCK_VERTICAL_PAD_DP = 3.dp
    val MODAL_ROW_MIN_DP = 48.dp
    val MODAL_ROW_GAP_DP = 6.dp
    val WHEEL_DEADZONE_DP = 8.dp
}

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
    val cold: Color = Color(0xFF5CC8FF),
    val modalScrim: Color = defaultModalScrim(isNight, wallpaperEnabled),
    val modalCardBg: Color = defaultModalCardBg(isNight, wallpaperEnabled),
    val cardTopBg: Color = defaultCardTopBg(isNight, wallpaperEnabled),
    val cardBottomBg: Color = defaultCardBottomBg(isNight, wallpaperEnabled),
    val cardTopBorder: Color = defaultCardTopBorder(isNight),
    val cardBottomBorder: Color = defaultCardBottomBorder(isNight),
    val inputBorder: Color = defaultInputBorder(isNight),
    val interactiveControlBorder: Color = defaultInteractiveControlBorder(isNight)
)

private fun defaultModalScrim(isNight: Boolean, wallpaperEnabled: Boolean): Color = when {
    isNight && !wallpaperEnabled -> Color.Black
    isNight -> Color(0xFF050911)
    else -> Color(0xFFCFDCEB)
}

private fun defaultModalCardBg(isNight: Boolean, wallpaperEnabled: Boolean): Color = when {
    isNight && !wallpaperEnabled -> Color(0xFF0A0E16)
    isNight -> Color(0xFF0D1420)
    else -> Color(0xFFFFFFFF)
}

private fun defaultCardTopBg(isNight: Boolean, wallpaperEnabled: Boolean): Color = when {
    isNight && !wallpaperEnabled -> Color(0xFF121826)
    isNight -> Color(0xD6162033)
    else -> Color(0xFFFFFFFF)
}

private fun defaultCardBottomBg(isNight: Boolean, wallpaperEnabled: Boolean): Color = when {
    isNight && !wallpaperEnabled -> Color(0xFF0B0F18)
    isNight -> Color(0xD60E1523)
    else -> Color(0xFFF4F8FD)
}

private fun defaultCardTopBorder(isNight: Boolean): Color =
    if (isNight) Color(0x2CFFFFFF) else Color(0x360E1B33)

private fun defaultCardBottomBorder(isNight: Boolean): Color =
    if (isNight) Color(0x24FFFFFF) else Color(0x4A0E1B33)

private fun defaultInputBorder(isNight: Boolean): Color =
    if (isNight) Color(0xFF7A8BA3) else Color(0xFF5A6B82)

private fun defaultInteractiveControlBorder(isNight: Boolean): Color =
    if (isNight) Color(0xFF7A8BA3) else Color(0xFF5A6B82)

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
    var normHue = safeHue % 360f
    if (normHue < 0f) normHue += 360f
    if (normHue >= 360f || normHue == 0f) normHue = 0f
    return Color.hsv(
        hue = normHue,
        saturation = safeSat.coerceIn(0f, 1f),
        value = safeVal.coerceIn(0f, 1f),
        alpha = safeAlpha.coerceIn(0f, 1f)
    )
}

private val DARK_CONTRAST_INK = Color(0xFF030509)
private val LIGHT_CONTRAST_INK = Color(0xFFFFFFFF)
private const val WCAG_AA_TARGET_CR = 4.70f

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
 * Lifts dark-surface text luminance dynamically so EVERY `(accentHue, textHue)` pair passes WCAG AA
 * (`>= 4.70:1`) on `cardBg`, `cardElevated`, AND `accentSoft`-tinted chips while preserving vivid
 * chroma on naturally bright hues.
 */
private fun nightLegibleText(
    hue: Float,
    baseSat: Float,
    baseVal: Float,
    worstDarkLum: Float,
    minLumFloor: Float = 0.0f,
    targetCr: Float = WCAG_AA_TARGET_CR
): Color {
    val minLum = (targetCr * (worstDarkLum + 0.05f) - 0.05f).coerceAtLeast(minLumFloor)
    val base = hsvColor(hue, baseSat, baseVal)
    if (base.luminance() >= minLum) return base
    if (baseVal < 0.99f && hsvColor(hue, baseSat, 0.99f).luminance() >= minLum) {
        var lo = baseVal
        var hi = 0.99f
        repeat(12) {
            val mid = (lo + hi) * 0.5f
            if (hsvColor(hue, baseSat, mid).luminance() >= minLum) hi = mid else lo = mid
        }
        return hsvColor(hue, baseSat, hi)
    }
    var lo = 0.0f
    var hi = baseSat
    repeat(12) {
        val mid = (lo + hi) * 0.5f
        if (hsvColor(hue, mid, 0.99f).luminance() >= minLum) lo = mid else hi = mid
    }
    return hsvColor(hue, lo, 0.99f)
}

/**
 * Darkens daylight text value dynamically so EVERY `(accentHue, textHue)` pair passes WCAG AA
 * (`>= 4.70:1`) across `backgroundDeep`, `cardElevated`, AND `accentSoft`-tinted chips.
 */
private fun dayLegibleText(
    hue: Float,
    baseSat: Float,
    baseVal: Float,
    worstLightLum: Float,
    targetCr: Float = WCAG_AA_TARGET_CR
): Color {
    val maxLum = ((worstLightLum + 0.05f) / targetCr - 0.05f).coerceAtLeast(0.0f)
    val base = hsvColor(hue, baseSat, baseVal)
    if (base.luminance() <= maxLum) return base
    var lo = 0.0f
    var hi = baseVal
    repeat(12) {
        val mid = (lo + hi) * 0.5f
        if (hsvColor(hue, baseSat, mid).luminance() <= maxLum) lo = mid else hi = mid
    }
    return hsvColor(hue, baseSat, lo)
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

    val background = when {
        isNight && !wallpaperEnabled -> Color(0xFF000000)
        isNight -> Color(0xFF080D16)
        !wallpaperEnabled -> Color(0xFFE2EAF4)
        else -> Color(0xFFDDE6F2)
    }
    val backgroundDeep = when {
        isNight && !wallpaperEnabled -> Color(0xFF000000)
        isNight -> Color(0xFF04070D)
        !wallpaperEnabled -> Color(0xFFE2EAF4)
        else -> Color(0xFFD2DFEE)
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
    val cardTopBg = defaultCardTopBg(isNight, wallpaperEnabled)
    val auroraPeak = if (isNight && wallpaperEnabled) {
        compositeOverOpaque(accent.copy(alpha = 0.24f), background)
    } else {
        background
    }
    val cardBgFlat = if (isNight && wallpaperEnabled) compositeOverOpaque(cardBg, auroraPeak) else cardBg
    val cardTopFlat = if (isNight && wallpaperEnabled) compositeOverOpaque(cardTopBg, auroraPeak) else cardTopBg
    val cardElevFlat = if (isNight && wallpaperEnabled) compositeOverOpaque(cardElevated, auroraPeak) else cardElevated
    val softBg = compositeOverOpaque(accentSoft, cardBgFlat)
    val softTop = compositeOverOpaque(accentSoft, cardTopFlat)
    val softElev = compositeOverOpaque(accentSoft, cardElevFlat)
    val worstDarkLum = maxOf(
        maxOf(cardBgFlat.luminance(), maxOf(cardTopFlat.luminance(), cardElevFlat.luminance())),
        maxOf(softBg.luminance(), maxOf(softTop.luminance(), softElev.luminance()))
    )
    val worstLightLum = minOf(
        minOf(background.luminance(), backgroundDeep.luminance()),
        minOf(
            minOf(cardBgFlat.luminance(), cardElevFlat.luminance()),
            minOf(softBg.luminance(), softElev.luminance())
        )
    )

    // AA-legible accent text across all 360° hues on both dark Night cards/chips and bright Day cards
    val accentText = if (isNight) {
        nightLegibleText(accentHue, 0.72f, 0.99f, worstDarkLum, minLumFloor = 0.33f)
    } else {
        dayLegibleText(accentHue, 0.88f, 0.40f, worstLightLum)
    }
    val onAccent = highContrastOnColor(accent)
    // Deepened Day danger (#9B1313) & warning (#823A0A) guarantee >= 4.70:1 across all Day surfaces, 14-16% tinted badges, and 360° accentSoft chips
    val danger = if (isNight) Color(0xFFFF5E6C) else Color(0xFF9B1313)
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
            TextTintMode.ACCENT_TINTED -> nightLegibleText(activeTextHue, 0.42f, 0.99f, worstDarkLum)
            TextTintMode.CUSTOM_HUE -> nightLegibleText(activeTextHue, 0.46f, 0.99f, worstDarkLum)
        }
        textPrimary = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFFEAF0FA)
            TextTintMode.ACCENT_TINTED -> nightLegibleText(activeTextHue, 0.22f, 0.97f, worstDarkLum)
            TextTintMode.CUSTOM_HUE -> nightLegibleText(activeTextHue, 0.42f, 0.98f, worstDarkLum)
        }
        textSecondary = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFFA8B9D0)
            TextTintMode.ACCENT_TINTED -> nightLegibleText(activeTextHue, 0.24f, 0.82f, worstDarkLum)
            TextTintMode.CUSTOM_HUE -> nightLegibleText(activeTextHue, 0.34f, 0.84f, worstDarkLum)
        }
        textMuted = nightLegibleText(215f, 0.26f, 0.68f, worstDarkLum)
    } else {
        // High-contrast sunlit daylight palette tailored for glossy 9" windshield-glare glass
        textHero = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFF0B1324)
            TextTintMode.ACCENT_TINTED -> dayLegibleText(activeTextHue, 0.84f, 0.40f, worstLightLum)
            TextTintMode.CUSTOM_HUE -> dayLegibleText(activeTextHue, 0.88f, 0.40f, worstLightLum)
        }
        textPrimary = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFF152036)
            TextTintMode.ACCENT_TINTED -> dayLegibleText(activeTextHue, 0.72f, 0.32f, worstLightLum)
            TextTintMode.CUSTOM_HUE -> dayLegibleText(activeTextHue, 0.78f, 0.34f, worstLightLum)
        }
        textSecondary = when (textTintMode) {
            TextTintMode.DEFAULT -> Color(0xFF2C3B55)
            TextTintMode.ACCENT_TINTED -> dayLegibleText(activeTextHue, 0.46f, 0.38f, worstLightLum)
            TextTintMode.CUSTOM_HUE -> dayLegibleText(activeTextHue, 0.50f, 0.38f, worstLightLum)
        }
        textMuted = dayLegibleText(217f, 0.36f, 0.44f, worstLightLum, targetCr = 5.20f)
    }

    // Crisp hairline borders delivering >= 1.56:1 Night and >= 1.55:1 Day separation against card surfaces
    val cardBorder = if (isNight) {
        Color(0xFFFFFFFF).copy(alpha = 0.16f)
    } else {
        Color(0xFF0E1B33).copy(alpha = 0.21f)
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
        success = if (isNight) Color(0xFF39D98A) else Color(0xFF0D5B2B),
        warning = if (isNight) Color(0xFFFFB547) else Color(0xFF823A0A),
        cold = if (isNight) Color(0xFF5CC8FF) else Color(0xFF035280),
        modalScrim = defaultModalScrim(isNight, wallpaperEnabled),
        modalCardBg = defaultModalCardBg(isNight, wallpaperEnabled),
        cardTopBg = cardTopBg,
        cardBottomBg = defaultCardBottomBg(isNight, wallpaperEnabled),
        cardTopBorder = defaultCardTopBorder(isNight),
        cardBottomBorder = defaultCardBottomBorder(isNight),
        inputBorder = defaultInputBorder(isNight),
        interactiveControlBorder = defaultInteractiveControlBorder(isNight)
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
