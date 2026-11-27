package tools.hulauncher.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import java.util.Locale

private val KEYPAD_CARD_SHAPE = RoundedCornerShape(22.dp)
private val KEYPAD_DISPLAY_SHAPE = RoundedCornerShape(14.dp)
private val KEYPAD_KEY_SHAPE = RoundedCornerShape(13.dp)
private val KEYPAD_BTN_SHAPE = RoundedCornerShape(12.dp)

enum class KeypadInputMode {
    INTEGER,
    DATE_DDMMYYYY
}

internal sealed interface KeypadKey {
    data class Digit(val char: Char) : KeypadKey
    data object Backspace : KeypadKey
    data object Clear : KeypadKey
}

internal fun applyKeypadKey(
    currentDigits: String,
    key: KeypadKey,
    maxDigits: Int,
    allowLeadingZero: Boolean = false
): String {
    val limit = maxDigits.coerceIn(1, 9)
    return when (key) {
        KeypadKey.Clear -> ""
        KeypadKey.Backspace -> if (currentDigits.isNotEmpty()) currentDigits.dropLast(1) else ""
        is KeypadKey.Digit -> {
            if (key.char !in '0'..'9') return currentDigits
            if (!allowLeadingZero && currentDigits == "0") {
                if (key.char == '0') "0" else key.char.toString()
            } else if (currentDigits.length >= limit) {
                currentDigits
            } else {
                currentDigits + key.char
            }
        }
    }
}

internal fun parseKeypadInt(digits: String, min: Int, max: Int): Int? {
    if (digits.isEmpty() || digits.length > 9 || !digits.all { it in '0'..'9' }) return null
    val parsed = digits.toLongOrNull() ?: return null
    return if (parsed in min.toLong()..max.toLong()) parsed.toInt() else null
}

internal fun formatDateMaskRu(digits: String): String {
    val template = "ДДММГГГГ"
    val sb = StringBuilder(10)
    for (i in 0 until 8) {
        if (i == 2 || i == 4) sb.append('.')
        sb.append(if (i < digits.length) digits[i] else template[i])
    }
    return sb.toString()
}

internal fun formatDigitGrouping(digits: String): String {
    if (digits.length <= 3) return digits
    val sb = StringBuilder(digits.length + 2)
    val rem = digits.length % 3
    for (i in digits.indices) {
        if (i > 0 && (i - rem) % 3 == 0) sb.append(' ')
        sb.append(digits[i])
    }
    return sb.toString()
}

internal fun resolveInitialDateDigits(spec: NumericKeypadSpec): String {
    if (spec.initialDateDigits.length == 8 && spec.initialDateDigits.all { it in '0'..'9' }) {
        return spec.initialDateDigits
    }
    val raw = spec.initialValue
    if (raw <= 0) return ""
    val padded8 = String.format(Locale.US, "%08d", raw)
    if (ServiceSchedule.parseDateDigitsToEpochDay(padded8) != null) {
        return padded8
    }
    val asEpochDay = raw.toLong()
    if (asEpochDay in MaintenanceConfig.MIN_OSAGO_EPOCH_DAY..MaintenanceConfig.MAX_OSAGO_EPOCH_DAY) {
        val compact = ServiceSchedule.formatEpochDayRu(asEpochDay).replace(".", "")
        if (compact.length == 8) return compact
    }
    return ""
}

@Immutable
data class NumericKeypadSpec(
    val titleRu: String,
    val unitRu: String,
    val initialValue: Int = 0,
    val minValue: Int = 0,
    val maxValue: Int = 0,
    val maxDigits: Int = 8,
    val inputMode: KeypadInputMode = KeypadInputMode.INTEGER,
    val initialDateDigits: String = ""
)

/**
 * Landscape 2-column automotive numeric/date keypad overlay tailored for YT5760B (`961.5 × 414.75dp`
 * above EasyRemind): avoids Android 9 full-screen IME extract glitches and gives large 54dp touch
 * targets for exact odometer, service interval, and `ДД.ММ.ГГГГ` ОСАГО date entry (zero `.clip()`).
 */
@Composable
fun NumericKeypadOverlay(
    spec: NumericKeypadSpec,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onConfirmDateEpochDay: ((Long) -> Unit)? = null
) {
    val palette = LocalLacettiPalette.current
    val isDateMode = spec.inputMode == KeypadInputMode.DATE_DDMMYYYY
    val effectiveMaxDigits = if (isDateMode) 8 else spec.maxDigits
    val initialDigits = remember(spec) {
        if (isDateMode) resolveInitialDateDigits(spec) else spec.initialValue.coerceAtLeast(0).toString()
    }
    var digits by remember(spec) { mutableStateOf(initialDigits) }
    val parsedInt = if (!isDateMode) parseKeypadInt(digits, spec.minValue, spec.maxValue) else null
    val parsedDateEpochDay = if (isDateMode) ServiceSchedule.parseDateDigitsToEpochDay(digits) else null
    val isValid = if (isDateMode) parsedDateEpochDay != null else parsedInt != null
    val isInvalidError = if (isDateMode) digits.length == 8 && !isValid else digits.isNotEmpty() && !isValid

    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrimBg = when {
        palette.isNight && !palette.wallpaperEnabled -> Color.Black
        palette.isNight -> Color(0xFF04070E)
        else -> Color(0xFFC2D3E6)
    }
    val cardBg = if (palette.isNight) Color(0xFF0E1624) else Color(0xFFFFFFFF)

    BackHandler(enabled = true) { onDismiss() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(scrimBg)
            .clickable(interactionSource = scrimInteraction, indication = null) { onDismiss() }
            .padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .widthIn(min = 520.dp, max = 620.dp)
                .background(cardBg, KEYPAD_CARD_SHAPE)
                .border(1.5.dp, palette.accent.copy(alpha = 0.55f), KEYPAD_CARD_SHAPE)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left Column: Title, formatted numeric/date display, hint, Cancel / Apply buttons
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    LacettiText(
                        text = spec.titleRu,
                        color = palette.textHero,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val subtitle = when {
                        isDateMode && initialDigits.length == 8 ->
                            "Текущее: ${formatDateMaskRu(initialDigits)}"
                        isDateMode ->
                            "Формат: ДД.ММ.ГГГГ"
                        else ->
                            "Текущее: ${MaintenanceTracker.formatKmInteger(spec.initialValue.toDouble())} ${spec.unitRu}"
                    }
                    LacettiText(
                        text = subtitle,
                        color = palette.textSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }

                val formattedInput = when {
                    isDateMode -> formatDateMaskRu(digits)
                    digits.isEmpty() -> "—"
                    else -> formatDigitGrouping(digits)
                }
                val borderColor = when {
                    digits.isEmpty() -> palette.cardBorder
                    isValid -> palette.accent
                    isInvalidError -> palette.danger
                    else -> palette.cardBorder
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.cardElevated, KEYPAD_DISPLAY_SHAPE)
                        .border(2.dp, borderColor, KEYPAD_DISPLAY_SHAPE)
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    LacettiText(
                        text = formattedInput,
                        color = when {
                            isInvalidError -> palette.danger
                            isDateMode && digits.isEmpty() -> palette.textSecondary
                            else -> palette.textHero
                        },
                        fontSize = if (isDateMode) 24.sp else 30.sp,
                        fontWeight = FontWeight.Black,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (!isDateMode && spec.unitRu.isNotBlank()) {
                        Spacer(Modifier.width(6.dp))
                        LacettiText(
                            text = spec.unitRu,
                            color = palette.textSecondary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            modifier = Modifier.padding(bottom = 3.dp)
                        )
                    }
                }

                val hintText = when {
                    isDateMode && isInvalidError ->
                        "Некорректная дата (${ServiceSchedule.MIN_DATE_YEAR}–${ServiceSchedule.MAX_DATE_YEAR})"
                    isDateMode && isValid ->
                        "Дата: ${formatDateMaskRu(digits)}"
                    isDateMode ->
                        "Введите 8 цифр: ДД ММ ГГГГ (${ServiceSchedule.MIN_DATE_YEAR}–${ServiceSchedule.MAX_DATE_YEAR})"
                    else -> {
                        val rangeText = "От ${MaintenanceTracker.formatKmInteger(spec.minValue.toDouble())} " +
                            "до ${MaintenanceTracker.formatKmInteger(spec.maxValue.toDouble())} ${spec.unitRu}"
                        if (isInvalidError) "Вне диапазона: $rangeText" else rangeText
                    }
                }
                val hintColor = when {
                    isInvalidError -> palette.danger
                    isDateMode && isValid -> palette.success
                    else -> palette.textSecondary
                }
                LacettiText(
                    text = hintText,
                    color = hintColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(0.85f)
                            .height(54.dp)
                            .background(palette.cardElevated, KEYPAD_BTN_SHAPE)
                            .border(1.dp, palette.cardBorder, KEYPAD_BTN_SHAPE)
                            .shapeClickable(KEYPAD_BTN_SHAPE) { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText(
                            text = "Отмена",
                            color = palette.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1.15f)
                            .height(54.dp)
                            .background(if (isValid) palette.accent else palette.cardElevated, KEYPAD_BTN_SHAPE)
                            .border(1.dp, if (isValid) palette.accent else palette.cardBorder, KEYPAD_BTN_SHAPE)
                            .shapeClickable(KEYPAD_BTN_SHAPE, enabled = isValid) {
                                if (isDateMode) {
                                    parsedDateEpochDay?.let { onConfirmDateEpochDay?.invoke(it) }
                                } else {
                                    parsedInt?.let { onConfirm(it) }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText(
                            text = "Применить ✓",
                            color = if (isValid) palette.onAccent else palette.textSecondary.copy(alpha = 0.65f),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1
                        )
                    }
                }
            }

            // Right Column: 3×4 large automotive numeric keypad (54dp tall keys)
            val onDigit: (Char) -> Unit = { ch ->
                digits = applyKeypadKey(digits, KeypadKey.Digit(ch), effectiveMaxDigits, allowLeadingZero = isDateMode)
            }
            Column(
                modifier = Modifier.weight(1.15f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                KeypadRow(
                    left = "1", center = "2", right = "3",
                    onLeft = { onDigit('1') },
                    onCenter = { onDigit('2') },
                    onRight = { onDigit('3') }
                )
                KeypadRow(
                    left = "4", center = "5", right = "6",
                    onLeft = { onDigit('4') },
                    onCenter = { onDigit('5') },
                    onRight = { onDigit('6') }
                )
                KeypadRow(
                    left = "7", center = "8", right = "9",
                    onLeft = { onDigit('7') },
                    onCenter = { onDigit('8') },
                    onRight = { onDigit('9') }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    KeypadButton(
                        label = "C",
                        secondary = true,
                        onClick = { digits = applyKeypadKey(digits, KeypadKey.Clear, effectiveMaxDigits, allowLeadingZero = isDateMode) },
                        modifier = Modifier.weight(1f),
                        accessibilityLabel = "Очистить"
                    )
                    KeypadButton(
                        label = "0",
                        secondary = false,
                        onClick = { onDigit('0') },
                        modifier = Modifier.weight(1f)
                    )
                    KeypadButton(
                        label = "⌫",
                        secondary = true,
                        onClick = { digits = applyKeypadKey(digits, KeypadKey.Backspace, effectiveMaxDigits, allowLeadingZero = isDateMode) },
                        modifier = Modifier.weight(1f),
                        accessibilityLabel = "Удалить цифру"
                    )
                }
            }
        }
    }
}

@Composable
private fun KeypadRow(
    left: String,
    center: String,
    right: String,
    onLeft: () -> Unit,
    onCenter: () -> Unit,
    onRight: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        KeypadButton(label = left, secondary = false, onClick = onLeft, modifier = Modifier.weight(1f))
        KeypadButton(label = center, secondary = false, onClick = onCenter, modifier = Modifier.weight(1f))
        KeypadButton(label = right, secondary = false, onClick = onRight, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun KeypadButton(
    label: String,
    secondary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accessibilityLabel: String? = null
) {
    val palette = LocalLacettiPalette.current
    val semanticsMod = if (accessibilityLabel != null) {
        Modifier.semantics { contentDescription = accessibilityLabel }
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .then(semanticsMod)
            .height(54.dp)
            .background(if (secondary) palette.accentSoft else palette.cardElevated, KEYPAD_KEY_SHAPE)
            .border(
                width = 1.dp,
                color = if (secondary) palette.accent.copy(alpha = 0.45f) else palette.cardBorder,
                shape = KEYPAD_KEY_SHAPE
            )
            .shapeClickable(KEYPAD_KEY_SHAPE) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = palette.textHero,
            fontSize = 22.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1
        )
    }
}
