package tools.hulauncher.ui.screens

import android.app.ActivityManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.*
import tools.hulauncher.service.*
import tools.hulauncher.ui.components.*
import tools.hulauncher.ui.sheets.ContextualGestureHintsCard
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.LocalLacettiPalette
import kotlin.math.roundToInt

private val SysRowShape = RoundedCornerShape(14.dp)
private val SysBadgeShape = RoundedCornerShape(11.dp)
private val EMPTY_OBD_DENIED_FLOW: StateFlow<Boolean> = MutableStateFlow(false)
private val EMPTY_SYS_BACKUP_UNDO_FLOW: StateFlow<Long> = MutableStateFlow(0L)

private val RADIO_LABEL_PRESETS = listOf(
    "", "Музыка", "Рок", "Поп", "Шансон", "Ретро", "Новости", "Юмор", "Драйв", "Трасса"
)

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
    data class RestoreMaintenanceConfig(val previousConfig: MaintenanceConfig) : SystemTabAction
    data class SetMaintenanceIntervalKm(val kind: MaintenanceItemKind, val km: Int) : SystemTabAction
    data class SetMaintenanceDoneKm(val kind: MaintenanceItemKind, val km: Double) : SystemTabAction
    data class SetOsagoExpiryEpochDay(val epochDay: Long) : SystemTabAction
    data class SelectSpeedLimit(val preset: SpeedLimitPreset) : SystemTabAction
    data class SelectAutoLaunch(val target: AutoLaunchTarget) : SystemTabAction
    data class ToggleObdLive(val enabled: Boolean) : SystemTabAction
    data object RequestObdBluetoothPermission : SystemTabAction
    data class ToggleWarmupChime(val enabled: Boolean) : SystemTabAction
    data class UpdateAutoBrightness(val config: AutoBrightnessConfig) : SystemTabAction
    data object OpenWriteSettingsPermission : SystemTabAction
    data class SetRadioCustomLabel(val freqTenths: Int, val label: String) : SystemTabAction
    data class SetVehicleName(val name: String) : SystemTabAction
    data class UpdateSafetyAlerts(val config: SafetyAlertsConfig) : SystemTabAction
    data object RescanExternalMaps : SystemTabAction
    data class OpenTier2Sheet(val sheet: Tier2SheetKind) : SystemTabAction
    data object OpenBluetoothSettings : SystemTabAction
    data object OpenSavedPlaces : SystemTabAction
}

@Immutable
internal data class GnssInfoSlice(
    val used: Int,
    val visible: Int,
    val hasFix: Boolean,
    val accuracyInt: Int
)

@Immutable
private data class ObdSettingsSlice(
    val status: ObdConnectionStatus,
    val deviceName: String,
    val hasLiveReadings: Boolean,
    val coolantText: String?,
    val batteryText: String?,
    val rpmText: String?,
    val intakeText: String?,
    val milOn: Boolean?,
    val dtcCount: Int?,
    val diagReason: ObdDiagReason = ObdDiagReason.NONE,
    val lastGattStatus: Int = 0
)

private fun ObdLiveState.toObdSettingsSlice(): ObdSettingsSlice = ObdSettingsSlice(
    status = status,
    deviceName = deviceName,
    hasLiveReadings = hasLiveReadings,
    coolantText = coolantText,
    batteryText = batteryText,
    rpmText = rpmText,
    intakeText = intakeText,
    milOn = milOn,
    dtcCount = dtcCount,
    diagReason = diagReason,
    lastGattStatus = lastGattStatus
)

internal fun TelemetryState.toGnssInfoSlice(): GnssInfoSlice = GnssInfoSlice(
    used = satellitesUsed,
    visible = satellitesVisible,
    hasFix = hasFix,
    accuracyInt = if (hasFix && accuracyMeters.isFinite() && accuracyMeters > 0f && accuracyMeters < 500f) {
        accuracyMeters.roundToInt().coerceAtLeast(1)
    } else {
        -1
    }
)

internal fun formatObdSettingsMilLabel(milOn: Boolean?, dtcCount: Int?): String? {
    val dtcs = dtcCount ?: 0
    return when {
        dtcs > 0 -> "CHECK: $dtcs"
        milOn == true -> "CHECK"
        else -> null
    }
}

@Immutable
internal data class ObdSettingsStatusPresentation(
    val detailText: String,
    val isPermissionDenied: Boolean,
    val showPermissionAction: Boolean,
    val actionLabelRu: String?,
    val showBluetoothSettingsAction: Boolean = false
)

internal fun resolveObdSettingsStatusPresentation(
    obdEnabled: Boolean, permissionDenied: Boolean, status: ObdConnectionStatus, deviceName: String, metricsSuffix: String
): ObdSettingsStatusPresentation = resolveObdSettingsStatusPresentation(
    obdEnabled, permissionDenied, status, deviceName, metricsSuffix, ObdDiagReason.NONE, 0
)

internal fun resolveObdSettingsStatusPresentation(
    obdEnabled: Boolean, permissionDenied: Boolean, status: ObdConnectionStatus,
    deviceName: String, metricsSuffix: String, diagReason: ObdDiagReason, lastGattStatus: Int
): ObdSettingsStatusPresentation {
    if (obdEnabled && permissionDenied) {
        return ObdSettingsStatusPresentation(
            "Нет разрешения Bluetooth (Устройства поблизости) • Нажмите «Разрешить BT» для запуска ELM327",
            isPermissionDenied = true, showPermissionAction = true, actionLabelRu = "Разрешить BT"
        )
    }
    val devSuffix = if (deviceName.isNotBlank()) " ($deviceName)" else ""
    val diagPart = if (obdEnabled && status != ObdConnectionStatus.CONNECTED && diagReason != ObdDiagReason.NONE) {
        val gatt = if (lastGattStatus != 0) " (GATT $lastGattStatus)" else ""
        " • ${diagReason.causeRu}$gatt"
    } else ""
    val showBtCta = obdEnabled && status != ObdConnectionStatus.CONNECTED && diagReason.showBluetoothSettings
    return ObdSettingsStatusPresentation(
        "Статус: ${status.labelRu}$devSuffix$diagPart$metricsSuffix • При открытии Car Scanner адаптер освобождается",
        isPermissionDenied = false, showPermissionAction = false, actionLabelRu = null, showBluetoothSettingsAction = showBtCta
    )
}

internal fun resolveValidEditingPreset(
    editingTenths: Int?,
    presets: List<Int>,
    driveLockActive: Boolean
): Int? = if (driveLockActive || editingTenths == null || editingTenths !in presets) null else editingTenths

@Immutable
internal data class NotifAccessRowPresentation(
    val detail: String,
    val actionLabel: String,
    val actionEnabled: Boolean,
    val trailingIcon: CockpitIcon?
)

internal fun resolveNotifAccessRowPresentation(
    listenerConnected: Boolean,
    isLowRamDevice: Boolean
): NotifAccessRowPresentation = when {
    listenerConnected -> NotifAccessRowPresentation(
        detail = "Активен: подсказки манёвров и обложки Яндекс Музыки работают",
        actionLabel = "Активен",
        actionEnabled = false,
        trailingIcon = CockpitIcon.CHECK
    )
    isLowRamDevice -> NotifAccessRowPresentation(
        detail = "Android Go / low_ram ограничивает системный экран. Работает BT/AVRCP, или выдайте доступ через ADB",
        actionLabel = "Через ADB",
        actionEnabled = false,
        trailingIcon = null
    )
    else -> NotifAccessRowPresentation(
        detail = "Не выдан: разрешите доступ в настройках Android для отображения поворотов и обложек",
        actionLabel = "Выдать доступ",
        actionEnabled = true,
        trailingIcon = CockpitIcon.CHEVRON_RIGHT
    )
}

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
    modifier: Modifier = Modifier,
    backupRestoreEpoch: Int = 0,
    onBackupRestored: () -> Unit = {},
    driveLockActive: Boolean = false,
    obdPermissionDeniedFlow: StateFlow<Boolean> = EMPTY_OBD_DENIED_FLOW,
    onUndoBackupRestore: (suspend () -> String)? = null,
    onDriveLockBlocked: () -> Unit = {},
    onHasPreviousBackup: () -> Boolean = { false },
    onRestorePreviousBackup: (suspend () -> String)? = null,
    backupUndoExpiresAtMonoFlow: StateFlow<Long> = EMPTY_SYS_BACKUP_UNDO_FLOW,
    remainingBackupUndoMs: () -> Long = { 0L }
) {
    val palette = LocalLacettiPalette.current
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) { onAction(SystemTabAction.EnsureTileCountLoaded) }

    Box(modifier = modifier) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(end = 6.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "cockpit_tools") { CockpitToolsQuickCard(
                driveLockActive = driveLockActive,
                onOpenSheet = { sheet -> onAction(SystemTabAction.OpenTier2Sheet(sheet)) },
                onOpenSavedPlaces = { onAction(SystemTabAction.OpenSavedPlaces) }
            ) }
            item(key = "vehicle_name") { VehicleNameSettingsCard(
                vehicleName = prefs.vehicleName,
                onSave = { onAction(SystemTabAction.SetVehicleName(it)) },
                backupRestoreEpoch = backupRestoreEpoch,
                driveLockActive = driveLockActive
            ) }
            item(key = "maintenance") { CustomizerMaintenanceCard(
                config = prefs.maintenanceConfig,
                telemetryFlow = telemetryFlow,
                onAction = { mAction -> onAction(mapMaintenanceAction(mAction)) },
                onOpenKeypad = onOpenKeypad,
                onOpenDateKeypad = onOpenDateKeypad,
                vehicleName = prefs.vehicleName,
                driveLockActive = driveLockActive,
                onDriveLockBlocked = onDriveLockBlocked
            ) }
            item(key = "auto_brightness") { AutoBrightnessSettingsCard(
                config = prefs.autoBrightness,
                canWriteSystemBrightness = canWriteSystemBrightness,
                driveLockActive = driveLockActive,
                onUpdate = { onAction(SystemTabAction.UpdateAutoBrightness(it)) },
                onOpenPermission = { onAction(SystemTabAction.OpenWriteSettingsPermission) }
            ) }
            item(key = "obd_live") { ObdLiveSettingsCard(
                obdEnabled = prefs.obdLiveEnabled,
                warmupChimeEnabled = prefs.warmupChimeEnabled,
                obdFlow = obdFlow,
                obdPermissionDeniedFlow = obdPermissionDeniedFlow,
                driveLockActive = driveLockActive,
                onToggleObd = { onAction(SystemTabAction.ToggleObdLive(it)) },
                onToggleWarmupChime = { onAction(SystemTabAction.ToggleWarmupChime(it)) },
                onRequestPermission = { onAction(SystemTabAction.RequestObdBluetoothPermission) },
                onOpenBluetoothSettings = { onAction(SystemTabAction.OpenBluetoothSettings) }
            ) }
            item(key = "radio_labels") { RadioPresetLabelsCard(
                radioFlow = radioFlow,
                customLabels = prefs.radioCustomLabels,
                driveLockActive = driveLockActive,
                onSetCustomLabel = { tenths, label -> onAction(SystemTabAction.SetRadioCustomLabel(tenths, label)) }
            ) }
            item(key = "driver_assist") { DriverAssistSettingsCard(
                speedLimitPreset = prefs.speedLimitPreset,
                autoLaunchTarget = prefs.autoLaunchTarget,
                driveLockActive = driveLockActive,
                onAction = onAction
            ) }
            item(key = "safety_alerts") { CustomizerSafetyCard(
                config = prefs.safetyAlerts,
                speedLimitPreset = prefs.speedLimitPreset,
                onUpdate = { onAction(SystemTabAction.UpdateSafetyAlerts(it)) },
                obdLiveEnabled = prefs.obdLiveEnabled,
                onEnableObd = { onAction(SystemTabAction.ToggleObdLive(true)) },
                onSelectSpeedLimit = { onAction(SystemTabAction.SelectSpeedLimit(it)) },
                driveLockActive = driveLockActive
            ) }
            item(key = "backup") { BackupSettingsCard(
                onRunBackup = onRunBackup,
                onBackupRestored = onBackupRestored,
                onUndoRestore = onUndoBackupRestore,
                driveLockActive = driveLockActive,
                onDriveLockBlocked = onDriveLockBlocked,
                onHasPreviousBackup = onHasPreviousBackup,
                onRestorePreviousBackup = onRestorePreviousBackup,
                backupUndoExpiresAtMonoFlow = backupUndoExpiresAtMonoFlow,
                remainingBackupUndoMs = remainingBackupUndoMs
            ) }
            item(key = "maps_info") { MapsInfoRowLeaf(tileStatusFlow, driveLockActive) { onAction(SystemTabAction.RescanExternalMaps) } }
            item(key = "notif_info") { NotifInfoRowLeaf(mediaFlow, driveLockActive) { onAction(SystemTabAction.OpenNotifAccess) } }
            item(key = "gnss_info") { GnssInfoRowLeaf(telemetryFlow, driveLockActive) { onAction(SystemTabAction.OpenSettings) } }
            item(key = "dsp_row") { SystemInfoRow(
                title = "Аудио DSP и Эквалайзер",
                detail = "Быстрый переход к штатному процессору звука XYAuto / YT5760B",
                actionLabel = "Открыть DSP",
                trailingIcon = CockpitIcon.CHEVRON_RIGHT,
                onAction = { onAction(SystemTabAction.OpenDsp) }
            ) }
            item(key = "gesture_hints") { ContextualGestureHintsCard() }
            item(key = "licenses") { CustomizerLicensesCard() }
        }
        LazyListScrollEdgeOverlay(
            listState = listState,
            fadeColor = palette.modalCardBg,
            indicatorColor = palette.accentText,
            modifier = Modifier.matchParentSize()
        )
    }
}

private fun mapMaintenanceAction(action: MaintenanceCardAction): SystemTabAction = when (action) {
    is MaintenanceCardAction.AdjustOdometerKm -> SystemTabAction.AdjustOdometerKm(action.deltaKm)
    is MaintenanceCardAction.SetExactOdometerKm -> SystemTabAction.SetExactOdometerKm(action.km)
    is MaintenanceCardAction.MarkDone -> SystemTabAction.MarkMaintenanceDone(action.kind)
    is MaintenanceCardAction.RestoreConfig -> SystemTabAction.RestoreMaintenanceConfig(action.previousConfig)
    is MaintenanceCardAction.SetIntervalKm -> SystemTabAction.SetMaintenanceIntervalKm(action.kind, action.km)
    is MaintenanceCardAction.SetDoneKm -> SystemTabAction.SetMaintenanceDoneKm(action.kind, action.km)
    is MaintenanceCardAction.AdjustOilDoneKm -> SystemTabAction.AdjustServiceDoneKm(action.deltaKm)
    is MaintenanceCardAction.SetOilIntervalHours -> SystemTabAction.SetServiceIntervalHours(action.hours)
    is MaintenanceCardAction.SetOsagoExpiryEpochDay -> SystemTabAction.SetOsagoExpiryEpochDay(action.epochDay)
}

@Composable
private fun AutoBrightnessSettingsCard(
    config: AutoBrightnessConfig,
    canWriteSystemBrightness: Boolean,
    driveLockActive: Boolean,
    onUpdate: (AutoBrightnessConfig) -> Unit,
    onOpenPermission: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val safe = DriverAssistRules.sanitizeAutoBrightness(config)
    val offPrefix = if (safe.enabled) "" else "Выкл • "
    val permDetail = if (canWriteSystemBrightness) {
        "${offPrefix}Режим: Системная • День ${safe.dayPercent}% / Ночь ${safe.nightPercent}%"
    } else {
        "${offPrefix}Режим: Только лаунчер • День ${safe.dayPercent}% / Ночь ${safe.nightPercent}%"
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
                LacettiText(permDetail, color = palette.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, tabularNums = true)
            }
            Spacer(Modifier.width(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!canWriteSystemBrightness) {
                    SysPill("Разрешить системную", selected = false, enabled = !driveLockActive, trailingIcon = CockpitIcon.CHEVRON_RIGHT, onClick = onOpenPermission)
                }
                SysPill(if (safe.enabled) "ВКЛ" else "ВЫКЛ", selected = safe.enabled) {
                    onUpdate(safe.copy(enabled = !safe.enabled))
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CockpitVectorIcon(icon = CockpitIcon.SUN, tint = palette.accentText, size = 14.dp, strokeWidth = 1.6.dp)
            LacettiText("День:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (pct in AutoBrightnessConfig.DAY_PRESETS) {
                SysPill("$pct%", safe.enabled && safe.dayPercent == pct) { onUpdate(safe.copy(enabled = true, dayPercent = pct)) }
            }
            Spacer(Modifier.width(8.dp))
            CockpitVectorIcon(icon = CockpitIcon.MOON, tint = palette.accentText, size = 14.dp, strokeWidth = 1.6.dp)
            LacettiText("Ночь:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (pct in AutoBrightnessConfig.NIGHT_PRESETS) {
                SysPill("$pct%", safe.enabled && safe.nightPercent == pct) { onUpdate(safe.copy(enabled = true, nightPercent = pct)) }
            }
        }
    }
}

@Composable
private fun ObdLiveSettingsCard(
    obdEnabled: Boolean,
    warmupChimeEnabled: Boolean,
    obdFlow: StateFlow<ObdLiveState>,
    obdPermissionDeniedFlow: StateFlow<Boolean>,
    driveLockActive: Boolean,
    onToggleObd: (Boolean) -> Unit,
    onToggleWarmupChime: (Boolean) -> Unit,
    onRequestPermission: () -> Unit,
    onOpenBluetoothSettings: () -> Unit
) {
    val palette = LocalLacettiPalette.current
    val sliceFlow = remember(obdFlow) { obdFlow.map(ObdLiveState::toObdSettingsSlice).distinctUntilChanged() }
    val initialSlice = remember(obdFlow) { readInitialSlice(obdFlow, ObdLiveState::toObdSettingsSlice) }
    val obd by sliceFlow.collectAsStateWithLifecycle(initialValue = initialSlice)
    val permissionDenied by obdPermissionDeniedFlow.collectAsStateWithLifecycle()
    val metricsSuffix = if (obd.hasLiveReadings) {
        val parts = buildList {
            obd.coolantText?.let { add("ОЖ $it") }
            obd.batteryText?.let { add("АКБ $it") }
            obd.rpmText?.let { add(it) }
            obd.intakeText?.let { add("Впуск $it") }
            formatObdSettingsMilLabel(obd.milOn, obd.dtcCount)?.let { add(it) }
        }
        if (parts.isNotEmpty()) " • ${parts.joinToString(" • ")}" else ""
    } else {
        ""
    }
    val pres = resolveObdSettingsStatusPresentation(
        obdEnabled, permissionDenied, obd.status, obd.deviceName, metricsSuffix, obd.diagReason, obd.lastGattStatus
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, if (pres.isPermissionDenied) palette.danger else palette.cardBorder, SysRowShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column {
            LacettiText("Живой OBD BLE (ELM327: ОЖ / АКБ / об / Check)", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            LacettiText(
                text = pres.detailText,
                color = if (pres.isPermissionDenied) palette.danger else palette.textSecondary,
                fontSize = 11.sp,
                fontWeight = if (pres.isPermissionDenied) FontWeight.SemiBold else FontWeight.Normal,
                tabularNums = true
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SysPill(if (obdEnabled) "OBD: ВКЛ" else "OBD: ВЫКЛ", selected = obdEnabled, enabled = !driveLockActive) { onToggleObd(!obdEnabled) }
            if (pres.showPermissionAction && pres.actionLabelRu != null) {
                SysPill(label = pres.actionLabelRu, selected = true, enabled = !driveLockActive, trailingIcon = CockpitIcon.CHEVRON_RIGHT) {
                    onRequestPermission()
                }
            }
            if (pres.showBluetoothSettingsAction) {
                SysPill(
                    label = "Настройки BT",
                    selected = false,
                    enabled = !driveLockActive,
                    trailingIcon = CockpitIcon.CHEVRON_RIGHT,
                    minHeight = CockpitMetrics.PRIMARY_TOUCH_MIN_DP
                ) { onOpenBluetoothSettings() }
            }
            SysPill(
                label = "Сигнал прогрева (50°C): ${if (warmupChimeEnabled) "ВКЛ" else "ВЫКЛ"}",
                selected = warmupChimeEnabled
            ) { onToggleWarmupChime(!warmupChimeEnabled) }
        }
    }
}

@Composable
private fun RadioPresetLabelsCard(
    radioFlow: StateFlow<RadioState>,
    customLabels: Map<Int, String>,
    driveLockActive: Boolean,
    onSetCustomLabel: (Int, String) -> Unit
) {
    val palette = LocalLacettiPalette.current
    val presetsFlow = remember(radioFlow) { radioFlow.map { it.presetsTenths }.distinctUntilChanged() }
    val initialPresets = remember(radioFlow) { readInitialSlice(radioFlow) { it.presetsTenths } }
    val presets by presetsFlow.collectAsStateWithLifecycle(initialValue = initialPresets)
    var editingTenths by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(driveLockActive) { if (driveLockActive) editingTenths = null }
    LaunchedEffect(presets, driveLockActive) { editingTenths = resolveValidEditingPreset(editingTenths, presets, driveLockActive) }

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
            LacettiText(
                text = if (driveLockActive) "Только на стоянке • Редактирование подписей пресетов заблокировано в движении"
                else "Выберите пресет, затем нажмите нужную подпись в строке ниже (Авто = справочник Кемерово)",
                color = palette.textSecondary,
                fontSize = 11.sp
            )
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
                    val isEditing = editingTenths == tenths
                    val hasOverride = !customLabels[tenths].isNullOrBlank()
                    SysPill(
                        label = "$freq • $resolved",
                        selected = isEditing || hasOverride,
                        enabled = !driveLockActive,
                        modifier = Modifier.weight(1f)
                    ) {
                        editingTenths = if (isEditing) null else tenths
                    }
                }
            }
        }
        val activeEdit = editingTenths
        if (activeEdit != null && !driveLockActive) {
            val currentCustom = customLabels[activeEdit].orEmpty()
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LacettiText("${FmRadioPresets.formatTenths(activeEdit)}:", color = palette.accentText, fontSize = 11.5.sp, fontWeight = FontWeight.ExtraBold, tabularNums = true)
                for (candidate in RADIO_LABEL_PRESETS) {
                    val labelText = candidate.ifEmpty { "Авто" }
                    SysPill(label = labelText, selected = currentCustom == candidate, enabled = !driveLockActive) {
                        onSetCustomLabel(activeEdit, candidate)
                        editingTenths = null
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
    driveLockActive: Boolean,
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
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText("Порог скорости:", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (preset in SpeedLimitPreset.entries) {
                SysPill(preset.labelRu, speedLimitPreset == preset) { onAction(SystemTabAction.SelectSpeedLimit(preset)) }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LacettiText("Автостарт (2.5с):", color = palette.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            for (target in AutoLaunchTarget.entries) {
                SysPill(target.labelRu, autoLaunchTarget == target, enabled = !driveLockActive) { onAction(SystemTabAction.SelectAutoLaunch(target)) }
            }
        }
    }
}

@Composable
private fun CockpitToolsQuickCard(
    driveLockActive: Boolean,
    onOpenSheet: (Tier2SheetKind) -> Unit,
    onOpenSavedPlaces: () -> Unit = {}
) {
    val palette = LocalLacettiPalette.current
    val row1 = listOf(Tier2SheetKind.WEATHER_FORECAST, Tier2SheetKind.OBD_DTC_FUEL, Tier2SheetKind.TRIP_HISTORY)
    val row2 = listOf(Tier2SheetKind.HEALTH_DIAGNOSTICS, Tier2SheetKind.AUDIO_AND_APPS)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.cardElevated, SysRowShape)
            .border(1.dp, palette.cardBorder, SysRowShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column {
            LacettiText("Инструменты автомобиля", color = palette.textHero, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            LacettiText("Прогноз на 5 дней, чтение ошибок ЭБУ (Mode 03), расход, поездки, парковка, звук и диагностика", color = palette.textSecondary, fontSize = 11.sp)
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            for (sheet in row1) {
                val blocked = driveLockActive && sheet == Tier2SheetKind.OBD_DTC_FUEL
                SysPill(label = sheet.titleRu, selected = false, enabled = !blocked, modifier = Modifier.weight(1f), trailingIcon = CockpitIcon.CHEVRON_RIGHT, minHeight = CockpitMetrics.PRIMARY_TOUCH_MIN_DP) { onOpenSheet(sheet) }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            for (sheet in row2) {
                val blocked = driveLockActive && sheet == Tier2SheetKind.HEALTH_DIAGNOSTICS
                SysPill(label = sheet.titleRu, selected = false, enabled = !blocked, modifier = Modifier.weight(1f), trailingIcon = CockpitIcon.CHEVRON_RIGHT, minHeight = CockpitMetrics.PRIMARY_TOUCH_MIN_DP) { onOpenSheet(sheet) }
            }
            SysPill(label = "Избранные места", selected = false, enabled = true, modifier = Modifier.weight(1f), trailingIcon = CockpitIcon.STAR_FILLED, minHeight = CockpitMetrics.PRIMARY_TOUCH_MIN_DP) { onOpenSavedPlaces() }
        }
    }
}

@Composable
private fun MapsInfoRowLeaf(
    tileStatusFlow: StateFlow<TileEngineStatus>,
    driveLockActive: Boolean,
    onRescanExternal: () -> Unit
) {
    val tileStatus by tileStatusFlow.collectAsStateWithLifecycle()
    val embeddedDesc = if (tileStatus.embeddedReady) {
        if (tileStatus.embeddedTileCount > 0) "готова (${tileStatus.embeddedTileCount} тайлов)" else "готова"
    } else {
        "распаковка..."
    }
    val extDesc = if (tileStatus.hasExternalMbtiles && tileStatus.externalTileCount > 0) {
        "${tileStatus.externalDiagnostic.labelRu} (${tileStatus.externalTileCount})"
    } else {
        tileStatus.externalDiagnostic.labelRu
    }
    SystemInfoRow(
        title = "Офлайн-карта Сибири (Слой: ${tileStatus.lastTier.labelRu})",
        detail = "Встроенная база z6–z16: $embeddedDesc • SD MBTiles: $extDesc • 4G кэш: ${tileStatus.downloadedSessionTiles}",
        actionLabel = "Обновить SD",
        enabled = !driveLockActive,
        trailingIcon = CockpitIcon.REFRESH,
        onAction = onRescanExternal
    )
}

@Composable
private fun NotifInfoRowLeaf(
    mediaFlow: StateFlow<MediaState>,
    driveLockActive: Boolean,
    onOpenNotifAccess: () -> Unit
) {
    val context = LocalContext.current
    val isLowRam = remember(context) {
        runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        }.getOrDefault(false)
    }
    val connectedFlow = remember(mediaFlow) { mediaFlow.map { it.listenerConnected }.distinctUntilChanged() }
    val initialConnected = remember(mediaFlow) { readInitialSlice(mediaFlow) { it.listenerConnected } }
    val listenerConnected by connectedFlow.collectAsStateWithLifecycle(initialValue = initialConnected)
    val pres = resolveNotifAccessRowPresentation(listenerConnected, isLowRam)
    SystemInfoRow(
        title = "Доступ к уведомлениям (Яндекс Навигатор HUD + Обложки треков)",
        detail = pres.detail,
        actionLabel = pres.actionLabel,
        enabled = pres.actionEnabled && !driveLockActive,
        trailingIcon = pres.trailingIcon,
        onAction = if (pres.actionEnabled) onOpenNotifAccess else null
    )
}

@Composable
private fun GnssInfoRowLeaf(
    telemetryFlow: StateFlow<TelemetryState>,
    driveLockActive: Boolean,
    onOpenSettings: () -> Unit
) {
    val gnssFlow = remember(telemetryFlow) {
        telemetryFlow.map(TelemetryState::toGnssInfoSlice).distinctUntilChanged()
    }
    val initialGnss = remember(telemetryFlow) { readInitialSlice(telemetryFlow, TelemetryState::toGnssInfoSlice) }
    val gnss by gnssFlow.collectAsStateWithLifecycle(initialValue = initialGnss)
    SystemInfoRow(
        title = "GPS / GNSS Телеметрия",
        detail = "Спутники: ${gnss.used}/${gnss.visible} • Фикс: ${if (gnss.hasFix) "есть" else "поиск"} • Точность: ${if (gnss.accuracyInt > 0) "${gnss.accuracyInt} м" else "—"}",
        actionLabel = "Настройки ГУ",
        enabled = !driveLockActive,
        trailingIcon = CockpitIcon.CHEVRON_RIGHT,
        onAction = onOpenSettings
    )
}

@Composable
private fun SystemInfoRow(
    title: String,
    detail: String,
    actionLabel: String,
    selected: Boolean = true,
    enabled: Boolean = true,
    trailingIcon: CockpitIcon? = null,
    onAction: (() -> Unit)?
) {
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
            LacettiText(detail, color = palette.textSecondary, fontSize = 11.sp, tabularNums = true)
        }
        Spacer(Modifier.width(10.dp))
        if (onAction != null) {
            SysPill(actionLabel, selected = selected, enabled = enabled, trailingIcon = trailingIcon, onClick = onAction)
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
