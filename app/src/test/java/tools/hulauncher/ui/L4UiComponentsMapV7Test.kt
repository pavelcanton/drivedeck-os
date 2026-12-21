package tools.hulauncher.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.domain.AngleUnwrapper
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TripLegId
import tools.hulauncher.domain.TripSnapshot
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.RadioCardTier
import tools.hulauncher.ui.components.TripCardTier
import tools.hulauncher.ui.components.WeatherCardTier
import tools.hulauncher.ui.components.computeClampedHitboxPx
import tools.hulauncher.ui.components.computeEditBarMetrics
import tools.hulauncher.ui.components.fillLazyScrollbarMetrics
import tools.hulauncher.ui.components.resolveRadioVerticalLayout
import tools.hulauncher.ui.components.resolveTripCellLayoutSpec
import tools.hulauncher.ui.components.resolveTripHeaderChipLayout
import tools.hulauncher.ui.map.MapInteractionState
import tools.hulauncher.ui.map.MapRouteOverlayRenderer
import tools.hulauncher.ui.map.animateBearingStep
import tools.hulauncher.ui.map.computePannedLatLon
import tools.hulauncher.ui.theme.buildLacettiPalette
import java.io.File
import java.lang.reflect.Modifier as JavaModifier
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Crystal Clean v7 Lane L4 (`L4_KT_UI_COMPONENTS_MAP`) behavioral Red->Green TDD test suite
 * covering all 36 SPEC IDs:
 * BUG-053..057, UX-001..004, LEGAL-004, LEGAL-006, PERF-002, ARCH-012..014,
 * BUG-126..131, UX-012..014, UX-018, MATH-005, MATH-011..015, MATH-017, PERF-006,
 * UX-102, UX-104, UX-106.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class L4UiComponentsMapV7Test {

    private fun readMainSource(relPath: String): String {
        val candidates = listOf(
            File("app/src/main/java/$relPath"),
            File("src/main/java/$relPath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Main source not found: $relPath (cwd=${File(".").absolutePath})")
        return file.readText().replace("\r\n", "\n")
    }

    private fun resolveMainSrcRoot(): File =
        listOf(File("app/src/main/java"), File("src/main/java")).first { it.isDirectory }

    private fun srgbLinearize(channel: Double): Double =
        if (channel <= 0.03928) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

    private fun luminance(c: Color): Double =
        0.2126 * srgbLinearize(c.red.toDouble()) +
            0.7152 * srgbLinearize(c.green.toDouble()) +
            0.0722 * srgbLinearize(c.blue.toDouble())

    private fun contrastRatio(a: Color, b: Color): Double {
        val l1 = luminance(a)
        val l2 = luminance(b)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

    private fun compositeOver(fg: Color, bg: Color): Color {
        val a = fg.alpha
        val inv = 1f - a
        return Color(
            red = fg.red * a + bg.red * inv,
            green = fg.green * a + bg.green * inv,
            blue = fg.blue * a + bg.blue * inv,
            alpha = 1f
        )
    }

    private fun findDeclaredMethod(cls: Class<*>, name: String, paramCount: Int? = null) =
        cls.declaredMethods.firstOrNull { m ->
            (m.name == name || m.name.startsWith("$name\$") || m.name.startsWith("$name-")) &&
                (paramCount == null || m.parameterCount == paramCount)
        }?.apply { isAccessible = true }

    // -------------------------------------------------------------------------
    // 1. BUG-053: destructiveHoldClickable uses PointerEventPass.Final & never consumes down
    // -------------------------------------------------------------------------

    @Test
    fun bug053_destructiveHoldClickableInspectsFinalPassAndDoesNotConsumeInitialDown() {
        val src = readMainSource("tools/hulauncher/ui/components/CommonChrome.kt")
        val fnStart = src.indexOf("fun Modifier.destructiveHoldClickable(")
        val fnEnd = src.indexOf("internal fun resolveHitMinPx(", fnStart)
        assertTrue(fnStart >= 0 && fnEnd > fnStart)
        val body = src.substring(fnStart, fnEnd)
        assertTrue(
            "destructiveHoldClickable must use awaitFirstDown(requireUnconsumed = true) and consume down so clickable ancestors cannot steal or self-cancel ACTION_DOWN",
            body.contains("awaitFirstDown(requireUnconsumed = true)") && body.contains("down.consume()")
        )
        val mainIdx = body.indexOf("awaitPointerEvent(PointerEventPass.Main)")
        val finalIdx = body.indexOf("awaitPointerEvent(PointerEventPass.Final)")
        assertTrue(
            "destructiveHoldClickable must await PointerEventPass.Main before PointerEventPass.Final on each subsequent event to skip ACTION_DOWN's Final pass while detecting parent scroll consumption",
            mainIdx > 0 && finalIdx > mainIdx
        )
    }

    // -------------------------------------------------------------------------
    // 2. BUG-054: Route Undo only arms on Active clear, restarts 5s timer via monotonic token, clears on new route
    // -------------------------------------------------------------------------

    @Test
    fun bug054_routeUndoStateArmsOnlyOnActiveRestartsTimerAndClearsOnNewRoute() {
        val stateCls = runCatching { Class.forName("tools.hulauncher.ui.map.MapRouteUndoState") }.getOrNull()
        assertNotNull("MapRouteUndoState must exist in tools.hulauncher.ui.map", stateCls)
        val state = stateCls!!.getDeclaredConstructor().newInstance()
        val getVisible = findDeclaredMethod(stateCls, "getVisible", 0)!!
        val getToken = findDeclaredMethod(stateCls, "getToken", 0)!!
        val onClear = findDeclaredMethod(stateCls, "onClearRequested", 2)!!
        val onRouteChanged = findDeclaredMethod(stateCls, "onRouteStateChanged", 1)!!
        val onExpired = findDeclaredMethod(stateCls, "onTimerExpired", 1)!!
        val onConsumed = findDeclaredMethod(stateCls, "onUndoConsumed", 0)!!

        // Clearing Loading route MUST NOT arm Undo
        assertFalse(onClear.invoke(state, ActiveRouteState.Loading("Тест"), true) as Boolean)
        assertFalse(getVisible.invoke(state) as Boolean)

        // Clearing Active route arms Undo and bumps monotonic token
        val active = ActiveRouteState.Active(
            label = "Дом",
            destLat = 55.355,
            destLon = 86.087,
            coordsLatLon = doubleArrayOf(55.35, 86.08, 55.355, 86.087),
            cumDistMeters = floatArrayOf(0f, 500f),
            totalDistMeters = 500.0,
            remainingDistMeters = 500.0,
            etaSeconds = 60,
            remainingEtaSeconds = 60,
            progressSegmentIndex = 0,
            isOfflineFallback = false,
            isOffRoute = false,
            updatedAtMs = 1_000L
        )
        assertTrue(onClear.invoke(state, active, true) as Boolean)
        assertTrue(getVisible.invoke(state) as Boolean)
        val tok1 = getToken.invoke(state) as Int
        assertTrue(tok1 >= 1)

        // Consecutive Active clear restarts 5s timer by bumping token strictly upward
        assertTrue(onClear.invoke(state, active, true) as Boolean)
        val tok2 = getToken.invoke(state) as Int
        assertTrue("Consecutive clear must increment monotonic token ($tok1 -> $tok2)", tok2 > tok1)

        // Stale timer firing for tok1 must NOT hide Undo armed by tok2
        onExpired.invoke(state, tok1)
        assertTrue(getVisible.invoke(state) as Boolean)

        // New Loading route ingest clears Undo immediately
        onRouteChanged.invoke(state, ActiveRouteState.Loading("Работа"))
        assertFalse(getVisible.invoke(state) as Boolean)

        // Clearing Loading while previously hidden or after arm keeps hidden; consuming clears
        assertTrue(onClear.invoke(state, active, true) as Boolean)
        onConsumed.invoke(state)
        assertFalse(getVisible.invoke(state) as Boolean)

        // NativeMapView keys timeout on monotonic token & clears on routeState
        val mapSrc = readMainSource("tools/hulauncher/ui/map/NativeMapView.kt")
        assertTrue(mapSrc.contains("MapRouteUndoState"))
    }

    // -------------------------------------------------------------------------
    // 3. BUG-055 & MATH-014: Antimeridian X-unwrapping for carScreenX in split t & off-route connector
    // -------------------------------------------------------------------------

    @Test
    fun bug055_and_math014_antimeridianPeriodicUnwrapPreventsPhantomOffRouteLine() {
        val companionField = MapRouteOverlayRenderer::class.java.getDeclaredField("Companion").apply { isAccessible = true }
        val companion = companionField.get(null)!!
        val unwrapFn = findDeclaredMethod(companion.javaClass, "unwrapPeriodicX", 3)
        assertNotNull("MapRouteOverlayRenderer.Companion.unwrapPeriodicX(Float, Float, Float) must exist", unwrapFn)

        val worldPx = 4096f
        val ax = 100f
        // Antipodal/wrapped copy of car at 94f -> 94 + 4096 = 4190f
        val unwrappedPos = unwrapFn!!.invoke(companion, 4190f, ax, worldPx) as Float
        assertEquals(94f, unwrappedPos, 1e-3f)
        // Negative wrapped copy of car at 106f -> 106 - 4096 = -3990f
        val unwrappedNeg = unwrapFn.invoke(companion, -3990f, ax, worldPx) as Float
        assertEquals(106f, unwrappedNeg, 1e-3f)
        // Already local copy stays unchanged
        val unwrappedLocal = unwrapFn.invoke(companion, 120f, ax, worldPx) as Float
        assertEquals(120f, unwrappedLocal, 1e-3f)

        val rendererSrc = readMainSource("tools/hulauncher/ui/map/MapRouteOverlayRenderer.kt")
        val drawBody = rendererSrc.substring(rendererSrc.indexOf("fun draw("))
        val unwrapCalls = Regex("\\bunwrapPeriodicX\\(").findAll(drawBody).count()
        assertTrue("MapRouteOverlayRenderer.draw must unwrap carScreenX for both split t and offRoutePath (found $unwrapCalls calls)", unwrapCalls >= 2)
    }

    // -------------------------------------------------------------------------
    // 4. BUG-056 & ARCH-012: DestructiveInteraction extracted to ui/theme with monotonic clock
    // -------------------------------------------------------------------------

    @Test
    fun bug056_and_arch012_destructivePrimitivesExtractedUnidirectionallyWithMonotonicClock() {
        val holdCls = runCatching { Class.forName("tools.hulauncher.ui.theme.DestructiveHoldStateMachine") }.getOrNull()
        val undoCls = runCatching { Class.forName("tools.hulauncher.ui.theme.DestructiveUndoController") }.getOrNull()
        val kindCls = runCatching { Class.forName("tools.hulauncher.ui.theme.DestructiveUndoKind") }.getOrNull()
        assertNotNull("DestructiveHoldStateMachine must live in tools.hulauncher.ui.theme", holdCls)
        assertNotNull("DestructiveUndoController must live in tools.hulauncher.ui.theme", undoCls)
        assertNotNull("DestructiveUndoKind must live in tools.hulauncher.ui.theme", kindCls)

        // Injectable monotonic clock constructor must ignore wall-clock jumps
        var fakeMonoMs = 10_000L
        val clockFn: () -> Long = { fakeMonoMs }
        val ctor = undoCls!!.declaredConstructors.firstOrNull { it.parameterCount == 2 }
        assertNotNull("DestructiveUndoController must accept injectable monotonic clock", ctor)
        val ctrl = ctor!!.newInstance(6_000L, clockFn)
        val kindTrip = kindCls!!.enumConstants!!.first { (it as Enum<*>).name == "TRIP_RESET" }
        val record3 = findDeclaredMethod(undoCls, "record", 3)!!
        val active0 = findDeclaredMethod(undoCls, "activeEntry", 0)!!
        val consume0 = findDeclaredMethod(undoCls, "consumeUndo", 0)!!

        record3.invoke(ctrl, kindTrip, "snap", "Сброс")
        fakeMonoMs = 15_999L
        assertNotNull("Must remain active at +5999ms monotonic", active0.invoke(ctrl))
        fakeMonoMs = 16_000L
        assertNull("Must expire at +6000ms monotonic", active0.invoke(ctrl))
        assertNull(consume0.invoke(ctrl))

        // Verify zero bidirectional tangle: NavHudBanner no longer hosts state machines
        val navSrc = readMainSource("tools/hulauncher/ui/components/NavHudBanner.kt")
        assertFalse("NavHudBanner must not declare DestructiveHoldStateMachine", navSrc.contains("class DestructiveHoldStateMachine"))
        assertFalse("NavHudBanner must not declare DestructiveUndoController", navSrc.contains("class DestructiveUndoController"))

        // All 3 UI callers use SystemClock.elapsedRealtime() instead of System.currentTimeMillis() for undo
        for (rel in listOf(
            "tools/hulauncher/ui/components/TripComputerWidget.kt",
            "tools/hulauncher/ui/screens/SavedPlacesOverlay.kt",
            "tools/hulauncher/ui/screens/CustomizerMaintenanceCard.kt"
        )) {
            val s = readMainSource(rel)
            assertTrue("$rel must use SystemClock.elapsedRealtime() for destructive undo", s.contains("SystemClock.elapsedRealtime()"))
            assertFalse("$rel must not pass System.currentTimeMillis() to undo", s.contains("val nowMs = System.currentTimeMillis()"))
        }
    }

    // -------------------------------------------------------------------------
    // 5. BUG-057: toSpeedoDisplay and formatObdMetric(TRIP_DISTANCE) read telemetry.activeTrip
    // -------------------------------------------------------------------------

    @Test
    fun bug057_speedoAndObdTripDistanceReadActiveTripLegInsteadOfHardcodedTripA() {
        val teleB = TelemetryState(
            trip = TripSnapshot(distanceKm = 1.2, elapsedMs = 120_000L),
            tripB = TripSnapshot(distanceKm = 45.6, elapsedMs = 1_800_000L),
            activeTripLeg = TripLegId.TRIP_B
        )
        val palette = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)

        val speedoObj = runCatching { Class.forName("tools.hulauncher.ui.components.SpeedoMetricFormatter") }.getOrNull()
        val speedoDistDisp = if (speedoObj != null) {
            val inst = speedoObj.getDeclaredField("INSTANCE").get(null)
            findDeclaredMethod(speedoObj, "projectDisplay", 2)!!.invoke(inst, teleB, SpeedoSubMetric.TRIP_DISTANCE)!!
        } else {
            val kt = Class.forName("tools.hulauncher.ui.components.WidgetMetricFormattersKt")
            findDeclaredMethod(kt, "toSpeedoDisplay", 2)!!.invoke(null, teleB, SpeedoSubMetric.TRIP_DISTANCE)!!
        }
        val distTenths = findDeclaredMethod(speedoDistDisp.javaClass, "getTripDistTenths", 0)!!.invoke(speedoDistDisp) as Int
        assertEquals("Speedo TRIP_DISTANCE must project Trip B (45.6 km = 456 tenths)", 456, distTenths)

        val speedoTimeDisp = if (speedoObj != null) {
            val inst = speedoObj.getDeclaredField("INSTANCE").get(null)
            findDeclaredMethod(speedoObj, "projectDisplay", 2)!!.invoke(inst, teleB, SpeedoSubMetric.TRIP_TIME)!!
        } else {
            val kt = Class.forName("tools.hulauncher.ui.components.WidgetMetricFormattersKt")
            findDeclaredMethod(kt, "toSpeedoDisplay", 2)!!.invoke(null, teleB, SpeedoSubMetric.TRIP_TIME)!!
        }
        val tripMins = findDeclaredMethod(speedoTimeDisp.javaClass, "getTripMins", 0)!!.invoke(speedoTimeDisp) as Int
        assertEquals("Speedo TRIP_TIME must project Trip B (30 mins)", 30, tripMins)

        val obdObj = runCatching { Class.forName("tools.hulauncher.ui.components.ObdMetricFormatter") }.getOrNull()
        val obdTile = if (obdObj != null) {
            val inst = obdObj.getDeclaredField("INSTANCE").get(null)
            findDeclaredMethod(obdObj, "formatTile", 8)!!
                .invoke(inst, ObdMetricKind.TRIP_DISTANCE, ObdLiveState(), teleB, MaintenanceConfig(), palette, false, null, null)!!
        } else {
            val kt = Class.forName("tools.hulauncher.ui.components.WidgetMetricFormattersKt")
            findDeclaredMethod(kt, "formatObdMetric", 8)!!
                .invoke(null, ObdMetricKind.TRIP_DISTANCE, ObdLiveState(), teleB, MaintenanceConfig(), palette, false, null, null)!!
        }
        val obdVal = findDeclaredMethod(obdTile.javaClass, "getValue", 0)!!.invoke(obdTile) as String
        assertEquals("OBD TRIP_DISTANCE must project Trip B (45.6 км)", "45.6 км", obdVal)
    }

    // -------------------------------------------------------------------------
    // 6. UX-001: destructiveHoldClickable emits disabled() and attaches focusable()
    // -------------------------------------------------------------------------

    @Test
    fun ux001_destructiveHoldClickableEmitsDisabledSemanticsAndFocusable() {
        val src = readMainSource("tools/hulauncher/ui/components/CommonChrome.kt")
        val fnStart = src.indexOf("fun Modifier.destructiveHoldClickable(")
        val fnEnd = src.indexOf("internal fun resolveHitMinPx(", fnStart)
        val body = src.substring(fnStart, fnEnd)
        assertTrue("destructiveHoldClickable must emit disabled() when !enabled", body.contains("disabled()"))
        assertTrue("destructiveHoldClickable must attach focusable(enabled = enabled", body.contains(".focusable(enabled = enabled"))
    }

    // -------------------------------------------------------------------------
    // 7. UX-002 & MATH-011: >= 3.0:1 interactiveControlBorder & Aurora-composited Night+Wallpaper WCAG AA
    // -------------------------------------------------------------------------

    @Test
    fun ux002_and_math011_interactiveControlBorderWcag3To1AndAuroraCompositedNightText450To1() {
        val borderGetter = findDeclaredMethod(
            tools.hulauncher.ui.theme.LacettiPalette::class.java,
            "getInteractiveControlBorder",
            0
        )
        assertNotNull("LacettiPalette must expose interactiveControlBorder token", borderGetter)

        for (isNight in listOf(true, false)) {
            for (wp in listOf(true, false)) {
                val p = buildLacettiPalette(isNight, wp, 205f, TextTintMode.DEFAULT, 195f)
                val border = Color((borderGetter!!.invoke(p) as Long).toULong())
                val auroraPeak = if (wp) compositeOver(p.accent.copy(alpha = if (isNight) 0.24f else 0.16f), p.background) else p.background
                val cardSurface = compositeOver(p.cardBg, auroraPeak)
                val elevSurface = compositeOver(p.cardElevated, auroraPeak)
                assertTrue("interactiveControlBorder@cardBg CR >= 3.0 (night=$isNight wp=$wp)", contrastRatio(compositeOver(border, cardSurface), cardSurface) >= 3.0)
                assertTrue("interactiveControlBorder@cardElevated CR >= 3.0 (night=$isNight wp=$wp)", contrastRatio(compositeOver(border, elevSurface), elevSurface) >= 3.0)
                assertTrue("interactiveControlBorder@modalCardBg CR >= 3.0 (night=$isNight wp=$wp)", contrastRatio(compositeOver(border, p.modalCardBg), p.modalCardBg) >= 3.0)
            }
        }

        // Verify resting interactive buttons/toggles adopt interactiveControlBorder
        for (rel in listOf(
            "tools/hulauncher/ui/screens/CustomizerSafetyCard.kt",
            "tools/hulauncher/ui/screens/CustomizerSystemCards.kt",
            "tools/hulauncher/ui/screens/CustomizerSheet.kt",
            "tools/hulauncher/ui/sheets/PreferredAppsAndAudioSheet.kt",
            "tools/hulauncher/ui/sheets/HealthDiagnosticsSheet.kt"
        )) {
            assertTrue("$rel must use palette.interactiveControlBorder", readMainSource(rel).contains("interactiveControlBorder"))
        }

        // MATH-011: Night + Wallpaper translucent cards composited over Aurora 24% peak glow >= 4.50:1 across 360 hues
        for (hue in 0 until 360 step 5) {
            for (mode in TextTintMode.entries) {
                val p = buildLacettiPalette(true, true, hue.toFloat(), mode, hue.toFloat())
                val auroraPeak = compositeOver(p.accent.copy(alpha = 0.24f), p.background)
                val cardOverAurora = compositeOver(p.cardBg, auroraPeak)
                val topOverAurora = compositeOver(p.cardTopBg, auroraPeak)
                val elevOverAurora = compositeOver(p.cardElevated, auroraPeak)
                val softOverAurora = compositeOver(p.accentSoft, elevOverAurora)
                for (surf in listOf(cardOverAurora, topOverAurora, elevOverAurora, softOverAurora)) {
                    assertTrue("textMuted@aurora CR >= 4.50 (hue=$hue mode=$mode)", contrastRatio(p.textMuted, surf) >= 4.50)
                    assertTrue("textSecondary@aurora CR >= 4.50 (hue=$hue mode=$mode)", contrastRatio(p.textSecondary, surf) >= 4.50)
                    assertTrue("accentText@aurora CR >= 4.50 (hue=$hue mode=$mode)", contrastRatio(p.accentText, surf) >= 4.50)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 8. UX-003 & UX-013: EditableWidgetFrame zero collisions, <46dp fallback, focus/a11y occlusion
    // -------------------------------------------------------------------------

    @Test
    fun ux003_and_ux013_editableWidgetFrameZeroOverlapShortFallbackAndSemanticsSuppression() {
        // SPLIT_TOP_BOTTOM narrow with 2 extras must report zero overlap and non-negative gaps
        val split = computeEditBarMetrics(widthDp = 128f, heightDp = 84f, hasExtras = true, hasTwoExtras = true)
        assertFalse("SPLIT_TOP_BOTTOM hideOverlapsExtra must be false", split.hideOverlapsExtra)
        assertFalse("SPLIT_TOP_BOTTOM hideOverlapsMove must be false", split.hideOverlapsMove)
        assertFalse("SPLIT_TOP_BOTTOM extraOverlapsMove must be false", split.extraOverlapsMove)
        assertFalse("SPLIT_TOP_BOTTOM moveChipsOverlap must be false", split.moveChipsOverlap)
        assertTrue("SPLIT_TOP_BOTTOM verticalGapDp >= 0", split.verticalGapDp >= 0f)

        // COMPACT_HEADER iconOnly (24dp) with 2 extras must NOT overshoot 4dp sibling gap (max hit width = 28dp)
        val compact = computeEditBarMetrics(widthDp = 175f, heightDp = 120f, hasExtras = true, hasTwoExtras = true)
        assertTrue("COMPACT_HEADER extraHitWidthDp (${compact.extraHitWidthDp}) must be <= 28f for 24dp iconOnly pill + 4dp gap", compact.extraHitWidthDp <= 28.01f)

        // Short card (< 46dp height) must fall back so TopStart/BottomCenter never collide negatively
        val shortCard = computeEditBarMetrics(widthDp = 135f, heightDp = 40f, hasExtras = false, hasTwoExtras = false)
        assertTrue("Card < 46dp height must have verticalGapDp >= 0 (was ${shortCard.verticalGapDp})", shortCard.verticalGapDp >= 0f)
        assertFalse("Card < 46dp height must not have hideOverlapsMove", shortCard.hideOverlapsMove)

        val src = readMainSource("tools/hulauncher/ui/components/EditableWidgetFrame.kt")
        assertTrue("EditExtraActionChips must bound max width via widthIn(max =", src.contains("widthIn(max ="))
        assertTrue("EditableWidgetFrame must suppress underlying widget focus/a11y in editMode", src.contains("FocusRequester.Cancel") && src.contains("invisibleToUser()"))
    }

    // -------------------------------------------------------------------------
    // 9. UX-004 & BUG-130: RadioCardWidget zero hitbox overlaps & MAX_PRESETS cap
    // -------------------------------------------------------------------------

    @Test
    fun ux004_and_bug130_radioCardZeroHitboxCollisionsAndPresetCountCap() {
        val target = 44f
        val tiers = listOf(
            RadioCardTier.fromDp(130f, 74f),  // microNarrow + microCompact
            RadioCardTier.fromDp(130f, 102f), // microNarrow + ultraCompact
            RadioCardTier.fromDp(130f, 140f), // microNarrow + veryCompact
            RadioCardTier.fromDp(200f, 140f), // ultraNarrow + veryCompact
            RadioCardTier.fromDp(260f, 152f), // narrow + tightCompact
            RadioCardTier.fromDp(320f, 162f), // compact
            RadioCardTier.fromDp(400f, 190f)  // full
        )
        for (tier in tiers) {
            val v = resolveRadioVerticalLayout(tier)
            val transportUp = ((target - v.transportHeightDp) * 0.5f).coerceAtLeast(0f)
            val playDown = ((v.playHitMinHeightDp - v.playBtnHeightDp) * 0.5f).coerceAtLeast(0f)
            if (v.showPresets) {
                val presetHalfOver = ((v.presetHitMinHeightDp - v.presetHeightDp) * 0.5f).coerceAtLeast(0f)
                assertTrue("Header->Preset vertical overlap in $tier", playDown + presetHalfOver <= v.headerToPresetGapDp + 0.01f)
                assertTrue("Preset->Transport vertical overlap in $tier (presetOver=$presetHalfOver transportUp=$transportUp gap=${v.presetToTransportGapDp})", presetHalfOver + transportUp <= v.presetToTransportGapDp + 0.01f)
            } else {
                assertTrue("Header->Transport vertical overlap in $tier (playDown=$playDown transportUp=$transportUp gap=${v.headerToPresetGapDp})", playDown + transportUp <= v.headerToPresetGapDp + 0.01f)
            }
        }
        // Horizontal microNarrow playHitMinWidthDp cap
        val microLayout = resolveRadioVerticalLayout(RadioCardTier.fromDp(130f, 140f))
        val playHitWGetter = findDeclaredMethod(microLayout.javaClass, "getPlayHitMinWidthDp", 0)
        assertNotNull("RadioVerticalLayout must expose playHitMinWidthDp", playHitWGetter)
        val microPlayHitW = playHitWGetter!!.invoke(microLayout) as Float
        assertTrue("microNarrow playHitMinWidthDp ($microPlayHitW) must not exceed 34 + 2*4 = 42dp", microPlayHitW <= 42.01f)

        // BUG-130: preset row count capped uniformly to FmRadioPresets.PRESET_COUNT
        val radioKt = Class.forName("tools.hulauncher.ui.components.RadioCardWidgetKt")
        val capFn = findDeclaredMethod(radioKt, "resolveVisiblePresetCount", 2)
        assertNotNull("resolveVisiblePresetCount(Int, Boolean) must exist", capFn)
        assertEquals(FmRadioPresets.PRESET_COUNT, capFn!!.invoke(null, 12, false) as Int)
        assertEquals(2, capFn.invoke(null, 12, true) as Int)
        assertEquals(2, capFn.invoke(null, 2, false) as Int)
    }

    // -------------------------------------------------------------------------
    // 10. LEGAL-004 & UX-104: OSM attribution stringResource, 0 truncation, 0 collision, dynamic MapControlPill hitbox, Trip width sweep
    // -------------------------------------------------------------------------

    @Test
    fun legal004_and_ux104_osmAttributionCollisionFreeDynamicMapPillHitboxAndTripSweep() {
        val mapSrc = readMainSource("tools/hulauncher/ui/map/NativeMapView.kt")
        assertTrue("NativeMapView must wire R.string.osm_map_attribution", mapSrc.contains("R.string.osm_map_attribution"))
        assertFalse("NativeMapView must remove truncating 170.dp attribution cap", mapSrc.contains("widthIn(max = 170.dp)"))

        val ctrlSrc = readMainSource("tools/hulauncher/ui/map/MapOverlayControls.kt")
        val licSrc = readMainSource("tools/hulauncher/ui/screens/CustomizerLicensesCard.kt")
        assertTrue("OSM_COPYRIGHT_URL must have live production reference", ctrlSrc.contains("OSM_COPYRIGHT_URL)") || ctrlSrc.contains("\$OSM_COPYRIGHT_URL") || licSrc.contains("OSM_COPYRIGHT_URL"))

        val ctrlKt = Class.forName("tools.hulauncher.ui.map.MapOverlayControlsKt")
        val hitboxFn = findDeclaredMethod(ctrlKt, "resolveMapControlPillHitboxDp", 2)
        assertNotNull("resolveMapControlPillHitboxDp(Float, Boolean) must exist", hitboxFn)
        val h36 = hitboxFn!!.invoke(null, 36f, true) as Pair<*, *>
        assertEquals(42f, h36.first as Float, 1e-3f)
        assertEquals(42f, h36.second as Float, 1e-3f)
        val v36 = hitboxFn.invoke(null, 36f, false) as Pair<*, *>
        assertEquals(42f, v36.first as Float, 1e-3f)
        assertEquals(41f, v36.second as Float, 1e-3f)
        val h42 = hitboxFn.invoke(null, 42f, true) as Pair<*, *>
        assertEquals(48f, h42.first as Float, 1e-3f)
        assertEquals(48f, h42.second as Float, 1e-3f)

        val liftFn = findDeclaredMethod(ctrlKt, "shouldLiftBottomStartAttribution", 5)
        assertNotNull("shouldLiftBottomStartAttribution(Float, Boolean, Boolean, Int, Float) must exist", liftFn)
        assertTrue(
            "363.9dp Ambient Horizon compact viewport with horizontal controls MUST lift BottomStart attribution",
            liftFn!!.invoke(null, 363.9f, true, false, 42, 1.0f) as Boolean
        )
        assertTrue(
            "440dp horizontal panning viewport at fontScale 1.3x MUST lift BottomStart attribution",
            liftFn.invoke(null, 440f, true, true, 42, 1.3f) as Boolean
        )
        assertFalse(
            "Wide 700dp vertical controls viewport need not lift attribution",
            liftFn.invoke(null, 700f, false, false, 48, 1.0f) as Boolean
        )

        // UX-104: TripComputerBodies AVG_MAX_SPEED allocatedWidthsDp[2] >= 76f across 215..340dp at h=120dp
        for (w in 215..340) {
            val tier = TripCardTier.fromDp(w.toFloat(), 120f)
            val spec = resolveTripCellLayoutSpec(
                cells = WidgetPrefs.DEFAULT_TRIP_CELLS,
                cardWidthDp = w.toFloat(),
                compact = tier.compact,
                veryCompact = tier.veryCompact,
                narrowTitle = tier.narrowTitle,
                ultraNarrow = tier.ultraNarrow
            )
            assertTrue("Trip cell[2] width at w=$w dp must be >= 76f (got ${spec.allocatedWidthsDp[2]})", spec.allocatedWidthsDp[2] >= 76f)
        }
    }

    // -------------------------------------------------------------------------
    // 11. LEGAL-006: Open-Meteo CC BY 4.0 attribution visible on ALL tiers (incl. 100.22dp) & NightHighwayOverlay
    // -------------------------------------------------------------------------

    @Test
    fun legal006_openMeteoAttributionNeverSuppressedOnTightNightDriveOrNightHighway() {
        val teleKt = Class.forName("tools.hulauncher.ui.components.TelemetryAndUtilityWidgetsKt")
        val attrFn = findDeclaredMethod(teleKt, "resolveWeatherAttributionVisibleText", 1)
        assertNotNull("resolveWeatherAttributionVisibleText(WeatherCardTier) must exist", attrFn)

        val tiers = listOf(
            WeatherCardTier.fromDp(220f, 100.22f), // flagship Night Drive tight tier!
            WeatherCardTier.fromDp(160f, 84f),     // veryCompact + narrow
            WeatherCardTier.fromDp(130f, 80f),     // ultraNarrow + veryCompact
            WeatherCardTier.fromDp(320f, 140f)     // wide full
        )
        for (t in tiers) {
            val txt = attrFn!!.invoke(null, t) as String
            assertTrue("Open-Meteo attribution must include 'Open-Meteo' and 'CC BY 4.0' for $t (got '$txt')", txt.contains("Open-Meteo") && txt.contains("CC BY 4.0"))
        }

        val teleSrc = readMainSource("tools/hulauncher/ui/components/TelemetryAndUtilityWidgets.kt")
        assertFalse("WeatherWidget must NOT suppress attribution on veryCompact/tight", teleSrc.contains("if (!veryCompact && !tight)"))
        val nightSrc = readMainSource("tools/hulauncher/ui/screens/NightHighwayOverlay.kt")
        assertTrue("NightHighwayOverlay must render Open-Meteo CC BY 4.0 attribution", nightSrc.contains("Open-Meteo") && nightSrc.contains("CC BY 4.0"))
    }

    // -------------------------------------------------------------------------
    // 12. PERF-002, PERF-006, BUG-129, UX-106: MediaProgressLeaf, mutableIntStateOf, toggle anchor, DEFAULT_ARTIST, low_ram, 0 Toast.makeText
    // -------------------------------------------------------------------------

    @Test
    fun perf002_perf006_bug129_and_ux106_mediaProgressIsolationOptimisticAnchorLowRamAndZeroToasts() {
        val mediaSrc = readMainSource("tools/hulauncher/ui/components/MediaAndRadioCards.kt")
        assertFalse("PERF-006: MediaAndRadioCards must not autobox mutableStateOf(0)", mediaSrc.contains("mutableStateOf(0)"))
        assertTrue("PERF-006: MediaAndRadioCards must use mutableIntStateOf(0)", mediaSrc.contains("mutableIntStateOf(0)"))
        assertTrue("PERF-002: MediaProgressLeaf composable must isolate 1 Hz nowMonoMs loop", mediaSrc.contains("private fun MediaProgressLeaf("))
        val bigCardEnd = mediaSrc.indexOf("private fun MediaProgressLeaf(")
        assertTrue(bigCardEnd > 0)
        val bigCardBody = mediaSrc.substring(mediaSrc.indexOf("fun BigMediaCard("), bigCardEnd)
        assertFalse("PERF-002: BigMediaCard root must not read nowMonoMs directly", bigCardBody.contains("nowMonoMs"))

        val mediaKt = Class.forName("tools.hulauncher.ui.components.MediaAndRadioCardsKt")
        val canToggleFn = findDeclaredMethod(mediaKt, "canUseOptimisticPlayToggle", 1)
        val anchorFn = findDeclaredMethod(mediaKt, "computeOptimisticToggleAnchor", 3)
        val artistFn = findDeclaredMethod(mediaKt, "resolveMediaArtistDisplay", 1)
        assertNotNull("canUseOptimisticPlayToggle must exist", canToggleFn)
        assertNotNull("computeOptimisticToggleAnchor must exist", anchorFn)
        assertNotNull("resolveMediaArtistDisplay must exist", artistFn)

        val idle = MediaState()
        assertFalse("Idle MediaState must NOT enable optimistic toggle", canToggleFn!!.invoke(null, idle) as Boolean)
        assertTrue("Active session must enable optimistic toggle", canToggleFn.invoke(null, idle.copy(hasActiveSession = true)) as Boolean)

        // BUG-129 & UX-106: Resuming paused track at pos=45_000 (updatedAt=1_000) at toggleMonoMs=100_000 freezes anchor at (45_000, 100_000)
        val paused = MediaState(title = "Track", isPlaying = false, hasActiveSession = true, positionMs = 45_000L, durationMs = 180_000L, positionUpdatedAtMonoMs = 1_000L)
        val resumeAnchor = anchorFn!!.invoke(null, paused, false, 100_000L) as Pair<*, *>
        assertEquals(45_000L, resumeAnchor.first as Long)
        assertEquals(100_000L, resumeAnchor.second as Long)

        // Pausing playing track at pos=10_000 (updatedAt=1_000) at toggleMonoMs=21_000 freezes anchor at (30_000, 21_000)
        val playing = paused.copy(isPlaying = true, positionMs = 10_000L, positionUpdatedAtMonoMs = 1_000L)
        val pauseAnchor = anchorFn.invoke(null, playing, true, 21_000L) as Pair<*, *>
        assertEquals(30_000L, pauseAnchor.first as Long)
        assertEquals(21_000L, pauseAnchor.second as Long)

        // UX-106: DEFAULT_ARTIST on fresh install surfaces warning missing-permission hint
        val artistPair = artistFn!!.invoke(null, idle) as Pair<*, *>
        val artistTxt = artistPair.first as String
        val isWarning = artistPair.second as Boolean
        assertTrue("Fresh install without notification access must show warning hint (got '$artistTxt', warn=$isWarning)", isWarning && artistTxt.contains("Нет доступа"))

        // UX-106: NotifInfoRowLeaf low_ram honesty
        val tabKt = Class.forName("tools.hulauncher.ui.screens.CustomizerSystemTabKt")
        val notifPresFn = findDeclaredMethod(tabKt, "resolveNotifAccessRowPresentation", 2)
        assertNotNull("resolveNotifAccessRowPresentation(Boolean, Boolean) must exist", notifPresFn)
        val lowRamPres = notifPresFn!!.invoke(null, false, true)!!
        val lowRamDetail = findDeclaredMethod(lowRamPres.javaClass, "getDetail", 0)!!.invoke(lowRamPres) as String
        assertTrue("low_ram detail must explain BT/AVRCP & ADB path (got '$lowRamDetail')", lowRamDetail.contains("BT/AVRCP") && lowRamDetail.contains("ADB"))
        val connectedPres = notifPresFn.invoke(null, true, false)!!
        assertFalse("Connected listener must be non-clickable badge (actionEnabled=false)", findDeclaredMethod(connectedPres.javaClass, "getActionEnabled", 0)!!.invoke(connectedPres) as Boolean)

        // UX-106: ZERO Toast.makeText calls anywhere under app/src/main/java
        val toastHits = resolveMainSrcRoot().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("Toast.makeText") }
            .map { it.name }
            .toList()
        assertTrue("Zero Toast.makeText calls may remain in app/src/main/java (found in $toastHits)", toastHits.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 13. ARCH-013: MapInteractionState encapsulates zoomAnim, displayZoomState, isPinchZoomActive
    // -------------------------------------------------------------------------

    @Test
    fun arch013_mapInteractionStateEncapsulatesMutableAnimationAndPinchFields() {
        val cls = MapInteractionState::class.java
        assertNull("zoomAnim getter must not be exposed publicly/internally", findDeclaredMethod(cls, "getZoomAnim", 0))
        assertNull("displayZoomState getter must not be exposed", findDeclaredMethod(cls, "getDisplayZoomState", 0))
        assertNull("isPinchZoomActive setter must not be exposed", findDeclaredMethod(cls, "setPinchZoomActive", 1))
        assertNotNull("Read-only displayZoom getter must exist", findDeclaredMethod(cls, "getDisplayZoom", 0))
        assertNotNull("currentAnimatedZoom() must exist", findDeclaredMethod(cls, "currentAnimatedZoom", 0))
        assertNotNull("animateZoomToward(Float) must exist", findDeclaredMethod(cls, "animateZoomToward"))
        val zoomField = cls.getDeclaredField("zoomAnim")
        assertTrue("zoomAnim field must be private", JavaModifier.isPrivate(zoomField.modifiers))
    }

    // -------------------------------------------------------------------------
    // 14. ARCH-014, BUG-131, MATH-015: Cohesive formatters, dead fn removed, reading guards, safeScaledTenths bounds
    // -------------------------------------------------------------------------

    @Test
    fun arch014_bug131_and_math015_cohesiveFormattersReadingGuardsAndScaledTenthsBounds() {
        val ktCls = Class.forName("tools.hulauncher.ui.components.WidgetMetricFormattersKt")
        assertNull("Dead resolveWeatherStatusBadgeRu must be removed", findDeclaredMethod(ktCls, "resolveWeatherStatusBadgeRu"))

        val obdObj = runCatching { Class.forName("tools.hulauncher.ui.components.ObdMetricFormatter") }.getOrNull()
        val tripObj = runCatching { Class.forName("tools.hulauncher.ui.components.TripMetricFormatter") }.getOrNull()
        val speedoObj = runCatching { Class.forName("tools.hulauncher.ui.components.SpeedoMetricFormatter") }.getOrNull()
        val weatherObj = runCatching { Class.forName("tools.hulauncher.ui.components.WeatherMetricFormatter") }.getOrNull()
        assertNotNull("ObdMetricFormatter must exist", obdObj)
        assertNotNull("TripMetricFormatter must exist", tripObj)
        assertNotNull("SpeedoMetricFormatter must exist", speedoObj)
        assertNotNull("WeatherMetricFormatter must exist", weatherObj)

        val obdInst = obdObj!!.getDeclaredField("INSTANCE").get(null)
        val safeFn = findDeclaredMethod(obdObj, "safeScaledTenths", 2)!!
        assertNull("NaN maxAbsUnits must return null", safeFn.invoke(obdInst, 1e20, Double.NaN))
        assertNull("Negative maxAbsUnits must return null", safeFn.invoke(obdInst, 10.0, -5.0))
        assertNull("Int32 overflow scaled value must return null", safeFn.invoke(obdInst, 3e8, 1e9))
        assertEquals(142, safeFn.invoke(obdInst, 14.2, 999.9))

        // BUG-131: formatBatteryMetric must NOT alert when txt == null
        val palette = buildLacettiPalette(true, true, 205f, TextTintMode.DEFAULT, 195f)
        val battTile = findDeclaredMethod(obdObj, "formatTile", 8)!!
            .invoke(obdInst, ObdMetricKind.BATTERY_VOLTS, ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, batteryVolts = null), null, MaintenanceConfig(), palette, true, true, false)!!
        assertFalse("Missing battery reading must NOT set isAlerting=true", findDeclaredMethod(battTile.javaClass, "isAlerting", 0)!!.invoke(battTile) as Boolean)
        assertFalse("Missing battery reading must set hasReading=false", findDeclaredMethod(battTile.javaClass, "getHasReading", 0)!!.invoke(battTile) as Boolean)

        // BUG-131: resolveSpeedoSubMetric(COOLANT_BATTERY) with hasLive=true but null readings must use textSecondary
        val speedoInst = speedoObj!!.getDeclaredField("INSTANCE").get(null)
        val emptySlice = tools.hulauncher.ui.components.SpeedoObdSlice(hasLive = true, coolantTempC = null, batteryTenths = null)
        val subPair = findDeclaredMethod(speedoObj, "resolveSubMetric", 6)!!
            .invoke(speedoInst, SpeedoSubMetric.COOLANT_BATTERY, tools.hulauncher.ui.components.SpeedoDisplay(0, "С", 0, 0, false), emptySlice, MaintenanceConfig(), false, palette) as Pair<*, *>
        val subText = subPair.first as String
        val subColor = subPair.second as Color
        assertEquals("OBD —", subText)
        assertEquals("Placeholder 'OBD —' must use palette.textSecondary, not accentText", palette.textSecondary, subColor)
    }

    // -------------------------------------------------------------------------
    // 15. BUG-126, MATH-012, UX-012: 64-bit hitbox clamp, finite scrollbar metrics, CompactTouchHitbox semantics/minConstraints
    // -------------------------------------------------------------------------

    @Test
    fun bug126_math012_and_ux012_hitboxOverflowScrollbarNaNGuardsAndCompactHitboxConstraints() {
        // MATH-012 / BUG-126: Int.MAX_VALUE - 1 expansion must NOT overflow signed Int32!
        assertEquals(
            48 to 48,
            computeClampedHitboxPx(36, 36, 48, 48, maxHorizontalExpansionPx = Int.MAX_VALUE - 1, maxVerticalExpansionPx = Int.MAX_VALUE - 1)
        )

        // BUG-126: extreme scrollbar bounds never emit Float.NaN / Infinity
        val out = FloatArray(3)
        fillLazyScrollbarMetrics(
            totalItemsCount = Int.MAX_VALUE, visibleItemsCount = 1, firstVisibleItemIndex = Int.MAX_VALUE - 1,
            firstVisibleItemScrollOffset = Int.MAX_VALUE, firstVisibleItemSizePx = Int.MAX_VALUE,
            viewportHeightPx = 300f, sumVisibleItemSizesPx = Int.MAX_VALUE,
            canScrollForward = true, canScrollBackward = true, out = out,
            mainAxisItemSpacingPx = Int.MAX_VALUE, beforeContentPaddingPx = Int.MAX_VALUE, afterContentPaddingPx = Int.MAX_VALUE
        )
        assertTrue("out[0] finite", out[0].isFinite())
        assertTrue("out[1] finite in 0..1", out[1].isFinite() && out[1] in 0f..1f)
        assertTrue("out[2] finite in 0..1", out[2].isFinite() && out[2] in 0f..1f)

        // UX-012: CompactTouchHitbox enforces constraints.minWidth/minHeight and merges semantics when contentDescription == null
        val src = readMainSource("tools/hulauncher/ui/components/CommonChrome.kt")
        val hitboxBody = src.substring(src.indexOf("internal fun CompactTouchHitbox("), src.indexOf("internal fun resolveAccentSheenStops("))
        assertTrue("CompactTouchHitbox must enforce constraints.minWidth/minHeight", hitboxBody.contains("constraints.minWidth") && hitboxBody.contains("constraints.minHeight"))
        assertTrue("CompactTouchHitbox must merge semantics cleanly onto root Layout", hitboxBody.contains("semantics(mergeDescendants = true)"))
    }

    // -------------------------------------------------------------------------
    // 16. BUG-127 & MATH-013: pendingZoomNonce timeout key, WGS-84 coord guard, Float32 bearing re-basing
    // -------------------------------------------------------------------------

    @Test
    fun bug127_and_math013_pendingZoomNonceCoordBoundsAndBearingAnimRebaseFromHugeMagnitude() = runTest {
        val state = MapInteractionState(55.3549, 86.0873, 18)
        val nonceGetter = findDeclaredMethod(MapInteractionState::class.java, "getPendingZoomNonce", 0)
        assertNotNull("MapInteractionState must expose pendingZoomNonce", nonceGetter)
        state.onZoomButtonDelta(-1, latestAutoZoom = 18, onManualZoom = {})
        val n1 = nonceGetter!!.invoke(state) as Int
        state.onZoomButtonDelta(0, latestAutoZoom = 18, onManualZoom = {})
        val n2 = nonceGetter.invoke(state) as Int
        assertTrue("Extending pending-zoom deadline with same target must increment nonce ($n1 -> $n2)", n2 > n1)

        val mapSrc = readMainSource("tools/hulauncher/ui/map/NativeMapView.kt")
        assertTrue("NativeMapView must key timeout on pendingZoomNonce", mapSrc.contains("interaction.pendingZoomNonce"))
        assertTrue("NativeMapView must guard coordLatState/coordLonState with WGS-84 bounds", mapSrc.contains("in -90.0..90.0") && mapSrc.contains("in -180.0..180.0"))

        // MATH-013: Bearing animation must converge even from huge finite Float32 magnitudes (1e10f / 3e38f)
        val frameClock = object : MonotonicFrameClock {
            private var t = 0L
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                t += 16_000_000L
                return onFrame(t)
            }
        }
        val spec = spring<Float>(stiffness = Spring.StiffnessHigh, visibilityThreshold = 0.25f)
        kotlinx.coroutines.withContext(frameClock) {
            for (huge in listOf(1e10f, 3e38f)) {
                val anim = Animatable(initialValue = huge, visibilityThreshold = 0.25f)
                animateBearingStep(anim, rawTarget = 45.0, rawTargetF = 45f, springSpec = spec, wasRunning = false)
                val delta = abs(AngleUnwrapper.shortestSignedDelta(anim.value.toDouble(), 45.0))
                assertTrue("Bearing from $huge must converge to 45 deg (got ${anim.value}, delta=$delta)", anim.value.isFinite() && delta <= 1.0)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 17. BUG-128 & MATH-005: pixel-length split threshold, dest pin WGS-84 guard, 180-deg block-culling parity
    // -------------------------------------------------------------------------

    @Test
    fun bug128_and_math005_pixelSplitThresholdDestPinBoundsAndAntimeridianBlockCullingParity() {
        val rendererSrc = readMainSource("tools/hulauncher/ui/map/MapRouteOverlayRenderer.kt")
        assertFalse("BUG-128: dimensionless t > 0.01f must be replaced by pixel distance", rendererSrc.contains("t > 0.01f"))
        assertTrue("BUG-128: destination pin must enforce -90..90 & -180..180", rendererSrc.contains("route.destLat in -90.0..90.0") && rendererSrc.contains("route.destLon in -180.0..180.0"))

        // MATH-005: exact parity between useBlockCulling=true and false on Δlon = 180° and 180° - 1e-6°
        val renderer = MapRouteOverlayRenderer(1f)
        val quad = floatArrayOf(0f, 0f, 1024f, 0f, 1024f, 768f, 0f, 768f)
        for (lon2 in listOf(180.0 - 1e-6, 179.9999999, 180.0)) {
            val coords = DoubleArray(140 * 2)
            for (i in 0 until 70) {
                coords[i * 2] = 55.0
                coords[i * 2 + 1] = 0.0
            }
            for (i in 70 until 140) {
                coords[i * 2] = 55.0
                coords[i * 2 + 1] = lon2
            }
            for (centerTx in listOf(32.0, 16.0)) {
                val unculled = renderer.collectClippedPolylineSegmentsForTest(
                    coords, 0, 139, intZoom = 6, centerTileX = centerTx, centerTileY = 20.0,
                    anchorX = 512f, anchorY = 384f, tilePx = 256f, invQuad = quad, padPx = 16f, useBlockCulling = false
                )
                val culled = renderer.collectClippedPolylineSegmentsForTest(
                    coords, 0, 139, intZoom = 6, centerTileX = centerTx, centerTileY = 20.0,
                    anchorX = 512f, anchorY = 384f, tilePx = 256f, invQuad = quad, padPx = 16f, useBlockCulling = true
                )
                assertEquals("Segment array size parity for lon2=$lon2 centerTx=$centerTx", unculled.size, culled.size)
                for (k in unculled.indices) {
                    assertEquals("Bit-identical clipped segment[$k] for lon2=$lon2 centerTx=$centerTx", unculled[k], culled[k], 1e-5f)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 18. MATH-017: Exact Web Mercator tile-space pan matches rendered tiles within 1e-4 tiles
    // -------------------------------------------------------------------------

    @Test
    fun math017_computePannedLatLonMatchesExactInverseWebMercatorAcrossZoomsAndHighLat() {
        val cases = listOf(
            Triple(55.354968, 86.087314, 6.0),
            Triple(55.354968, 86.087314, 14.0),
            Triple(82.5, 45.0, 8.0),
            Triple(-70.0, -179.5, 10.0),
            Triple(55.354968, 86.087314, 18.0)
        )
        val origXy = DoubleArray(2)
        val newXy = DoubleArray(2)
        for ((lat, lon, z) in cases) {
            for (bearing in listOf(0.0, 37.0, 180.0)) {
                val panX = 120f
                val panY = 400f
                val density = 1.0f
                val (nLat, nLon) = computePannedLatLon(lat, lon, panX, panY, bearing, tiltDeg = 0.0, zoom = z, density = density)
                TileCoordMath.latLonToTileInto(lat, lon, z, origXy)
                TileCoordMath.latLonToTileInto(nLat, nLon, z, newXy)
                val rad = Math.toRadians(bearing)
                val worldDx = panX * cos(rad) - panY * sin(rad)
                val worldDy = panX * sin(rad) + panY * cos(rad)
                val tilePx = 256.0 * density
                val worldTiles = 2.0.pow(z)
                val expectedTx = (origXy[0] - worldDx / tilePx + worldTiles) % worldTiles
                val expectedTy = (origXy[1] - worldDy / tilePx).coerceIn(0.0, worldTiles)
                val errX = abs(MapRouteOverlayRenderer.wrapTileDeltaX(newXy[0] - expectedTx, z.toInt()))
                val errY = abs(newXy[1] - expectedTy)
                assertTrue("Mercator X error $errX > 1e-4 at lat=$lat z=$z brg=$bearing", errX < 1e-4)
                assertTrue("Mercator Y error $errY > 1e-4 at lat=$lat z=$z brg=$bearing", errY < 1e-4)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 19. UX-014 & UX-018: Night Drive Trip compact label/header gap + Safety salience, ColorWheel closed stop, Drawer pin isolation
    // -------------------------------------------------------------------------

    @Test
    fun ux014_and_ux018_tripHeaderSpacingAndCustomizerWheelDrawerPolish() {
        val header = resolveTripHeaderChipLayout(260f, 120f, compact = false, veryCompact = false, ultraNarrow = false, showTripLegChip = true, showResetChip = true, showGearChip = true, showObdChip = true)
        assertTrue("Standard Trip header chipGapDp (${header.chipGapDp}) must be >= 10f for Reset separation", header.chipGapDp >= 10f)
        val bodiesKt = Class.forName("tools.hulauncher.ui.components.TripComputerBodiesKt")
        val compactLabelFn = findDeclaredMethod(bodiesKt, "shouldUseCompactTripLabel", 2)
        assertNotNull("shouldUseCompactTripLabel(Float, TripCardTier) must exist", compactLabelFn)
        assertTrue("Night Drive 260dp card must use compact 'Ср/Макс' label", compactLabelFn!!.invoke(null, 260f, TripCardTier.fromDp(260f, 120f)) as Boolean)
        assertFalse("Wide 320dp card retains full 'Ср/Макс км/ч' label", compactLabelFn.invoke(null, 320f, TripCardTier.fromDp(320f, 120f)) as Boolean)

        val safetySrc = readMainSource("tools/hulauncher/ui/screens/CustomizerSafetyCard.kt")
        assertTrue("Active 'Вкл' toggle must use solid palette.accent + palette.onAccent salience", safetySrc.contains("if (enabled) palette.accent else palette.cardBg") && safetySrc.contains("palette.onAccent"))

        val wheelSrc = readMainSource("tools/hulauncher/ui/components/ColorWheelPicker.kt")
        assertTrue("ColorWheelPicker sweepGradient must close 0f..1f seam with explicit stops", wheelSrc.contains("1f to ") && wheelSrc.contains("0f to "))

        val drawerSrc = readMainSource("tools/hulauncher/ui/screens/AppDrawerOverlay.kt")
        assertTrue("DrawerAppCard must isolate pin star hit region via DrawerPinStar", drawerSrc.contains("DrawerPinStar"))
    }

    // -------------------------------------------------------------------------
    // 20. UX-102: OLED glare-safe notice pills, dual-ring focus halo, critical badges & volume bar contrast
    // -------------------------------------------------------------------------

    @Test
    fun ux102_oledSafeNoticesDualRingFocusBadgesAndVolumeBarContrast() {
        val noticeKt = Class.forName("tools.hulauncher.ui.sheets.CockpitNoticePillKt")
        val resolveCols = findDeclaredMethod(noticeKt, "resolveCockpitNoticeColors", 3)
        assertNotNull("resolveCockpitNoticeColors(LacettiPalette, Boolean, Boolean) must exist", resolveCols)
        val dayPal = buildLacettiPalette(false, true, 205f, TextTintMode.DEFAULT, 195f)
        val darkOverHighway = resolveCols!!.invoke(null, dayPal, false, true)!!
        val bg = Color((findDeclaredMethod(darkOverHighway.javaClass, "getBg", 0)!!.invoke(darkOverHighway) as Long).toULong())
        val textCol = Color((findDeclaredMethod(darkOverHighway.javaClass, "getText", 0)!!.invoke(darkOverHighway) as Long).toULong())
        assertTrue("NightHighway Day-mode notice bg L=${luminance(bg)} must be <= 0.025", luminance(bg) <= 0.025)
        assertTrue("NightHighway Day-mode notice ink CR=${contrastRatio(textCol, bg)} must be >= 7.0", contrastRatio(textCol, bg) >= 7.0)

        // Dual-ring focus halo contrast >= 4.06 across full luminance range L in [0..1]
        val outer = Color(0xFF030509)
        val inner = Color(0xFFDCE8F8)
        for (i in 0..100) {
            val l = i / 100.0
            val lOut = luminance(outer)
            val lIn = luminance(inner)
            val crOut = (maxOf(l, lOut) + 0.05) / (minOf(l, lOut) + 0.05)
            val crIn = (maxOf(l, lIn) + 0.05) / (minOf(l, lIn) + 0.05)
            assertTrue("Dual-ring focus CR at L=$l must be >= 4.06", maxOf(crOut, crIn) >= 4.06)
        }
        val chromeSrc = readMainSource("tools/hulauncher/ui/components/CommonChrome.kt")
        assertTrue("ShapePressIndicationNode must draw dual focus strokes (0xFF030509 + 0xFFDCE8F8)", chromeSrc.contains("4.dp") && chromeSrc.contains("2.dp") && chromeSrc.contains("0xFF030509") && chromeSrc.contains("0xFFDCE8F8"))

        val rootSrc = readMainSource("tools/hulauncher/LacettiRoot.kt")
        assertFalse("LacettiRoot must replace raw BasicText Drive-Lock notice with LacettiText/DriveLockNoticePill", rootSrc.contains("BasicText("))
        assertTrue("LacettiRoot must pass forceDarkSurface = nightHighwayOpen to bottom notices", rootSrc.contains("forceDarkSurface = nightHighwayOpen"))

        val alertSrc = readMainSource("tools/hulauncher/ui/components/EngineAlertBanner.kt")
        assertTrue("EmergencyAlertBanner critical title must be 18.sp and hint 13.5.sp", alertSrc.contains("fontSize = 18.sp") && alertSrc.contains("fontSize = 13.5.sp"))

        val dtcSrc = readMainSource("tools/hulauncher/ui/sheets/ObdDtcAndFuelSheet.kt")
        assertTrue("Night CRITICAL DTC badge must use solid Color(0xFF3A1219)", dtcSrc.contains("Color(0xFF3A1219)"))
        val wxSrc = readMainSource("tools/hulauncher/ui/sheets/WeatherForecastSheet.kt")
        assertTrue("Night HIGH Гололёд badge must use solid Color(0xFF3A1219) and 12.sp", wxSrc.contains("Color(0xFF3A1219)") && wxSrc.contains("12.sp"))
        assertTrue("WeatherForecastSheet disabled refresh must use textMuted", wxSrc.contains("palette.textMuted"))

        val audioSrc = readMainSource("tools/hulauncher/ui/sheets/PreferredAppsAndAudioSheet.kt")
        assertTrue("PreferredAppsAndAudioSheet volume bar must use interactiveControlBorder and accentText fill", audioSrc.contains("interactiveControlBorder") && audioSrc.contains("palette.accentText"))
    }
}
