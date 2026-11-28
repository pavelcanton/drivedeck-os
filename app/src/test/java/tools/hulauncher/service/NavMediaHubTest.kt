package tools.hulauncher.service

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.service.AvrcpMediaParser
import tools.hulauncher.service.FallbackTransportMode
import tools.hulauncher.service.MediaNotificationListener
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.TransportControlsDelegate
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class NavMediaHubTest {

    private class FakeTransport(
        override var isAlive: Boolean = true,
        private val succeed: Boolean = true
    ) : TransportControlsDelegate {
        val events = mutableListOf<String>()
        override fun play(): Boolean {
            synchronized(events) { events += "play" }
            return succeed
        }
        override fun pause(): Boolean {
            synchronized(events) { events += "pause" }
            return succeed
        }
        override fun skipToNext(): Boolean {
            synchronized(events) { events += "next" }
            return succeed
        }
        override fun skipToPrevious(): Boolean {
            synchronized(events) { events += "prev" }
            return succeed
        }
    }

    // =========================================================================
    // 1. Exhaustive AvrcpMediaParser Matrix
    // =========================================================================

    @Test
    fun avrcpMediaParserExhaustiveActionTypePlaceholderAndCapMatrix() {
        // 1a. ACTION_BT_PLAY_STATUS: exhaustive bitmask check across all 256 Byte values (bit 0 == playing)
        for (raw in 0..255) {
            val expectedPlaying = (raw and 1) == 1
            val parsedByte = AvrcpMediaParser.parseLegacyMediaBroadcast(
                action = AvrcpMediaParser.ACTION_BT_PLAY_STATUS,
                playStatusAny = raw.toByte(),
                track = "Track $raw",
                artist = "Artist $raw"
            )
            assertNotNull("Byte status $raw must parse", parsedByte)
            assertEquals("BT bit-0 parity failed for byte $raw", expectedPlaying, parsedByte!!.isPlaying)
            assertEquals(AvrcpMediaParser.BT_PACKAGE, parsedByte.sourcePackage)

            val parsedInt = AvrcpMediaParser.parseLegacyMediaBroadcast(
                action = AvrcpMediaParser.ACTION_BT_PLAY_STATUS,
                playStatusAny = raw
            )
            assertEquals("BT bit-0 parity failed for int $raw", expectedPlaying, parsedInt!!.isPlaying)
        }
        // Booleans, Strings, non-finite numbers, overlong strings, and arbitrary objects on ACTION_BT_PLAY_STATUS
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = true)?.isPlaying)
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = false)?.isPlaying)
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = " 3 ")?.isPlaying)
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = "2")?.isPlaying)
        for (invalid in listOf<Any?>(null, Double.NaN, Float.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, "abc", "1" + " ".repeat(35), Any())) {
            assertNull(
                "Invalid BT play_status '$invalid' must return null",
                AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = invalid)
            )
        }

        // 1b. ACTION_AVRCP_PLAYER_STATUS: strictly 0=STOPPED, 1=PLAYING, 2=PAUSED; every other status rejected
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 0.toByte())?.isPlaying)
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1.toByte())?.isPlaying)
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 2.toByte())?.isPlaying)
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = "1")?.isPlaying)
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = false)?.isPlaying)
        for (badCode in listOf(-1, 3, 4, 5, 0xFE, 0xFF, 255)) {
            assertNull(
                "Unsupported AVRCP PLAY_STATUS=$badCode must be rejected",
                AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = badCode)
            )
        }
        for (invalid in listOf<Any?>(null, Double.NaN, Float.POSITIVE_INFINITY, "1" + " ".repeat(33), Any())) {
            assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = invalid))
        }

        // 1c. ACTION_AOSP_METACHANGED & ACTION_AOSP_PLAYSTATECHANGED valid matrix + unknown actions
        for (act in listOf(AvrcpMediaParser.ACTION_AOSP_METACHANGED, AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED)) {
            assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(act, playingAny = true)?.isPlaying)
            assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(act, playingAny = false)?.isPlaying)
            assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(act, playingAny = 1)?.isPlaying)
            assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(act, playingAny = 0)?.isPlaying)
            assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(act, playingAny = null, track = null, artist = null))
            assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(act, playingAny = "garbage", track = "   ", artist = "<unknown>"))
        }
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast("com.example.unrelated", playStatusAny = 1, playingAny = true, track = "Song"))

        // 1d. Placeholder sanitization & MAX_MEDIA_TEXT_LEN = 256 cap
        for (sentinel in listOf(null, "", "   ", "\t\n  ", "Not Provided", "  not provided  ", "NOT PROVIDED", "<unknown>", "  <UNKNOWN> ")) {
            assertNull("Sentinel '$sentinel' must sanitize to null", AvrcpMediaParser.sanitizeMediaText(sentinel))
        }
        // Legitimate literal titles that are NOT AOSP sentinels must NOT be censored
        assertEquals("Unknown", AvrcpMediaParser.sanitizeMediaText("  Unknown  "))
        assertEquals("No title", AvrcpMediaParser.sanitizeMediaText("No title"))
        assertEquals(
            "Bohemian Rhapsody",
            AvrcpMediaParser.firstMeaningfulText(null, "   ", "Not Provided", "<unknown>", "  Bohemian Rhapsody  ", "Fallback")
        )
        assertNull(AvrcpMediaParser.firstMeaningfulText("Not Provided", "<unknown>", "", "  "))

        // Exact 255 / 256 / 257 / 400 length cap AFTER trimming leading/trailing spaces
        val len255 = "A".repeat(255)
        val len256 = "B".repeat(256)
        val len257 = "C".repeat(257)
        assertEquals(255, AvrcpMediaParser.sanitizeMediaText("  $len255  ")?.length)
        assertEquals(256, AvrcpMediaParser.sanitizeMediaText("  $len256  ")?.length)
        assertEquals(AvrcpMediaParser.MAX_MEDIA_TEXT_LEN, AvrcpMediaParser.sanitizeMediaText("  $len257  ")?.length)
        assertEquals("Hello", AvrcpMediaParser.sanitizeMediaText("  Hello World  ", maxLen = 5))

        // 1e. parseAvrcpElementAttributes: MAX_AVRCP_ATTR_COUNT=16 cap (indices 0..f only; index 16='10' MUST NOT be read)
        val queriedKeys = mutableListOf<String>()
        val overflowingAttrs = mapOf<String, Any>(
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_f" to 1,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_f" to "  " + "T".repeat(300) + "  ",
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_a" to 2,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_a" to "HexTenArtist",
            // Index 16 ("10") lies strictly beyond MAX_AVRCP_ATTR_COUNT=16 and must NEVER overwrite index f!
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_10" to 1,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_10" to "OVERFLOW_MUST_NOT_BE_READ"
        )
        val parsedCapped = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = 1_000,
            attrIdProvider = { k -> queriedKeys += k; overflowingAttrs[k] },
            valueProvider = { k -> overflowingAttrs[k] as? String }
        )
        assertNotNull(parsedCapped)
        assertEquals(AvrcpMediaParser.MAX_MEDIA_TEXT_LEN, parsedCapped!!.title?.length)
        assertTrue(parsedCapped.title!!.all { it == 'T' })
        assertEquals("HexTenArtist", parsedCapped.artist)
        assertFalse("Index 16 ('10') must NEVER be queried", queriedKeys.any { it.endsWith("_10") })

        // Canonical prefixed key takes precedence over short-key fallback; invalid counts & album-only rejected
        val mixedKeys = mapOf<String, Any>(
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_0" to "Canonical Title",
            "ATTRIBUTE_ID_0" to 1,
            "VALUE_0" to "Shadowed Short Title",
            "ATTRIBUTE_ID_1" to 2,
            "VALUE_1" to "Short Fallback Artist"
        )
        val parsedMixed = AvrcpMediaParser.parseAvrcpElementAttributes(2.toByte(), { mixedKeys[it] }, { mixedKeys[it] as? String })
        assertEquals("Canonical Title", parsedMixed?.title)
        assertEquals("Short Fallback Artist", parsedMixed?.artist)

        for (badCount in listOf<Any?>(0, -1, -100, null, false, Double.NaN, Float.POSITIVE_INFINITY, "1" + " ".repeat(35), Any())) {
            assertNull(
                "Bad AVRCP countRaw=$badCount must return null",
                AvrcpMediaParser.parseAvrcpElementAttributes(badCount, { mixedKeys[it] }, { mixedKeys[it] as? String })
            )
        }
        assertEquals(
            "Canonical Title",
            AvrcpMediaParser.parseAvrcpElementAttributes(true, { mixedKeys[it] }, { mixedKeys[it] as? String })?.title
        )
        val albumAndPlaceholders = mapOf<String, Any>(
            "ATTRIBUTE_ID_0" to 3, "VALUE_0" to "Album Only",
            "ATTRIBUTE_ID_1" to 1, "VALUE_1" to "Not Provided",
            "ATTRIBUTE_ID_2" to 2, "VALUE_2" to "<unknown>"
        )
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(3, { albumAndPlaceholders[it] }, { albumAndPlaceholders[it] as? String }))

        // 1f. Exhaustive 16-row truth table for AvrcpMediaParser.isEmptyAospBtStub
        for (pkg in listOf("com.android.bluetooth", "COM.ANDROID.BLUETOOTH", "com.autochips.bluetooth", "ru.yandex.music", null)) {
            for (t in listOf(null, "Song")) {
                for (a in listOf(null, "Artist")) {
                    for (p in listOf(false, true)) {
                        val expected = pkg.equals("com.android.bluetooth", ignoreCase = true) && t == null && a == null && !p
                        assertEquals(
                            "isEmptyAospBtStub($pkg, $t, $a, $p)",
                            expected,
                            AvrcpMediaParser.isEmptyAospBtStub(pkg, t, a, p)
                        )
                    }
                }
            }
        }
    }

    /**
     * Strict regression oracle for AOSP broadcast non-finite `playingAny` extras.
     * Per IEEE-754 / JVM semantics, `Double.NaN.toInt()` evaluates to `0`, so a missing `.isFinite()`
     * check on `ACTION_AOSP_PLAYSTATECHANGED` / `ACTION_AOSP_METACHANGED` turns malformed `NaN` /
     * `Infinity` extras into `isPlaying = false` instead of rejecting them as `null`.
     */
    @Test
    fun avrcpAospBroadcastRejectsNonFinitePlayingNumbers() {
        for (act in listOf(AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED, AvrcpMediaParser.ACTION_AOSP_METACHANGED)) {
            for (nonFinite in listOf<Number>(Double.NaN, Float.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
                assertNull(
                    "Non-finite playingAny=$nonFinite on $act MUST return null (never coerce to isPlaying=false)",
                    AvrcpMediaParser.parseLegacyMediaBroadcast(action = act, playingAny = nonFinite)
                )
            }
        }
    }

    // =========================================================================
    // 2. NavMediaHub Multi-Threaded Deadlock Proof & Rising-Edge Stress Test
    // =========================================================================

    @Test
    fun navMediaHubCallbacksRunStrictlyOutsideStateLockZeroDeadlockAcrossAll4Triggers() {
        val crossThreadCompleted = AtomicInteger(0)
        val crossThreadDeadlocked = AtomicBoolean(false)
        lateinit var hub: NavMediaHub

        // Spawn a DIFFERENT thread inside onBtStartedPlaying that re-enters NavMediaHub!
        // Because Java synchronized locks are NOT reentrant across distinct threads, holding
        // stateLock while invoking onBtStartedPlaying WILL deterministically deadlock here!
        val crossThreadReenter: () -> Unit = {
            val worker = Thread {
                // Acquires stateLock via multiple mutating entry points
                val snap = hub.media.value
                assertNotNull(snap)
                hub.onExternalAudioTookFocus()
                hub.updateNavInstruction(NavInstruction("↑", "100 м", "пр. Ленина", "5 мин"))
                crossThreadCompleted.incrementAndGet()
            }
            worker.start()
            worker.join(3_000)
            if (worker.isAlive) {
                crossThreadDeadlocked.set(true)
                worker.interrupt()
            }
        }

        val broadcasts = mutableListOf<String>()
        hub = NavMediaHub(
            onSendBroadcast = { action ->
                synchronized(broadcasts) { broadcasts += action }
                // Prove onSendBroadcast ALSO runs strictly outside stateLock
                val t = Thread { hub.onExternalAudioTookFocus() }
                t.start()
                t.join(3_000)
                if (t.isAlive) {
                    crossThreadDeadlocked.set(true)
                    t.interrupt()
                }
            },
            onLaunchPreferredMusic = {
                val t = Thread { hub.onExternalAudioTookFocus() }
                t.start()
                t.join(3_000)
                if (t.isAlive) {
                    crossThreadDeadlocked.set(true)
                    t.interrupt()
                }
            },
            onBtStartedPlaying = crossThreadReenter
        )

        // Trigger 0: Idle playPause -> onLaunchPreferredMusic outside stateLock
        hub.playPause()
        assertFalse("onLaunchPreferredMusic must run outside stateLock", crossThreadDeadlocked.get())

        // Trigger 1: updateMediaSessionInternal rising edge
        val ymTransport = FakeTransport()
        hub.updateMediaSessionInternal(ymTransport, true, "Track 1", "Artist 1", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals("Trigger 1 (MediaSession rising edge) must fire once", 1, crossThreadCompleted.get())
        assertFalse("Deadlock detected on Trigger 1", crossThreadDeadlocked.get())
        // Staying playing must NOT re-fire rising edge
        hub.updateMediaSessionInternal(ymTransport, true, "Track 2", "Artist 1", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals("Metadata refresh while playing must NOT re-fire rising edge", 1, crossThreadCompleted.get())

        // Clear session back to idle
        hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)

        // Trigger 2: onFallbackNotificationPosted rising edge
        hub.onFallbackNotificationPosted("ru.yandex.music", "Fallback Song", "Band", hasViableController = false)
        assertEquals("Trigger 2 (Fallback notification rising edge) must fire once", 2, crossThreadCompleted.get())
        assertFalse("Deadlock detected on Trigger 2", crossThreadDeadlocked.get())
        hub.onFallbackNotificationRemoved("ru.yandex.music")

        // Trigger 3a: legacy AOSP METACHANGED rising edge
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_METACHANGED, playingAny = true, track = "Local MP3", artist = "Local")
        assertEquals("Trigger 3a (AOSP rising edge) must fire once", 3, crossThreadCompleted.get())
        assertFalse("Deadlock detected on Trigger 3a", crossThreadDeadlocked.get())

        // Trigger 3b: ROM BT play_status=3 takeover
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "Nightcall", artist = "Kavinsky")
        assertEquals("Trigger 3b (ROM BT play_status) must fire", 4, crossThreadCompleted.get())
        assertFalse("Deadlock detected on Trigger 3b", crossThreadDeadlocked.get())

        // Trigger 4: fallback playPause() resuming paused BT (note crossThreadReenter paused ROM BT via onExternalAudioTookFocus!)
        assertFalse("crossThreadReenter paused ROM BT cleanly", hub.media.value.isPlaying)
        hub.playPause()
        assertEquals("Trigger 4 (fallback playPause resume) must fire once", 5, crossThreadCompleted.get())
        assertFalse("Deadlock detected on Trigger 4", crossThreadDeadlocked.get())
        assertEquals(listOf(NavMediaHub.ACTION_XY_PLAY_PAUSE), broadcasts)
    }

    @Test
    fun navMediaHub1500ConcurrentReadWriteStressMaintainsStateInvariantsAndZeroDeadlocks() {
        val startedCounter = AtomicInteger(0)
        val broadcastCounter = AtomicInteger(0)
        val mediaKeyCounter = AtomicInteger(0)
        val hub = NavMediaHub(
            onSendBroadcast = { broadcastCounter.incrementAndGet() },
            onDispatchMediaKey = {
                mediaKeyCounter.incrementAndGet()
                true
            },
            onLaunchPreferredMusic = {},
            onBtStartedPlaying = { startedCounter.incrementAndGet() }
        )

        val threadCount = 6
        val opsPerThread = 250 // 6 * 250 = 1,500 concurrent operations
        val pool = Executors.newFixedThreadPool(threadCount)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val failure = AtomicReference<Throwable?>(null)

        try {
            // Thread 0: BT & AVRCP player status broadcasts
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 0 until opsPerThread) {
                        val action = if (i % 2 == 0) NavMediaHub.ACTION_BT_PLAY_STATUS else NavMediaHub.ACTION_AVRCP_PLAYER_STATUS
                        val status = when (i % 3) {
                            0 -> 1.toByte()
                            1 -> 2.toByte()
                            else -> 0.toByte()
                        }
                        hub.onLegacyMediaBroadcast(action, playStatusAny = status, track = "BT $i", artist = if (i % 4 == 0) null else "Artist $i")
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            // Thread 1: AVRCP element attributes + placeholder/oversized fuzz
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 0 until opsPerThread) {
                        val title = when (i % 5) {
                            0 -> "Not Provided"
                            1 -> "<unknown>"
                            2 -> "X".repeat(320)
                            else -> "  AVRCP Track $i  "
                        }
                        val attrs = mapOf<String, Any>(
                            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
                            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_0" to title,
                            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_1" to 2,
                            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_1" to "Artist $i"
                        )
                        hub.onAvrcpElementAttributes(2, { attrs[it] }, { attrs[it] as? String })
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            // Thread 2: MediaSession updates (Yandex Music + AOSP BT stub + disconnect)
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    val transport = FakeTransport()
                    for (i in 0 until opsPerThread) {
                        when (i % 4) {
                            0 -> hub.updateMediaSessionInternal(transport, true, "YM $i", "Кино", "ru.yandex.music", isPlaying = true, artwork = null)
                            1 -> hub.updateMediaSessionInternal(transport, true, "YM $i", "Кино", "ru.yandex.music", isPlaying = false, artwork = null)
                            2 -> hub.updateMediaSessionInternal(transport, true, "Not Provided", "<unknown>", "com.android.bluetooth", isPlaying = false, artwork = null)
                            else -> hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            // Thread 3: Fallback notifications + AOSP broadcasts + external audio focus
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 0 until opsPerThread) {
                        when (i % 4) {
                            0 -> hub.onFallbackNotificationPosted("ru.yandex.music", "Notif $i", "Band $i", hasViableController = false)
                            1 -> hub.onFallbackNotificationRemoved("ru.yandex.music")
                            2 -> hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_METACHANGED, playingAny = (i % 2 == 0), track = "AOSP $i", artist = null)
                            else -> hub.onExternalAudioTookFocus()
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            // Thread 4: Transport controls + listener toggle
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 0 until opsPerThread) {
                        when (i % 4) {
                            0 -> hub.playPause()
                            1 -> hub.nextTrack()
                            2 -> hub.previousTrack()
                            else -> hub.setListenerConnected(i % 8 != 3)
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            // Thread 5: Continuous reader asserting structural invariants on every observed snapshot
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (i in 0 until opsPerThread * 2) {
                        val snap = hub.media.value
                        if (snap.title.length > NavMediaHub.MAX_MEDIA_TEXT_LEN) {
                            error("Title exceeded MAX_MEDIA_TEXT_LEN: ${snap.title.length}")
                        }
                        if (snap.artist.length > NavMediaHub.MAX_MEDIA_TEXT_LEN) {
                            error("Artist exceeded MAX_MEDIA_TEXT_LEN: ${snap.artist.length}")
                        }
                        if (snap.title.equals("Not Provided", ignoreCase = true) || snap.title.equals("<unknown>", ignoreCase = true)) {
                            error("Placeholder leaked into title: '${snap.title}'")
                        }
                        if (snap.artist.equals("Not Provided", ignoreCase = true) || snap.artist.equals("<unknown>", ignoreCase = true)) {
                            error("Placeholder leaked into artist: '${snap.artist}'")
                        }
                        if (i % 10 == 0) Thread.yield()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }

            start.countDown()
            assertTrue("1,500-op NavMediaHub stress test timed out", done.await(15, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertNull("Concurrent NavMediaHub stress threw: ${failure.get()}", failure.get())
        assertTrue("Stress test must trigger real rising edges", startedCounter.get() > 0)
    }

    // =========================================================================
    // 3. Deterministic Arbitration, Pending AVRCP TTL, Transport & Stub Matrix
    // =========================================================================

    @Test
    fun navMediaHubArbitrationProtectedRomBtPendingAvrcpTtlAndFallbackTransport() {
        var nowMs = 10_000L
        val broadcasts = mutableListOf<String>()
        val mediaKeys = mutableListOf<Int>()
        var launchedMusic = 0
        var startedCount = 0

        val hub = NavMediaHub(
            onSendBroadcast = { broadcasts += it },
            onDispatchMediaKey = { code -> mediaKeys += code; true },
            onLaunchPreferredMusic = { launchedMusic++ },
            onBtStartedPlaying = { startedCount++ },
            clockMs = { nowMs }
        )
        val ymTransport = FakeTransport()
        val btTransport = FakeTransport()

        // 1. Cold-boot idle Play/Next/Prev launches preferred music app (no stray MEDIA_KEY or BT broadcast)
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(3, launchedMusic)
        assertTrue(broadcasts.isEmpty() && mediaKeys.isEmpty())
        assertFalse(hub.media.value.isPlaying)

        // 2. Active Yandex -> paused -> pre-play AVRCP metadata cached -> exact 60,000ms TTL succeeds, 60,001ms expires, backward clock expires
        hub.updateMediaSessionInternal(ymTransport, true, "Кукушка", "Кино", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals(1, startedCount)
        hub.updateMediaSessionInternal(ymTransport, true, "Кукушка", "Кино", "ru.yandex.music", isPlaying = false, artwork = null)

        fun pushAvrcp(title: String, artist: String?) {
            val map = mutableMapOf<String, Any>(
                "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
                "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_0" to title
            )
            val count = if (artist != null) {
                map["${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_1"] = 2
                map["${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_1"] = artist
                2
            } else 1
            hub.onAvrcpElementAttributes(count.toByte(), { map[it] }, { map[it] as? String })
        }

        // Metadata expired at 60,001 ms
        pushAvrcp("Expired Track", "Old Artist")
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        nowMs += NavMediaHub.PENDING_AVRCP_TTL_MS + 1L
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1.toByte())
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)
        assertFalse(hub.hasActiveTransport())

        // Metadata fresh at exact 60,000 ms boundary
        hub.updateMediaSessionInternal(ymTransport, true, "Кукушка", "Кино", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.updateMediaSessionInternal(ymTransport, true, "Кукушка", "Кино", "ru.yandex.music", isPlaying = false, artwork = null)
        pushAvrcp("Instant Crush", "Daft Punk")
        nowMs += NavMediaHub.PENDING_AVRCP_TTL_MS
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte())
        assertEquals("Instant Crush", hub.media.value.title)
        assertEquals("Daft Punk", hub.media.value.artist)
        assertTrue(hub.media.value.isBluetoothSource)

        // Backward clock delta discards pending AVRCP safely
        hub.updateMediaSessionInternal(ymTransport, true, "Кукушка", "Кино", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.updateMediaSessionInternal(ymTransport, true, "Кукушка", "Кино", "ru.yandex.music", isPlaying = false, artwork = null)
        pushAvrcp("Backwards Clock", "Time Traveler")
        nowMs -= 1L
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1.toByte())
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)

        // 3. Paused ROM BT (!hasActiveSession) survives paused non-BT MediaSession AND empty session cleanup AND non-playing AOSP
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "Nightcall", artist = "Kavinsky")
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse(hub.media.value.isPlaying)
        hub.updateMediaSessionInternal(ymTransport, true, "Background YM", "Кино", "ru.yandex.music", isPlaying = false, artwork = null)
        hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED, playingAny = true)
        hub.onFallbackNotificationPosted("ru.yandex.music", "Fallback", "Band", hasViableController = false)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)

        // New BT track without artist clears stale artist; same title preserves artist
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 1.toByte(), track = "  Nightcall  ", artist = null)
        assertEquals("Kavinsky", hub.media.value.artist)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "Resonance", artist = null)
        assertEquals("Resonance", hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)

        // Transport routes ONLY to XY BT broadcasts (0 MEDIA_KEY double dispatch)
        broadcasts.clear()
        mediaKeys.clear()
        hub.nextTrack()
        hub.previousTrack()
        hub.playPause()
        assertTrue(mediaKeys.isEmpty())
        assertEquals(
            listOf(NavMediaHub.ACTION_XY_NEXT_MEDIA, NavMediaHub.ACTION_XY_PREV_MEDIA, NavMediaHub.ACTION_XY_PLAY_PAUSE),
            broadcasts
        )

        // 4. Live BT MediaSession preserved across play_status heartbeats; dead transport drops to ROM BT; ended session resets to idle
        hub.updateMediaSessionInternal(btTransport, true, "AVRCP Live", "Phone", "com.android.bluetooth", isPlaying = true, artwork = null)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertTrue(hub.media.value.hasActiveSession)
        assertTrue(hub.hasActiveTransport())
        assertFalse(hub.media.value.isPlaying)
        hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        assertEquals("", hub.media.value.sourcePackage)

        val dyingBt = FakeTransport(isAlive = true)
        hub.updateMediaSessionInternal(dyingBt, true, "Stale", "Phone", "com.android.bluetooth", isPlaying = false, artwork = null)
        dyingBt.isAlive = false
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte())
        assertFalse(hub.media.value.hasActiveSession)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)

        // 5. Empty AOSP BT stub never hijacks idle or active Yandex Music; failing transport falls back cleanly
        hub.updateMediaSessionInternal(ymTransport, true, "Демоны", "10AGE", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.updateMediaSessionInternal(FakeTransport(), true, "Not Provided", "<unknown>", "com.android.bluetooth", isPlaying = false, artwork = null)
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Демоны", hub.media.value.title)

        // Failing non-BT transport falls back to MEDIA_KEY; failing MEDIA_KEY falls back to XY broadcast
        val failingTransport = FakeTransport(isAlive = true, succeed = false)
        val fallbackBroadcasts = mutableListOf<String>()
        val fallbackHub = NavMediaHub(
            onSendBroadcast = { fallbackBroadcasts += it },
            onDispatchMediaKey = { false }
        )
        fallbackHub.updateMediaSessionInternal(failingTransport, true, "Local", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        fallbackHub.playPause()
        fallbackHub.nextTrack()
        fallbackHub.previousTrack()
        assertEquals(listOf("pause", "next", "prev"), failingTransport.events)
        assertEquals(
            listOf(NavMediaHub.ACTION_XY_PLAY_PAUSE, NavMediaHub.ACTION_XY_NEXT_MEDIA, NavMediaHub.ACTION_XY_PREV_MEDIA),
            fallbackBroadcasts
        )

        // 6. MediaNotificationListener.isViableController & NavMediaHub static routing helpers
        for (state in listOf(null, PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR, PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED)) {
            assertFalse("Idle AOSP BT stub state=$state without metadata must not be viable",
                MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = false, playbackStateCode = state))
        }
        assertTrue(MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = false, playbackStateCode = PlaybackState.STATE_PLAYING))
        assertTrue(MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = false, playbackStateCode = PlaybackState.STATE_BUFFERING))
        assertTrue(MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = true, playbackStateCode = PlaybackState.STATE_PAUSED))
        assertFalse(MediaNotificationListener.isViableController("ru.yandex.music", hasMetadata = false, playbackStateCode = null))
        assertTrue(MediaNotificationListener.isViableController("ru.yandex.music", hasMetadata = false, playbackStateCode = PlaybackState.STATE_PAUSED))

        assertTrue(NavMediaHub.isBluetoothPackage("com.autochips.bluetooth"))
        assertTrue(NavMediaHub.isBluetoothPackage("com.xyauto.btmusic"))
        assertTrue(NavMediaHub.isBluetoothPackage("com.xyauto.bt"))
        assertFalse(NavMediaHub.isBluetoothPackage("com.subtle.player"))
        assertEquals("Яндекс Музыка", NavMediaHub.resolveSourceLabel("ru.yandex.music"))
        assertEquals("Spotify", NavMediaHub.resolveSourceLabel("com.spotify.music"))
        assertEquals("VK Музыка", NavMediaHub.resolveSourceLabel("com.vkontakte.android"))
        assertEquals("YouTube Music", NavMediaHub.resolveSourceLabel("com.google.android.apps.youtube.music"))
        assertEquals("Bluetooth Audio", NavMediaHub.resolveSourceLabel("com.autochips.bluetooth"))
        assertEquals("МЕДИА", NavMediaHub.resolveSourceLabel(""))
        assertEquals(FallbackTransportMode.XY_BT_BROADCAST, NavMediaHub.resolveFallbackTransport("", "Bluetooth Audio"))
        assertEquals(FallbackTransportMode.MEDIA_KEY, NavMediaHub.resolveFallbackTransport("com.subtle.player", "Player"))
    }

    @Test
    fun navMediaHub300StepRandomizedArbitrationFuzzerPreservesAllSafetyInvariants() {
        val rng = Random(20261128L)
        var nowMs = 1_000L
        val hub = NavMediaHub(
            onSendBroadcast = {},
            onDispatchMediaKey = { true },
            onLaunchPreferredMusic = {},
            onBtStartedPlaying = {},
            clockMs = { nowMs }
        )
        val ymTransport = FakeTransport()
        val btTransport = FakeTransport()

        repeat(300) { step ->
            nowMs += rng.nextInt(35_000).toLong()
            when (rng.nextInt(10)) {
                0 -> hub.updateMediaSessionInternal(ymTransport, true, "YM $step", "Artist $step", "ru.yandex.music", isPlaying = rng.nextBoolean(), artwork = null)
                1 -> hub.updateMediaSessionInternal(btTransport, true, "BT $step", "Phone", "com.android.bluetooth", isPlaying = rng.nextBoolean(), artwork = null)
                2 -> hub.updateMediaSessionInternal(FakeTransport(), true, "Not Provided", "<unknown>", "com.android.bluetooth", isPlaying = false, artwork = null)
                3 -> hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
                4 -> hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = (rng.nextInt(4)).toByte(), track = if (rng.nextBoolean()) "Track $step" else null, artist = if (rng.nextBoolean()) "Artist $step" else null)
                5 -> hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = (rng.nextInt(3)).toByte())
                6 -> {
                    val m = mapOf<String, Any>(
                        "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
                        "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_0" to if (rng.nextInt(5) == 0) "Not Provided" else "Song $step"
                    )
                    hub.onAvrcpElementAttributes(1, { m[it] }, { m[it] as? String })
                }
                7 -> hub.onFallbackNotificationPosted("ru.yandex.music", "Notif $step", "Artist", hasViableController = rng.nextBoolean())
                8 -> hub.onExternalAudioTookFocus()
                else -> {
                    hub.playPause()
                    if (rng.nextBoolean()) hub.setListenerConnected(rng.nextBoolean())
                }
            }

            val st = hub.media.value
            assertTrue("Step $step: title non-empty", st.title.isNotEmpty())
            assertTrue("Step $step: title capped <= 256", st.title.length <= NavMediaHub.MAX_MEDIA_TEXT_LEN)
            assertTrue("Step $step: artist capped <= 256", st.artist.length <= NavMediaHub.MAX_MEDIA_TEXT_LEN)
            assertFalse("Step $step: placeholder leaked into title", st.title.equals("Not Provided", ignoreCase = true) || st.title.equals("<unknown>", ignoreCase = true))
            assertFalse("Step $step: placeholder leaked into artist", st.artist.equals("Not Provided", ignoreCase = true) || st.artist.equals("<unknown>", ignoreCase = true))
        }
    }
}
