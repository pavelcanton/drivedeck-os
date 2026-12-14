package tools.hulauncher.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.DriverAssistRules
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceTracker
import tools.hulauncher.domain.ObdMetricKind
import tools.hulauncher.domain.QuickActionKind
import tools.hulauncher.domain.RouteGeometryMath
import tools.hulauncher.domain.SafetyAlertsConfig
import tools.hulauncher.domain.SavedPlace
import tools.hulauncher.domain.SavedPlaceIcon
import tools.hulauncher.domain.SavedPlacesCatalog
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.SpeedoSubMetric
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TileValidation
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.TripCellKind
import tools.hulauncher.domain.WeatherDetailMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetMetricsEngine
import tools.hulauncher.domain.WidgetPrefs
import java.util.Locale
import kotlin.math.roundToLong
import kotlin.random.Random

class SettingsBackupAndRouteCodecPropertyFuzzTest {

    @Test
    fun settingsBackupCodec_200SeededSnapshotsRoundtripIdempotenceAndV1ToV5SchemaCompat() {
        val rng = Random(0xBAC0_1001L)
        val optionalKeys = listOf(
            "slotsBySkin", "pinnedPackages", "radioPresetsTenths", "speedLimitPreset",
            "autoLaunchTarget", "obdLiveEnabled", "tripCardMode", "warmupChimeEnabled",
            "autoBrightness", "radioCustomLabels", "maintenance", "vehicleName",
            "widgetPrefs", "safetyAlerts", "savedPlaces"
        )

        for (i in 0 until 200) {
            val snap = randomSnapshot(rng, hostile = (i % 4 == 0))
            val encoded1 = SettingsBackupCodec.encode(snap)
            val decoded1 = SettingsBackupCodec.decode(encoded1)
            assertNotNull("Case #$i decode failed", decoded1)
            decoded1!!

            // Fixed-point idempotence: encode(decode(encode(s))!!) == encode(s)
            val encoded2 = SettingsBackupCodec.encode(decoded1)
            assertEquals("Case #$i fixed-point encode mismatch", encoded1, encoded2)

            // Field-by-field canonical verification (catches field-swap mutants)
            assertEquals(snap.skin, decoded1.skin)
            val expAccentHue = if (snap.accentHue.isFinite()) ((snap.accentHue % 360f) + 360f) % 360f else 205f
            val expTextHue = if (snap.textHue.isFinite()) ((snap.textHue % 360f) + 360f) % 360f else 195f
            assertEquals("Case #$i accentHue", expAccentHue, decoded1.accentHue, 1e-4f)
            assertEquals("Case #$i textHue", expTextHue, decoded1.textHue, 1e-4f)
            assertEquals(snap.textTintMode, decoded1.textTintMode)
            assertEquals(snap.themeOverride, decoded1.themeOverride)
            assertEquals(snap.wallpaperEnabled, decoded1.wallpaperEnabled)
            for (skin in LauncherSkin.entries) {
                val expectedSlots = WidgetLayoutEngine.decode(WidgetLayoutEngine.encode(snap.slotsBySkin.getValue(skin)), skin)
                assertEquals("Case #$i slotsBySkin[$skin]", expectedSlots, decoded1.slotsBySkin[skin])
            }
            val safePkgRegex = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")
            val expPinned = snap.pinnedPackages.map { it.trim() }.filter { safePkgRegex.matches(it) }.distinct().take(SettingsBackupCodec.MAX_PINNED)
            assertEquals("Case #$i pinnedPackages", expPinned, decoded1.pinnedPackages)
            assertTrue("Case #$i pinned cap <= 8", decoded1.pinnedPackages.size <= SettingsBackupCodec.MAX_PINNED)
            assertTrue("Case #$i hostile pkg stripped", "bad pkg/.." !in decoded1.pinnedPackages)
            assertEquals(snap.speedLimitPreset, decoded1.speedLimitPreset)
            assertEquals(snap.autoLaunchTarget, decoded1.autoLaunchTarget)
            assertEquals(snap.obdLiveEnabled, decoded1.obdLiveEnabled)
            assertEquals(snap.tripCardMode, decoded1.tripCardMode)
            assertEquals(snap.warmupChimeEnabled, decoded1.warmupChimeEnabled)
            assertEquals(DriverAssistRules.sanitizeAutoBrightness(snap.autoBrightness), decoded1.autoBrightness)
            assertEquals(DriverAssistRules.sanitizeSafetyAlerts(snap.safetyAlerts), decoded1.safetyAlerts)
            assertEquals(SavedPlacesCatalog.sanitizeList(snap.savedPlaces), decoded1.savedPlaces)
            assertEquals(FmRadioPresets.normalize(snap.radioPresetsTenths), decoded1.radioPresetsTenths)
            assertEquals(KemerovoFmDirectory.sanitizeCustomLabelsMap(snap.radioCustomLabels), decoded1.radioCustomLabels)
            assertEquals(WidgetMetricsEngine.sanitize(snap.widgetPrefs), decoded1.widgetPrefs)
            assertEquals(LauncherPrefs.sanitizeVehicleName(snap.vehicleName), decoded1.vehicleName)
            assertEquals(MaintenanceTracker.sanitizeConfig(snap.maintenanceConfig), decoded1.maintenanceConfig)
            assertEquals(MaintenanceTracker.sanitizeKm(snap.totalGpsDistanceKm), decoded1.totalGpsDistanceKm, 1e-6)
            assertEquals(MaintenanceTracker.sanitizeEngineSeconds(snap.totalEngineSeconds), decoded1.totalEngineSeconds)

            // Backward compat v1..v4 with randomly omitted optional keys
            val root = JSONObject(encoded1)
            val v = 1 + (i % SettingsBackupCodec.SCHEMA_VERSION)
            root.put("schemaVersion", v)
            for (k in optionalKeys) {
                if (rng.nextInt(3) == 0) root.remove(k)
            }
            val compatDecoded = SettingsBackupCodec.decode(root.toString())
            assertNotNull("Case #$i schema v$v with omitted keys failed", compatDecoded)

            // Reject schemaVersion = 0 and SCHEMA_VERSION + 1 (v5)
            val v5 = JSONObject(encoded1).apply { put("schemaVersion", SettingsBackupCodec.SCHEMA_VERSION + 1) }
            assertNull("Case #$i v5 must be rejected", SettingsBackupCodec.decode(v5.toString()))
            val v0 = JSONObject(encoded1).apply { put("schemaVersion", 0) }
            assertNull("Case #$i v0 must be rejected", SettingsBackupCodec.decode(v0.toString()))
        }
    }

    private fun randomSnapshot(rng: Random, hostile: Boolean): SettingsBackupSnapshot {
        val slotsBySkin = LauncherSkin.entries.associateWith { skin ->
            val base = WidgetLayoutEngine.defaultSlotsFor(skin).shuffled(rng)
            base.map { slot ->
                slot.copy(
                    visible = rng.nextBoolean(),
                    size = tools.hulauncher.domain.WidgetSize.entries[rng.nextInt(tools.hulauncher.domain.WidgetSize.entries.size)]
                )
            }
        }
        val pinned = List(rng.nextInt(12)) { idx ->
            if (hostile && idx == 0) "bad pkg/.." else "com.example.app${rng.nextInt(20)}"
        }
        val presets = List(if (hostile) rng.nextInt(10) else FmRadioPresets.PRESET_COUNT) {
            if (hostile && rng.nextBoolean()) -50 else FmRadioPresets.MIN_TENTHS + rng.nextInt(FmRadioPresets.MAX_TENTHS - FmRadioPresets.MIN_TENTHS + 1)
        }
        val labels = buildMap {
            repeat(rng.nextInt(5)) {
                val freq = FmRadioPresets.MIN_TENTHS + rng.nextInt(200)
                put(freq, if (hostile) "\u202EХит\nFM\u0000" else "Радио ${rng.nextInt(99)}")
            }
        }
        val places = List(rng.nextInt(11)) { idx ->
            SavedPlace(
                id = if (hostile && idx == 0) "p|0;bad" else "place_$idx",
                label = if (hostile) "\u202EГараж|№$idx" else "Точка $idx",
                lat = if (hostile && idx == 1) Double.NaN else (rng.nextDouble() * 140.0 - 70.0),
                lon = if (hostile && idx == 2) 220.0 else (rng.nextDouble() * 340.0 - 170.0),
                icon = SavedPlaceIcon.entries[rng.nextInt(SavedPlaceIcon.entries.size)]
            )
        }
        val maint = MaintenanceConfig(
            odometerBaseKm = if (hostile) Double.NaN else rng.nextDouble() * 300_000.0,
            serviceIntervalKm = if (hostile) -10 else 5_000 + rng.nextInt(15_000),
            serviceIntervalHours = if (hostile) 99_999 else 150 + rng.nextInt(300),
            serviceStartOdoKm = rng.nextDouble() * 50_000.0,
            serviceStartEngineSec = rng.nextLong(0L, 1_000_000L),
            grmIntervalKm = 40_000 + rng.nextInt(60_000),
            grmStartOdoKm = rng.nextDouble() * 50_000.0,
            plugsIntervalKm = 15_000 + rng.nextInt(30_000),
            plugsStartOdoKm = rng.nextDouble() * 50_000.0,
            brakeFluidIntervalKm = 20_000 + rng.nextInt(40_000),
            brakeFluidStartOdoKm = rng.nextDouble() * 50_000.0,
            osagoExpiryEpochDay = if (rng.nextBoolean()) 0L else 20_000L + rng.nextLong(0L, 5_000L)
        )
        val widgetPrefs = WidgetPrefs(
            obdGaugeSlots = List(4) { ObdMetricKind.entries[rng.nextInt(ObdMetricKind.entries.size)] },
            tripObdStripSlots = List(4) { ObdMetricKind.entries[rng.nextInt(ObdMetricKind.entries.size)] },
            tripCells = List(4) { TripCellKind.entries[rng.nextInt(TripCellKind.entries.size)] },
            speedSource = SpeedSource.entries[rng.nextInt(SpeedSource.entries.size)],
            speedoSubMetric = SpeedoSubMetric.entries[rng.nextInt(SpeedoSubMetric.entries.size)],
            quickActionSlots = List(5) { QuickActionKind.entries[rng.nextInt(QuickActionKind.entries.size)] },
            weatherDetailMode = WeatherDetailMode.entries[rng.nextInt(WeatherDetailMode.entries.size)]
        )
        return SettingsBackupSnapshot(
            skin = LauncherSkin.entries[rng.nextInt(LauncherSkin.entries.size)],
            accentHue = if (hostile) Float.NaN else rng.nextFloat() * 360f,
            textTintMode = TextTintMode.entries[rng.nextInt(TextTintMode.entries.size)],
            textHue = if (hostile) -45f else rng.nextFloat() * 360f,
            themeOverride = ThemeOverrideMode.entries[rng.nextInt(ThemeOverrideMode.entries.size)],
            wallpaperEnabled = rng.nextBoolean(),
            slotsBySkin = slotsBySkin,
            pinnedPackages = pinned,
            radioPresetsTenths = presets,
            speedLimitPreset = SpeedLimitPreset.entries[rng.nextInt(SpeedLimitPreset.entries.size)],
            autoLaunchTarget = AutoLaunchTarget.entries[rng.nextInt(AutoLaunchTarget.entries.size)],
            obdLiveEnabled = rng.nextBoolean(),
            tripCardMode = TripCardMode.entries[rng.nextInt(TripCardMode.entries.size)],
            maintenanceConfig = maint,
            totalGpsDistanceKm = if (hostile) -5.0 else rng.nextDouble() * 50_000.0,
            totalEngineSeconds = if (hostile) -100L else rng.nextLong(0L, 5_000_000L),
            warmupChimeEnabled = rng.nextBoolean(),
            autoBrightness = AutoBrightnessConfig(
                enabled = rng.nextBoolean(),
                dayPercent = if (hostile) 999 else 20 + rng.nextInt(80),
                nightPercent = if (hostile) -10 else 10 + rng.nextInt(60)
            ),
            radioCustomLabels = labels,
            widgetPrefs = widgetPrefs,
            vehicleName = if (hostile) "\u202ELacetti\u0007 J200\n" else "Lacetti ${rng.nextInt(999)}",
            safetyAlerts = SafetyAlertsConfig(
                emergencyChimeEnabled = rng.nextBoolean(),
                overspeedChimeEnabled = rng.nextBoolean(),
                fatigueIntervalMinutes = if (hostile) 77 else SafetyAlertsConfig.ALLOWED_FATIGUE_MINUTES[rng.nextInt(3)]
            ),
            savedPlaces = places
        )
    }

    @Test
    fun routeRepositoryJsonAndPolyline5_200SeededRoutesUnderUsAndRuLocales() {
        val rng = Random(0xBAC0_2002L)
        val prevLocale = Locale.getDefault()
        try {
            for (i in 0 until 200) {
                Locale.setDefault(if (i % 2 == 0) Locale.US else Locale("ru", "RU"))
                val n = 2 + rng.nextInt(499) // 2..500 vertices
                val coords = DoubleArray(n * 2)
                var lat = when (i % 4) {
                    0 -> -0.0
                    1 -> 55.35 + rng.nextDouble() * 0.1
                    2 -> -33.86 + rng.nextDouble() * 0.1
                    else -> 80.0 + rng.nextDouble() * 4.0
                }
                var lon = when (i % 3) {
                    0 -> 179.95
                    1 -> -179.95
                    else -> -120.0 + rng.nextDouble() * 240.0
                }
                for (k in 0 until n) {
                    val latE5 = (lat * 1e5).roundToLong().coerceIn(-8_999_999L, 8_999_999L)
                    val lonE5 = (lon * 1e5).roundToLong().coerceIn(-17_999_999L, 17_999_999L)
                    coords[k * 2] = if (i % 7 == 0 && k == 0) -0.0 else latE5 / 1e5
                    coords[k * 2 + 1] = if (i % 7 == 0 && k == 0) -0.0 else lonE5 / 1e5
                    lat = (lat + (rng.nextDouble() - 0.5) * 0.005).coerceIn(-89.9, 89.9)
                    lon = (lon + (rng.nextDouble() - 0.5) * 0.005).coerceIn(-179.99, 179.99)
                }
                val cum = RouteGeometryMath.buildCumulativeDistancesMeters(coords)
                val totalDist = maxOf(cum.last().toDouble(), 100.0)
                val remDist = totalDist * rng.nextDouble()
                val eta = 60 + rng.nextInt(36_000)
                val remEta = rng.nextInt(eta + 1)
                val segIdx = rng.nextInt(n - 1)
                val rawLabel = if (i % 5 == 0) "\u202EУлица\tЛенина\n#${i}\u0000" else "Маршрут $i"
                val state = ActiveRouteState.Active(
                    label = rawLabel,
                    destLat = coords[(n - 1) * 2],
                    destLon = coords[(n - 1) * 2 + 1],
                    coordsLatLon = coords,
                    cumDistMeters = cum,
                    totalDistMeters = totalDist,
                    remainingDistMeters = remDist,
                    etaSeconds = eta,
                    remainingEtaSeconds = remEta,
                    progressSegmentIndex = segIdx,
                    isOfflineFallback = rng.nextBoolean(),
                    isOffRoute = rng.nextBoolean(),
                    updatedAtMs = 1_700_000_000_000L + i
                )

                val encoded = RouteRepository.encodeRouteJson(state)
                val decoded = RouteRepository.decodeRouteJson(encoded)
                assertNotNull("Route #$i decode failed", decoded)
                decoded!!
                assertEquals("Route #$i coords size", coords.size, decoded.coordsLatLon.size)
                for (k in coords.indices) {
                    assertEquals("Route #$i coord[$k]", coords[k], decoded.coordsLatLon[k], 1.5e-5)
                }
                assertTrue("Route #$i remainingDist <= totalDist", decoded.remainingDistMeters <= decoded.totalDistMeters)
                assertTrue("Route #$i remainingEta <= eta", decoded.remainingEtaSeconds <= decoded.etaSeconds)
                assertTrue("Route #$i segIdx in 0..n-2", decoded.progressSegmentIndex in 0..(n - 2))
                assertEquals("Route #$i destLat", state.destLat, decoded.destLat, 1e-6)
                assertEquals("Route #$i destLon", state.destLon, decoded.destLon, 1e-6)
                assertEquals("Route #$i fixed-point json", encoded, RouteRepository.encodeRouteJson(decoded))
            }
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun tileValidation_1000SeededRandomAndSingleByteMutatedPngAndWebpBuffersNeverThrowAndRespectBounds() {
        val rng = Random(0xBAC0_3003L)
        val seeds = listOf(
            makeMinimalPng(256, 256, 540),
            makeMinimalVp8(256, 256),
            makeMinimalVp8l(256, 256),
            makeMinimalVp8xAnmf(256, 256)
        )
        // Verify all 4 valid seed templates parse cleanly to 256x256
        for ((idx, seed) in seeds.withIndex()) {
            val packed = TileValidation.parseValidTileDimensions(seed)
            assertTrue("Seed template #$idx should validate (packed=$packed)", packed >= 0L)
            assertEquals(256, TileValidation.unpackWidth(packed))
            assertEquals(256, TileValidation.unpackHeight(packed))
        }

        for (i in 0 until 1_000) {
            val buf = when (i % 5) {
                0, 1, 2, 3 -> {
                    val copy = seeds[i % 4].copyOf()
                    val mutations = 1 + rng.nextInt(3)
                    repeat(mutations) {
                        val pos = rng.nextInt(copy.size)
                        copy[pos] = rng.nextInt(256).toByte()
                    }
                    if (rng.nextInt(6) == 0) copy.copyOf(rng.nextInt(copy.size)) else copy
                }
                else -> ByteArray(rng.nextInt(128)) { rng.nextInt(256).toByte() }
            }

            val pngPacked = TileValidation.parsePngDimensions(buf)
            if (pngPacked >= 0L) {
                assertTrue(TileValidation.unpackWidth(pngPacked) in 1..TileValidation.MAX_PNG_DIMENSION)
                assertTrue(TileValidation.unpackHeight(pngPacked) in 1..TileValidation.MAX_PNG_DIMENSION)
            }
            val webpPacked = TileValidation.parseWebpDimensions(buf)
            if (webpPacked >= 0L) {
                assertTrue(TileValidation.unpackWidth(webpPacked) in 1..TileValidation.MAX_WEBP_DIMENSION)
                assertTrue(TileValidation.unpackHeight(webpPacked) in 1..TileValidation.MAX_WEBP_DIMENSION)
            }
            val anyPacked = TileValidation.parseValidTileDimensions(buf)
            if (anyPacked >= 0L) {
                val maxD = maxOf(TileValidation.MAX_PNG_DIMENSION, TileValidation.MAX_WEBP_DIMENSION)
                assertTrue(TileValidation.unpackWidth(anyPacked) in 1..maxD)
                assertTrue(TileValidation.unpackHeight(anyPacked) in 1..maxD)
            }
        }
    }

    private fun makeMinimalPng(w: Int, h: Int, totalSize: Int): ByteArray {
        val out = ByteArray(totalSize)
        val hdr = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
        )
        System.arraycopy(hdr, 0, out, 0, hdr.size)
        out[16] = (w ushr 24).toByte(); out[17] = (w ushr 16).toByte(); out[18] = (w ushr 8).toByte(); out[19] = w.toByte()
        out[20] = (h ushr 24).toByte(); out[21] = (h ushr 16).toByte(); out[22] = (h ushr 8).toByte(); out[23] = h.toByte()
        out[24] = 8; out[25] = 6; out[26] = 0; out[27] = 0; out[28] = 0
        if (totalSize >= 33) {
            val crc = java.util.zip.CRC32().apply { update(out, 12, 17) }.value.toInt()
            out[29] = (crc ushr 24).toByte(); out[30] = (crc ushr 16).toByte(); out[31] = (crc ushr 8).toByte(); out[32] = crc.toByte()
        }
        if (totalSize >= 57) {
            val idatLen = totalSize - 57
            out[33] = (idatLen ushr 24).toByte(); out[34] = (idatLen ushr 16).toByte(); out[35] = (idatLen ushr 8).toByte(); out[36] = idatLen.toByte()
            writeAscii(out, 37, "IDAT")
            val idatCrcOff = 41 + idatLen
            val idatCrc = java.util.zip.CRC32().apply { update(out, 37, 4 + idatLen) }.value.toInt()
            out[idatCrcOff] = (idatCrc ushr 24).toByte(); out[idatCrcOff + 1] = (idatCrc ushr 16).toByte()
            out[idatCrcOff + 2] = (idatCrc ushr 8).toByte(); out[idatCrcOff + 3] = idatCrc.toByte()
            val iendOff = totalSize - 12
            writeAscii(out, iendOff + 4, "IEND")
            out[iendOff + 8] = 0xAE.toByte(); out[iendOff + 9] = 0x42; out[iendOff + 10] = 0x60; out[iendOff + 11] = 0x82.toByte()
        }
        return out
    }

    private fun makeMinimalVp8(w: Int, h: Int): ByteArray {
        val out = ByteArray(32)
        writeAscii(out, 0, "RIFF"); writeLe32(out, 4, 24); writeAscii(out, 8, "WEBP")
        writeAscii(out, 12, "VP8 "); writeLe32(out, 16, 12)
        out[20] = 0x30; out[21] = 0; out[22] = 0
        out[23] = 0x9D.toByte(); out[24] = 0x01; out[25] = 0x2A
        out[26] = (w and 0xFF).toByte(); out[27] = ((w ushr 8) and 0x3F).toByte()
        out[28] = (h and 0xFF).toByte(); out[29] = ((h ushr 8) and 0x3F).toByte()
        return out
    }

    private fun makeMinimalVp8l(w: Int, h: Int): ByteArray {
        val out = ByteArray(28)
        writeAscii(out, 0, "RIFF"); writeLe32(out, 4, 20); writeAscii(out, 8, "WEBP")
        writeAscii(out, 12, "VP8L"); writeLe32(out, 16, 8)
        out[20] = 0x2F
        val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14)
        writeLe32(out, 21, bits)
        return out
    }

    private fun makeMinimalVp8xAnmf(w: Int, h: Int): ByteArray {
        // RFC 9649 animated VP8X requires ANIM(8+6=14) + ANMF(8+16+VP8L(8+8)=40): total 84, riffSize=76
        val out = ByteArray(84)
        writeAscii(out, 0, "RIFF"); writeLe32(out, 4, 76); writeAscii(out, 8, "WEBP")
        writeAscii(out, 12, "VP8X"); writeLe32(out, 16, 10)
        out[20] = 0x02 // animation flag
        writeLe24(out, 24, w - 1); writeLe24(out, 27, h - 1)
        writeAscii(out, 30, "ANIM"); writeLe32(out, 34, 6)
        writeAscii(out, 44, "ANMF"); writeLe32(out, 48, 32)
        writeLe24(out, 52, 0); writeLe24(out, 55, 0)
        writeLe24(out, 58, w - 1); writeLe24(out, 61, h - 1)
        writeAscii(out, 68, "VP8L"); writeLe32(out, 72, 8)
        out[76] = 0x2F
        val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14)
        writeLe32(out, 77, bits)
        return out
    }

    private fun writeAscii(b: ByteArray, off: Int, s: String) {
        for (i in s.indices) b[off + i] = s[i].code.toByte()
    }

    private fun writeLe24(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v ushr 8) and 0xFF).toByte(); b[off + 2] = ((v ushr 16) and 0xFF).toByte()
    }

    private fun writeLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte(); b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
