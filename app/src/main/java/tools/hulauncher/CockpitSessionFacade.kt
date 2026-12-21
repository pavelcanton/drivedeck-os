package tools.hulauncher

import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.automotive.TripHistorySnapshot
import tools.hulauncher.data.BackgroundPrefsSnapshot
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.LayoutCommand
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.persistence.CockpitNotice
import tools.hulauncher.persistence.DriveDeckTier2Runtime
import tools.hulauncher.persistence.SupportReportExportResult
import tools.hulauncher.persistence.TripCsvExportResult

internal sealed interface CockpitPrefCommand {
    data class SetSkin(val skin: LauncherSkin) : CockpitPrefCommand
    data class SetThemeOverride(val mode: ThemeOverrideMode) : CockpitPrefCommand
    data class SetWallpaper(val enabled: Boolean) : CockpitPrefCommand
    data class SetAccentHue(val hue: Float) : CockpitPrefCommand
    data class SetTextTintMode(val mode: TextTintMode) : CockpitPrefCommand
    data class SetTextHue(val hue: Float) : CockpitPrefCommand
    data class EditLayout(val command: LayoutCommand) : CockpitPrefCommand
    data class TogglePinned(val packageName: String) : CockpitPrefCommand
    data class CommitAppWidget(val newWidgetId: Int) : CockpitPrefCommand
    data object ClearAppWidget : CockpitPrefCommand
    data class ReleaseOrphanedAppWidget(val orphanedId: Int) : CockpitPrefCommand
    data object CycleTripMode : CockpitPrefCommand
    data class SelectTripMode(val mode: TripCardMode) : CockpitPrefCommand
    data object CycleSpeedLimit : CockpitPrefCommand
    data class SelectSpeedLimit(val preset: SpeedLimitPreset) : CockpitPrefCommand
    data class SelectAutoLaunch(val target: AutoLaunchTarget) : CockpitPrefCommand
    data class SetWarmupChime(val enabled: Boolean) : CockpitPrefCommand
    data class UpdateAutoBrightness(val config: AutoBrightnessConfig) : CockpitPrefCommand
    data class UpdateSafetyAlerts(val config: SafetyAlertsConfig) : CockpitPrefCommand
    data class SetVehicleName(val name: String) : CockpitPrefCommand
    data class SetRadioCustomLabel(val freqTenths: Int, val label: String?) : CockpitPrefCommand
    data class SetMaintenanceIntervalKm(val kind: MaintenanceItemKind, val km: Int) : CockpitPrefCommand
    data class SetServiceIntervalHours(val hours: Int) : CockpitPrefCommand
    data class SetOsagoExpiryEpochDay(val epochDay: Long) : CockpitPrefCommand
    data class UpdateWidgetPrefs(val transform: (WidgetPrefs) -> WidgetPrefs) : CockpitPrefCommand
    data class UpdateFuelCalibration(val calibration: FuelCalibration) : CockpitPrefCommand
    data class UpdatePreferredApps(val config: PreferredAppsConfig) : CockpitPrefCommand
    data class SetColdBootVolumeCapPct(val pct: Int) : CockpitPrefCommand
}

internal sealed interface CockpitTier2Command {
    data class RecordTrip(
        val startedAtEpochMs: Long,
        val endedAtEpochMs: Long,
        val distanceKm: Double,
        val durationSec: Long,
        val maxSpeedKmh: Double,
        val avgFuelLPer100Km: Double? = null,
        val endLabel: String = "",
        val deduplicateByEndEpoch: Boolean = false
    ) : CockpitTier2Command
    data class RecordParkedPin(
        val lat: Double,
        val lon: Double,
        val parkedAtEpochMs: Long,
        val onPersistFailed: (() -> Unit)? = null
    ) : CockpitTier2Command
    data object ClearParkedPin : CockpitTier2Command
    data object ClearTrips : CockpitTier2Command
    data class AddFillup(val odometerKm: Double, val liters: Double, val timestampEpochMs: Long) : CockpitTier2Command
    data object ClearFillups : CockpitTier2Command
    data object SyncAudioVolume : CockpitTier2Command
    data class ToggleAudioMute(val onToggleFmMute: (() -> Unit)? = null) : CockpitTier2Command
    data class StepAudioVolume(val deltaSteps: Int) : CockpitTier2Command
    data class PostNotice(val messageRu: String, val isError: Boolean = false) : CockpitTier2Command
    data object ClearNotice : CockpitTier2Command
}

/**
 * Narrow command/query facade encapsulating [PrefsStore] and [DriveDeckTier2Runtime] behind cohesive
 * domain commands so Activity and Compose hosts never reach directly into raw mutable storage or
 * runtime internals (ARCH-001).
 */
internal class CockpitSessionFacade(
    private val prefsStore: PrefsStore,
    private val tier2Runtime: DriveDeckTier2Runtime
) {
    val prefsState: StateFlow<LauncherPrefs> get() = prefsStore.state
    val audioVolumeState: StateFlow<AudioVolumeState> get() = tier2Runtime.audioVolumeState
    val tripHistoryState: StateFlow<TripHistorySnapshot> get() = tier2Runtime.tripHistoryState
    val fillupsState: StateFlow<List<FuelFillupRecord>> get() = tier2Runtime.fillupsState
    val notice: StateFlow<CockpitNotice?> get() = tier2Runtime.notice
    val backupUndoExpiresAtMonoMs: StateFlow<Long> get() = tier2Runtime.backupUndoExpiresAtMonoMs
    val prefsHealthyState: StateFlow<Boolean> get() = prefsStore.prefsHealthyFlow

    fun backgroundSnapshot(): BackgroundPrefsSnapshot = prefsStore.background

    fun isPrefsHealthy(): Boolean = prefsStore.isPrefsHealthy()

    fun remainingBackupUndoMs(): Long = tier2Runtime.remainingBackupUndoMs()

    fun setPendingAppWidgetId(widgetId: Int): Boolean = prefsStore.setPendingAppWidgetId(widgetId)

    fun flushPrefsBounded(timeoutMs: Long): Boolean = prefsStore.flush(timeoutMs)

    fun applyPrefCommand(cmd: CockpitPrefCommand): Int = when (cmd) {
        is CockpitPrefCommand.SetSkin -> { prefsStore.updatePrefs { it.copy(skin = cmd.skin) }; 0 }
        is CockpitPrefCommand.SetThemeOverride -> { prefsStore.updatePrefs { it.copy(themeOverride = cmd.mode) }; 0 }
        is CockpitPrefCommand.SetWallpaper -> { prefsStore.updatePrefs { it.copy(wallpaperEnabled = cmd.enabled) }; 0 }
        is CockpitPrefCommand.SetAccentHue -> { prefsStore.updatePrefs { it.copy(accentHue = cmd.hue) }; 0 }
        is CockpitPrefCommand.SetTextTintMode -> { prefsStore.updatePrefs { it.copy(textTintMode = cmd.mode) }; 0 }
        is CockpitPrefCommand.SetTextHue -> { prefsStore.updatePrefs { it.copy(textHue = cmd.hue) }; 0 }
        is CockpitPrefCommand.EditLayout -> { prefsStore.editLayout(cmd.command); 0 }
        is CockpitPrefCommand.TogglePinned -> { prefsStore.editPinnedPackage(cmd.packageName); 0 }
        is CockpitPrefCommand.CommitAppWidget -> if (cmd.newWidgetId <= 0) -1 else {
            val prevId = prefsStore.state.value.appWidgetId
            prefsStore.updatePrefs { it.copy(appWidgetId = cmd.newWidgetId) }
            prefsStore.editLayout(LayoutCommand.EnsureVisible(WidgetType.THIRD_PARTY_WIDGET))
            prevId
        }
        CockpitPrefCommand.ClearAppWidget -> {
            val currentId = prefsStore.state.value.appWidgetId
            if (currentId > 0) prefsStore.updatePrefs { it.copy(appWidgetId = -1) }
            currentId
        }
        is CockpitPrefCommand.ReleaseOrphanedAppWidget -> {
            if (cmd.orphanedId > 0 && prefsStore.state.value.appWidgetId == cmd.orphanedId) {
                prefsStore.updatePrefs { it.copy(appWidgetId = -1) }
                cmd.orphanedId
            } else -1
        }
        CockpitPrefCommand.CycleTripMode -> { prefsStore.updatePrefs { it.copy(tripCardMode = it.tripCardMode.next()) }; 0 }
        is CockpitPrefCommand.SelectTripMode -> { prefsStore.updatePrefs { it.copy(tripCardMode = cmd.mode) }; 0 }
        CockpitPrefCommand.CycleSpeedLimit -> { prefsStore.updatePrefs { it.copy(speedLimitPreset = it.speedLimitPreset.next()) }; 0 }
        is CockpitPrefCommand.SelectSpeedLimit -> { prefsStore.updatePrefs { it.copy(speedLimitPreset = cmd.preset) }; 0 }
        is CockpitPrefCommand.SelectAutoLaunch -> { prefsStore.updatePrefs { it.copy(autoLaunchTarget = cmd.target) }; 0 }
        is CockpitPrefCommand.SetWarmupChime -> { prefsStore.updatePrefs { it.copy(warmupChimeEnabled = cmd.enabled) }; 0 }
        is CockpitPrefCommand.UpdateAutoBrightness -> {
            prefsStore.updatePrefs { it.copy(autoBrightness = DriverAssistRules.sanitizeAutoBrightness(cmd.config)) }; 0
        }
        is CockpitPrefCommand.UpdateSafetyAlerts -> {
            prefsStore.updatePrefs { it.copy(safetyAlerts = DriverAssistRules.sanitizeSafetyAlerts(cmd.config)) }; 0
        }
        is CockpitPrefCommand.SetVehicleName -> {
            prefsStore.updatePrefs { it.copy(vehicleName = LauncherPrefs.sanitizeVehicleName(cmd.name)) }; 0
        }
        is CockpitPrefCommand.SetRadioCustomLabel -> {
            prefsStore.updatePrefs { cur ->
                cur.copy(radioCustomLabels = sanitizeAndApplyRadioLabel(cur.radioCustomLabels, cmd.freqTenths, cmd.label))
            }; 0
        }
        is CockpitPrefCommand.SetMaintenanceIntervalKm -> {
            prefsStore.updatePrefs { cur ->
                cur.copy(maintenanceConfig = ServiceSchedule.withItemIntervalKm(cur.maintenanceConfig, cmd.kind, cmd.km))
            }; 0
        }
        is CockpitPrefCommand.SetServiceIntervalHours -> {
            prefsStore.updatePrefs {
                it.copy(maintenanceConfig = it.maintenanceConfig.copy(serviceIntervalHours = cmd.hours))
            }; 0
        }
        is CockpitPrefCommand.SetOsagoExpiryEpochDay -> {
            prefsStore.updatePrefs {
                it.copy(maintenanceConfig = it.maintenanceConfig.copy(osagoExpiryEpochDay = cmd.epochDay))
            }; 0
        }
        is CockpitPrefCommand.UpdateWidgetPrefs -> {
            prefsStore.updatePrefs { cur ->
                cur.copy(widgetPrefs = WidgetMetricsEngine.sanitize(cmd.transform(cur.widgetPrefs)))
            }; 0
        }
        is CockpitPrefCommand.UpdateFuelCalibration -> {
            prefsStore.updatePrefs { it.copy(fuelCalibration = cmd.calibration) }; 0
        }
        is CockpitPrefCommand.UpdatePreferredApps -> {
            prefsStore.updatePrefs { it.copy(preferredApps = cmd.config) }; 0
        }
        is CockpitPrefCommand.SetColdBootVolumeCapPct -> {
            tier2Runtime.setColdBootVolumeCapPct(cmd.pct)
            prefsStore.updatePrefs { it.copy(coldBootVolumeCapPct = cmd.pct) }
            0
        }
    }

    fun applyTier2Command(cmd: CockpitTier2Command): Boolean = when (cmd) {
        is CockpitTier2Command.RecordTrip -> tier2Runtime.recordCompletedTrip(
            cmd.startedAtEpochMs, cmd.endedAtEpochMs, cmd.distanceKm, cmd.durationSec,
            cmd.maxSpeedKmh, cmd.avgFuelLPer100Km, cmd.endLabel, cmd.deduplicateByEndEpoch
        )
        is CockpitTier2Command.RecordParkedPin -> tier2Runtime.recordParkedPin(
            cmd.lat, cmd.lon, cmd.parkedAtEpochMs, onPersistFailed = cmd.onPersistFailed
        )
        CockpitTier2Command.ClearParkedPin -> tier2Runtime.clearParkedPin()
        CockpitTier2Command.ClearTrips -> tier2Runtime.clearTripEntries()
        is CockpitTier2Command.AddFillup -> tier2Runtime.addManualFillup(cmd.odometerKm, cmd.liters, cmd.timestampEpochMs)
        CockpitTier2Command.ClearFillups -> tier2Runtime.clearManualFillups()
        CockpitTier2Command.SyncAudioVolume -> { tier2Runtime.syncAudioVolumeFromSystem(); true }
        is CockpitTier2Command.ToggleAudioMute -> { tier2Runtime.toggleAudioMute(cmd.onToggleFmMute); true }
        is CockpitTier2Command.StepAudioVolume -> { tier2Runtime.stepAudioVolume(cmd.deltaSteps); true }
        is CockpitTier2Command.PostNotice -> { tier2Runtime.postNotice(cmd.messageRu, isError = cmd.isError); true }
        CockpitTier2Command.ClearNotice -> { tier2Runtime.clearNotice(); true }
    }

    fun recordCompletedTripReturningId(
        startedAtEpochMs: Long,
        endedAtEpochMs: Long,
        distanceKm: Double,
        durationSec: Long,
        maxSpeedKmh: Double,
        avgFuelLPer100Km: Double? = null,
        endLabel: String = "",
        deduplicateByEndEpoch: Boolean = false
    ): Long? = tier2Runtime.recordCompletedTripReturningId(
        startedAtEpochMs, endedAtEpochMs, distanceKm, durationSec,
        maxSpeedKmh, avgFuelLPer100Km, endLabel, deduplicateByEndEpoch
    )

    fun removeTripEntry(tripId: Long, endedAtEpochMs: Long = -1L): Boolean =
        tier2Runtime.removeTripEntry(tripId, endedAtEpochMs)

    fun exportTripsCsv(): TripCsvExportResult = tier2Runtime.exportTripsCsv()

    fun exportSupportReport(
        appVersion: String,
        sdkInt: Int,
        deviceModel: String,
        input: HealthDiagnosticsInput
    ): SupportReportExportResult = tier2Runtime.exportSupportReport(appVersion, sdkInt, deviceModel, input)

    companion object {
        internal fun sanitizeAndApplyRadioLabel(
            current: Map<Int, String>,
            freqTenths: Int,
            rawLabel: String?
        ): Map<Int, String> {
            if (freqTenths !in FmRadioPresets.MIN_TENTHS..FmRadioPresets.MAX_TENTHS) {
                return KemerovoFmDirectory.sanitizeCustomLabelsMap(current)
            }
            val updated = LinkedHashMap(KemerovoFmDirectory.sanitizeCustomLabelsMap(current))
            val clean = KemerovoFmDirectory.sanitizeCustomLabel(rawLabel)
            if (clean == null) {
                updated.remove(freqTenths)
            } else {
                updated.remove(freqTenths)
                while (updated.size >= KemerovoFmDirectory.MAX_CUSTOM_LABELS) {
                    updated.remove(updated.keys.firstOrNull() ?: break)
                }
                updated[freqTenths] = clean
            }
            return updated
        }
    }
}
