package tools.hulauncher.domain

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.ActiveRouteState
import tools.hulauncher.data.BackupOp
import tools.hulauncher.data.BackupOutcome
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.RouteRepository
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.service.ChimePattern
import tools.hulauncher.service.ChimeToneHandle
import tools.hulauncher.service.ObdConnectionStatus
import tools.hulauncher.service.ObdLiveState
import tools.hulauncher.service.SafetyCoPilotRuntime
import tools.hulauncher.service.SoftChimePlayer
import tools.hulauncher.service.TelemetryState
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class SafetyAndSavedPlacesTest {

    // =========================================================================
    // 1. SafetyAlertsConfig sanitization & codec
    // =========================================================================

    @Test
    fun safetyAlertsConfigSanitizesAllowedFatigueIntervalsAndRoundTrips() {
        for (allowed in SafetyAlertsConfig.ALLOWED_FATIGUE_MINUTES) {
            val raw = SafetyAlertsConfig(
                emergencyChimeEnabled = false,
                overspeedChimeEnabled = true,
                fatigueIntervalMinutes = allowed
            )
            val clean = DriverAssistRules.sanitizeSafetyAlerts(raw)
            assertEquals(allowed, clean.fatigueIntervalMinutes)
            val decoded = SafetyAlertsConfig.decode(SafetyAlertsConfig.encode(clean))
            assertEquals(clean, decoded)
        }
        for (invalid in listOf(-60, -1, 15, 60, 90, 150, 240, Int.MAX_VALUE)) {
            val clean = DriverAssistRules.sanitizeSafetyAlerts(
                SafetyAlertsConfig(fatigueIntervalMinutes = invalid)
            )
            assertEquals(
                "Invalid fatigue interval $invalid must fall back to default",
                SafetyAlertsConfig.DEFAULT_FATIGUE_MINUTES,
                clean.fatigueIntervalMinutes
            )
        }
        assertEquals(SafetyAlertsConfig(), SafetyAlertsConfig.decode(null))
        assertEquals(SafetyAlertsConfig(), SafetyAlertsConfig.decode("bad|data"))
    }

    // =========================================================================
    // 2. OverspeedAudioGuard hysteresis, cooldown, preset change & fuzz
    // =========================================================================

    @Test
    fun overspeedGuardEnforcesHysteresisCooldownPresetResetAndClockSafety() {
        val guard = OverspeedAudioGuard()
        assertFalse(guard.onSpeedSample(120, SpeedLimitPreset.OFF, 1_000L))
        assertFalse(guard.onSpeedSample(77, SpeedLimitPreset.CITY_78, 2_000L))
        assertTrue(guard.onSpeedSample(78, SpeedLimitPreset.CITY_78, 3_000L))

        // Hovering above limit or dipping only to 74 (> 78 - 5 = 73) must NOT re-arm even after 60s
        assertFalse(guard.onSpeedSample(82, SpeedLimitPreset.CITY_78, 40_000L))
        assertFalse(guard.onSpeedSample(74, SpeedLimitPreset.CITY_78, 50_000L))
        assertFalse(guard.onSpeedSample(80, SpeedLimitPreset.CITY_78, 60_000L))

        // Dropping to exact re-arm threshold (73) re-arms hysteresis; cooldown still checked
        val guard2 = OverspeedAudioGuard()
        assertTrue(guard2.onSpeedSample(78, SpeedLimitPreset.CITY_78, 10_000L))
        assertFalse(guard2.onSpeedSample(73, SpeedLimitPreset.CITY_78, 20_000L))
        assertFalse("Must stay silent 1ms before 30s cooldown", guard2.onSpeedSample(79, SpeedLimitPreset.CITY_78, 39_999L))
        assertTrue("Must fire at exact 30s cooldown after hysteresis drop", guard2.onSpeedSample(79, SpeedLimitPreset.CITY_78, 40_000L))

        // Preset switch resets immediately; negative speed ignored; backward clock jump handled
        assertFalse(guard2.onSpeedSample(-10, SpeedLimitPreset.HIGHWAY_108, 41_000L))
        assertTrue(guard2.onSpeedSample(108, SpeedLimitPreset.HIGHWAY_108, 42_000L))
        assertFalse(guard2.onSpeedSample(100, SpeedLimitPreset.HIGHWAY_108, 10_000L)) // backward jump
        assertFalse(guard2.onSpeedSample(110, SpeedLimitPreset.HIGHWAY_108, 39_999L))
        assertTrue(guard2.onSpeedSample(110, SpeedLimitPreset.HIGHWAY_108, 40_000L))

        // OFF resets state
        assertFalse(guard2.onSpeedSample(150, SpeedLimitPreset.OFF, 41_000L))
        assertTrue(guard2.onSpeedSample(128, SpeedLimitPreset.EXPRESS_128, 42_000L))
    }

    @Test
    fun overspeedGuardFuzzInvariantsHoldAcross500Samples() {
        val guard = OverspeedAudioGuard()
        val rng = Random(20261130L)
        val presets = listOf(SpeedLimitPreset.CITY_78, SpeedLimitPreset.HIGHWAY_108, SpeedLimitPreset.EXPRESS_128)
        var preset = presets[0]
        var nowMs = 1_000L
        var lastFireMs: Long? = null
        var sawRearmDrop = true

        for (step in 0 until 500) {
            if (step % 120 == 0 && step > 0) {
                preset = presets[(step / 120) % presets.size]
                lastFireMs = null
                sawRearmDrop = true
            }
            nowMs += rng.nextInt(15_000).toLong()
            val speed = rng.nextInt(150)
            if (speed <= preset.limitKmh - OverspeedAudioGuard.DEFAULT_HYSTERESIS_KMH) {
                sawRearmDrop = true
            }
            val fired = guard.onSpeedSample(speed, preset, nowMs)
            if (fired) {
                assertTrue("Fired below limit: speed=$speed limit=${preset.limitKmh}", speed >= preset.limitKmh)
                assertTrue("Fired without hysteresis drop", sawRearmDrop)
                val prev = lastFireMs
                if (prev != null) {
                    assertTrue("Cooldown violated: delta=${nowMs - prev}", nowMs - prev >= OverspeedAudioGuard.DEFAULT_COOLDOWN_MS)
                }
                lastFireMs = nowMs
                sawRearmDrop = false
            }
        }
    }

    // =========================================================================
    // 3. FatigueRestTracker continuous driving, traffic stops, reset & snooze
    // =========================================================================

    private fun driveInTicks(
        tracker: FatigueRestTracker,
        startMonoMs: Long,
        durationMinutes: Int,
        thresholdMinutes: Int,
        speedKmh: Int = 85,
        stepMs: Long = 30_000L
    ): Pair<Long, FatigueReminderState> {
        var now = startMonoMs
        val end = startMonoMs + durationMinutes * 60_000L
        var state = tracker.onDrivingSample(speedKmh, true, now, thresholdMinutes)
        while (now < end) {
            now = minOf(now + stepMs, end)
            state = tracker.onDrivingSample(speedKmh, true, now, thresholdMinutes)
        }
        return now to state
    }

    @Test
    fun fatigueTrackerAccumulatesBridgesShortStopsResetsAt15MinAndSnoozes() {
        val tracker = FatigueRestTracker()
        val m = 60_000L

        // Disabled threshold (0) stays silent
        assertFalse(tracker.onDrivingSample(80, true, 10 * m, 0).shouldRemind)

        // Drive 60 min continuously in 30s ticks
        val (t60, at60) = driveInTicks(tracker, 0L, 60, 120)
        assertFalse(at60.shouldRemind)
        assertEquals(60, at60.continuousMinutes)

        // Stop for 14m 59s (< 15 min) — must NOT reset accumulated 60 min
        tracker.onDrivingSample(0, true, t60 + 1_000L, 120)
        val resumeAt = t60 + 15 * m
        val afterShortStop = tracker.onDrivingSample(70, true, resumeAt, 120)
        assertEquals(60, afterShortStop.continuousMinutes)
        assertFalse(afterShortStop.shouldRemind)

        // Drive another 60 min -> reaches exact 120 min (2h) threshold
        val (t120, at120) = driveInTicks(tracker, resumeAt, 60, 120)
        assertTrue(at120.shouldRemind)
        assertEquals(120, at120.continuousMinutes)

        // Snooze silences for < 30 min and re-fires at >= 30 min
        tracker.snooze(t120)
        val (tBeforeSnoozeEnd, beforeSnoozeEnd) = driveInTicks(tracker, t120, 29, 120)
        assertFalse(beforeSnoozeEnd.shouldRemind)
        assertFalse(tracker.onDrivingSample(85, true, tBeforeSnoozeEnd + 59_999L, 120).shouldRemind)
        assertTrue(tracker.onDrivingSample(85, true, t120 + 30 * m, 120).shouldRemind)

        // Stop for exact 15m 00s -> resets accumulated driving time & snooze completely
        val stopStart = t120 + 30 * m
        tracker.onDrivingSample(2, true, stopStart, 120) // < 3 km/h counts as stopped
        val duringRest = tracker.onDrivingSample(0, true, stopStart + 15 * m, 120)
        assertFalse(duringRest.shouldRemind)
        assertEquals(0, duringRest.continuousMinutes)

        // No GPS fix does not accumulate driving time
        assertEquals(0, tracker.onDrivingSample(90, false, stopStart + 16 * m, 120).continuousMinutes)
    }

    @Test
    fun fatigueTrackerSupports3hThresholdBackwardJumpAndAccSleepAwayGaps() {
        val tracker = FatigueRestTracker()
        val m = 60_000L
        val (t179, at179) = driveInTicks(tracker, 100 * m, 179, 180)
        assertFalse(at179.shouldRemind)
        val (_, at180) = driveInTicks(tracker, t179, 1, 180)
        assertTrue(at180.shouldRemind)

        // Backward clock jump must not wrap negative or crash
        val jumped = tracker.onDrivingSample(100, true, 5 * m, 180)
        assertTrue(jumped.continuousDrivingMs >= 180 * m)
        assertTrue(jumped.shouldRemind)

        // ACC sleep / away gap >= 15 min resets moving tracker (no phantom 3h drive on second 1!)
        val sleepTracker = FatigueRestTracker()
        val (t30, at30) = driveInTicks(sleepTracker, 0L, 30, 120)
        assertEquals(30, at30.continuousMinutes)
        // Intermediate away gap (5 min, between 2m maxMovingGap and 15m stopReset): does not fabricate +5m
        val afterShortAway = sleepTracker.onDrivingSample(70, true, t30 + 5 * m, 120)
        assertEquals(30, afterShortAway.continuousMinutes)
        // 3h ACC deep sleep -> resuming at 10 km/h resets cleanly to 0
        val afterSleepMoving = sleepTracker.onDrivingSample(10, true, t30 + 185 * m, 120)
        assertEquals(0, afterSleepMoving.continuousMinutes)
        assertFalse(afterSleepMoving.shouldRemind)

        // 3h ACC deep sleep -> waking stationary (0 km/h) also clears prior accumulated time
        val (t40, _) = driveInTicks(sleepTracker, t30 + 185 * m, 40, 120)
        val afterSleepParked = sleepTracker.onDrivingSample(0, true, t40 + 180 * m, 120)
        assertEquals(0, afterSleepParked.continuousMinutes)
        assertFalse(afterSleepParked.shouldRemind)
    }

    // =========================================================================
    // 4. EmergencyAudioGuard rising edge, escalation & dismiss silence
    // =========================================================================

    @Test
    fun emergencyAudioGuardFiresOnRisingEdgeAndEscalationStaysSilentWhileDismissed() {
        val guard = EmergencyAudioGuard()
        assertNull(guard.onAlertState(null, null))

        // Rising edge chimes once
        assertEquals(EngineEmergencyAlert.BATTERY_LOW, guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, null))
        assertNull(guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, null))

        // Dismissed alert stays silent
        assertNull(guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, EngineEmergencyAlert.BATTERY_LOW))

        // Escalation to higher priority chimes even while lower alert was dismissed
        assertEquals(
            EngineEmergencyAlert.ALTERNATOR_LOW,
            guard.onAlertState(EngineEmergencyAlert.ALTERNATOR_LOW, EngineEmergencyAlert.BATTERY_LOW)
        )
        assertEquals(
            EngineEmergencyAlert.VOLTAGE_HIGH,
            guard.onAlertState(EngineEmergencyAlert.VOLTAGE_HIGH, EngineEmergencyAlert.ALTERNATOR_LOW)
        )
        assertEquals(
            EngineEmergencyAlert.OVERHEAT,
            guard.onAlertState(EngineEmergencyAlert.OVERHEAT, EngineEmergencyAlert.VOLTAGE_HIGH)
        )
        assertNull(guard.onAlertState(EngineEmergencyAlert.OVERHEAT, EngineEmergencyAlert.VOLTAGE_HIGH))

        // De-escalation does not spuriously re-chime; full recovery re-arms
        assertNull(guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, null))
        assertNull(guard.onAlertState(null, null))
        assertEquals(EngineEmergencyAlert.BATTERY_LOW, guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, null))
    }

    // =========================================================================
    // 5. SavedPlacesCatalog sanitization, cap, URI -> YandexLinkParser & geo
    // =========================================================================

    @Test
    fun savedPlacesCatalogCapsAt8SanitizesLabelsRejectsBadCoordsAndRoundTrips() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ru", "RU")) // comma decimal locale regression guard
            val raw = (1..10).map { i ->
                SavedPlace(
                    id = "slot_$i",
                    label = if (i == 1) "Дом\u202E|\u200B;\u0007  Сибирь   ОЧЕНЬДЛИННОЕИМЯ" else "Точка $i",
                    lat = 55.354968 + i * 0.001,
                    lon = 86.087314 + i * 0.001,
                    icon = SavedPlaceIcon.entries[(i - 1) % SavedPlaceIcon.entries.size]
                )
            }
            val clean = SavedPlacesCatalog.sanitizeList(raw)
            assertEquals(SavedPlacesCatalog.MAX_PLACES, clean.size)
            assertTrue(clean[0].label.length <= SavedPlacesCatalog.MAX_LABEL_LEN)
            assertFalse(clean[0].label.contains('|'))
            assertFalse(clean[0].label.contains(';'))
            assertFalse(clean[0].label.contains('\u202E'))
            assertFalse(clean[0].label.contains('\u200B'))

            // Invisible / format / noncharacter / combining-only labels fall back to icon labelRu
            for (invisible in listOf("\u2800", "\u3164", "\u0301\u0302", "\u2028\u2029\u034F\uFDD0\uFFFE")) {
                assertEquals(
                    SavedPlaceIcon.GARAGE.labelRu,
                    SavedPlacesCatalog.sanitizeLabel(invisible, SavedPlaceIcon.GARAGE)
                )
            }
            // Boundary surrogate pair at MAX_LABEL_LEN (18) must never be split
            val surrogateBoundary = "А".repeat(17) + "\uD83D\uDE97"
            val clamped = SavedPlacesCatalog.sanitizeLabel(surrogateBoundary, SavedPlaceIcon.PIN)
            assertEquals(17, clamped.length)
            assertFalse(clamped.last().isHighSurrogate())

            // Upsert 9th distinct place while full must be ignored; updating existing id succeeds
            val ninth = SavedPlace("slot_99", "Лишняя", 55.4, 86.2, SavedPlaceIcon.PIN)
            assertEquals(8, SavedPlacesCatalog.upsert(clean, ninth).size)
            assertFalse(SavedPlacesCatalog.upsert(clean, ninth).any { it.id == "slot_99" })
            val updated = SavedPlacesCatalog.upsert(clean, clean[0].copy(label = "Мой дом"))
            assertEquals(8, updated.size)
            assertEquals("Мой дом", updated[0].label)

            // Invalid coords rejected
            val bad = listOf(
                SavedPlace("b1", "NullIsland", 0.0, 0.0, SavedPlaceIcon.PIN),
                SavedPlace("b2", "NaN", Double.NaN, 86.0, SavedPlaceIcon.PIN),
                SavedPlace("b3", "Inf", 55.0, Double.POSITIVE_INFINITY, SavedPlaceIcon.PIN),
                SavedPlace("b4", "Pole", 89.0, 86.0, SavedPlaceIcon.PIN),
                SavedPlace("b5", "Lon", 55.0, 181.0, SavedPlaceIcon.PIN)
            )
            assertTrue(SavedPlacesCatalog.sanitizeList(bad).isEmpty())

            // Encode -> decode round-trip under Russian locale
            val encoded = SavedPlacesCatalog.encode(updated)
            val decoded = SavedPlacesCatalog.decode(encoded)
            assertEquals(updated.size, decoded.size)
            for (i in updated.indices) {
                assertEquals(updated[i].id, decoded[i].id)
                assertEquals(updated[i].label, decoded[i].label)
                assertEquals(updated[i].icon, decoded[i].icon)
                assertEquals(updated[i].lat, decoded[i].lat, 1e-5)
                assertEquals(updated[i].lon, decoded[i].lon, 1e-5)
            }

            // toGeoUri round-trip through YandexLinkParser.parseSharedText
            val home = SavedPlace("home_1", "Дача у реки", 55.354968, 86.087314, SavedPlaceIcon.DACHA)
            val geoUri = SavedPlacesCatalog.toGeoUri(home)
            assertTrue("Must use Locale.US decimal point: $geoUri", geoUri.startsWith("geo:55.354968,86.087314"))
            val parsed = requireNotNull(YandexLinkParser.parseSharedText(geoUri)) { "Expected ParsedRouteTarget from geo URI" }
            assertEquals(home.lat, parsed.destLat, 1e-6)
            assertEquals(home.lon, parsed.destLon, 1e-6)
            assertEquals(home.label, parsed.label)

            // End-to-end RouteRepository.ingestSharedTarget offline fallback under ru-RU locale
            val routeDir = Files.createTempDirectory("lacetti-saved-route-test").toFile()
            val routeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val repo = RouteRepository(
                    filesDir = routeDir,
                    scope = routeScope,
                    nowMonoMs = { 10_000L },
                    nowEpochMs = { 1_700_000_000_000L },
                    osrmFetcher = { _, _, _, _ -> null }
                )
                assertTrue(repo.ingestSharedTarget(geoUri, 55.3500, 86.0800))
                val resolvedActive = runBlocking {
                    withTimeout(5_000L) {
                        repo.activeRoute.first { it is ActiveRouteState.Active } as ActiveRouteState.Active
                    }
                }
                assertTrue(resolvedActive.isOfflineFallback)
                assertEquals(home.lat, resolvedActive.destLat, 1e-6)
                assertEquals(home.lon, resolvedActive.destLon, 1e-6)
                assertEquals(home.label, resolvedActive.label)
                repo.close()
            } finally {
                routeScope.cancel()
                routeDir.deleteRecursively()
            }

            // Distance & Russian compass formatting
            val north = SavedPlacesCatalog.formatDistanceAndBearingRu(55.35, 86.08, 55.45, 86.08)
            assertTrue("Expected km + С, got $north", north.endsWith("• С") && north.contains("км"))
            val near = SavedPlacesCatalog.formatDistanceAndBearingRu(55.3500, 86.0800, 55.3500, 86.0850)
            assertTrue("Expected м + В, got $near", near.endsWith("• В") && near.contains("м"))
            assertEquals("", SavedPlacesCatalog.formatDistanceAndBearingRu(0.0, 0.0, 55.35, 86.08))
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    // =========================================================================
    // 6. SoftChimePlayer emergency double-beep, distinct patterns & release cancel
    // =========================================================================

    @Test
    fun softChimePlayerPlaysDistinctPatternsAndEmergencyDoubleBeepAndCancelsOnRelease() {
        val playedTones = CopyOnWriteArrayList<Pair<Int, Int>>()
        val doubleBeepLatch = CountDownLatch(2)
        val releasedLatch = CountDownLatch(1)

        val player = SoftChimePlayer(
            toneFactory = {
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean {
                        playedTones.add(toneType to durationMs)
                        doubleBeepLatch.countDown()
                        return true
                    }
                    override fun release() {
                        releasedLatch.countDown()
                    }
                }
            },
            autoReleaseDelayMs = 120L,
            emergencySecondBeepDelayMs = 50L
        )
        try {
            player.playPattern(ChimePattern.EMERGENCY)
            assertTrue("EMERGENCY must play 2 beeps", doubleBeepLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Auto-release must clean up handle", releasedLatch.await(3, TimeUnit.SECONDS))
            assertEquals(2, playedTones.size)
            assertEquals(playedTones[0], playedTones[1])
        } finally {
            player.release()
        }

        // Verify distinct tone types/durations across single-beep patterns
        val singleTones = CopyOnWriteArrayList<Pair<Int, Int>>()
        val threeLatch = CountDownLatch(3)
        val player2 = SoftChimePlayer(
            toneFactory = {
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean {
                        singleTones.add(toneType to durationMs)
                        threeLatch.countDown()
                        return true
                    }
                    override fun release() = Unit
                }
            },
            autoReleaseDelayMs = 200L
        )
        try {
            player2.playPattern(ChimePattern.WARMUP)
            player2.playPattern(ChimePattern.OVERSPEED)
            player2.playPattern(ChimePattern.FATIGUE)
            assertTrue(threeLatch.await(3, TimeUnit.SECONDS))
            assertEquals(3, singleTones.toSet().size)
        } finally {
            player2.release()
        }

        // Release immediately after EMERGENCY cancels the pending second beep
        val firstStarted = CountDownLatch(1)
        val handleReleased = CountDownLatch(1)
        val toneCount = AtomicInteger(0)
        val player3 = SoftChimePlayer(
            toneFactory = {
                object : ChimeToneHandle {
                    override fun startTone(toneType: Int, durationMs: Int): Boolean {
                        toneCount.incrementAndGet()
                        firstStarted.countDown()
                        return true
                    }
                    override fun release() {
                        handleReleased.countDown()
                    }
                }
            },
            autoReleaseDelayMs = 400L,
            emergencySecondBeepDelayMs = 250L
        )
        player3.playPattern(ChimePattern.EMERGENCY)
        assertTrue(firstStarted.await(3, TimeUnit.SECONDS))
        val exec = SoftChimePlayer::class.java.getDeclaredField("executor")
            .apply { isAccessible = true }
            .get(player3) as java.util.concurrent.ScheduledExecutorService
        player3.release()
        assertTrue("Tone handle must be released on player.release()", handleReleased.await(3, TimeUnit.SECONDS))
        assertTrue("Executor must terminate with pending second beep cancelled", exec.awaitTermination(3, TimeUnit.SECONDS))
        assertEquals("Second emergency beep must be cancelled by release()", 1, toneCount.get())
    }

    // =========================================================================
    // 7. SettingsBackupCodec v1..v4, v5 reject & PrefsStore persistence
    // =========================================================================

    @Test
    fun settingsBackupCodecRoundTripsV4ReadsV1ToV3AndRejectsV5() {
        assertEquals(4, SettingsBackupCodec.SCHEMA_VERSION)
        val places = listOf(
            SavedPlace("home_id", "Дом", 55.354968, 86.087314, SavedPlaceIcon.HOME),
            SavedPlace("dacha_id", "Дача", 55.412345, 86.210987, SavedPlaceIcon.DACHA)
        )
        val safety = SafetyAlertsConfig(
            emergencyChimeEnabled = false,
            overspeedChimeEnabled = true,
            fatigueIntervalMinutes = 180,
            hideEditControlsWhileDriving = false
        )
        val json = SettingsBackupCodec.encode(
            SettingsBackupSnapshot(
                skin = LauncherSkin.AMBIENT_HORIZON,
                accentHue = 205f,
                textTintMode = TextTintMode.DEFAULT,
                textHue = 205f,
                themeOverride = ThemeOverrideMode.AUTO,
                wallpaperEnabled = true,
                slotsBySkin = LauncherSkin.entries.associateWith { WidgetLayoutEngine.defaultSlotsFor(it) },
                pinnedPackages = emptyList(),
                radioPresetsTenths = FmRadioPresets.DEFAULTS,
                speedLimitPreset = SpeedLimitPreset.CITY_78,
                autoLaunchTarget = AutoLaunchTarget.NONE,
                obdLiveEnabled = false,
                tripCardMode = TripCardMode.TRIP,
                maintenanceConfig = MaintenanceConfig(),
                totalGpsDistanceKm = 0.0,
                totalEngineSeconds = 0L,
                safetyAlerts = safety,
                savedPlaces = places
            )
        )
        val decoded = requireNotNull(SettingsBackupCodec.decode(json))
        assertEquals(safety, decoded.safetyAlerts)
        assertEquals(2, decoded.savedPlaces.size)
        assertEquals("Дом", decoded.savedPlaces[0].label)
        assertEquals(SavedPlaceIcon.DACHA, decoded.savedPlaces[1].icon)

        // v1, v2, v3 legacy payloads still decode with safe defaults
        for (legacyVersion in 1..3) {
            val legacy = JSONObject().put("schemaVersion", legacyVersion).toString()
            val parsed = requireNotNull(SettingsBackupCodec.decode(legacy)) { "Legacy schema v$legacyVersion must decode" }
            assertEquals(SafetyAlertsConfig(), parsed.safetyAlerts)
            assertTrue(parsed.savedPlaces.isEmpty())
        }

        // Future schema v5 must be rejected
        assertNull(SettingsBackupCodec.decode(JSONObject().put("schemaVersion", 5).toString()))

        // Adversarial v4 payload is sanitized
        val evilPlaces = JSONArray()
        for (i in 0 until 12) {
            evilPlaces.put(JSONObject().put("id", "p$i").put("label", "Место\u202E|$i").put("lat", 55.3 + i * 0.01).put("lon", 86.1).put("icon", "UNKNOWN"))
        }
        evilPlaces.put(JSONObject().put("id", "zero").put("label", "Bad").put("lat", 0.0).put("lon", 0.0).put("icon", "HOME"))
        val evil = JSONObject()
            .put("schemaVersion", 4)
            .put("safetyAlerts", JSONObject().put("emergencyChimeEnabled", true).put("overspeedChimeEnabled", true).put("fatigueIntervalMinutes", 999))
            .put("savedPlaces", evilPlaces)
            .toString()
        val sanitized = requireNotNull(SettingsBackupCodec.decode(evil))
        assertEquals(SafetyAlertsConfig.DEFAULT_FATIGUE_MINUTES, sanitized.safetyAlerts.fatigueIntervalMinutes)
        assertTrue(sanitized.safetyAlerts.hideEditControlsWhileDriving)
        assertEquals(SavedPlacesCatalog.MAX_PLACES, sanitized.savedPlaces.size)
        assertEquals(SavedPlaceIcon.PIN, sanitized.savedPlaces[0].icon)

        // Legacy 3-part SharedPreferences string defaults hideEditControlsWhileDriving to true; 4-part preserves false
        assertTrue(SafetyAlertsConfig.decode("1,0,120").hideEditControlsWhileDriving)
        assertFalse(SafetyAlertsConfig.decode("1,0,120,0").hideEditControlsWhileDriving)
        assertTrue(SafetyAlertsConfig.decode("1,0,120,1").hideEditControlsWhileDriving)
        assertEquals(SafetyAlertsConfig(), SafetyAlertsConfig.decode("1,0,120,bad"))
    }

    @Test
    fun prefsStorePersistsSafetyAlertsSavedPlacesAndBackupSnapshot() {
        val tempDir = Files.createTempDirectory("lacetti-safety-test").toFile()
        try {
            val sp = InMemoryPrefs()
            val ctx = object : ContextWrapper(null) {
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
                override fun getFilesDir(): File = tempDir
                override fun getApplicationContext(): Context = this
            }
            val store1 = PrefsStore(ctx)
            val place = SavedPlace("gar_1", "Гараж", 55.3601, 86.1202, SavedPlaceIcon.GARAGE)
            val safety = SafetyAlertsConfig(emergencyChimeEnabled = false, overspeedChimeEnabled = true, fatigueIntervalMinutes = 120)
            val prevCommits = sp.commits()
            store1.updatePrefs { it.copy(safetyAlerts = safety, savedPlaces = listOf(place)) }
            assertTrue(sp.awaitCommits(prevCommits + 1))

            val store2 = PrefsStore(ctx)
            assertEquals(safety, store2.state.value.safetyAlerts)
            assertEquals(1, store2.state.value.savedPlaces.size)
            assertEquals("Гараж", store2.state.value.savedPlaces[0].label)

            val exported = store2.runBackup(BackupOp.EXPORT)
            assertTrue("Expected Exported outcome, got $exported", exported is BackupOutcome.Exported)

            val spFresh = InMemoryPrefs()
            val ctxFresh = object : ContextWrapper(null) {
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = spFresh
                override fun getFilesDir(): File = tempDir
                override fun getApplicationContext(): Context = this
            }
            val store3 = PrefsStore(ctxFresh)
            val imported = store3.runBackup(BackupOp.IMPORT)
            assertTrue("Expected Imported outcome, got $imported", imported is BackupOutcome.Imported)
            assertEquals(safety, store3.state.value.safetyAlerts)
            assertEquals(place.label, store3.state.value.savedPlaces.single().label)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun quickActionKindsAndProguardRulesAreWiredSafely() {
        assertTrue(QuickActionKind.SAVED_PLACES in QuickActionKind.entries)
        assertTrue(QuickActionKind.ROUTE_HOME in QuickActionKind.entries)
        assertFalse(QuickActionKind.SAVED_PLACES in WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS)
        assertFalse(QuickActionKind.ROUTE_HOME in WidgetPrefs.DEFAULT_QUICK_ACTION_SLOTS)

        val proguard = File("proguard-rules.pro").takeIf { it.exists() }
            ?: File("app/proguard-rules.pro")
        assertTrue("Expected proguard-rules.pro to exist", proguard.exists())
        val text = proguard.readText()
        assertTrue(text.contains("-keep enum tools.hulauncher.domain.SavedPlaceIcon"))
        assertTrue(text.contains("-keep enum tools.hulauncher.domain.QuickActionKind"))
    }

    @Test
    fun safetyCoPilotRuntimeTracksBackgroundFatigueChimesAndDriveLockHysteresis() {
        val chimes = ArrayList<ChimePattern>()
        var nowMs = 1_000L
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { nowMs })
        val prefs = LauncherPrefs(
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            warmupChimeEnabled = true,
            safetyAlerts = SafetyAlertsConfig(
                emergencyChimeEnabled = true,
                overspeedChimeEnabled = true,
                fatigueIntervalMinutes = 120,
                hideEditControlsWhileDriving = true
            )
        )
        val noObd = ObdLiveState()

        // Drive-Lock hysteresis: 9.9 -> false, 10.0 -> true, 5.0 -> true, 4.9 -> false
        runtime.onSample(TelemetryState(speedKmh = 9.9, hasFix = true), noObd, prefs, nowMs)
        assertFalse(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 10.0, hasFix = true), noObd, prefs, nowMs + 1_000L)
        assertTrue(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 5.0, hasFix = true), noObd, prefs, nowMs + 2_000L)
        assertTrue(runtime.state.value.driveLockActive)
        runtime.onSample(TelemetryState(speedKmh = 4.9, hasFix = true), noObd, prefs, nowMs + 3_000L)
        assertFalse(runtime.state.value.driveLockActive)

        // Toggle hideEditControlsWhileDriving=false releases immediately even at 60 km/h
        runtime.onSample(TelemetryState(speedKmh = 60.0, hasFix = true), noObd, prefs, nowMs + 4_000L)
        assertTrue(runtime.state.value.driveLockActive)
        val unlockedPrefs = prefs.copy(safetyAlerts = prefs.safetyAlerts.copy(hideEditControlsWhileDriving = false))
        runtime.onSample(TelemetryState(speedKmh = 60.0, hasFix = true), noObd, unlockedPrefs, nowMs + 5_000L)
        assertFalse(runtime.state.value.driveLockActive)

        // Background driving > 15 min and up to 120 min (no UI mounted) accumulates & triggers FATIGUE chime
        nowMs = 1_000_000L // >15m gap clears prior 5s test drive so elapsed driving starts at 0
        runtime.onSample(TelemetryState(speedKmh = 70.0, hasFix = true), noObd, prefs, nowMs)
        for (tick in 1..240) {
            nowMs += 30_000L
            runtime.onSample(TelemetryState(speedKmh = 70.0, hasFix = true), noObd, prefs, nowMs)
        }
        assertTrue(runtime.state.value.fatigueReminderActive)
        assertEquals(120, runtime.state.value.fatigueDrivingMinutes)
        assertTrue(ChimePattern.FATIGUE in chimes)

        // Snooze silences reminder for < 30 min of driving and re-fires at 30 min; dismiss resets counter
        runtime.snoozeFatigueReminder(nowMs)
        assertFalse(runtime.state.value.fatigueReminderActive)
        for (tick in 1..59) {
            nowMs += 30_000L
            runtime.onSample(TelemetryState(speedKmh = 70.0, hasFix = true), noObd, prefs, nowMs)
        }
        assertFalse(runtime.state.value.fatigueReminderActive)
        nowMs += 30_000L
        runtime.onSample(TelemetryState(speedKmh = 70.0, hasFix = true), noObd, prefs, nowMs)
        assertTrue(runtime.state.value.fatigueReminderActive)
        runtime.dismissFatigueReminder(nowMs)
        assertFalse(runtime.state.value.fatigueReminderActive)
        assertEquals(0, runtime.state.value.fatigueDrivingMinutes)
    }

    @Test
    fun safetyCoPilotRuntimeHandlesEmergencyEscalationWarmupAutoExpiryAndOverspeed() {
        val chimes = ArrayList<ChimePattern>()
        val runtime = SafetyCoPilotRuntime(onPlayChime = { chimes.add(it) }, clock = { 0L })
        val prefs = LauncherPrefs(
            speedLimitPreset = SpeedLimitPreset.CITY_78,
            warmupChimeEnabled = true,
            safetyAlerts = SafetyAlertsConfig(emergencyChimeEnabled = true, overspeedChimeEnabled = true)
        )
        val stationary = TelemetryState(speedKmh = 0.0, hasFix = true)
        val coldObd = ObdLiveState(enabled = true, status = ObdConnectionStatus.CONNECTED, coolantTempC = 35, batteryVolts = 14.1, rpm = 850)
        val warmObd = coldObd.copy(coolantTempC = 52)

        runtime.onSample(stationary, coldObd, prefs, 1_000L)
        runtime.onSample(stationary, warmObd, prefs, 2_000L)
        assertTrue(runtime.state.value.warmupToastVisible)
        assertEquals(52, runtime.state.value.warmupTempC)
        assertEquals(listOf(ChimePattern.WARMUP), chimes)

        // Auto-expires after 8s
        runtime.onSample(stationary, warmObd, prefs, 10_000L)
        assertFalse(runtime.state.value.warmupToastVisible)

        // Emergency BATTERY_LOW -> dismiss -> stays hidden -> escalates to OVERHEAT -> chimes again
        val lowBat = warmObd.copy(rpm = 0, batteryVolts = 11.4)
        runtime.onSample(stationary, lowBat, prefs, 11_000L)
        assertEquals(EngineEmergencyAlert.BATTERY_LOW, runtime.state.value.criticalAlert)
        assertEquals(ChimePattern.EMERGENCY, chimes.last())
        runtime.dismissCriticalAlert()
        assertNull(runtime.state.value.criticalAlert)
        assertEquals(EngineEmergencyAlert.BATTERY_LOW.name, runtime.state.value.dismissedAlertKey)
        runtime.onSample(stationary, lowBat, prefs, 12_000L)
        assertNull(runtime.state.value.criticalAlert)

        val overheat = lowBat.copy(coolantTempC = 106)
        runtime.onSample(stationary, overheat, prefs, 13_000L)
        assertEquals(EngineEmergencyAlert.OVERHEAT, runtime.state.value.criticalAlert)
        assertNull(runtime.state.value.dismissedAlertKey)
        assertEquals(2, chimes.count { it == ChimePattern.EMERGENCY })

        // Overspeed chime fires at >= 78 km/h
        runtime.onSample(TelemetryState(speedKmh = 80.0, hasFix = true), warmObd, prefs, 14_000L)
        assertTrue(ChimePattern.OVERSPEED in chimes)
    }

    private class InMemoryPrefs : SharedPreferences {
        private val lock = ReentrantLock()
        private val cond = lock.newCondition()
        private val map = LinkedHashMap<String, Any?>()
        private var commitCount = 0

        fun commits(): Int = lock.withLock { commitCount }
        fun awaitCommits(target: Int): Boolean = lock.withLock {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (commitCount < target) {
                val rem = deadline - System.nanoTime()
                if (rem <= 0L) return false
                cond.awaitNanos(rem)
            }
            true
        }

        override fun getAll(): MutableMap<String, *> = lock.withLock { LinkedHashMap(map) }
        override fun getString(key: String?, defValue: String?): String? = lock.withLock { map[key] as? String ?: defValue }
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = lock.withLock { (map[key] as? Set<String>)?.toMutableSet() ?: defValues }
        override fun getInt(key: String?, defValue: Int): Int = lock.withLock { map[key] as? Int ?: defValue }
        override fun getLong(key: String?, defValue: Long): Long = lock.withLock { map[key] as? Long ?: defValue }
        override fun getFloat(key: String?, defValue: Float): Float = lock.withLock { map[key] as? Float ?: defValue }
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = lock.withLock { map[key] as? Boolean ?: defValue }
        override fun contains(key: String?): Boolean = lock.withLock { map.containsKey(key) }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val ops = LinkedHashMap<String, Any?>()
            private var cleared = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) ops[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) ops[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) ops[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) ops[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) ops[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) ops[key] = value }
            override fun remove(key: String?) = apply { if (key != null) ops[key] = null }
            override fun clear() = apply { cleared = true; ops.clear() }
            override fun commit(): Boolean {
                lock.withLock {
                    if (cleared) map.clear()
                    for ((k, v) in ops) if (v == null) map.remove(k) else map[k] = v
                    commitCount++
                    cond.signalAll()
                }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
