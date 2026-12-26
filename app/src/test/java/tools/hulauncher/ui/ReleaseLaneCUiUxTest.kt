package tools.hulauncher.ui

import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.HealthDiagnosticsInput
import tools.hulauncher.automotive.HealthStatus
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import tools.hulauncher.automotive.SubsystemHealthDiagnostics
import tools.hulauncher.automotive.WeatherCacheAgeBucket
import tools.hulauncher.automotive.WeatherForecastModel
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.resolveMusicLaunchFallback
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.EditBarLayout
import tools.hulauncher.ui.components.MediaCardTier
import tools.hulauncher.ui.components.QuickActionsTier
import tools.hulauncher.ui.components.RadioCardTier
import tools.hulauncher.ui.components.TripCardTier
import tools.hulauncher.ui.components.WeatherCardTier
import tools.hulauncher.ui.components.computeEditBarMetrics
import tools.hulauncher.ui.components.resolveEditBarLayout
import tools.hulauncher.ui.components.resolveMediaArtistDisplay
import tools.hulauncher.ui.components.resolveMediaVerticalLayout
import tools.hulauncher.ui.components.resolveRadioVerticalLayout
import tools.hulauncher.ui.components.resolveResetHoldDurationMs
import tools.hulauncher.ui.components.resolveTripResponsiveMetrics
import tools.hulauncher.ui.components.resolveWeatherAttributionVisibleText
import tools.hulauncher.ui.map.RouteHeaderSlice
import tools.hulauncher.ui.map.formatRouteArrivalClockRu
import tools.hulauncher.ui.map.toHeaderSlice
import tools.hulauncher.ui.screens.observePackageIcon
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.sheets.computeHealthSheetRowsTotalHeightDp
import tools.hulauncher.ui.sheets.resolveBottomNoticePaddingDp
import tools.hulauncher.ui.sheets.resolveDtcEmptyMessage
import tools.hulauncher.ui.sheets.resolveHealthDiagnosticsInput
import tools.hulauncher.ui.sheets.resolveHealthRowRecoveryCtaLabel
import tools.hulauncher.ui.sheets.shouldUseCompactHealthRowFit
import tools.hulauncher.ui.theme.CockpitMetrics
import tools.hulauncher.ui.theme.NAVBAR_SAFE_BOTTOM_DP
import tools.hulauncher.ui.theme.alignWeatherSheetNowEpochMs
import tools.hulauncher.ui.theme.resolveWeatherCacheNowEpochMs
import java.io.File
import java.time.ZoneOffset

/**
 * Release Lane C comprehensive verification suite covering all 11 P1 defects and 7 Quick Wins:
 * BUG-003, BUG-005, TEST-001/PERF-004, UX-001, UX-QW-04, UX-002, UX-QW-02, UX-003, UX-004,
 * UX-QW-03, UX-QW-05, FEAT-QW-03, FEAT-QW-04, PERF-001, PERF-002, LEGAL-002.
 */
class ReleaseLaneCUiUxTest {

    private fun resolveAppDir(): File {
        val direct = File("app/src/main")
        if (direct.isDirectory) return File("app")
        val nested = File("src/main")
        if (nested.isDirectory) return File(".")
        error("Cannot resolve app directory from ${File(".").absolutePath}")
    }

    private fun readMain(relPath: String): String =
        File(resolveAppDir(), "src/main/java/tools/hulauncher/$relPath").readText()

    private fun stripComments(src: String): String =
        src.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }

    // =========================================================================
    // 1. BUG-003: Sub-minute weather cache-age fix + backward clock-skew safety
    // =========================================================================

    @Test
    fun bug003_weatherCacheNowEpochMsEliminatesSubMinuteFalseStaleWhileGuardingFutureSkew() {
        val minuteEpoch = 29_980_000L // exact minute boundary
        val minuteStartMs = minuteEpoch * 60_000L

        // Fresh fetch 35.5s into the current minute must resolve as FRESH, never STALE
        val freshUpdatedMs = minuteStartMs + 35_500L
        val resolvedNow = resolveWeatherCacheNowEpochMs(minuteEpoch, freshUpdatedMs, wallNowMs = minuteStartMs + 36_000L)
        assertEquals(WeatherCacheAgeBucket.FRESH, WeatherForecastModel.resolveCacheAgeBucket(freshUpdatedMs, resolvedNow, isRefreshing = false))

        // Even when wallNowMs is simulated at minuteStartMs (pure tick-only path), same-minute fetch is FRESH
        val tickAlignedNow = resolveWeatherCacheNowEpochMs(minuteEpoch, freshUpdatedMs, wallNowMs = minuteStartMs)
        assertEquals(WeatherCacheAgeBucket.FRESH, WeatherForecastModel.resolveCacheAgeBucket(freshUpdatedMs, tickAlignedNow, isRefreshing = false))

        // Sheet alignment helper handles minute-floored nowEpochMs for same-minute updatedAtMs
        val sheetNow = alignWeatherSheetNowEpochMs(minuteStartMs, minuteStartMs + 59_999L)
        assertEquals(WeatherCacheAgeBucket.FRESH, WeatherForecastModel.resolveCacheAgeBucket(minuteStartMs + 59_999L, sheetNow, isRefreshing = false))

        // Backward wall-clock skew protection MUST remain intact when updatedAtMs is in a future minute (>= 60s ahead)
        val futureUpdatedMs = minuteStartMs + 60_001L
        val skewedWidgetNow = resolveWeatherCacheNowEpochMs(minuteEpoch, futureUpdatedMs, wallNowMs = minuteStartMs + 5_000L)
        assertEquals(WeatherCacheAgeBucket.STALE, WeatherForecastModel.resolveCacheAgeBucket(futureUpdatedMs, skewedWidgetNow, isRefreshing = false))
        val skewedSheetNow = alignWeatherSheetNowEpochMs(minuteStartMs, futureUpdatedMs)
        assertEquals(WeatherCacheAgeBucket.STALE, WeatherForecastModel.resolveCacheAgeBucket(futureUpdatedMs, skewedSheetNow, isRefreshing = false))
    }

    // =========================================================================
    // 2. BUG-005: API 31+ BLUETOOTH_CONNECT denied state never shadowed
    // =========================================================================

    @Test
    fun bug005_obdPermissionDeniedSurfacedInHealthDiagnosticsAndDtcSheetWhenRuntimeDisabled() {
        val runtimeDisabledObd = ObdLiveState(enabled = false, status = ObdConnectionStatus.DISABLED)
        val input = resolveHealthDiagnosticsInput(
            telemetry = TelemetryState(),
            obd = runtimeDisabledObd,
            obdPrefEnabled = true,
            obdPermissionDenied = true,
            tileStatus = TileEngineStatus(),
            media = MediaState(),
            fmRadioAvailable = true,
            audioState = AudioVolumeState(8, 15, false, 8, 50),
            hasLocationPermission = true,
            isLowRamDevice = false,
            backupExists = true,
            prefsHealthy = true
        )
        assertTrue("obdEnabled must reflect prefs.obdLiveEnabled=true", input.obdEnabled)
        assertTrue("obdPermissionDenied must remain true when prefs.obdLiveEnabled=true", input.obdPermissionDenied)
        assertFalse(input.obdConnected)

        val rows = SubsystemHealthDiagnostics.evaluate(input)
        val obdRow = rows.first { it.id == "obd" }
        assertEquals(HealthStatus.WARN, obdRow.status)
        assertEquals(
            "Разрешить BT",
            resolveHealthRowRecoveryCtaLabel("obd", input, hasOpenBt = true, hasRequestObdPerm = true, hasOpenNotif = true, hasOpenLocation = true)
        )

        val dtcMsg = resolveDtcEmptyMessage(runtimeDisabledObd, obdPermissionDenied = true, obdPrefEnabled = true)
        assertTrue("DTC empty message must surface Bluetooth denied guidance, got: $dtcMsg", dtcMsg.contains("Разрешить BT"))

        // Verify Tier2SheetHost uses resolveHealthDiagnosticsInput with prefs.obdLiveEnabled
        val hostSrc = stripComments(readMain("ui/sheets/Tier2SheetHost.kt"))
        assertTrue(hostSrc.contains("obdPrefEnabled = prefs.obdLiveEnabled"))
        assertTrue(hostSrc.contains("obdPermissionDenied = obdPermissionDenied"))
    }

    // =========================================================================
    // 3. UX-001 & UX-QW-04: Focusability, non-checkable momentary map pills,
    //    >=44dp touch targets, TalkBack/D-Pad focus rings
    // =========================================================================

    @Test
    fun ux001_and_uxQw04_compactHitboxFocusableMomentaryPillsAnd44dpTargetsAndFocusRings() {
        val chromeSrc = stripComments(readMain("ui/components/CommonChrome.kt"))
        val hitboxIdx = chromeSrc.indexOf("internal fun CompactTouchHitbox(")
        assertTrue(hitboxIdx > 0)
        val hitboxEnd = chromeSrc.indexOf("internal fun resolveAccentSheenStops(", hitboxIdx)
        val hitboxBody = chromeSrc.substring(hitboxIdx, hitboxEnd)
        assertTrue("CompactTouchHitbox outer Layout must be D-pad/TAB focusable", hitboxBody.contains(".focusable(enabled = enabled, interactionSource = interactionSource)"))
        assertTrue("CompactTouchHitbox outer Layout must handle D-pad/Enter key activation", hitboxBody.contains(".onKeyEvent {"))
        assertTrue("CompactTouchHitbox inner Spacer must disable duplicate focus stops", hitboxBody.contains("focusProperties { canFocus = false }"))

        // Momentary map buttons must NOT pass selected=false/true; only 3D/2D passes selectedState = is3D
        val mapCtrlSrc = stripComments(readMain("ui/map/MapOverlayControls.kt"))
        assertTrue(mapCtrlSrc.contains("selectedState: Boolean? = null"))
        assertTrue(mapCtrlSrc.contains("selected = selectedState"))
        assertTrue(mapCtrlSrc.contains("selectedState = is3D"))

        // Edit header tightTitle branch must maintain >=44dp hitboxes with zero overlap
        val tightBar = computeEditBarMetrics(250f, 160f, hasExtras = false, hasTwoExtras = false)
        assertTrue("tightTitle moveHitWidthDp (${tightBar.moveHitWidthDp}) must be >= 44dp", tightBar.moveHitWidthDp >= 44f)
        assertFalse("tightTitle move chips must NOT overlap", tightBar.moveChipsOverlap)
        assertEquals(EditBarLayout.HEADER_WITH_TITLE, resolveEditBarLayout(250f, 160f))

        // Media SourcePillChip must guarantee >=44dp minWidth and minHeight
        val mediaSrc = stripComments(readMain("ui/components/MediaAndRadioCards.kt"))
        val sourceIdx = mediaSrc.indexOf("private fun SourcePillChip(")
        assertTrue(sourceIdx > 0)
        val sourceBody = mediaSrc.substring(sourceIdx, minOf(mediaSrc.length, sourceIdx + 1200))
        assertTrue("SourcePillChip must enforce >=44dp minWidth", sourceBody.contains("minWidth = CockpitMetrics.COMPACT_TOUCH_MIN_DP"))
        assertTrue("SourcePillChip must enforce >=44dp minHeight", sourceBody.contains("minHeight = CockpitMetrics.COMPACT_TOUCH_MIN_DP"))

        // NightHighwayOverlay & ColorWheelPicker must implement D-Pad focus rings without FBO or press flash
        val nightSrc = stripComments(readMain("ui/screens/NightHighwayOverlay.kt"))
        assertTrue(nightSrc.contains("collectIsFocusedAsState"))
        assertTrue(nightSrc.contains("Role.Button"))
        assertTrue(nightSrc.contains("mergeDescendants = true"))
        val wheelSrc = stripComments(readMain("ui/components/ColorWheelPicker.kt"))
        assertTrue(wheelSrc.contains("collectIsFocusedAsState"))
        assertTrue(wheelSrc.contains("focusable(interactionSource ="))
    }

    // =========================================================================
    // 4. UX-002 & UX-QW-02: Trip responsive metrics, QuickActions 1.3x,
    //    Weather CC BY 4.0, Speedometer arc, Night Drive 56/44, Media & MIL
    // =========================================================================

    @Test
    fun ux002_and_uxQw02_tripQuickActionsWeatherSpeedoMediaAndMilPolish() {
        // Night Drive 255x118..136dp Trip card at 1.0x and 1.3x must use compact header, compact undo, and never overflow
        for (hDp in listOf(104f, 118f, 126f, 136f)) {
            for (fs in listOf(1.0f, 1.3f)) {
                val tier = TripCardTier.fromDp(255f, hDp)
                val m = resolveTripResponsiveMetrics(255f, hDp, fs, tier, showMidObdStrip = false, baseHeaderGapDp = 10f, baseHeaderMinHDp = 32f)
                assertTrue("255dp card must enable compactHeader", m.compactHeader)
                assertTrue("255dp card must use iconOnly Undo chip", m.compactUndoIconOnly)
                assertTrue("valueSp*fontScale must stay bounded at fs=$fs: ${m.valueSp * fs}", m.valueSp * fs <= 18.6f)
                val bodyHeight = m.padDp * 2f + m.headerChipMinHeightDp + (m.valueSp + 11f) * 1.35f * fs +
                    if (m.showModeBarEffective) m.modePillMinHeightDp + 6f else 0f
                if (m.showModeBarEffective) {
                    assertTrue("Mode bar must only appear when vertical fit holds ($bodyHeight <= $hDp)", bodyHeight <= hDp + 0.5f)
                }
            }
        }

        // QuickActionsWidget must enter ultraSlim at 72dp height under fontScale=1.3 so subtitles never clip to 8px
        val qa10 = QuickActionsTier.fromDp(520f, 72f, fontScale = 1.0f)
        val qa13 = QuickActionsTier.fromDp(520f, 72f, fontScale = 1.3f)
        assertFalse("72dp at 1.0x fits regular strip", qa10.ultraSlim)
        assertTrue("72dp at 1.3x must enter ultraSlim to avoid 8px clipped subtitles", qa13.ultraSlim)

        // Weather CC BY 4.0 attribution must use compact form when fontScale=1.3 on narrow/Night Drive widths
        val narrowWeatherTier = WeatherCardTier.fromDp(200f, 120f)
        val attr13 = resolveWeatherAttributionVisibleText(narrowWeatherTier, cardWidthDp = 200f, fontScale = 1.3f)
        assertEquals("Open-Meteo (CC BY 4.0)", attr13)

        // Night Drive 56/44 Trip/Weather split
        val nightDriveSrc = stripComments(readMain("ui/screens/NightDriveScreen.kt"))
        assertTrue(nightDriveSrc.contains("0.56f") && nightDriveSrc.contains("0.44f"))

        // Low-RAM calm idle Media copy + music fallback to AUDIO_AND_APPS
        val (lowRamSub, lowRamAccent) = resolveMediaArtistDisplay(MediaState(listenerConnected = false), isLowRamDevice = true)
        assertFalse("low_ram idle subtitle must not nag for Notification Access", lowRamSub.contains("уведомлениям"))
        assertFalse(lowRamAccent)
        assertEquals(Tier2SheetKind.AUDIO_AND_APPS, resolveMusicLaunchFallback(launched = false))
        assertNull(resolveMusicLaunchFallback(launched = true))

        // MIL CHECK badge raised to >= 10.5sp across DashboardModels & TeyesCockpitScreen
        assertFalse(stripComments(readMain("ui/screens/DashboardModels.kt")).contains("fontSize = 9.5.sp"))
        assertFalse(stripComments(readMain("ui/screens/TeyesCockpitScreen.kt")).contains("fontSize = 9.5.sp"))
    }

    // =========================================================================
    // 5. UX-003: BigMediaCard vertical stack fits compact & veryCompact tiers
    // =========================================================================

    @Test
    fun ux003_bigMediaCardVerticalLayoutFitsAllHeightTiersAt10xAnd13xWithProgress() {
        val cases = listOf(
            Triple(280f, 80f, false),
            Triple(280f, 104f, true),
            Triple(280f, 118f, true),
            Triple(300f, 152f, true),
            Triple(300f, 175f, true)
        )
        for ((wDp, hDp, hasProgress) in cases) {
            val tier = MediaCardTier.fromDp(wDp, hDp)
            for (fs in listOf(1.0f, 1.3f)) {
                val v = resolveMediaVerticalLayout(tier, hasProgress = hasProgress, fontScale = fs)
                val progressRowH = if (hasProgress && !tier.ultraCompact && !tier.microCompact) {
                    (if (tier.veryCompact) 14f else 18f) * (if (fs > 1.15f) 1.1f else 1f)
                } else 0f
                val trackBlockH = maxOf(v.artSizeDp, (v.titleSp + v.artistSp) * 1.25f * fs) + v.trackPadVDp * 2f
                val totalH = v.padDp * 2f + v.headerChipMinHDp + trackBlockH + progressRowH + v.playBtnHeightDp
                assertTrue(
                    "MediaCard overflow at ${wDp}x${hDp} progress=$hasProgress fs=$fs: needed=$totalH > $hDp",
                    totalH <= hDp + 2f
                )
            }
        }
    }

    // =========================================================================
    // 6. UX-004: BigRadioCard vertical layout fits tightCompact/compact/veryCompact
    // =========================================================================

    @Test
    fun ux004_bigRadioCardVerticalLayoutFitsAllTiersAt10xAnd13x() {
        val cases = listOf(
            260f to 110f,
            280f to 150f,
            300f to 158f,
            320f to 168f
        )
        for ((wDp, hDp) in cases) {
            val tier = RadioCardTier.fromDp(wDp, hDp)
            for (fs in listOf(1.0f, 1.3f)) {
                val v = resolveRadioVerticalLayout(tier, fs)
                val headerTextH = v.freqSp * 1.15f * fs + if (tier.veryCompact) 0f else v.topCaptionSp * 1.25f * fs
                val headerH = maxOf(v.playBtnHeightDp, headerTextH)
                val presetTextH = if (v.showPresets) {
                    if (v.twoLinePresets) (v.presetFreqSp + v.presetStationSp) * 1.18f * fs + 4f else v.presetFreqSp * 1.2f * fs + 4f
                } else 0f
                val presetH = if (v.showPresets) maxOf(v.presetHeightDp, presetTextH) else 0f
                val totalH = v.padDp * 2f + headerH + v.headerToPresetGapDp + presetH + v.presetToTransportGapDp + v.transportHeightDp
                assertTrue(
                    "RadioCard overflow at ${wDp}x${hDp} fs=$fs: needed=$totalH > $hDp",
                    totalH <= hDp + 1.5f
                )
            }
        }
    }

    // =========================================================================
    // 7. UX-QW-03: Notice pills lifted cleanly above 54dp bottom dock
    // =========================================================================

    @Test
    fun uxQw03_bottomNoticePaddingClears54dpDockOnAmbientAndNightDriveDashboards() {
        val expectedDocked = NAVBAR_SAFE_BOTTOM_DP + CockpitMetrics.DOCK_HEIGHT_DP + 14.dp
        val expectedBase = NAVBAR_SAFE_BOTTOM_DP + 14.dp

        assertEquals(expectedDocked, resolveBottomNoticePaddingDp(LauncherSkin.AMBIENT_HORIZON, dashboardActive = true))
        assertEquals(expectedDocked, resolveBottomNoticePaddingDp(LauncherSkin.NIGHT_DRIVE, dashboardActive = true))
        assertEquals(expectedBase, resolveBottomNoticePaddingDp(LauncherSkin.TEYES_COCKPIT, dashboardActive = true))
        assertEquals(expectedBase, resolveBottomNoticePaddingDp(LauncherSkin.AMBIENT_HORIZON, dashboardActive = false))
        assertEquals(expectedBase, resolveBottomNoticePaddingDp(LauncherSkin.NIGHT_DRIVE, dashboardActive = false))

        assertTrue(stripComments(readMain("LacettiRoot.kt")).contains("resolveBottomNoticePaddingDp(prefs.skin, dashboardActive)"))
    }

    // =========================================================================
    // 8. UX-QW-05: PreferredApps FlowRow, HealthDiagnostics 6-row fit + CTAs,
    //    no silent Drive-Lock dead-code guards
    // =========================================================================

    @Test
    fun uxQw05_preferredAppsFlowRowHealthSheetFitAndDriveLockGuardsActive() {
        // PreferredAppsAndAudioSheet uses zero-bloat wrapping WrapChipLayout instead of horizontalScroll Row
        val prefSrc = stripComments(readMain("ui/sheets/PreferredAppsAndAudioSheet.kt"))
        assertTrue(prefSrc.contains("WrapChipLayout("))
        assertFalse("PreferredAppsAndAudioSheet must not clip chips in horizontalScroll", prefSrc.contains("horizontalScroll("))

        // HealthDiagnosticsSheet fits 6 rows cleanly on 1280x720 at fontScale <= 1.05
        assertTrue(shouldUseCompactHealthRowFit(1.0f))
        assertTrue(shouldUseCompactHealthRowFit(1.05f))
        assertFalse(shouldUseCompactHealthRowFit(1.3f))
        val compact6RowsH = computeHealthSheetRowsTotalHeightDp(6, compactFit = true)
        assertTrue("6 compact health rows ($compact6RowsH dp) must fit <= 300dp above the fold", compact6RowsH <= 300f)

        // Inline 1-tap GPS & Media recovery CTAs
        val missingPerms = HealthDiagnosticsInput(
            hasGpsFix = false, satellitesUsed = 0, hasLocationPermission = false,
            obdEnabled = false, obdConnected = false, obdPermissionDenied = false,
            mbtilesCode = MbtilesDiagnosticCode.MISSING_FILE, externalMbtilesTileCount = 0,
            notifListenerBound = false, isLowRamDevice = false, fmRadioAvailable = true,
            audioMuted = false, canLightActive = false, prefsHealthy = true, backupExists = true
        )
        assertEquals("Разрешить GPS", resolveHealthRowRecoveryCtaLabel("gps", missingPerms, true, true, true, true))
        assertEquals("Уведомления", resolveHealthRowRecoveryCtaLabel("media", missingPerms, true, true, true, true))
        assertNull("low_ram must NOT show NotificationListener CTA", resolveHealthRowRecoveryCtaLabel("media", missingPerms.copy(isLowRamDevice = true), true, true, true, true))

        // Drive-Lock guards remain active (tappable with muted visuals) to emit notice
        assertEquals(0L, resolveResetHoldDurationMs(enabled = false))
        assertTrue(resolveResetHoldDurationMs(enabled = true) >= 1000L)
        assertTrue(stripComments(readMain("ui/screens/CustomizerSystemCards.kt")).contains("visuallyDisabled = busy || driveLockActive"))
        assertTrue(stripComments(readMain("ui/sheets/HealthDiagnosticsSheet.kt")).contains("visuallyDisabled: Boolean = !enabled"))
        assertTrue(stripComments(readMain("ui/sheets/ObdDtcAndFuelSheet.kt")).contains("visuallyDisabled: Boolean = !enabled"))
        assertTrue(stripComments(readMain("ui/sheets/TripHistorySheet.kt")).contains("visuallyDisabled: Boolean = !enabled"))
    }

    // =========================================================================
    // 9. FEAT-QW-03 & FEAT-QW-04: Compact HomeRouteActionPill & Arrival Clock
    // =========================================================================

    @Test
    fun featQw03_and_featQw04_compactHomePillAndWallClockArrivalFormatting() {
        val mapCtrlSrc = stripComments(readMain("ui/map/MapOverlayControls.kt"))
        assertTrue("HomeRouteActionPill must render for both compact and full map modes when hasHomePlace", mapCtrlSrc.contains("if (hasHomePlace) {\n                    HomeRouteActionPill(compact = compactMode"))
        assertFalse("HomeRouteActionPill must not be suppressed in compactMode", mapCtrlSrc.contains("!compactMode && hasHomePlace"))

        // FEAT-QW-04: wall-clock arrival formatting with midnight rollover, >24h, and invalid/<=0 ETA
        val utc = ZoneOffset.UTC
        val base1430Min = (14L * 60L + 30L) // 1970-01-01 14:30 UTC
        assertEquals("→ 14:45", formatRouteArrivalClockRu(900, base1430Min, utc))
        assertEquals("→ 14:31", formatRouteArrivalClockRu(15, base1430Min, utc)) // rounds up to >= 1 min
        assertEquals("", formatRouteArrivalClockRu(0, base1430Min, utc))
        assertEquals("", formatRouteArrivalClockRu(-120, base1430Min, utc))

        // Midnight rollover: 23:50 + 25 min -> 00:15
        val base2350Min = 23L * 60L + 50L
        assertEquals("→ 00:15", formatRouteArrivalClockRu(25 * 60, base2350Min, utc))

        // >24h route: 10:00 + 26h15m -> 12:15 (next day clock)
        val base1000Min = 10L * 60L
        assertEquals("→ 12:15", formatRouteArrivalClockRu((26 * 60 + 15) * 60, base1000Min, utc))

        // ActiveRouteState.Active propagates remainingEtaSeconds to RouteHeaderSlice.Active
        val activeState = ActiveRouteState.Active(
            label = "Дом",
            destLat = 55.36, destLon = 86.09,
            coordsLatLon = doubleArrayOf(55.35, 86.08, 55.36, 86.09),
            cumDistMeters = floatArrayOf(0f, 4200f),
            totalDistMeters = 4200.0,
            remainingDistMeters = 4200.0,
            etaSeconds = 720,
            remainingEtaSeconds = 720,
            progressSegmentIndex = 0,
            isOfflineFallback = false,
            isOffRoute = false,
            updatedAtMs = 1_700_000_000_000L
        )
        val slice = activeState.toHeaderSlice() as RouteHeaderSlice.Active
        assertEquals(720, slice.remainingEtaSeconds)
        assertEquals("Дом", slice.label)
        assertTrue("MapActiveRouteBar must show compact destination sub-label", mapCtrlSrc.contains("val showSubLabel = hasPrimaryMetric && route.label.isNotBlank()"))
    }

    // =========================================================================
    // 10. PERF-001 & PERF-002 (UI halves): LazyColumn, isolated hue preview,
    //     movableContentOf map preservation, per-package icon isolation
    // =========================================================================

    @Test
    fun perf001_and_perf002_customizerLazyAndMovableMapAndPerPackageIconIsolation() {
        val sysTabSrc = stripComments(readMain("ui/screens/CustomizerSystemTab.kt"))
        assertTrue("CustomizerSystemTab must use LazyColumn", sysTabSrc.contains("LazyColumn("))
        assertTrue("CustomizerSystemTab must use keyed items", sysTabSrc.contains("item(key = \"cockpit_tools\")"))
        assertFalse("CustomizerSystemTab must not use eager verticalScroll", sysTabSrc.contains("verticalScroll("))

        val custSheetSrc = stripComments(readMain("ui/screens/CustomizerSheet.kt"))
        val overlayStart = custSheetSrc.indexOf("fun CustomizerOverlay(")
        val styleTabStart = custSheetSrc.indexOf("private fun StyleAndColorTab(")
        val overlayBody = custSheetSrc.substring(overlayStart, styleTabStart)
        assertFalse("CustomizerOverlay must NOT wrap the entire modal in draft-hue LacettiTheme", overlayBody.contains("LacettiTheme("))
        val previewStart = custSheetSrc.indexOf("private fun LiveThemePreviewChip(")
        assertTrue("LiveThemePreviewChip must isolate draft LacettiTheme", custSheetSrc.substring(previewStart, previewStart + 500).contains("LacettiTheme("))

        // PERF-002: AppDrawerOverlay per-package iconFlow isolation & beyondViewportPageCount = 0
        val drawerSrc = stripComments(readMain("ui/screens/AppDrawerOverlay.kt"))
        assertTrue(drawerSrc.contains("beyondViewportPageCount = 0"))
        assertTrue(drawerSrc.contains("DrawerAppIconLeaf("))
        assertTrue(drawerSrc.contains("appCatalog.iconFlow("))
        val cardStart = drawerSrc.indexOf("private fun DrawerAppCard(")
        val leafStart = drawerSrc.indexOf("private fun DrawerAppIconLeaf(")
        assertFalse("DrawerAppCard must NOT directly collect iconRevision", drawerSrc.substring(cardStart, leafStart).contains("iconRevision"))

        // Behavioral verification of observePackageIcon: updates to pkg.b/pkg.c must NOT re-emit for pkg.a
        runBlocking {
            val revFlow = MutableStateFlow(0L)
            val icons = HashMap<String, String>()
            val aEmissions = mutableListOf<String?>()
            val bEmissions = mutableListOf<String?>()
            val jobA = launch {
                observePackageIcon(revFlow, { icons[it] }, "pkg.a").take(2).toList(aEmissions)
            }
            val jobB = launch {
                observePackageIcon(revFlow, { icons[it] }, "pkg.b").take(2).toList(bEmissions)
            }
            yield()
            icons["pkg.b"] = "bmp-b"
            revFlow.value = 1L
            yield()
            icons["pkg.c"] = "bmp-c"
            revFlow.value = 2L
            yield()
            assertEquals("pkg.a must still have only its initial null emission after unrelated icon loads", listOf<String?>(null), aEmissions)
            assertEquals(listOf(null, "bmp-b"), bEmissions)
            icons["pkg.a"] = "bmp-a"
            revFlow.value = 3L
            jobA.join()
            jobB.join()
            assertEquals(listOf(null, "bmp-a"), aEmissions)
        }
    }

    // =========================================================================
    // 11. LEGAL-002 (In-App half): FOSSGIS, OSRM, fixthemap, ToU, self-hosting
    // =========================================================================

    @Test
    fun legal002_inAppLicensesAssetAndFallbackDiscloseFossgisOsrmFixthemapAndSelfHosting() {
        val assetText = File(resolveAppDir(), "src/main/assets/legal/OPEN_SOURCE_LICENSES.txt").readText()
        val cardSrc = readMain("ui/screens/CustomizerLicensesCard.kt")

        val requiredTokens = listOf(
            "routing.openstreetmap.de",
            "router.project-osrm.org",
            "https://www.openstreetmap.org/fixthemap",
            "https://www.fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/",
            "BSD-2-Clause"
        )
        for (token in requiredTokens) {
            assertTrue("OPEN_SOURCE_LICENSES.txt missing $token", assetText.contains(token))
            assertTrue("CustomizerLicensesCard.kt missing $token", cardSrc.contains(token))
        }
        val repoRoot = resolveAppDir().canonicalFile.parentFile
        val readmeRu = File(repoRoot, "README.md").readText()
        val readmeEn = File(repoRoot, "README.en.md").readText()
        for (token in requiredTokens) {
            assertTrue("README.md missing LEGAL-002 token $token", readmeRu.contains(token))
            assertTrue("README.en.md missing LEGAL-002 token $token", readmeEn.contains(token))
        }
        assertTrue("CustomizerLicensesCard.kt must state self-hosting requirement", cardSrc.contains("self-host"))
        assertFalse("Must NOT fabricate placeholder email", cardSrc.contains("example.com") || cardSrc.contains("noreply@"))
    }
}
