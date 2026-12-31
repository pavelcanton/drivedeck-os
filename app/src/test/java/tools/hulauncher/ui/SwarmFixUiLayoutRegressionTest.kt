package tools.hulauncher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.ObdGaugeTier
import tools.hulauncher.ui.components.RadioCardTier
import tools.hulauncher.ui.components.SpeedoTier
import tools.hulauncher.ui.components.TripCardTier
import tools.hulauncher.ui.components.WeatherCardTier
import tools.hulauncher.ui.components.computeEditBarMetrics
import tools.hulauncher.ui.components.hasTripHeaderHitboxOverlap
import tools.hulauncher.ui.components.resolveEffectiveTripHeaderHitSpec
import tools.hulauncher.ui.components.resolveObdTileTextSpec
import tools.hulauncher.ui.components.resolveRadioVerticalLayout
import tools.hulauncher.ui.components.resolveSpeedoFontSizesSp
import tools.hulauncher.ui.components.resolveTripHeaderChipLayout
import tools.hulauncher.ui.components.resolveTripResponsiveMetrics
import tools.hulauncher.ui.components.resolveWeatherTextSpec
import tools.hulauncher.ui.components.shouldContinueMediaProgressTick
import tools.hulauncher.ui.components.shouldShowMediaFmChip
import tools.hulauncher.ui.components.shouldShowWeatherStatusBadge
import tools.hulauncher.ui.map.shouldShowIdleHomePill
import tools.hulauncher.ui.map.shouldShowMapSpeedBadge
import tools.hulauncher.ui.screens.resolveAmbientHeaderMetrics
import tools.hulauncher.ui.screens.resolveSharedHeaderObdFontSp
import tools.hulauncher.ui.screens.resolveTeyesRailFontSizesSp
import tools.hulauncher.ui.theme.CockpitMetrics
import java.io.File

/**
 * Pure-JVM layout geometry, overlap ("наплывы"), touch-target, lifecycle, and lint regression
 * suite for all 11 DriveDeck OS v3.0.4 visual & UI fixes verified on 1280×720 @ 213 dpi.
 */
class SwarmFixUiLayoutRegressionTest {

    private fun resolveMainSrcRoot(): File =
        listOf(
            File("src/main/java/tools/hulauncher"),
            File("app/src/main/java/tools/hulauncher")
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from ${File(".").absolutePath}")

    private fun readMain(relPath: String): String =
        File(resolveMainSrcRoot(), relPath).readText()

    // =========================================================================
    // 1. MediaProgressLeaf lifecycle-gating, end-of-track stop & 10-widget FM chip
    // =========================================================================

    @Test
    fun fix01_mediaProgressStopsAtDurationGatesLifecycleAndHidesFmOnNarrowSlots() {
        // Not playing or non-positive duration -> never ticks
        assertFalse(shouldContinueMediaProgressTick(10_000L, 180_000L, 1_000L, 1f, isPlaying = false, nowMonoMs = 2_000L))
        assertFalse(shouldContinueMediaProgressTick(0L, 0L, 1_000L, 1f, isPlaying = true, nowMonoMs = 2_000L))
        assertFalse(shouldContinueMediaProgressTick(0L, -100L, 1_000L, 1f, isPlaying = true, nowMonoMs = 2_000L))

        // Active playback before track end -> continues
        assertTrue(shouldContinueMediaProgressTick(60_000L, 180_000L, 10_000L, 1f, isPlaying = true, nowMonoMs = 70_000L))

        // Playback reaching or exceeding durationMs (including 1.5x speed) -> stops loop
        assertFalse(shouldContinueMediaProgressTick(60_000L, 180_000L, 10_000L, 1f, isPlaying = true, nowMonoMs = 130_000L))
        assertFalse(shouldContinueMediaProgressTick(60_000L, 180_000L, 10_000L, 1.5f, isPlaying = true, nowMonoMs = 95_000L))

        // 10-widget narrow S slot (~134dp) suppresses 3rd FM pill even when showFmToggle = true
        assertFalse(shouldShowMediaFmChip(134f, showFmToggle = true, narrow = true))
        assertFalse(shouldShowMediaFmChip(189.9f, showFmToggle = true, narrow = false))
        assertTrue(shouldShowMediaFmChip(190f, showFmToggle = true, narrow = true))
        assertFalse(shouldShowMediaFmChip(220f, showFmToggle = false, narrow = true))
        assertTrue(shouldShowMediaFmChip(300f, showFmToggle = false, narrow = false))
        assertTrue(shouldShowMediaFmChip(Float.NaN, showFmToggle = true, narrow = true))
        assertTrue(shouldShowMediaFmChip(-10f, showFmToggle = true, narrow = true))

        val mediaSrc = readMain("ui/components/MediaAndRadioCards.kt")
        val progressBody = mediaSrc.substringAfter("private fun MediaProgressLeaf(")
        assertTrue("MediaProgressLeaf must use repeatOnLifecycle(Lifecycle.State.STARTED)", progressBody.contains("repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue("MediaProgressLeaf must stop ticking at durationMs", progressBody.contains("shouldContinueMediaProgressTick("))
        assertTrue("BigMediaCard must clamp artistMaxLines=1 at fontScale >= 1.25f", mediaSrc.contains("fontScale < 1.25f"))
    }

    // =========================================================================
    // 2. VOLUME_ON arc disconnect & AudioMuteHeaderChipLeaf horizontal centering
    // =========================================================================

    @Test
    fun fix02_volumeOnArcUsesForceMoveToAndAudioMuteCentersUnmutedIcon() {
        val iconsSrc = readMain("ui/components/CockpitIcons.kt")
        val volSlice = iconsSrc.substringAfter("CockpitIcon.VOLUME_ON ->").substringBefore("CockpitIcon.VOLUME_MUTE ->")
        assertFalse("VOLUME_ON arcTo must never use forceMoveTo = false (causes diagonal chord)", volSlice.contains(", false)"))
        assertTrue("VOLUME_ON must use forceMoveTo = true on both sound-wave arcs", volSlice.split(", true)").size >= 3)

        val noticeSrc = readMain("ui/sheets/CockpitNoticePill.kt")
        val muteSlice = noticeSrc.substringAfter("fun AudioMuteHeaderChipLeaf(")
        assertTrue(
            "AudioMuteHeaderChipLeaf must center unmuted icon horizontally inside 48dp chip",
            muteSlice.contains("Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)")
        )
        // DriveLockNoticePill ModifierParameter lint fix: modifier precedes forceDarkSurface
        val driveLockSig = noticeSrc.substringAfter("internal fun DriveLockNoticePill(").substringBefore(") {")
        assertTrue(
            "DriveLockNoticePill modifier must be first optional parameter",
            driveLockSig.indexOf("modifier: Modifier = Modifier") < driveLockSig.indexOf("forceDarkSurface: Boolean = false")
        )
    }

    // =========================================================================
    // 3 & 4. WeatherWidget & SpeedometerWidget fontScale scaling + ice header + lint
    // =========================================================================

    @Test
    fun fix03_and_fix04_weatherAndSpeedometerScaleCleanlyAcross10x13x15xWithoutClippingOrCollisions() {
        // Speedometer: inner dial clearance across all tiers and fontScale 0.85..2.0 + non-finite guards
        val speedoTiers = listOf(
            SpeedoTier.fromDp(100f, 98f),   // veryCompact
            SpeedoTier.fromDp(223f, 133.6f), // Ambient compact
            SpeedoTier.fromDp(320f, 190f)   // standard
        )
        for (tier in speedoTiers) {
            for (fs in listOf(Float.NaN, -1f, 0f, 0.85f, 1.0f, 1.05f, 1.3f, 1.5f, 2.0f)) {
                val (spd, unit, sub) = resolveSpeedoFontSizesSp(tier, fs)
                val effFs = if (fs.isFinite() && fs > 0f) fs.coerceIn(0.85f, 2f) else 1f
                if (tier.compact && !tier.veryCompact && effFs in 1.0f..1.5f) {
                    val estStackDp = (spd + unit + sub) * 1.20f * effFs
                    assertTrue("Ambient Speedometer 3-line stack ($estStackDp dp) must clear inner dial at fs=$fs", estStackDp <= 78f)
                }
                assertTrue(spd >= 19f && unit >= 7.8f && sub >= 7.5f)
            }
        }

        // Weather: vertical & horizontal budgets on NightDrive (200.5x110.7) and Ambient (223x133.6) at 1.0/1.3/1.5
        val weatherCases = listOf(
            200.5f to 110.7f, // NightDrive
            223.0f to 133.6f, // Ambient
            135.0f to 84.0f,  // ultraNarrow + veryCompact
            180.0f to 100.0f, // narrow + tight
            320.0f to 145.0f  // wide two-zone
        )
        for ((w, h) in weatherCases) {
            val tier = WeatherCardTier.fromDp(w, h)
            for (fs in listOf(Float.NaN, -2f, 0f, 1.0f, 1.15f, 1.2f, 1.3f, 1.5f)) {
                val spec = resolveWeatherTextSpec(tier, w, fs)
                assertTrue(spec.padDp >= 5f && spec.tempSp >= 16.5f && spec.iconDp >= 18f)
                assertTrue(spec.headerSp >= 8f && spec.condSp >= 8.5f && spec.detailSp >= 7.8f && spec.attrSp >= 6.8f)
                if (w == 200.5f && fs in listOf(1.0f, 1.3f, 1.5f)) {
                    val estH = spec.padDp * 2f + (spec.headerSp + spec.tempSp + spec.condSp + spec.detailSp + spec.attrSp) * 1.18f * fs
                    assertTrue("NightDrive Weather stack ($estH dp) must fit inside ${h}dp at fs=$fs", estH <= h + 2f)
                }
            }
        }
        // Non-finite width guard on resolveWeatherTextSpec
        val fallbackSpec = resolveWeatherTextSpec(WeatherCardTier.fromDp(220f, 120f), Float.NaN, 1.3f)
        assertTrue(fallbackSpec.compactIceLabel)

        // Black-ice header room: hide "Только что" on NightDrive (200.5dp) and Ambient (223dp) when ice active
        assertTrue(shouldShowWeatherStatusBadge(hasIceRisk = false, narrow = true, cardWidthDp = 160f, fontScale = 1.5f))
        assertFalse(shouldShowWeatherStatusBadge(hasIceRisk = true, narrow = true, cardWidthDp = 180f, fontScale = 1.0f))
        assertFalse(shouldShowWeatherStatusBadge(hasIceRisk = true, narrow = false, cardWidthDp = 200.5f, fontScale = 1.0f))
        assertFalse(shouldShowWeatherStatusBadge(hasIceRisk = true, narrow = false, cardWidthDp = 223f, fontScale = 1.0f))
        assertTrue(shouldShowWeatherStatusBadge(hasIceRisk = true, narrow = false, cardWidthDp = 300f, fontScale = 1.0f))
        assertFalse(shouldShowWeatherStatusBadge(hasIceRisk = true, narrow = false, cardWidthDp = 300f, fontScale = 1.3f))
        assertFalse(shouldShowWeatherStatusBadge(hasIceRisk = true, narrow = false, cardWidthDp = Float.NaN, fontScale = Float.NaN))

        val teleSrc = readMain("ui/components/TelemetryAndUtilityWidgets.kt")
        assertTrue("WeatherWidget must use mutableFloatStateOf(220f) (zero autoboxing)", teleSrc.contains("mutableFloatStateOf(220f)"))
        assertFalse("WeatherWidget must not use autoboxing mutableStateOf(220f)", teleSrc.contains("mutableStateOf(220f)"))
        assertFalse("WeatherWidget conditionRu must not mid-word wrap to 2 lines", teleSrc.contains("maxLines = if (tier.wideSplitBottom) 2 else 1"))
    }

    // =========================================================================
    // 5. TripComputerWidget post-responsive hitboxes, NightDrive gear hide & touch floors
    // =========================================================================

    @Test
    fun fix05_tripHeaderZeroPostResponsiveOverlapHidesGearOnNightDriveAndRaisesTouchFloors() {
        // Overlap detector directly exercises both true and false branches
        assertTrue(
            "Overlapping 26dp/28dp chips with 44dp/48dp hitboxes across 6dp gap MUST report overlap",
            hasTripHeaderHitboxOverlap(floatArrayOf(26f, 28f), floatArrayOf(44f, 48f), floatArrayOf(6f))
        )
        assertFalse(
            "Properly clamped chips across 6dp gap must report zero overlap",
            hasTripHeaderHitboxOverlap(floatArrayOf(26f, 28f), floatArrayOf(32f, 34f), floatArrayOf(6f))
        )

        // Night Drive 255dp hides gear so "ПОЕЗДКА" never truncates to "ПОЕ...", while 280dp keeps gear
        val nightBase = resolveTripHeaderChipLayout(255f, 118f, compact = false, veryCompact = false, ultraNarrow = false, showTripLegChip = true, showResetChip = true, showGearChip = true, showObdChip = true)
        assertFalse("255dp Night Drive header must hide gear chip", nightBase.showGearResolved)
        val wideBase = resolveTripHeaderChipLayout(280f, 120f, compact = false, veryCompact = false, ultraNarrow = false, showTripLegChip = true, showResetChip = true, showGearChip = true, showObdChip = true)
        assertTrue("280dp header must retain gear chip", wideBase.showGearResolved)

        // Exhaustive post-responsive sweep across widths, heights, fontScales, and all chip visibility modes
        for (w in listOf(180f, 215f, 240f, 255f, 270f, 280f, 340f)) {
            for (h in listOf(90f, 118f, 140f, 180f)) {
                val tier = TripCardTier.fromDp(w, h)
                for (fs in listOf(1.0f, 1.3f, 1.5f)) {
                    for ((showJ, showLeg, showRes) in listOf(
                        Triple(true, true, true),   // TRIP mode with journal
                        Triple(false, true, true),  // TRIP mode without journal
                        Triple(true, false, true),  // SERVICE mode with journal
                        Triple(true, false, false), // ODOMETER mode with journal
                        Triple(false, false, false) // minimal mode
                    )) {
                        for (showObd in listOf(true, false)) {
                            val base = resolveTripHeaderChipLayout(w, h, tier.compact, tier.veryCompact, tier.ultraNarrow, showLeg, showRes, true, showObd)
                            val resp = resolveTripResponsiveMetrics(w, h, fs, tier, showMidObdStrip = !showObd, baseHeaderGapDp = base.chipGapDp, baseHeaderMinHDp = base.chipMinHeightDp)
                            val eff = resolveEffectiveTripHeaderHitSpec(resp, base, showJ, showLeg, showRes, base.showGearResolved, showObd)
                            assertFalse(
                                "Post-responsive header overlap at ${w}x${h} fs=$fs j=$showJ leg=$showLeg res=$showRes obd=$showObd: $eff",
                                eff.hasHorizontalOverlap
                            )
                        }
                    }
                }
            }
        }

        // Default Night Drive 255x118 @ 1.0x achieves full >=44dp hitboxes across all visible header chips
        val ndTier = TripCardTier.fromDp(255f, 118f)
        val ndBase = resolveTripHeaderChipLayout(255f, 118f, ndTier.compact, ndTier.veryCompact, ndTier.ultraNarrow, true, true, true, true)
        val ndResp = resolveTripResponsiveMetrics(255f, 118f, 1.0f, ndTier, showMidObdStrip = false, baseHeaderGapDp = ndBase.chipGapDp, baseHeaderMinHDp = ndBase.chipMinHeightDp)
        val ndEff = resolveEffectiveTripHeaderHitSpec(ndResp, ndBase, showJournal = true, showTripLeg = true, showReset = true, showGear = ndBase.showGearResolved, showObd = true)
        assertTrue("NightDrive Журн. hit >= 44dp (got ${ndEff.journalHitWidthDp})", ndEff.journalHitWidthDp >= 44f)
        assertTrue("NightDrive Trip A/B hit >= 44dp (got ${ndEff.legHitWidthDp})", ndEff.legHitWidthDp >= 44f)
        assertTrue("NightDrive Reset hit >= 44dp (got ${ndEff.resetHitWidthDp})", ndEff.resetHitWidthDp >= 44f)
        assertTrue("NightDrive OBD hit >= 44dp (got ${ndEff.obdHitWidthDp})", ndEff.obdHitWidthDp >= 44f)
        assertFalse(ndEff.hasHorizontalOverlap)

        val tripBodiesSrc = readMain("ui/components/TripComputerBodies.kt")
        assertTrue("TripMetricCell must enforce >=44dp touch floor on non-veryCompact cards", tripBodiesSrc.contains("CockpitMetrics.COMPACT_TOUCH_MIN_DP"))
        val tripWidgetSrc = readMain("ui/components/TripComputerWidget.kt")
        assertTrue("ObdLiveStripLeaf must enforce 36..44dp heightIn floor", tripWidgetSrc.contains("val stripMinH = if (tier.largeObdStrip) CockpitMetrics.COMPACT_TOUCH_MIN_DP else 36.dp"))
    }

    // =========================================================================
    // 6. EngineBottomAlertToastsLeaf Day/Night forceDarkSurface contract
    // =========================================================================

    @Test
    fun fix06_engineBottomAlertToastsSupportsForceDarkSurfaceParameterWithModifierFirst() {
        val bannerSrc = readMain("ui/components/EngineAlertBanner.kt")
        val fnSig = bannerSrc.substringAfter("fun EngineBottomAlertToastsLeaf(").substringBefore(") {")
        assertTrue(
            "EngineBottomAlertToastsLeaf must declare modifier before forceDarkSurface",
            fnSig.indexOf("modifier: Modifier = Modifier") < fnSig.indexOf("forceDarkSurface: Boolean = true")
        )
        val fnBody = bannerSrc.substringAfter("fun EngineBottomAlertToastsLeaf(").substringBefore("@Composable")
        assertTrue("EngineBottomAlertToastsLeaf must forward forceDarkSurface to both toasts", fnBody.split("forceDarkSurface = forceDarkSurface").size >= 3)
    }

    // =========================================================================
    // 7. Map overlay simultaneous vertical stack + Idle Undo vs Дом collision
    // =========================================================================

    @Test
    fun fix07_mapSuppressesSpeedBadgeOnTightNavPanAndHidesHomeDuringUndo() {
        // Tier disabled -> always false
        assertFalse(shouldShowMapSpeedBadge(false, 400f, 10f, hasActiveNavOrRoute = false, fontScale = 1.0f))

        // NightDrive 215dp map: safe when idle & unpanned, suppressed when nav + pan lift would collide
        assertTrue(shouldShowMapSpeedBadge(true, 215f, 10f, hasActiveNavOrRoute = false, fontScale = 1.0f))
        assertFalse(shouldShowMapSpeedBadge(true, 215f, 58f, hasActiveNavOrRoute = true, fontScale = 1.0f))
        assertFalse(shouldShowMapSpeedBadge(true, 215f, 58f, hasActiveNavOrRoute = true, fontScale = 1.3f))

        // Spacious Ambient/Teyes 380dp map keeps badge even with nav + pan lift
        assertTrue(shouldShowMapSpeedBadge(true, 380f, 58f, hasActiveNavOrRoute = true, fontScale = 1.0f))
        assertTrue(shouldShowMapSpeedBadge(true, 380f, 58f, hasActiveNavOrRoute = true, fontScale = 1.3f))

        // Non-finite guards
        assertTrue(shouldShowMapSpeedBadge(true, Float.NaN, Float.NaN, hasActiveNavOrRoute = false, fontScale = Float.NaN))
        assertTrue(shouldShowMapSpeedBadge(true, -5f, -5f, hasActiveNavOrRoute = false, fontScale = 0f))

        // Idle Дом pill suppressed strictly while 5-second Вернуть undo pill is active
        assertTrue(shouldShowIdleHomePill(hasHomePlace = true, hasUndoClearRoute = false))
        assertFalse(shouldShowIdleHomePill(hasHomePlace = true, hasUndoClearRoute = true))
        assertFalse(shouldShowIdleHomePill(hasHomePlace = false, hasUndoClearRoute = false))
        assertFalse(shouldShowIdleHomePill(hasHomePlace = false, hasUndoClearRoute = true))

        val mapCtrlSrc = readMain("ui/map/MapOverlayControls.kt")
        assertTrue("MapOverlayControls must hide HomeRouteActionPill during RouteUndoPill via else-if", mapCtrlSrc.contains("} else if (hasHomePlace) {"))
        assertTrue("MapOverlayControls must support compactNavStack collapse on <190dp maps", mapCtrlSrc.contains("if (!compactNavStack)"))
        val activeBarSig = mapCtrlSrc.substringAfter("private fun MapActiveRouteBar(").substringBefore(") {")
        assertFalse("MapActiveRouteBar must not default preferredNavLabel before modifier", activeBarSig.contains("preferredNavLabel: String ="))
    }

    // =========================================================================
    // 8. ObdGaugesWidget 2x2 tile fontScale adaptation & lint fix
    // =========================================================================

    @Test
    fun fix08_obdGaugesScales2x2TilesAcross10x13x15xWithoutVerticalClipping() {
        // ObdGaugeTier fontScale-aware tightGrid & showBars
        assertTrue(ObdGaugeTier.fromDp(280f, 160f, fontScale = 1.3f).tightGrid)
        assertFalse(ObdGaugeTier.fromDp(280f, 160f, fontScale = 1.0f).tightGrid)
        assertFalse(ObdGaugeTier.fromDp(340f, 185f, fontScale = 1.3f).showBars)
        assertTrue(ObdGaugeTier.fromDp(340f, 185f, fontScale = 1.0f).showBars)
        assertFalse(ObdGaugeTier.fromDp(280f, 160f, fontScale = Float.NaN).tightGrid)
        assertFalse(ObdGaugeTier.fromDp(280f, 160f, fontScale = -1f).tightGrid)

        val tiers = listOf(
            ObdGaugeTier.fromDp(340f, 190f, 1.0f), // wide
            ObdGaugeTier.fromDp(210f, 150f, 1.0f), // narrowTiles + tightGrid
            ObdGaugeTier.fromDp(260f, 130f, 1.0f), // tightGrid
            ObdGaugeTier.fromDp(280f, 160f, 1.0f)  // standard medium
        )
        for (tier in tiers) {
            for (len in listOf(4, 8, 9, 10)) {
                for (fs in listOf(Float.NaN, 0f, 1.0f, 1.25f, 1.3f, 1.5f)) {
                    val spec = resolveObdTileTextSpec(tier, len, fs)
                    val effFs = if (fs.isFinite() && fs > 0f) fs.coerceIn(0.85f, 2f) else 1f
                    assertTrue(spec.valueSp >= 11.5f && spec.labelSp >= 7.8f && spec.tagSp >= 7.5f)
                    if (!tier.wide && effFs in 1.0f..1.5f) {
                        val tileEstH = spec.vPadDp * 2f + (spec.labelSp * 1.25f + spec.valueSp * 1.20f) * effFs
                        assertTrue("2x2 OBD tile ($tileEstH dp) must fit 50dp row at fs=$fs ($spec)", tileEstH <= 50f)
                    }
                }
            }
        }
        val obdSrc = readMain("ui/components/ObdGaugesWidget.kt")
        val discSig = obdSrc.substringAfter("private fun ObdDisconnectedBody(").substringBefore(") {")
        assertFalse("ObdDisconnectedBody must not default onOpenBluetoothSettings before modifier", discSig.contains("onOpenBluetoothSettings: (() -> Unit)? = null"))
    }

    // =========================================================================
    // 9. AmbientHorizonScreen & DashboardModels header fit at fontScale 1.3/1.5
    // =========================================================================

    @Test
    fun fix09_ambientHeaderAndSharedObdChipFit933DpBudgetAtFontScale13And15() {
        val m10 = resolveAmbientHeaderMetrics(1.0f)
        assertEquals(42f, m10.clockSp, 0.01f)
        assertFalse(m10.compactChipLabels)
        assertEquals(42f, resolveAmbientHeaderMetrics(Float.NaN).clockSp, 0.01f)
        assertEquals(42f, resolveAmbientHeaderMetrics(-1f).clockSp, 0.01f)
        assertEquals(42f, resolveAmbientHeaderMetrics(1.15f).clockSp, 0.01f)

        val m12 = resolveAmbientHeaderMetrics(1.2f)
        assertFalse(m12.compactChipLabels)
        assertTrue(m12.clockSp < 42f)

        for (fs in listOf(1.3f, 1.5f)) {
            val m = resolveAmbientHeaderMetrics(fs)
            assertTrue("fontScale=$fs must enable compact header chip labels", m.compactChipLabels)
            assertTrue("clockSp * fs (${m.clockSp * fs}) must stay <= 50dp at fs=$fs", m.clockSp * fs <= 50f)
            val obdSp = resolveSharedHeaderObdFontSp(15.5f, fs)
            assertTrue("Shared OBD valueSp * fs (${obdSp * fs}) must stay <= 20dp at fs=$fs", obdSp * fs <= 20f)
        }
        assertEquals(15.5f, resolveSharedHeaderObdFontSp(15.5f, 1.0f), 0.01f)
        assertEquals(15.5f, resolveSharedHeaderObdFontSp(15.5f, Float.NaN), 0.01f)
        assertEquals(15.5f, resolveSharedHeaderObdFontSp(15.5f, 0f), 0.01f)
    }

    // =========================================================================
    // 10. EditableWidgetFrame masking height, 223dp "Скорость" title fit & >=44dp chips
    // =========================================================================

    @Test
    fun fix10_editableWidgetFrameMasksTallPillsAndFitsSpeedometerTitleAt223Dp() {
        // Full-height Map cards (>=200dp) use 66dp header to completely mask 8dp+58dp active-route bar
        val mapEdit = computeEditBarMetrics(360f, 370f, hasExtras = false, hasTwoExtras = false)
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, mapEdit.layout)
        assertEquals(66f, mapEdit.headerHeightDp, 0.01f)
        assertTrue(mapEdit.hideHitWidthDp >= CockpitMetrics.COMPACT_TOUCH_MIN_DP.value)
        assertTrue(mapEdit.moveHitWidthDp >= CockpitMetrics.COMPACT_TOUCH_MIN_DP.value)
        assertFalse(mapEdit.hideOverlapsMove)
        assertFalse(mapEdit.moveChipsOverlap)

        // Tall 160..199dp cards (Media) keep 56dp header masking 44dp top pills
        val mediaEdit = computeEditBarMetrics(360f, 180f, hasExtras = false, hasTwoExtras = false)
        assertEquals(56f, mediaEdit.headerHeightDp, 0.01f)

        // Medium-short cards (110..159dp: Weather, Speedometer, NightDrive Media/Radio) use 36dp header
        val speedoEdit = computeEditBarMetrics(223f, 133.6f, hasExtras = false, hasTwoExtras = false)
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, speedoEdit.layout)
        assertEquals(36f, speedoEdit.headerHeightDp, 0.01f)
        assertEquals(32f, speedoEdit.hideChipWidthDp, 0.01f)
        assertEquals(38f, speedoEdit.chipWidthDp, 0.01f)
        assertEquals(6f, speedoEdit.chipGapDp, 0.01f)
        assertTrue("223dp Speedometer moveHitWidthDp >= 44dp", speedoEdit.moveHitWidthDp >= 44f)
        assertTrue("223dp Speedometer hideHitWidthDp >= 44dp", speedoEdit.hideHitWidthDp >= 44f)
        assertFalse(speedoEdit.hideOverlapsMove)
        assertFalse(speedoEdit.moveChipsOverlap)
        val innerW = 223f - 3f - speedoEdit.hPadDp * 2f
        val titleFreeW = innerW - speedoEdit.hideChipWidthDp - speedoEdit.chipWidthDp * 3f - speedoEdit.chipGapDp * 2f
        assertTrue("223dp Speedometer must leave >= 52dp for 'Скорость' title (got $titleFreeW)", titleFreeW >= 52f)

        // Short <110dp card keeps 32dp header with zero vertical overlap even with extras
        val shortEdit = computeEditBarMetrics(230f, 100f, hasExtras = true, hasTwoExtras = false)
        assertEquals(32f, shortEdit.headerHeightDp, 0.01f)
        assertFalse(shortEdit.hideOverlapsExtra)
        assertFalse(shortEdit.extraOverlapsMove)
    }

    // =========================================================================
    // 11. Polish nits: Radio 1.5x, Teyes rail, conditional sheet scrollbar gutter,
    //     Customizer CUSTOM_HUE pill, and zero Compose ModifierParameter warnings
    // =========================================================================

    @Test
    fun fix11_radio15xTeyesRailConditionalScrollGutterCustomizerPillAndLintFixes() {
        // Radio 1.5x fontScale tightening across all height & width tiers
        for ((w, h) in listOf(130f to 74f, 130f to 102f, 220f to 118f, 280f to 152f, 300f to 162f, 360f to 180f)) {
            val tier = RadioCardTier.fromDp(w, h)
            val v10 = resolveRadioVerticalLayout(tier, 1.0f)
            val v15 = resolveRadioVerticalLayout(tier, 1.5f)
            assertTrue("Radio freqSp must scale down or stay bounded at 1.5x for $tier", v15.freqSp <= v10.freqSp)
        }

        // Teyes rail clock & tile font scaling
        assertEquals(15.5f to 10f, resolveTeyesRailFontSizesSp(1.0f))
        assertEquals(15.5f to 10f, resolveTeyesRailFontSizesSp(Float.NaN))
        assertEquals(15.5f to 10f, resolveTeyesRailFontSizesSp(0f))
        assertEquals(13f to 9f, resolveTeyesRailFontSizesSp(1.3f))
        assertEquals(11.5f to 8.2f, resolveTeyesRailFontSizesSp(1.5f))

        val teyesSrc = readMain("ui/screens/TeyesCockpitScreen.kt")
        val obdRailSig = teyesSrc.substringAfter("private fun TeyesObdRailTileLeaf(").substringBefore(") {")
        assertTrue(
            "TeyesObdRailTileLeaf modifier must precede onLongClick default",
            obdRailSig.indexOf("modifier: Modifier = Modifier") < obdRailSig.indexOf("onLongClick: () -> Unit = {}")
        )
        assertTrue("RailTile must pad horizontally inside 74dp rail", teyesSrc.substringAfter("private fun RailTile(").contains(".padding(horizontal = 4.dp)"))

        // Conditional scrollbar gutter on scrollable sheets/overlays
        for (rel in listOf(
            "ui/screens/SavedPlacesOverlay.kt",
            "ui/screens/CustomizerSheet.kt",
            "ui/sheets/ObdDtcAndFuelSheet.kt",
            "ui/sheets/HealthDiagnosticsSheet.kt",
            "ui/sheets/PreferredAppsAndAudioSheet.kt",
            "ui/sheets/TripHistorySheet.kt",
            "ui/sheets/WeatherForecastSheet.kt"
        )) {
            val src = readMain(rel)
            assertTrue("$rel must gate end=6.dp gutter on isValidScrollMaxValue", src.contains("isValidScrollMaxValue("))
        }

        // CustomizerSheet CUSTOM_HUE compact label at fontScale >= 1.25f
        val custSrc = readMain("ui/screens/CustomizerSheet.kt")
        assertTrue("CustomizerSheet must shorten CUSTOM_HUE pill at large fontScale", custSrc.contains("\"Свой цвет\""))

        // ObdDtcAndFuelSheet ModifierParameter lint fixes
        val dtcSrc = readMain("ui/sheets/ObdDtcAndFuelSheet.kt")
        val dtcTabSig = dtcSrc.substringAfter("private fun DtcReadOnlyTab(").substringBefore(") {")
        val fuelTabSig = dtcSrc.substringAfter("private fun FuelEconomyTab(").substringBefore(") {")
        assertFalse("DtcReadOnlyTab must not default onOpenBluetoothSettings before modifier", dtcTabSig.contains("onOpenBluetoothSettings: () -> Unit = {}"))
        assertFalse("FuelEconomyTab must not default onDriveLockBlocked before modifier", fuelTabSig.contains("onDriveLockBlocked: () -> Unit = {}"))
    }
}
