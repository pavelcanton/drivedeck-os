package tools.hulauncher.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette

private val SafetyCardShape = RoundedCornerShape(14.dp)
private val SafetyPillShape = RoundedCornerShape(10.dp)

/**
 * Acoustic Safety Co-Pilot settings card inside Customizer -> System tab.
 * 48dp automotive touch targets, 0 FBO, 0 Material3, 0 StateFlow.value reads.
 */
@Composable
internal fun CustomizerSafetyCard(
    config: SafetyAlertsConfig,
    speedLimitPreset: SpeedLimitPreset,
    onUpdate: (SafetyAlertsConfig) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val safe = DriverAssistRules.sanitizeSafetyAlerts(config)
    val speedHint = if (speedLimitPreset == SpeedLimitPreset.OFF) {
        "Порог скорости выключен — выберите пресет выше"
    } else {
        "Мягкий сигнал при ≥${speedLimitPreset.limitKmh} км/ч (гистерезис 5 км/ч, пауза 30 с)"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SafetyCardShape)
            .border(1.dp, palette.cardBorder, SafetyCardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            LacettiText(
                text = "Звуковой ассистент безопасности",
                color = palette.textHero,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold
            )
            LacettiText(
                text = "Без перехвата аудиофокуса радио и музыки (STREAM_NOTIFICATION)",
                color = palette.textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        SafetyToggleRow(
            title = "Сигнал аварии двигателя (OBD)",
            subtitle = "Двойной сигнал при перегреве ОЖ ≥103°C или падении/перезаряде АКБ",
            enabled = safe.emergencyChimeEnabled,
            onToggle = { onUpdate(safe.copy(emergencyChimeEnabled = !safe.emergencyChimeEnabled)) }
        )

        SafetyToggleRow(
            title = "Звуковой сигнал превышения",
            subtitle = speedHint,
            enabled = safe.overspeedChimeEnabled,
            onToggle = { onUpdate(safe.copy(overspeedChimeEnabled = !safe.overspeedChimeEnabled)) }
        )

        SafetyToggleRow(
            title = "Скрывать правку виджетов в движении (≥10 км/ч)",
            subtitle = "Убирает «Виджеты» и кнопки слотов на скорости; Тема и кнопки вождения работают",
            enabled = safe.hideEditControlsWhileDriving,
            onToggle = {
                onUpdate(safe.copy(hideEditControlsWhileDriving = !safe.hideEditControlsWhileDriving))
            }
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LacettiText(
                text = "Напоминание об отдыхе на трассе (автосброс через 15 мин стоянки)",
                color = palette.textSecondary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for (minutes in SafetyAlertsConfig.ALLOWED_FATIGUE_MINUTES) {
                    val label = when (minutes) {
                        0 -> "Выкл"
                        120 -> "2 ч"
                        180 -> "3 ч"
                        else -> "${minutes / 60} ч"
                    }
                    val selected = safe.fatigueIntervalMinutes == minutes
                    SafetyOptionPill(
                        label = label,
                        selected = selected,
                        contentDesc = "Напоминание об отдыхе: $label",
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdate(safe.copy(fatigueIntervalMinutes = minutes)) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SafetyToggleRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            LacettiText(
                text = title,
                color = palette.textHero,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            LacettiText(
                text = subtitle,
                color = palette.textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        SafetyOptionPill(
            label = if (enabled) "Вкл" else "Выкл",
            selected = enabled,
            contentDesc = "$title: ${if (enabled) "включено" else "выключено"}",
            onClick = onToggle
        )
    }
}

@Composable
private fun SafetyOptionPill(
    label: String,
    selected: Boolean,
    contentDesc: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (selected) palette.accentSoft else palette.cardBg, SafetyPillShape)
            .border(1.dp, if (selected) palette.accent else palette.cardBorder, SafetyPillShape)
            .shapeClickable(
                shape = SafetyPillShape,
                role = Role.Switch,
                contentDescription = contentDesc,
                selected = selected,
                onClick = onClick
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(
            text = label,
            color = if (selected) palette.accentText else palette.textPrimary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}
