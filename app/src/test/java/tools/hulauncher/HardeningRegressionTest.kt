package tools.hulauncher

import android.app.Notification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.OsmTileHttpClient
import tools.hulauncher.data.TileDiskCache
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
}
