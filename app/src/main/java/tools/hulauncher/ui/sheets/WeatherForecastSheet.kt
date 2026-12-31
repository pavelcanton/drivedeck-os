package tools.hulauncher.ui.sheets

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tools.hulauncher.automotive.DailyWeatherForecast
import tools.hulauncher.automotive.WeatherCacheAgeBucket
import tools.hulauncher.automotive.WeatherForecastModel
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.CockpitVectorIcon
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.ScrollEdgeOverlay
import tools.hulauncher.ui.components.isValidScrollMaxValue
import tools.hulauncher.ui.components.rememberAccentSheenBrush
import tools.hulauncher.ui.components.resolveWeatherIcon
import tools.hulauncher.ui.components.resolveWeatherIconTint
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import tools.hulauncher.ui.theme.alignWeatherSheetNowEpochMs
import java.time.Instant
import java.time.ZoneId

private val WeatherSheetShape = RoundedCornerShape(22.dp)
private val WeatherRowShape = RoundedCornerShape(14.dp)
private val WeatherPillShape = RoundedCornerShape(11.dp)
private val WeatherBadgeShape = RoundedCornerShape(7.dp)

internal fun formatTempSigned(c: Int): String = if (c > 0) "+$c°" else "$c°"

/**
 * 5-day offline-cached Open-Meteo forecast modal with next-day Siberian black-ice outlook,
 * truthful cache-age badge, 48dp refresh CTA, and mandatory CC BY 4.0 attribution.
 */
@Composable
fun WeatherForecastSheet(
    weather: WeatherInfo?,
    dailyForecast: List<DailyWeatherForecast>,
    isRefreshing: Boolean,
    nowEpochMs: Long,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalLacettiPalette.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val scrollState = rememberScrollState()
    val updatedMs = weather?.updatedAtMs ?: 0L
    val effectiveNowMs = alignWeatherSheetNowEpochMs(nowEpochMs, updatedMs)
    val ageBucket = WeatherForecastModel.resolveCacheAgeBucket(updatedMs, effectiveNowMs, isRefreshing)
    val badgeRu = WeatherForecastModel.formatWidgetStatusBadgeRu(updatedMs, effectiveNowMs, isRefreshing)
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(ZoneId.systemDefault()).toLocalDate()
    val displayForecast = remember(dailyForecast, today) { WeatherForecastModel.relabelForDate(dailyForecast, today) }
    val iceOutlook = remember(displayForecast, today) { WeatherForecastModel.computeNextDayIceOutlook(displayForecast, today) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.modalScrim)
            .clickable(interactionSource = scrimInteraction, indication = null) { onClose() }
            .padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = NAVBAR_SAFE_BOTTOM_DP + 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.modalCardBg, WeatherSheetShape)
                .border(1.dp, palette.cardBorder, WeatherSheetShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.PARTLY_CLOUDY, tint = palette.warning, size = 20.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        LacettiText(
                            text = if (weather != null) "Прогноз на 5 дней • Сейчас ${formatTempSigned(weather.tempC)} (${weather.conditionRu})" else "Прогноз погоды на 5 дней",
                            color = palette.textHero,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            tabularNums = true
                        )
                        val statusColor = when {
                            isRefreshing -> palette.accentText
                            ageBucket == WeatherCacheAgeBucket.STALE || ageBucket == WeatherCacheAgeBucket.EXPIRED -> palette.warning
                            else -> palette.textSecondary
                        }
                        LacettiText(
                            text = "Актуальность: $badgeRu • ${WeatherInfo.ATTRIBUTION_TEXT}",
                            color = statusColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val refreshEnabled = !isRefreshing
                    val refreshFg = if (refreshEnabled) palette.accentText else palette.textMuted
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(if (refreshEnabled) palette.accentSoft else palette.cardBg, WeatherPillShape)
                            .border(1.dp, if (refreshEnabled) palette.accent else palette.cardBorder, WeatherPillShape)
                            .shapeClickable(WeatherPillShape, enabled = refreshEnabled, role = Role.Button, contentDescription = "Обновить прогноз погоды") {
                                onRefresh()
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.REFRESH, tint = refreshFg, size = 14.dp, strokeWidth = 2.dp)
                        LacettiText(if (isRefreshing) "Запрос…" else "Обновить", color = refreshFg, fontSize = 12.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    }
                    Row(
                        modifier = Modifier
                            .heightIn(min = CockpitMetrics.PRIMARY_TOUCH_MIN_DP)
                            .background(rememberAccentSheenBrush(palette), WeatherPillShape)
                            .border(1.dp, palette.accent, WeatherPillShape)
                            .shapeClickable(WeatherPillShape, role = Role.Button, contentDescription = "Закрыть прогноз погоды") { onClose() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CockpitVectorIcon(icon = CockpitIcon.CHECK, tint = palette.onAccent, size = 14.dp, strokeWidth = 2.dp)
                        LacettiText("Готово", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                    }
                }
            }

            if (displayForecast.isNotEmpty()) {
                val outlookColor = when (iceOutlook.risk) {
                    BlackIceRisk.HIGH -> palette.danger
                    BlackIceRisk.CAUTION -> palette.warning
                    BlackIceRisk.NONE -> palette.success
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(outlookColor.copy(alpha = if (palette.isNight) 0.16f else 0.12f), WeatherRowShape)
                        .border(1.dp, outlookColor.copy(alpha = 0.65f), WeatherRowShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(
                        icon = if (iceOutlook.risk == BlackIceRisk.NONE) CockpitIcon.CHECK else CockpitIcon.SNOWFLAKE,
                        tint = outlookColor,
                        size = 16.dp,
                        strokeWidth = 1.9.dp
                    )
                    LacettiText(
                        text = iceOutlook.summaryRu,
                        color = outlookColor,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        tabularNums = true
                    )
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (displayForecast.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(palette.cardElevated, WeatherRowShape)
                            .border(1.dp, palette.cardBorder, WeatherRowShape)
                            .padding(20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LacettiText(
                            text = "Офлайн-прогноз на 5 дней ещё не загружен. Нажмите «Обновить» при подключении к 4G/Wi-Fi.",
                            color = palette.textSecondary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                            .then(if (isValidScrollMaxValue(scrollState.maxValue)) Modifier.padding(end = 6.dp) else Modifier),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for (day in displayForecast) {
                            ForecastDayRow(day)
                        }
                    }
                    ScrollEdgeOverlay(
                        scrollState = scrollState,
                        fadeColor = palette.modalCardBg,
                        indicatorColor = palette.accentText,
                        modifier = Modifier.matchParentSize()
                    )
                }
            }
        }
    }
}

@Composable
private fun ForecastDayRow(day: DailyWeatherForecast) {
    val palette = LocalLacettiPalette.current
    val icon = resolveWeatherIcon(day.wmoCode, isNight = false)
    val iconTint = resolveWeatherIconTint(icon, palette)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CockpitMetrics.MODAL_ROW_MIN_DP)
            .background(palette.cardElevated, WeatherRowShape)
            .border(1.dp, palette.cardBorder, WeatherRowShape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.widthIn(min = 128.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CockpitVectorIcon(icon = icon, tint = iconTint, size = 22.dp, strokeWidth = 1.9.dp)
            Column {
                LacettiText(day.dayLabelRu, color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                LacettiText(day.isoDate, color = palette.textMuted, fontSize = 10.5.sp, maxLines = 1, tabularNums = true)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            LacettiText(
                text = "Осадки ${day.precipProbPct}% • Ветер ${day.windMaxKmh} км/ч",
                color = palette.textSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                tabularNums = true
            )
            if (day.blackIceRisk != BlackIceRisk.NONE) {
                val isHigh = day.blackIceRisk == BlackIceRisk.HIGH
                val riskColor = if (isHigh) palette.danger else palette.warning
                val badgeBg = if (palette.isNight && isHigh) Color(0xFF3A1219) else riskColor.copy(alpha = 0.16f)
                Row(
                    modifier = Modifier
                        .background(badgeBg, WeatherBadgeShape)
                        .border(1.dp, riskColor, WeatherBadgeShape)
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CockpitVectorIcon(icon = CockpitIcon.SNOWFLAKE, tint = riskColor, size = 12.dp, strokeWidth = 1.6.dp)
                    LacettiText(if (isHigh) "Гололёд" else "Скользко", color = riskColor, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                }
            }
            LacettiText(
                text = "${formatTempSigned(day.tempMinC)} … ${formatTempSigned(day.tempMaxC)}",
                color = palette.textHero,
                fontSize = 15.sp,
                fontWeight = FontWeight.Black,
                maxLines = 1,
                tabularNums = true
            )
        }
    }
}
