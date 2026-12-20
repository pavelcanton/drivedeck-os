package tools.hulauncher

import android.os.Build
import androidx.compose.runtime.Composable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.QuickApp
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.ServiceSchedule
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
        is CustomizerAction.SelectSkin -> app.prefsStore.updatePrefs { it.copy(skin = action.skin) }
        is CustomizerAction.SelectThemeOverride -> app.prefsStore.updatePrefs { it.copy(themeOverride = action.mode) }
        is CustomizerAction.ToggleWallpaper -> app.prefsStore.updatePrefs { it.copy(wallpaperEnabled = action.enabled) }
        is CustomizerAction.SelectAccentHue -> app.prefsStore.updatePrefs { it.copy(accentHue = action.hue) }
        is CustomizerAction.SelectTextTintMode -> app.prefsStore.updatePrefs { it.copy(textTintMode = action.mode) }
        is CustomizerAction.SelectTextHue -> app.prefsStore.updatePrefs { it.copy(textHue = action.hue) }
        is CustomizerAction.EditLayout -> app.prefsStore.editLayout(action.command)
        CustomizerAction.ToggleEditMode -> onToggleEditMode()
        CustomizerAction.PickAppWidget -> onPickAppWidget()
        CustomizerAction.ClearAppWidget -> onClearAppWidget()
        is CustomizerAction.System -> when (val sys = action.action) {
            SystemTabAction.OpenNotifAccess -> onOpenNotifAccess()
            SystemTabAction.OpenSettings -> app.launchQuickApp(QuickApp.SETTINGS)
            SystemTabAction.OpenDsp -> app.launchQuickApp(QuickApp.DSP)
            SystemTabAction.EnsureTileCountLoaded -> app.tileRepository.ensureEmbeddedTileCountLoaded()
            is SystemTabAction.SetServiceIntervalHours -> app.prefsStore.updatePrefs {
                it.copy(maintenanceConfig = it.maintenanceConfig.copy(serviceIntervalHours = sys.hours))
            }
            is SystemTabAction.AdjustOdometerKm -> app.calibrateOdometerKm(sys.deltaKm, isDelta = true)
            is SystemTabAction.SetExactOdometerKm -> app.calibrateOdometerKm(sys.km, isDelta = false)
            is SystemTabAction.AdjustServiceDoneKm -> app.calibrateServiceDoneKm(sys.deltaKm, isDelta = true, kind = MaintenanceItemKind.OIL)
            is SystemTabAction.MarkMaintenanceDone -> app.markMaintenanceDone(sys.kind)
            is SystemTabAction.RestoreMaintenanceConfig -> app.restoreMaintenanceConfig(sys.previousConfig)
            is SystemTabAction.SetMaintenanceIntervalKm -> app.prefsStore.updatePrefs { cur ->
                cur.copy(maintenanceConfig = ServiceSchedule.withItemIntervalKm(cur.maintenanceConfig, sys.kind, sys.km))
            }
            is SystemTabAction.SetMaintenanceDoneKm -> app.calibrateServiceDoneKm(sys.km, isDelta = false, kind = sys.kind)
            is SystemTabAction.SetOsagoExpiryEpochDay -> app.prefsStore.updatePrefs {
                it.copy(maintenanceConfig = it.maintenanceConfig.copy(osagoExpiryEpochDay = sys.epochDay))
            }
            is SystemTabAction.SelectSpeedLimit -> app.prefsStore.updatePrefs { it.copy(speedLimitPreset = sys.preset) }
            is SystemTabAction.SelectAutoLaunch -> app.prefsStore.updatePrefs { it.copy(autoLaunchTarget = sys.target) }
            is SystemTabAction.ToggleObdLive -> app.setObdLiveEnabled(sys.enabled)
            SystemTabAction.RequestObdBluetoothPermission -> app.requestObdBluetoothPermission()
            is SystemTabAction.ToggleWarmupChime -> app.prefsStore.updatePrefs { it.copy(warmupChimeEnabled = sys.enabled) }
            is SystemTabAction.UpdateAutoBrightness -> app.prefsStore.updatePrefs {
                it.copy(autoBrightness = DriverAssistRules.sanitizeAutoBrightness(sys.config))
            }
            SystemTabAction.OpenWriteSettingsPermission -> onOpenWriteSettings()
            is SystemTabAction.SetRadioCustomLabel -> app.prefsStore.updatePrefs { cur ->
                cur.copy(radioCustomLabels = applyRadioCustomLabelEdit(cur.radioCustomLabels, sys.freqTenths, sys.label))
            }
            is SystemTabAction.SetVehicleName -> app.prefsStore.updatePrefs {
                it.copy(vehicleName = LauncherPrefs.sanitizeVehicleName(sys.name))
            }
            is SystemTabAction.UpdateSafetyAlerts -> app.prefsStore.updatePrefs {
                it.copy(safetyAlerts = DriverAssistRules.sanitizeSafetyAlerts(sys.config))
            }
            SystemTabAction.RescanExternalMaps -> {
                app.tileRepository.rescanStorage()
                app.tier2Runtime.postNotice("Пересканирование SD-карты…")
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
        audioVolumeFlow = app.tier2Runtime.audioVolumeState,
        tripHistoryFlow = app.tier2Runtime.tripHistoryState,
        fillupsFlow = app.tier2Runtime.fillupsState,
        installedAppsFlow = app.appCatalog.apps,
        driveLockActive = driveLockActive,
        onRefreshWeather = { app.forceRefreshWeather() },
        onRequestDtcScan = { app.requestReadOnlyDtcScan() },
        onEnableObd = { app.setObdLiveEnabled(true) },
        onOpenCarScanner = { onClose(); app.launchQuickApp(QuickApp.CAR_SCANNER) },
        onUpdateFuelCalibration = { cal -> app.prefsStore.updatePrefs { it.copy(fuelCalibration = cal) } },
        onAddFillup = { odo, lit ->
            if (app.tier2Runtime.addManualFillup(odo, lit, System.currentTimeMillis())) {
                app.tier2Runtime.postNotice("Заправка записана (${lit.toInt()} л)")
            }
        },
        onClearFillups = { app.tier2Runtime.clearManualFillups() },
        onSaveParkedPinNow = {
            val t = readInitialState(app.telemetryHub.state)
            if (app.tier2Runtime.recordParkedPin(t.lat, t.lon, System.currentTimeMillis())) {
                app.tier2Runtime.postNotice("Метка парковки сохранена")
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
        onClearParkedPin = { app.tier2Runtime.clearParkedPin() },
        onClearTrips = { app.tier2Runtime.clearTripEntries() },
        onRescanExternalMaps = {
            app.tileRepository.rescanStorage()
            app.tier2Runtime.postNotice("Пересканирование SD-карты…")
        },
        onExportSupportReport = { diagInput ->
            withContext(Dispatchers.IO) {
                app.tier2Runtime.exportSupportReport(
                    BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, Build.MODEL ?: "YT5760B", diagInput
                ).summaryRu
            }
        },
        onToggleMute = { app.tier2Runtime.toggleAudioMute { app.controlRadio(togglePlay = true) } },
        onStepVolume = { delta -> app.tier2Runtime.stepAudioVolume(delta) },
        onSetColdBootCapPct = { pct ->
            app.tier2Runtime.setColdBootVolumeCapPct(pct)
            app.prefsStore.updatePrefs { it.copy(coldBootVolumeCapPct = pct) }
        },
        onUpdatePreferredApps = { pa -> app.prefsStore.updatePrefs { it.copy(preferredApps = pa) } },
        onClose = onClose,
        onSyncAudioVolume = { app.tier2Runtime.syncAudioVolumeFromSystem() },
        onHasExistingBackup = { app.hasExistingBackup() }
    )
}
