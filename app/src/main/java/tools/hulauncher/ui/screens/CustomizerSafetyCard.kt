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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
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
    onUpdate: (SafetyAlertsConfig) -> Unit,
    obdLiveEnabled: Boolean = true,
    onEnableObd: (() -> Unit)? = null,
    onSelectSpeedLimit: ((SpeedLimitPreset) -> Unit)? = null,
    driveLockActive: Boolean = false
) {
    val palette = LocalLacettiPalette.current
    val safe = DriverAssistRules.sanitizeSafetyAlerts(config)
    val speedHint = if (speedLimitPreset == SpeedLimitPreset.OFF) {
        "Порог скорости выключен — выберите пресет выше"
    } else {
        "Мягкий сигнал при ≥${speedLimitPreset.limitKmh} км/ч (повтор после −5 км/ч, пауза 30 с)"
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
                text = "Не прерывает радио и музыку, звучит мягко поверх навигации",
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
        if (safe.emergencyChimeEnabled && !obdLiveEnabled) {
            SafetyPrereqRow(
                message = "Для сигнала аварии требуется включить Живой OBD BLE",
                actionLabel = if (onEnableObd != null) "Вкл. OBD" else null,
                enabled = !driveLockActive,
                onAction = onEnableObd
            )
        }

        SafetyToggleRow(
            title = "Звуковой сигнал превышения",
            subtitle = speedHint,
            enabled = safe.overspeedChimeEnabled,
            onToggle = { onUpdate(safe.copy(overspeedChimeEnabled = !safe.overspeedChimeEnabled)) }
        )
        if (safe.overspeedChimeEnabled && speedLimitPreset == SpeedLimitPreset.OFF) {
            SafetyPrereqRow(
                message = "Выберите порог скорости, чтобы звуковой сигнал срабатывал",
                actionLabel = if (onSelectSpeedLimit != null) "Трасса 108" else null,
                onAction = onSelectSpeedLimit?.let { cb -> { cb(SpeedLimitPreset.HIGHWAY_108) } }
            )
        }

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
                modifier = Modifier.fillMaxWidth().selectableGroup(),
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
                        role = Role.RadioButton,
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdate(safe.copy(fatigueIntervalMinutes = minutes)) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SafetyPrereqRow(
    message: String,
    actionLabel: String?,
    enabled: Boolean = true,
    onAction: (() -> Unit)?
) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.warning.copy(alpha = if (palette.isNight) 0.16f else 0.12f), SafetyPillShape)
            .border(1.dp, palette.warning.copy(alpha = 0.65f), SafetyPillShape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        LacettiText(
            text = message,
            color = palette.warning,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                    .widthIn(min = 82.dp)
                    .background(palette.cardBg, SafetyPillShape)
                    .border(1.dp, if (enabled) palette.warning else palette.cardBorder, SafetyPillShape)
                    .shapeClickable(SafetyPillShape, enabled = enabled, role = Role.Button, contentDescription = actionLabel) { onAction() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(actionLabel, color = if (enabled) palette.warning else palette.textMuted, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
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
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .shapeClickable(
                shape = SafetyPillShape,
                role = Role.Switch,
                contentDescription = "$title: ${if (enabled) "включено" else "выключено"}",
                selected = enabled,
                onClick = onToggle
            )
            .padding(vertical = 2.dp),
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
        Box(
            modifier = Modifier
                .widthIn(min = 82.dp)
                .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                .background(if (enabled) palette.accent else palette.cardBg, SafetyPillShape)
                .border(1.dp, if (enabled) palette.accent else palette.interactiveControlBorder, SafetyPillShape)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            LacettiText(
                text = if (enabled) "Вкл" else "Выкл",
                color = if (enabled) palette.onAccent else palette.textPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SafetyOptionPill(
    label: String,
    selected: Boolean,
    contentDesc: String,
    role: Role = Role.Switch,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .widthIn(min = 82.dp)
            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
            .background(if (selected) palette.accentSoft else palette.cardBg, SafetyPillShape)
            .border(1.dp, if (selected) palette.accent else palette.interactiveControlBorder, SafetyPillShape)
            .shapeClickable(
                shape = SafetyPillShape,
                role = role,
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
