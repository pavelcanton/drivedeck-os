package tools.hulauncher

import android.os.Build
import androidx.compose.runtime.Composable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    app: LacettiApp,
    action: CustomizerAction,
    onToggleEditMode: () -> Unit,
    onPickAppWidget: () -> Unit,
    onClearAppWidget: () -> Unit,
    onOpenNotifAccess: () -> Unit,
    onOpenWriteSettings: () -> Unit,
    onOpenTier2Sheet: (Tier2SheetKind) -> Unit
) {
    when (action) {
        is CustomizerAction.SelectSkin -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetSkin(action.skin)) }
        is CustomizerAction.SelectThemeOverride -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetThemeOverride(action.mode)) }
        is CustomizerAction.ToggleWallpaper -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetWallpaper(action.enabled)) }
        is CustomizerAction.SelectAccentHue -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetAccentHue(action.hue)) }
        is CustomizerAction.SelectTextTintMode -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetTextTintMode(action.mode)) }
        is CustomizerAction.SelectTextHue -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetTextHue(action.hue)) }
        is CustomizerAction.EditLayout -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.EditLayout(action.command)) }
        CustomizerAction.ToggleEditMode -> onToggleEditMode()
        CustomizerAction.PickAppWidget -> onPickAppWidget()
        CustomizerAction.ClearAppWidget -> onClearAppWidget()
        is CustomizerAction.System -> when (val sys = action.action) {
            SystemTabAction.OpenNotifAccess -> onOpenNotifAccess()
            SystemTabAction.OpenSettings -> app.launchQuickApp(QuickApp.SETTINGS)
            SystemTabAction.OpenDsp -> app.launchQuickApp(QuickApp.DSP)
            SystemTabAction.EnsureTileCountLoaded -> app.tileRepository.ensureEmbeddedTileCountLoaded()
            is SystemTabAction.SetServiceIntervalHours -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetServiceIntervalHours(sys.hours)) }
            is SystemTabAction.AdjustOdometerKm -> app.calibrateOdometerKm(sys.deltaKm, isDelta = true)
            is SystemTabAction.SetExactOdometerKm -> app.calibrateOdometerKm(sys.km, isDelta = false)
            is SystemTabAction.AdjustServiceDoneKm -> app.calibrateServiceDoneKm(sys.deltaKm, isDelta = true, kind = MaintenanceItemKind.OIL)
            is SystemTabAction.MarkMaintenanceDone -> app.markMaintenanceDone(sys.kind)
            is SystemTabAction.RestoreMaintenanceConfig -> app.restoreMaintenanceConfig(sys.previousConfig)
            is SystemTabAction.SetMaintenanceIntervalKm -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetMaintenanceIntervalKm(sys.kind, sys.km)) }
            is SystemTabAction.SetMaintenanceDoneKm -> app.calibrateServiceDoneKm(sys.km, isDelta = false, kind = sys.kind)
            is SystemTabAction.SetOsagoExpiryEpochDay -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetOsagoExpiryEpochDay(sys.epochDay)) }
            is SystemTabAction.SelectSpeedLimit -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SelectSpeedLimit(sys.preset)) }
            is SystemTabAction.SelectAutoLaunch -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SelectAutoLaunch(sys.target)) }
            is SystemTabAction.ToggleObdLive -> app.setObdLiveEnabled(sys.enabled)
            SystemTabAction.RequestObdBluetoothPermission -> app.requestObdBluetoothPermission()
            is SystemTabAction.ToggleWarmupChime -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetWarmupChime(sys.enabled)) }
            is SystemTabAction.UpdateAutoBrightness -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.UpdateAutoBrightness(sys.config)) }
            SystemTabAction.OpenWriteSettingsPermission -> onOpenWriteSettings()
            is SystemTabAction.SetRadioCustomLabel -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetRadioCustomLabel(sys.freqTenths, sys.label)) }
            is SystemTabAction.SetVehicleName -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.SetVehicleName(sys.name)) }
            is SystemTabAction.UpdateSafetyAlerts -> { app.cockpit.applyPrefCommand(CockpitPrefCommand.UpdateSafetyAlerts(sys.config)) }
            SystemTabAction.RescanExternalMaps -> {
                app.tileRepository.rescanStorage()
                app.cockpit.applyTier2Command(CockpitTier2Command.PostNotice("Пересканирование SD-карты…"))
            }
            is SystemTabAction.OpenTier2Sheet -> onOpenTier2Sheet(sys.sheet)
        }
    }
}

@Composable
internal fun Tier2SheetBindingHost(
    app: LacettiApp,
    activeSheet: Tier2SheetKind,
    prefs: LauncherPrefs,
    driveLockActive: Boolean,
    onClose: () -> Unit
) {
    Tier2SheetHost(
        activeSheet = activeSheet,
        prefs = prefs,
        weatherFlow = app.weatherFlow,
        dailyForecastFlow = app.dailyForecastFlow,
        weatherRefreshingFlow = app.weatherRefreshingFlow,
        telemetryFlow = app.telemetryHub.state,
        obdFlow = app.obdStateFlow,
        obdPermissionDeniedFlow = app.obdPermissionDenied,
        tileStatusFlow = app.tileRepository.status,
        mediaFlow = app.navMediaHub.media,
        radioFlow = app.radioStateFlow,
        audioVolumeFlow = app.cockpit.audioVolumeState,
        tripHistoryFlow = app.cockpit.tripHistoryState,
        fillupsFlow = app.cockpit.fillupsState,
        installedAppsFlow = app.appCatalog.apps,
        driveLockActive = driveLockActive,
        onRefreshWeather = { app.forceRefreshWeather() },
        onRequestDtcScan = { app.requestReadOnlyDtcScan() },
        onEnableObd = { app.setObdLiveEnabled(true) },
        onOpenCarScanner = { onClose(); app.launchQuickApp(QuickApp.CAR_SCANNER) },
        onUpdateFuelCalibration = { cal -> app.cockpit.applyPrefCommand(CockpitPrefCommand.UpdateFuelCalibration(cal)) },
        onAddFillup = { odo, lit ->
            if (app.cockpit.applyTier2Command(CockpitTier2Command.AddFillup(odo, lit, System.currentTimeMillis()))) {
                app.cockpit.applyTier2Command(CockpitTier2Command.PostNotice("Заправка записана (${lit.toInt()} л)"))
            }
        },
        onClearFillups = { app.cockpit.applyTier2Command(CockpitTier2Command.ClearFillups) },
        onSaveParkedPinNow = {
            val t = readInitialState(app.telemetryHub.state)
            if (app.cockpit.applyTier2Command(CockpitTier2Command.RecordParkedPin(t.lat, t.lon, System.currentTimeMillis()))) {
                app.cockpit.applyTier2Command(CockpitTier2Command.PostNotice("Метка парковки сохранена"))
            }
        },
        onRouteToParkedPin = { pin ->
            app.routeToSavedPlace(SavedPlace("parked", pin.label, pin.lat, pin.lon, SavedPlaceIcon.PIN))
            onClose()
        },
        onOpenParkedInYandex = { pin ->
            onClose()
            app.openActiveRouteInYandex(preferExplicitUri = true, destLat = pin.lat, destLon = pin.lon)
        },
        onClearParkedPin = { app.cockpit.applyTier2Command(CockpitTier2Command.ClearParkedPin) },
        onClearTrips = { app.cockpit.applyTier2Command(CockpitTier2Command.ClearTrips) },
        onRescanExternalMaps = {
            app.tileRepository.rescanStorage()
            app.cockpit.applyTier2Command(CockpitTier2Command.PostNotice("Пересканирование SD-карты…"))
        },
        onExportSupportReport = { diagInput ->
            withContext(Dispatchers.IO) {
                app.cockpit.exportSupportReport(
                    BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, Build.MODEL ?: "YT5760B", diagInput
                ).summaryRu
            }
        },
        onToggleMute = { app.cockpit.applyTier2Command(CockpitTier2Command.ToggleAudioMute { app.controlRadio(togglePlay = true) }) },
        onStepVolume = { delta -> app.cockpit.applyTier2Command(CockpitTier2Command.StepAudioVolume(delta)) },
        onSetColdBootCapPct = { pct -> app.cockpit.applyPrefCommand(CockpitPrefCommand.SetColdBootVolumeCapPct(pct)) },
        onUpdatePreferredApps = { pa -> app.cockpit.applyPrefCommand(CockpitPrefCommand.UpdatePreferredApps(pa)) },
        onClose = onClose,
        onSyncAudioVolume = { app.cockpit.applyTier2Command(CockpitTier2Command.SyncAudioVolume) },
        onHasExistingBackup = { app.hasExistingBackup() }
    )
}
