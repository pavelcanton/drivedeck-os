package tools.hulauncher.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.*
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.LacettiText
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.shapeClickable
import tools.hulauncher.ui.theme.LocalLacettiPalette

private val SysRowShape = RoundedCornerShape(14.dp)
private val SysBadgeShape = RoundedCornerShape(11.dp)
private val SysPillShape = RoundedCornerShape(10.dp)

private val RADIO_LABEL_PRESETS = listOf(
    "", "Музыка", "Рок", "Поп", "Шансон", "Ретро", "Новости", "Юмор", "Драйв", "Трасса"
)

/** Narrow sealed intent contract for Tab 2 (Maintenance, Brightness, FM Labels, OBD BLE, and Maps). */
@Immutable
sealed interface SystemTabAction {
    data object OpenNotifAccess : SystemTabAction
    data object OpenSettings : SystemTabAction
    data object OpenDsp : SystemTabAction
    data object EnsureTileCountLoaded : SystemTabAction
    data class SetServiceIntervalHours(val hours: Int) : SystemTabAction
    data class AdjustOdometerKm(val deltaKm: Double) : SystemTabAction
    data class SetExactOdometerKm(val km: Double) : SystemTabAction
    data class AdjustServiceDoneKm(val deltaKm: Double) : SystemTabAction
    data class MarkMaintenanceDone(val kind: MaintenanceItemKind) : SystemTabAction
    data class SetMaintenanceIntervalKm(val kind: MaintenanceItemKind, val km: Int) : SystemTabAction
    data class SetMaintenanceDoneKm(val kind: MaintenanceItemKind, val km: Double) : SystemTabAction
    data class SetOsagoExpiryEpochDay(val epochDay: Long) : SystemTabAction
    data class SelectSpeedLimit(val preset: SpeedLimitPreset) : SystemTabAction
    data class SelectAutoLaunch(val target: AutoLaunchTarget) : SystemTabAction
    data class ToggleObdLive(val enabled: Boolean) : SystemTabAction
    data class ToggleWarmupChime(val enabled: Boolean) : SystemTabAction
    data class UpdateAutoBrightness(val config: AutoBrightnessConfig) : SystemTabAction
    data object OpenWriteSettingsPermission : SystemTabAction
    data class SetRadioCustomLabel(val freqTenths: Int, val label: String) : SystemTabAction
    data class SetVehicleName(val name: String) : SystemTabAction
}

@Immutable
private data class GnssInfoSlice(
    val used: Int,
    val visible: Int,
    val hasFix: Boolean,
    val accuracyInt: Int
)

@Composable
internal fun SystemAndMapsTab(
    prefs: LauncherPrefs,
    telemetryFlow: StateFlow<TelemetryState>,
    mediaFlow: StateFlow<MediaState>,
    radioFlow: StateFlow<RadioState>,
    obdFlow: StateFlow<ObdLiveState>,
    tileStatusFlow: StateFlow<TileEngineStatus>,
    canWriteSystemBrightness: Boolean,
    onAction: (SystemTabAction) -> Unit,
    onOpenKeypad: (NumericKeypadSpec, (Int) -> Unit) -> Unit,
    onOpenDateKeypad: (NumericKeypadSpec, (Long) -> Unit) -> Unit,
    onRunBackup: suspend (BackupOp) -> String,
    modifier: Modifier = Modifier
) {
    LaunchedEffect(Unit) {
        onAction(SystemTabAction.EnsureTileCountLoaded)
    }

    // Each live StateFlow is collected inside its own leaf card/row so 1 Hz GPS updates
    // never recompose Backup, Driver Assist, Auto-Brightness, FM Labels, Maps, or OBD controls.
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        VehicleNameSettingsCard(
            vehicleName = prefs.vehicleName,
            onSave = { onAction(SystemTabAction.SetVehicleName(it)) }
        )

        CustomizerMaintenanceCard(
            config = prefs.maintenanceConfig,
            telemetryFlow = telemetryFlow,
            onAction = { mAction -> onAction(mapMaintenanceAction(mAction)) },
            onOpenKeypad = onOpenKeypad,
            onOpenDateKeypad = onOpenDateKeypad,
            vehicleName = prefs.vehicleName
        )

        AutoBrightnessSettingsCard(
            config = prefs.autoBrightness,
            canWriteSystemBrightness = canWriteSystemBrightness,
            onUpdate = { onAction(SystemTabAction.UpdateAutoBrightness(it)) },
            onOpenPermission = { onAction(SystemTabAction.OpenWriteSettingsPermission) }
        )

        ObdLiveSettingsCard(
            obdEnabled = prefs.obdLiveEnabled,
            warmupChimeEnabled = prefs.warmupChimeEnabled,
            obdFlow = obdFlow,
            onToggleObd = { onAction(SystemTabAction.ToggleObdLive(it)) },
            onToggleWarmupChime = { onAction(SystemTabAction.ToggleWarmupChime(it)) }
        )

        RadioPresetLabelsCard(
            radioFlow = radioFlow,
            customLabels = prefs.radioCustomLabels,
            onSetCustomLabel = { tenths, label ->
                onAction(SystemTabAction.SetRadioCustomLabel(tenths, label))
            }
        )

        DriverAssistSettingsCard(
            speedLimitPreset = prefs.speedLimitPreset,
            autoLaunchTarget = prefs.autoLaunchTarget,
            onAction = onAction
        )

        BackupSettingsCard(onRunBackup = onRunBackup)

        MapsInfoRowLeaf(tileStatusFlow = tileStatusFlow)

        NotifInfoRowLeaf(
            mediaFlow = mediaFlow,
            onOpenNotifAccess = { onAction(SystemTabAction.OpenNotifAccess) }
        )

        GnssInfoRowLeaf(
            telemetryFlow = telemetryFlow,
            onOpenSettings = { onAction(SystemTabAction.OpenSettings) }
        )

        SystemInfoRow(
            title = "Аудио DSP и Эквалайзер",
            detail = "Быстрый переход к штатному процессору звука XYAuto / YT5760B",
            actionLabel = "Открыть DSP →",
            onAction = { onAction(SystemTabAction.OpenDsp) }
        )
    }
}

private fun mapMaintenanceAction(action: MaintenanceCardAction): SystemTabAction = when (action) {
    is MaintenanceCardAction.AdjustOdometerKm -> SystemTabAction.AdjustOdometerKm(action.deltaKm)
    is MaintenanceCardAction.SetExactOdometerKm -> SystemTabAction.SetExactOdometerKm(action.km)
    is MaintenanceCardAction.MarkDone -> SystemTabAction.MarkMaintenanceDone(action.kind)
    is MaintenanceCardAction.SetIntervalKm -> SystemTabAction.SetMaintenanceIntervalKm(action.kind, action.km)
    is MaintenanceCardAction.SetDoneKm -> SystemTabAction.SetMaintenanceDoneKm(action.kind, action.km)
    is MaintenanceCardAction.AdjustOilDoneKm -> SystemTabAction.AdjustServiceDoneKm(action.deltaKm)
    is MaintenanceCardAction.SetOilIntervalHours -> SystemTabAction.SetServiceIntervalHours(action.hours)
    is MaintenanceCardAction.SetOsagoExpiryEpochDay -> SystemTabAction.SetOsagoExpiryEpochDay(action.epochDay)
}

@Composable
private fun VehicleNameSettingsCard(vehicleName: String, onSave: (String) -> Unit) {
    val palette = LocalLacettiPalette.current
    val focusManager = LocalFocusManager.current
    var draft by remember(vehicleName) { mutableStateOf(vehicleName) }
    val dirty = LauncherPrefs.sanitizeVehicleName(draft) != vehicleName

    fun commit() {
        val clean = LauncherPrefs.sanitizeVehicleName(draft)
        draft = clean
        if (clean != vehicleName) onSave(clean)
        focusManager.clearFocus()
    }

    fun clearToNeutral() {
        draft = ""
        if (vehicleName.isNotEmpty()) onSave("")
        focusManager.clearFocus()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, palette.cardBorder, SysRowShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        LacettiText(
            text = if (vehicleName.isNotEmpty()) "Название авто: $vehicleName" else "Название авто (нейтральный режим DriveDeck OS)",
            color = palette.textHero,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = draft,
                onValueChange = { raw ->
                    draft = raw.replace('\n', ' ').replace('\r', ' ').take(LauncherPrefs.MAX_VEHICLE_NAME_LEN)
                },
                singleLine = true,
                textStyle = TextStyle(color = palette.textHero, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                cursorBrush = SolidColor(palette.accentText),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { commit() }),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 42.dp)
                    .background(palette.cardBg, SysPillShape)
                    .border(1.dp, if (dirty) palette.accent else palette.cardBorder, SysPillShape),
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 42.dp)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (draft.isEmpty()) {
                            LacettiText(
                                text = "Название авто (напр. Lacetti) — пусто = нейтрально",
                                color = palette.textSecondary,
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        innerTextField()
                    }
                }
            )
            SysPill("Применить", selected = dirty) { commit() }
            SysPill("✕", selected = false, modifier = Modifier.widthIn(min = 42.dp)) { clearToNeutral() }
        }
    }
}

@Composable
private fun AutoBrightnessSettingsCard(
    config: AutoBrightnessConfig,
    canWriteSystemBrightness: Boolean,
    onUpdate: (AutoBrightnessConfig) -> Unit,
    onOpenPermission: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val safe = DriverAssistRules.sanitizeAutoBrightness(config)
    val permDetail = if (canWriteSystemBrightness) {
        "Режим: Системная ✓ • День ${safe.dayPercent}% / Ночь ${safe.nightPercent}%"
    } else {
        "Режим: Только лаунчер • День ${safe.dayPercent}% / Ночь ${safe.nightPercent}%"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, palette.cardBorder, SysRowShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                LacettiText("Авто-яркость (День / Ночь)", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                LacettiText(permDetail, color = palette.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!canWriteSystemBrightness) {
                    SysPill("Разрешить системную →", selected = false, onClick = onOpenPermission)
                }
                SysPill(if (safe.enabled) "ВКЛ" else "ВЫКЛ", selected = safe.enabled) {
                    onUpdate(safe.copy(enabled = !safe.enabled))
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText("☀ День:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (pct in AutoBrightnessConfig.DAY_PRESETS) {
                SysPill("$pct%", safe.dayPercent == pct) { onUpdate(safe.copy(dayPercent = pct)) }
            }
            Spacer(Modifier.width(8.dp))
            LacettiText("🌙 Ночь:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (pct in AutoBrightnessConfig.NIGHT_PRESETS) {
                SysPill("$pct%", safe.nightPercent == pct) { onUpdate(safe.copy(nightPercent = pct)) }
            }
        }
    }
}

@Composable
private fun ObdLiveSettingsCard(
    obdEnabled: Boolean,
    warmupChimeEnabled: Boolean,
    obdFlow: StateFlow<ObdLiveState>,
    onToggleObd: (Boolean) -> Unit,
    onToggleWarmupChime: (Boolean) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val obd by obdFlow.collectAsStateWithLifecycle()
    val devSuffix = if (obd.deviceName.isNotBlank()) " (${obd.deviceName})" else ""
    val metricsSuffix = if (obd.hasLiveReadings) {
        val parts = buildList {
            obd.coolantText?.let { add("ОЖ $it") }
            obd.batteryText?.let { add("АКБ $it") }
            obd.rpmText?.let { add(it) }
            obd.intakeText?.let { add("Впуск $it") }
            val dtcs = obd.dtcCount ?: 0
            if (obd.milOn == true || dtcs > 0) add("CHECK: $dtcs")
        }
        if (parts.isNotEmpty()) " • ${parts.joinToString(" • ")}" else ""
    } else {
        ""
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, palette.cardBorder, SysRowShape)
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            LacettiText("Живой OBD BLE (ELM327: ОЖ / АКБ / об / Впуск)", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            LacettiText(
                text = "Статус: ${obd.status.labelRu}$devSuffix$metricsSuffix • При открытии Car Scanner адаптер освобождается",
                color = palette.textSecondary,
                fontSize = 11.sp
            )
        }
        Spacer(Modifier.width(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            SysPill(
                label = "Сигнал прогрева (50°C): ${if (warmupChimeEnabled) "ВКЛ" else "ВЫКЛ"}",
                selected = warmupChimeEnabled
            ) { onToggleWarmupChime(!warmupChimeEnabled) }
            SysPill(if (obdEnabled) "ВКЛ" else "ВЫКЛ", selected = obdEnabled) { onToggleObd(!obdEnabled) }
        }
    }
}

@Composable
private fun RadioPresetLabelsCard(
    radioFlow: StateFlow<RadioState>,
    customLabels: Map<Int, String>,
    onSetCustomLabel: (Int, String) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val presetsFlow = remember(radioFlow) { radioFlow.map { it.presetsTenths }.distinctUntilChanged() }
    val initialPresets = remember(radioFlow) { radioFlow.value.presetsTenths }
    val presets by presetsFlow.collectAsStateWithLifecycle(initialValue = initialPresets)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, palette.cardBorder, SysRowShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column {
            LacettiText("Подписи FM-пресетов (Кемерово + свои)", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            LacettiText("Нажмите пресет для смены короткой подписи (Авто = справочник Кемерово)", color = palette.textSecondary, fontSize = 11.sp)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            presets.forEachIndexed { idx, tenths ->
                key(idx, tenths) {
                    val freq = FmRadioPresets.formatTenths(tenths)
                    val resolved = KemerovoFmDirectory.resolveChipLabel(tenths, customLabels) ?: "Авто"
                    val hasOverride = !customLabels[tenths].isNullOrBlank()
                    SysPill(
                        label = "$freq • $resolved",
                        selected = hasOverride,
                        modifier = Modifier.weight(1f)
                    ) {
                        val currentCustom = customLabels[tenths].orEmpty()
                        val currentIdx = RADIO_LABEL_PRESETS.indexOf(currentCustom)
                        val nextLabel = RADIO_LABEL_PRESETS[(currentIdx + 1) % RADIO_LABEL_PRESETS.size]
                        onSetCustomLabel(tenths, nextLabel)
                    }
                }
            }
        }
    }
}

@Composable
private fun DriverAssistSettingsCard(
    speedLimitPreset: SpeedLimitPreset,
    autoLaunchTarget: AutoLaunchTarget,
    onAction: (SystemTabAction) -> Unit
) {
    val palette = LocalLacettiPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, palette.cardBorder, SysRowShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        LacettiText("Порог спидометра и Автостарт при запуске ГУ", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            LacettiText("Порог скорости:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (preset in SpeedLimitPreset.entries) {
                SysPill(preset.labelRu, speedLimitPreset == preset) { onAction(SystemTabAction.SelectSpeedLimit(preset)) }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            LacettiText("Автостарт (2.5с):", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (target in AutoLaunchTarget.entries) {
                SysPill(target.labelRu, autoLaunchTarget == target) { onAction(SystemTabAction.SelectAutoLaunch(target)) }
            }
        }
    }
}

@Composable
private fun BackupSettingsCard(onRunBackup: suspend (BackupOp) -> String) {
    val palette = LocalLacettiPalette.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var statusText by remember { mutableStateOf("Файл: /sdcard/hulauncher/backup.json (скин, цвета, виджеты, FM-пресеты, ТО, яркость)") }
    var restoreHint by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(restoreHint) {
        if (restoreHint != null) {
            delay(1_800L)
            restoreHint = null
        }
    }

    fun trigger(op: BackupOp) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                statusText = onRunBackup(op)
            } finally {
                busy = false
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, palette.cardBorder, SysRowShape)
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            LacettiText("Резервная копия настроек (backup.json)", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            LacettiText(statusText, color = palette.textSecondary, fontSize = 11.sp)
        }
        Spacer(Modifier.width(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            SysPill(if (busy) "..." else "Сохранить", selected = true) { trigger(BackupOp.EXPORT) }
            Box(
                modifier = Modifier
                    .heightIn(min = 42.dp)
                    .background(palette.cardBg, SysPillShape)
                    .border(1.dp, palette.cardBorder, SysPillShape)
                    .shapeClickable(
                        shape = SysPillShape,
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            restoreHint = null
                            trigger(BackupOp.IMPORT)
                        },
                        onClick = { restoreHint = "Удерживайте 1 сек" }
                    )
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(restoreHint ?: "Восстановить (удерж.)", color = palette.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun MapsInfoRowLeaf(tileStatusFlow: StateFlow<TileEngineStatus>) {
    val tileStatus by tileStatusFlow.collectAsStateWithLifecycle()
    val embeddedDesc = if (tileStatus.embeddedReady) {
        if (tileStatus.embeddedTileCount > 0) "готова (${tileStatus.embeddedTileCount} тайлов)" else "готова"
    } else {
        "распаковка..."
    }
    SystemInfoRow(
        title = "Движок карт Сибири (Native 3D Canvas)",
        detail = "Встроенная база z6–z16: $embeddedDesc • Внешняя MBTiles SD: ${if (tileStatus.hasExternalMbtiles) "подключена" else "нет"} • Докачано по 4G: ${tileStatus.downloadedSessionTiles}",
        actionLabel = "Слой: ${tileStatus.lastTier.labelRu}",
        onAction = null
    )
}

@Composable
private fun NotifInfoRowLeaf(mediaFlow: StateFlow<MediaState>, onOpenNotifAccess: () -> Unit) {
    val connectedFlow = remember(mediaFlow) { mediaFlow.map { it.listenerConnected }.distinctUntilChanged() }
    val initialConnected = remember(mediaFlow) { mediaFlow.value.listenerConnected }
    val listenerConnected by connectedFlow.collectAsStateWithLifecycle(initialValue = initialConnected)
    SystemInfoRow(
        title = "Доступ к уведомлениям (Яндекс Навигатор HUD + Обложки треков)",
        detail = if (listenerConnected) "Активен: подсказки манёвров и обложки Яндекс Музыки работают" else "Не выдан: разрешите доступ в настройках Android для отображения поворотов и обложек",
        actionLabel = if (listenerConnected) "Активен ✓" else "Выдать доступ →",
        onAction = onOpenNotifAccess
    )
}

@Composable
private fun GnssInfoRowLeaf(telemetryFlow: StateFlow<TelemetryState>, onOpenSettings: () -> Unit) {
    val gnssFlow = remember(telemetryFlow) {
        telemetryFlow.map { t ->
            GnssInfoSlice(t.satellitesUsed, t.satellitesVisible, t.hasFix, if (t.accuracyMeters < 500f) t.accuracyMeters.toInt() else -1)
        }.distinctUntilChanged()
    }
    val initialGnss = remember(telemetryFlow) {
        val t = telemetryFlow.value
        GnssInfoSlice(t.satellitesUsed, t.satellitesVisible, t.hasFix, if (t.accuracyMeters < 500f) t.accuracyMeters.toInt() else -1)
    }
    val gnss by gnssFlow.collectAsStateWithLifecycle(initialValue = initialGnss)
    SystemInfoRow(
        title = "GPS / GNSS Телеметрия",
        detail = "Спутники: ${gnss.used}/${gnss.visible} • Фикс: ${if (gnss.hasFix) "есть" else "поиск"} • Точность: ${if (gnss.accuracyInt >= 0) "${gnss.accuracyInt} м" else "—"}",
        actionLabel = "Настройки ГУ →",
        onAction = onOpenSettings
    )
}

@Composable
private fun SystemInfoRow(title: String, detail: String, actionLabel: String, selected: Boolean = true, onAction: (() -> Unit)?) {
    val palette = LocalLacettiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, palette.cardBorder, SysRowShape)
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            LacettiText(title, color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            LacettiText(detail, color = palette.textSecondary, fontSize = 11.sp)
        }
        Spacer(Modifier.width(10.dp))
        if (onAction != null) {
            SysPill(actionLabel, selected = selected, onClick = onAction)
        } else {
            Box(
                modifier = Modifier
                    .background(palette.accentSoft, SysBadgeShape)
                    .border(1.dp, palette.accent.copy(alpha = 0.45f), SysBadgeShape)
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                LacettiText(actionLabel, color = palette.accentText, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SysPill(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val palette = LocalLacettiPalette.current
    Box(
        modifier = modifier
            .heightIn(min = 42.dp)
            .widthIn(min = 42.dp)
            .background(if (selected) palette.accent else palette.cardBg, SysPillShape)
            .border(1.dp, if (selected) palette.accent else palette.cardBorder, SysPillShape)
            .shapeClickable(SysPillShape) { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        LacettiText(label, color = if (selected) palette.onAccent else palette.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
