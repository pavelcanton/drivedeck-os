package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.MilStatus
import tools.hulauncher.domain.ObdGaugePreset
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.SpeedAlertState
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.ui.components.KeypadKey
import tools.hulauncher.ui.components.applyKeypadKey
import tools.hulauncher.ui.components.parseKeypadInt
import tools.hulauncher.ui.theme.buildLacettiPalette
import tools.hulauncher.ui.theme.hsvColor
import java.io.File
import java.nio.file.Files

class DriverFeaturesAndObdTest {

    @Test
    fun maintenanceTrackerComputesAlertsOdometerAndOilResetCleanly() {
        val baseCfg = MaintenanceConfig(
            odometerBaseKm = 140_000.0,
            serviceIntervalKm = 7_500,
            serviceIntervalHours = 250,
            serviceStartOdoKm = 140_000.0,
            serviceStartEngineSec = 0L
        )

        // OK state well below thresholds
        val ok = MaintenanceTracker.computeStatus(baseCfg, gpsAccumulatedKm = 3_200.0, totalEngineSeconds = 100L * 3600L)
        assertEquals(143_200.0, ok.totalOdometerKm, 0.01)
        assertEquals(3_200.0, ok.serviceDoneKm, 0.01)
        assertEquals(4_300.0, ok.serviceRemainingKm, 0.01)
        assertEquals(100.0, ok.serviceDoneHours, 0.01)
        assertEquals(ServiceAlertLevel.OK, ok.alertLevel)
        assertEquals("143 200", MaintenanceTracker.formatKmInteger(ok.totalOdometerKm))

        // WARNING when remaining <= 500 km
        val warnKm = MaintenanceTracker.computeStatus(baseCfg, gpsAccumulatedKm = 7_050.0, totalEngineSeconds = 50L * 3600L)
        assertEquals(ServiceAlertLevel.WARNING, warnKm.alertLevel)

        // WARNING when remaining <= 20 moto-hours (even if km is low — Siberian winter warmups!)
        val warnHours = MaintenanceTracker.computeStatus(baseCfg, gpsAccumulatedKm = 2_000.0, totalEngineSeconds = 235L * 3600L)
        assertEquals(ServiceAlertLevel.WARNING, warnHours.alertLevel)

        // OVERDUE when either km or moto-hours reaches limit
        val overdueKm = MaintenanceTracker.computeStatus(baseCfg, gpsAccumulatedKm = 7_500.0, totalEngineSeconds = 100L * 3600L)
        assertEquals(ServiceAlertLevel.OVERDUE, overdueKm.alertLevel)
        val overdueHours = MaintenanceTracker.computeStatus(baseCfg, gpsAccumulatedKm = 1_500.0, totalEngineSeconds = 250L * 3600L)
        assertEquals(ServiceAlertLevel.OVERDUE, overdueHours.alertLevel)

        // Marking oil changed resets km & moto-hours since service to 0 without altering total odometer
        val afterOil = MaintenanceTracker.markOilChanged(baseCfg, gpsAccumulatedKm = 7_600.0, totalEngineSeconds = 260L * 3600L)
        val freshStatus = MaintenanceTracker.computeStatus(afterOil, gpsAccumulatedKm = 7_600.0, totalEngineSeconds = 260L * 3600L)
        assertEquals(147_600.0, freshStatus.totalOdometerKm, 0.01)
        assertEquals(0.0, freshStatus.serviceDoneKm, 0.01)
        assertEquals(0.0, freshStatus.serviceDoneHours, 0.01)
        assertEquals(ServiceAlertLevel.OK, freshStatus.alertLevel)
    }

    @Test
    fun maintenanceOdometerCalibrationPreservesServiceDoneAndSanitizesBadInputs() {
        val cfg = MaintenanceConfig(
            odometerBaseKm = 100_000.0,
            serviceIntervalKm = 7_500,
            serviceIntervalHours = 250,
            serviceStartOdoKm = 98_800.0
        )
        // Currently: total = 100,200 km, service done = 1,400 km. Sync real cluster to 142,500 km.
        val synced = MaintenanceTracker.withDisplayedOdometerKm(cfg, gpsAccumulatedKm = 200.0, desiredDisplayedOdoKm = 142_500.0)
        val status = MaintenanceTracker.computeStatus(synced, gpsAccumulatedKm = 200.0, totalEngineSeconds = 0L)
        assertEquals(142_500.0, status.totalOdometerKm, 0.01)
        assertEquals("Calibrating dashboard odometer must keep oil-service progress intact", 1_400.0, status.serviceDoneKm, 0.01)

        // Regression: clamping odometerBaseKm at 0 must NOT add phantom km to serviceDoneKm
        val zeroBaseCfg = MaintenanceConfig(
            odometerBaseKm = 0.0,
            serviceIntervalKm = 7_500,
            serviceIntervalHours = 250,
            serviceStartOdoKm = 1_500.0
        )
        val clampedAttempt = MaintenanceTracker.withDisplayedOdometerKm(
            zeroBaseCfg,
            gpsAccumulatedKm = 2_000.0,
            desiredDisplayedOdoKm = 1_000.0
        )
        val clampedStatus = MaintenanceTracker.computeStatus(clampedAttempt, gpsAccumulatedKm = 2_000.0, totalEngineSeconds = 0L)
        assertEquals(2_000.0, clampedStatus.totalOdometerKm, 0.01)
        assertEquals("Clamped odometerBaseKm must preserve serviceDoneKm=500 without phantom wear", 500.0, clampedStatus.serviceDoneKm, 0.01)

        // Setting "already drove 1,500 km since oil change" even from fresh 0 km odometer
        val withOffset = MaintenanceTracker.withServiceDoneKm(MaintenanceConfig(), gpsAccumulatedKm = 0.0, alreadyDrivenKm = 1_500.0)
        val offsetStatus = MaintenanceTracker.computeStatus(withOffset, gpsAccumulatedKm = 0.0, totalEngineSeconds = 0L)
        assertEquals(1_500.0, offsetStatus.serviceDoneKm, 0.01)

        // Regression: NaN/Infinity calibration inputs must preserve existing odometer (NEVER wipe to 0)
        val preservedOdo = MaintenanceTracker.withDisplayedOdometerKm(synced, gpsAccumulatedKm = 200.0, desiredDisplayedOdoKm = Double.NaN)
        assertEquals(synced, preservedOdo)
        val preservedSvc = MaintenanceTracker.withServiceDoneKm(synced, gpsAccumulatedKm = 200.0, alreadyDrivenKm = Double.POSITIVE_INFINITY)
        assertEquals(synced, preservedSvc)

        // NaN / Infinity / Long.MAX_VALUE / out-of-range config values sanitize safely
        val sanitized = MaintenanceTracker.sanitizeConfig(
            MaintenanceConfig(
                odometerBaseKm = Double.NaN,
                serviceIntervalKm = 10,
                serviceIntervalHours = 99_999,
                serviceStartOdoKm = Double.POSITIVE_INFINITY,
                serviceStartEngineSec = Long.MAX_VALUE
            )
        )
        assertEquals(0.0, sanitized.odometerBaseKm, 0.001)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, sanitized.serviceIntervalKm)
        assertEquals(MaintenanceConfig.MAX_INTERVAL_HOURS, sanitized.serviceIntervalHours)
        assertEquals(0.0, sanitized.serviceStartOdoKm, 0.001)
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, sanitized.serviceStartEngineSec)

        // TripCardMode full cycle
        assertEquals(TripCardMode.SERVICE, TripCardMode.TRIP.next())
        assertEquals(TripCardMode.ODOMETER, TripCardMode.SERVICE.next())
        assertEquals(TripCardMode.TRIP, TripCardMode.ODOMETER.next())
    }

    @Test
    fun telemetryHubTracksLifetimeDistanceAndMotoHoursAcrossTripResetsAndDeepSleep() {
        val persisted = mutableListOf<Pair<Double, Long>>()
        val hub = TelemetryHub(
            initialLat = 55.354968,
            initialLon = 86.087314,
            initialLifetimeGpsKm = 100.0,
            initialLifetimeEngineSec = 3600L,
            onPersistLifetimeCounters = { km, sec -> persisted += km to sec }
        )

        // Move ~1.11 km north (0.01 deg lat) over 60s -> lifetimeGpsKm advances & persists, moto-hours accumulate
        hub.onLocationUpdate(
            lat = 55.354968, lon = 86.087314, speedMetersPerSec = 18f, hasSpeed = true,
            bearingDegRaw = 0f, hasBearing = true, accuracyMeters = 5f,
            monotonicMs = 10_000L, epochMs = 1_000_000L
        )
        for (step in 1..6) {
            hub.onLocationUpdate(
                lat = 55.354968 + step * 0.0018, lon = 86.087314, speedMetersPerSec = 20f, hasSpeed = true,
                bearingDegRaw = 0f, hasBearing = true, accuracyMeters = 5f,
                monotonicMs = 10_000L + step * 10_000L, epochMs = 1_000_000L + step * 10_000L
            )
        }
        val midState = hub.state.value
        assertTrue("Lifetime GPS km should increase by > 1 km, got ${midState.lifetimeGpsKm}", midState.lifetimeGpsKm > 101.0)
        assertEquals("60s of live driving should add 60 engine seconds", 3660L, midState.lifetimeEngineSec)
        assertTrue("Should have auto-persisted after crossing 0.5 km / 60s threshold", persisted.isNotEmpty())

        // Resetting Trip A must NOT reset lifetime odometer or moto-hours
        val beforeResetKm = midState.lifetimeGpsKm
        hub.resetTrip(70_000L)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 0.001)
        assertEquals(beforeResetKm, hub.state.value.lifetimeGpsKm, 0.001)

        // Idle warmup watchdog ticks (15s each) continue accumulating moto-hours
        hub.checkSignalFreshness(85_000L)
        hub.checkSignalFreshness(100_000L)
        assertEquals(3690L, hub.state.value.lifetimeEngineSec)

        // Deep sleep / ACC-off gap (> 30s) and out-of-order backward timestamps must NOT alter moto-hours
        hub.checkSignalFreshness(100_000L + 3_600_000L)
        assertEquals("1-hour suspend gap must not inflate moto-hours", 3690L, hub.state.value.lifetimeEngineSec)
        hub.checkSignalFreshness(90_000L)
        assertEquals("Backward timestamp must not advance or corrupt moto-hours", 3690L, hub.state.value.lifetimeEngineSec)

        // Flush persists sub-threshold remainder; restore clamps Long.MAX_VALUE safely AND persists restored counters
        val persistCountBefore = persisted.size
        hub.syncLifetimeCounters()
        assertEquals(persistCountBefore + 1, persisted.size)

        hub.syncLifetimeCounters(restoreGpsKm = 5_432.1, restoreEngineSec = Long.MAX_VALUE)
        assertEquals(5_432.1, hub.state.value.lifetimeGpsKm, 0.001)
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, hub.state.value.lifetimeEngineSec)
        assertEquals(5_432.1, persisted.last().first, 0.001)
        assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, persisted.last().second)
    }

    @Test
    fun driverAssistRulesEvaluateSpeedThresholdsAndSiberianBlackIceAccurately() {
        assertEquals(SpeedLimitPreset.HIGHWAY_108, SpeedLimitPreset.CITY_78.next())
        assertEquals(SpeedLimitPreset.EXPRESS_128, SpeedLimitPreset.HIGHWAY_108.next())
        assertEquals(SpeedLimitPreset.OFF, SpeedLimitPreset.EXPRESS_128.next())
        assertEquals(SpeedLimitPreset.CITY_78, SpeedLimitPreset.OFF.next())

        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(72, SpeedLimitPreset.CITY_78))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(73, SpeedLimitPreset.CITY_78))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(77, SpeedLimitPreset.CITY_78))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(78, SpeedLimitPreset.CITY_78))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(120, SpeedLimitPreset.HIGHWAY_108))
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(150, SpeedLimitPreset.OFF))

        // Black ice: wet/fog -5..+3 -> HIGH, dry -4..+3 -> CAUTION, outside -> NONE
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(tempC = 0, wmoCode = 61))
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(tempC = -5, wmoCode = 73))
        assertEquals(BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(tempC = 3, wmoCode = 45))
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(tempC = -4, wmoCode = 0))
        assertEquals(BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(tempC = 2, wmoCode = 3))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(tempC = -5, wmoCode = 0))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(tempC = 4, wmoCode = 61))
        assertEquals(BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(tempC = -18, wmoCode = 75))
    }

    @Test
    fun elm327ProtocolParsesObdBleFramesVoltageCoolantRpmAndCapsBuffer() {
        assertEquals("OBD BLE", Elm327Protocol.matchObdDeviceName("OBD BLE"))
        assertEquals("Vgate iCar Pro", Elm327Protocol.matchObdDeviceName("Vgate iCar Pro"))
        assertEquals("ELM327 v1.5", Elm327Protocol.matchObdDeviceName("ELM327 v1.5"))
        assertEquals("OBD BLE", Elm327Protocol.matchObdDeviceName("OBD\r\nBLE"))
        assertNull("Must NOT falsely match substring ELM in unrelated names", Elm327Protocol.matchObdDeviceName("Wilhelm Headset"))
        assertNull(Elm327Protocol.matchObdDeviceName("Helmet BT"))
        assertNull(Elm327Protocol.matchObdDeviceName("POCO X6 Pro 5G"))
        assertNull(Elm327Protocol.matchObdDeviceName("CarBT"))
        assertNull(Elm327Protocol.matchObdDeviceName(null))

        // Standard SIG services rejected in generic GATT fallback; byte slicing bounded
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("00001800-0000-1000-8000-00805f9b34fb"))
        assertTrue(Elm327Protocol.isStandardBluetoothSigService("0000180f-0000-1000-8000-00805f9b34fb"))
        assertFalse(Elm327Protocol.isStandardBluetoothSigService("0000fff0-0000-1000-8000-00805f9b34fb"))
        assertEquals(Elm327Protocol.MAX_RX_BUFFER_CHARS, Elm327Protocol.decodeBoundedAsciiChunk(ByteArray(2048) { 'A'.code.toByte() }).length)

        // Multi-chunk BLE frame assembly
        val rx = StringBuilder()
        assertNull(Elm327Protocol.appendAndExtractFrame(rx, "41 05 "))
        val frame = Elm327Protocol.appendAndExtractFrame(rx, "7B\r\r>")
        assertNotNull(frame)
        assertEquals(83, Elm327Protocol.parseCoolantTempC(frame!!))

        // OOM guard: flooding garbage without '>' stays strictly bounded <= MAX_RX_BUFFER_CHARS
        val flood = StringBuilder()
        repeat(20) {
            assertNull(Elm327Protocol.appendAndExtractFrame(flood, "X".repeat(200)))
            assertTrue(flood.length <= Elm327Protocol.MAX_RX_BUFFER_CHARS)
        }

        // Voltage parsing & bounds (including ELM327 brownout version banner before voltage!)
        assertEquals(14.2, Elm327Protocol.parseBatteryVoltage("14.2V")!!, 0.01)
        assertEquals(12.6, Elm327Protocol.parseBatteryVoltage("ATRV\r12,6 V\r")!!, 0.01)
        assertEquals(14.1, Elm327Protocol.parseBatteryVoltage("ELM327 v1.5\r\n14.1V")!!, 0.01)
        assertEquals(12.8, Elm327Protocol.parseBatteryVoltage("ATRV\rERR 2.0\r12.8V")!!, 0.01)
        assertNull(Elm327Protocol.parseBatteryVoltage("2.1V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("24.8V"))
        assertNull(Elm327Protocol.parseBatteryVoltage("NO DATA"))

        // Coolant parsing (spaced, compact, CAN-headered, multi-ECU with NO DATA, cross-byte rejection)
        assertEquals(90, Elm327Protocol.parseCoolantTempC("410582"))
        assertEquals(0, Elm327Protocol.parseCoolantTempC("7E8 03 41 05 28"))
        assertEquals(-40, Elm327Protocol.parseCoolantTempC("41 05 00"))
        assertEquals("Multi-ECU frame with one NO DATA line must still parse valid 41 05 line", 83, Elm327Protocol.parseCoolantTempC("NO DATA\r\n7E8 03 41 05 7B"))
        assertNull("Must NOT match 41 05 across byte boundaries in 7E8 04 10 5A", Elm327Protocol.parseCoolantTempC("7E8 04 10 5A"))
        assertNull(Elm327Protocol.parseCoolantTempC("SEARCHING...\rNO DATA"))
        assertNull(Elm327Protocol.parseCoolantTempC("UNABLE TO CONNECT"))

        // Abnormal warnings & ObdLiveState live-reading gating + formatting
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 103, batteryVolts = 14.1))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = 95, batteryVolts = 14.1))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 11.4))
        assertTrue(Elm327Protocol.isAbnormalReading(coolantTempC = 90, batteryVolts = 15.5))
        assertFalse(Elm327Protocol.isAbnormalReading(coolantTempC = null, batteryVolts = null))

        val disconnected = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.SEARCHING,
            coolantTempC = 105,
            batteryVolts = 11.2
        )
        assertFalse("Readings must be gated off unless status == CONNECTED", disconnected.hasLiveReadings)
        assertFalse(disconnected.isAlerting)

        val liveNormal = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 88,
            batteryVolts = 14.1
        )
        assertTrue(liveNormal.hasLiveReadings)
        assertFalse(liveNormal.isAlerting)
        assertEquals("88° 14.1V", liveNormal.formatCompact(ultraNarrow = false))
        assertEquals("88°C", liveNormal.formatCompact(ultraNarrow = true))
        assertEquals("ОЖ 88°C • АКБ 14.1V", liveNormal.formatDetailed())
        assertEquals("88°C", liveNormal.coolantText)
        assertEquals("14.1V", liveNormal.batteryText)
        assertFalse(liveNormal.isCoolantAlerting)
        assertFalse(liveNormal.isBatteryAlerting)
        assertTrue(liveNormal.copy(coolantTempC = 104).isAlerting)
        assertTrue(liveNormal.copy(coolantTempC = 104).isCoolantAlerting)
        assertFalse(liveNormal.copy(coolantTempC = 104).isBatteryAlerting)
        assertFalse(liveNormal.copy(batteryVolts = 11.4).isCoolantAlerting)
        assertTrue(liveNormal.copy(batteryVolts = 11.4).isBatteryAlerting)
        assertFalse("Disconnected OBD must never alert per-metric", disconnected.isCoolantAlerting)
        assertFalse("Disconnected OBD must never alert per-metric", disconnected.isBatteryAlerting)
        val nanVolts = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = null, batteryVolts = Double.NaN)
        assertFalse("Non-finite batteryVolts alone must not count as live reading", nanVolts.hasLiveReadings)
        assertEquals("", nanVolts.formatCompact())
        assertEquals("", nanVolts.formatDetailed())
    }

    @Test
    fun exactOdometerCalibrationAndNumericKeypadPreventOffByOneAndBadInputs() {
        // Exact odometer 157,975 km calibrated with fractional GPS 1.74 km must render "157 975"
        // even when UI slices GPS to 0.1 km (1.7 km -> 157,974.96 km must round cleanly, NOT truncate to 157,974)
        val synced = MaintenanceTracker.withDisplayedOdometerKm(
            config = MaintenanceConfig(),
            gpsAccumulatedKm = 1.74,
            desiredDisplayedOdoKm = 157_975.0
        )
        val uiQuantizedGpsKm = kotlin.math.round(1.74 * 10.0) / 10.0 // 1.7
        val uiStatus = MaintenanceTracker.computeStatus(synced, gpsAccumulatedKm = uiQuantizedGpsKm, totalEngineSeconds = 0L)
        assertEquals(
            "Exact manual odometer must not display off-by-1 under 0.1 km UI quantization",
            "157 975",
            MaintenanceTracker.formatKmInteger(uiStatus.totalOdometerKm)
        )
        assertEquals("0", MaintenanceTracker.formatKmInteger(Double.NaN))
        assertEquals("0", MaintenanceTracker.formatKmInteger(Double.POSITIVE_INFINITY))
        assertEquals("0", MaintenanceTracker.formatKmInteger(-42.0))

        // Automotive keypad editing state machine
        var digits = "0"
        digits = applyKeypadKey(digits, KeypadKey.Digit('0'), maxDigits = 7)
        assertEquals("0", digits)
        digits = applyKeypadKey(digits, KeypadKey.Digit('1'), maxDigits = 7)
        assertEquals("1", digits)
        for (ch in "57975") {
            digits = applyKeypadKey(digits, KeypadKey.Digit(ch), maxDigits = 7)
        }
        assertEquals("157975", digits)
        // Non-digit ignored; maxDigits enforced
        assertEquals("157975", applyKeypadKey(digits, KeypadKey.Digit('x'), maxDigits = 7))
        val sevenDigits = applyKeypadKey(digits, KeypadKey.Digit('9'), maxDigits = 7)
        assertEquals("1579759", sevenDigits)
        assertEquals("1579759", applyKeypadKey(sevenDigits, KeypadKey.Digit('8'), maxDigits = 7))
        // Backspace & Clear
        assertEquals("15797", applyKeypadKey("157975", KeypadKey.Backspace, maxDigits = 7))
        assertEquals("", applyKeypadKey("", KeypadKey.Backspace, maxDigits = 7))
        assertEquals("", applyKeypadKey("157975", KeypadKey.Clear, maxDigits = 7))

        // Bounded integer parsing for odometer, oil-used km, and custom oil interval
        assertEquals(157_975, parseKeypadInt("157975", min = 0, max = 2_000_000))
        assertNull(parseKeypadInt("", min = 0, max = 2_000_000))
        assertNull(parseKeypadInt("+100", min = 0, max = 2_000_000))
        assertNull(parseKeypadInt("-5", min = -10, max = 10))
        assertNull(parseKeypadInt("2000001", min = 0, max = 2_000_000))
        assertNull(parseKeypadInt("999999999999", min = 0, max = 2_000_000))
        assertNull(parseKeypadInt("500", min = MaintenanceConfig.MIN_INTERVAL_KM, max = MaintenanceConfig.MAX_INTERVAL_KM))
        assertEquals(6_500, parseKeypadInt("6500", min = MaintenanceConfig.MIN_INTERVAL_KM, max = MaintenanceConfig.MAX_INTERVAL_KM))
    }

    @Test
    fun elm327SessionMachineRetriesInitOnTimeoutAndAlternatesAtRvAndCoolant() {
        val sm = Elm327SessionMachine()
        assertFalse(sm.isInitialized)

        // Timeout during ATZ must restart ATZ (never skip to ATE0!)
        val atzReq = sm.nextRequest()
        assertEquals("ATZ", atzReq.command)
        assertEquals(Elm327SessionMachine.ATZ_TIMEOUT_MS, atzReq.timeoutMs)
        val initTimeout = sm.onCommandTimeout("ATZ")
        assertNotNull(initTimeout)
        assertEquals(Elm327SessionMachine.INIT_RETRY_DELAY_MS, initTimeout!!.nextDelayMs)
        assertFalse(initTimeout.needsReconnect)

        // Leading stray '>' prompt from ELM327 must NOT advance init step prematurely
        assertEquals("ATZ", sm.nextRequest().command)
        assertEquals(
            "Blank leading '>' must be ignored rather than consuming ATZ",
            Elm327SessionMachine.IncomingEvent.Ignored,
            sm.onIncomingAscii(">")
        )
        assertTrue(
            "Real ATZ response completes ATZ",
            sm.onIncomingBytes("ELM327 v1.5\r>".toByteArray(Charsets.US_ASCII)) is Elm327SessionMachine.IncomingEvent.Completed
        )

        // Complete remaining 5 init commands cleanly
        for (idx in 1 until Elm327Protocol.INIT_COMMANDS.size) {
            val expectedCmd = Elm327Protocol.INIT_COMMANDS[idx]
            assertEquals(expectedCmd, sm.nextRequest().command)
            val ev = sm.onIncomingAscii("OK\r>") as Elm327SessionMachine.IncomingEvent.Completed
            assertEquals(idx == Elm327Protocol.INIT_COMMANDS.lastIndex, ev.outcome.initializedNow)
        }
        assertTrue(sm.isInitialized)

        // First 0105 gets full 10s KWP2000 5-baud search window for Chevrolet Lacetti J200
        val atrvReq = sm.nextRequest()
        assertEquals("ATRV", atrvReq.command)
        assertEquals(Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS, atrvReq.timeoutMs)
        val voltOut = (sm.onIncomingAscii("14.1V\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(14.1, voltOut.batteryVolts!!, 0.01)
        assertEquals(Elm327SessionMachine.INTER_PID_DELAY_MS, voltOut.nextDelayMs)

        val firstCoolReq = sm.nextRequest()
        assertEquals("0105", firstCoolReq.command)
        assertEquals(Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS, firstCoolReq.timeoutMs)
        assertTrue(Elm327Protocol.isSearchingChunk("SEARCHING...\r"))
        assertTrue(Elm327Protocol.isSearchingChunk("BUS INIT: "))
        val extEv = sm.onIncomingAscii("SEARCHING...\r")
        assertEquals(
            "Partial SEARCHING banner must extend KWP2000 timeout without terminating frame",
            Elm327SessionMachine.IncomingEvent.ExtendTimeout("0105", Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS),
            extEv
        )
        val coolOut = (sm.onIncomingAscii("41 05 82\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertEquals(90, coolOut.coolantTempC)
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, coolOut.nextDelayMs)

        // Lacetti ACC mode (ignition off, KL30 powered): ATRV stays live while 2 consecutive NO DATA replies
        // clear frozen coolant temp AND re-arm 10s KWP2000 window for the next engine start
        assertEquals("ATRV", sm.nextRequest().command)
        assertEquals(12.4, (sm.onIncomingAscii("12.4V\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome.batteryVolts!!, 0.01)
        val steadyCoolReq = sm.nextRequest()
        assertEquals("0105", steadyCoolReq.command)
        assertEquals(
            "Once KWP2000 locks, steady-state 0105 uses standard 2.5s timeout",
            Elm327SessionMachine.STANDARD_COMMAND_TIMEOUT_MS,
            steadyCoolReq.timeoutMs
        )
        val miss1 = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNull(miss1.coolantTempC)
        assertFalse("Single transient miss should not flicker-clear coolant", miss1.clearCoolantTemp)

        assertEquals("ATRV", sm.nextRequest().command)
        assertEquals(12.3, (sm.onIncomingAscii("12.3V\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome.batteryVolts!!, 0.01)
        assertEquals("0105", sm.nextRequest().command)
        val miss2 = (sm.onIncomingAscii("NO DATA\r>") as Elm327SessionMachine.IncomingEvent.Completed).outcome
        assertNull(miss2.coolantTempC)
        assertTrue("2 consecutive NO DATA replies in ACC must clear stale coolant", miss2.clearCoolantTemp)

        // Zombie BLE clone watchdog: 3 consecutive unresponsive commands request GATT reconnect
        // AND after ECU sleep, next 0105 re-arms 10s KWP2000 search window
        assertEquals("ATRV", sm.nextRequest().command)
        val t1 = sm.onCommandTimeout("ATRV")!!
        assertEquals(Elm327SessionMachine.POLL_CYCLE_INTERVAL_MS, t1.nextDelayMs)
        assertFalse(t1.needsReconnect)
        val rearmedCoolReq = sm.nextRequest()
        assertEquals("0105", rearmedCoolReq.command)
        assertEquals(
            "After ECU sleep, next 0105 must re-arm 10s KWP2000 search window",
            Elm327SessionMachine.KWP_SEARCH_TIMEOUT_MS,
            rearmedCoolReq.timeoutMs
        )
        assertFalse(sm.onCommandTimeout("0105")!!.needsReconnect)
        assertEquals("ATRV", sm.nextRequest().command)
        val t3 = sm.onCommandTimeout("ATRV")!!
        assertTrue("3rd consecutive timeout must trigger GATT reconnect", t3.needsReconnect)
        assertTrue("2nd ATRV timeout must clear stale voltage", t3.clearBatteryVolts)
    }

    @Test
    fun lacettiThemeSanitizesNonFiniteHuesAndProvidesAccessiblePalettes() {
        // Must NOT throw IllegalArgumentException on NaN / Infinity hues
        val safeNan = hsvColor(Float.NaN, 0.8f, 0.9f)
        val safeInf = hsvColor(Float.POSITIVE_INFINITY, 0.8f, 0.9f)
        assertTrue(safeNan.alpha > 0.9f && safeInf.alpha > 0.9f)

        // Day palette with bright Amber accent (40°): backgroundDeep light, OLED Night black
        val dayAmber = buildLacettiPalette(
            isNight = false,
            wallpaperEnabled = true,
            accentHue = 40f,
            textTintMode = TextTintMode.DEFAULT,
            textHue = 195f
        )
        assertFalse(dayAmber.isNight)
        assertTrue(dayAmber.accentText.alpha > 0.99f)
        val oledNight = buildLacettiPalette(
            isNight = true,
            wallpaperEnabled = false,
            accentHue = 205f,
            textTintMode = TextTintMode.DEFAULT,
            textHue = 195f
        )
        assertEquals(androidx.compose.ui.graphics.Color.Black, oledNight.backgroundDeep)
        assertTrue(oledNight.onDanger != oledNight.danger)
    }

    @Test
    fun settingsBackupCodecRoundTripsAtomicFileAndRejectsCorruptOrOversizedPayloads() {
        val original = SettingsBackupSnapshot(
            skin = LauncherSkin.TEYES_COCKPIT,
            accentHue = 145f,
            textTintMode = TextTintMode.CUSTOM_HUE,
            textHue = 42f,
            themeOverride = ThemeOverrideMode.NIGHT,
            wallpaperEnabled = false,
            slotsBySkin = LauncherSkin.entries.associateWith { WidgetLayoutEngine.defaultSlotsFor(it) },
            pinnedPackages = listOf("ru.yandex.yandexmaps", "ru.yandex.music", "com.ovz.carscanner.rustore"),
            radioPresetsTenths = listOf(910, 956, 1005, 1043),
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            autoLaunchTarget = AutoLaunchTarget.YANDEX_MAPS,
            obdLiveEnabled = true,
            tripCardMode = TripCardMode.SERVICE,
            maintenanceConfig = MaintenanceConfig(
                odometerBaseKm = 142_000.0,
                serviceIntervalKm = 5_000,
                serviceIntervalHours = 200,
                serviceStartOdoKm = 141_200.0,
                serviceStartEngineSec = 72_000L,
                grmIntervalKm = 60_000,
                grmStartOdoKm = 110_000.0,
                plugsIntervalKm = 30_000,
                plugsStartOdoKm = 130_000.0,
                brakeFluidIntervalKm = 40_000,
                brakeFluidStartOdoKm = 120_000.0,
                osagoExpiryEpochDay = 20_750L
            ),
            totalGpsDistanceKm = 512.5,
            totalEngineSeconds = 95_000L,
            warmupChimeEnabled = true,
            autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 90, nightPercent = 20),
            radioCustomLabels = mapOf(1043 to "Comedy", 1058 to "Сибирь")
        )

        val tempDir = Files.createTempDirectory("lacetti-backup-test").toFile()
        try {
            val backupFile = File(tempDir, "hulauncher/backup.json")
            assertTrue(SettingsBackupCodec.writeAtomic(backupFile, original))
            assertTrue(backupFile.isFile)

            val restored = SettingsBackupCodec.readBounded(backupFile)
            assertNotNull(restored)
            assertEquals(original.skin, restored!!.skin)
            assertEquals(original.accentHue, restored.accentHue, 0.01f)
            assertEquals(original.textTintMode, restored.textTintMode)
            assertEquals(original.textHue, restored.textHue, 0.01f)
            assertEquals(original.themeOverride, restored.themeOverride)
            assertEquals(original.wallpaperEnabled, restored.wallpaperEnabled)
            assertEquals(original.pinnedPackages, restored.pinnedPackages)
            assertEquals(original.radioPresetsTenths, restored.radioPresetsTenths)
            assertEquals(original.speedLimitPreset, restored.speedLimitPreset)
            assertEquals(original.autoLaunchTarget, restored.autoLaunchTarget)
            assertEquals(original.obdLiveEnabled, restored.obdLiveEnabled)
            assertEquals(original.tripCardMode, restored.tripCardMode)
            assertEquals(original.maintenanceConfig, restored.maintenanceConfig)
            assertEquals(original.totalGpsDistanceKm, restored.totalGpsDistanceKm, 0.001)
            assertEquals(original.totalEngineSeconds, restored.totalEngineSeconds)
            assertEquals(original.warmupChimeEnabled, restored.warmupChimeEnabled)
            assertEquals(original.autoBrightness, restored.autoBrightness)
            assertEquals(original.radioCustomLabels, restored.radioCustomLabels)

            // Live reload into RadioController updates presets immutably
            val radio = RadioController(initialFreqTenths = 1023, onDispatchCommand = {})
            radio.reloadPresets(restored.radioPresetsTenths)
            assertEquals(listOf(910, 956, 1005, 1043), radio.state.value.presetsTenths)

            // Oversized file (> 65536 bytes) must be rejected without OOM
            val hugeFile = File(tempDir, "huge.json")
            hugeFile.writeBytes(ByteArray(SettingsBackupCodec.MAX_BACKUP_BYTES + 100) { 'A'.code.toByte() })
            assertNull(SettingsBackupCodec.readBounded(hugeFile))

            // Unknown schema version or invalid JSON rejected
            assertNull(SettingsBackupCodec.decode("""{"schemaVersion":999}"""))
            assertNull(SettingsBackupCodec.decode("{not-json"))

            // Backward compatibility: v1 backup without v2 keys or 10th widget decodes cleanly with Lacetti defaults
            // AND seeds missing extended start odometers to current total odometer (0 false red OVERDUE alerts!)
            val legacyV1 = SettingsBackupCodec.decode(
                """
                {
                  "schemaVersion": 1,
                  "skin": "AMBIENT_HORIZON",
                  "slotsBySkin": {
                    "AMBIENT_HORIZON": "MAP_3D:1:L;MEDIA:1:M;WEATHER:1:S;SPEEDOMETER:1:S;RADIO:0:M;TRIP_COMPUTER:1:S;PINNED_APPS:0:M;QUICK_ACTIONS:0:S;THIRD_PARTY_WIDGET:0:M"
                  },
                  "obdLiveEnabled": true,
                  "maintenance": {
                    "odometerBaseKm": 157975.0,
                    "serviceIntervalKm": 7500,
                    "serviceIntervalHours": 250,
                    "serviceStartOdoKm": 155000.0,
                    "serviceStartEngineSec": 36000,
                    "totalGpsDistanceKm": 12.5,
                    "totalEngineSeconds": 72000
                  }
                }
                """.trimIndent()
            )
            assertNotNull(legacyV1)
            assertEquals(MaintenanceConfig.DEFAULT_GRM_INTERVAL_KM, legacyV1!!.maintenanceConfig.grmIntervalKm)
            assertEquals(MaintenanceConfig.DEFAULT_PLUGS_INTERVAL_KM, legacyV1.maintenanceConfig.plugsIntervalKm)
            assertEquals(MaintenanceConfig.DEFAULT_BRAKE_FLUID_INTERVAL_KM, legacyV1.maintenanceConfig.brakeFluidIntervalKm)
            assertEquals(0L, legacyV1.maintenanceConfig.osagoExpiryEpochDay)
            val v1Items = ServiceSchedule.computeItems(
                legacyV1.maintenanceConfig,
                gpsAccumulatedKm = legacyV1.totalGpsDistanceKm,
                totalEngineSeconds = legacyV1.totalEngineSeconds
            )
            assertTrue("v1 migration must produce 0 WARNING/OVERDUE alerts", v1Items.all { it.alertLevel == ServiceAlertLevel.OK })
            for (kind in listOf(MaintenanceItemKind.GRM, MaintenanceItemKind.PLUGS_FILTERS, MaintenanceItemKind.BRAKE_FLUID)) {
                assertEquals(
                    "v1 migration must seed $kind doneKm to 0.0",
                    0.0,
                    v1Items.first { it.kind == kind }.doneKm,
                    0.01
                )
            }
            assertFalse(legacyV1.warmupChimeEnabled)
            assertEquals(AutoBrightnessConfig(), legacyV1.autoBrightness)
            assertTrue(legacyV1.radioCustomLabels.isEmpty())
            val v1AmbientSlots = legacyV1.slotsBySkin[LauncherSkin.AMBIENT_HORIZON]!!
            assertEquals(10, v1AmbientSlots.size)
            assertFalse(v1AmbientSlots.first { it.type == WidgetType.OBD_GAUGES }.visible)

            // Malicious package names, JSON null elements, extreme numbers & dirty v2 fields sanitize cleanly
            val dirty = SettingsBackupCodec.decode(
                """
                {
                  "schemaVersion": 2,
                  "skin": "UNKNOWN_SKIN",
                  "pinnedPackages": ["..", null, "../evil/path", "ru.yandex.maps", "bad|pkg", "bad pkg!", "${"a".repeat(200)}"],
                  "radioPresetsTenths": [910, 99999, -5, 1043],
                  "speedLimitPreset": "NOPE",
                  "autoBrightness": {"enabled": true, "dayPercent": 999, "nightPercent": -5},
                  "radioCustomLabels": {"500": "BadFreq", "1043": "Com|edy=1\n23456789", "1058": null, "bad": "X"},
                  "maintenance": {
                    "serviceIntervalKm": -100,
                    "odometerBaseKm": -50,
                    "grmIntervalKm": 999999,
                    "osagoExpiryEpochDay": 999999,
                    "totalEngineSeconds": 9223372036854775807
                  }
                }
                """.trimIndent()
            )
            assertNotNull(dirty)
            assertEquals(LauncherSkin.AMBIENT_HORIZON, dirty!!.skin)
            assertEquals(listOf("ru.yandex.maps"), dirty.pinnedPackages)
            assertEquals(listOf(910, 1023, 1043, 1043), dirty.radioPresetsTenths)
            assertEquals(SpeedLimitPreset.HIGHWAY_108, dirty.speedLimitPreset)
            assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, dirty.maintenanceConfig.serviceIntervalKm)
            assertEquals(MaintenanceConfig.MAX_EXTENDED_INTERVAL_KM, dirty.maintenanceConfig.grmIntervalKm)
            assertEquals(0L, dirty.maintenanceConfig.osagoExpiryEpochDay)
            assertEquals(0.0, dirty.maintenanceConfig.odometerBaseKm, 0.001)
            assertEquals(MaintenanceConfig.MAX_ENGINE_SECONDS, dirty.totalEngineSeconds)
            assertEquals(AutoBrightnessConfig(enabled = true, dayPercent = 100, nightPercent = 10), dirty.autoBrightness)
            assertEquals(mapOf(1043 to "Comedy123456"), dirty.radioCustomLabels)

            // Package validator rejects delimiter injection & accepts standard Android IDs
            assertTrue(SettingsBackupCodec.isValidPackageName("ru.yandex.yandexmaps"))
            assertFalse(SettingsBackupCodec.isValidPackageName("ru.yandex|evil"))
            assertFalse(SettingsBackupCodec.isValidPackageName("../etc/passwd"))
            assertFalse(SettingsBackupCodec.isValidPackageName(""))
            assertFalse(SettingsBackupCodec.isValidPackageName("a.".repeat(70) + "b"))

            // SharedPreferences custom radio label codec round-trips and strips delimiters safely
            val encodedLabels = tools.hulauncher.data.PrefsStore.encodeRadioCustomLabels(
                mapOf(1043 to "Com|edy=FM", 1058 to "Сибирь", 700 to "OutOfBand")
            )
            assertEquals(
                mapOf(1043 to "ComedyFM", 1058 to "Сибирь"),
                tools.hulauncher.data.PrefsStore.decodeRadioCustomLabels(encodedLabels)
            )
            assertTrue(tools.hulauncher.data.PrefsStore.decodeRadioCustomLabels("x".repeat(2000)).isEmpty())
            assertTrue(tools.hulauncher.data.PrefsStore.decodeRadioCustomLabels("bad|1043=|9999=X").isEmpty())

            // Regression (#42 D-L1): >16 '|'-separated tokens + invalid entry must NOT concatenate trailing tokens
            val overflowingRaw = buildList {
                add("badtoken")
                for (i in 0 until 18) {
                    add("${880 + i * 5}=St$i")
                }
            }.joinToString("|")
            val decodedOverflow = tools.hulauncher.data.PrefsStore.decodeRadioCustomLabels(overflowingRaw)
            assertEquals(16, decodedOverflow.size)
            assertEquals("St15", decodedOverflow[880 + 15 * 5])
            assertFalse(decodedOverflow.values.any { it.contains("|") || it.contains("St16") || it.contains("St17") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backupCodecV3RoundTripsWidgetPrefsAndVehicleNameWithLegacyCompatibilityAndSanitization() {
        // LauncherPrefs.sanitizeVehicleName strips control chars, collapses whitespace, clamps to 24 chars
        assertEquals("", LauncherPrefs.sanitizeVehicleName(null))
        assertEquals("", LauncherPrefs.sanitizeVehicleName(""))
        assertEquals("", LauncherPrefs.sanitizeVehicleName("   \t\r\n  "))
        assertEquals("Lacetti 1.6", LauncherPrefs.sanitizeVehicleName("  Lacetti\r\n\t  1.6  "))
        assertEquals("Моя Лачетти 2008", LauncherPrefs.sanitizeVehicleName("Моя   Лачетти\u0007 2008"))
        val longName = LauncherPrefs.sanitizeVehicleName("Chevrolet Lacetti Wagon 1.6 SX Edition")
        assertTrue(longName.length <= LauncherPrefs.MAX_VEHICLE_NAME_LEN)
        assertEquals("Chevrolet Lacetti Wagon", longName)

        val customWidgetPrefs = WidgetPrefs(
            obdGaugeSlots = ObdGaugePreset.DRIVE.slots,
            tripObdStripSlots = listOf(ObdMetricKind.COOLANT_TEMP, ObdMetricKind.OBD_DIST_DTC),
            tripCells = listOf(TripCellKind.OBD_SPEED, TripCellKind.ODOMETER, TripCellKind.OIL_REMAINING),
            speedSource = SpeedSource.OBD_WITH_GPS_FALLBACK,
            speedoSubMetric = SpeedoSubMetric.OBD_DIST_DTC,
            quickActionSlots = listOf(
                QuickActionKind.YANDEX_MAPS,
                QuickActionKind.RADIO_FM,
                QuickActionKind.NIGHT_HIGHWAY,
                QuickActionKind.CAR_SCANNER,
                QuickActionKind.SETTINGS
            ),
            weatherDetailMode = WeatherDetailMode.PRESSURE_AND_WIND
        )
        val v3Snapshot = SettingsBackupSnapshot(
            skin = LauncherSkin.NIGHT_DRIVE,
            accentHue = 195f,
            textTintMode = TextTintMode.DEFAULT,
            textHue = 195f,
            themeOverride = ThemeOverrideMode.AUTO,
            wallpaperEnabled = true,
            slotsBySkin = LauncherSkin.entries.associateWith { WidgetLayoutEngine.defaultSlotsFor(it) },
            pinnedPackages = listOf("ru.yandex.yandexmaps"),
            radioPresetsTenths = listOf(910, 956, 1005, 1043),
            speedLimitPreset = SpeedLimitPreset.HIGHWAY_108,
            autoLaunchTarget = AutoLaunchTarget.NONE,
            obdLiveEnabled = true,
            tripCardMode = TripCardMode.TRIP,
            maintenanceConfig = MaintenanceConfig(),
            totalGpsDistanceKm = 123.4,
            totalEngineSeconds = 36_000L,
            widgetPrefs = customWidgetPrefs,
            vehicleName = "  Lacetti\nJ200  "
        )

        val encoded = SettingsBackupCodec.encode(v3Snapshot)
        assertTrue(encoded.contains("\"schemaVersion\": 3"))
        val decoded = SettingsBackupCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(customWidgetPrefs, decoded!!.widgetPrefs)
        assertEquals("Lacetti J200", decoded.vehicleName)

        // Legacy v1 and v2 backups without widgetPrefs / vehicleName default cleanly
        val legacyV1 = SettingsBackupCodec.decode("""{"schemaVersion": 1, "skin": "AMBIENT_HORIZON"}""")
        assertNotNull(legacyV1)
        assertEquals(WidgetPrefs(), legacyV1!!.widgetPrefs)
        assertEquals("", legacyV1.vehicleName)

        val legacyV2 = SettingsBackupCodec.decode("""{"schemaVersion": 2, "skin": "TEYES_COCKPIT"}""")
        assertNotNull(legacyV2)
        assertEquals(WidgetPrefs(), legacyV2!!.widgetPrefs)
        assertEquals("", legacyV2.vehicleName)

        // Dirty v3 payload: null vehicleName (must NOT become literal "null"), overflowing >16 arrays,
        // delimiter injection inside elements, duplicates, and invalid enum strings
        val overflowItems = (1..20).joinToString(",") { "\"BAD_$it\"" }
        val dirtyV3 = SettingsBackupCodec.decode(
            """
            {
              "schemaVersion": 3,
              "vehicleName": null,
              "widgetPrefs": {
                "obdGaugeSlots": [null, "OBD_SPEED,TIMING_ADVANCE", "OBD_DIST_DTC", "OBD_DIST_DTC", "INVALID"],
                "tripObdStripSlots": [$overflowItems, "INTAKE_MAP"],
                "tripCells": ["OBD_SPEED", null, "OBD_SPEED"],
                "speedSource": "WARP_DRIVE",
                "speedoSubMetric": null,
                "quickActionSlots": ["RADIO_FM", "RADIO_FM", "BAD", "NIGHT_HIGHWAY"],
                "weatherDetailMode": "UNKNOWN"
              }
            }
            """.trimIndent()
        )
        assertNotNull(dirtyV3)
        assertEquals("", dirtyV3!!.vehicleName)
        assertEquals(
            listOf(
                ObdMetricKind.OBD_DIST_DTC,
                ObdMetricKind.COOLANT_TEMP,
                ObdMetricKind.BATTERY_VOLTS,
                ObdMetricKind.ENGINE_RPM
            ),
            dirtyV3.widgetPrefs.obdGaugeSlots
        )
        assertEquals(WidgetPrefs.DEFAULT_TRIP_OBD_STRIP_SLOTS, dirtyV3.widgetPrefs.tripObdStripSlots)
        assertEquals(
            listOf(TripCellKind.OBD_SPEED, TripCellKind.TRIP_DISTANCE, TripCellKind.TRIP_TIME),
            dirtyV3.widgetPrefs.tripCells
        )
        assertEquals(SpeedSource.GPS, dirtyV3.widgetPrefs.speedSource)
        assertEquals(SpeedoSubMetric.GNSS_STATUS, dirtyV3.widgetPrefs.speedoSubMetric)
        assertEquals(
            listOf(
                QuickActionKind.RADIO_FM,
                QuickActionKind.NIGHT_HIGHWAY,
                QuickActionKind.ZLINK,
                QuickActionKind.YANDEX_MAPS,
                QuickActionKind.BT_AUDIO
            ),
            dirtyV3.widgetPrefs.quickActionSlots
        )
        assertEquals(WeatherDetailMode.RANGE_AND_WIND, dirtyV3.widgetPrefs.weatherDetailMode)
    }

    @Test
    fun obdLiveStateEnabledFalseGatesHasLiveReadingsAndAlertsOff() {
        val disabledConnected = ObdLiveState(
            enabled = false,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 110,
            batteryVolts = 11.1,
            rpm = 950
        )
        assertFalse(disabledConnected.hasLiveReadings)
        assertFalse(disabledConnected.isEngineRunning)
        assertNull(disabledConnected.engineRunningForMotoHours)
        assertFalse(disabledConnected.isAlerting)
        assertFalse(disabledConnected.isCoolantAlerting)
        assertFalse(disabledConnected.isBatteryAlerting)
    }

    @Test
    fun obdLiveStateEachOfTenLiveFieldsTriggersHasLiveReadingsWhileNonLiveFieldsDoNot() {
        val base = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)
        assertFalse(base.hasLiveReadings)

        // All 10 live fields independently activate hasLiveReadings
        val liveStates = listOf(
            base.copy(coolantTempC = 85),
            base.copy(batteryVolts = 14.1),
            base.copy(rpm = 800),
            base.copy(speedKmh = 60),
            base.copy(engineLoadPct = 35),
            base.copy(throttlePct = 18),
            base.copy(intakeMapKpa = 32),
            base.copy(timingAdvanceDeg = 10.5),
            base.copy(shortFuelTrimPct = -1.6),
            base.copy(distSinceDtcKm = 1_250)
        )
        for (state in liveStates) {
            assertTrue("Expected hasLiveReadings=true for $state", state.hasLiveReadings)
        }

        // Slow/status-only fields & non-finite floats must NOT count as live readings alone
        val nonLiveStates = listOf(
            base.copy(intakeTempC = 22),
            base.copy(milOn = true),
            base.copy(dtcCount = 2),
            base.copy(batteryVolts = Double.NaN),
            base.copy(batteryVolts = Double.POSITIVE_INFINITY),
            base.copy(timingAdvanceDeg = Double.NaN),
            base.copy(shortFuelTrimPct = Double.NEGATIVE_INFINITY)
        )
        for (state in nonLiveStates) {
            assertFalse("Expected hasLiveReadings=false for $state", state.hasLiveReadings)
        }

        assertEquals("800 об", base.copy(rpm = 800).rpmText)
        assertEquals("22°C", base.copy(intakeTempC = 22).intakeText)
        assertNull(base.copy(batteryVolts = Double.NaN).batteryText)
        assertNull(base.rpmText)
        assertNull(base.intakeText)
    }

    @Test
    fun obdLiveStateFormatCompactAndDetailedCoverAllPermutations() {
        val base = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED)

        val coolantOnly = base.copy(coolantTempC = 85)
        assertEquals("85°C", coolantOnly.formatCompact(ultraNarrow = false))
        assertEquals("85°C", coolantOnly.formatCompact(ultraNarrow = true))
        assertEquals("ОЖ 85°C", coolantOnly.formatDetailed())

        val voltsOnly = base.copy(batteryVolts = 13.9)
        assertEquals("13.9V", voltsOnly.formatCompact(ultraNarrow = false))
        assertEquals("13.9V", voltsOnly.formatCompact(ultraNarrow = true))
        assertEquals("АКБ 13.9V", voltsOnly.formatDetailed())

        val bothWithRpm = base.copy(coolantTempC = 90, batteryVolts = 14.2, rpm = 820)
        assertEquals("90° 14.2V", bothWithRpm.formatCompact(ultraNarrow = false))
        assertEquals("90°C", bothWithRpm.formatCompact(ultraNarrow = true))
        assertEquals("ОЖ 90°C • АКБ 14.2V", bothWithRpm.formatDetailed())

        val rpmOnly = base.copy(rpm = 750)
        assertEquals("750 об", rpmOnly.formatCompact(ultraNarrow = false))
        assertEquals("750 об", rpmOnly.formatCompact(ultraNarrow = true))
        assertEquals("750 об", rpmOnly.formatDetailed())

        assertEquals("", base.formatCompact(ultraNarrow = false))
        assertEquals("", base.formatCompact(ultraNarrow = true))
        assertEquals("", base.formatDetailed())
    }

    @Test
    fun obdLiveStateApplyFrameOutcomeSetsAndClearsAllElevenPidsAndRejectsNonFinite() {
        val connecting = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTING)
        val afterInit = connecting.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(initializedNow = true, nextDelayMs = 350L)
        )
        assertEquals(ObdConnectionStatus.CONNECTED, afterInit.status)

        // Populate all 11 PIDs + battery voltage
        val populated = afterInit.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                batteryVolts = 14.2,
                coolantTempC = 89,
                rpm = 2_400,
                intakeTempC = 25,
                milStatus = MilStatus(milOn = true, dtcCount = 3),
                speedKmh = 78,
                engineLoadPct = 44,
                throttlePct = 21,
                intakeMapKpa = 48,
                timingAdvanceDeg = 14.5,
                shortFuelTrimPct = -2.3,
                distSinceDtcKm = 4_321,
                nextDelayMs = 350L
            )
        )
        assertEquals(14.2, populated.batteryVolts!!, 0.001)
        assertEquals(89, populated.coolantTempC)
        assertEquals(2_400, populated.rpm)
        assertEquals(25, populated.intakeTempC)
        assertEquals(true, populated.milOn)
        assertEquals(3, populated.dtcCount)
        assertEquals(78, populated.speedKmh)
        assertEquals(44, populated.engineLoadPct)
        assertEquals(21, populated.throttlePct)
        assertEquals(48, populated.intakeMapKpa)
        assertEquals(14.5, populated.timingAdvanceDeg!!, 0.001)
        assertEquals(-2.3, populated.shortFuelTrimPct!!, 0.001)
        assertEquals(4_321, populated.distSinceDtcKm)

        // Non-finite values in outcome must be rejected without clobbering existing readings or flipping status
        val afterBadFloats = populated.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                batteryVolts = Double.NaN,
                timingAdvanceDeg = Double.POSITIVE_INFINITY,
                shortFuelTrimPct = Double.NEGATIVE_INFINITY,
                nextDelayMs = 350L
            )
        )
        assertEquals(14.2, afterBadFloats.batteryVolts!!, 0.001)
        assertEquals(14.5, afterBadFloats.timingAdvanceDeg!!, 0.001)
        assertEquals(-2.3, afterBadFloats.shortFuelTrimPct!!, 0.001)

        val stillConnecting = connecting.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(batteryVolts = Double.NaN, nextDelayMs = 350L)
        )
        assertEquals(ObdConnectionStatus.CONNECTING, stillConnecting.status)

        // Clearing all 11 PIDs + batteryVolts resets every field including paired milOn/dtcCount
        val cleared = populated.applyFrameOutcome(
            Elm327SessionMachine.FrameOutcome(
                clearBatteryVolts = true,
                clearedPids = ObdPid.entries.toSet(),
                nextDelayMs = 3_000L
            )
        )
        assertNull(cleared.batteryVolts)
        assertNull(cleared.coolantTempC)
        assertNull(cleared.rpm)
        assertNull(cleared.intakeTempC)
        assertNull(cleared.milOn)
        assertNull(cleared.dtcCount)
        assertNull(cleared.speedKmh)
        assertNull(cleared.engineLoadPct)
        assertNull(cleared.throttlePct)
        assertNull(cleared.intakeMapKpa)
        assertNull(cleared.timingAdvanceDeg)
        assertNull(cleared.shortFuelTrimPct)
        assertNull(cleared.distSinceDtcKm)
    }

    @Test
    fun obdLiveStateApplyClearedPidsPreservesIdentityOnNoOpAndHandlesUnsupportedOverride() {
        val state = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            batteryVolts = 14.0,
            coolantTempC = 86,
            unsupportedPids = setOf(ObdPid.DIST_SINCE_DTC, ObdPid.INTAKE_MAP)
        )
        // No-op returns exact same reference
        val noOp = state.applyClearedPids(emptySet())
        assertTrue("No-op applyClearedPids must return identical instance", state === noOp)

        // Default nextUnsupportedPids removes cleared PIDs from unsupportedPids
        val subtracted = state.applyClearedPids(setOf(ObdPid.DIST_SINCE_DTC))
        assertEquals(setOf(ObdPid.INTAKE_MAP), subtracted.unsupportedPids)
        assertEquals(14.0, subtracted.batteryVolts!!, 0.001)

        // Explicit nextUnsupportedPids replaces unsupportedPids directly even when clearedPids is empty
        val replaced = state.applyClearedPids(
            clearedPids = emptySet(),
            clearBatteryVolts = true,
            nextUnsupportedPids = setOf(ObdPid.TIMING_ADVANCE)
        )
        assertNull(replaced.batteryVolts)
        assertEquals(86, replaced.coolantTempC)
        assertEquals(setOf(ObdPid.TIMING_ADVANCE), replaced.unsupportedPids)
    }

    @Test
    fun driverAssistRulesBlackIceFullWmoBoundaryMatrix() {
        val wetCodes = listOf(45, 48, 51, 86, 95, 99)
        val dryCodes = listOf(44, 46, 47, 49, 50, 87, 94, 100)

        for (wmo in wetCodes) {
            assertEquals("wmo=$wmo @ -6°C", BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-6, wmo))
            assertEquals("wmo=$wmo @ -5°C", BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(-5, wmo))
            assertEquals("wmo=$wmo @ -4°C", BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(-4, wmo))
            assertEquals("wmo=$wmo @ +3°C", BlackIceRisk.HIGH, DriverAssistRules.evaluateBlackIceRisk(3, wmo))
            assertEquals("wmo=$wmo @ +4°C", BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(4, wmo))
        }
        for (wmo in dryCodes) {
            assertEquals("wmo=$wmo @ -6°C", BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-6, wmo))
            assertEquals("wmo=$wmo @ -5°C", BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(-5, wmo))
            assertEquals("wmo=$wmo @ -4°C", BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(-4, wmo))
            assertEquals("wmo=$wmo @ +3°C", BlackIceRisk.CAUTION, DriverAssistRules.evaluateBlackIceRisk(3, wmo))
            assertEquals("wmo=$wmo @ +4°C", BlackIceRisk.NONE, DriverAssistRules.evaluateBlackIceRisk(4, wmo))
        }
    }

    @Test
    fun driverAssistRulesSpeedAlertNegativeZeroAndExpress128Boundaries() {
        for (preset in SpeedLimitPreset.entries) {
            assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(-10, preset))
            assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(0, preset))
        }
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(122, SpeedLimitPreset.EXPRESS_128))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(123, SpeedLimitPreset.EXPRESS_128))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(127, SpeedLimitPreset.EXPRESS_128))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(128, SpeedLimitPreset.EXPRESS_128))
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(102, SpeedLimitPreset.HIGHWAY_108))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(103, SpeedLimitPreset.HIGHWAY_108))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(108, SpeedLimitPreset.HIGHWAY_108))
    }

    @Test
    fun driverAssistRulesRightToLeftDrawerSwipeEdgeAndBodyBoundaries() {
        // Invalid container width or non-leftward drag (totalDx >= 0) never triggers
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1200f, 0f, -100f, 0f, 60f, 40f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1200f, -10f, -100f, 0f, 60f, 40f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1260f, 1280f, 0f, 0f, 60f, 40f, 80f, false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1260f, 1280f, 100f, 0f, 60f, 40f, 80f, false))

        // Exact right-edge zone (1280 - 60 = 1220) overrides childConsumed; strict slope > 1.35
        assertTrue(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1220f, 1280f, -136f, 100f, 60f, 40f, 80f, childConsumed = true))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1220f, 1280f, -135f, 100f, 60f, 40f, 80f, childConsumed = true))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1220f, 1280f, -39f, 0f, 60f, 40f, 80f, childConsumed = false))

        // Just outside edge zone (1219.9) respects childConsumed and requires strict slope > 1.55
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(1219.9f, 1280f, -200f, 0f, 60f, 40f, 80f, childConsumed = true))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(600f, 1280f, -155f, 100f, 60f, 40f, 80f, childConsumed = false))
        assertTrue(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(600f, 1280f, -156f, 100f, 60f, 40f, 80f, childConsumed = false))
        assertFalse(DriverAssistRules.shouldTriggerRightToLeftDrawerOpen(600f, 1280f, -79f, 0f, 60f, 40f, 80f, childConsumed = false))
    }

    @Test
    fun driverAssistRulesLeftToRightDrawerCloseBoundaries() {
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(120f, 0f, 80f, childConsumed = true))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(0f, 0f, 80f, childConsumed = false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(-120f, 0f, 80f, childConsumed = false))
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(79.9f, 0f, 80f, childConsumed = false))
        // Exact slope 1.50 is NOT strictly greater; 150.1 > 100 * 1.50 triggers for both +/- dy
        assertFalse(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(150f, 100f, 80f, childConsumed = false))
        assertTrue(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(150.1f, 100f, 80f, childConsumed = false))
        assertTrue(DriverAssistRules.shouldTriggerLeftToRightDrawerClose(150.1f, -100f, 80f, childConsumed = false))
    }
}
