package tools.hulauncher

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.InstalledApp
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.OsagoStatus
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.ServiceAlertLevel
import tools.hulauncher.domain.ServiceSchedule
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.domain.WidgetSize
import tools.hulauncher.domain.WidgetSlotConfig
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.MediaCardTier
import tools.hulauncher.ui.components.NumericKeypadSpec
import tools.hulauncher.ui.components.QuickActionsTier
import tools.hulauncher.ui.components.RadioCardTier
import tools.hulauncher.ui.components.resolveInitialDateDigits
import tools.hulauncher.ui.screens.HeaderObdSlice
import tools.hulauncher.ui.screens.resolveSharedHeaderObdFallback
import tools.hulauncher.ui.screens.toHeaderObdSlice
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.math.abs

/**
 * Phase 4.2B mechanical Red->Green TDD regression & contract suite covering all 11 SPEC IDs
 * in lane `lane42f_ui_screens`:
 * BUG-022, BUG-023, UX-007, BUG-024, BUG-025, BUG-026, BUG-027, BUG-028, BUG-029, BUG-031, UX-010.
 */
class Phase42UiScreensTest {

    private fun resolveScreensDir(): File {
        val candidates = listOf(
            File("src/main/java/tools/hulauncher/ui/screens"),
            File("app/src/main/java/tools/hulauncher/ui/screens")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate ui/screens dir from cwd=${File("").absolutePath}")
    }

    private fun readScreenSource(fileName: String): String =
        File(resolveScreensDir(), fileName).readText()

    private fun findKtClass(vararg fqNames: String): Class<*>? {
        for (name in fqNames) {
            try {
                return Class.forName(name)
            } catch (_: ClassNotFoundException) {
                // try next candidate
            }
        }
        return null
    }

    private fun findKotlinMethod(
        clazz: Class<*>,
        baseName: String,
        paramCount: Int? = null
    ): Method? = clazz.declaredMethods.firstOrNull { m ->
        val nameMatches = m.name == baseName ||
            (m.name.startsWith("$baseName\$") && !m.name.endsWith("\$default"))
        nameMatches && (paramCount == null || m.parameterCount == paramCount)
    }?.apply { isAccessible = true }

    private fun getProp(target: Any, getterName: String): Any? {
        val m = target.javaClass.declaredMethods.firstOrNull {
            it.name == getterName || (it.name.startsWith("$getterName\$") && it.parameterCount == 0)
        } ?: target.javaClass.methods.firstOrNull { it.name == getterName && it.parameterCount == 0 }
            ?: error("Getter $getterName not found on ${target.javaClass.name}")
        m.isAccessible = true
        return m.invoke(target)
    }

    private fun invokeUnwrapping(method: Method, receiver: Any?, vararg args: Any?): Any? =
        try {
            method.invoke(receiver, *args)
        } catch (ite: InvocationTargetException) {
            throw ite.targetException ?: ite
        }

    // =========================================================================
    // BUG-022: HeaderNavOrFallback suppresses permanent OBD/MIL chip during nav
    // =========================================================================

    @Test
    fun bug022_headerNavOrFallbackPreservesPermanentObdMilChipWithoutHeaderOverflow() {
        val dashClass = Class.forName("tools.hulauncher.ui.screens.DashboardModelsKt")
        val resolveFn = findKotlinMethod(dashClass, "resolveHeaderNavLayout", paramCount = 5)
        assertNotNull(
            "DashboardModels.kt must expose resolveHeaderNavLayout(showNavWhenPresent, hasActiveNav, obd, showObdWhenIdle, baseNavMaxWidthDp)",
            resolveFn
        )

        val alertingObd = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 108,
            milOn = true,
            dtcCount = 2
        ).toHeaderObdSlice()
        val liveNormalObd = ObdLiveState(
            enabled = true,
            status = ObdConnectionStatus.CONNECTED,
            coolantTempC = 88,
            batteryVolts = 14.1
        ).toHeaderObdSlice()
        val idleObd = ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED).toHeaderObdSlice()

        // 1) AmbientHorizon (showObdWhenIdle = true): MAP_3D hidden + active nav keeps OBD/MIL pinned
        for (slice in listOf(alertingObd, liveNormalObd, idleObd)) {
            val dec = invokeUnwrapping(resolveFn!!, null, true, true, slice, true, 380f)!!
            assertTrue("NavHudBanner must render when MAP_3D hidden & nav active", getProp(dec, "getShowNavBanner") as Boolean)
            assertFalse("Fallback chips row must yield to NavHudBanner", getProp(dec, "getShowFallbackChips") as Boolean)
            assertTrue("AmbientHorizon permanent OBD/MIL chip must stay pinned alongside NavHudBanner", getProp(dec, "getShowPinnedObdChip") as Boolean)
            val navMaxW = getProp(dec, "getNavBannerMaxWidthDp") as Float
            assertTrue("NavHudBanner maxWidth ($navMaxW) must stay >= 260dp to avoid clipping maneuver text", navMaxW >= 260f)
            // 1280x720@213dpi header budget: 933.5dp net >= 280dp clock + 10dp gap + 230dp max OBD/MIL + 6dp gap + navMaxW
            assertTrue("Header row must fit 1280x720 without overflow (navMaxW=$navMaxW)", 280f + 10f + 230f + 6f + navMaxW <= 933.5f)
        }

        // 2) NightDrive (showObdWhenIdle = false): alerting/MIL/live OBD stays pinned; idle OBD takes 0dp
        val nightAlert = invokeUnwrapping(resolveFn!!, null, true, true, alertingObd, false, 380f)!!
        assertTrue(getProp(nightAlert, "getShowNavBanner") as Boolean)
        assertTrue("NightDrive alerting/MIL OBD chip must stay pinned alongside NavHudBanner", getProp(nightAlert, "getShowPinnedObdChip") as Boolean)
        val nightLive = invokeUnwrapping(resolveFn, null, true, true, liveNormalObd, false, 380f)!!
        assertTrue("NightDrive live OBD chip must stay pinned alongside NavHudBanner", getProp(nightLive, "getShowPinnedObdChip") as Boolean)
        val nightIdle = invokeUnwrapping(resolveFn, null, true, true, idleObd, false, 380f)!!
        assertFalse("NightDrive idle OBD chip should remain hidden when showObdWhenIdle=false", getProp(nightIdle, "getShowPinnedObdChip") as Boolean)
        assertEquals(380f, getProp(nightIdle, "getNavBannerMaxWidthDp") as Float, 0.01f)

        // 3) MAP_3D visible or no active nav -> fallback row shown, no duplicate pinned chip
        val mapVisibleDec = invokeUnwrapping(resolveFn, null, false, true, alertingObd, true, 380f)!!
        assertFalse(getProp(mapVisibleDec, "getShowNavBanner") as Boolean)
        assertTrue(getProp(mapVisibleDec, "getShowFallbackChips") as Boolean)
        assertFalse(getProp(mapVisibleDec, "getShowPinnedObdChip") as Boolean)

        val noNavDec = invokeUnwrapping(resolveFn, null, true, false, alertingObd, true, 380f)!!
        assertFalse(getProp(noNavDec, "getShowNavBanner") as Boolean)
        assertTrue(getProp(noNavDec, "getShowFallbackChips") as Boolean)
        assertFalse(getProp(noNavDec, "getShowPinnedObdChip") as Boolean)

        // 4) Composable wiring in DashboardModels, AmbientHorizonScreen, NightDriveScreen
        val dashSrc = readScreenSource("DashboardModels.kt")
        val ambientSrc = readScreenSource("AmbientHorizonScreen.kt")
        val nightSrc = readScreenSource("NightDriveScreen.kt")
        assertTrue("HeaderNavOrFallback must accept pinnedStatus parameter", dashSrc.contains("pinnedStatus"))
        assertTrue("AmbientHorizonScreen must pin ObdHeaderChipLeaf via pinnedStatus", ambientSrc.contains("pinnedStatus ="))
        assertTrue("NightDriveScreen must pin NightDriveObdBadgeLeaf via pinnedStatus", nightSrc.contains("pinnedStatus ="))
    }

    // =========================================================================
    // BUG-023: Alerting HeaderObdSlice renders contradictory "OBD OK" / "OK"
    // =========================================================================

    @Test
    fun bug023_alertingHeaderObdSliceWithOutOfRangeVoltsNeverRendersOk() {
        val extremeAlertStates = listOf(
            ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = 1500.0),
            ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = -1500.0),
            ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = Double.MAX_VALUE),
            ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = -Double.MAX_VALUE)
        )
        for (obd in extremeAlertStates) {
            val slice = obd.toHeaderObdSlice()
            assertTrue("Expected alerting slice for batteryVolts=${obd.batteryVolts}", slice.hasLiveReadings && slice.isAlerting)
            assertNull("Expected safeScaledTenths null for ${obd.batteryVolts}", slice.batteryTenths)
            val fallback = resolveSharedHeaderObdFallback(slice)
            assertNotNull("Alerting slice without rendered value must emit explicit alert fallback", fallback)
            assertNotEquals("Must NEVER render 'OBD OK' while alerting", "OBD OK", fallback)
            assertFalse("Alerting fallback must not contain 'OK': '$fallback'", fallback!!.contains("OK", ignoreCase = true))
        }

        // Preserve "OBD OK" for genuinely non-alerting live sessions
        val normalLive = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, intakeTempC = 22)
        assertEquals("OBD OK", resolveSharedHeaderObdFallback(normalLive.toHeaderObdSlice()))
        val milClear = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, milOn = false)
        assertEquals("OBD OK", resolveSharedHeaderObdFallback(milClear.toHeaderObdSlice()))
        val offline = ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED)
        assertNull(resolveSharedHeaderObdFallback(offline.toHeaderObdSlice()))

        // TeyesObdRailTileLeaf must also never render "OK" while alerting
        val teyesClass = Class.forName("tools.hulauncher.ui.screens.TeyesCockpitScreenKt")
        val railFn = findKotlinMethod(teyesClass, "resolveTeyesObdRailDisplayTexts", paramCount = 1)
        assertNotNull("TeyesCockpitScreen.kt must expose resolveTeyesObdRailDisplayTexts(HeaderObdSlice)", railFn)

        for (obd in extremeAlertStates) {
            val pair = invokeUnwrapping(railFn!!, null, obd.toHeaderObdSlice()) as Pair<*, *>
            val top = pair.first as String
            val bottom = pair.second as String
            assertNotEquals("Teyes rail must NEVER render 'OK' while alerting (top=$top, bot=$bottom)", "OK", bottom)
            assertFalse("Teyes rail must NEVER render 'OBD OK' while alerting", "$top $bottom".contains("OK", ignoreCase = true))
        }

        // Alerting extreme volts + RPM present: must still indicate alert, never "OK"
        val alertWithRpm = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = 1500.0, rpm = 900).toHeaderObdSlice()
        val rpmPair = invokeUnwrapping(railFn!!, null, alertWithRpm) as Pair<*, *>
        assertEquals("900 об", rpmPair.first as String)
        assertEquals("АВАРИЯ", rpmPair.second as String)

        // Genuine non-alerting partial session keeps "OBD" / "OK"
        val okPair = invokeUnwrapping(railFn, null, normalLive.toHeaderObdSlice()) as Pair<*, *>
        assertEquals("OBD", okPair.first as String)
        assertEquals("OK", okPair.second as String)
        assertTrue("TeyesCockpitScreen.kt must call resolveTeyesObdRailDisplayTexts", readScreenSource("TeyesCockpitScreen.kt").contains("resolveTeyesObdRailDisplayTexts"))
    }

    // =========================================================================
    // UX-007: NightDriveScreen weight/height floors across 0..10 & S/M/L combos
    // =========================================================================

    @Test
    fun ux007_nightDriveLayoutEnforcesMinFloorsAcrossAll0Through10AndSmlCombinations() {
        val nightClass = Class.forName("tools.hulauncher.ui.screens.NightDriveScreenKt")
        val resolveLayoutFn = findKotlinMethod(nightClass, "resolveNightDriveLayout", paramCount = 1)
        assertNotNull("NightDriveScreen.kt must expose resolveNightDriveLayout(visibleSlots)", resolveLayoutFn)

        val cockpitWidthDp = 961.5f
        val cockpitNetHeightDp = 414.75f
        val deckHeightDp = cockpitNetHeightDp - 12f - 46f - 54f - 12f // 290.75dp
        val deckWidthDp = cockpitWidthDp - 24f - 10f // 927.5dp
        val defaultAll = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE)

        // 1) Sweep all 0..10 widget counts and check heights, widths, weight sums, and EditBar clearance
        for (count in 0..10) {
            val subset = defaultAll.take(count).map { it.copy(visible = true) }
            val layout = invokeUnwrapping(resolveLayoutFn!!, null, subset)!!
            val leftColW = getProp(layout, "getLeftColumnWeight") as Float
            val rightColW = getProp(layout, "getRightColumnWeight") as Float
            if (count == 0) {
                assertTrue(leftColW + rightColW <= 1.0001f)
                continue
            }
            assertEquals("Column weights must sum to 1.0 for count=$count", 1f, leftColW + rightColW, 1e-4f)
            if (count == 1) continue

            val leftTopW = getProp(layout, "getLeftTopWeight") as Float
            val leftBotW = getProp(layout, "getLeftBottomWeight") as Float
            @Suppress("UNCHECKED_CAST")
            val leftBotSlots = getProp(layout, "getLeftBottomSlots") as List<WidgetSlotConfig>
            @Suppress("UNCHECKED_CAST")
            val leftBotItemWs = getProp(layout, "getLeftBottomItemWeights") as List<Float>
            @Suppress("UNCHECKED_CAST")
            val rightRowWs = getProp(layout, "getRightRowWeights") as List<Float>
            @Suppress("UNCHECKED_CAST")
            val rightHead = getProp(layout, "getRightHeadSlots") as List<WidgetSlotConfig>
            @Suppress("UNCHECKED_CAST")
            val rightTailRows = getProp(layout, "getRightTailRows") as List<List<WidgetSlotConfig>>
            @Suppress("UNCHECKED_CAST")
            val rightTailItemWs = getProp(layout, "getRightTailRowItemWeights") as List<List<Float>>

            assertEquals("Left vertical weights sum == 1 for count=$count", 1f, leftTopW + leftBotW, 1e-4f)
            if (leftBotSlots.isNotEmpty()) {
                val leftNetH = deckHeightDp - 8f
                val leftBotH = leftNetH * leftBotW
                assertTrue("Left bottom row ($leftBotH dp) must be >= 95dp for count=$count", leftBotH >= 95f)
                assertEquals("Left bottom horizontal weights sum == 1", 1f, leftBotItemWs.sum(), 1e-4f)
                val leftPxW = deckWidthDp * leftColW - 8f * (leftBotSlots.size - 1)
                for (w in leftBotItemWs) {
                    assertTrue("Left bottom card width (${leftPxW * w}) must be >= 132dp for count=$count", leftPxW * w >= 132f)
                }
            }

            assertEquals("Right row weights sum == 1 for count=$count", 1f, rightRowWs.sum(), 1e-4f)
            val totalRightRows = rightHead.size + rightTailRows.size
            assertEquals(totalRightRows, rightRowWs.size)
            val rightNetH = deckHeightDp - 6f * (totalRightRows - 1)
            for (i in rightHead.indices) {
                val rowH = rightNetH * rightRowWs[i]
                val floor = if (rightHead[i].type == WidgetType.QUICK_ACTIONS) 54f else 65f
                assertTrue("Right head[${rightHead[i].type}] height $rowH < $floor for count=$count", rowH >= floor)
            }
            for (r in rightTailRows.indices) {
                val rowH = rightNetH * rightRowWs[rightHead.size + r]
                assertTrue("Right tailRow[$r] height $rowH < 65dp for count=$count", rowH >= 65f)
                assertEquals("Tail row $r item weights sum == 1", 1f, rightTailItemWs[r].sum(), 1e-4f)
            }
        }

        // 2) Exhaustive S/M/L worst-case stress: L+L+QA, L+L+S, 4-row 10-widget L+S+L+L+...
        val sizes = WidgetSize.entries
        for (s0 in sizes) {
            for (s1 in sizes) {
                for (s2 in sizes) {
                    // 6-widget layout with RADIO(s0), QUICK_ACTIONS(s1), MEDIA(s2) on right & L hero + S/L bottom on left
                    val six = listOf(
                        WidgetSlotConfig(WidgetType.MAP_3D, true, s0),
                        WidgetSlotConfig(WidgetType.RADIO, true, s0),
                        WidgetSlotConfig(WidgetType.QUICK_ACTIONS, true, s1),
                        WidgetSlotConfig(WidgetType.MEDIA, true, s2),
                        WidgetSlotConfig(WidgetType.TRIP_COMPUTER, true, WidgetSize.S),
                        WidgetSlotConfig(WidgetType.WEATHER, true, WidgetSize.L)
                    )
                    val layout = invokeUnwrapping(resolveLayoutFn!!, null, six)!!
                    @Suppress("UNCHECKED_CAST")
                    val rws = getProp(layout, "getRightRowWeights") as List<Float>
                    val netH = deckHeightDp - 12f
                    val qaH = netH * rws[1]
                    assertTrue("QA height $qaH < 54dp for ($s0,$s1,$s2) — tiles would drop below 44dp!", qaH >= 54f)
                    assertTrue("RADIO height ${netH * rws[0]} < 68dp for ($s0,$s1,$s2)", netH * rws[0] >= 68f)
                    assertTrue("MEDIA height ${netH * rws[2]} < 68dp for ($s0,$s1,$s2)", netH * rws[2] >= 68f)

                    // 6-widget layout with non-QA S card (SPEEDOMETER) flanked by L+L
                    val sixNoQa = listOf(
                        WidgetSlotConfig(WidgetType.MAP_3D, true, s0),
                        WidgetSlotConfig(WidgetType.RADIO, true, s0),
                        WidgetSlotConfig(WidgetType.SPEEDOMETER, true, s1),
                        WidgetSlotConfig(WidgetType.MEDIA, true, s2),
                        WidgetSlotConfig(WidgetType.TRIP_COMPUTER, true, WidgetSize.S),
                        WidgetSlotConfig(WidgetType.WEATHER, true, WidgetSize.L)
                    )
                    val layoutNoQa = invokeUnwrapping(resolveLayoutFn, null, sixNoQa)!!
                    @Suppress("UNCHECKED_CAST")
                    val rwsNoQa = getProp(layoutNoQa, "getRightRowWeights") as List<Float>
                    for (idx in 0..2) {
                        assertTrue("Card $idx height ${netH * rwsNoQa[idx]} < 68dp for ($s0,$s1,$s2)", netH * rwsNoQa[idx] >= 68f)
                    }
                }
            }
        }

        // 3) 10-widget stress with QUICK_ACTIONS in right head + L siblings
        val tenStress = defaultAll.map {
            it.copy(visible = true, size = if (it.type == WidgetType.QUICK_ACTIONS || it.type == WidgetType.TRIP_COMPUTER) WidgetSize.S else WidgetSize.L)
        }
        val tenLayout = invokeUnwrapping(resolveLayoutFn!!, null, tenStress)!!
        @Suppress("UNCHECKED_CAST")
        val tenRightWs = getProp(tenLayout, "getRightRowWeights") as List<Float>
        val tenRightNetH = deckHeightDp - 18f // 4 rows -> 3 gaps * 6dp
        assertTrue("10-widget QA height ${tenRightNetH * tenRightWs[1]} must be >= 54dp (tiles >= 44dp)", tenRightNetH * tenRightWs[1] >= 54f)
        for (i in listOf(0, 2, 3)) {
            assertTrue("10-widget regular row $i height ${tenRightNetH * tenRightWs[i]} must be >= 65dp", tenRightNetH * tenRightWs[i] >= 65f)
        }

        // 4) Responsive proportional scaling still works: hero(L) > hero(M) > hero(S)
        fun heroWeightFor(sz: WidgetSize): Float {
            val slots = defaultAll.take(6).mapIndexed { idx, s -> s.copy(visible = true, size = if (idx == 0) sz else s.size) }
            return getProp(invokeUnwrapping(resolveLayoutFn, null, slots)!!, "getLeftTopWeight") as Float
        }
        assertTrue("Hero L weight must exceed Hero M weight", heroWeightFor(WidgetSize.L) > heroWeightFor(WidgetSize.M))
        assertTrue("Hero M weight must exceed Hero S weight", heroWeightFor(WidgetSize.M) > heroWeightFor(WidgetSize.S))
        assertTrue("NightDriveScreen.kt must delegate to resolveNightDriveLayout", readScreenSource("NightDriveScreen.kt").contains("resolveNightDriveLayout"))
    }

    // =========================================================================
    // UX-010: NightDrive >=44dp QuickActions strip keeping Radio/Media uncrushed
    // =========================================================================

    @Test
    fun ux010_nightDriveDefaultQuickActionsStripAchieves44dpTouchHeightWithoutCrushingRadioOrMedia() {
        val nightSrc = readScreenSource("NightDriveScreen.kt")
        assertFalse("NightDriveScreen.kt must no longer hardcode crushed 0.42f QUICK_ACTIONS weight", nightSrc.contains("0.42f"))

        val nightClass = Class.forName("tools.hulauncher.ui.screens.NightDriveScreenKt")
        val resolveLayoutFn = findKotlinMethod(nightClass, "resolveNightDriveLayout", paramCount = 1)
        assertNotNull("NightDriveScreen.kt must expose resolveNightDriveLayout", resolveLayoutFn)

        val defaultNightSlots = WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE).filter { it.visible }
        assertTrue("QUICK_ACTIONS must remain visible by default on NIGHT_DRIVE", defaultNightSlots.any { it.type == WidgetType.QUICK_ACTIONS })

        val layout = invokeUnwrapping(resolveLayoutFn!!, null, defaultNightSlots)!!
        @Suppress("UNCHECKED_CAST")
        val rightRowWs = getProp(layout, "getRightRowWeights") as List<Float>
        val rightColNetH = 414.75f - 12f - 46f - 54f - 12f - 12f // 278.75dp
        val rightColW = (961.5f - 24f - 10f) * 0.50f // 463.75dp
        val radioH = rightColNetH * rightRowWs[0]
        val quickH = rightColNetH * rightRowWs[1]
        val mediaH = rightColNetH * rightRowWs[2]

        // QuickActions tiles must achieve >= 44dp touch height even with 5dp*2 vertical pad (and >= 46dp with 4dp*2 pad)
        assertTrue("Default NightDrive QUICK_ACTIONS card height ($quickH dp) must be >= 54dp for >=44dp tiles", quickH >= 54f)
        assertTrue("QuickActions inner tile height with 5dp pad (${quickH - 10f}dp) must be >= 44dp", quickH - 10f >= 44f)
        val qaTier = QuickActionsTier.fromDp(rightColW, quickH)
        assertFalse("QUICK_ACTIONS on NightDrive must stay single horizontal strip (not narrowGrid)", qaTier.narrowGrid)

        // Radio and Media must remain out of ultraCompact (presets & headers visible)
        assertFalse("RADIO ($radioH dp) must not drop into ultraCompact", RadioCardTier.fromDp(rightColW, radioH).ultraCompact)
        assertFalse("MEDIA ($mediaH dp) must not drop into ultraCompact", MediaCardTier.fromDp(rightColW, mediaH).ultraCompact)
    }

    // =========================================================================
    // BUG-024: PinAppPickerOverlay loadedOnce guard, MAX_PINNED & key dedupe
    // =========================================================================

    @Test
    fun bug024_pinAppPickerGuardsColdBootLoadingUsesMaxPinnedAndDeduplicatesKeys() {
        val pinClass = Class.forName("tools.hulauncher.ui.screens.PinAppPickerOverlayKt")
        val resolveFn = findKotlinMethod(pinClass, "resolvePinPickerListState", paramCount = 3)
        assertNotNull("PinAppPickerOverlay.kt must expose resolvePinPickerListState(apps, pinnedPackages, loadedOnce)", resolveFn)

        val navApp = InstalledApp("ru.yandex.yandexmaps", "Яндекс Карты")
        val musicApp = InstalledApp("ru.yandex.music", "Яндекс Музыка")

        // 1) Cold boot: !loadedOnce && apps.isEmpty() -> loading placeholder, ZERO false-positive orphaned delete rows
        val cold = invokeUnwrapping(
            resolveFn!!,
            null,
            emptyList<InstalledApp>(),
            listOf(navApp.packageName, musicApp.packageName),
            false
        )!!
        assertTrue("Must enter loading state while !loadedOnce && apps.isEmpty()", getProp(cold, "isLoading") as Boolean)
        @Suppress("UNCHECKED_CAST")
        val coldMissing = getProp(cold, "getMissingPinned") as List<String>
        assertTrue("Must NOT flag installed pinned apps as orphaned while loading: $coldMissing", coldMissing.isEmpty())

        // 2) Loaded once: genuinely uninstalled pinned apps MUST still appear for cleanup
        val loaded = invokeUnwrapping(
            resolveFn,
            null,
            listOf(navApp),
            listOf(navApp.packageName, "com.removed.app", "com.removed.app"),
            true
        )!!
        assertFalse("Must exit loading state once loadedOnce == true", getProp(loaded, "isLoading") as Boolean)
        @Suppress("UNCHECKED_CAST")
        val loadedMissing = getProp(loaded, "getMissingPinned") as List<String>
        assertEquals("Duplicate uninstalled keys must be deduplicated", listOf("com.removed.app"), loadedMissing)

        // 3) Duplicate installed apps deduplicated & MAX_PINNED referenced from SettingsBackupCodec
        val dupApps = listOf(navApp, navApp.copy(label = "Duplicate"), musicApp)
        val eightUniquePins = (1..SettingsBackupCodec.MAX_PINNED).map { "com.pkg.app$it" }
        val dupPinsUnderCap = List(10) { "com.pkg.same" }
        val underCap = invokeUnwrapping(resolveFn, null, dupApps, dupPinsUnderCap, true)!!
        @Suppress("UNCHECKED_CAST")
        val uniqueApps = getProp(underCap, "getUniqueApps") as List<InstalledApp>
        assertEquals(2, uniqueApps.size)
        assertEquals(SettingsBackupCodec.MAX_PINNED, getProp(underCap, "getMaxPinned") as Int)
        assertFalse("10 copies of 1 duplicate package must not trip MAX_PINNED cap", getProp(underCap, "isCapFull") as Boolean)

        val atCap = invokeUnwrapping(resolveFn, null, dupApps, eightUniquePins, true)!!
        assertTrue("Exactly SettingsBackupCodec.MAX_PINNED unique pins must fill cap", getProp(atCap, "isCapFull") as Boolean)

        // 4) Composable signature & constant hygiene in PinAppPickerOverlay.kt
        val pinSrc = readScreenSource("PinAppPickerOverlay.kt")
        assertTrue("PinAppPickerOverlay must accept loadedOnce: Boolean = true", pinSrc.contains("loadedOnce: Boolean = true"))
        assertTrue("PinAppPickerOverlay must reference SettingsBackupCodec.MAX_PINNED", pinSrc.contains("SettingsBackupCodec.MAX_PINNED"))
        assertFalse("PinAppPickerOverlay must not hardcode '>= 8'", pinSrc.contains(">= 8"))
        assertFalse("PinAppPickerOverlay must not hardcode '/8)'", pinSrc.contains("/8)"))
    }

    // =========================================================================
    // BUG-025: BackupSettingsCard catches exceptions, rethrows Cancellation, disables while busy
    // =========================================================================

    @Test
    fun bug025_backupSettingsCatchesFailuresRethrowsCancellationAndDisablesWhileBusy() = runTest {
        val cardsClass = findKtClass(
            "tools.hulauncher.ui.screens.CustomizerSystemCardsKt",
            "tools.hulauncher.ui.screens.CustomizerSystemTabKt"
        )
        assertNotNull("Expected CustomizerSystemCardsKt or CustomizerSystemTabKt", cardsClass)
        val execFn = findKotlinMethod(cardsClass!!, "executeBackupActionSafely", paramCount = 3)
        assertNotNull("Must expose suspend executeBackupActionSafely(op, onRunBackup)", execFn)

        suspend fun callExec(op: BackupOp, block: suspend (BackupOp) -> String): Any =
            suspendCoroutineUninterceptedOrReturn { cont: Continuation<Any> ->
                invokeUnwrapping(execFn!!, null, op, block, cont)!!
            }

        // 1) Non-CancellationException failures caught and mapped to sanitized Russian text (no stack/path leak)
        val secOutcome = callExec(BackupOp.EXPORT) { throw SecurityException("/sdcard/private/token") }
        val secText = getProp(secOutcome, "getStatusText") as String
        assertTrue("Expected sanitized Russian error, got '$secText'", secText.contains("Ошибка"))
        assertFalse("Must not leak exception class", secText.contains("SecurityException"))
        assertFalse("Must not leak path", secText.contains("/sdcard"))
        assertFalse(getProp(secOutcome, "getRestored") as Boolean)

        val ioOutcome = callExec(BackupOp.IMPORT) { throw IOException("/data/user/0/secret.json") }
        val ioText = getProp(ioOutcome, "getStatusText") as String
        assertTrue("Expected sanitized Russian error, got '$ioText'", ioText.contains("Ошибка"))
        assertFalse("Must not leak path", ioText.contains("/data/"))
        assertFalse(getProp(ioOutcome, "getRestored") as Boolean)

        // 2) CancellationException MUST be rethrown (never swallowed)
        var cancellationRethrown = false
        try {
            callExec(BackupOp.EXPORT) { throw CancellationException("scope cancelled") }
            fail("CancellationException must be rethrown")
        } catch (_: CancellationException) {
            cancellationRethrown = true
        }
        assertTrue(cancellationRethrown)

        // 3) Success paths preserve message and restored flag
        val okExport = callExec(BackupOp.EXPORT) { "Сохранено на SD ✓ (backup.json)" }
        assertEquals("Сохранено на SD ✓ (backup.json)", getProp(okExport, "getStatusText"))
        assertFalse(getProp(okExport, "getRestored") as Boolean)

        val okImport = callExec(BackupOp.IMPORT) { "Восстановлено с SD ✓" }
        assertEquals("Восстановлено с SD ✓", getProp(okImport, "getStatusText"))
        assertTrue(getProp(okImport, "getRestored") as Boolean)

        val failedImportMsg = callExec(BackupOp.IMPORT) { "Файл backup.json не найден" }
        assertFalse("Failed import status must not set restored=true", getProp(failedImportMsg, "getRestored") as Boolean)

        // 4) Both Export and Restore controls must pass enabled = !busy
        val backupSrc = File(resolveScreensDir(), "CustomizerSystemCards.kt").takeIf { it.isFile }?.readText()
            ?: readScreenSource("CustomizerSystemTab.kt")
        val enabledNotBusyCount = Regex("""enabled\s*=\s*!busy""").findAll(backupSrc).count()
        assertTrue("Both Export and Restore controls must pass enabled = !busy (found $enabledNotBusyCount)", enabledNotBusyCount >= 2)
    }

    // =========================================================================
    // BUG-026: WidgetSlotPickerOverlay atomic RMW inside onUpdateWidgetPrefs lock
    // =========================================================================

    @Test
    fun bug026_widgetSlotPickerAssignsAtomicallyInsideLockPreventingLostUpdates() {
        val pickerClass = Class.forName("tools.hulauncher.ui.screens.WidgetSlotPickerOverlayKt")
        val assignObdFn = findKotlinMethod(pickerClass, "assignObdGaugeSlot", paramCount = 3)
        val assignTripFn = findKotlinMethod(pickerClass, "assignTripCellSlot", paramCount = 3)
        val assignStripFn = findKotlinMethod(pickerClass, "assignTripObdStripSlot", paramCount = 3)
        val assignQaFn = findKotlinMethod(pickerClass, "assignQuickActionSlot", paramCount = 3)
        assertNotNull("WidgetSlotPickerOverlay.kt must expose assignObdGaugeSlot", assignObdFn)
        assertNotNull("WidgetSlotPickerOverlay.kt must expose assignTripCellSlot", assignTripFn)
        assertNotNull("WidgetSlotPickerOverlay.kt must expose assignTripObdStripSlot", assignStripFn)
        assertNotNull("WidgetSlotPickerOverlay.kt must expose assignQuickActionSlot", assignQaFn)

        val buildOptsFn = findKotlinMethod(pickerClass, "buildSlotOptions", paramCount = 8)
        assertNotNull("WidgetSlotPickerOverlay.kt must expose buildSlotOptions", buildOptsFn)

        // Simulate a PrefsStore writeLock with two rapid taps using the SAME stale composition snapshot
        val store = AtomicReference(WidgetPrefs())
        val staleObd = store.get().obdGaugeSlots

        @Suppress("UNCHECKED_CAST")
        val slot0Opts = invokeUnwrapping(
            buildOptsFn!!,
            null,
            ObdMetricKind.entries,
            staleObd,
            0,
            { k: ObdMetricKind -> k.titleRu },
            { k: ObdMetricKind -> k.shortRu },
            null,
            null,
            { item: ObdMetricKind ->
                store.updateAndGet { cur -> invokeUnwrapping(assignObdFn!!, null, cur, 0, item) as WidgetPrefs }
                Unit
            }
        ) as List<Any>

        @Suppress("UNCHECKED_CAST")
        val slot1Opts = invokeUnwrapping(
            buildOptsFn,
            null,
            ObdMetricKind.entries,
            staleObd,
            1,
            { k: ObdMetricKind -> k.titleRu },
            { k: ObdMetricKind -> k.shortRu },
            null,
            null,
            { item: ObdMetricKind ->
                store.updateAndGet { cur -> invokeUnwrapping(assignObdFn!!, null, cur, 1, item) as WidgetPrefs }
                Unit
            }
        ) as List<Any>

        // Verify badge indicators & selection flags
        val firstOpt = slot0Opts[ObdMetricKind.entries.indexOf(staleObd[0])]
        assertEquals("#1", getProp(firstOpt, "getBadge"))
        assertTrue(getProp(firstOpt, "isSelectedForActiveSlot") as Boolean)
        assertFalse(getProp(firstOpt, "isAssignedElsewhere") as Boolean)
        val secondSlotInSlot0 = slot0Opts[ObdMetricKind.entries.indexOf(staleObd[1])]
        assertEquals("#2", getProp(secondSlotInSlot0, "getBadge"))
        assertFalse(getProp(secondSlotInSlot0, "isSelectedForActiveSlot") as Boolean)
        assertTrue(getProp(secondSlotInSlot0, "isAssignedElsewhere") as Boolean)

        // Rapid taps without recomposing buildSlotOptions: slot 0 -> ENGINE_LOAD, slot 1 -> THROTTLE_POS
        val loadIdx = ObdMetricKind.entries.indexOf(ObdMetricKind.ENGINE_LOAD)
        val throttleIdx = ObdMetricKind.entries.indexOf(ObdMetricKind.THROTTLE_POS)
        @Suppress("UNCHECKED_CAST")
        (getProp(slot0Opts[loadIdx], "getOnSelect") as () -> Unit).invoke()
        @Suppress("UNCHECKED_CAST")
        (getProp(slot1Opts[throttleIdx], "getOnSelect") as () -> Unit).invoke()

        // BOTH updates must survive (no lost-update RMW race!)
        assertEquals(ObdMetricKind.ENGINE_LOAD, store.get().obdGaugeSlots[0])
        assertEquals(ObdMetricKind.THROTTLE_POS, store.get().obdGaugeSlots[1])

        // Smart-swap preserved when assigning item already in slot 1 into slot 0
        val swapped = invokeUnwrapping(assignObdFn!!, null, store.get(), 0, ObdMetricKind.THROTTLE_POS) as WidgetPrefs
        assertEquals(ObdMetricKind.THROTTLE_POS, swapped.obdGaugeSlots[0])
        assertEquals(ObdMetricKind.ENGINE_LOAD, swapped.obdGaugeSlots[1])

        // Verify TripCell, TripObdStrip, QuickActions atomic updaters preserve concurrent writes too
        val p1 = invokeUnwrapping(assignTripFn!!, null, WidgetPrefs(), 0, TripCellKind.ODOMETER) as WidgetPrefs
        val p2 = invokeUnwrapping(assignTripFn, null, p1, 1, TripCellKind.MOTO_HOURS) as WidgetPrefs
        assertEquals(TripCellKind.ODOMETER, p2.tripCells[0])
        assertEquals(TripCellKind.MOTO_HOURS, p2.tripCells[1])

        val s1 = invokeUnwrapping(assignStripFn!!, null, WidgetPrefs(), 0, ObdMetricKind.INTAKE_TEMP) as WidgetPrefs
        val s2 = invokeUnwrapping(assignStripFn, null, s1, 1, ObdMetricKind.TIMING_ADVANCE) as WidgetPrefs
        assertEquals(ObdMetricKind.INTAKE_TEMP, s2.tripObdStripSlots[0])
        assertEquals(ObdMetricKind.TIMING_ADVANCE, s2.tripObdStripSlots[1])

        val q1 = invokeUnwrapping(assignQaFn!!, null, WidgetPrefs(), 0, QuickActionKind.DSP) as WidgetPrefs
        val q2 = invokeUnwrapping(assignQaFn, null, q1, 1, QuickActionKind.NIGHT_HIGHWAY) as WidgetPrefs
        assertEquals(QuickActionKind.DSP, q2.quickActionSlots[0])
        assertEquals(QuickActionKind.NIGHT_HIGHWAY, q2.quickActionSlots[1])

        // Source contract: buildSlotOptions must NOT call WidgetMetricsEngine.assignSlot(currentSlots, ...)
        val pickerSrc = readScreenSource("WidgetSlotPickerOverlay.kt")
        assertFalse(
            "buildSlotOptions must not compute assignSlot on stale composition-time currentSlots",
            pickerSrc.contains("assignSlot(currentSlots")
        )
    }

    // =========================================================================
    // BUG-027: GnssInfoRowLeaf stale accuracy without fix & 0m HAL sentinel
    // =========================================================================

    @Test
    fun bug027_toGnssInfoSliceGatesAccuracyOnFixFinitePositiveUnder500AndClampsSub1m() {
        val sysClass = Class.forName("tools.hulauncher.ui.screens.CustomizerSystemTabKt")
        val toSliceFn = findKotlinMethod(sysClass, "toGnssInfoSlice", paramCount = 1)
        assertNotNull("CustomizerSystemTab.kt must declare TelemetryState.toGnssInfoSlice()", toSliceFn)

        fun accuracyFor(hasFix: Boolean, accuracyMeters: Float): Int {
            val slice = invokeUnwrapping(
                toSliceFn!!,
                null,
                TelemetryState(hasFix = hasFix, accuracyMeters = accuracyMeters, satellitesUsed = 6, satellitesVisible = 10)
            )!!
            return getProp(slice, "getAccuracyInt") as Int
        }

        // No fix -> MUST return -1 even when accuracyMeters holds stale 4f
        assertEquals("Stale accuracy without fix must return -1", -1, accuracyFor(hasFix = false, accuracyMeters = 4f))
        assertEquals(-1, accuracyFor(hasFix = false, accuracyMeters = 12f))

        // Invalid / sentinel accuracy values -> MUST return -1 (never "0 м")
        assertEquals("0f HAL sentinel must return -1", -1, accuracyFor(hasFix = true, accuracyMeters = 0f))
        assertEquals("Negative HAL sentinel must return -1", -1, accuracyFor(hasFix = true, accuracyMeters = -5f))
        assertEquals("NaN must return -1", -1, accuracyFor(hasFix = true, accuracyMeters = Float.NaN))
        assertEquals("+Inf must return -1", -1, accuracyFor(hasFix = true, accuracyMeters = Float.POSITIVE_INFINITY))
        assertEquals("-Inf must return -1", -1, accuracyFor(hasFix = true, accuracyMeters = Float.NEGATIVE_INFINITY))
        assertEquals("500f boundary must return -1", -1, accuracyFor(hasFix = true, accuracyMeters = 500f))
        assertEquals("999f must return -1", -1, accuracyFor(hasFix = true, accuracyMeters = 999f))

        // Valid positive values < 500f -> sub-1m clamped to >= 1m, normal rounded
        assertEquals("Sub-1m positive 0.2f must clamp to >= 1m", 1, accuracyFor(hasFix = true, accuracyMeters = 0.2f))
        assertEquals("Sub-1m positive 0.8f must round to 1m", 1, accuracyFor(hasFix = true, accuracyMeters = 0.8f))
        assertEquals(4, accuracyFor(hasFix = true, accuracyMeters = 4.4f))
        assertEquals(5, accuracyFor(hasFix = true, accuracyMeters = 4.6f))
        assertEquals(499, accuracyFor(hasFix = true, accuracyMeters = 499.4f))
    }

    // =========================================================================
    // BUG-028: ObdLiveSettingsCard renders contradictory "CHECK: 0"
    // =========================================================================

    @Test
    fun bug028_obdSettingsMilLabelRendersCheckWithoutZeroWhenDtcCountIsZeroOrNull() {
        val sysClass = Class.forName("tools.hulauncher.ui.screens.CustomizerSystemTabKt")
        val milFn = findKotlinMethod(sysClass, "formatObdSettingsMilLabel", paramCount = 2)
        assertNotNull("CustomizerSystemTab.kt must expose formatObdSettingsMilLabel(milOn, dtcCount)", milFn)

        assertEquals("milOn=true, dtcCount=0 must render 'CHECK' (never 'CHECK: 0')", "CHECK", invokeUnwrapping(milFn!!, null, true, 0))
        assertEquals("milOn=true, dtcCount=null must render 'CHECK'", "CHECK", invokeUnwrapping(milFn, null, true, null))
        assertEquals("milOn=true, dtcCount=-1 must render 'CHECK'", "CHECK", invokeUnwrapping(milFn, null, true, -1))
        assertEquals("milOn=true, dtcCount=2 must preserve 'CHECK: 2'", "CHECK: 2", invokeUnwrapping(milFn, null, true, 2))
        assertEquals("milOn=false, dtcCount=3 must render 'CHECK: 3'", "CHECK: 3", invokeUnwrapping(milFn, null, false, 3))
        assertEquals("milOn=null, dtcCount=1 must render 'CHECK: 1'", "CHECK: 1", invokeUnwrapping(milFn, null, null, 1))
        assertNull(invokeUnwrapping(milFn, null, false, 0))
        assertNull(invokeUnwrapping(milFn, null, false, null))
        assertNull(invokeUnwrapping(milFn, null, null, null))

        val sysSrc = readScreenSource("CustomizerSystemTab.kt")
        assertTrue("ObdLiveSettingsCard must use formatObdSettingsMilLabel", sysSrc.contains("formatObdSettingsMilLabel("))
        assertFalse("ObdLiveSettingsCard must not emit unconditional 'CHECK: \$dtcs'", sysSrc.contains("""if (obd.milOn == true || dtcs > 0) add("CHECK: ${'$'}dtcs")"""))
    }

    // =========================================================================
    // BUG-029: Surrogate-safe truncation, keyboard hide & backupRestoreEpoch
    // =========================================================================

    @Test
    fun bug029_vehicleNameSurrogateSafeTruncationKeyboardHideAndBackupRestoreEpoch() {
        val cardsClass = findKtClass(
            "tools.hulauncher.ui.screens.CustomizerSystemCardsKt",
            "tools.hulauncher.ui.screens.CustomizerSystemTabKt"
        )!!
        val truncFn = findKotlinMethod(cardsClass, "truncateVehicleNameDraft", paramCount = 2)
        assertNotNull("Must expose truncateVehicleNameDraft(raw, maxLen)", truncFn)

        // 1) Surrogate pair straddling index 23..24 MUST NOT be split into an unpaired high surrogate
        val carEmoji = "\uD83D\uDE97" // 2 UTF-16 code units
        val straddling = "A".repeat(23) + carEmoji
        val truncated = invokeUnwrapping(truncFn!!, null, straddling, LauncherPrefs.MAX_VEHICLE_NAME_LEN) as String
        assertEquals("A".repeat(23), truncated)
        assertFalse("Truncated string must never end with an unpaired high surrogate", truncated.last().isHighSurrogate())

        // Surrogate pair fitting completely within 24 code units is preserved intact
        val exactFit = "A".repeat(22) + carEmoji
        assertEquals(exactFit, invokeUnwrapping(truncFn, null, exactFit, LauncherPrefs.MAX_VEHICLE_NAME_LEN))
        assertEquals(exactFit, invokeUnwrapping(truncFn, null, exactFit + "Z", LauncherPrefs.MAX_VEHICLE_NAME_LEN))

        // Newlines flattened to spaces before truncation
        assertEquals("Lacetti 1.6", invokeUnwrapping(truncFn, null, "Lacetti\n1.6", LauncherPrefs.MAX_VEHICLE_NAME_LEN))

        // 2) backupRestoreEpoch prevents onDispose from overwriting a same-name BackupOp.IMPORT restore
        val disposeFn = findKotlinMethod(cardsClass, "resolveVehicleNameDisposeCommit", paramCount = 4)
        assertNotNull(
            "resolveVehicleNameDisposeCommit must accept (draft, lastCommitted, syncedBackupEpoch, currentBackupEpoch)",
            disposeFn
        )
        assertNull(
            "Uncommitted draft must NOT overwrite restored backup when backupRestoreEpoch advanced",
            invokeUnwrapping(disposeFn!!, null, "UncommittedDraft", "Lacetti", 0, 1)
        )
        assertEquals(
            "Normal commit-on-dispose must still work when no backup restore occurred",
            "Lacetti 1.6",
            invokeUnwrapping(disposeFn, null, "  Lacetti 1.6 ", "Lacetti", 2, 2)
        )
        assertNull(invokeUnwrapping(disposeFn, null, "  Lacetti ", "Lacetti", 2, 2))

        // 3) Keyboard hide on commit/clear/dispose & monotonic backupRestoreEpoch wiring
        val cardSrc = File(resolveScreensDir(), "CustomizerSystemCards.kt").takeIf { it.isFile }?.readText()
            ?: readScreenSource("CustomizerSystemTab.kt")
        val sheetSrc = readScreenSource("CustomizerSheet.kt")
        assertTrue("VehicleNameSettingsCard must read LocalSoftwareKeyboardController.current", cardSrc.contains("LocalSoftwareKeyboardController.current"))
        val hideCalls = Regex("""keyboardController\?\.hide\(\)""").findAll(cardSrc).count()
        assertTrue("VehicleNameSettingsCard must call keyboardController?.hide() on commit, clear, and dispose (found $hideCalls)", hideCalls >= 3)
        assertTrue("VehicleNameSettingsCard must key LaunchedEffect on backupRestoreEpoch", cardSrc.contains("LaunchedEffect(vehicleName, backupRestoreEpoch)"))
        assertTrue("CustomizerSheet must track monotonic backupRestoreEpoch", sheetSrc.contains("backupRestoreEpoch"))
        assertTrue("CustomizerSheet must key accentHue LaunchedEffect on backupRestoreEpoch", sheetSrc.contains("LaunchedEffect(prefs.accentHue, backupRestoreEpoch)"))
        assertTrue("CustomizerSheet must key textHue LaunchedEffect on backupRestoreEpoch", sheetSrc.contains("LaunchedEffect(prefs.textHue, backupRestoreEpoch)"))
    }

    // =========================================================================
    // BUG-031: OsagoControlsRow 64->32-bit Long truncation aliasing
    // =========================================================================

    @Test
    fun bug031_osagoDateKeypadSpecDerivesStrictlyFromValidatedOsagoPreventingTruncationAliasing() {
        val maintClass = Class.forName("tools.hulauncher.ui.screens.CustomizerMaintenanceCardKt")
        val specFn = findKotlinMethod(maintClass, "buildOsagoDateKeypadSpec", paramCount = 1)
        assertNotNull("CustomizerMaintenanceCard.kt must expose buildOsagoDateKeypadSpec(osago)", specFn)

        // 1) Corrupt 64-bit epochDays whose low 32 bits alias valid dates -> evaluateOsago returns null -> spec MUST be empty (0 / "")
        val aliasedEpochDays = listOf(
            (1L shl 32) + 20_500L,      // low 32 bits = valid epochDay 20500
            (1L shl 32) + 15_032_027L,  // low 32 bits = valid DDMMYYYY 15032027
            Long.MAX_VALUE,
            -1L,
            0L,
            MaintenanceConfig.MAX_OSAGO_EPOCH_DAY + 1L
        )
        for (raw in aliasedEpochDays) {
            val evaluated = ServiceSchedule.evaluateOsago(raw, todayEpochDay = 20_500L)
            assertNull("Expected evaluateOsago == null for corrupt raw=$raw", evaluated)
            val spec = invokeUnwrapping(specFn!!, null, evaluated) as NumericKeypadSpec
            assertEquals("initialValue must be 0 when osago == null", 0, spec.initialValue)
            assertEquals("initialDateDigits must be empty when osago == null", "", spec.initialDateDigits)
            assertEquals("Keypad must open blank on null osago", "", resolveInitialDateDigits(spec))
        }

        // Even a synthetic OsagoStatus with an out-of-range 64-bit expiryEpochDay must not alias
        val syntheticBad = OsagoStatus(
            expiryEpochDay = (1L shl 32) + 20_500L,
            daysRemaining = 10L,
            alertLevel = ServiceAlertLevel.OK
        )
        val badSpec = invokeUnwrapping(specFn!!, null, syntheticBad) as NumericKeypadSpec
        assertEquals(0, badSpec.initialValue)
        assertEquals("", badSpec.initialDateDigits)

        // 2) Valid active OSAGO policy MUST preserve prefilled date in keypad
        val validEpochDay = ServiceSchedule.parseDateDigitsToEpochDay("15032027")!!
        val validOsago = ServiceSchedule.evaluateOsago(validEpochDay, todayEpochDay = validEpochDay - 60L)!!
        val validSpec = invokeUnwrapping(specFn, null, validOsago) as NumericKeypadSpec
        assertEquals(validEpochDay.toInt(), validSpec.initialValue)
        assertEquals("15032027", validSpec.initialDateDigits)
        assertEquals("15032027", resolveInitialDateDigits(validSpec))

        // Source contract: OsagoControlsRow must not narrow raw expiryEpochDay.toInt()
        val maintSrc = readScreenSource("CustomizerMaintenanceCard.kt")
        assertFalse("OsagoControlsRow must not call raw expiryEpochDay.toInt()", maintSrc.contains("expiryEpochDay.toInt()"))
        assertTrue("OsagoControlsRow must use buildOsagoDateKeypadSpec", maintSrc.contains("buildOsagoDateKeypadSpec("))
    }
}
