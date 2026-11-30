package tools.hulauncher.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.random.Random

class SafetyAndSavedPlacesPropertyFuzzTest {

    @Test
    fun safetyAlertsConfig_encodeDecodeFixedPointAndHostileInputs() {
        val rng = Random(0x5AFE_1001L)
        for (i in 0 until 200) {
            val rawCfg = SafetyAlertsConfig(
                emergencyChimeEnabled = rng.nextBoolean(),
                overspeedChimeEnabled = rng.nextBoolean(),
                fatigueIntervalMinutes = when (i % 5) {
                    0 -> -10
                    1 -> 90
                    2 -> Int.MAX_VALUE
                    else -> SafetyAlertsConfig.ALLOWED_FATIGUE_MINUTES[rng.nextInt(3)]
                }
            )
            val sanitized = DriverAssistRules.sanitizeSafetyAlerts(rawCfg)
            assertTrue(sanitized.fatigueIntervalMinutes in SafetyAlertsConfig.ALLOWED_FATIGUE_MINUTES)
            val enc1 = SafetyAlertsConfig.encode(rawCfg)
            val dec1 = SafetyAlertsConfig.decode(enc1)
            assertEquals("Roundtrip mismatch #$i", sanitized, dec1)
            assertEquals("Fixed-point encode mismatch #$i", enc1, SafetyAlertsConfig.encode(dec1))
        }

        val hostileStrings = listOf(
            null, "", "   ", "1,1", "1,1,120,extra", "2,0,120", "1,x,120",
            "1,1,NaN", "1,1,9999999999999", "true,false,180", "1,0,0",
            "1,1,120" + " ".repeat(40), "\u202E1,1,120"
        )
        for (raw in hostileStrings) {
            val dec = SafetyAlertsConfig.decode(raw)
            assertTrue(dec.fatigueIntervalMinutes in SafetyAlertsConfig.ALLOWED_FATIGUE_MINUTES)
            val re = SafetyAlertsConfig.encode(dec)
            assertEquals(dec, SafetyAlertsConfig.decode(re))
        }
        assertEquals(SafetyAlertsConfig(emergencyChimeEnabled = true, overspeedChimeEnabled = false, fatigueIntervalMinutes = 180), SafetyAlertsConfig.decode("true,false,180"))
    }

    @Test
    fun overspeedAudioGuard_500StepStatefulFuzzVerifiesHysteresisCooldownAndPresetReset() {
        val rng = Random(0x5AFE_2002L)
        val guard = OverspeedAudioGuard(hysteresisKmh = 5, cooldownMs = 30_000L)
        var now = 100_000L
        var activePreset = SpeedLimitPreset.OFF
        var totalFires = 0

        for (step in 0 until 500) {
            if (step % 37 == 0) {
                activePreset = SpeedLimitPreset.entries[rng.nextInt(SpeedLimitPreset.entries.size)]
            }
            val dt = when (rng.nextInt(8)) {
                0 -> -2_000L // backward monotonic jump
                1 -> 35_000L // past cooldown
                else -> 500L + rng.nextLong(6_000L)
            }
            now += dt
            val limit = activePreset.limitKmh
            val speed = when (rng.nextInt(5)) {
                0 -> -5
                1 -> (limit - 7).coerceAtLeast(0)
                2 -> (limit - 2).coerceAtLeast(0)
                3 -> limit + rng.nextInt(25)
                else -> rng.nextInt(150)
            }

            val fired = guard.onSpeedSample(speed, activePreset, now)
            if (fired) {
                assertTrue("Step $step must not fire on OFF", activePreset != SpeedLimitPreset.OFF)
                assertTrue("Step $step must only fire when speed >= limit", speed >= limit)
                // Immediately repeating same overspeed 1s later MUST NOT fire (hysteresis + cooldown)
                assertFalse("Step $step double-fire within hysteresis", guard.onSpeedSample(speed + 5, activePreset, now + 1_000L))
                // Dropping only 3 km/h below limit (not <= limit - 5) and waiting 40s MUST NOT re-arm
                assertFalse(guard.onSpeedSample((limit - 3).coerceAtLeast(0), activePreset, now + 40_000L))
                assertFalse("Step $step must not re-arm above hysteresis band", guard.onSpeedSample(limit, activePreset, now + 41_000L))
                now += 41_000L
                totalFires++
            }
        }
        assertTrue("Expected multiple overspeed fires during fuzz ($totalFires)", totalFires >= 10)

        // Explicit OFF & preset switch immediate reset verification
        guard.reset()
        assertTrue(guard.onSpeedSample(80, SpeedLimitPreset.CITY_78, 1_000L))
        assertFalse(guard.onSpeedSample(80, SpeedLimitPreset.CITY_78, 2_000L))
        assertTrue("Preset change must reset hysteresis & cooldown immediately", guard.onSpeedSample(110, SpeedLimitPreset.HIGHWAY_108, 3_000L))
        assertFalse(guard.onSpeedSample(110, SpeedLimitPreset.OFF, 4_000L))
        assertTrue("Returning from OFF must arm immediately", guard.onSpeedSample(110, SpeedLimitPreset.HIGHWAY_108, 5_000L))
    }

    @Test
    fun fatigueRestTracker_500StepStatefulFuzzBridgesShortStopsResetsLongStopsAndSnoozes() {
        val tracker = FatigueRestTracker(
            stopResetMs = 15L * 60_000L,
            snoozeDurationMs = 30L * 60_000L,
            movingSpeedThresholdKmh = 3,
            maxMovingGapMs = 2L * 60_000L
        )
        // 1. Explicit <15m traffic-stop bridge vs >=15m reset + 30m snooze
        var t = 1_000L
        repeat(120) {
            tracker.onDrivingSample(speedKmh = 80, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
            t += 60_000L
        }
        // Short 10-minute fuel/traffic stop -> must bridge continuous driving time
        tracker.onDrivingSample(speedKmh = 0, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
        t += 10L * 60_000L
        val afterShortStop = tracker.onDrivingSample(speedKmh = 70, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
        assertTrue("10m stop must bridge driving time", afterShortStop.continuousMinutes >= 119)
        t += 60_000L
        val reminding = tracker.onDrivingSample(speedKmh = 70, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
        assertTrue("Should remind once >= 120 min reached", reminding.shouldRemind)

        // Snooze suppresses reminder for 30m while driving step-by-step, then resumes at +30m
        tracker.snooze(t)
        for (min in 1..29) {
            t += 60_000L
            val during = tracker.onDrivingSample(speedKmh = 70, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
            assertFalse("Snooze must silence reminder at +${min}m", during.shouldRemind)
        }
        t += 60_000L
        val afterSnooze = tracker.onDrivingSample(speedKmh = 70, hasFix = true, nowMonoMs = t, thresholdMinutes = 120)
        assertTrue("Reminder must resume once 30m snooze expires", afterSnooze.shouldRemind)

        // >=15m stop completely resets continuous driving time
        tracker.reset()
        t = 10_000L
        repeat(10) {
            tracker.onDrivingSample(60, true, t, 120)
            t += 60_000L
        }
        tracker.onDrivingSample(0, true, t, 120)
        val afterLongStop = tracker.onDrivingSample(0, true, t + 15L * 60_000L, 120)
        assertEquals(0L, afterLongStop.continuousDrivingMs)
        assertFalse(afterLongStop.shouldRemind)

        // 2. 500-step stateful fuzz with random moving/stops/snoozes/backwards clock/OFF threshold
        val rng = Random(0x5AFE_3003L)
        tracker.reset()
        var now = 500_000L
        for (step in 0 until 500) {
            val dt = when (rng.nextInt(10)) {
                0 -> -5_000L
                1 -> 16L * 60_000L
                2 -> 5L * 60_000L
                else -> 10_000L + rng.nextLong(50_000L)
            }
            now += dt
            val thresh = if (step % 83 == 0) 0 else if (rng.nextBoolean()) 120 else 180
            val hasFix = rng.nextInt(6) != 0
            val spd = if (rng.nextInt(4) == 0) 0 else rng.nextInt(130)
            val st = tracker.onDrivingSample(spd, hasFix, now, thresh)
            assertTrue("Step $step non-negative ms", st.continuousDrivingMs >= 0L)
            assertEquals("Step $step minutes match ms/60000", (st.continuousDrivingMs / 60_000L).toInt(), st.continuousMinutes)
            if (thresh == 0) {
                assertEquals(0L, st.continuousDrivingMs)
                assertFalse(st.shouldRemind)
            }
            if (st.shouldRemind && rng.nextBoolean()) {
                tracker.snooze(now)
            }
        }
    }

    @Test
    fun emergencyAudioGuard_500StepStatefulFuzzEnforcesRisingEdgeEscalationAndDismissSilence() {
        val rng = Random(0x5AFE_4004L)
        val guard = EmergencyAudioGuard()
        val alerts = listOf<EngineEmergencyAlert?>(null) + EngineEmergencyAlert.entries

        // Deterministic escalation & dismissal checks
        assertEquals(EngineEmergencyAlert.BATTERY_LOW, guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, null))
        assertNull("Same level must not re-chime", guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, null))
        assertEquals("Higher priority must escalate", EngineEmergencyAlert.ALTERNATOR_LOW, guard.onAlertState(EngineEmergencyAlert.ALTERNATOR_LOW, null))
        assertNull("Dismissed equal priority must stay silent", guard.onAlertState(EngineEmergencyAlert.VOLTAGE_HIGH, EngineEmergencyAlert.VOLTAGE_HIGH))
        assertEquals("Higher priority than dismissed must chime", EngineEmergencyAlert.OVERHEAT, guard.onAlertState(EngineEmergencyAlert.OVERHEAT, EngineEmergencyAlert.VOLTAGE_HIGH))
        assertNull("Clearing active resets guard", guard.onAlertState(null, null))
        assertEquals("Rising edge after clear chimes again", EngineEmergencyAlert.BATTERY_LOW, guard.onAlertState(EngineEmergencyAlert.BATTERY_LOW, null))

        guard.reset()
        var lastVisiblePriority = -1
        for (step in 0 until 500) {
            val active = alerts[rng.nextInt(alerts.size)]
            val dismissed = alerts[rng.nextInt(alerts.size)]
            val chimed = guard.onAlertState(active, dismissed)
            if (active == null) {
                assertNull("Step $step null active never chimes", chimed)
                lastVisiblePriority = -1
            } else if (!EngineThermalMonitor.shouldShowAlert(active, dismissed)) {
                assertNull("Step $step dismissed alert must stay silent", chimed)
                if (active.priority > lastVisiblePriority) lastVisiblePriority = active.priority
            } else if (chimed != null) {
                assertEquals("Step $step chimed must equal active", active, chimed)
                assertTrue("Step $step chime must strictly escalate ($lastVisiblePriority -> ${active.priority})", active.priority > lastVisiblePriority)
                lastVisiblePriority = active.priority
            } else {
                assertTrue("Step $step suppressed visible alert must not exceed last priority", active.priority <= lastVisiblePriority)
                if (active.priority < lastVisiblePriority) lastVisiblePriority = active.priority
            }
        }
    }

    @Test
    fun savedPlacesCatalog_300PlacePropertyFuzzEnforcesCapSanitizationBoundsAndLocaleGeoUriRoundtrip() {
        val rng = Random(0x5AFE_5005L)
        val prevLocale = Locale.getDefault()
        val hostileTokens = arrayOf("Дом", "Гараж", "СТО", "АЗС", "|", ";", "\n", "\u202E", "\u0000", "\u007F", " ", "\uD83D", "\uDE00", "7")

        try {
            // Invalid coordinate rejections: (0,0), NaN, Infinity, out-of-Mercator
            val invalidPlaces = listOf(
                SavedPlace("p0", "NullIsland", 0.0, 0.0),
                SavedPlace("p1", "NaNLat", Double.NaN, 86.0),
                SavedPlace("p2", "InfLon", 55.3, Double.POSITIVE_INFINITY),
                SavedPlace("p3", "NorthPole", 85.1, 86.0),
                SavedPlace("p4", "SouthPole", -85.1, 86.0),
                SavedPlace("p5", "BadLon", 55.3, 180.1),
                SavedPlace("p6", "NegBadLon", 55.3, -180.1)
            )
            assertTrue("All invalid coordinate places must be rejected", SavedPlacesCatalog.sanitizeList(invalidPlaces).isEmpty())
            for (bad in invalidPlaces) {
                assertEquals("", SavedPlacesCatalog.toGeoUri(bad))
            }

            // 300-place property fuzz
            for (batch in 0 until 60) {
                Locale.setDefault(if (batch % 2 == 0) Locale.US else Locale("ru", "RU"))
                val rawList = List(5 + rng.nextInt(10)) { idx ->
                    val rawLabel = buildString { repeat(1 + rng.nextInt(12)) { append(hostileTokens[rng.nextInt(hostileTokens.size)]) } }
                    val rawId = if (idx % 4 == 0) "id|$idx;bad\u202E" else "p_${batch}_$idx"
                    val lat = if (idx % 7 == 0) 90.0 else (-84.0 + rng.nextDouble() * 168.0).let { if (it == 0.0) 1.0 else it }
                    val lon = -179.0 + rng.nextDouble() * 358.0
                    SavedPlace(rawId, rawLabel, lat, lon, SavedPlaceIcon.entries[rng.nextInt(SavedPlaceIcon.entries.size)])
                }

                val clean = SavedPlacesCatalog.sanitizeList(rawList)
                assertTrue("Batch $batch cap <= 8", clean.size <= SavedPlacesCatalog.MAX_PLACES)
                assertEquals("Batch $batch sanitizeList idempotence", clean, SavedPlacesCatalog.sanitizeList(clean))

                // Encode/decode fixed-point idempotence
                val enc1 = SavedPlacesCatalog.encode(rawList)
                val dec1 = SavedPlacesCatalog.decode(enc1)
                assertEquals("Batch $batch encode/decode fixed-point", enc1, SavedPlacesCatalog.encode(dec1))
                assertEquals("Batch $batch decoded count", clean.size, dec1.size)

                for (p in dec1) {
                    assertTrue("Label length <= 18", p.label.length <= SavedPlacesCatalog.MAX_LABEL_LEN)
                    assertFalse("No delimiter '|' in label", '|' in p.label)
                    assertFalse("No delimiter ';' in label", ';' in p.label)
                    assertFalse("No BiDi RLO in label", '\u202E' in p.label)
                    assertFalse("No delimiter '|' in id", '|' in p.id)
                    assertFalse("No delimiter ';' in id", ';' in p.id)

                    // toGeoUri <-> YandexLinkParser.parseSharedText roundtrip under Locale.US & ru-RU
                    val geoUri = SavedPlacesCatalog.toGeoUri(p)
                    assertTrue("geo: URI must use dot decimal separator: $geoUri", geoUri.startsWith("geo:"))
                    val parsed = YandexLinkParser.parseSharedText(geoUri)
                    assertNotNull("YandexLinkParser failed to parse toGeoUri: $geoUri", parsed)
                    assertEquals("Lat mismatch for $geoUri", p.lat, parsed!!.destLat, 1e-5)
                    assertEquals("Lon mismatch for $geoUri", p.lon, parsed.destLon, 1e-5)
                }
            }
        } finally {
            Locale.setDefault(prevLocale)
        }
    }
}
