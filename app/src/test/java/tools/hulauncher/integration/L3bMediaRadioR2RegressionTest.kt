package tools.hulauncher.integration

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.NavInstruction
import tools.hulauncher.service.AvrcpMediaParser
import tools.hulauncher.service.MediaNotificationListener
import tools.hulauncher.service.MediaState
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.PackageUpdateTimeCache
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.TransportControlsDelegate
import tools.hulauncher.service.selectBestControllerLazy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * L3b-r2 remediation TDD regression suite covering all court-r1 blockers & nits:
 * BUG-048 x BUG-051, BUG-049 (dead-binder fallback & BT status toggles), BUG-050 (fallback + trackless AOSP),
 * BUG-120 (consecutive high surrogates), BUG-123 (mute branch unregistered guard),
 * CONCURRENCY-040 (single-use epoch commit), and PERF-017 (zero cold-miss main-thread PM IPC).
 */
class L3bMediaRadioR2RegressionTest {

    private class FakeTransport(
        override var isAlive: Boolean = true,
        private val succeed: Boolean = true,
        private val onCall: (() -> Unit)? = null
    ) : TransportControlsDelegate {
        override fun play(): Boolean { onCall?.invoke(); return succeed }
        override fun pause(): Boolean { onCall?.invoke(); return succeed }
        override fun skipToNext(): Boolean { onCall?.invoke(); return succeed }
        override fun skipToPrevious(): Boolean { onCall?.invoke(); return succeed }
    }

    @Test
    fun bug048_and_bug051_activeBtWithPlaceholderMetaPausesCleanlyOverEarlierPausedNonBt() {
        val clock = AtomicLong(10_000L)
        val hub = NavMediaHub(clockMs = { clock.get() })

        // 1) Older paused Yandex Music controller precedes active AOSP BT controller carrying AVRCP metadata
        hub.updateMediaSessionInternal(FakeTransport(), true, "YM Song", "Band", "ru.yandex.music", isPlaying = false, artwork = null)
        hub.onAvrcpElementAttributes(
            countRaw = 2,
            attrIdProvider = { k -> when (k) { "ATTRIBUTE_ID_0" -> 1; "ATTRIBUTE_ID_1" -> 2; else -> null } },
            valueProvider = { k -> when (k) { "VALUE_0" -> "Midnight City"; "VALUE_1" -> "M83"; else -> null } }
        )
        clock.addAndGet(1_000L)
        val btTransport = FakeTransport()
        val started = hub.updateMediaSessionInternalAccepted(
            btTransport, true, "Not Provided", "<unknown>", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = true, artwork = null
        )
        assertTrue(started)
        assertEquals("Midnight City", hub.media.value.title)
        assertEquals("M83", hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        // 2) BT transitions STATE_PLAYING -> STATE_PAUSED while older paused YM sits at index 0
        val controllers = listOf("ym_ctrl", "bt_ctrl")
        val winner = selectBestControllerLazy(
            controllers = controllers,
            readPkg = { if (it == "ym_ctrl") "ru.yandex.music" else AvrcpMediaParser.AOSP_BT_PACKAGE },
            readStateCode = { PlaybackState.STATE_PAUSED },
            readHasMeta = { it == "ym_ctrl" }, // BT has placeholder metadata -> hasMeta=false
            lastPublishedController = "bt_ctrl",
            hubActiveSourceIsBt = hub.media.value.isBluetoothSource
        )
        assertEquals("Paused active AOSP BT controller must NOT be dropped in favor of older paused YM", "bt_ctrl", winner)

        // 3) Applying BT pause with placeholder metadata must propagate isPlaying=false AND preserve AVRCP track!
        val pauseAccepted = hub.updateMediaSessionInternalAccepted(
            btTransport, true, "Not Provided", "<unknown>", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = false, artwork = null
        )
        assertTrue("Active AOSP BT pause with preserved AVRCP track must be accepted", pauseAccepted)
        assertFalse("NavMediaHub must transition to isPlaying=false on BT pause", hub.media.value.isPlaying)
        assertEquals("Preserved AVRCP title must NOT be wiped back to DEFAULT_TITLE on BT pause", "Midnight City", hub.media.value.title)
        assertEquals("M83", hub.media.value.artist)

        // 4) Negative check: cold idle AOSP BT stub with no active BT session must still be rejected!
        val coldWinner = selectBestControllerLazy(
            controllers = listOf("bt_stub"),
            readPkg = { AvrcpMediaParser.AOSP_BT_PACKAGE },
            readStateCode = { PlaybackState.STATE_PAUSED },
            readHasMeta = { false },
            lastPublishedController = null,
            hubActiveSourceIsBt = false
        )
        assertNull("Cold idle AOSP BT stub with no metadata must still be rejected", coldWinner)
    }

    @Test
    fun bug049_deadBinderFallbackAndBtStatusPlayPauseTogglesResetStaleProgress() {
        val clock = AtomicLong(10_000L)
        val mediaKeys = AtomicInteger(0)
        val hub = NavMediaHub(onDispatchMediaKey = { mediaKeys.incrementAndGet(); true }, clockMs = { clock.get() })

        // A) Dead Binder transition (BUG-121 -> fallback mode with hasActiveSession=false) MUST clear progress
        lateinit var dying: FakeTransport
        dying = FakeTransport(isAlive = true, succeed = false, onCall = { dying.isAlive = false })
        hub.updateMediaSessionInternal(dying, true, "Track A", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        assertTrue(hub.updateMediaPlaybackProgress(60_000L, 200_000L, monoMs = 10_000L, playbackSpeed = 1.5f))
        assertEquals(60_000L, hub.media.value.positionMs)

        hub.playPause()
        assertFalse(hub.media.value.hasActiveSession)
        assertEquals("Dead binder fallback must reset positionMs to 0", 0L, hub.media.value.positionMs)
        assertEquals("Dead binder fallback must reset durationMs to 0", 0L, hub.media.value.durationMs)
        assertEquals("Dead binder fallback must reset positionUpdatedAtMonoMs to 0", 0L, hub.media.value.positionUpdatedAtMonoMs)
        assertEquals("Dead binder fallback must reset playbackSpeed to 1f", 1f, hub.media.value.playbackSpeed, 1e-6f)

        // B) Progress-less ROM BT status pause/resume toggles on live BT session must clear stale pre-pause progress
        val btTransport = FakeTransport(isAlive = true)
        hub.updateMediaSessionInternal(btTransport, true, "BT Song", "Artist", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = true, artwork = null)
        assertTrue(hub.updateMediaPlaybackProgress(35_000L, 180_000L, monoMs = 20_000L, playbackSpeed = 1.25f))
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte()) // PAUSED
        assertFalse(hub.media.value.isPlaying)
        assertEquals("Progress-less BT pause broadcast must clear stale positionMs", 0L, hub.media.value.positionMs)
        assertEquals("Progress-less BT pause broadcast must clear stale anchor", 0L, hub.media.value.positionUpdatedAtMonoMs)
    }

    @Test
    fun bug050_tracklessLegacyAospBroadcastDoesNotWipeActiveFallbackOrMuteRadio() {
        val radioFocusCalls = AtomicInteger(0)
        val hub = NavMediaHub(onBtStartedPlaying = { radioFocusCalls.incrementAndGet() })

        // 1) Paused fallback notification + trackless ACTION_AOSP_PLAYSTATECHANGED(playing=true) -> MUST be ignored!
        assertTrue(
            hub.onFallbackNotificationPostedAccepted(
                sourcePackage = "ru.yandex.music", title = "Bohemian Rhapsody", artist = "Queen",
                hasViableController = false, isPlaying = false
            )
        )
        radioFocusCalls.set(0)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED, playingAny = true, track = "Not Provided")
        assertEquals("Trackless legacy broadcast must NOT wipe active fallback title", "Bohemian Rhapsody", hub.media.value.title)
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertFalse("Trackless legacy broadcast must NOT flip paused fallback to playing", hub.media.value.isPlaying)
        assertEquals("Trackless legacy broadcast must NOT fire onBtStartedPlaying / mute FM Radio", 0, radioFocusCalls.get())

        // 2) Actively playing fallback notification + trackless playing=false -> MUST be ignored!
        assertTrue(
            hub.onFallbackNotificationPostedAccepted(
                sourcePackage = "ru.yandex.music", title = "Active YM", artist = "Band",
                hasViableController = false, isPlaying = true
            )
        )
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED, playingAny = false)
        assertEquals("Active YM", hub.media.value.title)
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)

        // 3) Positive check: real trackful legacy AOSP broadcast still takes over cleanly with empty sourcePackage
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_METACHANGED, playingAny = true, track = "USB Track", artist = "USB")
        assertEquals("USB Track", hub.media.value.title)
        assertEquals("", hub.media.value.sourcePackage)
        // And subsequent trackless pause on that SAME legacy AOSP source works!
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED, playingAny = false)
        assertEquals("USB Track", hub.media.value.title)
        assertFalse(hub.media.value.isPlaying)
    }

    @Test
    fun bug120_bug123_concurrency040_perf017_courtNitsHardened() {
        // BUG-120: adjacent unpaired trailing high surrogates stripped cleanly
        assertNull(
            "Consecutive malformed trailing high surrogates must be stripped completely",
            MediaNotificationListener.boundNotifCharSequence("\uD83C\uD83C", maxLen = 2)
        )
        assertEquals("ok", MediaNotificationListener.boundNotifCharSequence("ok\uD83C\uD83C", maxLen = 4))

        // CONCURRENCY-040: 3-arg updateNavExtras consumes epoch (single-use commit)
        val hub = NavMediaHub()
        val epoch = hub.updateNavWithEpoch(NavInstruction("↑", "200 м", "пр. Ленина"), null, null)
        assertTrue(hub.updateNavExtras(epoch, null, null))
        assertFalse("Duplicate 3-arg updateNavExtras with already-committed epoch must return false", hub.updateNavExtras(epoch, null, null))

        // PERF-017: PackageUpdateTimeCache exposes non-blocking getIfCached(pkg) so Main Thread never runs cold-miss PM IPC
        val getIfCached = PackageUpdateTimeCache::class.java.declaredMethods.firstOrNull {
            it.name == "getIfCached" && !it.isSynthetic && it.parameterCount == 1
        }
        assertNotNull("PackageUpdateTimeCache must expose getIfCached(pkg) for lock-free Main-Thread cache peek", getIfCached)
        val cache = PackageUpdateTimeCache(4)
        assertNull(getIfCached!!.invoke(cache, "ru.yandex.yandexmaps"))
        cache.getOrLoad("ru.yandex.yandexmaps") { 777L }
        assertEquals(777L, getIfCached.invoke(cache, "ru.yandex.yandexmaps"))

        // BUG-123: mute branch of togglePlayMute() also refuses teardown after unregister()
        val termCalls = AtomicInteger(0)
        val radio = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = {},
            scheduler = { _, _ -> },
            clockMs = { 10_000L },
            onTerminateBroadcast = { termCalls.incrementAndGet() }
        )
        radio.togglePlayMute() // non-deferred playing
        assertTrue(radio.state.value.isPlaying)
        radio.unregister()
        termCalls.set(0)
        radio.togglePlayMute()
        assertEquals("Post-unregister togglePlayMute mute branch must emit 0 terminate broadcasts", 0, termCalls.get())
    }
}
