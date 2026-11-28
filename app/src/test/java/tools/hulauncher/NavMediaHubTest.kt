package tools.hulauncher

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class NavMediaHubTest {

    private class FakeTransport(override var isAlive: Boolean = true) : TransportControlsDelegate {
        val events = mutableListOf<String>()
        override fun play(): Boolean {
            events += "play"
            return true
        }
        override fun pause(): Boolean {
            events += "pause"
            return true
        }
        override fun skipToNext(): Boolean {
            events += "next"
            return true
        }
        override fun skipToPrevious(): Boolean {
            events += "prev"
            return true
        }
    }

    @Test
    fun btAudioPlayStatusTakesOverCleanlyFromPausedYandexSession() {
        val broadcasts = mutableListOf<String>()
        val mediaKeys = mutableListOf<Int>()
        val hub = NavMediaHub(
            onSendBroadcast = { broadcasts += it },
            onDispatchMediaKey = { code ->
                mediaKeys += code
                true
            }
        )
        val yandexTransport = FakeTransport()

        // 1. Yandex Music active -> paused
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Звезда по имени Солнце",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        assertTrue(hub.media.value.hasActiveSession)
        assertTrue(hub.hasActiveTransport())
        assertTrue(hub.media.value.isPlaying)

        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Звезда по имени Солнце",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = false,
            artwork = null
        )
        assertFalse(hub.media.value.isPlaying)
        assertTrue(hub.media.value.hasActiveSession)

        // 2. BT Audio starts (bitmask play_status=3, no track metadata extras)
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte()
        )

        val state = hub.media.value
        assertFalse("BT takeover must clear hasActiveSession", state.hasActiveSession)
        assertFalse("BT takeover must clear stale MediaController transport", hub.hasActiveTransport())
        assertTrue(state.isPlaying)
        assertEquals(NavMediaHub.BT_PACKAGE, state.sourcePackage)
        assertEquals("Bluetooth Audio", state.sourceLabel)
        assertEquals("Bluetooth Audio", state.title)
        assertEquals("Подключено по BT", state.artist)
        assertNull(state.artwork)

        // 3. Transport controls must route exclusively to XYAuto BT broadcasts, never stale Yandex controller
        hub.nextTrack()
        hub.previousTrack()
        hub.playPause()

        assertTrue("Stale Yandex controller must NOT receive transport calls", yandexTransport.events.isEmpty())
        assertTrue("BT Audio fallback must NOT double-dispatch MediaKeyEvent", mediaKeys.isEmpty())
        assertEquals(
            listOf(
                NavMediaHub.ACTION_XY_NEXT_MEDIA,
                NavMediaHub.ACTION_XY_PREV_MEDIA,
                NavMediaHub.ACTION_XY_PLAY_PAUSE
            ),
            broadcasts
        )
    }

    @Test
    fun btAudioPauseUpdatesIsPlayingWithoutHijackingNonBtSession() {
        val hub = NavMediaHub(onSendBroadcast = {})
        val yandexTransport = FakeTransport()

        // Active Yandex session must ignore stray BT play_status=0 / play_status=2 broadcasts
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Группа крови",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 0.toByte())
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Группа крови", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)
        assertTrue(hub.media.value.hasActiveSession)

        // Now BT takes over with track metadata, then pauses via play_status=2 and play_status=0
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Nightcall",
            artist = "Kavinsky"
        )
        assertTrue(hub.media.value.isPlaying)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)
        assertFalse(hub.media.value.hasActiveSession)

        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse("BT play_status=2 must pause BT cleanly", hub.media.value.isPlaying)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)

        // Resume then stop via play_status=0
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 1.toByte())
        assertTrue(hub.media.value.isPlaying)
        assertEquals("Nightcall", hub.media.value.title)

        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 0.toByte())
        assertFalse("BT play_status=0 must stop BT cleanly", hub.media.value.isPlaying)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
    }

    @Test
    fun pausedNonBtMediaControllerDoesNotOverwriteActiveBtAudio() {
        val broadcasts = mutableListOf<String>()
        val hub = NavMediaHub(onSendBroadcast = { broadcasts += it })
        val yandexTransport = FakeTransport()

        // BT Audio actively playing
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte())
        assertTrue(hub.media.value.isPlaying)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)

        // Paused Yandex Music MediaController callback arrives (e.g. metadata/state refresh while paused)
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Старый трек",
            artist = "Яндекс",
            sourcePackage = "ru.yandex.music",
            isPlaying = false,
            artwork = null
        )

        val afterPausedYandex = hub.media.value
        assertEquals(NavMediaHub.BT_PACKAGE, afterPausedYandex.sourcePackage)
        assertEquals("Bluetooth Audio", afterPausedYandex.sourceLabel)
        assertEquals("Bluetooth Audio", afterPausedYandex.title)
        assertTrue(afterPausedYandex.isPlaying)
        assertFalse(afterPausedYandex.hasActiveSession)
        assertFalse(hub.hasActiveTransport())

        // All sessions destroyed while BT is playing must also preserve active BT Audio
        hub.updateMediaSessionInternal(
            transport = null,
            hasSession = false,
            title = null,
            artist = null,
            sourcePackage = null,
            isPlaying = false,
            artwork = null
        )
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)

        // Transport still routes to XYAuto BT
        hub.nextTrack()
        assertTrue(yandexTransport.events.isEmpty())
        assertEquals(listOf(NavMediaHub.ACTION_XY_NEXT_MEDIA), broadcasts)
    }

    @Test
    fun activeYandexPlaybackTakesOverCleanlyFromBtAudio() {
        val broadcasts = mutableListOf<String>()
        val hub = NavMediaHub(onSendBroadcast = { broadcasts += it })
        val yandexTransport = FakeTransport()

        // BT Audio actively playing
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte())
        assertTrue(hub.media.value.isPlaying)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)

        // User starts Yandex Music (isPlaying = true) -> takes over cleanly
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Кукушка",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )

        val state = hub.media.value
        assertTrue(state.hasActiveSession)
        assertTrue(hub.hasActiveTransport())
        assertTrue(state.isPlaying)
        assertEquals("ru.yandex.music", state.sourcePackage)
        assertEquals("Яндекс Музыка", state.sourceLabel)
        assertEquals("Кукушка", state.title)
        assertEquals("Кино", state.artist)

        hub.nextTrack()
        hub.playPause()
        assertEquals(listOf("next", "pause"), yandexTransport.events)
        assertTrue("Active MediaController must handle transport without BT fallback", broadcasts.isEmpty())
    }

    @Test
    fun pausedRomBtBlocksPausedNonBtHijackWhileActiveNonBtAndSessionBtSwitchCleanly() {
        val hub = NavMediaHub(onSendBroadcast = {})
        val yandexTransport = FakeTransport()
        val btSessionTransport = FakeTransport()

        // 1. ROM-owned BT Audio (!hasActiveSession) paused must NOT be hijacked by a background paused Yandex Music MediaSession
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Nightcall",
            artist = "Kavinsky"
        )
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse(hub.media.value.isPlaying)
        assertFalse(hub.media.value.hasActiveSession)

        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Пачка сигарет",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = false,
            artwork = null
        )
        assertEquals("Paused ROM BT Audio must stay protected from paused non-BT MediaSession", NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)
        assertFalse(hub.media.value.hasActiveSession)

        // 2. Actively playing non-BT MediaSession takes over cleanly from paused ROM BT
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Пачка сигарет",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Пачка сигарет", hub.media.value.title)
        assertTrue(hub.media.value.hasActiveSession)

        // 3. Real MediaSession-owned paused BT (hasActiveSession == true) still allows non-BT session switch
        hub.updateMediaSessionInternal(
            transport = btSessionTransport,
            hasSession = true,
            title = "BT Session Track",
            artist = "Phone",
            sourcePackage = NavMediaHub.BT_PACKAGE,
            isPlaying = false,
            artwork = null
        )
        assertTrue(hub.media.value.hasActiveSession)
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Звезда по имени Солнце",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = false,
            artwork = null
        )
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Звезда по имени Солнце", hub.media.value.title)

        // Clearing all sessions resets to default idle prompt
        hub.updateMediaSessionInternal(null, false, null, null, null, false, null)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        assertEquals("", hub.media.value.sourcePackage)
        assertFalse(hub.media.value.hasActiveSession)

        // Bluetooth package matcher hygiene
        assertTrue(NavMediaHub.isBluetoothPackage("com.autochips.bluetooth"))
        assertTrue(NavMediaHub.isBluetoothPackage("com.xyauto.btmusic"))
        assertTrue(NavMediaHub.isBluetoothPackage("com.xyauto.bt"))
        assertFalse(NavMediaHub.isBluetoothPackage("com.subtle.player"))
        assertFalse(NavMediaHub.isBluetoothPackage("ru.yandex.music"))
        assertFalse(NavMediaHub.isBluetoothPackage(""))
    }

    @Test
    fun emptyMediaSessionPreservesPausedRomBtButClearsEndedBtMediaSession() {
        val hub = NavMediaHub(onSendBroadcast = {})
        val btSessionTransport = FakeTransport()

        // 1. ROM-broadcast BT Audio (!hasActiveSession) that is paused must survive unrelated MediaSession cleanup
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Nightcall",
            artist = "Kavinsky"
        )
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 2.toByte()
        )
        assertFalse(hub.media.value.isPlaying)
        assertFalse(hub.media.value.hasActiveSession)

        hub.updateMediaSessionInternal(null, false, null, null, null, false, null)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)
        assertFalse(hub.media.value.isPlaying)
        assertFalse(hub.media.value.hasActiveSession)

        // 2. Real MediaSession-owned BT Audio (hasActiveSession == true) that ends must reset cleanly to idle
        hub.updateMediaSessionInternal(
            transport = btSessionTransport,
            hasSession = true,
            title = "AVRCP Track",
            artist = "Phone",
            sourcePackage = NavMediaHub.BT_PACKAGE,
            isPlaying = true,
            artwork = null
        )
        assertTrue(hub.media.value.hasActiveSession)
        assertTrue(hub.media.value.isPlaying)

        hub.updateMediaSessionInternal(null, false, null, null, null, false, null)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        assertEquals(MediaState.DEFAULT_ARTIST, hub.media.value.artist)
        assertEquals("", hub.media.value.sourcePackage)
        assertFalse(hub.media.value.isPlaying)
        assertFalse(hub.media.value.hasActiveSession)
        assertFalse(hub.hasActiveTransport())
    }

    @Test
    fun btTrackChangeWithoutArtistResetsStaleArtistWhileSameTitlePreservesIt() {
        val hub = NavMediaHub(onSendBroadcast = {})

        // Initial track with artist
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Nightcall",
            artist = "Kavinsky"
        )
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)

        // Heartbeat with omitted title/artist or same title must keep current artist
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 1.toByte()
        )
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)

        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 1.toByte(),
            track = "Nightcall",
            artist = null
        )
        assertEquals("Kavinsky", hub.media.value.artist)

        // New track while playing without artist must reset artist to BT_DEFAULT_ARTIST (never leak "Kavinsky")
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Resonance",
            artist = null
        )
        assertEquals("Resonance", hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        // New track while paused without artist also resets artist cleanly
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Resonance",
            artist = "HOME"
        )
        assertEquals("HOME", hub.media.value.artist)

        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 2.toByte(),
            track = "Sunset",
            artist = "   "
        )
        assertEquals("Sunset", hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)
        assertFalse(hub.media.value.isPlaying)
    }

    @Test
    fun legacyAospTrackChangeWithoutArtistClearsStaleArtist() {
        val hub = NavMediaHub(onSendBroadcast = {})

        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Track 1",
            artist = "Artist 1"
        )
        assertEquals("Track 1", hub.media.value.title)
        assertEquals("Artist 1", hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        // Playstate-only broadcast preserves existing track and artist
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED,
            playingAny = false
        )
        assertEquals("Track 1", hub.media.value.title)
        assertEquals("Artist 1", hub.media.value.artist)
        assertFalse(hub.media.value.isPlaying)

        // New track without artist clears stale non-BT artist to empty string
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Track 2",
            artist = null
        )
        assertEquals("Track 2", hub.media.value.title)
        assertEquals("", hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)
    }

    @Test
    fun aospBroadcastInteractionsWithActiveAndPausedBtAudio() {
        val broadcasts = mutableListOf<String>()
        val mediaKeys = mutableListOf<Int>()
        val hub = NavMediaHub(
            onSendBroadcast = { broadcasts += it },
            onDispatchMediaKey = { code ->
                mediaKeys += code
                true
            }
        )

        // 1. Active BT Audio must ignore non-playing AOSP & titleless playstatechanged(true)
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Nightcall",
            artist = "Kavinsky"
        )
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = false,
            track = "Stale MP3",
            artist = "Old Band"
        )
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = null,
            track = "Metadata Only",
            artist = "Unknown"
        )
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED,
            playingAny = true
        )
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        // 2. Paused BT Audio must also ignore non-playing AOSP & titleless playstatechanged(true)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertFalse(hub.media.value.isPlaying)

        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = false,
            track = "Background MP3",
            artist = "Background"
        )
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED,
            playingAny = true
        )
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)
        assertFalse(hub.media.value.isPlaying)

        // 3. Actively playing AOSP broadcast with track title takes over cleanly off BT & routes via MEDIA_KEY
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Local MP3",
            artist = null
        )
        val afterAosp = hub.media.value
        assertEquals("", afterAosp.sourcePackage)
        assertEquals("МЕДИА", afterAosp.sourceLabel)
        assertEquals("Local MP3", afterAosp.title)
        assertEquals("", afterAosp.artist)
        assertTrue(afterAosp.isPlaying)

        hub.nextTrack()
        assertTrue("AOSP takeover must NOT route to XYAuto BT broadcasts", broadcasts.isEmpty())
        assertEquals(1, mediaKeys.size)

        // 4. Stray paused BT broadcast with track title must NOT hijack active AOSP playback
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 2.toByte(),
            track = "Old BT Track",
            artist = "BT Artist"
        )
        assertEquals("", hub.media.value.sourcePackage)
        assertEquals("Local MP3", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)
    }

    @Test
    fun concurrentBtPlayStatusPreservesLiveBtMediaSessionAndClearsWhenSessionEnds() {
        val broadcasts = mutableListOf<String>()
        val hub = NavMediaHub(onSendBroadcast = { broadcasts += it })
        val btTransport = FakeTransport(isAlive = true)

        // 1. Real BT AVRCP MediaSession is active
        hub.updateMediaSessionInternal(
            transport = btTransport,
            hasSession = true,
            title = "AVRCP Track",
            artist = "Phone",
            sourcePackage = "com.android.bluetooth",
            isPlaying = true,
            artwork = null
        )

        // 2. Concurrent ROM play_status heartbeats (playing & paused) must preserve live BT MediaSession
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte())
        assertTrue(hub.media.value.hasActiveSession)
        assertTrue(hub.hasActiveTransport())
        assertEquals("com.android.bluetooth", hub.media.value.sourcePackage)
        assertEquals("AVRCP Track", hub.media.value.title)
        assertEquals("Phone", hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte())
        assertTrue(hub.media.value.hasActiveSession)
        assertTrue(hub.hasActiveTransport())
        assertEquals("com.android.bluetooth", hub.media.value.sourcePackage)
        assertFalse(hub.media.value.isPlaying)

        // Transport still routes through the live BT MediaController, not XYAuto fallback
        hub.nextTrack()
        assertEquals(listOf("next"), btTransport.events)
        assertTrue(broadcasts.isEmpty())

        // 3. When BT MediaSession disconnects, hub resets cleanly to idle (not stuck as ROM BT)
        hub.updateMediaSessionInternal(null, false, null, null, null, false, null)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        assertEquals("", hub.media.value.sourcePackage)
        assertFalse(hub.media.value.isPlaying)
        assertFalse(hub.media.value.hasActiveSession)
        assertFalse(hub.hasActiveTransport())

        // 4. If BT MediaController transport dies, play_status=3 cleanly takes over as ROM BT
        val deadTransport = FakeTransport(isAlive = true)
        hub.updateMediaSessionInternal(
            transport = deadTransport,
            hasSession = true,
            title = "Stale AVRCP",
            artist = "Phone",
            sourcePackage = "com.android.bluetooth",
            isPlaying = false,
            artwork = null
        )
        deadTransport.isAlive = false
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte())
        assertFalse(hub.media.value.hasActiveSession)
        assertFalse(hub.hasActiveTransport())
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)
    }

    @Test
    fun whitespaceTrimmedInBroadcastsAndSessionsAndListenerDisconnectClearsSession() {
        val hub = NavMediaHub(onSendBroadcast = {})
        val yandexTransport = FakeTransport()

        // 1. BT broadcast trims whitespace and does not falsely trigger titleChanged on padded repeat
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "  Nightcall  ",
            artist = "  Kavinsky  "
        )
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)

        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 1.toByte(),
            track = "Nightcall ",
            artist = null
        )
        assertEquals("Nightcall", hub.media.value.title)
        assertEquals("Kavinsky", hub.media.value.artist)

        // 2. MediaSession trims title & artist cleanly
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "  Кукушка  ",
            artist = "  Кино  ",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        assertEquals("Кукушка", hub.media.value.title)
        assertEquals("Кино", hub.media.value.artist)
        assertTrue(hub.media.value.hasActiveSession)

        // 3. Disconnecting NotificationListener clears both transport and hasActiveSession so AOSP fallback works
        hub.setListenerConnected(false)
        assertFalse(hub.media.value.listenerConnected)
        assertFalse(hub.media.value.hasActiveSession)
        assertFalse(hub.hasActiveTransport())

        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "  Track 1 ",
            artist = " Artist 1 "
        )
        assertEquals("Track 1", hub.media.value.title)
        assertEquals("Artist 1", hub.media.value.artist)

        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Track 1   ",
            artist = null
        )
        assertEquals("Track 1", hub.media.value.title)
        assertEquals("Artist 1", hub.media.value.artist)
    }

    @Test
    fun autoChipsAvrcpElementAttributesAndPlayerStatusUpdateBtWithoutBtSuite() {
        val hub = NavMediaHub(onSendBroadcast = {})
        val yandexTransport = FakeTransport()

        // 1. Paused Yandex session exists; AutoChips AVRCP GET_PLAYER_STATUS PLAY_STATUS=1 (PLAYING) takes over cleanly
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Старый трек",
            artist = "Яндекс",
            sourcePackage = "ru.yandex.music",
            isPlaying = false,
            artwork = null
        )
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AVRCP_PLAYER_STATUS,
            playStatusAny = 1.toByte()
        )
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)
        assertFalse(hub.media.value.hasActiveSession)

        // 2. GET_ELEMENT_ATTRIBUTES populates title & artist including hex index >= 10 ('a') and clamps COUNT <= 16
        val attrs = mapOf<String, Any>(
            "ATTRIBUTE_ID_0" to 1,
            "VALUE_0" to "  Blinding Lights  ",
            "ATTRIBUTE_ID_a" to 2,
            "VALUE_a" to "  The Weeknd  "
        )
        hub.onAvrcpElementAttributes(
            countRaw = 99, // clamped to 16 (indices 0..f)
            attrIdProvider = { attrs[it] },
            valueProvider = { attrs[it] as? String }
        )
        assertEquals("Blinding Lights", hub.media.value.title)
        assertEquals("The Weeknd", hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        // 3. PLAY_STATUS=2 (PAUSED) and 0 (STOPPED) update isPlaying; unknown status 0xFF is ignored
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 2.toByte())
        assertFalse(hub.media.value.isPlaying)
        assertEquals("Blinding Lights", hub.media.value.title)

        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1.toByte())
        assertTrue(hub.media.value.isPlaying)

        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 0xFF)
        assertTrue("Unknown AVRCP PLAY_STATUS must be ignored", hub.media.value.isPlaying)

        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 0.toByte())
        assertFalse(hub.media.value.isPlaying)

        // 4. Oversized strings (> 256 chars) are trimmed and capped cleanly across AVRCP and MediaSession
        val hugeTitle = "  " + "A".repeat(400) + "  "
        val hugeArtist = "B".repeat(350)
        val hugeAttrs = mapOf<String, Any>(
            "ATTRIBUTE_ID_0" to 1,
            "VALUE_0" to hugeTitle,
            "ATTRIBUTE_ID_1" to 2,
            "VALUE_1" to hugeArtist
        )
        val parsed = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = 2,
            attrIdProvider = { hugeAttrs[it] },
            valueProvider = { hugeAttrs[it] as? String }
        )
        assertEquals(NavMediaHub.MAX_MEDIA_TEXT_LEN, parsed?.title?.length)
        assertEquals(NavMediaHub.MAX_MEDIA_TEXT_LEN, parsed?.artist?.length)

        // 5. AVRCP metadata-only broadcast must NOT hijack actively playing Yandex Music
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Группа крови",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        val hijackAttrs = mapOf<String, Any>(
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_0" to "Phone Track",
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_1" to 2,
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_1" to "Phone Artist"
        )
        hub.onAvrcpElementAttributes(
            countRaw = 2,
            attrIdProvider = { hijackAttrs[it] },
            valueProvider = { hijackAttrs[it] as? String }
        )
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Группа крови", hub.media.value.title)
    }

    @Test
    fun autoChipsAvrcpCanonicalPrefixedExtrasAndPrePlayMetadataOrderWorkCleanly() {
        val hub = NavMediaHub(onSendBroadcast = {})
        val yandexTransport = FakeTransport()

        // 1. Verify canonical YT5760B ROM extra keys (com.autochips.bluetooth.avrcpct.profile.extra.*)
        val romExtras = mapOf<String, Any>(
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_0" to "  Instant Crush  ",
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_1" to 2,
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_1" to "  Daft Punk  ",
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_2" to 3,
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_2" to "Random Access Memories"
        )
        val parsed = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = 3.toByte(),
            attrIdProvider = { romExtras[it] },
            valueProvider = { romExtras[it] as? String }
        )
        assertEquals("Instant Crush", parsed?.title)
        assertEquals("Daft Punk", parsed?.artist)

        // 2. Paused Yandex Music session exists; GET_ELEMENT_ATTRIBUTES arrives BEFORE GET_PLAYER_STATUS(1)
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Старый трек",
            artist = "Яндекс",
            sourcePackage = "ru.yandex.music",
            isPlaying = false,
            artwork = null
        )
        hub.onAvrcpElementAttributes(
            countRaw = 3.toByte(),
            attrIdProvider = { romExtras[it] },
            valueProvider = { romExtras[it] as? String }
        )
        // Must NOT hijack Yandex before PLAY_STATUS=1 arrives
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Старый трек", hub.media.value.title)

        // 3. GET_PLAYER_STATUS(1) arrives next with no track extras -> immediately shows cached AVRCP track!
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AVRCP_PLAYER_STATUS,
            playStatusAny = 1.toByte()
        )
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)
        assertEquals("Instant Crush", hub.media.value.title)
        assertEquals("Daft Punk", hub.media.value.artist)
    }

    @Test
    fun pendingAvrcpMetadataRespectsMonotonic60SecondTtl() {
        var nowMs = 10_000L
        val hub = NavMediaHub(
            onSendBroadcast = {},
            clockMs = { nowMs }
        )
        val yandexTransport = FakeTransport()

        fun setPausedYandex() {
            hub.updateMediaSessionInternal(
                transport = yandexTransport,
                hasSession = true,
                title = "Кукушка",
                artist = "Кино",
                sourcePackage = "ru.yandex.music",
                isPlaying = false,
                artwork = null
            )
        }

        fun sendAvrcpMetadata(title: String, artist: String?) {
            val attrs = mutableMapOf<String, Any>(
                "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
                "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_0" to title
            )
            val count = if (artist != null) {
                attrs["${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_1"] = 2
                attrs["${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_1"] = artist
                2
            } else {
                1
            }
            hub.onAvrcpElementAttributes(
                countRaw = count.toByte(),
                attrIdProvider = { attrs[it] },
                valueProvider = { attrs[it] as? String }
            )
        }

        // 1. Metadata older than 60_000 ms (60_001 ms) MUST be discarded on BT takeover
        setPausedYandex()
        sendAvrcpMetadata("Stale Song", "Old Artist")
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)

        nowMs += NavMediaHub.PENDING_AVRCP_TTL_MS + 1L
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AVRCP_PLAYER_STATUS,
            playStatusAny = 1.toByte()
        )
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)

        // 2. Metadata at exact 60_000 ms boundary is still fresh and applied cleanly
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Кукушка",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        setPausedYandex()
        sendAvrcpMetadata("Fresh Song", "Fresh Artist")

        nowMs += NavMediaHub.PENDING_AVRCP_TTL_MS
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte()
        )
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertTrue(hub.media.value.isPlaying)
        assertEquals("Fresh Song", hub.media.value.title)
        assertEquals("Fresh Artist", hub.media.value.artist)

        // 3. Newer pending AVRCP refreshes TTL and clears stale artist when omitted
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Кукушка",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        setPausedYandex()
        sendAvrcpMetadata("Track A", "Artist A")
        nowMs += 40_000L
        sendAvrcpMetadata("Track B", null)
        nowMs += 40_000L // 80s since Track A, 40s since Track B (still fresh!)
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AVRCP_PLAYER_STATUS,
            playStatusAny = 1.toByte()
        )
        assertEquals("Track B", hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)

        // 4. Negative monotonic delta (clock jump backward) discards pending metadata safely
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Кукушка",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        setPausedYandex()
        sendAvrcpMetadata("Future Track", "Future Artist")
        nowMs -= 1L
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AVRCP_PLAYER_STATUS,
            playStatusAny = 1.toByte()
        )
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)

        // 5. Paused BT entering from idle clears stale pending AVRCP so later BT takeover does not resurrect it
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Кукушка",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        sendAvrcpMetadata("Old Pending", "Old Pending Artist")
        hub.updateMediaSessionInternal(null, false, null, null, null, false, null)
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 2.toByte(),
            track = "Idle Paused BT",
            artist = "BT Band"
        )
        hub.updateMediaSessionInternal(
            transport = yandexTransport,
            hasSession = true,
            title = "Кукушка",
            artist = "Кино",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        nowMs += 1_000L
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AVRCP_PLAYER_STATUS,
            playStatusAny = 1.toByte()
        )
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)
    }

    @Test
    fun coldBootPlayLaunchesMusicEmptyBtStubFilteredAndNotificationFallbackGuarded() {
        val broadcasts = mutableListOf<String>()
        val mediaKeys = mutableListOf<Int>()
        var launchedMusicCount = 0
        var btStartedCount = 0
        val hub = NavMediaHub(
            onSendBroadcast = { broadcasts += it },
            onDispatchMediaKey = { code ->
                mediaKeys += code
                true
            },
            onLaunchPreferredMusic = {
                launchedMusicCount++
                true
            },
            onBtStartedPlaying = { btStartedCount++ }
        )

        // 1. Empty com.android.bluetooth stub filtering
        assertFalse(MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = false, playbackStateCode = null))
        assertFalse(MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = false, playbackStateCode = PlaybackState.STATE_NONE))
        assertFalse(MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = false, playbackStateCode = PlaybackState.STATE_ERROR))
        assertTrue(MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = true, playbackStateCode = PlaybackState.STATE_NONE))
        assertTrue(MediaNotificationListener.isViableController("com.android.bluetooth", hasMetadata = false, playbackStateCode = PlaybackState.STATE_PLAYING))
        assertTrue(MediaNotificationListener.isViableController("ru.yandex.music", hasMetadata = false, playbackStateCode = PlaybackState.STATE_PAUSED))

        // 2. Cold-boot Play / Next / Prev with idle state launch preferred music player instead of firing stray MEDIA_KEY or flipping isPlaying
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(3, launchedMusicCount)
        assertTrue(mediaKeys.isEmpty())
        assertTrue(broadcasts.isEmpty())
        assertFalse("Cold-boot idle Play must not flip isPlaying to true before session reports playing", hub.media.value.isPlaying)

        // 3. Fallback notification updates metadata ONLY when no viable controller exists
        hub.onFallbackNotificationPosted(
            sourcePackage = "ru.yandex.music",
            title = "Группа крови",
            artist = "Кино",
            hasViableController = true
        )
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)

        hub.onFallbackNotificationPosted(
            sourcePackage = "ru.yandex.music",
            title = "Группа крови",
            artist = "Кино",
            hasViableController = false
        )
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Группа крови", hub.media.value.title)
        assertEquals("Кино", hub.media.value.artist)
        assertFalse(hub.media.value.isBluetoothSource)
        assertEquals("Fallback active notification rising edge must notify external audio", 1, btStartedCount)

        // 4. ROM BT starts -> notifies onBtStartedPlaying, sets isBluetoothSource=true, and resists fallback notification clobber
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Nightcall",
            artist = "Kavinsky"
        )
        assertEquals(2, btStartedCount)
        assertTrue(hub.media.value.isBluetoothSource)
        assertTrue(hub.media.value.isPlaying)

        hub.onFallbackNotificationPosted(
            sourcePackage = "ru.yandex.music",
            title = "Stale Notification",
            artist = "Old",
            hasViableController = false
        )
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)

        // 5. External audio focus takeover (e.g. FM Radio) clears ROM BT isPlaying cleanly
        hub.onExternalAudioTookFocus()
        assertFalse(hub.media.value.isPlaying)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
    }

    @Test
    fun aospBluetoothNotProvidedPlaceholderIsFilteredAndNeverHijacksIdleMediaCard() {
        var launchedMusicCount = 0
        val hub = NavMediaHub(
            onSendBroadcast = {},
            onLaunchPreferredMusic = {
                launchedMusicCount++
                true
            }
        )

        // 1. AOSP com.android.bluetooth "Not Provided" & "<unknown>" sentinel text sanitizes to null
        assertNull(AvrcpMediaParser.sanitizeMediaText("Not Provided"))
        assertNull(AvrcpMediaParser.sanitizeMediaText("  not provided  "))
        assertNull(AvrcpMediaParser.sanitizeMediaText("NOT PROVIDED"))
        assertNull(AvrcpMediaParser.sanitizeMediaText("<unknown>"))
        assertNull(AvrcpMediaParser.sanitizeMediaText("  <UNKNOWN> "))
        assertNull(AvrcpMediaParser.sanitizeMediaText("   "))
        assertEquals("Highway Star", AvrcpMediaParser.sanitizeMediaText("  Highway Star  "))

        // 1b. firstMeaningfulText falls through placeholder/blank primary keys to real fallback keys
        assertEquals(
            "Bohemian Rhapsody",
            AvrcpMediaParser.firstMeaningfulText("Not Provided", "Bohemian Rhapsody")
        )
        assertEquals(
            "Queen",
            AvrcpMediaParser.firstMeaningfulText("", "<unknown>", "Queen", "Greatest Hits")
        )
        assertNull(AvrcpMediaParser.firstMeaningfulText("Not Provided", "<unknown>", "  ", null))

        // 2. Idle com.android.bluetooth stub with PAUSED / STOPPED state and no real metadata is NOT viable
        assertFalse(
            MediaNotificationListener.isViableController(
                packageName = "com.android.bluetooth",
                hasMetadata = false,
                playbackStateCode = PlaybackState.STATE_PAUSED
            )
        )
        assertFalse(
            MediaNotificationListener.isViableController(
                packageName = "com.android.bluetooth",
                hasMetadata = false,
                playbackStateCode = PlaybackState.STATE_STOPPED
            )
        )
        assertTrue(
            "Paused com.android.bluetooth WITH real metadata remains viable",
            MediaNotificationListener.isViableController(
                packageName = "com.android.bluetooth",
                hasMetadata = true,
                playbackStateCode = PlaybackState.STATE_PAUSED
            )
        )
        assertTrue(
            "Playing com.android.bluetooth without metadata remains viable",
            MediaNotificationListener.isViableController(
                packageName = "com.android.bluetooth",
                hasMetadata = false,
                playbackStateCode = PlaybackState.STATE_PLAYING
            )
        )

        // 3. Direct paused com.android.bluetooth MediaSession carrying "Not Provided" stays idle & lets Play launch music
        val stubTransport = FakeTransport()
        hub.updateMediaSessionInternal(
            transport = stubTransport,
            hasSession = true,
            title = "Not Provided",
            artist = "<unknown>",
            sourcePackage = "com.android.bluetooth",
            isPlaying = false,
            artwork = null
        )
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        assertEquals("", hub.media.value.sourcePackage)
        assertFalse(hub.media.value.hasActiveSession)
        assertFalse(hub.hasActiveTransport())

        hub.playPause()
        assertEquals("Idle Play must launch music rather than dead BT stub", 1, launchedMusicCount)
        assertTrue(stubTransport.events.isEmpty())

        // 3b. Paused com.android.bluetooth WITH real artist (no title) stays consistent with MediaNotificationListener
        assertFalse(
            AvrcpMediaParser.isEmptyAospBtStub("com.android.bluetooth", null, "Queen", isPlaying = false)
        )
        hub.updateMediaSessionInternal(
            transport = stubTransport,
            hasSession = true,
            title = "Not Provided",
            artist = "Queen",
            sourcePackage = "com.android.bluetooth",
            isPlaying = false,
            artwork = null
        )
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals("Queen", hub.media.value.artist)
        assertTrue(hub.media.value.hasActiveSession)
        assertTrue(hub.hasActiveTransport())

        // 3c. Empty AOSP BT stub arriving while Yandex Music is actively playing must NOT wipe Yandex Music or its transport
        val ymTransport = FakeTransport()
        hub.updateMediaSessionInternal(
            transport = ymTransport,
            hasSession = true,
            title = "Демоны",
            artist = "10AGE",
            sourcePackage = "ru.yandex.music",
            isPlaying = true,
            artwork = null
        )
        hub.updateMediaSessionInternal(
            transport = stubTransport,
            hasSession = true,
            title = "Not Provided",
            artist = "<unknown>",
            sourcePackage = "com.android.bluetooth",
            isPlaying = false,
            artwork = null
        )
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Демоны", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)
        assertTrue(hub.hasActiveTransport())

        // 4. Actively playing com.android.bluetooth with "Not Provided" displays clean "Bluetooth Audio" fallback
        hub.updateMediaSessionInternal(
            transport = stubTransport,
            hasSession = true,
            title = "Not Provided",
            artist = "not provided",
            sourcePackage = "com.android.bluetooth",
            isPlaying = true,
            artwork = null
        )
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        // 5. AutoChips AVRCP GET_ELEMENT_ATTRIBUTES containing "Not Provided" / "<unknown>" is discarded
        val placeholderAttrs = mapOf<String, Any>(
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_0" to "Not Provided",
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_1" to 2,
            "${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_1" to "<unknown>"
        )
        assertNull(
            AvrcpMediaParser.parseAvrcpElementAttributes(
                countRaw = 2,
                attrIdProvider = { placeholderAttrs[it] },
                valueProvider = { placeholderAttrs[it] as? String }
            )
        )
    }

    @Test
    fun avrcpElementAttributesRejectsInvalidCountsAlbumOnlyAndSupportsShortKeys() {
        val validMap = mapOf<String, Any>(
            "ATTRIBUTE_ID_0" to 1,
            "VALUE_0" to "Short Key Song"
        )
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(0, { validMap[it] }, { validMap[it] as? String }))
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(-3, { validMap[it] }, { validMap[it] as? String }))
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(null, { validMap[it] }, { validMap[it] as? String }))
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(Double.NaN, { validMap[it] }, { validMap[it] as? String }))
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(false, { validMap[it] }, { validMap[it] as? String }))
        assertNull(
            AvrcpMediaParser.parseAvrcpElementAttributes(
                "1" + " ".repeat(35),
                { validMap[it] },
                { validMap[it] as? String }
            )
        )

        // Boolean true -> count 1 + short-key fallback succeeds
        val fromBool = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = true,
            attrIdProvider = { validMap[it] },
            valueProvider = { validMap[it] as? String }
        )
        assertEquals("Short Key Song", fromBool?.title)
        assertNull(fromBool?.artist)

        // Album-only (attrId=3) produces no title or artist -> null
        val albumOnly = mapOf<String, Any>("ATTRIBUTE_ID_0" to 3, "VALUE_0" to "Discovery")
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(1, { albumOnly[it] }, { albumOnly[it] as? String }))
    }

    @Test
    fun avrcpLegacyBroadcastParserEdgeCasesAndSanitizeCustomMaxLen() {
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(action = "com.example.unknown", playStatusAny = 1))
        assertNull(
            AvrcpMediaParser.parseLegacyMediaBroadcast(
                action = AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS,
                playStatusAny = 3
            )
        )
        val aospNum1 = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED,
            playingAny = 1
        )
        assertEquals(true, aospNum1?.isPlaying)
        val aospNum0 = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED,
            playingAny = 0
        )
        assertEquals(false, aospNum0?.isPlaying)
        assertNull(
            AvrcpMediaParser.parseLegacyMediaBroadcast(
                action = AvrcpMediaParser.ACTION_AOSP_METACHANGED,
                playingAny = null,
                track = null,
                artist = null
            )
        )

        assertEquals("Hello", AvrcpMediaParser.sanitizeMediaText("  Hello World  ", maxLen = 5))
        assertNull(AvrcpMediaParser.sanitizeMediaText("Not Provided", maxLen = 64))
    }

    @Test
    fun navMediaHubUpdateNavInstructionAndResolveSourceLabelAllPlayers() {
        val hub = NavMediaHub(onSendBroadcast = {})
        assertNull(hub.nav.value)
        val nav = NavInstruction(icon = "↱", distance = "200 м", streetOrAction = "пр. Ленина", eta = "12 мин")
        hub.updateNavInstruction(nav)
        assertEquals(nav, hub.nav.value)
        hub.updateNavInstruction(null)
        assertNull(hub.nav.value)

        assertEquals("Spotify", NavMediaHub.resolveSourceLabel("com.spotify.music"))
        assertEquals("VK Музыка", NavMediaHub.resolveSourceLabel("com.vkontakte.android"))
        assertEquals("YouTube Music", NavMediaHub.resolveSourceLabel("com.google.android.apps.youtube.music"))
        assertEquals("МЕДИА", NavMediaHub.resolveSourceLabel(""))
        assertEquals("Foobar", NavMediaHub.resolveSourceLabel("org.example.foobar"))
    }

    @Test
    fun navMediaHubResolveFallbackTransportLabelOnlyMatchAndMediaKeyFailureFallback() {
        assertEquals(
            FallbackTransportMode.XY_BT_BROADCAST,
            NavMediaHub.resolveFallbackTransport("", "Bluetooth Audio")
        )
        assertEquals(
            FallbackTransportMode.MEDIA_KEY,
            NavMediaHub.resolveFallbackTransport("com.example.player", "Player")
        )

        // When onDispatchMediaKey returns false on a non-BT source, falls back cleanly to XY broadcast
        val broadcasts = mutableListOf<String>()
        val mediaKeyCalls = mutableListOf<Int>()
        val hub = NavMediaHub(
            onSendBroadcast = { broadcasts += it },
            onDispatchMediaKey = { code ->
                mediaKeyCalls += code
                false
            }
        )
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Local Track",
            artist = "Local Artist"
        )
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(3, mediaKeyCalls.size)
        assertEquals(
            listOf(
                NavMediaHub.ACTION_XY_PLAY_PAUSE,
                NavMediaHub.ACTION_XY_NEXT_MEDIA,
                NavMediaHub.ACTION_XY_PREV_MEDIA
            ),
            broadcasts
        )
    }

    @Test
    fun navMediaHubAvrcpElementAttributesIdleDirectPopulateAndActiveBtTransitions() {
        val hub = NavMediaHub(onSendBroadcast = {})
        fun sendAttrs(title: String, artist: String? = null) {
            val map = mutableMapOf<String, Any>("ATTRIBUTE_ID_0" to 1, "VALUE_0" to title)
            val count = if (artist != null) {
                map["ATTRIBUTE_ID_1"] = 2
                map["VALUE_1"] = artist
                2
            } else {
                1
            }
            hub.onAvrcpElementAttributes(count, { map[it] }, { map[it] as? String })
        }

        // 1. Idle-empty hub directly populates BT card without hijacking playback state
        sendAttrs("Idle BT Song", "BT Band")
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Idle BT Song", hub.media.value.title)
        assertEquals("BT Band", hub.media.value.artist)
        assertFalse(hub.media.value.isPlaying)
        assertFalse(hub.media.value.hasActiveSession)

        // 2. Same title without artist preserves existing artist; new title without artist resets to BT_DEFAULT_ARTIST
        sendAttrs("Idle BT Song", null)
        assertEquals("BT Band", hub.media.value.artist)
        sendAttrs("Next BT Song", null)
        assertEquals("Next BT Song", hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)

        // 3. Live BT MediaSession preserves hasActiveSession & sourcePackage; dead transport drops to ROM BT
        val btTransport = FakeTransport(isAlive = true)
        hub.updateMediaSessionInternal(
            transport = btTransport,
            hasSession = true,
            title = "Live AVRCP",
            artist = "Artist 1",
            sourcePackage = "com.android.bluetooth",
            isPlaying = true,
            artwork = null
        )
        sendAttrs("Live AVRCP", null)
        assertTrue(hub.media.value.hasActiveSession)
        assertEquals("com.android.bluetooth", hub.media.value.sourcePackage)
        assertEquals("Artist 1", hub.media.value.artist)

        btTransport.isAlive = false
        sendAttrs("After Dead Transport", null)
        assertFalse(hub.media.value.hasActiveSession)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("After Dead Transport", hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)
    }

    @Test
    fun navMediaHubMediaSessionRisingEdgeExternalAudioNotifyAndFallbackProtection() {
        var startedCount = 0
        val hub = NavMediaHub(
            onSendBroadcast = {},
            onBtStartedPlaying = { startedCount++ }
        )
        val transport = FakeTransport()

        // Rising edge: stopped -> playing fires onBtStartedPlaying once
        hub.updateMediaSessionInternal(transport, true, "Track 1", "Artist 1", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals(1, startedCount)

        // Metadata update while already playing must NOT re-fire onBtStartedPlaying
        hub.updateMediaSessionInternal(transport, true, "Track 2", "Artist 1", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals(1, startedCount)

        // Pausing then resuming fires rising edge again
        hub.updateMediaSessionInternal(transport, true, "Track 2", "Artist 1", "ru.yandex.music", isPlaying = false, artwork = null)
        assertEquals(1, startedCount)
        hub.updateMediaSessionInternal(transport, true, "Track 2", "Artist 1", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals(2, startedCount)

        // onExternalAudioTookFocus does NOT overwrite live MediaSession isPlaying (only ROM/legacy !hasActiveSession)
        hub.onExternalAudioTookFocus()
        assertTrue(hub.media.value.isPlaying)
    }

    @Test
    fun navMediaHubTransportFailureFallsBackToLegacyControls() {
        val failingTransport = object : TransportControlsDelegate {
            val attempts = mutableListOf<String>()
            override val isAlive: Boolean = true
            override fun play(): Boolean { attempts += "play"; return false }
            override fun pause(): Boolean { attempts += "pause"; return false }
            override fun skipToNext(): Boolean { attempts += "next"; return false }
            override fun skipToPrevious(): Boolean { attempts += "prev"; return false }
        }
        val mediaKeys = mutableListOf<Int>()
        val broadcasts = mutableListOf<String>()
        val hub = NavMediaHub(
            onSendBroadcast = { broadcasts += it },
            onDispatchMediaKey = { code -> mediaKeys += code; true }
        )

        // Non-BT session whose transport returns false falls back to MEDIA_KEY
        hub.updateMediaSessionInternal(failingTransport, true, "Song", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(listOf("pause", "next", "prev"), failingTransport.attempts)
        assertEquals(3, mediaKeys.size)
        assertTrue(broadcasts.isEmpty())

        // BT session whose transport returns false falls back to XY_BT_BROADCAST
        failingTransport.attempts.clear()
        mediaKeys.clear()
        hub.updateMediaSessionInternal(failingTransport, true, "BT Song", "Phone", "com.autochips.bluetooth", isPlaying = false, artwork = null)
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(listOf("play", "next", "prev"), failingTransport.attempts)
        assertTrue(mediaKeys.isEmpty())
        assertEquals(
            listOf(
                NavMediaHub.ACTION_XY_PLAY_PAUSE,
                NavMediaHub.ACTION_XY_NEXT_MEDIA,
                NavMediaHub.ACTION_XY_PREV_MEDIA
            ),
            broadcasts
        )
    }

    @Test
    fun mediaNotificationListenerIsViableControllerBufferingAndNonBtEdges() {
        assertTrue(
            MediaNotificationListener.isViableController(
                packageName = "com.android.bluetooth",
                hasMetadata = false,
                playbackStateCode = PlaybackState.STATE_BUFFERING
            )
        )
        assertFalse(
            MediaNotificationListener.isViableController(
                packageName = "ru.yandex.music",
                hasMetadata = false,
                playbackStateCode = null
            )
        )
        assertTrue(
            MediaNotificationListener.isViableController(
                packageName = "ru.yandex.music",
                hasMetadata = true,
                playbackStateCode = null
            )
        )
        assertFalse(
            MediaNotificationListener.isViableController(
                packageName = null,
                hasMetadata = false,
                playbackStateCode = null
            )
        )
        assertTrue(
            MediaNotificationListener.isViableController(
                packageName = null,
                hasMetadata = true,
                playbackStateCode = null
            )
        )
    }

    @Test
    fun navMediaHubConcurrentBroadcastsAndTransportStayThreadSafe() {
        val hub = NavMediaHub(onSendBroadcast = {}, onDispatchMediaKey = { true })
        val pool = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        val done = CountDownLatch(3)
        val failed = AtomicBoolean(false)

        pool.execute {
            try {
                start.await(5, TimeUnit.SECONDS)
                repeat(300) { i ->
                    hub.onLegacyMediaBroadcast(
                        action = NavMediaHub.ACTION_BT_PLAY_STATUS,
                        playStatusAny = if (i % 2 == 0) 3.toByte() else 2.toByte(),
                        track = "Track $i",
                        artist = "Artist $i"
                    )
                }
            } catch (_: Throwable) {
                failed.set(true)
            } finally {
                done.countDown()
            }
        }
        pool.execute {
            try {
                start.await(5, TimeUnit.SECONDS)
                repeat(300) { i ->
                    val map = mapOf<String, Any>("ATTRIBUTE_ID_0" to 1, "VALUE_0" to "AVRCP $i")
                    hub.onAvrcpElementAttributes(1, { map[it] }, { map[it] as? String })
                }
            } catch (_: Throwable) {
                failed.set(true)
            } finally {
                done.countDown()
            }
        }
        pool.execute {
            try {
                start.await(5, TimeUnit.SECONDS)
                repeat(300) {
                    hub.playPause()
                    hub.nextTrack()
                }
            } catch (_: Throwable) {
                failed.set(true)
            } finally {
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertFalse("Concurrent NavMediaHub updates must never throw", failed.get())
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
    }

    @Test
    fun fallbackNotificationAndLegacyAospPlayingTransitionsNotifyExternalAudioOnRisingEdge() {
        var externalAudioStarts = 0
        val hub = NavMediaHub(
            onSendBroadcast = {},
            onBtStartedPlaying = { externalAudioStarts++ }
        )

        // 1. Fallback active notification rising edge (idle -> playing) notifies once; update while playing does not re-fire
        hub.onFallbackNotificationPosted("ru.yandex.music", "Кукушка", "Кино", hasViableController = false)
        assertEquals(1, externalAudioStarts)
        hub.onFallbackNotificationPosted("ru.yandex.music", "Группа крови", "Кино", hasViableController = false)
        assertEquals("Metadata refresh while fallback is already playing must not re-fire", 1, externalAudioStarts)

        // 2. Removing fallback resets to idle; legacy AOSP METACHANGED(playing=true) notifies once
        hub.onFallbackNotificationRemoved("ru.yandex.music")
        assertFalse(hub.media.value.isPlaying)
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Local Track 1",
            artist = "Band"
        )
        assertEquals(2, externalAudioStarts)
        // Subsequent track change while already playing does not spam
        hub.onLegacyMediaBroadcast(
            action = NavMediaHub.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Local Track 2",
            artist = "Band"
        )
        assertEquals(2, externalAudioStarts)

        // 3. Pause then resume via AOSP PLAYSTATECHANGED(playing=true) fires rising edge cleanly
        hub.onLegacyMediaBroadcast(action = NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED, playingAny = false)
        assertEquals(2, externalAudioStarts)
        hub.onLegacyMediaBroadcast(action = NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED, playingAny = true)
        assertEquals(3, externalAudioStarts)
    }
}
