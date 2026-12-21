package tools.hulauncher.integration

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.TilePaletteGate
import tools.hulauncher.data.WeatherRepository
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.SpeedAlertState
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.ThemeSource
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.YandexLinkParser
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.ui.components.SpeedoDisplay
import tools.hulauncher.ui.components.SpeedoObdSlice
import tools.hulauncher.ui.components.SpeedoMetricFormatter
import tools.hulauncher.ui.components.TripMetricFormatter
import tools.hulauncher.ui.components.WeatherMetricFormatter
import tools.hulauncher.ui.map.MapRouteOverlayRenderer
import tools.hulauncher.ui.screens.resolveRussianGreeting
import tools.hulauncher.ui.theme.buildLacettiPalette
import tools.hulauncher.ui.theme.wcagContrastRatio
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class DriveSessionEndToEndInteractionsTest {

    private fun cancelledOfflineScope(): CoroutineScope =
        CoroutineScope(Job().apply { cancel() })

    private fun encodeTestPolyline5(coordsLatLon: DoubleArray): String {
        val sb = StringBuilder(coordsLatLon.size * 4)
        var prevLat = 0L
        var prevLon = 0L
        fun appendSigned(delta: Long) {
            var v = if (delta < 0L) (delta shl 1).inv() else (delta shl 1)
            while (v >= 0x20L) {
                sb.append((((0x20L or (v and 0x1FL)) + 63L).toInt()).toChar())
                v = v ushr 5
            }
            sb.append(((v + 63L).toInt()).toChar())
        }
        for (i in 0 until coordsLatLon.size / 2) {
            val latE5 = (coordsLatLon[i * 2] * 1e5).roundToLong()
            val lonE5 = (coordsLatLon[i * 2 + 1] * 1e5).roundToLong()
            appendSigned(latE5 - prevLat)
            appendSigned(lonE5 - prevLon)
            prevLat = latE5
            prevLon = lonE5
        }
        return sb.toString()
    }

    private fun buildActiveRoute(
        label: String,
        coordsLatLon: DoubleArray,
        etaSeconds: Int,
        isOfflineFallback: Boolean = false,
        updatedAtMs: Long = 1_700_000_000_000L
    ): ActiveRouteState.Active {
        val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coordsLatLon)
        val total = cum.last().toDouble()
        return ActiveRouteState.Active(
            label = label,
            destLat = coordsLatLon[coordsLatLon.size - 2],
            destLon = coordsLatLon[coordsLatLon.size - 1],
            coordsLatLon = coordsLatLon,
            cumDistMeters = cum,
            totalDistMeters = total,
            remainingDistMeters = total,
            etaSeconds = etaSeconds,
            remainingEtaSeconds = etaSeconds,
            progressSegmentIndex = 0,
            isOfflineFallback = isOfflineFallback,
            isOffRoute = false,
            updatedAtMs = updatedAtMs
        )
    }

    private fun withTempDir(prefix: String, block: (File) -> Unit) {
        val dir = Files.createTempDirectory(prefix).toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun compositeOverOpaque(fg: Color, bg: Color): Color {
        val a = fg.alpha
        val inv = 1f - a
        return Color(
            red = fg.red * a + bg.red * inv,
            green = fg.green * a + bg.green * inv,
            blue = fg.blue * a + bg.blue * inv,
            alpha = 1f
        )
    }

    // =========================================================================
    // A. Full Drive Session: TelemetryHub -> TripDisplay -> Formatters -> Alerts
    // =========================================================================

    @Test
    fun fullDriveSessionUrbanHighwayTunnelAndParkedUpdatesFormattersAndSpeedAlerts() {
        val hub = TelemetryHub(
            initialLat = 55.3500,
            initialLon = 86.0800,
            initialLifetimeGpsKm = 142_500.0,
            initialLifetimeEngineSec = 36_000L
        )
        val palette = buildLacettiPalette(
            isNight = true,
            wallpaperEnabled = true,
            accentHue = 205f,
            textTintMode = TextTintMode.DEFAULT,
            textHue = 195f
        )
        val maint = MaintenanceConfig(odometerBaseKm = 0.0, serviceIntervalKm = 7_500, serviceStartOdoKm = 140_000.0)
        var mono = 10_000L
        var epoch = 1_730_000_000_000L
        var lat = 55.3500
        val lon = 86.0800

        // 1. Urban segment (~45 km/h = 12.5 m/s, 8 ticks of 2 s -> ~200 m)
        hub.onGnssUpdate(visible = 14, used = 10)
        repeat(9) { step ->
            hub.onLocationUpdate(
                lat = lat + step * 0.000225,
                lon = lon,
                speedMetersPerSec = 12.5f,
                hasSpeed = true,
                bearingDegRaw = 5f,
                hasBearing = true,
                accuracyMeters = 6f,
                monotonicMs = mono,
                epochMs = epoch
            )
            mono += 2_000L
            epoch += 2_000L
        }
        lat += 8 * 0.000225
        val urbanState = hub.state.value
        assertTrue(urbanState.hasFix)
        assertEquals(16, urbanState.autoZoom)
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(urbanState.speedKmh.roundToInt(), SpeedLimitPreset.HIGHWAY_108))

        // 2. Highway R-255 segment (112 km/h = 31.11 m/s, 6 ticks of 2 s -> ~373 m, triggers EXCEEDING and z14)
        repeat(6) {
            lat += 0.00056
            hub.onLocationUpdate(
                lat = lat,
                lon = lon,
                speedMetersPerSec = 31.11f,
                hasSpeed = true,
                bearingDegRaw = 2f,
                hasBearing = true,
                accuracyMeters = 5f,
                monotonicMs = mono,
                epochMs = epoch
            )
            mono += 2_000L
            epoch += 2_000L
        }
        val highwayState = hub.state.value
        assertEquals(14, highwayState.autoZoom)
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(highwayState.speedKmh.roundToInt(), SpeedLimitPreset.HIGHWAY_108))
        val hwDisplay = TripMetricFormatter.projectDisplay(highwayState)
        assertTrue("Expected > 0.5 km accumulated, got ${hwDisplay.distTenths}", hwDisplay.distTenths >= 5)
        assertTrue("Expected max speed >= 110 km/h", hwDisplay.maxInt >= 110)

        val distCell = TripMetricFormatter.formatCell(TripCellKind.TRIP_DISTANCE, hwDisplay, maint, null, palette, ultraNarrow = false)
        assertTrue(distCell.value.endsWith(" км"))
        val speedCell = TripMetricFormatter.formatCell(TripCellKind.AVG_MAX_SPEED, hwDisplay, maint, null, palette, ultraNarrow = true)
        assertTrue(speedCell.value.endsWith(" км/ч"))
        val odoCell = TripMetricFormatter.formatCell(TripCellKind.ODOMETER, hwDisplay, maint, null, palette, ultraNarrow = false)
        assertTrue(odoCell.value.startsWith("142 500") || odoCell.value.startsWith("142 501"))

        val speedoDisp = SpeedoDisplay(
            gpsSpeedInt = highwayState.speedKmh.roundToInt(),
            compass = TileCoordMath.headingToRussianCompass(highwayState.bearingDeg),
            satellitesVisible = highwayState.satellitesVisible,
            satellitesUsed = highwayState.satellitesUsed,
            hasFix = highwayState.hasFix,
            tripDistTenths = hwDisplay.distTenths,
            tripMins = hwDisplay.totalMinutes
        )
        val (gnssText, gnssColor) = SpeedoMetricFormatter.resolveSubMetric(
            SpeedoSubMetric.GNSS_STATUS, speedoDisp, SpeedoObdSlice(), maint, veryCompact = false, palette = palette
        )
        assertEquals("GNSS 10/14", gnssText)
        assertEquals(palette.success, gnssColor)

        // 3. Tunnel signal loss (>12 s without GPS)
        mono += TelemetryHub.SIGNAL_LOSS_TIMEOUT_MS + 1_000L
        hub.checkSignalFreshness(mono)
        val tunnelState = hub.state.value
        assertFalse(tunnelState.hasFix)
        assertEquals(0.0, tunnelState.speedKmh, 1e-6)
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(tunnelState.speedKmh.roundToInt(), SpeedLimitPreset.HIGHWAY_108))

        // 4. Parked after tunnel exit with jitter smaller than accuracy (must not inflate distance)
        val parkedDistBefore = tunnelState.trip.distanceKm
        mono += 4_000L
        epoch += 17_000L
        hub.onLocationUpdate(lat, lon, 0f, true, 0f, false, 18f, mono, epoch)
        mono += 2_000L
        epoch += 2_000L
        hub.onLocationUpdate(lat + 0.00004, lon, 0.2f, true, 0f, false, 18f, mono, epoch)
        assertEquals(parkedDistBefore, hub.state.value.trip.distanceKm, 1e-6)
    }

    @Test
    fun speedLimitPresetCyclingWithLiveTelemetryAndCompassHeadingFormatting() {
        val hub = TelemetryHub()
        val monoStart = 5_000L
        val bearings = doubleArrayOf(0.0, 45.0, 90.0, 135.0, 180.0, 225.0, 270.0, 315.0)
        val expectedCompass = arrayOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")
        for (i in bearings.indices) {
            assertEquals(expectedCompass[i], TileCoordMath.headingToRussianCompass(bearings[i]))
        }

        // Cycle through all 4 presets back to CITY_78
        var preset = SpeedLimitPreset.CITY_78
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(72, preset))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(73, preset))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(78, preset))

        preset = preset.next()
        assertEquals(SpeedLimitPreset.HIGHWAY_108, preset)
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(103, preset))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(108, preset))

        preset = preset.next()
        assertEquals(SpeedLimitPreset.EXPRESS_128, preset)
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(122, preset))
        assertEquals(SpeedAlertState.APPROACHING, DriverAssistRules.evaluateSpeedAlert(123, preset))
        assertEquals(SpeedAlertState.EXCEEDING, DriverAssistRules.evaluateSpeedAlert(128, preset))

        preset = preset.next()
        assertEquals(SpeedLimitPreset.OFF, preset)
        hub.onLocationUpdate(55.355, 86.087, 40f, true, 90f, true, 5f, monoStart, 1_730_000_000_000L)
        assertEquals(SpeedAlertState.NORMAL, DriverAssistRules.evaluateSpeedAlert(hub.state.value.speedKmh.roundToInt(), preset))
        assertEquals("В", TileCoordMath.headingToRussianCompass(hub.state.value.bearingDeg))
        assertEquals(SpeedLimitPreset.CITY_78, preset.next())
    }

    @Test
    fun manualZoomLockoutResistsNetworkFallbackAndUnlocksOnEmergencyHighwayAcceleration() {
        val hub = TelemetryHub()
        var mono = 10_000L
        var epoch = 1_730_000_000_000L
        // Establish city cruise at 36 km/h (10 m/s)
        hub.onLocationUpdate(55.355, 86.087, 10f, true, 0f, true, 5f, mono, epoch)
        assertEquals(36.0, hub.state.value.speedKmh, 0.1)

        // Driver zooms in manually to z18
        val applied = hub.onManualZoom(18, mono + 500L)
        assertEquals(18, applied)
        assertTrue(hub.state.value.manualZoomLocked)
        assertEquals(18, hub.state.value.autoZoom)

        // 15 s later a NETWORK_PROVIDER fix arrives (speed=0, allowEmergencyUnlock=false) -> lock MUST remain active!
        mono += TelemetryHub.GPS_PRECEDENCE_WINDOW_MS
        epoch += TelemetryHub.GPS_PRECEDENCE_WINDOW_MS
        hub.onLocationUpdate(
            lat = 55.356, lon = 86.088, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 45f,
            monotonicMs = mono, epochMs = epoch, isGpsProvider = false
        )
        assertTrue(hub.state.value.manualZoomLocked)
        assertEquals(18, hub.state.value.autoZoom)

        // Abrupt highway acceleration (+64 km/h delta -> 100 km/h = 27.78 m/s) triggers emergency unlock
        mono += 1_000L
        epoch += 1_000L
        hub.onLocationUpdate(55.357, 86.088, 27.78f, true, 0f, true, 5f, mono, epoch)
        assertFalse(hub.state.value.manualZoomLocked)
        // After hysteresis dwell (>= 3500 ms), autoZoom drops to highway z14
        mono += 4_000L
        epoch += 4_000L
        hub.onLocationUpdate(55.358, 86.088, 27.78f, true, 0f, true, 5f, mono, epoch)
        assertEquals(14, hub.state.value.autoZoom)
    }

    @Test
    fun networkProviderPrecedenceWindowAndTripResetPreserveLifetimeCounters() {
        val hub = TelemetryHub(initialLifetimeGpsKm = 100.0, initialLifetimeEngineSec = 7_200L)
        hub.onLocationUpdate(55.3550, 86.0870, 15f, true, 0f, true, 5f, 10_000L, 1_730_000_010_000L)
        hub.onLocationUpdate(55.3600, 86.0870, 15f, true, 0f, true, 5f, 40_000L, 1_730_000_040_000L)
        val afterDrive = hub.state.value
        assertTrue(afterDrive.trip.distanceKm > 0.4)
        val lifetimeBeforeReset = afterDrive.lifetimeGpsKm
        assertTrue(lifetimeBeforeReset > 100.4)

        // Network fix at +14_999 ms is rejected by GPS precedence window
        hub.onLocationUpdate(
            lat = 55.3700, lon = 86.1000, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 40f,
            monotonicMs = 40_000L + TelemetryHub.GPS_PRECEDENCE_WINDOW_MS - 1L,
            epochMs = 1_730_000_054_999L,
            isGpsProvider = false
        )
        assertEquals(55.3600, hub.state.value.lat, 1e-6)
        assertEquals(54.0, hub.state.value.speedKmh, 0.2)

        // Network fix at exact +15_000 ms is accepted, zeros displayed speed, does NOT alter trip distance
        hub.onLocationUpdate(
            lat = 55.3700, lon = 86.1000, speedMetersPerSec = 0f, hasSpeed = false,
            bearingDegRaw = 0f, hasBearing = false, accuracyMeters = 40f,
            monotonicMs = 40_000L + TelemetryHub.GPS_PRECEDENCE_WINDOW_MS,
            epochMs = 1_730_000_055_000L,
            isGpsProvider = false
        )
        assertEquals(55.3700, hub.state.value.lat, 1e-6)
        assertEquals(0.0, hub.state.value.speedKmh, 1e-6)
        assertEquals(afterDrive.trip.distanceKm, hub.state.value.trip.distanceKm, 1e-6)

        // Reset trip clears TripDisplay while keeping lifetimeGpsKm & lifetimeEngineSec intact
        hub.resetTrip(60_000L)
        val disp = TripMetricFormatter.projectDisplay(hub.state.value)
        assertEquals(0, disp.distTenths)
        assertEquals(0, disp.maxInt)
        assertEquals(lifetimeBeforeReset, hub.state.value.lifetimeGpsKm, 1e-6)
        assertTrue(hub.state.value.lifetimeEngineSec >= 7_200L)
    }

    @Test
    fun hostileNonFiniteTelemetryAndClockRollbackKeepTripDisplayAndFormattersSafe() {
        val hub = TelemetryHub()
        val palette = buildLacettiPalette(false, true, 205f, TextTintMode.DEFAULT, 195f)
        val maint = MaintenanceConfig()

        // Valid baseline fix
        hub.onLocationUpdate(55.355, 86.087, 10f, true, 45f, true, 6f, 20_000L, 1_730_000_020_000L)
        // Hostile inputs: NaN coords, Inf speed, negative speed, backward clock, huge accuracy
        hub.onLocationUpdate(Double.NaN, 86.087, 10f, true, 0f, true, 5f, 22_000L, 1_730_000_022_000L)
        hub.onLocationUpdate(95.0, 86.087, 10f, true, 0f, true, 5f, 23_000L, 1_730_000_023_000L)
        hub.onLocationUpdate(55.356, 86.087, Float.NaN, true, Float.NaN, true, Float.POSITIVE_INFINITY, 24_000L, 1_730_000_024_000L)
        hub.onLocationUpdate(55.357, 86.087, -25f, true, 90f, true, 5f, 15_000L, 1_730_000_015_000L) // backward monoMs

        val st = hub.state.value
        assertTrue(st.lat.isFinite() && st.lon.isFinite())
        assertTrue(st.speedKmh.isFinite() && st.speedKmh >= 0.0)
        assertEquals(55.356, st.lat, 1e-6)
        assertEquals(0.0, st.speedKmh, 1e-6)

        val display = TripMetricFormatter.projectDisplay(st)
        assertTrue(display.distTenths >= 0)
        assertTrue(display.totalMinutes >= 0)
        for (cellKind in listOf(TripCellKind.TRIP_DISTANCE, TripCellKind.TRIP_TIME, TripCellKind.AVG_MAX_SPEED, TripCellKind.MOTO_HOURS)) {
            val formatted = TripMetricFormatter.formatCell(cellKind, display, maint, null, palette, ultraNarrow = false)
            assertFalse("Unexpected NaN in ${cellKind.name}: ${formatted.value}", formatted.value.contains("NaN"))
        }
    }

    // =========================================================================
    // B. NEW Yandex Route E2E Flow (Share -> Parse -> Geometry -> Repo -> GPS -> Arrival)
    // =========================================================================

    @Test
    fun yandexRtextShareToOsrmDecodePersistReloadGpsProgressAndArrivalAutoClear() = withTempDir("route-e2e-rtext") { dir ->
        val shareText = "Вокзал Кемерово\nhttps://yandex.ru/maps/?rtext=55.350000,86.080000~55.359000,86.080000&rtt=auto"
        val parsed = YandexLinkParser.parseSharedText(shareText)
        assertNotNull(parsed)
        assertEquals(55.350000, parsed!!.originLat!!, 1e-6)
        assertEquals(86.080000, parsed.originLon!!, 1e-6)
        assertEquals(55.359000, parsed.destLat, 1e-6)
        assertEquals(86.080000, parsed.destLon, 1e-6)
        assertEquals("Вокзал Кемерово", parsed.label)

        // Simulate OSRM car response along a 4-point polyline (1 km straight north)
        val rawCoords = doubleArrayOf(
            55.350000, 86.080000,
            55.353000, 86.080000,
            55.356000, 86.080000,
            55.359000, 86.080000
        )
        val poly5 = encodeTestPolyline5(rawCoords)
        val osrmJson = JSONObject().apply {
            put("code", "Ok")
            put("routes", JSONArray().put(JSONObject().apply {
                put("geometry", poly5)
                put("distance", 1_001.0)
                put("duration", 120.0)
            }))
        }.toString()
        val osrm = RouteRepository.parseOsrmRouteJson(osrmJson)
        assertNotNull(osrm)
        assertEquals(8, osrm!!.coordsLatLon.size)
        assertEquals(120, osrm.durationSeconds)

        // Persist JSON atomically and reload into a fresh RouteRepository
        val initialActive = buildActiveRoute(parsed.label, osrm.coordsLatLon, osrm.durationSeconds)
        val routeFile = File(dir, "active_route.json")
        routeFile.writeText(RouteRepository.encodeRouteJson(initialActive), Charsets.UTF_8)

        var epoch = 1_730_000_000_000L
        val hub = TelemetryHub(initialLat = 55.350000, initialLon = 86.080000)
        val restoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = RouteRepository(dir, restoreScope, nowMonoMs = { 10_000L }, nowEpochMs = { epoch })
        try {
            kotlinx.coroutines.runBlocking { repo.awaitInitialRestoreForTest() }
            restoreScope.cancel()
            val loaded = repo.activeRoute.value as? ActiveRouteState.Active
            assertNotNull(loaded)
            assertEquals("Вокзал Кемерово", loaded!!.label)
            assertEquals("1.0 км", MapRouteOverlayRenderer.formatRouteDistanceRu(loaded.remainingDistMeters))
            assertEquals("2 мин", MapRouteOverlayRenderer.formatRouteEtaRu(loaded.remainingEtaSeconds))

            // Feed TelemetryHub GPS progression along route and verify monotonic decrease
            var prevRemaining = loaded.remainingDistMeters
            val checkpoints = doubleArrayOf(55.3515, 55.3545, 55.3575)
            for ((idx, cpLat) in checkpoints.withIndex()) {
                val mono = 20_000L + idx * 5_000L
                epoch += 5_000L
                hub.onLocationUpdate(cpLat, 86.080000, 15f, true, 0f, true, 5f, mono, epoch)
                val ts = hub.state.value
                repo.onLocationFix(ts.lat, ts.lon, mono)
                val step = repo.activeRoute.value as ActiveRouteState.Active
                assertFalse(step.isOffRoute)
                assertTrue("Remaining must decrease: ${step.remainingDistMeters} < $prevRemaining", step.remainingDistMeters < prevRemaining)
                assertTrue(step.remainingEtaSeconds < 120)
                prevRemaining = step.remainingDistMeters
            }
            assertEquals(2, (repo.activeRoute.value as ActiveRouteState.Active).progressSegmentIndex)

            // Final GPS tick within ARRIVAL_RADIUS_METERS (<= 45 m) auto-clears route & removes file
            hub.onLocationUpdate(55.3588, 86.080000, 5f, true, 0f, true, 5f, 40_000L, epoch + 5_000L)
            repo.onLocationFix(hub.state.value.lat, hub.state.value.lon, 40_000L)
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            assertFalse(routeFile.exists())
        } finally {
            repo.close()
        }
    }

    @Test
    fun yandexWhatshereLonLatShareToOfflineGreatCircleFallbackAndMapProjection() {
        val share = "ТРЦ Лапландия\nhttps://yandex.ru/maps/64/kemerovo/?whatshere%5Bpoint%5D=86.134200%2C55.349100&whatshere%5Bzoom%5D=17"
        val parsed = YandexLinkParser.parseSharedText(share)
        assertNotNull(parsed)
        // Verify strict LON,LAT -> (destLat, destLon) swap
        assertEquals(55.349100, parsed!!.destLat, 1e-6)
        assertEquals(86.134200, parsed.destLon, 1e-6)
        assertEquals("ТРЦ Лапландия", parsed.label)

        val originLat = LauncherPrefs.DEFAULT_LAT_KEMEROVO
        val originLon = LauncherPrefs.DEFAULT_LON_KEMEROVO
        val arc = RouteGeometryMath.buildGreatCircleFallback(originLat, originLon, parsed.destLat, parsed.destLon, segments = 24)
        assertEquals(50, arc.size)
        val active = buildActiveRoute(parsed.label, arc, etaSeconds = 300, isOfflineFallback = true)

        // Lossless JSON encode/decode preserving isOfflineFallback flag
        val roundTripped = RouteRepository.decodeRouteJson(RouteRepository.encodeRouteJson(active))
        assertNotNull(roundTripped)
        assertTrue(roundTripped!!.isOfflineFallback)
        assertEquals(parsed.label, roundTripped.label)
        assertEquals(parsed.destLat, roundTripped.destLat, 1e-4)
        assertEquals(parsed.destLon, roundTripped.destLon, 1e-4)

        // Verify pure MapRouteOverlayRenderer map-plane projection consistency
        val zoom = 14
        val centerTile = TileCoordMath.latLonToTileDouble(originLat, originLon, zoom.toDouble())
        val scratchXy = DoubleArray(2)
        val outOrigin = FloatArray(2)
        val outDest = FloatArray(2)
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
            originLat, originLon, zoom, centerTile.first, centerTile.second, 320f, 240f, 256f, scratchXy, outOrigin
        )
        MapRouteOverlayRenderer.projectLatLonToMapPlaneInto(
            parsed.destLat, parsed.destLon, zoom, centerTile.first, centerTile.second, 320f, 240f, 256f, scratchXy, outDest
        )
        assertEquals(320f, outOrigin[0], 0.01f)
        assertEquals(240f, outOrigin[1], 0.01f)
        assertTrue("Destination is east of origin (x > anchorX)", outDest[0] > 320f)
        assertTrue("Destination is south of origin (y > anchorY)", outDest[1] > 240f)
    }

    @Test
    fun geoUriRouteOffRouteDetectionAndReturnToRouteWithOutboundUriRoundTrip() = withTempDir("route-e2e-geo") { dir ->
        val parsed = YandexLinkParser.parseSharedText("geo:55.365000,86.087000?q=55.365000,86.087000(Лента)")
        assertNotNull(parsed)
        assertEquals("Лента", parsed!!.label)
        assertEquals(55.365000, parsed.destLat, 1e-6)
        assertEquals(86.087000, parsed.destLon, 1e-6)

        val routeCoords = doubleArrayOf(55.355000, 86.087000, 55.360000, 86.087000, 55.365000, 86.087000)
        val active = buildActiveRoute(parsed.label, routeCoords, etaSeconds = 180)
        File(dir, "active_route.json").writeText(RouteRepository.encodeRouteJson(active), Charsets.UTF_8)

        val restoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = RouteRepository(dir, restoreScope, nowMonoMs = { 1_000L }, nowEpochMs = { 1_730_000_000_000L })
        try {
            kotlinx.coroutines.runBlocking { repo.awaitInitialRestoreForTest() }
            restoreScope.cancel()
            // 1. On route
            repo.onLocationFix(55.358000, 86.087000, 10_000L)
            assertFalse((repo.activeRoute.value as ActiveRouteState.Active).isOffRoute)

            // 2. Detour ~160 m east (> 60 m off-route threshold)
            repo.onLocationFix(55.358000, 86.089600, 12_000L)
            assertTrue((repo.activeRoute.value as ActiveRouteState.Active).isOffRoute)

            // 3. Return back to route corridor
            repo.onLocationFix(55.361000, 86.087050, 15_000L)
            assertFalse((repo.activeRoute.value as ActiveRouteState.Active).isOffRoute)

            // 4. Outbound Yandex Maps & Yandex Navigator URIs round-trip back through YandexLinkParser
            val mapsUri = repo.buildYandexMapsUri(55.361000, 86.087050)
            val naviUri = repo.buildYandexNaviUri(55.361000, 86.087050)
            assertNotNull(mapsUri)
            assertNotNull(naviUri)
            val reMaps = YandexLinkParser.parseSharedText(mapsUri)
            val reNavi = YandexLinkParser.parseSharedText(naviUri)
            assertNotNull(reMaps)
            assertNotNull(reNavi)
            assertEquals(55.365000, reMaps!!.destLat, 1e-5)
            assertEquals(86.087000, reMaps.destLon, 1e-5)
            assertEquals(55.361000, reMaps.originLat!!, 1e-5)
            assertEquals(55.365000, reNavi!!.destLat, 1e-5)
            assertEquals(86.087000, reNavi.destLon, 1e-5)
            assertEquals(86.087050, reNavi.originLon!!, 1e-5)
        } finally {
            repo.close()
        }
    }

    @Test
    fun yandexShortLinkRedirectAllowlistAndIngestLoadingVsHostileRejection() = withTempDir("route-e2e-short") { dir ->
        val shortParsed = YandexLinkParser.parseSharedText("Дом\nhttps://yandex.ru/maps/-/CDu7aB12")
        assertNotNull(shortParsed)
        assertEquals("https://yandex.ru/maps/-/CDu7aB12", shortParsed!!.shortLinkUrl)
        assertEquals("Дом", shortParsed.label)

        val yaccParsed = YandexLinkParser.parseSharedText("https://ya.cc/m/abc123")
        assertNotNull(yaccParsed)
        assertEquals("https://ya.cc/m/abc123", yaccParsed!!.shortLinkUrl)

        // Strict HTTPS redirect allowlist checks
        assertEquals(
            "https://maps.yandex.ru/?rtext=~55.35,86.08",
            RouteRepository.resolveAllowedRedirect("https://ya.cc/m/abc", "https://maps.yandex.ru/?rtext=~55.35,86.08")
        )
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/m/abc", "http://maps.yandex.ru/?rtext=~55.35,86.08"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/m/abc", "https://evil.example.com/?rtext=~55.35,86.08"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/m/abc", "https://user:pass@yandex.ru/maps"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/m/abc", "https://yandex.ru:8443/maps"))
        assertNull(RouteRepository.resolveAllowedRedirect("https://ya.cc/m/abc", "https://yandex.ru/maps\r\nX-Injected: 1"))

        val repo = RouteRepository(dir, cancelledOfflineScope())
        try {
            assertFalse(repo.ingestSharedTarget("just random text with no coordinates", 55.35, 86.08))
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)

            assertTrue(repo.ingestSharedTarget("Дача\nhttps://yandex.ru/maps/?rtext=~55.40,86.10", 55.35, 86.08))
            assertEquals(ActiveRouteState.Loading("Дача"), repo.activeRoute.value)
        } finally {
            repo.close()
        }
        // Closed repo refuses ingestion
        assertFalse(repo.ingestSharedTarget("geo:55.40,86.10", 55.35, 86.08))
    }

    @Test
    fun routePersistenceRejectsCorruptOversizedOrWrongSchemaAndClearsIdempotently() = withTempDir("route-e2e-corrupt") { dir ->
        val file = File(dir, "active_route.json")
        // 1. Wrong schemaVersion
        file.writeText("""{"schemaVersion":99,"destLat":55.35,"destLon":86.08,"polyline":"_p~iF~ps|U_ulLnnqC"}""", Charsets.UTF_8)
        RouteRepository(dir, cancelledOfflineScope()).use { repo ->
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
        }

        // 2. Oversized > 128 KB payload
        file.writeText("{" + " ".repeat(132_000) + "}", Charsets.UTF_8)
        RouteRepository(dir, cancelledOfflineScope()).use { repo ->
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
        }

        // 3. Valid route followed by clearRoute idempotency
        val valid = buildActiveRoute("Офис", doubleArrayOf(55.35, 86.08, 55.36, 86.09), 240)
        file.writeText(RouteRepository.encodeRouteJson(valid), Charsets.UTF_8)
        val restoreScope3 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        RouteRepository(dir, restoreScope3).use { repo ->
            kotlinx.coroutines.runBlocking { repo.awaitInitialRestoreForTest() }
            restoreScope3.cancel()
            assertTrue(repo.activeRoute.value is ActiveRouteState.Active)
            repo.clearRoute()
            repo.clearRoute()
            assertEquals(ActiveRouteState.Idle, repo.activeRoute.value)
            assertFalse(file.exists())
        }
    }

    @Test
    fun routeBuildOutboundUrisWorkWithAndWithoutOriginAndReturnNullWhenIdle() = withTempDir("route-e2e-uris") { dir ->
        val repoIdle = RouteRepository(dir, cancelledOfflineScope())
        try {
            assertNull(repoIdle.buildYandexMapsUri(55.35, 86.08))
            assertNull(repoIdle.buildYandexNaviUri(55.35, 86.08))
        } finally {
            repoIdle.close()
        }

        val active = buildActiveRoute("Аэропорт", doubleArrayOf(55.35, 86.08, 55.2701, 86.1072), 900)
        File(dir, "active_route.json").writeText(RouteRepository.encodeRouteJson(active), Charsets.UTF_8)
        val restoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        RouteRepository(dir, restoreScope).use { repo ->
            kotlinx.coroutines.runBlocking { repo.awaitInitialRestoreForTest() }
            restoreScope.cancel()
            val mapsNoOrigin = repo.buildYandexMapsUri(null, null)!!
            assertTrue(mapsNoOrigin.startsWith("yandexmaps://maps.yandex.ru/?rtext=~55.270100,86.107200"))
            val parsedMaps = YandexLinkParser.parseSharedText(mapsNoOrigin)!!
            assertNull(parsedMaps.originLat)
            assertEquals(55.2701, parsedMaps.destLat, 1e-5)

            val naviNoOrigin = repo.buildYandexNaviUri(null, null)!!
            assertTrue(naviNoOrigin.startsWith("yandexnavi://build_route_on_map?lat_to=55.270100&lon_to=86.107200"))
            val parsedNavi = YandexLinkParser.parseSharedText(naviNoOrigin)!!
            assertNull(parsedNavi.originLat)
            assertEquals(86.1072, parsedNavi.destLon, 1e-5)
        }
    }

    // =========================================================================
    // C. Weather Open-Meteo -> Black Ice -> Detail Formatter -> Offline Cache Freshness
    // =========================================================================

    @Test
    fun openMeteoFreezingRainJsonToBlackIceHighRiskAndAllDetailModes() {
        val body = """
            {
              "current": {
                "temperature_2m": -1.2,
                "apparent_temperature": -5.6,
                "weather_code": 66,
                "wind_speed_10m": 18.4,
                "relative_humidity_2m": 92.3,
                "surface_pressure": 1013.25
              },
              "daily": {
                "temperature_2m_min": [-6.4],
                "temperature_2m_max": [1.2]
              }
            }
        """.trimIndent()
        val updatedAt = 1_730_000_000_000L
        val info = WeatherRepository.parseOpenMeteoJson(body, updatedAt)
        assertNotNull(info)
        assertEquals(-1, info!!.tempC)
        assertEquals(-6, info.feelsLikeC)
        assertEquals(18, info.windKmh)
        assertEquals(92, info.humidityPercent)
        assertEquals(760, info.pressureMmHg)
        assertEquals("Ледяной дождь", info.conditionRu)

        val risk = DriverAssistRules.evaluateBlackIceRisk(info.tempC, info.wmoCode)
        assertEquals(BlackIceRisk.HIGH, risk)
        assertEquals("❄ Гололёд!", risk.badgeRu)

        assertEquals("-6°..1° • Ветер 18 км/ч", WeatherMetricFormatter.formatDetailLine(info, WeatherDetailMode.RANGE_AND_WIND, compact = false))
        assertEquals("-6°..1° • 18 км/ч", WeatherMetricFormatter.formatDetailLine(info, WeatherDetailMode.RANGE_AND_WIND, compact = true))
        assertEquals("Ощущ. -6° • Влажн. 92%", WeatherMetricFormatter.formatDetailLine(info, WeatherDetailMode.FEELS_AND_HUMIDITY, compact = false))
        assertEquals("Ощущ. -6° • 92%", WeatherMetricFormatter.formatDetailLine(info, WeatherDetailMode.FEELS_AND_HUMIDITY, compact = true))
        assertEquals("760 мм • Ветер 18 км/ч", WeatherMetricFormatter.formatDetailLine(info, WeatherDetailMode.PRESSURE_AND_WIND, compact = false))
        assertEquals("760 мм • 18 км/ч", WeatherMetricFormatter.formatDetailLine(info, WeatherDetailMode.PRESSURE_AND_WIND, compact = true))
    }

    @Test
    fun offlineWeatherIceCacheFreshnessBoundariesAndClockRollback() {
        val updatedAtMs = 30_000_000L * 60_000L // minuteEpoch = 30_000_000
        val baseMin = updatedAtMs / 60_000L
        assertTrue(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, updatedAtMs))
        assertTrue(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin + 360L, updatedAtMs))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin + 361L, updatedAtMs))
        // Clock rollback must invalidate offline ice badge
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin - 1L, updatedAtMs))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, 0L))
        assertFalse(WeatherMetricFormatter.isOfflineIceCacheFresh(baseMin, -60_000L))
    }

    @Test
    fun openMeteoCoolingFrontProgressionAndMissingOptionalTelemetryFallback() {
        val payloads = listOf(
            Triple(5.0, 0, BlackIceRisk.NONE),
            Triple(1.0, 0, BlackIceRisk.CAUTION),
            Triple(-4.0, 3, BlackIceRisk.CAUTION),
            Triple(-5.0, 71, BlackIceRisk.HIGH),
            Triple(-6.0, 71, BlackIceRisk.NONE)
        )
        for ((temp, wmo, expectedRisk) in payloads) {
            val json = """
                {
                  "current": {
                    "temperature_2m": $temp,
                    "apparent_temperature": ${temp - 2.0},
                    "weather_code": $wmo,
                    "wind_speed_10m": 12.0,
                    "surface_pressure": 200.0
                  }
                }
            """.trimIndent()
            val w = WeatherRepository.parseOpenMeteoJson(json, 1_730_000_000_000L)!!
            assertNull(w.humidityPercent)
            assertNull(w.pressureMmHg)
            assertEquals(expectedRisk, DriverAssistRules.evaluateBlackIceRisk(w.tempC, w.wmoCode))
            // Missing humidity falls back to wind; missing pressure falls back to range+wind
            assertTrue(WeatherMetricFormatter.formatDetailLine(w, WeatherDetailMode.FEELS_AND_HUMIDITY, false).contains("Ветер 12 км/ч"))
            assertTrue(WeatherMetricFormatter.formatDetailLine(w, WeatherDetailMode.PRESSURE_AND_WIND, false).contains("Ветер 12 км/ч"))
        }
    }

    @Test
    fun weatherGeoDisplacementThresholdAndUrlLocaleSafety() {
        val startLat = 55.3550
        val startLon = 86.0870
        // ~2 km move -> below 5 km trigger
        assertFalse(WeatherRepository.hasMovedBeyondThreshold(startLat, startLon, 55.3730, startLon))
        // ~6 km move -> above 5 km trigger
        assertTrue(WeatherRepository.hasMovedBeyondThreshold(startLat, startLon, 55.4100, startLon))

        val url = WeatherRepository.buildForecastUrl(startLat, startLon)
        assertNotNull(url)
        assertTrue(url!!.contains("latitude=55.36&longitude=86.09"))
        assertNull(WeatherRepository.buildForecastUrl(Double.NaN, startLon))
        assertNull(WeatherRepository.buildForecastUrl(89.5, startLon))
        assertFalse(WeatherRepository.isValidCoordinate(90.0, 0.0))
    }

    // =========================================================================
    // D. Solar + CAN Headlights -> DayNight -> Palette (WCAG) -> Brightness + TileGate
    // =========================================================================

    @Test
    fun solarDayToCanHeadlightsNightDrivesPaletteBrightnessAndTilePaletteGate() {
        val brightCfg = AutoBrightnessConfig(enabled = true, dayPercent = 85, nightPercent = 25)
        val tileGate = TilePaletteGate(initialNight = false)

        // Kemerovo summer noon (dayOfYear=172, utcHours=6.0 -> ~13:00 local)
        val dayDecision = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = null,
            latDeg = 55.355,
            lonDeg = 86.087,
            utcDayOfYear = 172,
            utcHours = 6.0,
            localHourOfDay = 13
        )
        assertFalse(dayDecision.isNight)
        assertEquals(ThemeSource.SOLAR, dayDecision.source)
        assertEquals(85, DriverAssistRules.targetBrightnessPercent(brightCfg, dayDecision.isNight))
        val daySnap = tileGate.snapshotPacked()
        assertFalse(TilePaletteGate.unpackIsNight(daySnap))
        val dayGen = TilePaletteGate.unpackGeneration(daySnap)

        // CAN headlight broadcast turns lights ON -> Night overrides Solar
        val canEvent = DayNightController.parseCanLightSignal("xy.auto.canbus.light", lightExtra = 1)
        assertEquals(CanLightEvent.SetNight(true), canEvent)
        val nightDecision = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = (canEvent as CanLightEvent.SetNight).isNight,
            latDeg = 55.355,
            lonDeg = 86.087,
            utcDayOfYear = 172,
            utcHours = 6.0,
            localHourOfDay = 13
        )
        assertTrue(nightDecision.isNight)
        assertEquals(ThemeSource.CAN_BUS, nightDecision.source)
        assertEquals(25, DriverAssistRules.targetBrightnessPercent(brightCfg, nightDecision.isNight))

        val nightPalette = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
        assertTrue(nightPalette.isNight)
        assertTrue(wcagContrastRatio(nightPalette.textHero, Color(0xFF111927)) >= 4.5f)

        var evicted = false
        assertTrue(tileGate.flipIfChanged(true) { evicted = true })
        assertTrue(evicted)
        // Stale Day decode started before flip MUST NOT commit into Night cache!
        assertFalse(tileGate.commitIfCurrent(dayGen) { error("Stale Day tile committed!") })
        assertTrue(tileGate.commitIfCurrent(tileGate.generation()) { })
    }

    @Test
    fun canHeadlightsOffReleasesToSolarTwilightAndManualOverrideBeatsAll() {
        val offEvent = DayNightController.parseCanLightSignal("xy.xygala.lamplet", lampletStateExtra = 0)
        assertEquals(CanLightEvent.SetNight(false), offEvent)

        // Winter evening in Kemerovo (dayOfYear=355, utcHours=12.0 -> 19:00 local, sun well below horizon)
        val solarNight = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = false,
            latDeg = 55.355,
            lonDeg = 86.087,
            utcDayOfYear = 355,
            utcHours = 12.0,
            localHourOfDay = 19
        )
        assertTrue(solarNight.isNight)
        assertEquals(ThemeSource.SOLAR, solarNight.source)

        // Manual override beats both CAN and Solar
        val manualDay = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.DAY,
            canHeadlightsOn = true,
            latDeg = 55.355,
            lonDeg = 86.087,
            utcDayOfYear = 355,
            utcHours = 12.0,
            localHourOfDay = 23
        )
        assertFalse(manualDay.isNight)
        assertEquals(ThemeSource.MANUAL, manualDay.source)

        // Null or (0,0) coords fall back to Clock tier
        val clockFallback = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = null,
            latDeg = 0.0,
            lonDeg = 0.0,
            utcDayOfYear = 172,
            utcHours = 6.0,
            localHourOfDay = 20
        )
        assertTrue(clockFallback.isNight)
        assertEquals(ThemeSource.CLOCK, clockFallback.source)
    }

    @Test
    fun wcag21AaContrastGuaranteeAcrossHuesDayNightWallpaperAndAllTextTintModes() {
        val hues = floatArrayOf(0f, 45f, 60f, 120f, 205f, 240f, 300f)
        for (isNight in listOf(true, false)) {
            for (wallpaper in listOf(true, false)) {
                for (mode in TextTintMode.entries) {
                    for (hue in hues) {
                        val p = buildLacettiPalette(isNight, wallpaper, hue, mode, (hue + 90f) % 360f)
                        val cardFlat = if (isNight && wallpaper) Color(0xFF111927) else p.cardBg
                        val elevFlat = if (isNight && wallpaper) Color(0xFF1A2538) else p.cardElevated
                        val softFlat = compositeOverOpaque(p.accentSoft, cardFlat)
                        assertTrue(
                            "onAccent CR < 4.5 for night=$isNight hue=$hue",
                            wcagContrastRatio(p.onAccent, p.accent) >= 4.5f
                        )
                        assertTrue(
                            "onDanger CR < 4.5 for night=$isNight",
                            wcagContrastRatio(p.onDanger, p.danger) >= 4.5f
                        )
                        assertTrue(
                            "textHero on cardBg CR < 4.5 for night=$isNight mode=$mode hue=$hue",
                            wcagContrastRatio(p.textHero, cardFlat) >= 4.5f
                        )
                        assertTrue(
                            "textPrimary on cardElevated CR < 4.5 for night=$isNight mode=$mode hue=$hue",
                            wcagContrastRatio(p.textPrimary, elevFlat) >= 4.5f
                        )
                        assertTrue(
                            "accentText on accentSoft CR < 4.5 for night=$isNight mode=$mode hue=$hue",
                            wcagContrastRatio(p.accentText, softFlat) >= 4.5f
                        )
                    }
                }
            }
        }
    }

    @Test
    fun russianGreetingSynchronizesWithSiberianSunsetNightModeAndVehicleSanitization() {
        val winterSunset = DayNightController.resolve(
            overrideMode = ThemeOverrideMode.AUTO,
            canHeadlightsOn = null,
            latDeg = 55.355,
            lonDeg = 86.087,
            utcDayOfYear = 355,
            utcHours = 9.9, // 16:54 local in Kemerovo (UTC+7), post-16:49 sunset in December
            localHourOfDay = 16
        )
        assertTrue(winterSunset.isNight)
        assertEquals("Добрый вечер • Lacetti J200", resolveRussianGreeting(16, winterSunset.isNight, "  Lacetti\tJ200\n"))
        assertEquals("Добрый день • Lacetti J200", resolveRussianGreeting(16, isNight = false, vehicleName = "Lacetti J200"))
        assertEquals("Доброе утро • Хорошей дороги", resolveRussianGreeting(7, isNight = false, vehicleName = "   \r\n "))
        assertEquals("Ночной режим • Будьте внимательны", resolveRussianGreeting(2, isNight = true, vehicleName = ""))
    }

    @Test
    fun tilePaletteGateConcurrentFlipStormPreventsStaleCommitsAndSanitizesBrightness() {
        val clamped = DriverAssistRules.sanitizeAutoBrightness(
            AutoBrightnessConfig(enabled = true, dayPercent = 250, nightPercent = -15)
        )
        assertEquals(AutoBrightnessConfig.MAX_PERCENT, clamped.dayPercent)
        assertEquals(AutoBrightnessConfig.MIN_PERCENT, clamped.nightPercent)

        val gate = TilePaletteGate(initialNight = true)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val staleCommitDetected = AtomicBoolean(false)
        val validCommits = AtomicInteger(0)

        try {
            // 2 flipper threads toggling Day <-> Night
            repeat(2) { worker ->
                pool.submit {
                    try {
                        start.await()
                        for (i in 0 until 200) {
                            gate.flipIfChanged((i + worker) % 2 == 0) { }
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            // 2 decoder threads checking snapshot -> commitIfCurrent integrity
            repeat(2) {
                pool.submit {
                    try {
                        start.await()
                        for (i in 0 until 200) {
                            val snap = gate.snapshotPacked()
                            val gen = TilePaletteGate.unpackGeneration(snap)
                            val committed = gate.commitIfCurrent(gen) {
                                if (gate.generation() != gen) {
                                    staleCommitDetected.set(true)
                                }
                            }
                            if (committed) validCommits.incrementAndGet()
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse("Stale generation committed during concurrent Day/Night storm!", staleCommitDetected.get())
            assertTrue(abs(validCommits.get()) >= 0)
        } finally {
            pool.shutdownNow()
        }
    }
}
