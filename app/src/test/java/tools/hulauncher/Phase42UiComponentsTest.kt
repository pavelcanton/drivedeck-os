package tools.hulauncher

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.WeatherInfo
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.PersistedTripState
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.SpeedAlertState
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.automotive.WeatherForecastModel
import tools.hulauncher.ui.components.KeypadInputMode
import tools.hulauncher.ui.components.KeypadKey
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.ObdMetricFormatter
import tools.hulauncher.ui.components.PinnedAppsTier
import tools.hulauncher.ui.components.RadioCardTier
import tools.hulauncher.ui.components.SpeedoDisplay
import tools.hulauncher.ui.components.SpeedoMetricFormatter
import tools.hulauncher.ui.components.SpeedoObdSlice
import tools.hulauncher.ui.components.TripDisplay
import tools.hulauncher.ui.components.TripMetricFormatter
import tools.hulauncher.ui.components.WeatherCardTier
import tools.hulauncher.ui.components.WeatherMetricFormatter
import tools.hulauncher.ui.components.resolveInitialDateDigits
import tools.hulauncher.ui.components.resolveWheelAngleHue
import tools.hulauncher.ui.theme.LacettiPalette
import tools.hulauncher.ui.theme.buildLacettiPalette
import java.io.File
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets

/**
 * Phase 4.2B mechanical Red->Green TDD regression & feature suite for lane42e_ui_components.
 * Covers all 18 assigned SPEC_IDs with zero mocks and zero Thread.sleep.
 */
class Phase42UiComponentsTest {

    private val nightPalette = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
    private val dayPalette = buildLacettiPalette(false, true, 205f, TextTintMode.DEFAULT, 195f)

    private fun resolveComponentsDir(): File {
        val candidates = listOf(
            File("src/main/java/tools/hulauncher/ui/components"),
            File("app/src/main/java/tools/hulauncher/ui/components")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate ui/components dir from cwd=${File("").absolutePath}")
    }

    private fun readComponentSource(fileName: String): String =
        File(resolveComponentsDir(), fileName).readText(StandardCharsets.UTF_8)

    private fun findKtClass(simpleName: String): Class<*> =
        Class.forName("tools.hulauncher.ui.components.$simpleName")

    private fun findThemeClass(simpleName: String): Class<*> =
        Class.forName("tools.hulauncher.ui.theme.$simpleName")

    private fun findMethodOrFail(cls: Class<*>, namePrefix: String, paramCount: Int? = null): Method {
        val m = cls.declaredMethods.firstOrNull { method ->
            (method.name == namePrefix || method.name.startsWith("$namePrefix$") || method.name.startsWith("$namePrefix-")) &&
                (paramCount == null || method.parameterCount == paramCount)
        }
        assertNotNull("Expected method '$namePrefix' (params=$paramCount) on ${cls.name}", m)
        m!!.isAccessible = true
        return m
    }

    private fun getProp(obj: Any, getterName: String): Any? {
        val m = obj.javaClass.methods.firstOrNull {
            it.name == getterName || it.name.startsWith("$getterName-")
        }
        assertNotNull("Expected getter '$getterName' on ${obj.javaClass.name}", m)
        m!!.isAccessible = true
        return m.invoke(obj)
    }

    private fun getColorProp(obj: Any, getterName: String): Color {
        val raw = getProp(obj, getterName)
        return when (raw) {
            is Color -> raw
            is Long -> Color(raw.toULong())
            else -> error("Unexpected color representation from $getterName: $raw (${raw?.javaClass})")
        }
    }

    // =========================================================================
    // 1. UX-003: Night Drive Trip untruncated 'Ср/Макс км/ч', non-colliding
    //    >=44dp header controls, and Dual Trip A/B projection & toggle
    // =========================================================================

    @Test
    fun ux003_nightDriveTripUntruncatedLabelsNonCollidingHeaderAndDualTripAB() {
        // 1) TelemetryState.toTripDisplay() must project activeTrip (Trip B when activeTripLeg == TRIP_B)
        val dualTele = TelemetryState(
            trip = TripSnapshot(distanceKm = 12.4, elapsedMs = 900_000L, avgSpeedKmh = 45.0, maxSpeedKmh = 88.0),
            tripB = TripSnapshot(distanceKm = 345.6, elapsedMs = 7_200_000L, avgSpeedKmh = 72.0, maxSpeedKmh = 124.0),
            activeTripLeg = TripLegId.TRIP_B,
            lifetimeGpsKm = 500.0,
            lifetimeEngineSec = 36_000L
        )
        val dispB = TripMetricFormatter.projectDisplay(dualTele)
        assertEquals("toTripDisplay must project Trip B distance when activeTripLeg == TRIP_B", 3456, dispB.distTenths)
        assertEquals(120, dispB.totalMinutes)
        assertEquals(72, dispB.avgInt)
        assertEquals(124, dispB.maxInt)

        val dispA = TripMetricFormatter.projectDisplay(dualTele.copy(activeTripLeg = TripLegId.TRIP_A))
        assertEquals(124, dispA.distTenths)
        assertEquals(15, dispA.totalMinutes)

        // 2) Night Drive 1280x720 bottom-left Trip card (227.875dp x 98.9dp) allocates enough width
        //    so all 3 default labels ('Пробег', 'Время', 'Ср/Макс км/ч') render with zero ellipsis
        val bodiesCls = findKtClass("TripComputerBodiesKt")
        val resolveCellLayout = findMethodOrFail(bodiesCls, "resolveTripCellLayoutSpec", 6)
        val nightLayout = resolveCellLayout.invoke(
            null,
            WidgetPrefs.DEFAULT_TRIP_CELLS,
            227.875f,
            true,
            false,
            true,
            false
        )!!
        @Suppress("UNCHECKED_CAST")
        val allocWidths = getProp(nightLayout, "getAllocatedWidthsDp") as List<Float>
        val labelSp = getProp(nightLayout, "getLabelSp") as Float
        assertEquals(3, allocWidths.size)
        assertTrue("labelSp must remain legible >= 9.5sp (was $labelSp)", labelSp >= 9.5f)
        // 'Ср/Макс км/ч' is 12 glyphs (~5.7dp/char at 10.5sp -> ~68.4dp); require >= 76dp allocated width
        assertTrue("Cell 2 ('Ср/Макс км/ч') width ${allocWidths[2]}dp must be >= 76dp to avoid ellipsis", allocWidths[2] >= 76f)
        assertTrue("Cell 0 ('Пробег') width ${allocWidths[0]}dp must be >= 52dp", allocWidths[0] >= 52f)
        assertTrue("Cell 1 ('Время') width ${allocWidths[1]}dp must be >= 46dp", allocWidths[1] >= 46f)

        // 3) Header chip layout prevents 44dp hitbox collision across Night Drive, veryCompact, ultraNarrow, and standard
        val widgetCls = findKtClass("TripComputerWidgetKt")
        val resolveHeader = findMethodOrFail(widgetCls, "resolveTripHeaderChipLayout", 9)
        val cases = listOf(
            arrayOf(227.875f, 98.9f, true, false, false, true, true, true, true),
            arrayOf(227.875f, 88.0f, true, true, false, true, true, true, true),
            arrayOf(185.0f, 98.0f, true, false, true, true, true, false, true),
            arrayOf(340.0f, 160.0f, false, false, false, true, true, true, true)
        )
        for (args in cases) {
            val spec = resolveHeader.invoke(null, *args)!!
            assertFalse(
                "Header chips must have zero horizontal hitbox overlap for ${args[0]}x${args[1]}",
                getProp(spec, "getHasHorizontalOverlap") as Boolean
            )
            assertFalse(
                "Header chips must have zero vertical hitbox overlap for ${args[0]}x${args[1]}",
                getProp(spec, "getHasVerticalOverlap") as Boolean
            )
        }
        val nightHeader = resolveHeader.invoke(null, 227.875f, 98.9f, true, false, false, true, true, true, true)!!
        assertTrue("Night Drive reset hit width >= 44dp", (getProp(nightHeader, "getResetHitWidthDp") as Float) >= 44f)
        assertTrue("Night Drive OBD hit width >= 44dp", (getProp(nightHeader, "getObdHitWidthDp") as Float) >= 44f)
        assertTrue("Night Drive Trip A/B hit width >= 44dp", (getProp(nightHeader, "getTripLegHitWidthDp") as Float) >= 44f)
        assertTrue("Night Drive header hit height >= 44dp", (getProp(nightHeader, "getHitMinHeightDp") as Float) >= 44f)

        // 4) TripComputerWidget exposes optional onToggleTripLeg param & renders A/B toggle
        val widgetSrc = readComponentSource("TripComputerWidget.kt")
        assertTrue("TripComputerWidget must expose optional onToggleTripLeg parameter", widgetSrc.contains("onToggleTripLeg"))
        assertTrue("TripComputerBodies must preserve tabularNums = true", readComponentSource("TripComputerBodies.kt").contains("tabularNums = true"))
    }

    // =========================================================================
    // 2. UX-004: FM Radio >=8dp clearance between Play/Mute and '104.3 Вера'
    //    preset row + distinct muted visual state
    // =========================================================================

    @Test
    fun ux004_radioCardVerticalClearanceAtLeast8DpAndMutedVisualState() {
        val radioCls = findKtClass("RadioCardWidgetKt")
        val resolveLayout = findMethodOrFail(radioCls, "resolveRadioVerticalLayout", 1)
        val resolveMute = findMethodOrFail(radioCls, "resolveRadioMuteVisualSpec", 2)

        val tiersWithMinH = listOf(
            RadioCardTier.fromDp(420f, 110f) to 110f,      // veryCompact floor (NightDrive 118.3dp, Teyes 3-row 132.9dp)
            RadioCardTier.fromDp(420f, 150f) to 150f,      // tightCompact floor (Teyes Cockpit compact)
            RadioCardTier.fromDp(420f, 158f) to 158f,      // compact floor (Teyes Cockpit compact)
            RadioCardTier.fromDp(420f, 172f) to 168f       // standard floor
        )
        for ((tier, minCardH) in tiersWithMinH) {
            val layout = resolveLayout.invoke(null, tier)!!
            val padDp = getProp(layout, "getPadDp") as Float
            val playH = getProp(layout, "getPlayBtnHeightDp") as Float
            val headerPresetGap = getProp(layout, "getHeaderToPresetGapDp") as Float
            val presetH = getProp(layout, "getPresetHeightDp") as Float
            val presetTransportGap = getProp(layout, "getPresetToTransportGapDp") as Float
            val transportH = getProp(layout, "getTransportHeightDp") as Float
            val playHitH = getProp(layout, "getPlayHitMinHeightDp") as Float
            val presetHitH = getProp(layout, "getPresetHitMinHeightDp") as Float

            assertTrue(
                "Header-to-preset clearance ($headerPresetGap dp) must be >= 8.0dp for $tier",
                headerPresetGap >= 8.0f
            )
            val totalMinH = padDp * 2f + playH + headerPresetGap + presetH + presetTransportGap + transportH
            assertTrue(
                "Radio vertical stack ($totalMinH dp) must fit inside ${minCardH}dp for $tier",
                totalMinH <= minCardH + 0.01f
            )
            val playDownOverhang = ((playHitH - playH) * 0.5f).coerceAtLeast(0f)
            val presetUpOverhang = ((presetHitH - presetH) * 0.5f).coerceAtLeast(0f)
            assertTrue(
                "Play/Mute ($playDownOverhang dp) + Preset ($presetUpOverhang dp) hitboxes must not collide across $headerPresetGap dp gap for $tier",
                playDownOverhang + presetUpOverhang <= headerPresetGap + 0.01f
            )
            if (!tier.veryCompact) {
                assertTrue("Two-line preset height ($presetH dp) must stay >= 38dp to avoid clipping '104.3 Вера'", presetH >= 38f)
                assertTrue("Transport buttons ($transportH dp) must stay >= 44dp", transportH >= 44f)
            }
        }

        // Distinct muted visual state in both Night and Day palettes
        for (p in listOf(nightPalette, dayPalette)) {
            val playing = resolveMute.invoke(null, true, p)!!
            val muted = resolveMute.invoke(null, false, p)!!
            assertFalse(getProp(playing, "isMuted") as Boolean)
            assertTrue(getProp(muted, "isMuted") as Boolean)
            assertNull(getProp(playing, "getStatusTagRu"))
            val mutedTag = getProp(muted, "getStatusTagRu") as String?
            assertTrue("Muted state must show explicit Russian muted tag", !mutedTag.isNullOrBlank())
            assertNotEquals(
                "Muted visualizer wave color must visually differ from active playing accent",
                getColorProp(playing, "getWavePrimaryColor"),
                getColorProp(muted, "getWavePrimaryColor")
            )
            assertNotEquals(
                "Muted Play/Mute accessibility description must reflect muted state",
                getProp(playing, "getPlayContentDesc"),
                getProp(muted, "getPlayContentDesc")
            )
        }
    }

    // =========================================================================
    // 3. BUG-012: AndroidAppWidgetSlot distinguishes Binder exceptions from
    //    orphaned null, isolates updateAppWidgetSize errors, advances size on
    //    success only, and keys AndroidView on (appWidgetId, appWidgetHost)
    // =========================================================================

    @Test
    fun bug012_androidAppWidgetSlotDistinguishesBinderErrorIsolatesSizeSyncAndKeysHost() {
        val utilCls = findKtClass("UtilityWidgetsKt")
        val resolveSafe = findMethodOrFail(utilCls, "resolveAppWidgetInfoSafe", 2)

        // 1) -1 -> Unbound (not orphaned)
        val unbound = resolveSafe.invoke(null, -1, { _: Int -> error("must not call lookup for -1") })!!
        assertEquals("Unbound", unbound.javaClass.simpleName)

        // 2) Genuine null return -> Orphaned (triggers removal)
        val orphaned = resolveSafe.invoke(null, 42, { _: Int -> null })!!
        assertEquals("Orphaned", orphaned.javaClass.simpleName)

        // 3) Thrown Binder/IPC exception -> TransientError (MUST NOT fire onOrphanedWidget!)
        val transient = resolveSafe.invoke(null, 42, { _: Int -> throw RuntimeException("DeadObjectException") })!!
        assertEquals("TransientError", transient.javaClass.simpleName)

        // 4) Non-null provider info -> Found
        val found = resolveSafe.invoke(null, 42, { _: Int -> "FakeProviderInfo" })!!
        assertEquals("Found", found.javaClass.simpleName)
        assertEquals("FakeProviderInfo", getProp(found, "getInfo"))

        // 5) Isolated size sync tracker advances dimensions ONLY on IPC success
        val trackerCls = runCatching { findKtClass("AppWidgetSizeSyncTracker") }.getOrNull()
        assertNotNull("AppWidgetSizeSyncTracker must exist in tools.hulauncher.ui.components", trackerCls)
        val tracker = trackerCls!!.getDeclaredConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(0, 0)
        val syncFn = findMethodOrFail(trackerCls, "syncIfNeeded", 4)

        var dispatchCount = 0
        // Transient Binder error during updateAppWidgetSize -> returns false, cached dims stay 0x0
        val failedSync = syncFn.invoke(tracker, true, 300, 180, { _: Int, _: Int ->
            dispatchCount++
            throw IllegalStateException("Binder IPC failed")
        }) as Boolean
        assertFalse("Failed IPC must return false", failedSync)
        assertEquals(1, dispatchCount)
        assertEquals("Cached width must NOT advance on IPC error", 0, getProp(tracker, "getLastWidthDp"))
        assertEquals("Cached height must NOT advance on IPC error", 0, getProp(tracker, "getLastHeightDp"))

        // Retry with same 300x180 succeeds -> advances cached dims
        val okSync = syncFn.invoke(tracker, true, 300, 180, { _: Int, _: Int -> dispatchCount++ }) as Boolean
        assertTrue("Retry IPC must succeed", okSync)
        assertEquals(2, dispatchCount)
        assertEquals(300, getProp(tracker, "getLastWidthDp"))
        assertEquals(180, getProp(tracker, "getLastHeightDp"))

        // Duplicate 300x180 is skipped (0 IPC calls)
        val dupSync = syncFn.invoke(tracker, true, 300, 180, { _: Int, _: Int -> dispatchCount++ }) as Boolean
        assertFalse("Unchanged dims after success must skip IPC", dupSync)
        assertEquals(2, dispatchCount)

        // 6) bindAppWidgetHostView isolates createView/attachView from non-fatal updateAppWidgetSize errors
        val bindFn = findMethodOrFail(utilCls, "bindAppWidgetHostView", 8)
        val bindTracker = trackerCls.getDeclaredConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(0, 0)
        var attached: Any? = null
        var sizeErrorCaught: Throwable? = null
        val created = bindFn.invoke(
            null,
            { "MockHostView" },
            { v: Any -> attached = v },
            true,
            280,
            160,
            { _: Any, _: Int, _: Int -> throw RuntimeException("Transient size IPC fail") },
            bindTracker,
            { err: Throwable -> sizeErrorCaught = err }
        )
        assertEquals("createView must succeed even when updateAppWidgetSize throws", "MockHostView", created)
        assertEquals("hostView must still be attached when updateAppWidgetSize throws", "MockHostView", attached)
        assertNotNull("onSizeError must observe size IPC exception", sizeErrorCaught)
        assertEquals(0, getProp(bindTracker, "getLastWidthDp"))
        assertEquals(0, getProp(bindTracker, "getLastHeightDp"))

        // 7) AndroidView key includes (appWidgetId, appWidgetHost)
        val utilSrc = readComponentSource("UtilityWidgets.kt")
        assertTrue("AndroidView must be keyed on (appWidgetId, appWidgetHost)", utilSrc.contains("key(appWidgetId, appWidgetHost)"))
    }

    // =========================================================================
    // 4. BUG-013: 360-minute weather/black-ice freshness enforced for BOTH
    //    online and offline-cache readings + stale badge instead of 'Онлайн'
    // =========================================================================

    @Test
    fun bug013_weatherFreshnessGuardsOnlineAndOfflineReadingsAndShowsStaleBadge() {
        val baseMin = 30_000_000L
        val onlineWeather = WeatherInfo(
            tempC = -2, feelsLikeC = -6, minC = -5, maxC = 1, windKmh = 10, wmoCode = 61,
            conditionRu = "Дождь", iconSymbol = "", updatedAtMs = baseMin * 60_000L,
            isOfflineCache = false
        )
        val offlineWeather = onlineWeather.copy(isOfflineCache = true)

        // Fresh within 0..360 min for BOTH online and offline
        assertTrue(WeatherMetricFormatter.isReadingFresh(onlineWeather, baseMin))
        assertTrue(WeatherMetricFormatter.isReadingFresh(onlineWeather, baseMin + 360L))
        assertTrue(WeatherMetricFormatter.isReadingFresh(offlineWeather, baseMin + 360L))

        // Stale at 361 min for BOTH online (overnight ACC sleep!) and offline
        assertFalse("Online weather MUST expire after 360 min", WeatherMetricFormatter.isReadingFresh(onlineWeather, baseMin + 361L))
        assertFalse("Offline weather MUST expire after 360 min", WeatherMetricFormatter.isReadingFresh(offlineWeather, baseMin + 361L))

        // Null / clock rollback / zero timestamp -> stale
        assertFalse(WeatherMetricFormatter.isReadingFresh(null, baseMin))
        assertFalse(WeatherMetricFormatter.isReadingFresh(onlineWeather, baseMin - 1L))
        assertFalse(WeatherMetricFormatter.isReadingFresh(onlineWeather.copy(updatedAtMs = 0L), baseMin))

        // Live WeatherForecastModel cache-age badge replaces removed dead resolveWeatherStatusBadgeRu
        val baseMs = baseMin * 60_000L
        assertEquals("Оффлайн", WeatherForecastModel.formatWidgetStatusBadgeRu(0L, baseMs, isRefreshing = false))
        assertEquals("Только что", WeatherForecastModel.formatWidgetStatusBadgeRu(baseMs, baseMs, isRefreshing = false))
        val staleBadge = WeatherForecastModel.formatWidgetStatusBadgeRu(baseMs, baseMs + 361L * 60_000L, isRefreshing = false)
        assertNotEquals("Stale online weather must NOT show 'Онлайн'", "Онлайн", staleBadge)
        assertEquals("> 6 ч", staleBadge)

        // Verify WeatherWidget in TelemetryAndUtilityWidgets.kt does NOT bypass freshness on !isOfflineCache
        val teleSrc = readComponentSource("TelemetryAndUtilityWidgets.kt")
        assertFalse("WeatherWidget must not bypass staleness when !weather.isOfflineCache", teleSrc.contains("!weather.isOfflineCache -> true"))
        assertFalse("WeatherWidget must not restrict staleness tracking to isOfflineCache only", teleSrc.contains("weather?.takeIf { it.isOfflineCache }"))
    }

    // =========================================================================
    // 5. BUG-014: Moto-hours-only oil OVERDUE displays 'ТО!' across all 4
    //    formatters and highlights the actual overdue metric in ServiceOilMetricsBody
    // =========================================================================

    @Test
    fun bug014_motoHoursOnlyOverdueShowsToAcrossAll4FormattersAndHighlightsHours() {
        val cfg = MaintenanceConfig(
            odometerBaseKm = 150_000.0,
            serviceStartOdoKm = 150_000.0,
            serviceIntervalKm = 7_500,
            serviceStartEngineSec = 0L,
            serviceIntervalHours = 250
        )
        // 1,000 km driven (6,500 km remaining -> km OK!), 260 moto-hours (overdue by hours alone!)
        val gpsKm = 1_000.0
        val engineSec = 260L * 3_600L
        val status = MaintenanceTracker.computeStatus(cfg, gpsKm, engineSec)
        assertEquals(ServiceAlertLevel.OVERDUE, status.alertLevel)
        assertTrue(status.serviceRemainingKm > 5_000.0)
        assertTrue(status.serviceRemainingHours <= 0.0)

        val offlineObd = ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED)
        val tele = TelemetryState(lifetimeGpsKm = gpsKm, lifetimeEngineSec = engineSec)
        val tripDisp = TripDisplay(0, 0, 0, 0, lifetimeGpsTenthsKm = 10_000, lifetimeEngineMins = 260 * 60)
        val speedoDisp = SpeedoDisplay(0, "С", 0, 0, true, lifetimeGpsTenthsKm = 10_000, lifetimeEngineMins = 260 * 60)

        // Formatter 1: ObdMetricFormatter.formatTile(OIL_REMAINING)
        val obdOil = ObdMetricFormatter.formatTile(ObdMetricKind.OIL_REMAINING, offlineObd, tele, cfg, nightPalette)
        assertEquals("formatObdMetric must display 'ТО!' on moto-hours-only OVERDUE", "ТО!", obdOil.value)
        assertEquals("ТО!", obdOil.compactValue)
        assertEquals(nightPalette.danger, obdOil.valueColor)
        assertTrue(obdOil.isAlerting)

        // Formatter 2: TripMetricFormatter.formatCell(OIL_REMAINING)
        val tripOil = TripMetricFormatter.formatCell(TripCellKind.OIL_REMAINING, tripDisp, cfg, null, nightPalette, ultraNarrow = false)
        assertEquals("formatTripCell must display 'ТО!' on moto-hours-only OVERDUE", "ТО!", tripOil.value)
        assertEquals("ТО!", tripOil.compactValue)
        assertEquals(nightPalette.danger, tripOil.valueColor)

        // Formatter 3: SpeedoMetricFormatter.resolveSubMetric(OIL_REMAINING)
        val speedoOil = SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OIL_REMAINING, speedoDisp, SpeedoObdSlice(), cfg, false, nightPalette)
        assertEquals("resolveSpeedoSubMetric must display 'ТО!' on moto-hours-only OVERDUE", "ТО!", speedoOil.first)
        assertEquals(nightPalette.danger, speedoOil.second)

        // Formatter 4: OdometerMetricsBody helper formatOdometerOilRemaining
        val bodiesCls = findKtClass("TripComputerBodiesKt")
        val fmtOdoOil = findMethodOrFail(bodiesCls, "formatOdometerOilRemaining", 2)
        assertEquals("ТО!", fmtOdoOil.invoke(null, status, false))
        assertEquals("ТО!", fmtOdoOil.invoke(null, status, true))

        // Negative criteria: OK / WARNING still show remaining km
        val okStatus = MaintenanceTracker.computeStatus(cfg, 1_000.0, 100L * 3_600L)
        assertEquals(ServiceAlertLevel.OK, okStatus.alertLevel)
        assertEquals("6 500 км", fmtOdoOil.invoke(null, okStatus, false))
        assertEquals("6 500", fmtOdoOil.invoke(null, okStatus, true))

        // ServiceOilMetricsBody accurate per-metric highlighting
        val resolveColors = findMethodOrFail(bodiesCls, "resolveServiceOilMetricColors", 2)
        val hoursOnlyCols = resolveColors.invoke(null, status, nightPalette) as Pair<*, *>
        assertEquals("Km cell must NOT turn red when only moto-hours is overdue", nightPalette.textHero, hoursOnlyCols.first)
        assertEquals("Moto-hours cell MUST turn danger red when moto-hours is overdue", nightPalette.danger, hoursOnlyCols.second)

        val kmOnlyStatus = MaintenanceTracker.computeStatus(cfg, 7_600.0, 100L * 3_600L)
        val kmOnlyCols = resolveColors.invoke(null, kmOnlyStatus, nightPalette) as Pair<*, *>
        assertEquals("Km cell MUST turn danger red when km is overdue", nightPalette.danger, kmOnlyCols.first)
        assertEquals("Moto-hours cell must stay normal when only km is overdue", nightPalette.textHero, kmOnlyCols.second)

        val warnHoursStatus = MaintenanceTracker.computeStatus(cfg, 1_000.0, 235L * 3_600L)
        val warnHoursCols = resolveColors.invoke(null, warnHoursStatus, nightPalette) as Pair<*, *>
        assertEquals(nightPalette.textHero, warnHoursCols.first)
        assertEquals(nightPalette.warning, warnHoursCols.second)
    }

    // =========================================================================
    // 6. BUG-015: Speedometer OBD_DIST_DTC requires hasLive before 'OBD Н/Д'
    //    and ENGINE_RPM supports unsupportedPids when live
    // =========================================================================

    @Test
    fun bug015_speedoSubMetricRequiresHasLiveBeforeUnsupportedAndSupportsRpmUnsupported() {
        val cfg = MaintenanceConfig()
        val disp = SpeedoDisplay(0, "С", 0, 0, false)

        // 1) Offline OBD with cached unsupportedPids MUST report 'OBD —' (never 'OBD Н/Д')
        val offlineWithUnsup = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.SEARCHING,
            unsupportedPids = setOf(ObdPid.DIST_SINCE_DTC, ObdPid.ENGINE_RPM)
        )
        assertFalse(offlineWithUnsup.hasLiveReadings)
        val offlineDistSlice = SpeedoMetricFormatter.projectObdSlice(offlineWithUnsup, SpeedSource.GPS, SpeedoSubMetric.OBD_DIST_DTC)
        assertFalse("toSpeedoObdSlice must gate distUnsupported on hasLiveReadings", offlineDistSlice.distUnsupported)
        assertEquals(
            "OBD —" to nightPalette.textSecondary,
            SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OBD_DIST_DTC, disp, offlineDistSlice, cfg, false, nightPalette)
        )
        // Even if slice is directly constructed with hasLive = false & distUnsupported = true
        assertEquals(
            "OBD —" to nightPalette.textSecondary,
            SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.OBD_DIST_DTC, disp, SpeedoObdSlice(hasLive = false, distUnsupported = true), cfg, false, nightPalette)
        )

        // 2) Live OBD with ENGINE_RPM in unsupportedPids MUST report 'OBD Н/Д'
        val liveRpmUnsup = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 88,
            rpm = null,
            unsupportedPids = setOf(ObdPid.ENGINE_RPM)
        )
        assertTrue(liveRpmUnsup.hasLiveReadings)
        val rpmUnsupSlice = SpeedoMetricFormatter.projectObdSlice(liveRpmUnsup, SpeedSource.GPS, SpeedoSubMetric.ENGINE_RPM)
        assertEquals(
            "OBD Н/Д" to nightPalette.textSecondary,
            SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.ENGINE_RPM, disp, rpmUnsupSlice, cfg, false, nightPalette)
        )

        // 3) Offline OBD with ENGINE_RPM unsupported still reports 'OBD —'
        val offlineRpmSlice = SpeedoMetricFormatter.projectObdSlice(offlineWithUnsup, SpeedSource.GPS, SpeedoSubMetric.ENGINE_RPM)
        assertEquals(
            "OBD —" to nightPalette.textSecondary,
            SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.ENGINE_RPM, disp, offlineRpmSlice, cfg, false, nightPalette)
        )

        // 4) Live readings remain unchanged
        val liveRpmOk = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, rpm = 2_450)
        assertEquals(
            "2450 об" to nightPalette.accentText,
            SpeedoMetricFormatter.resolveSubMetric(SpeedoSubMetric.ENGINE_RPM, disp, SpeedoMetricFormatter.projectObdSlice(liveRpmOk, SpeedSource.GPS, SpeedoSubMetric.ENGINE_RPM), cfg, false, nightPalette)
        )
    }

    // =========================================================================
    // 7. BUG-016: SpeedometerWidget preserves danger sub-metric color strictly
    //    above warning yellow during SpeedAlertState.APPROACHING
    // =========================================================================

    @Test
    fun bug016_speedometerPreservesDangerSubMetricAboveApproachingWarning() {
        val teleCls = findKtClass("TelemetryAndUtilityWidgetsKt")
        val resolveSubColor = findMethodOrFail(teleCls, "resolveSpeedoSubTextColor", 3)

        fun invokeColor(alert: SpeedAlertState, base: Color, palette: LacettiPalette): Color {
            val raw = resolveSubColor.invoke(null, alert, base.value.toLong(), palette)
            return when (raw) {
                is Color -> raw
                is Long -> Color(raw.toULong())
                else -> error("Unexpected color result: $raw")
            }
        }

        for (p in listOf(nightPalette, dayPalette)) {
            assertEquals("APPROACHING must preserve palette.danger", p.danger, invokeColor(SpeedAlertState.APPROACHING, p.danger, p))
            assertEquals("APPROACHING highlights normal accentText in warning", p.warning, invokeColor(SpeedAlertState.APPROACHING, p.accentText, p))
            assertEquals("APPROACHING highlights success in warning", p.warning, invokeColor(SpeedAlertState.APPROACHING, p.success, p))
            assertEquals("EXCEEDING escalates normal sub-metric to danger", p.danger, invokeColor(SpeedAlertState.EXCEEDING, p.accentText, p))
            assertEquals("EXCEEDING preserves danger", p.danger, invokeColor(SpeedAlertState.EXCEEDING, p.danger, p))
            assertEquals("NORMAL preserves base danger", p.danger, invokeColor(SpeedAlertState.NORMAL, p.danger, p))
            assertEquals("NORMAL preserves base success", p.success, invokeColor(SpeedAlertState.NORMAL, p.success, p))
        }
    }

    // =========================================================================
    // 8. BUG-017: TripComputerWidget resetHint clears on mode change, restarts
    //    1.4s timer via monotonic token, and keeps ultraNarrow icon-only
    // =========================================================================

    @Test
    fun bug017_tripResetHintClearsOnModeSwitchExtendsTimerWithTokenAndKeepsUltraNarrowIconOnly() {
        val stateCls = runCatching { findKtClass("TripResetHintState") }.getOrNull()
        assertNotNull("TripResetHintState must exist in tools.hulauncher.ui.components", stateCls)
        val widgetCls = findKtClass("TripComputerWidgetKt")
        val resolveChipDisplay = findMethodOrFail(widgetCls, "resolveTripResetChipDisplay", 3)

        val ctor = stateCls!!.getDeclaredConstructor(TripCardMode::class.java, String::class.java, Int::class.javaPrimitiveType)
        val onTap = findMethodOrFail(stateCls, "onShortTap", 0)
        val onDone = findMethodOrFail(stateCls, "onResetCompleted", 0)
        val onMode = findMethodOrFail(stateCls, "onModeChanged", 1)
        val onExpire = findMethodOrFail(stateCls, "onTimerExpired", 1)

        var st = ctor.newInstance(TripCardMode.TRIP, null, 0)
        // Repeated taps bump monotonic token so LaunchedEffect restarts 1.4s timer
        st = onTap.invoke(st)!!
        val tok1 = getProp(st, "getToken") as Int
        assertNotNull(getProp(st, "getHint"))
        st = onTap.invoke(st)!!
        val tok2 = getProp(st, "getToken") as Int
        assertTrue("Repeated tap must monotonically increment token ($tok1 -> $tok2)", tok2 > tok1)

        // Stale timer firing for tok1 must NOT clear active hint from tok2
        val afterStaleExpire = onExpire.invoke(st, tok1)!!
        assertNotNull("Stale timer token must not clear newer hint", getProp(afterStaleExpire, "getHint"))

        // Matching timer firing for tok2 clears hint
        val afterRealExpire = onExpire.invoke(st, tok2)!!
        assertNull("Matching timer token must clear hint", getProp(afterRealExpire, "getHint"))

        // Switching TripCardMode clears hint immediately (no cross-mode bleed)
        val tappedTrip = onTap.invoke(ctor.newInstance(TripCardMode.TRIP, null, 0))!!
        val switchedToService = onMode.invoke(tappedTrip, TripCardMode.SERVICE)!!
        assertNull("Mode switch TRIP -> SERVICE must clear resetHint", getProp(switchedToService, "getHint"))

        val doneOil = onDone.invoke(switchedToService)!!
        assertEquals("DONE_OIL", getProp(doneOil, "getHint"))
        val switchedToTrip = onMode.invoke(doneOil, TripCardMode.TRIP)!!
        assertNull("Mode switch SERVICE -> TRIP must clear DONE_OIL hint", getProp(switchedToTrip, "getHint"))

        // ultraNarrow chip MUST stay icon-only (empty label) across null, prompt, and DONE states
        for (hint in listOf(null, "Удерж.", "DONE_TRIP", "DONE_OIL")) {
            val dispNarrow = resolveChipDisplay.invoke(null, hint, TripCardMode.TRIP, true)!!
            assertEquals("ultraNarrow chip must stay icon-only for hint=$hint", "", getProp(dispNarrow, "getLabel"))
        }
        val dispDoneNormal = resolveChipDisplay.invoke(null, "DONE_TRIP", TripCardMode.TRIP, false)!!
        assertEquals("Сброс", getProp(dispDoneNormal, "getLabel"))
        assertTrue(getProp(dispDoneNormal, "getShowCheckIcon") as Boolean)
        assertTrue(getProp(dispDoneNormal, "isSuccess") as Boolean)
    }

    // =========================================================================
    // 9. BUG-018: Shared rememberGatedStateSlice exposes synchronous snapshot
    //    on Frame 1 of every dashboardActive/slot/config transition while
    //    keeping 0 Hz background collection when inactive
    // =========================================================================

    @Test
    fun bug018_rememberGatedStateSliceExposesSynchronousSnapshotOnFrame1OfTransitions() {
        val bannerCls = findKtClass("EngineAlertBannerKt")
        val emissionCls = runCatching { findKtClass("GatedSliceEmission") }.getOrNull()
        assertNotNull("GatedSliceEmission must exist in tools.hulauncher.ui.components", emissionCls)
        val resolveDisplay = findMethodOrFail(bannerCls, "resolveGatedSliceDisplayValue", 3)

        val emissionCtor = emissionCls!!.getDeclaredConstructor(Any::class.java, Any::class.java)
        val tokenA = Any()
        val tokenB = Any()
        val tokenC = Any()

        // 1) Initial composition before collector emits -> returns syncSnapshot
        assertEquals(true, resolveDisplay.invoke(null, tokenA, true, null))

        // 2) Live emission on active tokenA -> returns live emission value
        val liveA = emissionCtor.newInstance(tokenA, false)
        assertEquals(false, resolveDisplay.invoke(null, tokenA, true, liveA))

        // 3) Frame 1 of dashboardActive false -> true transition (new tokenB, stale collected emission from tokenA)
        //    MUST immediately return fresh syncSnapshot = true (e.g., Drive-Lock engaged while hidden!)
        assertEquals(true, resolveDisplay.invoke(null, tokenB, true, liveA))

        // 4) Frame 1 of slot/config change (tokenB -> tokenC while collected still holds tokenB)
        val liveB = emissionCtor.newInstance(tokenB, "OLD_SLICE")
        assertEquals("NEW_SYNC_SLICE", resolveDisplay.invoke(null, tokenC, "NEW_SYNC_SLICE", liveB))

        // 5) All owned gated slice components delegate to rememberGatedStateSlice (with 0 Hz emptyFlow when inactive)
        val bannerSrc = readComponentSource("EngineAlertBanner.kt")
        assertTrue("EngineAlertBanner must define rememberGatedStateSlice", bannerSrc.contains("fun <T, R> rememberGatedStateSlice("))
        assertTrue("rememberGatedStateSlice must gate inactive dashboard with emptyFlow()", bannerSrc.contains("emptyFlow()"))
        for (fileName in listOf(
            "EngineAlertBanner.kt",
            "ObdGaugesWidget.kt",
            "TelemetryAndUtilityWidgets.kt",
            "TripComputerWidget.kt",
            "TripComputerBodies.kt",
            "UtilityWidgets.kt"
        )) {
            val src = readComponentSource(fileName)
            assertTrue("$fileName must use rememberGatedStateSlice", src.contains("rememberGatedStateSlice"))
        }
    }

    // =========================================================================
    // 10. BUG-019: PinnedAppsWidget deduplicates packageName keys, caps at 8,
    //     preserves ordering, and drives header count & tiles from single list
    // =========================================================================

    @Test
    fun bug019_pinnedAppsNormalizationDeduplicatesCapsAt8AndPreservesOrder() {
        val utilCls = findKtClass("UtilityWidgetsKt")
        val normalizeFn = findMethodOrFail(utilCls, "normalizePinnedApps", 1)

        val raw = listOf(
            InstalledApp("com.app.1", "First 1"),
            InstalledApp("com.app.2", "App 2"),
            InstalledApp("com.app.1", "Duplicate 1"),
            InstalledApp("com.app.3", "App 3"),
            InstalledApp("com.app.2", "Duplicate 2"),
            InstalledApp("com.app.4", "App 4"),
            InstalledApp("com.app.5", "App 5"),
            InstalledApp("com.app.6", "App 6"),
            InstalledApp("com.app.7", "App 7"),
            InstalledApp("com.app.8", "App 8"),
            InstalledApp("com.app.9", "App 9"),
            InstalledApp("com.app.10", "App 10")
        )
        @Suppress("UNCHECKED_CAST")
        val normalized = normalizeFn.invoke(null, raw) as List<InstalledApp>
        assertEquals("Must cap at 8 unique apps", 8, normalized.size)
        assertEquals(
            listOf("com.app.1", "com.app.2", "com.app.3", "com.app.4", "com.app.5", "com.app.6", "com.app.7", "com.app.8"),
            normalized.map { it.packageName }
        )
        assertEquals("Must preserve first occurrence metadata", "First 1", normalized[0].label)

        @Suppress("UNCHECKED_CAST")
        val emptyNorm = normalizeFn.invoke(null, emptyList<InstalledApp>()) as List<InstalledApp>
        assertTrue(emptyNorm.isEmpty())

        val utilSrc = readComponentSource("UtilityWidgets.kt")
        assertTrue("PinnedAppsWidget must normalize pinnedApps via remember", utilSrc.contains("normalizePinnedApps(pinnedApps)"))
        assertFalse("PinnedAppsWidget header must not display raw unnormalized pinnedApps.size", utilSrc.contains("ИЗБРАННЫЕ (\${pinnedApps.size})"))
    }

    // =========================================================================
    // 11. BUG-020: BigMediaCard track-info click routes all 11 BLUETOOTH_PACKAGES
    //     consistently to OpenBluetoothAudio while keeping non-BT apps direct
    // =========================================================================

    @Test
    fun bug020_bigMediaCardRoutesAll11BluetoothPackagesToBluetoothAudio() {
        val mediaCls = findKtClass("MediaAndRadioCardsKt")
        val resolveTarget = findMethodOrFail(mediaCls, "resolveMediaInfoClickTarget", 1)

        val all11BtPackages = listOf(
            "com.autochips.bluetooth",
            "com.android.bluetooth",
            "com.xyauto.bluetooth",
            "com.xygala.bluetooth",
            "com.xyauto.btmusic",
            "com.xyauto.bt",
            "com.syu.bt",
            "com.qf.btmusic",
            "com.ts.bt",
            "com.tw.bt",
            "com.microntek.bluetooth"
        )
        for (pkg in all11BtPackages) {
            val state = MediaState(sourcePackage = pkg, sourceLabel = "Bluetooth Audio", isPlaying = true)
            assertTrue("$pkg must satisfy media.isBluetoothSource", state.isBluetoothSource)
            val target = resolveTarget.invoke(null, state)!!
            assertEquals("BT package $pkg must route to OpenBluetoothAudio", "OpenBluetoothAudio", target.javaClass.simpleName)

            val upperState = MediaState(sourcePackage = pkg.uppercase(), sourceLabel = "МЕДИА")
            val upperTarget = resolveTarget.invoke(null, upperState)!!
            assertEquals("Uppercase BT package $pkg must route to OpenBluetoothAudio", "OpenBluetoothAudio", upperTarget.javaClass.simpleName)
        }

        // Blank package with Bluetooth Audio label -> OpenBluetoothAudio
        val labelOnlyBt = resolveTarget.invoke(null, MediaState(sourcePackage = "", sourceLabel = "Bluetooth Audio"))!!
        assertEquals("OpenBluetoothAudio", labelOnlyBt.javaClass.simpleName)

        // Non-BT players (Yandex Music, Spotify) preserve direct onOpenSourceApp routing
        val ym = resolveTarget.invoke(null, MediaState(sourcePackage = "ru.yandex.music", sourceLabel = "Яндекс Музыка"))!!
        assertEquals("OpenSourceApp", ym.javaClass.simpleName)
        assertEquals("ru.yandex.music", getProp(ym, "getPackageName"))

        val spotify = resolveTarget.invoke(null, MediaState(sourcePackage = "com.spotify.music", sourceLabel = "Spotify"))!!
        assertEquals("OpenSourceApp", spotify.javaClass.simpleName)
        assertEquals("com.spotify.music", getProp(spotify, "getPackageName"))

        // Empty fallback -> OpenYandexMusic
        val fallback = resolveTarget.invoke(null, MediaState(sourcePackage = "", sourceLabel = "МЕДИА"))!!
        assertEquals("OpenYandexMusic", fallback.javaClass.simpleName)
    }

    // =========================================================================
    // 12. BUG-021: Clean half-open float boundaries in WeatherCardTier.fromDp
    //     (210..280) and PinnedAppsTier.fromDp (130..165)
    // =========================================================================

    @Test
    fun bug021_weatherCardTierAndPinnedAppsTierCleanHalfOpenFloatBoundaries() {
        // WeatherCardTier: [210, 280) vs [280, +inf) — zero gap in (279.9, 280.0)!
        val wxGapMid = WeatherCardTier.fromDp(279.95f, 120f)
        assertTrue("279.95dp must be wide", wxGapMid.wide)
        assertFalse("279.95dp must NOT be wideTwoZone", wxGapMid.wideTwoZone)
        assertTrue("279.95dp with h>=115 must be wideSplitBottom (no dead gap!)", wxGapMid.wideSplitBottom)

        val wxJustBelow280 = WeatherCardTier.fromDp(279.999f, 115f)
        assertFalse(wxJustBelow280.wideTwoZone)
        assertTrue(wxJustBelow280.wideSplitBottom)

        val wxExact280 = WeatherCardTier.fromDp(280.0f, 120f)
        assertTrue(wxExact280.wideTwoZone)
        assertFalse("280.0dp must NOT also be wideSplitBottom", wxExact280.wideSplitBottom)

        val wxExact210 = WeatherCardTier.fromDp(210.0f, 115f)
        assertTrue(wxExact210.wide)
        assertTrue(wxExact210.wideSplitBottom)
        assertFalse(wxExact210.wideTwoZone)

        val wxBelow210 = WeatherCardTier.fromDp(209.99f, 120f)
        assertFalse(wxBelow210.wide)
        assertFalse(wxBelow210.wideSplitBottom)

        // PinnedAppsTier: [130, 165) vs [165, +inf) — zero overlap at hDp == 165.0f!
        val pinExact165 = PinnedAppsTier.fromDp(350f, 165.0f)
        assertTrue(pinExact165.allowTwoRows)
        assertFalse("165.0dp must NOT overlap compactTwoRows", pinExact165.compactTwoRows)

        val pinJustBelow165 = PinnedAppsTier.fromDp(350f, 164.99f)
        assertTrue(pinJustBelow165.compactTwoRows)

        val pinExact130 = PinnedAppsTier.fromDp(300f, 130.0f)
        assertFalse(pinExact130.compact)
        assertTrue(pinExact130.allowTwoRows)
        assertTrue(pinExact130.compactTwoRows)

        val pinBelow130 = PinnedAppsTier.fromDp(300f, 129.99f)
        assertTrue(pinBelow130.compact)
        assertFalse(pinBelow130.compactTwoRows)
    }

    // =========================================================================
    // 13. UX-009: EditableWidgetFrame clamps vertical/horizontal hitboxes to
    //     non-overlapping half-gap bounds and avoids crushing extra actions
    // =========================================================================

    @Test
    fun ux009_editableWidgetFrameClampsHitboxesAndPreventsExtraActionCrushing() {
        val editCls = findKtClass("EditableWidgetFrameKt")
        val computeMetrics = findMethodOrFail(editCls, "computeEditBarMetrics", 4)

        val geometries = listOf(
            109f to 60f,
            109f to 68f,
            120f to 70f,
            130f to 96f,
            135f to 60f,
            155f to 60f,
            180f to 60f,
            220f to 60f,
            160f to 76f,
            190f to 105f,
            260f to 180f,
            340f to 200f
        )
        for ((w, h) in geometries) {
            for (hasExtras in listOf(false, true)) {
                val twoExtrasOptions = if (hasExtras) listOf(false, true) else listOf(false)
                for (hasTwoExtras in twoExtrasOptions) {
                    val m = computeMetrics.invoke(null, w, h, hasExtras, hasTwoExtras)!!
                    val ctx = "${w}x${h} extras=$hasExtras two=$hasTwoExtras layout=${getProp(m, "getLayout")}"
                    assertFalse("Hide/Move hitboxes must not overlap ($ctx)", getProp(m, "getHideOverlapsMove") as Boolean)
                    assertFalse("Hide/Extra hitboxes must not overlap ($ctx)", getProp(m, "getHideOverlapsExtra") as Boolean)
                    assertFalse("Extra/Move hitboxes must not overlap ($ctx)", getProp(m, "getExtraOverlapsMove") as Boolean)
                    assertFalse("Move sibling hitboxes must not overlap ($ctx)", getProp(m, "getMoveChipsOverlap") as Boolean)
                    if (hasExtras) {
                        val availW = getProp(m, "getExtraAvailableWidthDp") as Float
                        assertTrue("Extra action area ($availW dp) must not be crushed ($ctx)", availW >= 36f)
                    }
                }
            }
        }

        // ULTRA_SLIM with extras at 140x60dp must switch out of crushed single-row into SPLIT_TOP_BOTTOM
        val narrowWithExtras = computeMetrics.invoke(null, 140f, 60f, true, false)!!
        assertEquals("SPLIT_TOP_BOTTOM", (getProp(narrowWithExtras, "getLayout") as Enum<*>).name)

        // Spacious card preserves full >=44dp hitboxes
        val spacious = computeMetrics.invoke(null, 340f, 200f, false, false)!!
        assertTrue((getProp(spacious, "getHideHitHeightDp") as Float) >= 44f)
        assertTrue((getProp(spacious, "getMoveHitHeightDp") as Float) >= 44f)
        assertTrue((getProp(spacious, "getHideHitWidthDp") as Float) >= 44f)
    }

    // =========================================================================
    // 14. BUG-103: ColorWheelPicker rejects NaN/Inf deadzoneRadiusPx, syncs
    //     external/swatch updates without clobbering on cancel, and prevents
    //     mid-drag dispose commit races
    // =========================================================================

    @Test
    fun bug103_colorWheelInteractionStateSyncsExternalHueBlocksDisposeCommitAndRejectsNaNDeadzone() {
        // 1) Non-finite deadzoneRadiusPx must be rejected (must NOT bypass deadzone!)
        assertNull("NaN deadzone must return null", resolveWheelAngleHue(150f, 100f, 100f, 100f, Float.NaN))
        assertNull("+Inf deadzone must return null", resolveWheelAngleHue(150f, 100f, 100f, 100f, Float.POSITIVE_INFINITY))
        assertNull("-Inf deadzone must return null", resolveWheelAngleHue(150f, 100f, 100f, 100f, Float.NEGATIVE_INFINITY))

        // 2) Pure ColorWheelInteractionState drag/cancel/swatch/dispose state machine
        val stateCls = runCatching { findKtClass("ColorWheelInteractionState") }.getOrNull()
        assertNotNull("ColorWheelInteractionState must exist in tools.hulauncher.ui.components", stateCls)
        val ctor = stateCls!!.getDeclaredConstructor(Float::class.javaPrimitiveType)
        val onExt = findMethodOrFail(stateCls, "onExternalHueChanged", 1)
        val onSwatch = findMethodOrFail(stateCls, "onSwatchSelected", 1)
        val onStart = findMethodOrFail(stateCls, "onDragStart", 2)
        val onMove = findMethodOrFail(stateCls, "onDragMove", 2)
        val onEnd = findMethodOrFail(stateCls, "onDragEnd", 3)

        // Case A: Concurrent swatch/external hue update during drag followed by cancel -> syncs to 352f, NEVER reverts to 205f!
        val s1 = ctor.newInstance(205f)
        assertEquals(120f, onStart.invoke(s1, 120.4f, true) as Float, 1e-4f)
        assertNull("1-degree quantization must suppress redundant sub-degree move", onMove.invoke(s1, 120.2f, true))
        assertEquals(121f, onMove.invoke(s1, 121.1f, true) as Float, 1e-4f)
        // Concurrent swatch/external commit arrives mid-drag
        onExt.invoke(s1, 352f)
        val cancelOutcome = onEnd.invoke(s1, false, false, true)!!
        assertEquals("Cancel after external update must sync preview to 352°", 352f, getProp(cancelOutcome, "getPreviewHue") as Float, 1e-4f)
        assertNull("Cancelled drag must never commit", getProp(cancelOutcome, "getEmitCommitted"))
        val cancelEmit = getProp(cancelOutcome, "getEmitSelected") as Float?
        if (cancelEmit != null) {
            assertEquals("If live preview synced on cancel, it must sync to 352° (never stale 205°)", 352f, cancelEmit, 1e-4f)
        }

        // Case B: Mid-drag dispose -> NEVER commits and NEVER invokes selection callbacks!
        val s2 = ctor.newInstance(205f)
        onStart.invoke(s2, 90f, true)
        val disposeOutcome = onEnd.invoke(s2, false, true, true)!!
        assertNull("Disposed drag must never commit", getProp(disposeOutcome, "getEmitCommitted"))
        assertNull("Disposed drag must never fire onHueSelected", getProp(disposeOutcome, "getEmitSelected"))

        // Case C: Clean drag completion commits quantized final hue
        val s3 = ctor.newInstance(205f)
        onStart.invoke(s3, 274.3f, true)
        val doneOutcome = onEnd.invoke(s3, true, false, true)!!
        assertEquals(274f, getProp(doneOutcome, "getPreviewHue") as Float, 1e-4f)
        assertEquals(274f, getProp(doneOutcome, "getEmitSelected") as Float, 1e-4f)
        assertEquals(274f, getProp(doneOutcome, "getEmitCommitted") as Float, 1e-4f)

        // Case D: Swatch selection updates external + preview cleanly
        assertEquals(40f, onSwatch.invoke(s3, 40f) as Float, 1e-4f)
        assertEquals(40f, getProp(s3, "getPreviewHue") as Float, 1e-4f)
    }

    // =========================================================================
    // 15. BUG-104: CompactTouchHitbox safe multi-content Layout & Dp.Unspecified,
    //     horizontal sibling cap in LargeThumb*Button, and clean label semantics
    // =========================================================================

    @Test
    fun bug104_compactTouchHitboxHandlesMultiContentUnspecifiedDpHorizontalCapAndButtonSemantics() {
        val chromeCls = findKtClass("CommonChromeKt")
        val resolveHitMinPx = findMethodOrFail(chromeCls, "resolveHitMinPx", 2)
        val clampedHitbox = findMethodOrFail(chromeCls, "computeClampedHitboxPx", 6)
        val resolveBtnDesc = findMethodOrFail(chromeCls, "resolveThumbButtonContentDescription", 2)

        // 1) Dp.Unspecified / NaN / non-positive densities safely produce 0px (no crash or Int.MIN_VALUE)
        assertEquals(0, resolveHitMinPx.invoke(null, Dp.Unspecified.value, 2f))
        assertEquals(0, resolveHitMinPx.invoke(null, Float.NaN, 2f))
        assertEquals(0, resolveHitMinPx.invoke(null, -10f, 2f))
        assertEquals(0, resolveHitMinPx.invoke(null, 44f, 0f))
        assertEquals(0, resolveHitMinPx.invoke(null, 44f, Float.NaN))
        assertEquals(59, resolveHitMinPx.invoke(null, 44f, 1.33125f))

        // 2) Horizontal expansion capped to sibling gap while preserving >=44px vertical comfort
        val dense = clampedHitbox.invoke(null, 30, 30, 44, 44, 4, Int.MAX_VALUE) as Pair<*, *>
        assertEquals("Horizontal hitbox must cap at visualW + siblingGap (30+4=34)", 34, dense.first)
        assertEquals("Vertical hitbox must preserve 44px comfort", 44, dense.second)

        val wideEnough = clampedHitbox.invoke(null, 52, 30, 44, 44, 4, Int.MAX_VALUE) as Pair<*, *>
        assertEquals(52, wideEnough.first)
        assertEquals(44, wideEnough.second)

        // 3) LargeThumbButton contentDescription defaults to contentDesc ?: label
        assertEquals("−0.1", resolveBtnDesc.invoke(null, "−0.1", null))
        assertEquals("Частота −0.1 МГц", resolveBtnDesc.invoke(null, "−0.1", "Частота −0.1 МГц"))
        assertEquals("−0.1", resolveBtnDesc.invoke(null, "−0.1", "   "))
        assertNull(resolveBtnDesc.invoke(null, " ", null))

        // 4) CompactTouchHitbox uses multi-content Layout (no unsafe measurables[0..1]) & clears duplicate semantics
        val chromeSrc = readComponentSource("CommonChrome.kt")
        assertTrue("CompactTouchHitbox must use multi-content Layout(contents = ...)", chromeSrc.contains("contents = listOf("))
        assertFalse("CompactTouchHitbox must not unsafely index measurables[1]", chromeSrc.contains("measurables[1]"))
        assertTrue("LargeThumbButton must clear duplicate inner visual semantics", chromeSrc.contains("clearAndSetSemantics"))
    }

    // =========================================================================
    // 16. BUG-105: ScrollEdgeOverlay guards Int.MAX_VALUE sentinel and
    //     LazyListScrollEdgeOverlay accounts for mainAxisItemSpacing + padding
    // =========================================================================

    @Test
    fun bug105_scrollEdgeOverlayGuardsIntMaxValueAndLazyScrollbarAccountsForSpacingAndPadding() {
        val chromeCls = findKtClass("CommonChromeKt")
        val isValidMax = findMethodOrFail(chromeCls, "isValidScrollMaxValue", 1)

        assertFalse("maxValue == 0 is not scrollable", isValidMax.invoke(null, 0) as Boolean)
        assertFalse("negative maxValue is invalid", isValidMax.invoke(null, -10) as Boolean)
        assertFalse("Unmeasured ScrollState.maxValue == Int.MAX_VALUE MUST be rejected", isValidMax.invoke(null, Int.MAX_VALUE) as Boolean)
        assertTrue(isValidMax.invoke(null, 1) as Boolean)
        assertTrue(isValidMax.invoke(null, 420) as Boolean)
        assertTrue(isValidMax.invoke(null, Int.MAX_VALUE - 1) as Boolean)

        // LazyListScrollEdgeOverlay accounts for mainAxisItemSpacing + before/afterContentPadding (zero 1px->100% jump!)
        val computeLazy = findMethodOrFail(chromeCls, "computeLazyScrollbarMetrics", 12)
        // 5 items * 68px = 340px (looks <= 360px without spacing!), PLUS 4*8px spacing + 6px before + 6px after = 384px!
        val atZero = computeLazy.invoke(null, 5, 5, 0, 0, 68, 360f, 340, true, false, 8, 6, 6)!!
        assertTrue(getProp(atZero, "getVisible") as Boolean)
        assertEquals(0f, getProp(atZero, "getProgress") as Float, 1e-4f)

        val atOnePx = computeLazy.invoke(null, 5, 5, 0, 1, 68, 360f, 340, true, true, 8, 6, 6)!!
        val progressAt1Px = getProp(atOnePx, "getProgress") as Float
        assertTrue(
            "1px scroll MUST NOT jump thumb to 100% (got progress=$progressAt1Px)",
            progressAt1Px in 0.01f..0.15f
        )

        val atHalf = computeLazy.invoke(null, 5, 5, 0, 12, 68, 360f, 340, true, true, 8, 6, 6)!!
        val progressAtHalf = getProp(atHalf, "getProgress") as Float
        assertTrue(
            "12px of 24px overflow should be ~50% progress (got $progressAtHalf)",
            progressAtHalf in 0.40f..0.60f
        )

        val chromeSrc = readComponentSource("CommonChrome.kt")
        assertTrue("LazyListScrollEdgeOverlay must pass mainAxisItemSpacing", chromeSrc.contains("info.mainAxisItemSpacing"))
        assertTrue("LazyListScrollEdgeOverlay must pass beforeContentPadding", chromeSrc.contains("info.beforeContentPadding"))
        assertTrue("LazyListScrollEdgeOverlay must pass afterContentPadding", chromeSrc.contains("info.afterContentPadding"))
    }

    // =========================================================================
    // 17. BUG-106: NumericKeypadOverlay rejects invalid calendar initialDateDigits,
    //     supports first-digit replace on prefilled dates (keeping Backspace),
    //     consumes modal drag events, and fixes 20M range hint clamping
    // =========================================================================

    @Test
    fun bug106_numericKeypadRejectsInvalidInitialDateReplacesPrefilledDateConsumesDragAndFixes20MClamp() {
        // 1) Invalid calendar dates in initialDateDigits MUST be rejected via ServiceSchedule.parseDateDigitsToEpochDay
        val invalidFeb29 = NumericKeypadSpec("ОСАГО", "", inputMode = KeypadInputMode.DATE_DDMMYYYY, initialDateDigits = "29022025")
        assertEquals("29.02.2025 is not a leap year and must be rejected", "", resolveInitialDateDigits(invalidFeb29))

        val invalidApr31 = NumericKeypadSpec("ОСАГО", "", inputMode = KeypadInputMode.DATE_DDMMYYYY, initialDateDigits = "31042026")
        assertEquals("31.04.2026 is invalid and must be rejected", "", resolveInitialDateDigits(invalidApr31))

        val validLeap = NumericKeypadSpec("ОСАГО", "", inputMode = KeypadInputMode.DATE_DDMMYYYY, initialDateDigits = "29022024")
        assertEquals("29022024", resolveInitialDateDigits(validLeap))

        // 2) First-digit replacement on prefilled DATE_DDMMYYYY while preserving Backspace single-char delete
        val keypadCls = findKtClass("NumericKeypadOverlayKt")
        val initEditFn = findMethodOrFail(keypadCls, "initialKeypadEditState", 1)
        val reduceEditFn = findMethodOrFail(keypadCls, "reduceKeypadEditState", 3)

        val prefilledDateSpec = NumericKeypadSpec("ОСАГО", "ДД.ММ.ГГГГ", inputMode = KeypadInputMode.DATE_DDMMYYYY, initialDateDigits = "15032027")
        val initDate = initEditFn.invoke(null, prefilledDateSpec)!!
        assertEquals("15032027", getProp(initDate, "getDigits"))
        assertTrue("Prefilled date must arm replaceOnNextDigit", getProp(initDate, "getReplaceOnNextDigit") as Boolean)

        // Digit tap replaces prefilled 8-digit date cleanly
        val afterFirstDigit = reduceEditFn.invoke(null, initDate, KeypadKey.Digit('2'), prefilledDateSpec)!!
        assertEquals("2", getProp(afterFirstDigit, "getDigits"))
        assertFalse(getProp(afterFirstDigit, "getReplaceOnNextDigit") as Boolean)
        val afterSecondDigit = reduceEditFn.invoke(null, afterFirstDigit, KeypadKey.Digit('0'), prefilledDateSpec)!!
        assertEquals("20", getProp(afterSecondDigit, "getDigits"))

        // Backspace on prefilled date preserves single-char deletion
        val afterBackspace = reduceEditFn.invoke(null, initDate, KeypadKey.Backspace, prefilledDateSpec)!!
        assertEquals("1503202", getProp(afterBackspace, "getDigits"))
        assertFalse(getProp(afterBackspace, "getReplaceOnNextDigit") as Boolean)

        // 3) Range hints & subtitle must NOT clamp at 20M (20_000_000) and must handle missing date callback
        val formatIntFn = findMethodOrFail(keypadCls, "formatKeypadInt", 1)
        assertEquals("99 999 999", formatIntFn.invoke(null, 99_999_999))
        assertEquals("25 000 000", formatIntFn.invoke(null, 25_000_000))

        val resolveHintFn = findMethodOrFail(keypadCls, "resolveKeypadHint", 3)
        val bigRangeSpec = NumericKeypadSpec("Число", "ед", initialValue = 25_000_000, minValue = 0, maxValue = 99_999_999, maxDigits = 8)
        val bigHint = resolveHintFn.invoke(null, bigRangeSpec, "25000000", false)!!
        val bigHintText = getProp(bigHint, "getText") as String
        assertTrue("Range hint must show 99 999 999 without 20M clamp (got '$bigHintText')", bigHintText.contains("99 999 999"))

        val missingCbHint = resolveHintFn.invoke(null, prefilledDateSpec, "15032027", false)!!
        assertTrue("Missing date callback must surface error hint", getProp(missingCbHint, "isError") as Boolean)

        // 4) Scrim & card consume modal drag pointer events
        val keypadSrc = readComponentSource("NumericKeypadOverlay.kt")
        assertTrue("NumericKeypadOverlay must consume drag events via pointerInput", keypadSrc.contains("pointerInput("))
    }

    // =========================================================================
    // 18. FEAT-001: True 1-second (1000ms) destructive hold guard & 6-second
    //     (6000ms) inline Undo controller for Oil Moto-Hours, Trip Reset & SavedPlace
    // =========================================================================

    @Test
    fun feat001_destructive1SecondHoldGuardAnd6SecondInlineUndoForOilTripAndSavedPlace() {
        // 1) Pure-JVM 1000ms DestructiveHoldStateMachine rejects 400ms Android default & triggers at >=1000ms
        val holdCls = runCatching { findThemeClass("DestructiveHoldStateMachine") }.getOrNull()
        assertNotNull("DestructiveHoldStateMachine must exist in tools.hulauncher.ui.theme", holdCls)
        val holdCtor = holdCls!!.getDeclaredConstructor(Long::class.javaPrimitiveType, Float::class.javaPrimitiveType)
        val hold = holdCtor.newInstance(1_000L, 24f)
        val onDown = findMethodOrFail(holdCls, "onPointerDown", 3)
        val onMove = findMethodOrFail(holdCls, "onPointerMove", 3)
        val onTick = findMethodOrFail(holdCls, "onTimerTick", 1)
        val onUp = findMethodOrFail(holdCls, "onPointerUp", 1)
        val onCancel = findMethodOrFail(holdCls, "onPointerCancel", 0)

        // 400ms hold MUST be treated as ShortTap (NOT confirmed!)
        onDown.invoke(hold, 1_000L, 10f, 10f)
        val shortOutcome = onUp.invoke(hold, 1_400L)!!
        assertEquals("400ms press must NOT confirm destructive action", "ShortTap", shortOutcome.javaClass.simpleName)

        // 999ms still Holding; 1000ms fires Triggered ONCE; second tick is AlreadyTriggered
        onDown.invoke(hold, 2_000L, 10f, 10f)
        assertEquals("Holding", onTick.invoke(hold, 2_999L)!!.javaClass.simpleName)
        assertEquals("Triggered", onTick.invoke(hold, 3_000L)!!.javaClass.simpleName)
        assertEquals("AlreadyTriggered", onTick.invoke(hold, 3_500L)!!.javaClass.simpleName)
        assertEquals("AlreadyTriggered", onUp.invoke(hold, 3_600L)!!.javaClass.simpleName)

        // Dragging outside touchSlop cancels hold
        onDown.invoke(hold, 5_000L, 10f, 10f)
        assertEquals("Cancelled", onMove.invoke(hold, 5_500L, 60f, 10f)!!.javaClass.simpleName)
        assertEquals("Idle", onTick.invoke(hold, 7_000L)!!.javaClass.simpleName)

        // Pointer cancel aborts hold
        onDown.invoke(hold, 8_000L, 10f, 10f)
        onCancel.invoke(hold)
        assertEquals("Idle", onTick.invoke(hold, 10_000L)!!.javaClass.simpleName)

        // 2) Pure-JVM 6-second single-slot DestructiveUndoController
        val undoCls = runCatching { findThemeClass("DestructiveUndoController") }.getOrNull()
        val kindCls = runCatching { findThemeClass("DestructiveUndoKind") }.getOrNull()
        assertNotNull("DestructiveUndoController must exist in tools.hulauncher.ui.theme", undoCls)
        assertNotNull("DestructiveUndoKind must exist in tools.hulauncher.ui.theme", kindCls)
        val navCls = findThemeClass("DestructiveInteractionKt")

        val undoCtor = undoCls!!.getDeclaredConstructor(Long::class.javaPrimitiveType)
        val recordFn = findMethodOrFail(undoCls, "record", 4)
        val activeFn = findMethodOrFail(undoCls, "activeEntry", 1)
        val consumeFn = findMethodOrFail(undoCls, "consumeUndo", 1)
        val kindOil = kindCls!!.enumConstants!!.first { (it as Enum<*>).name == "OIL_MAINTENANCE" }
        val kindTrip = kindCls.enumConstants!!.first { (it as Enum<*>).name == "TRIP_RESET" }
        val kindPlace = kindCls.enumConstants!!.first { (it as Enum<*>).name == "SAVED_PLACE_DELETE" }

        // (a) Oil Moto-Hours undo restores prior MaintenanceConfig including serviceStartEngineSec
        val oilUndoCtrl = undoCtor.newInstance(6_000L)
        val priorMaint = MaintenanceConfig(
            odometerBaseKm = 150_000.0,
            serviceStartOdoKm = 148_000.0,
            serviceStartEngineSec = 360_000L // 100 moto-hours
        )
        val afterOilReset = MaintenanceTracker.markOilChanged(priorMaint, gpsAccumulatedKm = 6_000.0, totalEngineSeconds = 900_000L)
        assertEquals(900_000L, afterOilReset.serviceStartEngineSec)

        val maintSnapCls = findThemeClass("MaintenanceUndoSnapshot")
        val maintSnap = maintSnapCls.getDeclaredConstructor(MaintenanceConfig::class.java, MaintenanceItemKind::class.java)
            .newInstance(priorMaint, MaintenanceItemKind.OIL)
        recordFn.invoke(oilUndoCtrl, kindOil, maintSnap, "Сброс ТО масла", 10_000L)

        var restoredMaint: MaintenanceConfig? = null
        val restoreMaintFn = findMethodOrFail(navCls, "restoreMaintenanceFromUndo", 3)
        val restoredRes = restoreMaintFn.invoke(null, oilUndoCtrl, 15_999L, { cfg: MaintenanceConfig -> restoredMaint = cfg })
        assertEquals(priorMaint, restoredRes)
        assertEquals("Oil moto-hours serviceStartEngineSec must be restored exactly", 360_000L, restoredMaint!!.serviceStartEngineSec)
        assertNull("Single-shot undo must return null on second consume", consumeFn.invoke(oilUndoCtrl, 15_999L))

        // (b) Trip Reset undo expires cleanly at exact 6000ms and restores TelemetryHub when tapped within window
        val tripUndoCtrl = undoCtor.newInstance(6_000L)
        val persistedTripA = PersistedTripState(distanceKm = 42.5, elapsedMs = 2_400_000L, movingMs = 2_000_000L, maxSpeedKmh = 108.0, lastUpdateEpochMs = 1_700_000_000_000L)
        val persistedTripB = PersistedTripState(distanceKm = 120.0, elapsedMs = 5_000_000L, movingMs = 4_500_000L, maxSpeedKmh = 115.0, lastUpdateEpochMs = 1_700_000_000_000L)
        val hub = TelemetryHub(
            initialTripAState = persistedTripA,
            initialTripBState = persistedTripB,
            initialActiveTripLeg = TripLegId.TRIP_A,
            nowEpochMsProvider = { 1_700_000_010_000L }
        )
        val tripSnapCls = findThemeClass("TripResetUndoSnapshot")
        val tripUndoSnap = tripSnapCls.getDeclaredConstructor(
            TripLegId::class.java,
            PersistedTripState::class.java,
            PersistedTripState::class.java,
            TripLegId::class.java,
            TripSnapshot::class.java
        ).newInstance(TripLegId.TRIP_A, persistedTripA, persistedTripB, TripLegId.TRIP_A, hub.state.value.trip)

        // Expiry check at exact +6000ms
        recordFn.invoke(tripUndoCtrl, kindTrip, tripUndoSnap, "Сброс поездки", 20_000L)
        assertNotNull(activeFn.invoke(tripUndoCtrl, 25_999L))
        assertNull("Undo entry must expire at exact 6000ms", activeFn.invoke(tripUndoCtrl, 26_000L))
        assertNull("Expired undo must NOT restore", consumeFn.invoke(tripUndoCtrl, 26_000L))

        // Live Trip reset -> undo restoration within 6000ms
        hub.resetTrip(5_000L, TripLegId.TRIP_A)
        assertEquals(0.0, hub.state.value.trip.distanceKm, 1e-9)
        recordFn.invoke(tripUndoCtrl, kindTrip, tripUndoSnap, "Сброс поездки", 30_000L)
        val restoreTripFn = findMethodOrFail(navCls, "restoreTripFromUndo", 3)
        val poppedTrip = restoreTripFn.invoke(null, tripUndoCtrl, 33_000L, { snap: Any ->
            val pA = getProp(snap, "getPreviousTripA") as PersistedTripState
            val pB = getProp(snap, "getPreviousTripB") as PersistedTripState
            val leg = getProp(snap, "getPreviousActiveLeg") as TripLegId
            hub.syncLifetimeCounters(restoreTripA = pA, restoreTripB = pB, restoreActiveTripLeg = leg)
        })
        assertNotNull(poppedTrip)
        assertEquals("Restored Trip A distance must match pre-reset snapshot", 42.5, hub.state.value.trip.distanceKm, 0.01)

        // (c) SavedPlace deletion undo restores GPS coordinates via SavedPlacesCatalog.upsert & enforces single-slot overwrite
        val placeUndoCtrl = undoCtor.newInstance(6_000L)
        val placeSnapCls = findThemeClass("SavedPlaceUndoSnapshot")
        val deleted1 = SavedPlace(id = "old-1", label = "Дача", lat = 55.10, lon = 86.20, icon = SavedPlaceIcon.DACHA)
        val deleted2 = SavedPlace(id = "home-1", label = "Дом", lat = 55.355, lon = 86.087, icon = SavedPlaceIcon.HOME)
        recordFn.invoke(placeUndoCtrl, kindPlace, placeSnapCls.getDeclaredConstructor(SavedPlace::class.java).newInstance(deleted1), "Удалено: Дача", 40_000L)
        recordFn.invoke(placeUndoCtrl, kindPlace, placeSnapCls.getDeclaredConstructor(SavedPlace::class.java).newInstance(deleted2), "Удалено: Дом", 41_000L)
        val restorePlaceFn = findMethodOrFail(navCls, "restoreSavedPlaceFromUndo", 3)
        @Suppress("UNCHECKED_CAST")
        val restoredList = restorePlaceFn.invoke(null, placeUndoCtrl, 45_000L, emptyList<SavedPlace>()) as List<SavedPlace>?
        assertNotNull(restoredList)
        assertEquals("Single-slot undo must restore latest deleted place only", 1, restoredList!!.size)
        assertEquals("home-1", restoredList[0].id)
        assertEquals(55.355, restoredList[0].lat, 1e-6)
        assertEquals(86.087, restoredList[0].lon, 1e-6)

        // 3) Zero-FBO 1-second hold modifier & inline 'Отменить' chip wired into CommonChrome & TripComputerWidget
        val chromeSrc = readComponentSource("CommonChrome.kt")
        assertTrue("CommonChrome must implement destructiveHoldClickable", chromeSrc.contains("destructiveHoldClickable"))
        val tripSrc = readComponentSource("TripComputerWidget.kt")
        assertTrue("TripComputerWidget must enforce 1-second destructive hold", tripSrc.contains("DESTRUCTIVE_HOLD_DURATION_MS"))
        assertTrue("TripComputerWidget must wire inline DestructiveUndoChip", tripSrc.contains("DestructiveUndoChip"))
    }
}
