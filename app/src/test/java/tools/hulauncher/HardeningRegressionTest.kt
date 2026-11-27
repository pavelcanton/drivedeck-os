package tools.hulauncher

import android.app.Notification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.AppCatalogRepository
import tools.hulauncher.data.LauncherPrefs
import tools.hulauncher.data.OsmTileHttpClient
import tools.hulauncher.data.PrefsStore
import tools.hulauncher.data.QuickApp
import tools.hulauncher.data.SettingsBackupCodec
import tools.hulauncher.data.SettingsBackupSnapshot
import tools.hulauncher.data.TileDiskCache
import tools.hulauncher.domain.AutoBrightnessConfig
import tools.hulauncher.domain.AutoLaunchTarget
import tools.hulauncher.domain.CanLightEvent
import tools.hulauncher.domain.DayNightController
import tools.hulauncher.domain.KemerovoFmDirectory
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.MaintenanceConfig
import tools.hulauncher.domain.MaintenanceItemKind
import tools.hulauncher.domain.SpeedLimitPreset
import tools.hulauncher.domain.SpeedSource
import tools.hulauncher.domain.TextTintMode
import tools.hulauncher.domain.ThemeOverrideMode
import tools.hulauncher.domain.TripCardMode
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetPrefs
import tools.hulauncher.service.MediaNotificationListener
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.RadioServiceCommand
import tools.hulauncher.service.RadioSyncBroadcast
import tools.hulauncher.service.TelemetryService
import tools.hulauncher.service.TransportControlsDelegate
import java.io.File
import java.nio.file.Files

class HardeningRegressionTest {

    @Test
    fun tileDiskCachePruneEnforcesMaxDepthScanCapAndSkipsSymlinks() {
        val tempRoot = Files.createTempDirectory("lacetti-prune-hardening").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-prune-outside").toFile()
        try {
            val cacheRoot = File(tempRoot, "cache").apply { mkdirs() }
            val payload = ByteArray(1_024) { 0x42 }

            // Create 4 valid {z}/{x}/{y}.png tiles at exact depth 3 with staggered timestamps
            val oldTile = File(cacheRoot, "14/100/1.png").apply {
                parentFile?.mkdirs()
                writeBytes(payload)
                setLastModified(1_000L)
            }
            val midTile = File(cacheRoot, "14/100/2.png").apply {
                parentFile?.mkdirs()
                writeBytes(payload)
                setLastModified(2_000L)
            }
            val newTile1 = File(cacheRoot, "15/200/3.png").apply {
                parentFile?.mkdirs()
                writeBytes(payload)
                setLastModified(3_000L)
            }
            val newTile2 = File(cacheRoot, "15/200/4.png").apply {
                parentFile?.mkdirs()
                writeBytes(payload)
                setLastModified(4_000L)
            }

            // Plant a depth-4 nested PNG beyond {z}/{x}/{y}.png — MUST NOT be collected or deleted
            val deepTile = File(cacheRoot, "16/300/extra/deep.png").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(4_096) { 0x11 })
                setLastModified(500L)
            }

            // Plant external targets + symlinks (guarded cleanly when host OS forbids unprivileged symlinks)
            val outsideTargetFile = File(outsideDir, "user_photo.png").apply {
                writeBytes(ByteArray(4_096) { 0x22 })
                setLastModified(100L)
            }
            val outsideSubdir = File(outsideDir, "album").apply { mkdirs() }
            val outsideAlbumPng = File(outsideSubdir, "keep.png").apply {
                writeBytes(ByteArray(4_096) { 0x33 })
                setLastModified(100L)
            }
            val symlinkFile = File(cacheRoot, "14/100/link.png")
            val symlinkDir = File(cacheRoot, "17")
            val createdFileLink = runCatching {
                Files.createSymbolicLink(symlinkFile.toPath(), outsideTargetFile.toPath())
                true
            }.getOrDefault(false)
            val createdDirLink = runCatching {
                Files.createSymbolicLink(symlinkDir.toPath(), outsideSubdir.toPath())
                true
            }.getOrDefault(false)

            // Normal files are never misclassified as symlinks
            assertFalse(TileDiskCache.isSymbolicLinkSafe(oldTile))
            if (createdFileLink) assertTrue(TileDiskCache.isSymbolicLinkSafe(symlinkFile))
            if (createdDirLink) assertTrue(TileDiskCache.isSymbolicLinkSafe(symlinkDir))

            // Prune down to 2_500 B (target 85% = 2_125 B): 4 * 1_024 = 4_096 > 2_500 -> deletes 2 oldest depth-3 tiles
            val deleted = TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 2_500L, maxScanFiles = 100)
            assertEquals("Expected 2 oldest depth-3 tiles pruned", 2, deleted)
            assertFalse(oldTile.exists())
            assertFalse(midTile.exists())
            assertTrue(newTile1.exists())
            assertTrue(newTile2.exists())
            assertTrue("Depth-4 file beyond maxDepth(3) must not be touched", deepTile.exists())
            assertTrue("Outside symlink file target must never be deleted", outsideTargetFile.exists())
            assertTrue("Outside symlink directory child must never be deleted", outsideAlbumPng.exists())
            if (createdFileLink) {
                assertTrue("File symlink itself must be skipped by prune", Files.isSymbolicLink(symlinkFile.toPath()))
            }
            if (createdDirLink) {
                assertTrue("Directory symlink must not be traversed or removed", Files.isSymbolicLink(symlinkDir.toPath()))
            }

            // Scan cap test: 10 tiles in fresh root with maxScanFiles = 3 deletes at most 3 files
            val capRoot = File(tempRoot, "cap").apply { mkdirs() }
            for (i in 0 until 10) {
                File(capRoot, "12/50/$i.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(512) { i.toByte() })
                    setLastModified(1_000L + i * 100L)
                }
            }
            val cappedDeleted = TileDiskCache.pruneDirectory(capRoot, maxBytes = 100L, maxScanFiles = 3)
            assertTrue("Scan cap must bound deleted count to <= 3, got $cappedDeleted", cappedDeleted in 1..3)
            val remaining = File(capRoot, "12/50").listFiles()?.count { it.name.endsWith(".png") } ?: 0
            assertEquals(10 - cappedDeleted, remaining)
        } finally {
            tempRoot.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun osmTileHttpClientRetryAfterPreventsLongOverflowAndClampsBounds() {
        // Huge Retry-After values above Long.MAX_VALUE / 1_000 must clamp to MAX (300s), NEVER overflow negative to 30s
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs(Long.MAX_VALUE.toString(), streak = 0))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs("9223372036854776", streak = 0))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs("999999999", streak = 0))

        // Valid numeric headers clamp cleanly into [30s, 300s]
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("1", streak = 3))
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("30", streak = 0))
        assertEquals(120_000L, OsmTileHttpClient.computeRateLimitBackoffMs("  120  ", streak = 0))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs("300", streak = 0))

        // Missing, non-positive, or HTTP-date Retry-After falls back to bounded exponential backoff
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, streak = 0))
        assertEquals(60_000L, OsmTileHttpClient.computeRateLimitBackoffMs("0", streak = 1))
        assertEquals(120_000L, OsmTileHttpClient.computeRateLimitBackoffMs("-15", streak = 2))
        assertEquals(240_000L, OsmTileHttpClient.computeRateLimitBackoffMs("Wed, 21 Oct 2026 07:28:00 GMT", streak = 3))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, streak = 4))
        assertEquals(300_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, streak = 99))
    }

    @Test
    fun mediaNotificationListenerFallbackMarkersAndRemovalProtectLiveSources() {
        // Non-playback notifications (promos, recommendations, downloads) must be rejected
        assertFalse(
            MediaNotificationListener.isFallbackMediaNotification(
                isOngoing = false,
                category = null,
                hasMediaSessionExtra = false
            )
        )
        assertFalse(
            MediaNotificationListener.isFallbackMediaNotification(
                isOngoing = false,
                category = "promo",
                hasMediaSessionExtra = false
            )
        )

        // Genuine playback notifications pass via ongoing, CATEGORY_TRANSPORT, or EXTRA_MEDIA_SESSION
        assertTrue(
            MediaNotificationListener.isFallbackMediaNotification(
                isOngoing = true,
                category = null,
                hasMediaSessionExtra = false
            )
        )
        assertTrue(
            MediaNotificationListener.isFallbackMediaNotification(
                isOngoing = false,
                category = Notification.CATEGORY_TRANSPORT,
                hasMediaSessionExtra = false
            )
        )
        assertTrue(
            MediaNotificationListener.isFallbackMediaNotification(
                isOngoing = false,
                category = null,
                hasMediaSessionExtra = true
            )
        )

        // Exact key matching for fallback removal
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification(null, "k1"))
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification("k1", "k2"))
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification("k1", null))
        assertTrue(MediaNotificationListener.shouldClearFallbackNotification("k1", "k1"))

        // NavMediaHub clears fallback-owned state on removal without clobbering active sessions or BT Audio
        val hub = NavMediaHub(onSendBroadcast = {})
        hub.onFallbackNotificationPosted(
            sourcePackage = "ru.yandex.music",
            title = "Группа крови",
            artist = "Кино",
            hasViableController = false
        )
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)

        hub.onFallbackNotificationRemoved("ru.yandex.music")
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        assertEquals("", hub.media.value.sourcePackage)
        assertFalse(hub.media.value.isPlaying)

        // Live MediaSession must NOT be cleared by fallback removal
        val liveTransport = object : TransportControlsDelegate {
            override val isAlive = true
            override fun play() = true
            override fun pause() = true
            override fun skipToNext() = true
            override fun skipToPrevious() = true
        }
        hub.updateMediaSessionInternal(
            transport = liveTransport,
            hasSession = true,
            title = "Кукушка",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        hub.onFallbackNotificationRemoved("ru.yandex.music")
        assertTrue(hub.media.value.hasActiveSession)
        assertEquals("Кукушка", hub.media.value.title)
    }

    @Test
    fun navMediaHubFallbackPlayPauseNotifiesExternalAudioOnResumeOnly() {
        val broadcasts = mutableListOf<String>()
        var btStartedCalls = 0
        val hub = NavMediaHub(
            onSendBroadcast = { broadcasts += it },
            onBtStartedPlaying = { btStartedCalls++ }
        )

        // Start then pause ROM BT Audio
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Nightcall",
            artist = "Kavinsky"
        )
        assertEquals(1, btStartedCalls)
        hub.onLegacyMediaBroadcast(action = NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse(hub.media.value.isPlaying)

        // Resuming via fallback playPause() toggles isPlaying=true AND fires onBtStartedPlaying
        hub.playPause()
        assertTrue(hub.media.value.isPlaying)
        assertEquals(2, btStartedCalls)
        assertEquals(listOf(NavMediaHub.ACTION_XY_PLAY_PAUSE), broadcasts)

        // Pausing via fallback playPause() toggles isPlaying=false and does NOT fire onBtStartedPlaying
        hub.playPause()
        assertFalse(hub.media.value.isPlaying)
        assertEquals(2, btStartedCalls)
    }

    @Test
    fun radioExternalFocusCancelsDelayedOpenReassertsAndSavesPresetsOutsideLock() {
        val commands = mutableListOf<RadioServiceCommand>()
        val broadcasts = mutableListOf<RadioSyncBroadcast>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var savedFromOtherThreadOk = false
        lateinit var controller: RadioController

        controller = RadioController(
            initialFreqTenths = 1023,
            onSavePresetsTenths = { _ ->
                // Verify stateLock is NOT held while onSavePresetsTenths runs by reading from another thread
                val worker = Thread {
                    controller.reloadPresets(listOf(1018, 1023, 1043, 1058))
                    savedFromOtherThreadOk = true
                }
                worker.start()
                worker.join(2_000)
            },
            onDispatchCommand = { commands += it },
            onSendBroadcast = { broadcasts += it },
            scheduler = { delayMs, task -> scheduled += delayMs to task }
        )

        // 1. Arm delayed GalaRadio open re-asserts, then lose audio focus before timers fire
        controller.setFrequencyTenths(1058)
        controller.onRadioAppOpened()
        assertEquals(3, scheduled.size)

        controller.onExternalAudioTookFocus()
        assertFalse(controller.state.value.isPlaying)

        commands.clear()
        broadcasts.clear()
        scheduled.forEach { it.second.invoke() }
        assertTrue("Delayed open re-asserts must be cancelled after onExternalAudioTookFocus", commands.isEmpty())
        assertTrue("Delayed xy.update.freq re-asserts must not fire after focus loss", broadcasts.isEmpty())

        // 2. saveCurrentFreqToPreset invokes onSavePresetsTenths outside stateLock (no deadlock on reentrant thread)
        controller.saveCurrentFreqToPreset(0)
        assertTrue("onSavePresetsTenths must run outside stateLock", savedFromOtherThreadOk)
    }

    @Test
    fun telemetryServiceStartDispatchAllowsGnssOnlyAndUnregisteredRetries() {
        // Cold start and forced start always dispatch
        assertTrue(TelemetryService.shouldDispatchStart(false, false, true, false, false, false))
        assertTrue(TelemetryService.shouldDispatchStart(true, true, true, true, true, true))

        // Running with failed provider registration retries even without FINE
        assertTrue(TelemetryService.shouldDispatchStart(true, false, false, false, false, false))

        // Running with healthy COARSE-only skips redundant FGS spam
        assertFalse(TelemetryService.shouldDispatchStart(true, false, false, true, false, false))

        // Running with FINE + GPS ok + GNSS failed MUST dispatch so GNSS-only retry branch is reachable!
        assertTrue(TelemetryService.shouldDispatchStart(true, false, true, true, true, false))

        // Running with FINE + GPS failed MUST dispatch
        assertTrue(TelemetryService.shouldDispatchStart(true, false, true, true, false, false))

        // Running with FINE + GPS ok + GNSS ok skips redundant FGS spam
        assertFalse(TelemetryService.shouldDispatchStart(true, false, true, true, true, true))
    }

    private fun sampleSnapshot(skin: LauncherSkin = LauncherSkin.AMBIENT_HORIZON): SettingsBackupSnapshot =
        SettingsBackupSnapshot(
            skin = skin,
            accentHue = 205f,
            textTintMode = TextTintMode.DEFAULT,
            textHue = 195f,
            themeOverride = ThemeOverrideMode.AUTO,
            wallpaperEnabled = true,
            slotsBySkin = LauncherSkin.entries.associateWith { WidgetLayoutEngine.defaultSlotsFor(it) },
            pinnedPackages = QuickApp.DEFAULT_PINNED_PACKAGES,
            radioPresetsTenths = listOf(1018, 1023, 1043, 1058),
            speedLimitPreset = SpeedLimitPreset.HIGHWAY_108,
            autoLaunchTarget = AutoLaunchTarget.NONE,
            obdLiveEnabled = false,
            tripCardMode = TripCardMode.TRIP,
            maintenanceConfig = MaintenanceConfig(),
            totalGpsDistanceKm = 10.0,
            totalEngineSeconds = 3600L
        )

    @Test
    fun settingsBackupCodecWriteAtomicOverwritesExistingTargetViaBakAndRejectsSymlinks() {
        val tempDir = Files.createTempDirectory("lacetti-backup-atomic").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-backup-outside").toFile()
        try {
            val target = File(tempDir, "hulauncher/backup.json")
            val first = sampleSnapshot(LauncherSkin.AMBIENT_HORIZON).copy(vehicleName = "First Car")
            val second = sampleSnapshot(LauncherSkin.NIGHT_DRIVE).copy(vehicleName = "Second Car")

            assertTrue(SettingsBackupCodec.writeAtomic(target, first))
            assertEquals("First Car", SettingsBackupCodec.readBounded(target)!!.vehicleName)

            // Overwriting existing target exercises .bak swap + cleanup cleanly
            assertTrue(SettingsBackupCodec.writeAtomic(target, second))
            val restored = SettingsBackupCodec.readBounded(target)!!
            assertEquals(LauncherSkin.NIGHT_DRIVE, restored.skin)
            assertEquals("Second Car", restored.vehicleName)
            assertFalse(File(target.parentFile, "${target.name}.tmp").exists())
            assertFalse(File(target.parentFile, "${target.name}.bak").exists())

            // OS-guarded symlink rejection across parent, target, .tmp, and .bak
            val outsideFile = File(outsideDir, "secret.json").apply { writeText("""{"schemaVersion":3}""") }
            val symTarget = File(tempDir, "sym_target.json")
            if (runCatching { Files.createSymbolicLink(symTarget.toPath(), outsideFile.toPath()); true }.getOrDefault(false)) {
                assertFalse(SettingsBackupCodec.writeAtomic(symTarget, second))
                assertNull(SettingsBackupCodec.readBounded(symTarget))
            }
            val symParent = File(tempDir, "sym_parent")
            if (runCatching { Files.createSymbolicLink(symParent.toPath(), outsideDir.toPath()); true }.getOrDefault(false)) {
                val underSymParent = File(symParent, "backup.json")
                assertFalse(SettingsBackupCodec.writeAtomic(underSymParent, second))
                assertNull(SettingsBackupCodec.readBounded(File(symParent, "secret.json")))
            }
            val tmpParent = File(tempDir, "tmp_sym_dir").apply { mkdirs() }
            val symTmp = File(tmpParent, "backup.json.tmp")
            if (runCatching { Files.createSymbolicLink(symTmp.toPath(), outsideFile.toPath()); true }.getOrDefault(false)) {
                assertFalse(SettingsBackupCodec.writeAtomic(File(tmpParent, "backup.json"), second))
            }
            val bakParent = File(tempDir, "bak_sym_dir").apply { mkdirs() }
            val symBak = File(bakParent, "backup.json.bak")
            if (runCatching { Files.createSymbolicLink(symBak.toPath(), outsideFile.toPath()); true }.getOrDefault(false)) {
                assertFalse(SettingsBackupCodec.writeAtomic(File(bakParent, "backup.json"), second))
            }
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun settingsBackupCodecReadBoundedSizeBoundariesEmptyMissingAndDirectory() {
        val tempDir = Files.createTempDirectory("lacetti-backup-bounds").toFile()
        try {
            assertNull(SettingsBackupCodec.readBounded(File(tempDir, "missing.json")))
            assertNull(SettingsBackupCodec.readBounded(tempDir))

            val emptyFile = File(tempDir, "empty.json").apply { writeBytes(ByteArray(0)) }
            assertNull(SettingsBackupCodec.readBounded(emptyFile))

            val base = """{"schemaVersion":3,"skin":"NIGHT_DRIVE"}"""
            val exact64k = base + " ".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES - base.length)
            assertEquals(SettingsBackupCodec.MAX_BACKUP_BYTES, exact64k.toByteArray(Charsets.UTF_8).size)
            val exactFile = File(tempDir, "exact64k.json").apply { writeText(exact64k, Charsets.UTF_8) }
            val parsedExact = SettingsBackupCodec.readBounded(exactFile)
            assertNotNull(parsedExact)
            assertEquals(LauncherSkin.NIGHT_DRIVE, parsedExact!!.skin)

            val overByOneFile = File(tempDir, "over64k.json").apply { writeText("$exact64k ", Charsets.UTF_8) }
            assertEquals(SettingsBackupCodec.MAX_BACKUP_BYTES + 1, overByOneFile.length().toInt())
            assertNull(SettingsBackupCodec.readBounded(overByOneFile))
            assertNull(SettingsBackupCodec.decode("$exact64k "))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun settingsBackupCodecDecodeRejectsBadSchemaVersionsAndSanitizesHuesSlotsAndPins() {
        assertNull(SettingsBackupCodec.decode("""{"schemaVersion":0}"""))
        assertNull(SettingsBackupCodec.decode("""{"schemaVersion":-1}"""))
        assertNull(SettingsBackupCodec.decode("""{"schemaVersion":4}"""))
        assertNull(SettingsBackupCodec.decode("""{"skin":"NIGHT_DRIVE"}"""))

        val overlongSlot = "MAP_3D:1:L;".repeat(250) // > 2048 chars
        val manyPins = (1..12).joinToString(",") { "\"com.example.app$it\"" }
        val decoded = SettingsBackupCodec.decode(
            """
            {
              "schemaVersion": 3,
              "accentHue": -30.0,
              "textHue": 750.0,
              "slotsBySkin": { "AMBIENT_HORIZON": "$overlongSlot" },
              "pinnedPackages": ["com.example.app1", $manyPins]
            }
            """.trimIndent()
        )!!
        assertEquals(330f, decoded.accentHue, 0.01f)
        assertEquals(30f, decoded.textHue, 0.01f)
        assertEquals(
            WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.AMBIENT_HORIZON),
            decoded.slotsBySkin[LauncherSkin.AMBIENT_HORIZON]
        )
        assertEquals(8, decoded.pinnedPackages.size)
        assertEquals(8, decoded.pinnedPackages.distinct().size)

        // NaN hues fall back to defaults; explicit pinnedPackages=[] vs omitted defaults
        val nanAndEmptyPins = SettingsBackupCodec.decode(
            """{"schemaVersion":3,"accentHue":"NaN","textHue":"Infinity","pinnedPackages":[]}"""
        )!!
        assertEquals(205f, nanAndEmptyPins.accentHue, 0.01f)
        assertEquals(195f, nanAndEmptyPins.textHue, 0.01f)
        assertTrue(nanAndEmptyPins.pinnedPackages.isEmpty())

        val omittedPins = SettingsBackupCodec.decode("""{"schemaVersion":3}""")!!
        assertEquals(QuickApp.DEFAULT_PINNED_PACKAGES, omittedPins.pinnedPackages)
    }

    @Test
    fun settingsBackupCodecDecodeCapsRadioLabelsHandlesMissingMaintNanOdoAndBadWidgetPrefs() {
        val fortyLabels = (0 until 40).joinToString(",") { i -> "\"${880 + i * 5}\":\"St$i\"" }
        val decoded = SettingsBackupCodec.decode(
            """
            {
              "schemaVersion": 3,
              "radioCustomLabels": {$fortyLabels},
              "widgetPrefs": "not-an-object"
            }
            """.trimIndent()
        )!!
        assertEquals(KemerovoFmDirectory.MAX_CUSTOM_LABELS, decoded.radioCustomLabels.size)
        assertEquals(MaintenanceConfig(), decoded.maintenanceConfig)
        assertEquals(0.0, decoded.totalGpsDistanceKm, 1e-6)
        assertEquals(0L, decoded.totalEngineSeconds)
        assertEquals(WidgetPrefs(), decoded.widgetPrefs)

        val nanMaintAndPartialWp = SettingsBackupCodec.decode(
            """
            {
              "schemaVersion": 3,
              "maintenance": {
                "odometerBaseKm": "NaN",
                "totalGpsDistanceKm": "Infinity"
              },
              "widgetPrefs": {
                "speedSource": "OBD_WITH_GPS_FALLBACK"
              }
            }
            """.trimIndent()
        )!!
        assertEquals(0.0, nanMaintAndPartialWp.maintenanceConfig.odometerBaseKm, 1e-6)
        assertEquals(0.0, nanMaintAndPartialWp.totalGpsDistanceKm, 1e-6)
        assertEquals(0.0, nanMaintAndPartialWp.maintenanceConfig.grmStartOdoKm, 1e-6)
        assertEquals(SpeedSource.OBD_WITH_GPS_FALLBACK, nanMaintAndPartialWp.widgetPrefs.speedSource)
        assertEquals(WidgetPrefs.DEFAULT_OBD_GAUGE_SLOTS, nanMaintAndPartialWp.widgetPrefs.obdGaugeSlots)
    }

    @Test
    fun settingsBackupCodecEncodeSanitizesDirtySnapshotFields() {
        val dirty = sampleSnapshot().copy(
            accentHue = -45f,
            textHue = Float.NaN,
            pinnedPackages = listOf("bad pkg", "ru.yandex.music", "ru.yandex.music") +
                (1..10).map { "com.example.pkg$it" },
            radioPresetsTenths = listOf(100, 999, 1023, 5000),
            maintenanceConfig = MaintenanceConfig(odometerBaseKm = -50.0, serviceIntervalKm = 50),
            totalGpsDistanceKm = Double.NaN,
            totalEngineSeconds = -100L,
            autoBrightness = AutoBrightnessConfig(enabled = true, dayPercent = 500, nightPercent = -10),
            radioCustomLabels = mapOf(500 to "Invalid", 1023 to "My|FM=1\n234567890"),
            vehicleName = "  Lacetti\u0007\t2008  "
        )
        val decoded = SettingsBackupCodec.decode(SettingsBackupCodec.encode(dirty))!!
        assertEquals(315f, decoded.accentHue, 0.01f)
        assertEquals(205f, decoded.textHue, 0.01f)
        assertEquals(8, decoded.pinnedPackages.size)
        assertFalse("bad pkg" in decoded.pinnedPackages)
        assertEquals(listOf(1018, 999, 1023, 1058), decoded.radioPresetsTenths)
        assertEquals(0.0, decoded.maintenanceConfig.odometerBaseKm, 1e-6)
        assertEquals(MaintenanceConfig.MIN_INTERVAL_KM, decoded.maintenanceConfig.serviceIntervalKm)
        assertEquals(0.0, decoded.totalGpsDistanceKm, 1e-6)
        assertEquals(0L, decoded.totalEngineSeconds)
        assertEquals(AutoBrightnessConfig(enabled = true, dayPercent = 100, nightPercent = 10), decoded.autoBrightness)
        assertEquals(mapOf(1023 to "MyFM12345678"), decoded.radioCustomLabels)
        assertEquals("Lacetti 2008", decoded.vehicleName)
    }

    @Test
    fun launcherPrefsModelsSlotsFallbackAndVehicleNameSanitizationEdges() {
        val missingSkinPrefs = LauncherPrefs(skin = LauncherSkin.NIGHT_DRIVE, slotsBySkin = emptyMap())
        assertEquals(
            WidgetLayoutEngine.defaultSlotsFor(LauncherSkin.NIGHT_DRIVE),
            missingSkinPrefs.slotsForCurrentSkin()
        )

        // 256-char pre-cap drops content beyond index 256
        assertEquals("", LauncherPrefs.sanitizeVehicleName(" ".repeat(260) + "Lacetti"))
        // Trailing space left after 24-char cut is trimmed cleanly
        assertEquals(
            "12345678901234567890123",
            LauncherPrefs.sanitizeVehicleName("12345678901234567890123 567")
        )
        // Control chars \u0000..\u001F and \u007F stripped/collapsed
        val ctrl = "\u0000A\u0001\u001FB\u007FC"
        assertEquals("A B C", LauncherPrefs.sanitizeVehicleName(ctrl))
    }

    @Test
    fun quickAppForPackageCoversAllEightEntriesAndBluetoothAlias() {
        assertEquals(8, QuickApp.entries.size)
        for (app in QuickApp.entries) {
            assertTrue("QuickApp $app must have at least one candidate", app.candidates.isNotEmpty())
            for (pkg in app.candidates) {
                assertEquals("Candidate $pkg must resolve to $app", app, QuickApp.forPackage(pkg))
            }
        }
        assertEquals(QuickApp.BLUETOOTH_AUDIO, QuickApp.forPackage("com.android.bluetooth"))
        assertNull(QuickApp.forPackage(""))
        assertNull(QuickApp.forPackage("com.example.unknown"))
    }

    @Test
    fun quickAppFriendlyLabelsAndDefaultPinnedPackagesValidity() {
        val overrides = mapOf(
            "com.acloud.stub.extradio" to "Радио FM",
            "com.xyauto.radio" to "Радио FM",
            "com.zjinnova.zlink" to "ZLink",
            "com.zjinnova.zlink5" to "ZLink",
            "com.carlink.e" to "ZLink",
            "com.autochips.bluetooth" to "BT Audio",
            "com.xyauto.btmusic" to "BT Audio",
            "com.xyauto.bt" to "BT Audio",
            "com.ovz.carscanner.rustore" to "Car Scanner",
            "com.ovz.carscanner" to "Car Scanner",
            "com.xyauto.dspSetting" to "DSP Звук",
            "com.xyauto.eq" to "DSP Звук"
        )
        for ((pkg, expected) in overrides) {
            assertEquals(expected, QuickApp.friendlyLabelOverride(pkg))
            assertEquals(expected, QuickApp.friendlyFallbackLabel(pkg))
        }
        assertNull(QuickApp.friendlyLabelOverride("com.example.testapp"))

        assertEquals("Я.Карты", QuickApp.friendlyFallbackLabel("ru.yandex.yandexmaps"))
        assertEquals("Я.Музыка", QuickApp.friendlyFallbackLabel("ru.yandex.music"))
        assertEquals("Testapp", QuickApp.friendlyFallbackLabel("com.example.testapp"))

        val pinned = QuickApp.DEFAULT_PINNED_PACKAGES
        assertTrue(pinned.size in 1..8)
        assertEquals(pinned.size, pinned.distinct().size)
        for (pkg in pinned) {
            assertTrue("Default pinned $pkg must pass package validation", SettingsBackupCodec.isValidPackageName(pkg))
            assertNotNull("Default pinned $pkg must resolve to QuickApp", QuickApp.forPackage(pkg))
        }
    }

    @Test
    fun prefsStoreRadioCustomLabelsCodecEdgeCases() {
        assertEquals("", PrefsStore.encodeRadioCustomLabels(emptyMap()))
        assertTrue(PrefsStore.decodeRadioCustomLabels(null).isEmpty())
        assertTrue(PrefsStore.decodeRadioCustomLabels("").isEmpty())
        assertTrue(PrefsStore.decodeRadioCustomLabels("   ").isEmpty())

        // Exact 512-char boundary accepted vs 513-char rejected
        val prefix = "1023=Mayak|"
        val exact512 = prefix + "x".repeat(512 - prefix.length)
        val over513 = prefix + "x".repeat(513 - prefix.length)
        assertEquals(mapOf(1023 to "Mayak"), PrefsStore.decodeRadioCustomLabels(exact512))
        assertTrue(PrefsStore.decodeRadioCustomLabels(over513).isEmpty())

        // Malformed tokens skipped; duplicate frequency overwrites with later valid label
        val mixed = "=abc|1023=|abc=X|874=Low|1081=High|1023=First|1023=Second"
        assertEquals(mapOf(1023 to "Second"), PrefsStore.decodeRadioCustomLabels(mixed))
    }

    @Test
    fun appCatalogLaunchForPackagePrioritizesRequestedPackageExceptAospBluetoothStub() {
        val directCalls = mutableListOf<String>()
        val quickCalls = mutableListOf<QuickApp>()

        // 1. AOSP com.android.bluetooth stub redirects directly to QuickApp.BLUETOOTH_AUDIO without launchDirect
        val btRes = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "com.android.bluetooth",
            launchDirect = { directCalls += it; true },
            launchQuick = { quickCalls += it; true }
        )
        assertEquals(QuickApp.BLUETOOTH_AUDIO, btRes)
        assertTrue(directCalls.isEmpty())
        assertEquals(listOf(QuickApp.BLUETOOTH_AUDIO), quickCalls)

        // 2. Secondary candidates (2GIS, Spotify, Torque, Android Settings, XYAuto Radio) launch directly FIRST
        //    and STILL return their QuickApp group so LacettiApp hooks (Radio / OBD yield) fire!
        val secondaryCases = listOf(
            "ru.dublgis.dgismobile" to QuickApp.YANDEX_MAPS,
            "com.spotify.music" to QuickApp.YANDEX_MUSIC,
            "org.prowl.torque" to QuickApp.CAR_SCANNER,
            "com.android.settings" to QuickApp.SETTINGS,
            "com.xyauto.radio" to QuickApp.RADIO
        )
        for ((pkg, expectedQuick) in secondaryCases) {
            directCalls.clear()
            quickCalls.clear()
            val result = AppCatalogRepository.resolveAndLaunchPackage(
                packageName = pkg,
                launchDirect = { directCalls += it; true },
                launchQuick = { quickCalls += it; true }
            )
            assertEquals("Secondary package $pkg must return $expectedQuick", expectedQuick, result)
            assertEquals(listOf(pkg), directCalls)
            assertTrue("Must NOT hijack installed secondary package $pkg to primary candidate", quickCalls.isEmpty())
        }

        // 3. When requested package fails (uninstalled), falls back to QuickApp group
        directCalls.clear()
        quickCalls.clear()
        val fallbackRes = AppCatalogRepository.resolveAndLaunchPackage(
            packageName = "ru.dublgis.dgismobile",
            launchDirect = { directCalls += it; false },
            launchQuick = { quickCalls += it; true }
        )
        assertEquals(QuickApp.YANDEX_MAPS, fallbackRes)
        assertEquals(listOf("ru.dublgis.dgismobile"), directCalls)
        assertEquals(listOf(QuickApp.YANDEX_MAPS), quickCalls)

        // 4. Both direct and fallback fail -> null; non-QuickApp package returns null
        assertNull(
            AppCatalogRepository.resolveAndLaunchPackage(
                packageName = "org.prowl.torque",
                launchDirect = { false },
                launchQuick = { false }
            )
        )
        directCalls.clear()
        quickCalls.clear()
        assertNull(
            AppCatalogRepository.resolveAndLaunchPackage(
                packageName = "com.example.custom",
                launchDirect = { directCalls += it; true },
                launchQuick = { quickCalls += it; true }
            )
        )
        assertEquals(listOf("com.example.custom"), directCalls)
        assertTrue(quickCalls.isEmpty())
    }

    @Test
    fun dayNightParseThemeModeSettingNegativeSentinelReleasesOverride() {
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(null))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(0))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(-1))
        assertEquals(CanLightEvent.ReleaseOverride, DayNightController.parseThemeModeSetting(Int.MIN_VALUE))
        assertEquals(CanLightEvent.SetNight(false), DayNightController.parseThemeModeSetting(1))
        assertEquals(CanLightEvent.SetNight(true), DayNightController.parseThemeModeSetting(2))

        assertEquals(
            CanLightEvent.ReleaseOverride,
            DayNightController.parseCanLightSignal(
                action = "xy.android.action.update_theme",
                settingsThemeMode = -1
            )
        )
    }

    @Test
    fun serviceSchedulePresetIntervalsMatchCustomizerSingleSourceOfTruth() {
        assertEquals(listOf(5_000, 7_500, 10_000), MaintenanceItemKind.OIL.presetIntervalsKm)
        assertEquals(listOf(50_000, 60_000, 90_000), MaintenanceItemKind.GRM.presetIntervalsKm)
        assertEquals(listOf(15_000, 30_000, 45_000), MaintenanceItemKind.PLUGS_FILTERS.presetIntervalsKm)
        assertEquals(listOf(30_000, 40_000, 60_000), MaintenanceItemKind.BRAKE_FLUID.presetIntervalsKm)
        assertEquals(MaintenanceConfig.INTERVAL_KM_OPTIONS, MaintenanceItemKind.OIL.presetIntervalsKm)
        assertEquals(MaintenanceConfig.GRM_INTERVAL_KM_OPTIONS, MaintenanceItemKind.GRM.presetIntervalsKm)
        assertEquals(MaintenanceConfig.PLUGS_INTERVAL_KM_OPTIONS, MaintenanceItemKind.PLUGS_FILTERS.presetIntervalsKm)
        assertEquals(MaintenanceConfig.BRAKE_FLUID_INTERVAL_KM_OPTIONS, MaintenanceItemKind.BRAKE_FLUID.presetIntervalsKm)
    }
}
