package tools.hulauncher

import android.os.Build
import kotlinx.coroutines.flow.StateFlow
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.DailyWeatherForecast
import tools.hulauncher.automotive.FuelCalibration
import tools.hulauncher.automotive.FuelEconomyEstimator
import tools.hulauncher.automotive.FuelFillupRecord
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.ParkedPin
import tools.hulauncher.automotive.PreferredAppsConfig
import tools.hulauncher.automotive.TripHistoryLedger
import tools.hulauncher.automotive.TripHistorySnapshot
import tools.hulauncher.data.AtomicJsonFileStore
import tools.hulauncher.data.DataJsonSecurity
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.GeoCoordBounds
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.persistence.TripCsvExportResult
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.screens.CustomizerAction
import tools.hulauncher.ui.screens.DashboardAction
import tools.hulauncher.ui.screens.SystemTabAction
import tools.hulauncher.ui.sheets.Tier2SheetKind
import java.io.File
import java.nio.charset.StandardCharsets

internal enum class Tier2DriveLockAction {
    SET_COLD_BOOT_CAP,
    UPDATE_PREFERRED_APPS,
    RESCAN_EXTERNAL_MAPS,
    EXPORT_SUPPORT_REPORT,
    REQUEST_DTC_SCAN,
    OPEN_CAR_SCANNER_FROM_SHEET,
    UPDATE_FUEL_CALIBRATION,
    ADD_FILLUP,
    CLEAR_FILLUPS,
    SAVE_PARKED_PIN,
    CLEAR_PARKED_PIN,
    CLEAR_TRIPS,
    EXPORT_TRIPS_CSV,
    TOGGLE_AUDIO_MUTE,
    STEP_AUDIO_VOLUME,
    REFRESH_WEATHER,
    ROUTE_TO_PARKED_PIN,
    OPEN_PARKED_IN_NAV
}

/**
 * Central Drive-Lock policy (HW-001 / BUG-007) blocking edit mode, pickers, layout/backup/maintenance
 * mutations, setup/permission intents, and dense diagnostic mutators while moving (>= 10 km/h),
 * while keeping glanceable driving controls (map, media, radio, audio mute/volume, day/night,
 * weather/summary, and Drive-Lock toggle) responsive.
 */
internal object DriveLockPolicy {
    const val NOTICE_RU: String = "Только на стоянке • Редактирование недоступно в движении"

    fun isDashboardActionBlocked(action: DashboardAction, driveLockActive: Boolean, isCurrentlyEditing: Boolean = false): Boolean {
        if (!driveLockActive) return false
        return when (action) {
            DashboardAction.ToggleEditMode -> !isCurrentlyEditing
            is DashboardAction.EditLayout, DashboardAction.OpenPinPicker, is DashboardAction.OpenWidgetPicker,
            DashboardAction.PickAppWidget, DashboardAction.ReplaceAppWidget, DashboardAction.ClearAppWidget,
            DashboardAction.MarkOilChanged, is DashboardAction.UndoMarkOilChanged,
            DashboardAction.EnableObdLive, DashboardAction.OpenBluetoothSettings -> true
            is DashboardAction.OpenTier2Sheet -> isTier2SheetBlockedWhileDriving(action.sheet, true)
            else -> false
        }
    }

    fun isCustomizerActionBlocked(action: CustomizerAction, driveLockActive: Boolean, isCurrentlyEditing: Boolean = false): Boolean {
        if (!driveLockActive) return false
        return when (action) {
            CustomizerAction.ToggleEditMode -> !isCurrentlyEditing
            is CustomizerAction.EditLayout, CustomizerAction.PickAppWidget, CustomizerAction.ClearAppWidget -> true
            is CustomizerAction.System -> when (action.action) {
                is SystemTabAction.SetVehicleName, is SystemTabAction.SetExactOdometerKm,
                is SystemTabAction.AdjustOdometerKm, is SystemTabAction.SetMaintenanceDoneKm,
                is SystemTabAction.AdjustServiceDoneKm, is SystemTabAction.SetMaintenanceIntervalKm,
                is SystemTabAction.SetServiceIntervalHours, is SystemTabAction.SetOsagoExpiryEpochDay,
                is SystemTabAction.SetRadioCustomLabel, is SystemTabAction.MarkMaintenanceDone,
                is SystemTabAction.RestoreMaintenanceConfig, SystemTabAction.OpenNotifAccess,
                SystemTabAction.OpenSettings, SystemTabAction.OpenWriteSettingsPermission,
                SystemTabAction.RequestObdBluetoothPermission, is SystemTabAction.ToggleObdLive,
                is SystemTabAction.SelectAutoLaunch, SystemTabAction.RescanExternalMaps,
                SystemTabAction.OpenBluetoothSettings -> true
                is SystemTabAction.OpenTier2Sheet -> isTier2SheetBlockedWhileDriving(action.action.sheet, true)
                else -> false
            }
            else -> false
        }
    }

    fun isSavedPlacesMutationBlocked(driveLockActive: Boolean): Boolean = driveLockActive
    fun isPinToggleBlocked(driveLockActive: Boolean): Boolean = driveLockActive
    fun isBackupOperationBlocked(driveLockActive: Boolean): Boolean = driveLockActive
    fun isWidgetPrefsMutationBlocked(driveLockActive: Boolean): Boolean = driveLockActive
    fun isTextOrKeypadInputAllowed(driveLockActive: Boolean): Boolean = !driveLockActive
    fun shouldCloseCustomizerOnEditModeToggle(driveLockActive: Boolean, isCurrentlyEditing: Boolean): Boolean =
        !isCustomizerActionBlocked(CustomizerAction.ToggleEditMode, driveLockActive, isCurrentlyEditing)

    fun resolveCustomizerInitialTab(requestedTab: Int, driveLockActive: Boolean): Int =
        if (driveLockActive && requestedTab == 1) 0 else requestedTab.coerceIn(0, 2)

    fun isTier2SheetBlockedWhileDriving(sheet: Tier2SheetKind?, driveLockActive: Boolean): Boolean =
        driveLockActive && (sheet == Tier2SheetKind.HEALTH_DIAGNOSTICS || sheet == Tier2SheetKind.OBD_DTC_FUEL)

    fun isTier2ActionBlocked(action: Tier2DriveLockAction, driveLockActive: Boolean): Boolean {
        if (!driveLockActive) return false
        return when (action) {
            Tier2DriveLockAction.TOGGLE_AUDIO_MUTE,
            Tier2DriveLockAction.STEP_AUDIO_VOLUME,
            Tier2DriveLockAction.REFRESH_WEATHER,
            Tier2DriveLockAction.ROUTE_TO_PARKED_PIN,
            Tier2DriveLockAction.OPEN_PARKED_IN_NAV -> false
            else -> true
        }
    }
}

internal enum class RootOverlayLayer {
    DASHBOARD,
    APP_DRAWER,
    PIN_PICKER,
    CUSTOMIZER,
    NIGHT_HIGHWAY,
    SAVED_PLACES,
    WIDGET_PICKER,
    TIER2_SHEET
}

internal data class RootOverlayVisibility(
    val drawerOpen: Boolean = false,
    val pinPickerOpen: Boolean = false,
    val customizerOpen: Boolean = false,
    val nightHighwayOpen: Boolean = false,
    val savedPlacesOpen: Boolean = false,
    val widgetPickerOpen: Boolean = false,
    val tier2SheetOpen: Boolean = false
)

/**
 * Pure-JVM coordinator for manual Trip A/B reset history capture and atomic Undo rollback (BUG-006 / FEAT-003).
 */
internal class RootTripResetCoordinator {
    private val lock = Any()
    private var lastUndoEntry: Pair<Long, Long>? = null

    fun resetActiveTripAndRecord(
        telemetryHub: TelemetryHub,
        recordReturningId: (Long, Long, Double, Long, Double, Double?) -> Long?,
        nowMonoMs: Long,
        nowEpochMs: Long,
        avgFuelLPer100Km: Double? = null,
        onTripRecorded: ((Long, Long) -> Unit)? = null
    ): Boolean {
        val snap = telemetryHub.state.value.activeTrip
        val safeEnd = nowEpochMs.coerceAtLeast(0L)
        val safeStart = TripHistoryLedger.computeSafeStartedAtEpochMs(safeEnd, snap.elapsedMs)
        val durSec = snap.elapsedMs.coerceAtLeast(0L) / 1_000L
        val recordedId = recordReturningId(safeStart, safeEnd, snap.distanceKm, durSec, snap.maxSpeedKmh, avgFuelLPer100Km)
        synchronized(lock) {
            lastUndoEntry = if (recordedId != null) recordedId to safeEnd else null
        }
        if (recordedId != null) onTripRecorded?.invoke(recordedId, safeEnd)
        telemetryHub.resetTrip(nowMonoMs)
        return recordedId != null
    }

    fun undoResetAndRollback(
        telemetryHub: TelemetryHub,
        nowMonoMs: Long,
        removeRecordedTrip: (Long, Long) -> Boolean
    ): Boolean {
        val undone = telemetryHub.undoLastResetTrip(nowMonoMs)
        val pending = synchronized(lock) { lastUndoEntry.also { lastUndoEntry = null } }
        if (undone && pending != null) {
            removeRecordedTrip(pending.first, pending.second)
        }
        return undone
    }
}

/**
 * Typed narrow coordinator boundary passed from [LacettiRoot] into [LacettiRootOverlays] so overlay
 * dispatchers and sheet bindings never depend directly on [LacettiApp] or [LacettiRoot] (ARCH-003).
 */
internal interface RootOverlayHandle {
    val weatherFlow: StateFlow<WeatherInfo?>
    val dailyForecastFlow: StateFlow<List<DailyWeatherForecast>>
    val weatherRefreshingFlow: StateFlow<Boolean>
    val telemetryFlow: StateFlow<TelemetryState>
    val obdFlow: StateFlow<ObdLiveState>
    val obdPermissionDeniedFlow: StateFlow<Boolean>
    val tileStatusFlow: StateFlow<TileEngineStatus>
    val mediaFlow: StateFlow<MediaState>
    val radioFlow: StateFlow<RadioState>
    val audioVolumeFlow: StateFlow<AudioVolumeState>
    val tripHistoryFlow: StateFlow<TripHistorySnapshot>
    val fillupsFlow: StateFlow<List<FuelFillupRecord>>
    val installedAppsFlow: StateFlow<List<InstalledApp>>
    val backupUndoExpiresAtMonoFlow: StateFlow<Long>

    fun applyPrefCommand(cmd: CockpitPrefCommand): Int
    fun applyTier2Command(cmd: CockpitTier2Command): Boolean
    fun launchQuickApp(app: QuickApp): Boolean
    fun ensureEmbeddedTileCountLoaded()
    fun rescanExternalMaps()
    fun calibrateOdometerKm(valueKm: Double, isDelta: Boolean)
    fun calibrateServiceDoneKm(valueKm: Double, isDelta: Boolean, kind: MaintenanceItemKind)
    fun markMaintenanceDone(kind: MaintenanceItemKind)
    fun restoreMaintenanceConfig(previous: MaintenanceConfig)
    fun setObdLiveEnabled(enabled: Boolean)
    fun requestObdBluetoothPermission()
    fun forceRefreshWeather()
    fun requestReadOnlyDtcScan()
    fun routeToSavedPlace(place: SavedPlace): Boolean
    fun openDestinationInPreferredNav(destLat: Double, destLon: Double, label: String = ""): Boolean
    fun exportSupportReport(input: HealthDiagnosticsInput): String
    fun exportTripsCsv(): TripCsvExportResult
    fun toggleFmRadioPlay()
    fun hasExistingBackup(): Boolean
    fun remainingBackupUndoMs(): Long
    val prefsHealthyFlow: StateFlow<Boolean>
    fun isPrefsHealthy(): Boolean
    fun openBluetoothSettings(): Boolean
}

internal object LacettiRootBridge {
    const val NO_GPS_FIX_PARKED_PIN_RU = "Нет GPS-фикса для сохранения метки парковки"
    const val PARKED_PIN_SAVED_RU = "Метка парковки сохранена"
    const val PARKED_PIN_SAVE_FAILED_RU = "Не удалось сохранить метку парковки"

    fun resolveTopModalLayer(vis: RootOverlayVisibility): RootOverlayLayer = when {
        vis.tier2SheetOpen -> RootOverlayLayer.TIER2_SHEET
        vis.widgetPickerOpen -> RootOverlayLayer.WIDGET_PICKER
        vis.savedPlacesOpen -> RootOverlayLayer.SAVED_PLACES
        vis.nightHighwayOpen -> RootOverlayLayer.NIGHT_HIGHWAY
        vis.customizerOpen -> RootOverlayLayer.CUSTOMIZER
        vis.pinPickerOpen -> RootOverlayLayer.PIN_PICKER
        vis.drawerOpen -> RootOverlayLayer.APP_DRAWER
        else -> RootOverlayLayer.DASHBOARD
    }

    fun isLayerOccluded(layer: RootOverlayLayer, vis: RootOverlayVisibility): Boolean =
        layer != resolveTopModalLayer(vis)

    /** BUG-008: Universal mute signals FM Radio ONLY when transitioning into mute while FM is playing. */
    fun shouldSignalFmRadioOnUniversalMute(radioState: RadioState): Boolean = radioState.isPlaying

    fun shouldSignalFmRadioOnUniversalMute(radioState: RadioState, isCurrentlyMuted: Boolean): Boolean =
        !isCurrentlyMuted && radioState.isPlaying

    fun executeUniversalMute(
        radioState: RadioState,
        toggleAudioMute: ((() -> Unit)?) -> Boolean,
        toggleFmPlay: () -> Unit
    ): Boolean = executeUniversalMute(radioState, isCurrentlyMuted = false, toggleAudioMute = toggleAudioMute, toggleFmPlay = toggleFmPlay)

    fun executeUniversalMute(
        radioState: RadioState,
        isCurrentlyMuted: Boolean,
        toggleAudioMute: ((() -> Unit)?) -> Boolean,
        toggleFmPlay: () -> Unit
    ): Boolean {
        val fmCallback: (() -> Unit)? = if (shouldSignalFmRadioOnUniversalMute(radioState, isCurrentlyMuted)) toggleFmPlay else null
        return toggleAudioMute(fmCallback)
    }

    /**
     * BUG-004: Synchronizes live OS STREAM_MUSIC state before evaluating mute direction and guards
     * FM radio mute strictly on post-sync transition into muted state while FM is playing.
     */
    fun executeUniversalMuteWithSystemSync(
        radioState: RadioState,
        syncAudioVolume: () -> AudioVolumeState,
        toggleAudioMute: ((() -> Unit)?) -> Boolean,
        currentAudioState: () -> AudioVolumeState,
        toggleFmPlay: () -> Unit
    ): Boolean {
        val synced = syncAudioVolume()
        val fmCallback: (() -> Unit)? = if (!synced.isMuted && radioState.isPlaying) {
            {
                if (currentAudioState().isMuted) {
                    toggleFmPlay()
                }
            }
        } else {
            null
        }
        return toggleAudioMute(fmCallback)
    }

    /**
     * CONCURRENCY-009: Resolves manual fill-up average fuel consumption off the Main thread when
     * Trip A auto-archives on cold boot before TripHistoryStore completes async hydration.
     */
    fun resolveFillupsAvgFuelForAutoArchive(
        liveFillups: List<FuelFillupRecord>,
        fillupsFile: File
    ): Double? {
        FuelEconomyEstimator.averageManualLPer100Km(liveFillups)?.let { return it }
        if (liveFillups.isNotEmpty()) return null
        val maxBytes = 32 * 1024
        val bytes = AtomicJsonFileStore.readAtomicBytes(
            sourceFile = fillupsFile,
            maxBytes = maxBytes,
            validator = { b ->
                b.isNotEmpty() && b.size <= maxBytes &&
                    DataJsonSecurity.isSafeJsonPayload(String(b, StandardCharsets.UTF_8), maxUtf8Bytes = maxBytes)
            }
        ) ?: return null
        val decoded = runCatching {
            FuelEconomyEstimator.decodeFillupsJson(String(bytes, StandardCharsets.UTF_8))
        }.getOrDefault(emptyList())
        return FuelEconomyEstimator.averageManualLPer100Km(decoded)
    }

    /** BUG-090: Require telemetry.hasFix + valid Mercator coords and surface both sync & async write failures. */
    fun executeSaveParkedPinNow(
        telemetry: TelemetryState,
        nowEpochMs: Long,
        recordPin: (Double, Double, Long, () -> Unit) -> Boolean,
        postNotice: (String, Boolean) -> Unit
    ): Boolean {
        if (!telemetry.hasFix || !GeoCoordBounds.isValidMercatorCoord(telemetry.lat, telemetry.lon)) {
            postNotice(NO_GPS_FIX_PARKED_PIN_RU, true)
            return false
        }
        val accepted = recordPin(telemetry.lat, telemetry.lon, nowEpochMs) {
            postNotice(PARKED_PIN_SAVE_FAILED_RU, true)
        }
        if (accepted) {
            postNotice(PARKED_PIN_SAVED_RU, false)
        } else {
            postNotice(PARKED_PIN_SAVE_FAILED_RU, true)
        }
        return accepted
    }

    /** UX-103: Route to Home place, or open SavedPlaces with an informative Russian CockpitNotice when Home is unset. */
    fun executeRouteToHomeOrOpen(
        routeToHome: () -> Boolean,
        openSavedPlaces: () -> Unit,
        postNotice: (String) -> Unit
    ): Boolean {
        if (routeToHome()) return true
        openSavedPlaces()
        postNotice("Точка «Дом» не задана — сохраните место со значком Дома")
        return false
    }

    /** UX-105: When Car Scanner is not installed, fall back to built-in OBD_DTC_FUEL sheet unless Drive-Lock is active. */
    fun resolveCarScannerLaunchFallback(launched: Boolean, driveLockActive: Boolean): Tier2SheetKind? =
        if (!launched && !driveLockActive) Tier2SheetKind.OBD_DTC_FUEL else null

    fun createOverlayHandle(app: LacettiApp): RootOverlayHandle = object : RootOverlayHandle {
        override val weatherFlow: StateFlow<WeatherInfo?> get() = app.weatherFlow
        override val dailyForecastFlow: StateFlow<List<DailyWeatherForecast>> get() = app.dailyForecastFlow
        override val weatherRefreshingFlow: StateFlow<Boolean> get() = app.weatherRefreshingFlow
        override val telemetryFlow: StateFlow<TelemetryState> get() = app.telemetryHub.state
        override val obdFlow: StateFlow<ObdLiveState> get() = app.obdStateFlow
        override val obdPermissionDeniedFlow: StateFlow<Boolean> get() = app.obdPermissionDenied
        override val tileStatusFlow: StateFlow<TileEngineStatus> get() = app.tileRepository.status
        override val mediaFlow: StateFlow<MediaState> get() = app.navMediaHub.media
        override val radioFlow: StateFlow<RadioState> get() = app.radioStateFlow
        override val audioVolumeFlow: StateFlow<AudioVolumeState> get() = app.cockpit.audioVolumeState
        override val tripHistoryFlow: StateFlow<TripHistorySnapshot> get() = app.cockpit.tripHistoryState
        override val fillupsFlow: StateFlow<List<FuelFillupRecord>> get() = app.cockpit.fillupsState
        override val installedAppsFlow: StateFlow<List<InstalledApp>> get() = app.appCatalog.apps
        override val backupUndoExpiresAtMonoFlow: StateFlow<Long> get() = app.cockpit.backupUndoExpiresAtMonoMs

        override fun applyPrefCommand(cmd: CockpitPrefCommand): Int = app.cockpit.applyPrefCommand(cmd)
        override fun applyTier2Command(cmd: CockpitTier2Command): Boolean {
            if (cmd is CockpitTier2Command.ToggleAudioMute) {
                return executeUniversalMuteWithSystemSync(
                    radioState = app.radioStateFlow.value,
                    syncAudioVolume = {
                        app.cockpit.applyTier2Command(CockpitTier2Command.SyncAudioVolume)
                        app.cockpit.audioVolumeState.value
                    },
                    toggleAudioMute = { fmCb ->
                        app.cockpit.applyTier2Command(CockpitTier2Command.ToggleAudioMute(fmCb))
                    },
                    currentAudioState = { app.cockpit.audioVolumeState.value },
                    toggleFmPlay = { app.controlRadio(togglePlay = true) }
                )
            }
            return app.cockpit.applyTier2Command(cmd)
        }
        override fun launchQuickApp(appTarget: QuickApp): Boolean = app.launchQuickApp(appTarget)
        override fun ensureEmbeddedTileCountLoaded() { app.tileRepository.ensureEmbeddedTileCountLoaded() }
        override fun rescanExternalMaps() { app.tileRepository.rescanStorage() }
        override fun calibrateOdometerKm(valueKm: Double, isDelta: Boolean) { app.calibrateOdometerKm(valueKm, isDelta) }
        override fun calibrateServiceDoneKm(valueKm: Double, isDelta: Boolean, kind: MaintenanceItemKind) {
            app.calibrateServiceDoneKm(valueKm, isDelta, kind)
        }
        override fun markMaintenanceDone(kind: MaintenanceItemKind) { app.markMaintenanceDone(kind) }
        override fun restoreMaintenanceConfig(previous: MaintenanceConfig) { app.restoreMaintenanceConfig(previous) }
        override fun setObdLiveEnabled(enabled: Boolean) { app.setObdLiveEnabled(enabled) }
        override fun requestObdBluetoothPermission() { app.requestObdBluetoothPermission() }
        override fun forceRefreshWeather() { app.forceRefreshWeather() }
        override fun requestReadOnlyDtcScan() { app.requestReadOnlyDtcScan() }
        override fun routeToSavedPlace(place: SavedPlace): Boolean = app.routeToSavedPlace(place)
        override fun openDestinationInPreferredNav(destLat: Double, destLon: Double, label: String): Boolean =
            app.openActiveRouteInYandex(preferExplicitUri = true, destLat = destLat, destLon = destLon, destLabel = label)
        override fun exportSupportReport(input: HealthDiagnosticsInput): String = app.cockpit.exportSupportReport(
            BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, Build.MODEL ?: "YT5760B", input
        ).summaryRu
        override fun exportTripsCsv(): TripCsvExportResult = app.cockpit.exportTripsCsv()
        override fun toggleFmRadioPlay() { app.controlRadio(togglePlay = true) }
        override fun hasExistingBackup(): Boolean = app.hasExistingBackup()
        override fun remainingBackupUndoMs(): Long = app.cockpit.remainingBackupUndoMs()
        override val prefsHealthyFlow: StateFlow<Boolean> get() = app.cockpit.prefsHealthyState
        override fun isPrefsHealthy(): Boolean = app.cockpit.isPrefsHealthy()
        override fun openBluetoothSettings(): Boolean = app.openBluetoothSettings()
    }
}
