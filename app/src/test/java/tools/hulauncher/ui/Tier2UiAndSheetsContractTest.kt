package tools.hulauncher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.automotive.AudioVolumeState
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import tools.hulauncher.data.TileEngineStatus
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.TelemetryState
import tools.hulauncher.ui.components.CockpitIcon
import tools.hulauncher.ui.components.computeMediaProgressFraction
import tools.hulauncher.ui.components.computePlusOneYearDateDigits
import tools.hulauncher.ui.components.estimatePlaybackPositionMs
import tools.hulauncher.ui.components.formatTrackTimeMmSs
import tools.hulauncher.ui.components.quickActionIcon
import tools.hulauncher.ui.components.stepWheelHueByDegrees
import tools.hulauncher.ui.sheets.Tier2SheetKind
import tools.hulauncher.ui.sheets.buildHealthDiagnosticsInput
import tools.hulauncher.ui.sheets.formatTempSigned
import tools.hulauncher.ui.sheets.formatTripDurationRu
import tools.hulauncher.ui.sheets.formatTripTimestampRu
import tools.hulauncher.ui.theme.buildLacettiPalette
import tools.hulauncher.ui.theme.wcagContrastRatio
import java.io.File
import java.time.LocalDate

class Tier2UiAndSheetsContractTest {

    private fun resolveMainSrcRoot(): File =
        listOf(File("src/main/java/tools/hulauncher"), File("app/src/main/java/tools/hulauncher"))
            .first { it.isDirectory }

    @Test
    fun inputBorderMeetsWcag1411NonTextContrastInNightAndDay() {
        val night = buildLacettiPalette(true, false, 205f, TextTintMode.DEFAULT, 195f)
        val day = buildLacettiPalette(false, false, 205f, TextTintMode.DEFAULT, 195f)
        assertTrue(wcagContrastRatio(night.inputBorder, night.cardElevated) >= 3.0f)
        assertTrue(wcagContrastRatio(night.inputBorder, night.modalCardBg) >= 3.0f)
        assertTrue(wcagContrastRatio(day.inputBorder, day.cardBg) >= 3.0f)
        assertTrue(wcagContrastRatio(day.inputBorder, day.cardElevated) >= 3.0f)
    }

    @Test
    fun mediaProgressEstimationHandlesPausedActiveSpeedClampAndFormatting() {
        assertEquals(0f, computeMediaProgressFraction(10_000L, 0L, 1_000L, 1f, true, 5_000L), 0.001f)
        assertEquals(0.25f, computeMediaProgressFraction(50_000L, 200_000L, 1_000L, 1f, false, 99_000L), 0.001f)
        assertEquals(60_000L, estimatePlaybackPositionMs(50_000L, 200_000L, 1_000L, 1f, true, 11_000L))
        assertEquals(70_000L, estimatePlaybackPositionMs(50_000L, 200_000L, 1_000L, 2f, true, 11_000L))
        assertEquals(200_000L, estimatePlaybackPositionMs(195_000L, 200_000L, 1_000L, 1f, true, 90_000L))
        assertEquals(50_000L, estimatePlaybackPositionMs(50_000L, 200_000L, 0L, 1f, true, 90_000L))
        assertEquals(60_000L, estimatePlaybackPositionMs(50_000L, 200_000L, 1_000L, Float.NaN, true, 11_000L))

        assertEquals("0:00", formatTrackTimeMmSs(-5_000L))
        assertEquals("0:05", formatTrackTimeMmSs(5_000L))
        assertEquals("3:45", formatTrackTimeMmSs(225_000L))
    }

    @Test
    fun quickActionToggleDayNightReflectsCurrentTheme() {
        assertEquals(CockpitIcon.SUN, quickActionIcon(QuickActionKind.TOGGLE_DAY_NIGHT, isNight = true))
        assertEquals(CockpitIcon.MOON, quickActionIcon(QuickActionKind.TOGGLE_DAY_NIGHT, isNight = false))
        assertEquals(CockpitIcon.SUN, quickActionIcon(QuickActionKind.TOGGLE_DAY_NIGHT))
    }

    @Test
    fun keypadPlusOneYearShortcutHandlesNormalLeapFallbackAndMaxYear() {
        val today = LocalDate.of(2026, 6, 15).toEpochDay()
        assertEquals("15062027", computePlusOneYearDateDigits("", today))
        assertEquals("10032027", computePlusOneYearDateDigits("10032026", today))
        assertEquals("28022025", computePlusOneYearDateDigits("29022024", today))
        assertEquals("31122099", computePlusOneYearDateDigits("31122099", today))
    }

    @Test
    fun colorWheelKeySteppingWraps360AndHandlesNaN() {
        assertEquals(345f, stepWheelHueByDegrees(0f, -15f), 0.01f)
        assertEquals(5f, stepWheelHueByDegrees(350f, 15f), 0.01f)
        assertEquals(220f, stepWheelHueByDegrees(Float.NaN, 15f), 0.01f)
    }

    @Test
    fun tier2SheetHelpersFormatCorrectlyAndBuildHealthInput() {
        assertEquals("+5°", formatTempSigned(5))
        assertEquals("0°", formatTempSigned(0))
        assertEquals("-18°", formatTempSigned(-18))

        assertEquals("0 мин", formatTripDurationRu(-10L))
        assertEquals("45 мин", formatTripDurationRu(2_700L))
        assertEquals("2 ч 5 м", formatTripDurationRu(7_500L))
        assertTrue(formatTripTimestampRu(1_700_000_000_000L).contains(":"))
        assertEquals(5, Tier2SheetKind.entries.size)

        val input = buildHealthDiagnosticsInput(
            telemetry = TelemetryState(hasFix = true, satellitesUsed = 9, canHeadlightsOn = true),
            obd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED),
            obdPermissionDenied = false,
            tileStatus = TileEngineStatus(externalDiagnostic = MbtilesDiagnosticCode.OK, externalTileCount = 1234),
            media = MediaState(listenerConnected = true),
            fmRadioAvailable = true,
            audioState = AudioVolumeState(8, 15, false, 8, 50),
            hasLocationPermission = true,
            isLowRamDevice = false,
            backupExists = true
        )
        assertTrue(input.hasGpsFix)
        assertEquals(9, input.satellitesUsed)
        assertTrue(input.obdConnected)
        assertEquals(1234, input.externalMbtilesTileCount)
        assertTrue(input.canLightActive)
    }

    @Test
    fun tier2UiPolishAndA11yContractsHoldAcrossSourceFiles() {
        val root = resolveMainSrcRoot()

        val safetySrc = File(root, "ui/screens/CustomizerSafetyCard.kt").readText()
        assertFalse("Purge technical STREAM_NOTIFICATION jargon", safetySrc.contains("STREAM_NOTIFICATION"))
        assertFalse("Purge technical гистерезис jargon", safetySrc.contains("гистерезис"))
        assertTrue("Fatigue pills must declare selectableGroup()", safetySrc.contains("selectableGroup()"))

        val sysTabSrc = File(root, "ui/screens/CustomizerSystemTab.kt").readText()
        assertFalse("Purge technical Native 3D Canvas jargon", sysTabSrc.contains("Native 3D Canvas"))
        assertTrue("System tab must wire SD rescan", sysTabSrc.contains("RescanExternalMaps"))

        val drawerSrc = File(root, "ui/screens/AppDrawerOverlay.kt").readText()
        assertTrue("AppDrawerOverlay must use BoxWithConstraints for Frame-1 compact", drawerSrc.contains("BoxWithConstraints"))
        assertTrue("AppDrawerOverlay dots must use palette.inputBorder", drawerSrc.contains("palette.inputBorder"))

        val placesSrc = File(root, "ui/screens/SavedPlacesOverlay.kt").readText()
        assertTrue("SavedPlacesOverlay delete button must pin widthIn(min = 68.dp)", placesSrc.contains("widthIn(min = 68.dp)"))
        assertTrue("SavedPlacesOverlay input must use palette.inputBorder", placesSrc.contains("palette.inputBorder"))

        val bannerSrc = File(root, "ui/components/EngineAlertBanner.kt").readText()
        assertTrue("Emergency banner must be Assertive liveRegion", bannerSrc.contains("LiveRegionMode.Assertive"))
        assertTrue("Warmup/fatigue banners must be Polite liveRegion", bannerSrc.contains("LiveRegionMode.Polite"))

        val chromeSrc = File(root, "ui/components/CommonChrome.kt").readText()
        assertTrue("ShapePressIndicationNode must render FocusInteraction ring", chromeSrc.contains("FocusInteraction"))
        assertTrue("ShapePressIndicationNode must hold brief press feedback", chromeSrc.contains("PRESS_RELEASE_HOLD_MS"))

        val obdSheetSrc = File(root, "ui/sheets/ObdDtcAndFuelSheet.kt").readText()
        assertFalse("ObdDtcAndFuelSheet must NEVER emit Mode 04 clear command", obdSheetSrc.contains("\"04\""))

        val rootSrc = File(root, "LacettiRoot.kt").readText()
        assertTrue("LacettiRoot must contain modal focus/a11y behind overlays", rootSrc.contains("invisibleToUser()") && rootSrc.contains("canFocus = false"))
    }
}
