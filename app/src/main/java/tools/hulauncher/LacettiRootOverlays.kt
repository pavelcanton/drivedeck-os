package tools.hulauncher

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tools.hulauncher.automotive.PreferredAppBindings
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.ui.components.readInitialState
import tools.hulauncher.ui.screens.CustomizerAction
import tools.hulauncher.ui.screens.SystemTabAction
import tools.hulauncher.ui.sheets.Tier2SheetHost
import tools.hulauncher.ui.sheets.Tier2SheetKind

internal fun dispatchCustomizerAction(
    handle: RootOverlayHandle,
    action: CustomizerAction,
    onToggleEditMode: () -> Unit,
    onPickAppWidget: () -> Unit,
    onClearAppWidget: () -> Unit,
    onOpenNotifAccess: () -> Unit,
    onOpenWriteSettings: () -> Unit,
    onOpenTier2Sheet: (Tier2SheetKind) -> Unit,
    onOpenSavedPlaces: () -> Unit = {}
) {
    when (action) {
        is CustomizerAction.SelectSkin -> { handle.applyPrefCommand(CockpitPrefCommand.SetSkin(action.skin)) }
        is CustomizerAction.SelectThemeOverride -> { handle.applyPrefCommand(CockpitPrefCommand.SetThemeOverride(action.mode)) }
        is CustomizerAction.ToggleWallpaper -> { handle.applyPrefCommand(CockpitPrefCommand.SetWallpaper(action.enabled)) }
        is CustomizerAction.SelectAccentHue -> { handle.applyPrefCommand(CockpitPrefCommand.SetAccentHue(action.hue)) }
        is CustomizerAction.SelectTextTintMode -> { handle.applyPrefCommand(CockpitPrefCommand.SetTextTintMode(action.mode)) }
        is CustomizerAction.SelectTextHue -> { handle.applyPrefCommand(CockpitPrefCommand.SetTextHue(action.hue)) }
        is CustomizerAction.EditLayout -> { handle.applyPrefCommand(CockpitPrefCommand.EditLayout(action.command)) }
        CustomizerAction.ToggleEditMode -> onToggleEditMode()
        CustomizerAction.PickAppWidget -> onPickAppWidget()
        CustomizerAction.ClearAppWidget -> onClearAppWidget()
        is CustomizerAction.System -> when (val sys = action.action) {
            SystemTabAction.OpenNotifAccess -> onOpenNotifAccess()
            SystemTabAction.OpenSettings -> handle.launchQuickApp(QuickApp.SETTINGS)
            SystemTabAction.OpenDsp -> handle.launchQuickApp(QuickApp.DSP)
            SystemTabAction.EnsureTileCountLoaded -> handle.ensureEmbeddedTileCountLoaded()
            is SystemTabAction.SetServiceIntervalHours -> { handle.applyPrefCommand(CockpitPrefCommand.SetServiceIntervalHours(sys.hours)) }
            is SystemTabAction.AdjustOdometerKm -> handle.calibrateOdometerKm(sys.deltaKm, isDelta = true)
            is SystemTabAction.SetExactOdometerKm -> handle.calibrateOdometerKm(sys.km, isDelta = false)
            is SystemTabAction.AdjustServiceDoneKm -> handle.calibrateServiceDoneKm(sys.deltaKm, isDelta = true, kind = MaintenanceItemKind.OIL)
            is SystemTabAction.MarkMaintenanceDone -> handle.markMaintenanceDone(sys.kind)
            is SystemTabAction.RestoreMaintenanceConfig -> handle.restoreMaintenanceConfig(sys.previousConfig)
            is SystemTabAction.SetMaintenanceIntervalKm -> { handle.applyPrefCommand(CockpitPrefCommand.SetMaintenanceIntervalKm(sys.kind, sys.km)) }
            is SystemTabAction.SetMaintenanceDoneKm -> handle.calibrateServiceDoneKm(sys.km, isDelta = false, kind = sys.kind)
            is SystemTabAction.SetOsagoExpiryEpochDay -> { handle.applyPrefCommand(CockpitPrefCommand.SetOsagoExpiryEpochDay(sys.epochDay)) }
            is SystemTabAction.SelectSpeedLimit -> { handle.applyPrefCommand(CockpitPrefCommand.SelectSpeedLimit(sys.preset)) }
            is SystemTabAction.SelectAutoLaunch -> { handle.applyPrefCommand(CockpitPrefCommand.SelectAutoLaunch(sys.target)) }
            is SystemTabAction.ToggleObdLive -> handle.setObdLiveEnabled(sys.enabled)
            SystemTabAction.RequestObdBluetoothPermission -> handle.requestObdBluetoothPermission()
            is SystemTabAction.ToggleWarmupChime -> { handle.applyPrefCommand(CockpitPrefCommand.SetWarmupChime(sys.enabled)) }
            is SystemTabAction.UpdateAutoBrightness -> { handle.applyPrefCommand(CockpitPrefCommand.UpdateAutoBrightness(sys.config)) }
            SystemTabAction.OpenWriteSettingsPermission -> onOpenWriteSettings()
            is SystemTabAction.SetRadioCustomLabel -> { handle.applyPrefCommand(CockpitPrefCommand.SetRadioCustomLabel(sys.freqTenths, sys.label)) }
            is SystemTabAction.SetVehicleName -> { handle.applyPrefCommand(CockpitPrefCommand.SetVehicleName(sys.name)) }
            is SystemTabAction.UpdateSafetyAlerts -> { handle.applyPrefCommand(CockpitPrefCommand.UpdateSafetyAlerts(sys.config)) }
            SystemTabAction.RescanExternalMaps -> {
                handle.rescanExternalMaps()
                handle.applyTier2Command(CockpitTier2Command.PostNotice("Пересканирование SD-карты…"))
            }
            is SystemTabAction.OpenTier2Sheet -> onOpenTier2Sheet(sys.sheet)
            SystemTabAction.OpenBluetoothSettings -> { handle.openBluetoothSettings() }
            SystemTabAction.OpenSavedPlaces -> onOpenSavedPlaces()
        }
    }
}

@Composable
internal fun Tier2SheetBindingHost(
    handle: RootOverlayHandle,
    activeSheet: Tier2SheetKind,
    prefs: LauncherPrefs,
    driveLockActive: Boolean,
    onDriveLockBlocked: () -> Unit,
    onClose: () -> Unit
) {
    val latestDriveLock by rememberUpdatedState(driveLockActive)
    val latestBlocked by rememberUpdatedState(onDriveLockBlocked)

    fun guard(action: Tier2DriveLockAction, block: () -> Unit) {
        if (DriveLockPolicy.isTier2ActionBlocked(action, latestDriveLock)) latestBlocked() else block()
    }

    val preferredNavLabel = PreferredAppBindings.resolveNavChipShortLabelRu(prefs.preferredApps.navigationPackage)

    Tier2SheetHost(
        activeSheet = activeSheet,
        prefs = prefs,
        weatherFlow = handle.weatherFlow,
        dailyForecastFlow = handle.dailyForecastFlow,
        weatherRefreshingFlow = handle.weatherRefreshingFlow,
        telemetryFlow = handle.telemetryFlow,
        obdFlow = handle.obdFlow,
        obdPermissionDeniedFlow = handle.obdPermissionDeniedFlow,
        tileStatusFlow = handle.tileStatusFlow,
        mediaFlow = handle.mediaFlow,
        radioFlow = handle.radioFlow,
        audioVolumeFlow = handle.audioVolumeFlow,
        tripHistoryFlow = handle.tripHistoryFlow,
        fillupsFlow = handle.fillupsFlow,
        installedAppsFlow = handle.installedAppsFlow,
        driveLockActive = driveLockActive,
        onRefreshWeather = { guard(Tier2DriveLockAction.REFRESH_WEATHER) { handle.forceRefreshWeather() } },
        onRequestDtcScan = { guard(Tier2DriveLockAction.REQUEST_DTC_SCAN) { handle.requestReadOnlyDtcScan() } },
        onEnableObd = { guard(Tier2DriveLockAction.REQUEST_DTC_SCAN) { handle.setObdLiveEnabled(true) } },
        onOpenCarScanner = {
            guard(Tier2DriveLockAction.OPEN_CAR_SCANNER_FROM_SHEET) {
                onClose()
                handle.launchQuickApp(QuickApp.CAR_SCANNER)
            }
        },
        onUpdateFuelCalibration = { cal ->
            guard(Tier2DriveLockAction.UPDATE_FUEL_CALIBRATION) {
                handle.applyPrefCommand(CockpitPrefCommand.UpdateFuelCalibration(cal))
            }
        },
        onAddFillup = { odo, lit ->
            guard(Tier2DriveLockAction.ADD_FILLUP) {
                if (handle.applyTier2Command(CockpitTier2Command.AddFillup(odo, lit, System.currentTimeMillis()))) {
                    handle.applyTier2Command(CockpitTier2Command.PostNotice("Заправка записана (${lit.toInt()} л)"))
                }
            }
        },
        onClearFillups = { guard(Tier2DriveLockAction.CLEAR_FILLUPS) { handle.applyTier2Command(CockpitTier2Command.ClearFillups) } },
        onSaveParkedPinNow = {
            guard(Tier2DriveLockAction.SAVE_PARKED_PIN) {
                val t = readInitialState(handle.telemetryFlow)
                LacettiRootBridge.executeSaveParkedPinNow(
                    telemetry = t,
                    nowEpochMs = System.currentTimeMillis(),
                    recordPin = { lat, lon, ts, onFail ->
                        handle.applyTier2Command(CockpitTier2Command.RecordParkedPin(lat, lon, ts, onFail))
                    },
                    postNotice = { msg, isErr ->
                        handle.applyTier2Command(CockpitTier2Command.PostNotice(msg, isError = isErr))
                    }
                )
            }
        },
        onRouteToParkedPin = { pin ->
            guard(Tier2DriveLockAction.ROUTE_TO_PARKED_PIN) {
                handle.routeToSavedPlace(SavedPlace("parked", pin.label, pin.lat, pin.lon, SavedPlaceIcon.PIN))
                onClose()
            }
        },
        onOpenParkedInYandex = { pin ->
            guard(Tier2DriveLockAction.OPEN_PARKED_IN_NAV) {
                onClose()
                handle.openDestinationInPreferredNav(pin.lat, pin.lon, pin.label)
            }
        },
        onClearParkedPin = { guard(Tier2DriveLockAction.CLEAR_PARKED_PIN) { handle.applyTier2Command(CockpitTier2Command.ClearParkedPin) } },
        onClearTrips = { guard(Tier2DriveLockAction.CLEAR_TRIPS) { handle.applyTier2Command(CockpitTier2Command.ClearTrips) } },
        onRescanExternalMaps = {
            guard(Tier2DriveLockAction.RESCAN_EXTERNAL_MAPS) {
                handle.rescanExternalMaps()
                handle.applyTier2Command(CockpitTier2Command.PostNotice("Пересканирование SD-карты…"))
            }
        },
        onExportSupportReport = { diagInput ->
            if (DriveLockPolicy.isTier2ActionBlocked(Tier2DriveLockAction.EXPORT_SUPPORT_REPORT, latestDriveLock)) {
                latestBlocked()
                DriveLockPolicy.NOTICE_RU
            } else {
                withContext(Dispatchers.IO) { handle.exportSupportReport(diagInput) }
            }
        },
        onToggleMute = {
            guard(Tier2DriveLockAction.TOGGLE_AUDIO_MUTE) {
                val radio = readInitialState(handle.radioFlow)
                val audioMuted = readInitialState(handle.audioVolumeFlow).isMuted
                LacettiRootBridge.executeUniversalMute(
                    radioState = radio,
                    isCurrentlyMuted = audioMuted,
                    toggleAudioMute = { fmCb -> handle.applyTier2Command(CockpitTier2Command.ToggleAudioMute(fmCb)) },
                    toggleFmPlay = handle::toggleFmRadioPlay
                )
            }
        },
        onStepVolume = { delta ->
            guard(Tier2DriveLockAction.STEP_AUDIO_VOLUME) {
                handle.applyTier2Command(CockpitTier2Command.StepAudioVolume(delta))
            }
        },
        onSetColdBootCapPct = { pct ->
            guard(Tier2DriveLockAction.SET_COLD_BOOT_CAP) {
                handle.applyPrefCommand(CockpitPrefCommand.SetColdBootVolumeCapPct(pct))
            }
        },
        onUpdatePreferredApps = { pa ->
            guard(Tier2DriveLockAction.UPDATE_PREFERRED_APPS) {
                handle.applyPrefCommand(CockpitPrefCommand.UpdatePreferredApps(pa))
            }
        },
        onClose = onClose,
        onSyncAudioVolume = { handle.applyTier2Command(CockpitTier2Command.SyncAudioVolume) },
        onHasExistingBackup = { handle.hasExistingBackup() },
        onDriveLockBlocked = latestBlocked,
        preferredNavLabel = preferredNavLabel,
        onExportTripsCsv = {
            if (DriveLockPolicy.isTier2ActionBlocked(Tier2DriveLockAction.EXPORT_TRIPS_CSV, latestDriveLock)) {
                latestBlocked()
                DriveLockPolicy.NOTICE_RU
            } else {
                val res = withContext(Dispatchers.IO) { handle.exportTripsCsv() }
                handle.applyTier2Command(CockpitTier2Command.PostNotice(res.summaryRu, isError = !res.success))
                res.summaryRu
            }
        },
        prefsHealthy = handle.prefsHealthyFlow.collectAsStateWithLifecycle().value,
        onOpenBluetoothSettings = { guard(Tier2DriveLockAction.REQUEST_DTC_SCAN) { handle.openBluetoothSettings() } }
    )
}
