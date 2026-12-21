package tools.hulauncher.integration

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.service.AvrcpMediaParser
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.TransportControlsDelegate
import tools.hulauncher.service.selectBestControllerLazy
import java.util.concurrent.atomic.AtomicInteger

/**
 * L3b-r3 remediation TDD test for BUG-048 x BUG-051:
 * Verifies idle/empty AOSP com.android.bluetooth MediaController stubs NEVER hijack
 * active or paused XYAuto ROM BT (com.autochips.bluetooth, hasActiveSession=false) playback.
 */
class L3bRomBtStubGuardTest {

    private class FakeTransport(
        override var isAlive: Boolean = true,
        private val onCall: (() -> Unit)? = null
    ) : TransportControlsDelegate {
        override fun play(): Boolean { onCall?.invoke(); return true }
        override fun pause(): Boolean { onCall?.invoke(); return true }
        override fun skipToNext(): Boolean { onCall?.invoke(); return true }
        override fun skipToPrevious(): Boolean { onCall?.invoke(); return true }
    }

    @Test
    fun bug048_and_bug051_idleAospBtStubNeverHijacksRomBtBroadcastPlayback() {
        val xyBroadcasts = AtomicInteger(0)
        val stubCalls = AtomicInteger(0)
        val hub = NavMediaHub(onSendBroadcast = { xyBroadcasts.incrementAndGet() })
        val stubTransport = FakeTransport(isAlive = true, onCall = { stubCalls.incrementAndGet() })

        // 1) Playing XYAuto ROM BT (com.autochips.bluetooth, hasActiveSession=false)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "Nightcall", artist = "Kavinsky")
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertFalse(hub.media.value.hasActiveSession)
        assertTrue(hub.media.value.isPlaying)

        // Even if publishGate previously saw an AOSP BT controller, hubActiveSourceIsBt=false (ROM BT has hasActiveSession=false)
        // must NOT retain an idle placeholder AOSP BT stub!
        val staleWinner = selectBestControllerLazy(
            controllers = listOf("idle_aosp_bt_stub"),
            readPkg = { AvrcpMediaParser.AOSP_BT_PACKAGE },
            readStateCode = { PlaybackState.STATE_PAUSED },
            readHasMeta = { false },
            lastPublishedController = "idle_aosp_bt_stub",
            hubActiveSourceIsBt = hub.media.value.let { it.hasActiveSession && it.isBluetoothSource }
        )
        assertNull("Stale/idle AOSP BT stub must NEVER be selected while ROM BT owns hub (hasActiveSession=false)", staleWinner)

        // Direct idle AOSP BT stub call on NavMediaHub MUST be rejected without flipping isPlaying or stealing sourcePackage!
        val hijackedPlaying = hub.updateMediaSessionInternalAccepted(
            stubTransport, true, "Not Provided", "<unknown>", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = false, artwork = null
        )
        assertFalse("Idle AOSP BT stub must NOT hijack playing ROM BT playback", hijackedPlaying)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertFalse(hub.media.value.hasActiveSession)
        assertTrue(hub.media.value.isPlaying)
        assertEquals("Nightcall", hub.media.value.title)

        // playPause() must still route through XYAuto BT broadcast, NOT into the idle AOSP stub!
        hub.playPause()
        assertEquals("ROM BT playPause must emit XYAuto broadcast", 1, xyBroadcasts.get())
        assertEquals("Idle AOSP stub must receive 0 transport calls", 0, stubCalls.get())

        // 2) Paused ROM BT + STATE_STOPPED idle AOSP BT stub must also NOT hijack!
        assertFalse(hub.media.value.isPlaying)
        val hijackedPaused = hub.updateMediaSessionInternalAccepted(
            stubTransport, true, "Not Provided", "<unknown>", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = false, artwork = null
        )
        assertFalse("Idle AOSP BT stub must NOT hijack paused ROM BT playback", hijackedPaused)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertFalse(hub.media.value.hasActiveSession)
        hub.playPause()
        assertEquals(2, xyBroadcasts.get())
        assertEquals(0, stubCalls.get())
    }
}
