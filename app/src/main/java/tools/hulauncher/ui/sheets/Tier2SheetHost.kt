package tools.hulauncher.ui.sheets

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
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
): HealthDiagnosticsInput = HealthDiagnosticsInput(
    hasGpsFix = telemetry.hasFix,
    satellitesUsed = telemetry.satellitesUsed,
    hasLocationPermission = hasLocationPermission,
    obdEnabled = obd.enabled,
    obdConnected = obd.status == ObdConnectionStatus.CONNECTED,
    obdPermissionDenied = obdPermissionDenied,
    mbtilesCode = tileStatus.externalDiagnostic,
    externalMbtilesTileCount = tileStatus.externalTileCount,
    notifListenerBound = media.listenerConnected,
    isLowRamDevice = isLowRamDevice,
    fmRadioAvailable = fmRadioAvailable,
    audioMuted = audioState.isMuted,
    canLightActive = telemetry.canHeadlightsOn != null,
    prefsHealthy = true,
    backupExists = backupExists
)

@Suppress("DEPRECATION")
private fun readPlatformDiagFlags(context: Context): Triple<Boolean, Boolean, Boolean> {
    val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val lowRam = runCatching { (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true }.getOrDefault(false)
    val backupOk = runCatching {
        val sd = Environment.getExternalStorageDirectory()
        val sdDir = File(sd, "hulauncher")
        val sdBackupOk = !java.nio.file.Files.isSymbolicLink(sdDir.toPath()) &&
            AtomicJsonFileStore.existsOrRecoverable(File(sdDir, "backup.json"))
        sdBackupOk || AtomicJsonFileStore.existsOrRecoverable(File(context.filesDir, "backup.json"))
    }.getOrDefault(false)
    return Triple(hasLoc, lowRam, backupOk)
}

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
    onExportTripsCsv: (suspend () -> String)? = null
) {
    val sheet = activeSheet ?: return
    val clockTickFlow = LocalClockTickFlow.current
    val nowEpochMs = if (clockTickFlow != null) {
        val tick by clockTickFlow.collectAsStateWithLifecycle()
        tick.minuteEpoch * 60_000L
    } else {
        System.currentTimeMillis()
    }

    when (sheet) {
        Tier2SheetKind.WEATHER_FORECAST -> {
            val weather by weatherFlow.collectAsStateWithLifecycle()
            val forecast by dailyForecastFlow.collectAsStateWithLifecycle()
            val refreshing by weatherRefreshingFlow.collectAsStateWithLifecycle()
            WeatherForecastSheet(
                weather = weather,
                dailyForecast = forecast,
                isRefreshing = refreshing,
                nowEpochMs = nowEpochMs,
                onRefresh = onRefreshWeather,
                onClose = onClose
            )
        }
        Tier2SheetKind.OBD_DTC_FUEL -> {
            val obd by obdFlow.collectAsStateWithLifecycle()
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
                onDriveLockBlocked = onDriveLockBlocked
            )
        }
        Tier2SheetKind.TRIP_HISTORY -> {
            val snapshot by tripHistoryFlow.collectAsStateWithLifecycle()
            val telemetry by telemetryFlow.collectAsStateWithLifecycle()
            val fillups by fillupsFlow.collectAsStateWithLifecycle()
            TripHistorySheet(
                snapshot = snapshot,
                telemetry = telemetry,
                nowEpochMs = nowEpochMs,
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
            val (hasLoc, lowRam, backupOk) = remember(ctx, sheet) {
                val base = readPlatformDiagFlags(ctx)
                if (onHasExistingBackup != null) Triple(base.first, base.second, onHasExistingBackup()) else base
            }
            val fmAvail = remember(radio.isPlaying, apps) {
                radio.isPlaying || apps.any { it.packageName in QuickApp.RADIO.candidates }
            }
            val diagInput = remember(telemetry, obd, obdDenied, tileStatus, media, fmAvail, audio, hasLoc, lowRam, backupOk) {
                buildHealthDiagnosticsInput(
                    telemetry = telemetry,
                    obd = obd,
                    obdPermissionDenied = obdDenied,
                    tileStatus = tileStatus,
                    media = media,
                    fmRadioAvailable = fmAvail,
                    audioState = audio,
                    hasLocationPermission = hasLoc,
                    isLowRamDevice = lowRam,
                    backupExists = backupOk
                )
            }
            HealthDiagnosticsSheet(
                diagnosticsInput = diagInput,
                onRescanExternalMaps = onRescanExternalMaps,
                onExportSupportReport = { onExportSupportReport(diagInput) },
                onClose = onClose,
                driveLockActive = driveLockActive,
                onDriveLockBlocked = onDriveLockBlocked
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
