package tools.hulauncher.ui.sheets

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.DailyWeatherForecast
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.ParkedPin
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.automotive.TripHistorySnapshot
import tools.hulauncher.data.AtomicJsonFileStore
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.theme.LocalClockTickFlow
import tools.hulauncher.ui.theme.resolveWeatherCacheNowEpochMs
import java.io.File

enum class Tier2SheetKind(val titleRu: String) {
    WEATHER_FORECAST("Прогноз на 5 дней"),
    OBD_DTC_FUEL("Ошибки ЭБУ и расход"),
    TRIP_HISTORY("Журнал поездок и парковка"),
    HEALTH_DIAGNOSTICS("Диагностика 6 подсистем"),
    AUDIO_AND_APPS("Звук и выбор приложений")
}

internal fun buildHealthDiagnosticsInput(
    telemetry: TelemetryState,
    obd: ObdLiveState,
    obdPermissionDenied: Boolean,
    tileStatus: TileEngineStatus,
    media: MediaState,
    fmRadioAvailable: Boolean,
    audioState: AudioVolumeState,
    hasLocationPermission: Boolean,
    isLowRamDevice: Boolean,
    backupExists: Boolean
): HealthDiagnosticsInput = buildHealthDiagnosticsInput(
    telemetry = telemetry,
    obd = obd,
    obdPermissionDenied = obdPermissionDenied,
    tileStatus = tileStatus,
    media = media,
    fmRadioAvailable = fmRadioAvailable,
    audioState = audioState,
    hasLocationPermission = hasLocationPermission,
    isLowRamDevice = isLowRamDevice,
    backupExists = backupExists,
    prefsHealthy = true
)

internal fun buildHealthDiagnosticsInput(
    telemetry: TelemetryState,
    obd: ObdLiveState,
    obdPermissionDenied: Boolean,
    tileStatus: TileEngineStatus,
    media: MediaState,
    fmRadioAvailable: Boolean,
    audioState: AudioVolumeState,
    hasLocationPermission: Boolean,
    isLowRamDevice: Boolean,
    backupExists: Boolean,
    prefsHealthy: Boolean
): HealthDiagnosticsInput = resolveHealthDiagnosticsInput(
    telemetry = telemetry,
    obd = obd,
    obdPrefEnabled = obd.enabled || obdPermissionDenied,
    obdPermissionDenied = obdPermissionDenied,
    tileStatus = tileStatus,
    media = media,
    fmRadioAvailable = fmRadioAvailable,
    audioState = audioState,
    hasLocationPermission = hasLocationPermission,
    isLowRamDevice = isLowRamDevice,
    backupExists = backupExists,
    prefsHealthy = prefsHealthy
)

internal fun resolveHealthDiagnosticsInput(
    telemetry: TelemetryState,
    obd: ObdLiveState,
    obdPrefEnabled: Boolean,
    obdPermissionDenied: Boolean,
    tileStatus: TileEngineStatus,
    media: MediaState,
    fmRadioAvailable: Boolean,
    audioState: AudioVolumeState,
    hasLocationPermission: Boolean,
    isLowRamDevice: Boolean,
    backupExists: Boolean,
    prefsHealthy: Boolean
): HealthDiagnosticsInput = HealthDiagnosticsInput(
    hasGpsFix = telemetry.hasFix,
    satellitesUsed = telemetry.satellitesUsed,
    hasLocationPermission = hasLocationPermission,
    obdEnabled = obdPrefEnabled,
    obdConnected = obdPrefEnabled && obd.status == ObdConnectionStatus.CONNECTED,
    obdPermissionDenied = obdPrefEnabled && obdPermissionDenied,
    mbtilesCode = tileStatus.externalDiagnostic,
    externalMbtilesTileCount = tileStatus.externalTileCount,
    notifListenerBound = media.listenerConnected,
    isLowRamDevice = isLowRamDevice,
    fmRadioAvailable = fmRadioAvailable,
    audioMuted = audioState.isMuted,
    canLightActive = telemetry.canHeadlightsOn != null,
    prefsHealthy = prefsHealthy,
    backupExists = backupExists,
    obdDiagReason = obd.diagReason,
    obdLastGattStatus = obd.lastGattStatus,
    tileLastTierLabel = tileStatus.lastTier.labelRu
)

private fun launchNotificationAccessSettings(context: Context) {
    val launched = runCatching {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
    if (!launched) {
        runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

private fun launchLocationPermissionSettings(context: Context) {
    val launched = runCatching {
        val uri = Uri.fromParts("package", context.packageName, null)
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
    if (!launched) {
        runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

private fun readNonBlockingPlatformFlags(context: Context): Pair<Boolean, Boolean> {
    val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val lowRam = runCatching { (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true }.getOrDefault(false)
    return hasLoc to lowRam
}

internal fun probeRegularBackupFileNoFollow(file: File): Boolean {
    val parent = file.parentFile ?: return false
    if (runCatching { java.nio.file.Files.isSymbolicLink(parent.toPath()) }.getOrDefault(true)) return false
    if (runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)) return false
    val attrs = AtomicJsonFileStore.readAttributesNoFollow(file)
    if (attrs != null) return AtomicJsonFileStore.isRegularNonSymlink(attrs)
    val bak = File(parent, "${file.name}.bak")
    if (runCatching { java.nio.file.Files.isSymbolicLink(bak.toPath()) }.getOrDefault(true)) return false
    val bakAttrs = AtomicJsonFileStore.readAttributesNoFollow(bak)
    return bakAttrs != null && AtomicJsonFileStore.isRegularNonSymlink(bakAttrs)
}

@Suppress("DEPRECATION")
private fun probePlatformBackupExistsNoFollow(context: Context): Boolean = runCatching {
    val sdBackup = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { sd ->
        probeRegularBackupFileNoFollow(File(File(sd, "hulauncher"), "backup.json"))
    } ?: false
    sdBackup || probeRegularBackupFileNoFollow(File(context.filesDir, "backup.json"))
}.getOrDefault(false)

/**
 * Single cohesive sheet coordinator rendering the active [Tier2SheetKind] modal so [LacettiRoot]
 * stays narrow and strictly below Deslop LOC ceilings.
 */
@Composable
fun Tier2SheetHost(
    activeSheet: Tier2SheetKind?,
    prefs: LauncherPrefs,
    weatherFlow: StateFlow<WeatherInfo?>,
    dailyForecastFlow: StateFlow<List<DailyWeatherForecast>>,
    weatherRefreshingFlow: StateFlow<Boolean>,
    telemetryFlow: StateFlow<TelemetryState>,
    obdFlow: StateFlow<ObdLiveState>,
    obdPermissionDeniedFlow: StateFlow<Boolean>,
    tileStatusFlow: StateFlow<TileEngineStatus>,
    mediaFlow: StateFlow<MediaState>,
    radioFlow: StateFlow<RadioState>,
    audioVolumeFlow: StateFlow<AudioVolumeState>,
    tripHistoryFlow: StateFlow<TripHistorySnapshot>,
    fillupsFlow: StateFlow<List<FuelFillupRecord>>,
    installedAppsFlow: StateFlow<List<InstalledApp>>,
    driveLockActive: Boolean,
    onRefreshWeather: () -> Unit,
    onRequestDtcScan: () -> Unit,
    onEnableObd: () -> Unit,
    onOpenCarScanner: () -> Unit,
    onUpdateFuelCalibration: (FuelCalibration) -> Unit,
    onAddFillup: (odometerKm: Double, liters: Double) -> Unit,
    onClearFillups: () -> Unit,
    onSaveParkedPinNow: () -> Unit,
    onRouteToParkedPin: (ParkedPin) -> Unit,
    onOpenParkedInYandex: (ParkedPin) -> Unit,
    onClearParkedPin: () -> Unit,
    onClearTrips: () -> Unit,
    onRescanExternalMaps: () -> Unit,
    onExportSupportReport: suspend (HealthDiagnosticsInput) -> String,
    onToggleMute: () -> Unit,
    onStepVolume: (Int) -> Unit,
    onSetColdBootCapPct: (Int) -> Unit,
    onUpdatePreferredApps: (PreferredAppsConfig) -> Unit,
    onClose: () -> Unit,
    onSyncAudioVolume: () -> Unit = {},
    onHasExistingBackup: (() -> Boolean)? = null,
    onDriveLockBlocked: () -> Unit = {},
    preferredNavLabel: String = "Я.Карты",
    onExportTripsCsv: (suspend () -> String)? = null,
    prefsHealthy: Boolean = true,
    onOpenBluetoothSettings: () -> Unit = {}
) {
    val sheet = activeSheet ?: return
    val clockTickFlow = LocalClockTickFlow.current
    val tickMinuteEpoch = if (clockTickFlow != null) {
        val tick by clockTickFlow.collectAsStateWithLifecycle()
        tick.minuteEpoch
    } else {
        null
    }

    when (sheet) {
        Tier2SheetKind.WEATHER_FORECAST -> {
            val weather by weatherFlow.collectAsStateWithLifecycle()
            val forecast by dailyForecastFlow.collectAsStateWithLifecycle()
            val refreshing by weatherRefreshingFlow.collectAsStateWithLifecycle()
            val weatherNowMs = if (tickMinuteEpoch != null) {
                resolveWeatherCacheNowEpochMs(tickMinuteEpoch, weather?.updatedAtMs ?: 0L)
            } else {
                System.currentTimeMillis()
            }
            WeatherForecastSheet(
                weather = weather,
                dailyForecast = forecast,
                isRefreshing = refreshing,
                nowEpochMs = weatherNowMs,
                onRefresh = onRefreshWeather,
                onClose = onClose
            )
        }
        Tier2SheetKind.OBD_DTC_FUEL -> {
            val obd by obdFlow.collectAsStateWithLifecycle()
            val obdDenied by obdPermissionDeniedFlow.collectAsStateWithLifecycle()
            val telemetry by telemetryFlow.collectAsStateWithLifecycle()
            val fillups by fillupsFlow.collectAsStateWithLifecycle()
            val odoKm = remember(prefs.maintenanceConfig, telemetry.lifetimeGpsKm, telemetry.lifetimeEngineSec) {
                MaintenanceTracker.computeStatus(
                    prefs.maintenanceConfig,
                    telemetry.lifetimeGpsKm,
                    telemetry.lifetimeEngineSec
                ).totalOdometerKm
            }
            ObdDtcAndFuelSheet(
                obd = obd,
                currentSpeedKmh = telemetry.speedKmh,
                currentOdometerKm = odoKm,
                fuelCalibration = prefs.fuelCalibration,
                fillups = fillups,
                driveLockActive = driveLockActive,
                onRequestDtcScan = onRequestDtcScan,
                onEnableObd = onEnableObd,
                onOpenCarScanner = onOpenCarScanner,
                onUpdateFuelCalibration = onUpdateFuelCalibration,
                onAddFillup = onAddFillup,
                onClearFillups = onClearFillups,
                onClose = onClose,
                onDriveLockBlocked = onDriveLockBlocked,
                onOpenBluetoothSettings = onOpenBluetoothSettings,
                obdPermissionDenied = prefs.obdLiveEnabled && obdDenied,
                obdPrefEnabled = prefs.obdLiveEnabled
            )
        }
        Tier2SheetKind.TRIP_HISTORY -> {
            val snapshot by tripHistoryFlow.collectAsStateWithLifecycle()
            val telemetry by telemetryFlow.collectAsStateWithLifecycle()
            val fillups by fillupsFlow.collectAsStateWithLifecycle()
            val tripNowMs = if (tickMinuteEpoch != null) {
                resolveWeatherCacheNowEpochMs(tickMinuteEpoch, snapshot.parkedPin?.parkedAtEpochMs ?: 0L)
            } else {
                System.currentTimeMillis()
            }
            TripHistorySheet(
                snapshot = snapshot,
                telemetry = telemetry,
                nowEpochMs = tripNowMs,
                driveLockActive = driveLockActive,
                onSaveParkedPinNow = onSaveParkedPinNow,
                onRouteToParkedPin = onRouteToParkedPin,
                onOpenParkedInYandex = onOpenParkedInYandex,
                onClearParkedPin = onClearParkedPin,
                onClearTrips = onClearTrips,
                onClose = onClose,
                fillups = fillups,
                preferredNavLabel = preferredNavLabel,
                onDriveLockBlocked = onDriveLockBlocked,
                onExportTripsCsv = onExportTripsCsv
            )
        }
        Tier2SheetKind.HEALTH_DIAGNOSTICS -> {
            val ctx = LocalContext.current
            val telemetry by telemetryFlow.collectAsStateWithLifecycle()
            val obd by obdFlow.collectAsStateWithLifecycle()
            val obdDenied by obdPermissionDeniedFlow.collectAsStateWithLifecycle()
            val tileStatus by tileStatusFlow.collectAsStateWithLifecycle()
            val media by mediaFlow.collectAsStateWithLifecycle()
            val radio by radioFlow.collectAsStateWithLifecycle()
            val audio by audioVolumeFlow.collectAsStateWithLifecycle()
            val apps by installedAppsFlow.collectAsStateWithLifecycle()
            val (hasLoc, lowRam) = remember(ctx, sheet) { readNonBlockingPlatformFlags(ctx) }
            var backupOk by remember(ctx, sheet) { mutableStateOf(false) }
            LaunchedEffect(ctx, sheet, onHasExistingBackup) {
                backupOk = withContext(Dispatchers.IO) {
                    onHasExistingBackup?.invoke() ?: probePlatformBackupExistsNoFollow(ctx)
                }
            }
            val fmAvail = remember(radio.isPlaying, apps) {
                radio.isPlaying || apps.any { it.packageName in QuickApp.RADIO.candidates }
            }
            val diagInput = remember(telemetry, obd, prefs.obdLiveEnabled, obdDenied, tileStatus, media, fmAvail, audio, hasLoc, lowRam, backupOk, prefsHealthy) {
                resolveHealthDiagnosticsInput(
                    telemetry = telemetry,
                    obd = obd,
                    obdPrefEnabled = prefs.obdLiveEnabled,
                    obdPermissionDenied = obdDenied,
                    tileStatus = tileStatus,
                    media = media,
                    fmRadioAvailable = fmAvail,
                    audioState = audio,
                    hasLocationPermission = hasLoc,
                    isLowRamDevice = lowRam,
                    backupExists = backupOk,
                    prefsHealthy = prefsHealthy
                )
            }
            HealthDiagnosticsSheet(
                diagnosticsInput = diagInput,
                onRescanExternalMaps = onRescanExternalMaps,
                onExportSupportReport = { onExportSupportReport(diagInput) },
                onClose = onClose,
                driveLockActive = driveLockActive,
                onDriveLockBlocked = onDriveLockBlocked,
                onOpenBluetoothSettings = onOpenBluetoothSettings,
                onRequestObdPermission = onEnableObd,
                onOpenNotifAccess = { launchNotificationAccessSettings(ctx) },
                onOpenLocationSettings = { launchLocationPermissionSettings(ctx) }
            )
        }
        Tier2SheetKind.AUDIO_AND_APPS -> {
            LaunchedEffect(Unit) { onSyncAudioVolume() }
            val audio by audioVolumeFlow.collectAsStateWithLifecycle()
            val apps by installedAppsFlow.collectAsStateWithLifecycle()
            val installedSet = remember(apps) { apps.mapTo(HashSet(apps.size)) { it.packageName } }
            PreferredAppsAndAudioSheet(
                audioState = audio,
                coldBootCapPct = prefs.coldBootVolumeCapPct,
                preferredApps = prefs.preferredApps,
                installedPackages = installedSet,
                onToggleMute = onToggleMute,
                onStepVolume = onStepVolume,
                onSetColdBootCapPct = onSetColdBootCapPct,
                onUpdatePreferredApps = onUpdatePreferredApps,
                onClose = onClose,
                driveLockActive = driveLockActive,
                onDriveLockBlocked = onDriveLockBlocked
            )
        }
    }
}
