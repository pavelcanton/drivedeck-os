package tools.hulauncher.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.map.OSM_COPYRIGHT_URL
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

private const val OPEN_SOURCE_LICENSES_ASSET = "legal/OPEN_SOURCE_LICENSES.txt"
private const val MAX_LICENSES_BYTES = 131_072
private const val FALLBACK_LICENSES_SUMMARY =
    "DriveDeck OS (MIT License). Open-source dependencies: AndroidX, Jetpack Compose, Kotlin, " +
        "kotlinx.coroutines (Apache License, Version 2.0). Map data: © OpenStreetMap contributors " +
        "(ODbL, $OSM_COPYRIGHT_URL). ${WeatherInfo.ATTRIBUTION_FULL}. ${WeatherInfo.COMMERCIAL_USE_NOTICE}"

private val LicensesCardShape = RoundedCornerShape(14.dp)
private val LicensesPillShape = RoundedCornerShape(10.dp)
private val LicensesTextShape = RoundedCornerShape(10.dp)

internal fun loadOpenSourceLicensesText(openAsset: (String) -> InputStream): String = runCatching {
    openAsset(OPEN_SOURCE_LICENSES_ASSET).use { stream ->
        val out = ByteArrayOutputStream(16_384)
        val buf = ByteArray(4_096)
        var total = 0
        while (total < MAX_LICENSES_BYTES) {
            val toRead = minOf(buf.size, MAX_LICENSES_BYTES - total)
            val n = stream.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        val text = out.toString(StandardCharsets.UTF_8.name()).trim()
        text.ifEmpty { FALLBACK_LICENSES_SUMMARY }
    }
}.getOrDefault(FALLBACK_LICENSES_SUMMARY)

@Composable
internal fun CustomizerLicensesCard() {
    val palette = LocalLacettiPalette.current
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var licenseText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(expanded) {
        if (expanded && licenseText == null) {
            val appCtx = context.applicationContext
            licenseText = withContext(Dispatchers.IO) {
                loadOpenSourceLicensesText { path -> appCtx.assets.open(path) }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, LicensesCardShape)
            .border(1.dp, palette.cardBorder, LicensesCardShape)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                LacettiText(
                    text = "Лицензии и атрибуция",
                    color = palette.textHero,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(2.dp))
                LacettiText(
                    text = "MIT, Apache 2.0, OpenStreetMap ODbL, ${WeatherInfo.ATTRIBUTION_TEXT}",
                    color = palette.textSecondary,
                    fontSize = 11.sp
                )
            }
            Spacer(Modifier.width(10.dp))
            Row(
                modifier = Modifier
                    .heightIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                    .widthIn(min = CockpitMetrics.HEADER_CHIP_MIN_DP)
                    .background(if (expanded) palette.accentSoft else palette.cardBg, LicensesPillShape)
                    .border(
                        if (expanded) 1.5.dp else 1.dp,
                        if (expanded) palette.accent else palette.interactiveControlBorder,
                        LicensesPillShape
                    )
                    .shapeClickable(
                        LicensesPillShape,
                        role = Role.Button,
                        contentDescription = if (expanded) "Скрыть тексты лицензий" else "Показать тексты лицензий",
                        selected = expanded
                    ) { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText(
                    text = if (expanded) "Скрыть" else "Открыть",
                    color = if (expanded) palette.accentText else palette.textPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (expanded) {
            Spacer(Modifier.height(10.dp))
            val textScroll = rememberScrollState()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 260.dp)
                    .background(palette.cardBg, LicensesTextShape)
                    .border(1.dp, palette.cardBorder, LicensesTextShape)
                    .verticalScroll(textScroll)
                    .padding(10.dp)
            ) {
                LacettiText(
                    text = licenseText ?: "Загрузка лицензий...",
                    color = palette.textSecondary,
                    fontSize = 10.sp
                )
            }
        }
    }
}
