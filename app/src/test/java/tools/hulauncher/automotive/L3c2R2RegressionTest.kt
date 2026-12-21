package tools.hulauncher.automotive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.DriveLockPolicy
import tools.hulauncher.LacettiAppPolicies
import tools.hulauncher.LacettiRootBridge
import tools.hulauncher.RootTripResetCoordinator
import tools.hulauncher.data.QuickApp
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.TelemetryHub
import tools.hulauncher.ui.screens.CustomizerAction
import tools.hulauncher.ui.screens.DashboardAction
import tools.hulauncher.ui.screens.SystemTabAction
import tools.hulauncher.ui.sheets.resolveAutostartCatalog
import tools.hulauncher.ui.sheets.resolveZlinkAutostartPackage
import java.io.File

class L3c2R2RegressionTest {

    private fun readMainSource(relPath: String): String {
        val candidates = listOf(
            File("app/src/main/java/$relPath"),
            File("src/main/java/$relPath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Source file not found: $relPath (cwd=${File(".").absolutePath})")
        return file.readText().replace("\r\n", "\n")
    }

    @Test
    fun hw001_driveLockPolicyBlocksObdLiveTogglesAndDashboardEnable() {
        assertTrue(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.EnableObdLive, driveLockActive = true))
        assertFalse(DriveLockPolicy.isDashboardActionBlocked(DashboardAction.EnableObdLive, driveLockActive = false))

        assertTrue(DriveLockPolicy.isCustomizerActionBlocked(CustomizerAction.System(SystemTabAction.ToggleObdLive(true)), driveLockActive = true))
        assertTrue(DriveLockPolicy.isCustomizerActionBlocked(CustomizerAction.System(SystemTabAction.ToggleObdLive(false)), driveLockActive = true))
        assertFalse(DriveLockPolicy.isCustomizerActionBlocked(CustomizerAction.System(SystemTabAction.ToggleObdLive(true)), driveLockActive = false))
    }

    @Test
    fun hw001_lacettiRootGuardsObdBluetoothPromptAndUsesCompose17ModalOcclusion() {
        val src = readMainSource("tools/hulauncher/LacettiRoot.kt")
        assertTrue(src.contains("LaunchedEffect(obdPromptToken, driveLockActive)"))
        assertTrue(src.contains("!driveLockActive && app.consumeObdPermissionPrompt(obdPromptToken)"))
        assertTrue(src.contains("enter = { FocusRequester.Cancel }"))
        assertTrue(src.contains("invisibleToUser()"))
        assertFalse(src.contains("@Suppress(\"DEPRECATION\")"))
    }

    @Test
    fun hw001_customizerSystemTabAndCardsPropagateDriveLockActive() {
        val tabSrc = readMainSource("tools/hulauncher/ui/screens/CustomizerSystemTab.kt")
        for (expected in listOf(
            "CockpitToolsQuickCard(\n                driveLockActive = driveLockActive",
            "AutoBrightnessSettingsCard(",
            "ObdLiveSettingsCard(",
            "RadioPresetLabelsCard(",
            "DriverAssistSettingsCard(",
            "CustomizerSafetyCard(",
            "MapsInfoRowLeaf(",
            "NotifInfoRowLeaf(",
            "GnssInfoRowLeaf(",
            "enabled: Boolean = true"
        )) {
            assertTrue("Expected $expected in CustomizerSystemTab.kt", tabSrc.contains(expected))
        }
        assertTrue(tabSrc.contains("LaunchedEffect(driveLockActive) { if (driveLockActive) editingTenths = null }"))

        val safetySrc = readMainSource("tools/hulauncher/ui/screens/CustomizerSafetyCard.kt")
        assertTrue(safetySrc.contains("driveLockActive: Boolean = false"))
        assertTrue(safetySrc.contains("enabled = !driveLockActive"))

        val cardsSrc = readMainSource("tools/hulauncher/ui/screens/CustomizerSystemCards.kt")
        assertTrue(cardsSrc.contains("Резервное копирование заблокировано в движении"))
    }

    @Test
    fun hw001_tripWidgetObdWidgetAndCustomizerSheetEnforceDriveLockAndOcclusion() {
        val tripSrc = readMainSource("tools/hulauncher/ui/components/TripComputerWidget.kt")
        assertTrue(tripSrc.contains("val driveLockActive = rememberDriveLockActive(safetyFlow)"))
        assertTrue(tripSrc.contains("val serviceResetLocked = isService && driveLockActive"))
        assertTrue(tripSrc.contains("enabled = !serviceResetLocked"))

        val obdSrc = readMainSource("tools/hulauncher/ui/components/ObdGaugesWidget.kt")
        assertTrue(obdSrc.contains("val driveLockActive = rememberDriveLockActive(safetyFlow)"))
        assertTrue(obdSrc.contains("enabled = !driveLockActive"))

        val sheetSrc = readMainSource("tools/hulauncher/ui/screens/CustomizerSheet.kt")
        assertTrue(sheetSrc.contains("if (selectedTab == 1) selectedTab = 0"))
        assertTrue(sheetSrc.contains("driveLockActive = driveLockActive"))
        assertTrue(sheetSrc.contains("enter = { FocusRequester.Cancel }"))
        assertTrue(sheetSrc.contains("invisibleToUser()"))

        val histSrc = readMainSource("tools/hulauncher/ui/sheets/TripHistorySheet.kt")
        assertTrue(histSrc.contains("clearPinHint"))
        assertTrue(histSrc.contains("clearTripsHint"))
    }

    @Test
    fun feat001_executeColdBootPackageLaunchNeverDoubleLaunchesNonQuickApps() {
        var quickCalls = 0
        var directCalls = 0
        var audioFocusCalls = 0

        val okVlc = LacettiAppPolicies.executeColdBootPackageLaunch(
            packageName = "org.videolan.vlc",
            preferredMusicPackage = null,
            launchQuickPackage = { quickCalls++; null },
            launchDirectPackage = { directCalls++; true },
            onExternalAudioFocus = { audioFocusCalls++ }
        )
        assertTrue(okVlc)
        assertEquals(0, quickCalls)
        assertEquals(1, directCalls)
        assertEquals(0, audioFocusCalls)

        val okPrefMusic = LacettiAppPolicies.executeColdBootPackageLaunch(
            packageName = "org.videolan.vlc",
            preferredMusicPackage = "org.videolan.vlc",
            launchQuickPackage = { quickCalls++; null },
            launchDirectPackage = { directCalls++; true },
            onExternalAudioFocus = { audioFocusCalls++ }
        )
        assertTrue(okPrefMusic)
        assertEquals(2, directCalls)
        assertEquals(1, audioFocusCalls)

        val okDifferentPrefMusic = LacettiAppPolicies.executeColdBootPackageLaunch(
            packageName = "org.videolan.vlc",
            preferredMusicPackage = "com.other.player",
            launchQuickPackage = { quickCalls++; null },
            launchDirectPackage = { directCalls++; true },
            onExternalAudioFocus = { audioFocusCalls++ }
        )
        assertTrue(okDifferentPrefMusic)
        assertEquals(3, directCalls)
        assertEquals(1, audioFocusCalls)

        val failedDirect = LacettiAppPolicies.executeColdBootPackageLaunch(
            packageName = "org.videolan.vlc",
            preferredMusicPackage = "org.videolan.vlc",
            launchQuickPackage = { quickCalls++; null },
            launchDirectPackage = { directCalls++; false },
            onExternalAudioFocus = { audioFocusCalls++ }
        )
        assertFalse(failedDirect)
        assertEquals(4, directCalls)
        assertEquals(1, audioFocusCalls)

        val okQuick = LacettiAppPolicies.executeColdBootPackageLaunch(
            packageName = "com.zvooq.openplay",
            preferredMusicPackage = null,
            launchQuickPackage = { quickCalls++; QuickApp.YANDEX_MUSIC },
            launchDirectPackage = { directCalls++; true },
            onExternalAudioFocus = { audioFocusCalls++ }
        )
        assertTrue(okQuick)
        assertEquals(1, quickCalls)
        assertEquals(4, directCalls)

        val failQuick = LacettiAppPolicies.executeColdBootPackageLaunch(
            packageName = QuickApp.YANDEX_MAPS.candidates.first(),
            preferredMusicPackage = null,
            launchQuickPackage = { quickCalls++; null },
            launchDirectPackage = { directCalls++; true },
            onExternalAudioFocus = { audioFocusCalls++ }
        )
        assertFalse(failQuick)
        assertEquals(2, quickCalls)
    }

    @Test
    fun feat001_resolveYandexViewTargetRejectsMalformedGeoUrisAndAcceptsStrictGeo() {
        val valid = LacettiAppPolicies.resolveYandexViewTarget(
            "geo:55.354968,86.087314?q=55.354968,86.087314(Kemerovo)",
            explicitPackage = "app.organicmaps"
        )
        assertEquals("geo:55.354968,86.087314?q=55.354968,86.087314(Kemerovo)" to "app.organicmaps", valid)

        val validNeg = LacettiAppPolicies.resolveYandexViewTarget(
            "GEO:-33.8688,151.2093",
            explicitPackage = "net.osmand.plus"
        )
        assertEquals("GEO:-33.8688,151.2093" to "net.osmand.plus", validNeg)

        assertNull(LacettiAppPolicies.resolveYandexViewTarget("geo:55.354968,86.087314 https://evil.test", "app.organicmaps"))
        assertNull(LacettiAppPolicies.resolveYandexViewTarget("geo:55.354968,86.087314?u=https://evil.test", "app.organicmaps"))
        assertNull(LacettiAppPolicies.resolveYandexViewTarget("geo:55.354968,86.087314\u0085extra", "app.organicmaps"))
        assertNull(LacettiAppPolicies.resolveYandexViewTarget("geo:0.0,0.0", "app.organicmaps"))
        assertNull(LacettiAppPolicies.resolveYandexViewTarget("geo:90.0,86.0", "app.organicmaps"))
        assertNull(LacettiAppPolicies.resolveYandexViewTarget("geo:55.354968,86.087314?q=bad space", "app.organicmaps"))
        assertNull(LacettiAppPolicies.resolveYandexViewTarget("geo:55.354968,86.087314", "ru.yandex.yandexmaps"))
        assertNull(LacettiAppPolicies.resolveYandexViewTarget("geo:notanumber,86.0", "app.organicmaps"))
    }

    @Test
    fun feat001_zlinkAutostartResolvesInstalledCandidateAndMediaCardSanitizesPreferredPkg() {
        val secondary = QuickApp.ZLINK.candidates.last()
        assertEquals(secondary, resolveZlinkAutostartPackage(setOf(secondary), null))
        assertEquals(secondary, resolveZlinkAutostartPackage(emptySet(), secondary))
        assertEquals(QuickApp.ZLINK.candidates.first(), resolveZlinkAutostartPackage(emptySet(), "com.other.app"))
        val catalog = resolveAutostartCatalog(setOf(secondary), null)
        assertEquals(secondary, catalog.last().packageName)

        val mediaSrc = readMainSource("tools/hulauncher/ui/components/MediaAndRadioCards.kt")
        assertTrue(mediaSrc.contains("PreferredAppsConfig.sanitizePackage(preferredMusicPackage)"))
    }

    @Test
    fun bug006_and_law7_tripResetCoordinatorHasNoSuppressAndLedgerHandlesIdCollision() {
        val bridgeSrc = readMainSource("tools/hulauncher/LacettiRootBridge.kt")
        assertFalse(bridgeSrc.contains("@Suppress(\"UNUSED_PARAMETER\")"))

        val hub = TelemetryHub()
        val coord = RootTripResetCoordinator()
        var recordedPair: Pair<Long, Long>? = null
        val ok = coord.resetActiveTripAndRecord(
            telemetryHub = hub,
            recordReturningId = { _, _, _, _, _, _ -> 42L },
            nowMonoMs = 1_000L,
            nowEpochMs = 2_000_000L,
            avgFuelLPer100Km = 8.4,
            onTripRecorded = { id, end -> recordedPair = id to end }
        )
        assertTrue(ok)
        assertEquals(42L to 2_000_000L, recordedPair)

        var notCalled = true
        val skipped = coord.resetActiveTripAndRecord(
            telemetryHub = hub,
            recordReturningId = { _, _, _, _, _, _ -> null },
            nowMonoMs = 2_000L,
            nowEpochMs = 2_010_000L,
            onTripRecorded = { _, _ -> notCalled = false }
        )
        assertFalse(skipped)
        assertTrue(notCalled)

        // Pre-hydration id=1L collision: removeTripByIdOrEndEpoch must prefer exact (id, endedAtEpochMs)
        val oldEntry = TripHistoryEntry(id = 1L, startedAtEpochMs = 100L, endedAtEpochMs = 10_000L, distanceKm = 5.0, durationSec = 300L, avgSpeedKmh = 60.0, maxSpeedKmh = 60.0)
        val newEntry = TripHistoryEntry(id = 1L, startedAtEpochMs = 20_000L, endedAtEpochMs = 30_000L, distanceKm = 2.0, durationSec = 120L, avgSpeedKmh = 45.0, maxSpeedKmh = 50.0)
        val renumbered = TripHistoryEntry(id = 7L, startedAtEpochMs = 40_000L, endedAtEpochMs = 50_000L, distanceKm = 3.0, durationSec = 180L, avgSpeedKmh = 60.0, maxSpeedKmh = 70.0)
        val snap = TripHistorySnapshot(trips = listOf(oldEntry, newEntry, renumbered))

        val afterExact = TripHistoryLedger.removeTripByIdOrEndEpoch(snap, tripId = 1L, endedAtEpochMs = 30_000L)
        assertEquals(listOf(oldEntry, renumbered), afterExact.trips)

        val afterEndEpoch = TripHistoryLedger.removeTripByIdOrEndEpoch(afterExact, tripId = 99L, endedAtEpochMs = 50_000L)
        assertEquals(listOf(oldEntry), afterEndEpoch.trips)

        val afterIdFallback = TripHistoryLedger.removeTripByIdOrEndEpoch(afterEndEpoch, tripId = 1L, endedAtEpochMs = -1L)
        assertTrue(afterIdFallback.trips.isEmpty())

        val afterIdWhenEpochMissing = TripHistoryLedger.removeTripByIdOrEndEpoch(
            TripHistorySnapshot(trips = listOf(oldEntry)),
            tripId = 1L,
            endedAtEpochMs = 999_999L
        )
        assertTrue(afterIdWhenEpochMissing.trips.isEmpty())
    }

    @Test
    fun bug008_universalUnmuteDoesNotTogglePlayingFmRadioOff() {
        val fmPlaying = RadioState(isPlaying = true)
        val fmPaused = RadioState(isPlaying = false)

        assertTrue(LacettiRootBridge.shouldSignalFmRadioOnUniversalMute(fmPlaying, isCurrentlyMuted = false))
        assertFalse(LacettiRootBridge.shouldSignalFmRadioOnUniversalMute(fmPlaying, isCurrentlyMuted = true))
        assertFalse(LacettiRootBridge.shouldSignalFmRadioOnUniversalMute(fmPaused, isCurrentlyMuted = false))
        assertFalse(LacettiRootBridge.shouldSignalFmRadioOnUniversalMute(fmPaused, isCurrentlyMuted = true))

        var receivedFmCb: (() -> Unit)? = {}
        LacettiRootBridge.executeUniversalMute(
            radioState = fmPlaying,
            isCurrentlyMuted = true,
            toggleAudioMute = { cb -> receivedFmCb = cb; true },
            toggleFmPlay = {}
        )
        assertNull(receivedFmCb)

        LacettiRootBridge.executeUniversalMute(
            radioState = fmPlaying,
            isCurrentlyMuted = false,
            toggleAudioMute = { cb -> receivedFmCb = cb; true },
            toggleFmPlay = {}
        )
        assertNotNull(receivedFmCb)
    }
}
