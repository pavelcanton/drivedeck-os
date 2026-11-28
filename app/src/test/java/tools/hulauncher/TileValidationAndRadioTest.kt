package tools.hulauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.data.MbtilesReader
import tools.hulauncher.data.MbtilesStorage
import tools.hulauncher.data.NightTileTinter
import tools.hulauncher.data.NoMediaEnsureResult
import tools.hulauncher.data.OsmTileBackoffGate
import tools.hulauncher.data.OsmTileHttpClient
import tools.hulauncher.data.TileDiskCache
import tools.hulauncher.data.TilePaletteGate
import tools.hulauncher.data.TileRepository
import tools.hulauncher.data.WeatherRepository
import tools.hulauncher.domain.FmRadioPresets
import tools.hulauncher.domain.TileValidation
import tools.hulauncher.service.AvrcpMediaParser
import tools.hulauncher.service.FallbackTransportMode
import tools.hulauncher.service.NavMediaHub
import tools.hulauncher.service.RadioController
import tools.hulauncher.service.RadioServiceCommand
import tools.hulauncher.service.RadioState
import tools.hulauncher.service.RadioSyncBroadcast
import tools.hulauncher.service.RadioTerminateBroadcast
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

class TileValidationAndRadioTest {
    private fun fakePngOfSize(size: Int, width: Int = 256, height: Int = 256): ByteArray {
        val bytes = ByteArray(size)
        val magic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        magic.copyInto(bytes, 0, 0, minOf(magic.size, size))
        if (size >= 24) {
            // IHDR chunk length = 13 + "IHDR"
            bytes[8] = 0x00; bytes[9] = 0x00; bytes[10] = 0x00; bytes[11] = 0x0D
            bytes[12] = 0x49; bytes[13] = 0x48; bytes[14] = 0x44; bytes[15] = 0x52
            // Big-endian width & height
            bytes[16] = ((width ushr 24) and 0xFF).toByte()
            bytes[17] = ((width ushr 16) and 0xFF).toByte()
            bytes[18] = ((width ushr 8) and 0xFF).toByte()
            bytes[19] = (width and 0xFF).toByte()
            bytes[20] = ((height ushr 24) and 0xFF).toByte()
            bytes[21] = ((height ushr 16) and 0xFF).toByte()
            bytes[22] = ((height ushr 8) and 0xFF).toByte()
            bytes[23] = (height and 0xFF).toByte()
        }
        return bytes
    }

    @Test
    fun tileValidationAcceptsRealPngAndRejectsStubsAndGarbage() {
        assertTrue(TileValidation.isValidPngTile(fakePngOfSize(4_200)))
        assertFalse(TileValidation.isValidPngTile(null))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(200)))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(2049)))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(6725)))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(6987)))
        assertFalse(TileValidation.isValidPngTile("<html>Blocked</html>".toByteArray()))
    }

    @Test
    fun tileValidationRejectsPngIhdrOomBombsAndOversizedPayloads() {
        assertTrue(TileValidation.hasValidPngDimensions(fakePngOfSize(1_024, width = 256, height = 256)))
        assertTrue(TileValidation.hasValidPngDimensions(fakePngOfSize(1_024, width = 512, height = 512)))
        assertTrue(TileValidation.isValidPngTile(fakePngOfSize(2_000, width = 1024, height = 1024)))

        // Decompression OOM bombs (> 1024px) & invalid 0/negative dimensions must be rejected
        assertFalse(TileValidation.hasValidPngDimensions(fakePngOfSize(1_024, width = 1025, height = 256)))
        assertFalse(TileValidation.hasValidPngDimensions(fakePngOfSize(1_024, width = 256, height = 1025)))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(2_000, width = 65535, height = 65535)))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(2_000, width = 0, height = 256)))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(2_000, width = 256, height = 0)))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(2_000, width = -1, height = 256)))

        // Corrupt chunk type (non-IHDR) & payload > 1 MiB must be rejected
        val corruptIhdr = fakePngOfSize(2_000, width = 256, height = 256)
        corruptIhdr[12] = 0x58
        assertFalse(TileValidation.isValidPngTile(corruptIhdr))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(TileValidation.MAX_PNG_BYTES + 1)))

        // Primitive Long tile key packing round-trip across z6..z18
        for ((z, x, y) in listOf(Triple(6, 47, 20), Triple(16, 48441, 20672), Triple(18, 262143, 262143))) {
            val packed = TileRepository.packTileKey(z, x, y)
            assertEquals(z, TileRepository.unpackZ(packed))
            assertEquals(x, TileRepository.unpackX(packed))
            assertEquals(y, TileRepository.unpackY(packed))
        }

        // inBitmap reuse pool quarantine: requires BOTH >= MIN_POOL_BEFORE_REUSE AND >= 250ms elapsed
        assertFalse(
            "Pool below minimum depth must not hand out bitmaps",
            TileRepository.isPoolEntryReady(
                poolSize = TileRepository.MIN_POOL_BEFORE_REUSE - 1,
                evictedMonoMs = 1_000L,
                nowMonoMs = 5_000L
            )
        )
        assertFalse(
            "Freshly evicted bitmap within 16ms burst must remain quarantined for RenderThread",
            TileRepository.isPoolEntryReady(
                poolSize = TileRepository.MIN_POOL_BEFORE_REUSE + 4,
                evictedMonoMs = 1_000L,
                nowMonoMs = 1_000L + TileRepository.POOL_REUSE_QUARANTINE_MS - 1L
            )
        )
        assertTrue(
            "Bitmap meeting both depth and quarantine window is eligible for reuse",
            TileRepository.isPoolEntryReady(
                poolSize = TileRepository.MIN_POOL_BEFORE_REUSE,
                evictedMonoMs = 1_000L,
                nowMonoMs = 1_000L + TileRepository.POOL_REUSE_QUARANTINE_MS
            )
        )
    }

    @Test
    fun radioDispatchesForegroundServiceFirstOnApi26PlusAndRejectsNonNumericExtras() {
        var startCalls = 0
        var fgsCalls = 0
        val failures = mutableListOf<Pair<String, Exception>>()
        val recordFailure: (String, Exception) -> Unit = { msg, err -> failures += msg to err }

        // 1. On API >= 26 (including exact API 26 boundary), startForegroundService is called FIRST -> startService is NOT called
        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++ },
                startForegroundService = { fgsCalls++ },
                sdkInt = 26,
                onFailure = recordFailure
            )
        )
        assertEquals(1, fgsCalls)
        assertEquals(0, startCalls)
        assertTrue(failures.isEmpty())

        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++ },
                startForegroundService = { fgsCalls++ },
                sdkInt = 28,
                onFailure = recordFailure
            )
        )
        assertEquals(2, fgsCalls)
        assertEquals(0, startCalls)
        assertTrue(failures.isEmpty())

        // 2. If startForegroundService throws IllegalStateException -> falls back to startService
        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++ },
                startForegroundService = {
                    fgsCalls++
                    throw IllegalStateException("FGS restricted")
                },
                sdkInt = 28,
                onFailure = recordFailure
            )
        )
        assertEquals(3, fgsCalls)
        assertEquals(1, startCalls)
        assertTrue(failures.isEmpty())

        // 3. If startForegroundService throws SecurityException -> falls back to startService
        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++ },
                startForegroundService = {
                    fgsCalls++
                    throw SecurityException("FGS denied")
                },
                sdkInt = 29,
                onFailure = recordFailure
            )
        )
        assertEquals(4, fgsCalls)
        assertEquals(2, startCalls)
        assertTrue(failures.isEmpty())

        // 4. Other unexpected exceptions must NOT trigger fallback and must invoke onFailure
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++ },
                startForegroundService = {
                    fgsCalls++
                    throw IllegalArgumentException("bad intent")
                },
                sdkInt = 28,
                onFailure = recordFailure
            )
        )
        assertEquals(5, fgsCalls)
        assertEquals(2, startCalls)
        assertEquals(1, failures.size)
        assertTrue(failures[0].second is IllegalArgumentException)

        // 5. Both FGS (IllegalStateException & SecurityException) and fallback startService throwing returns false and invokes onFailure with initial cause name
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = {
                    startCalls++
                    throw IllegalStateException("bg denied")
                },
                startForegroundService = {
                    fgsCalls++
                    throw SecurityException("fgs security denied")
                },
                sdkInt = 28,
                onFailure = recordFailure
            )
        )
        assertEquals(6, fgsCalls)
        assertEquals(3, startCalls)
        assertEquals(2, failures.size)
        assertTrue(failures[1].first.contains("SecurityException"))
        assertTrue(failures[1].second is IllegalStateException)
        assertEquals("bg denied", failures[1].second.message)

        // 5b. Default onFailure parameter omitted must not crash on pure JVM
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { throw IllegalStateException("bg denied") },
                startForegroundService = { throw IllegalStateException("fgs denied") },
                sdkInt = 28
            )
        )

        // 6. On API < 26, startService is called directly and startForegroundService is NOT called
        assertTrue(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++ },
                startForegroundService = { fgsCalls++ },
                sdkInt = 25,
                onFailure = recordFailure
            )
        )
        assertEquals(6, fgsCalls)
        assertEquals(4, startCalls)
        assertEquals(2, failures.size)

        // 7. On API < 26, startService exception returns false and invokes onFailure
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = {
                    startCalls++
                    throw SecurityException("legacy denied")
                },
                startForegroundService = { fgsCalls++ },
                sdkInt = 25,
                onFailure = recordFailure
            )
        )
        assertEquals(6, fgsCalls)
        assertEquals(5, startCalls)
        assertEquals(3, failures.size)
        assertTrue(failures[2].second is SecurityException)

        // 8. JVM Error must NOT be swallowed by dispatchServiceIntentWithFallback in FGS, fallback, or API < 26 paths
        var errorPropagated = false
        try {
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++ },
                startForegroundService = { throw AssertionError("fatal jvm error") },
                sdkInt = 28,
                onFailure = recordFailure
            )
        } catch (_: AssertionError) {
            errorPropagated = true
        }
        assertTrue("JVM Error in FGS path must propagate instead of being caught", errorPropagated)

        var fallbackErrorPropagated = false
        try {
            RadioController.dispatchServiceIntentWithFallback(
                startService = { throw AssertionError("fatal fallback error") },
                startForegroundService = { throw IllegalStateException("trigger fallback") },
                sdkInt = 28,
                onFailure = recordFailure
            )
        } catch (_: AssertionError) {
            fallbackErrorPropagated = true
        }
        assertTrue("JVM Error in fallback path must propagate instead of being caught", fallbackErrorPropagated)

        var legacyErrorPropagated = false
        try {
            RadioController.dispatchServiceIntentWithFallback(
                startService = { throw AssertionError("fatal legacy error") },
                startForegroundService = { fgsCalls++ },
                sdkInt = 25,
                onFailure = recordFailure
            )
        } catch (_: AssertionError) {
            legacyErrorPropagated = true
        }
        assertTrue("JVM Error in API < 26 path must propagate instead of being caught", legacyErrorPropagated)

        // 9. Non-Number/non-String extras rejected (H-02)
        assertNull(RadioController.parseAnyFreqToTenths(Any()))
        assertNull(RadioController.parseAnyFreqToTenths(object { override fun toString() = "102.3" }))
        assertNull(RadioController.parseIsPlayValue("1" + " ".repeat(40)))
    }

    @Test
    fun radioFrequencyParserHandlesAllXyAutoConventions() {
        assertEquals(1023, RadioController.parseFreqToTenths("102.3", -1))
        assertEquals(1043, RadioController.parseFreqToTenths("104,3 MHz", -1))
        assertEquals(1058, RadioController.parseFreqToTenths("105800", -1))
        assertEquals(1018, RadioController.parseFreqToTenths(null, 1018))
        assertEquals(1018, RadioController.parseFreqToTenths(null, 10180))
        assertEquals(1018, RadioController.parseFreqToTenths(null, 101800))
        // Rounding parity between Int and Double for 50 kHz / 90 kHz offsets
        assertEquals(1024, RadioController.parseFreqToTenths(null, 102350))
        assertEquals(1024, RadioController.parseFreqToTenths(null, 102390))
        assertEquals(1023, RadioController.parseFreqToTenths(null, 102340))
        assertEquals(1024, RadioController.parseFreqToTenths(null, 10235))
        assertEquals(1024, RadioController.parseAnyFreqToTenths(102350.0))
        assertNull(RadioController.parseFreqToTenths("invalid", -1))
    }

    @Test
    fun weatherWmoCodesMapToRussianLabels() {
        assertEquals("Ясно", WeatherRepository.mapWmoCode(0).first)
        assertEquals("Снег", WeatherRepository.mapWmoCode(73).first)
        assertEquals("Дождь", WeatherRepository.mapWmoCode(63).first)
        assertEquals("Гроза", WeatherRepository.mapWmoCode(95).first)
    }

    @Test
    fun galaRadioProtocolCommandsTargetExplicitRadioServiceWithKhzFreq() {
        val setCmd = RadioController.buildSetFreqCommand(1023)
        assertEquals(RadioServiceCommand.ACTION_CONTROL_RADIO, setCmd.action)
        assertEquals("com.acloud.stub.extradio", setCmd.componentPackage)
        assertEquals("com.radio.service.RadioService", setCmd.componentClass)
        assertEquals(RadioServiceCommand.METHOD_SET_FREQ, setCmd.method)
        assertEquals(102300, setCmd.paramFreqKhz)

        // Clamping out-of-band tenths to 87.5..108.0 MHz (87500..108000 kHz)
        assertEquals(87500, RadioController.buildSetFreqCommand(700).paramFreqKhz)
        assertEquals(108000, RadioController.buildSetFreqCommand(1200).paramFreqKhz)

        // Freeze-free saved-station step actions (NEVER method_seekUp / method_seekDown)
        val stepNext = RadioController.buildSavedStationStepCommand(next = true)
        assertEquals(RadioServiceCommand.ACTION_FM_NEXT, stepNext.action)
        assertEquals("com.acloud.stub.extradio", stepNext.componentPackage)
        assertEquals("com.radio.service.RadioService", stepNext.componentClass)
        assertNull(stepNext.method)
        assertNull(stepNext.paramFreqKhz)
        assertNull(stepNext.isPlay)

        val stepPrev = RadioController.buildSavedStationStepCommand(next = false)
        assertEquals(RadioServiceCommand.ACTION_FM_PREV, stepPrev.action)
        assertEquals("com.acloud.stub.extradio", stepPrev.componentPackage)
        assertEquals("com.radio.service.RadioService", stepPrev.componentClass)
        assertNull(stepPrev.method)
        assertNull(stepPrev.paramFreqKhz)
        assertNull(stepPrev.isPlay)

        val playCmd = RadioController.buildPlayToggleCommand(true)
        assertEquals("xy.android.radio.isplay", playCmd.action)
        assertEquals("com.acloud.stub.extradio", playCmd.componentPackage)
        assertEquals("com.radio.service.RadioService", playCmd.componentClass)
        assertEquals(1, playCmd.isPlay)

        val muteCmd = RadioController.buildPlayToggleCommand(false)
        assertEquals("xy.android.radio.isplay", muteCmd.action)
        assertEquals(0, muteCmd.isPlay)

        // Tuning from muted/paused state must route audio to radio first (isplay=1)
        val tuneFromMuted = RadioController.buildTuneCommands(1023, wasPlaying = false)
        assertEquals(2, tuneFromMuted.size)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, tuneFromMuted[0].action)
        assertEquals(1, tuneFromMuted[0].isPlay)
        assertEquals(RadioServiceCommand.METHOD_SET_FREQ, tuneFromMuted[1].method)
        assertEquals(102300, tuneFromMuted[1].paramFreqKhz)

        val tuneWhilePlaying = RadioController.buildTuneCommands(1043, wasPlaying = true)
        assertEquals(1, tuneWhilePlaying.size)
        assertEquals(RadioServiceCommand.METHOD_SET_FREQ, tuneWhilePlaying[0].method)
        assertEquals(104300, tuneWhilePlaying[0].paramFreqKhz)
    }

    @Test
    fun radioBroadcastParserFiltersAmAndParsesFreqStrAndUpdateFreq() {
        // Must ignore AM band even if numeric values overlap FM tenths
        assertNull(RadioController.parseBroadcastFreqUpdate("AM", "999 kHz", 999, null))
        assertNull(RadioController.parseBroadcastFreqUpdate("am1", "102.3", 102300, null))
        assertNull(RadioController.parseBroadcastFreqUpdate(null, "999 kHz", null, null))

        // Must accept FM freqstr, numeric kHz, tenths, and fallback value
        assertEquals(1023, RadioController.parseBroadcastFreqUpdate("FM1", "102.3 MHz", null, null))
        assertEquals(1043, RadioController.parseBroadcastFreqUpdate("FM", null, 104300, null))
        assertEquals(1058, RadioController.parseBroadcastFreqUpdate(null, null, 1058, null))
        assertEquals(1018, RadioController.parseBroadcastFreqUpdate(null, null, null, 10180))
        assertEquals(999, RadioController.parseBroadcastFreqUpdate(null, null, 99.9, null))

        // Out-of-band double rejected
        assertNull(RadioController.parseAnyFreqToTenths(109.5))

        // isplay parser
        assertEquals(true, RadioController.parseIsPlayValue(1))
        assertEquals(false, RadioController.parseIsPlayValue(0))
        assertEquals(true, RadioController.parseIsPlayValue("1"))
        assertEquals(false, RadioController.parseIsPlayValue("0"))
        assertEquals(true, RadioController.parseIsPlayValue(true))
        assertNull(RadioController.parseIsPlayValue("garbage"))
    }

    @Test
    fun legacyBtAndAospMediaBroadcastParserHandlesPlayStatus() {
        val btPlaying = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_BT_PLAY_STATUS,
            playStatusAny = 1.toByte(),
            track = "Nightcall",
            artist = "Kavinsky"
        )
        assertEquals(AvrcpMediaParser.BT_PACKAGE, btPlaying?.sourcePackage)
        assertEquals(true, btPlaying?.isPlaying)
        assertEquals("Nightcall", btPlaying?.title)

        val btPaused = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_BT_PLAY_STATUS,
            playStatusAny = 2
        )
        assertEquals(false, btPaused?.isPlaying)

        // Verified from stock Launcher.apk BluetoothGroup.setPlayStatus(B): bit 0 indicates playing
        val btBitmaskPlaying = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte()
        )
        assertEquals(true, btBitmaskPlaying?.isPlaying)

        val btStopped = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_BT_PLAY_STATUS,
            playStatusAny = 0.toByte()
        )
        assertEquals(false, btStopped?.isPlaying)

        val aospMeta = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Track A",
            artist = "Artist B"
        )
        assertEquals(true, aospMeta?.isPlaying)
        assertEquals("Track A", aospMeta?.title)

        // Source label & single-dispatch fallback routing must not falsely match "bt" inside unrelated packages
        assertEquals("Bluetooth Audio", NavMediaHub.resolveSourceLabel("com.autochips.bluetooth"))
        assertEquals("Player", NavMediaHub.resolveSourceLabel("com.subtle.player"))
        assertEquals(
            FallbackTransportMode.XY_BT_BROADCAST,
            NavMediaHub.resolveFallbackTransport("com.autochips.bluetooth", "Bluetooth Audio")
        )
        assertEquals(
            FallbackTransportMode.MEDIA_KEY,
            NavMediaHub.resolveFallbackTransport("com.subtle.player", "Player")
        )
        assertEquals(
            FallbackTransportMode.MEDIA_KEY,
            NavMediaHub.resolveFallbackTransport("ru.yandex.music", "Яндекс Музыка")
        )
    }

    @Test
    fun galaRadioDspMuxBroadcastsSyncPlayingStateAndCommandRouting() {
        var nowMs = 10_000L
        val savedFreqs = mutableListOf<Double>()
        val dispatched = mutableListOf<RadioServiceCommand>()
        val controller = RadioController(
            initialFreqTenths = 1023,
            onSaveLastFreqMhz = { savedFreqs += it },
            onDispatchCommand = { dispatched += it },
            clockMs = { nowMs }
        )
        assertFalse(controller.state.value.isPlaying)

        // 1. DSP switches audio to FM radio -> isPlaying=true without needing redundant isplay=1
        controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_RADIO)
        assertTrue(controller.state.value.isPlaying)

        controller.setFrequencyTenths(1043)
        assertEquals(1, dispatched.size)
        assertEquals(RadioServiceCommand.METHOD_SET_FREQ, dispatched[0].method)
        assertEquals(104300, dispatched[0].paramFreqKhz)
        assertEquals(listOf(104.3), savedFreqs)

        dispatched.clear()
        controller.seekUp()
        assertEquals(1, dispatched.size)
        assertEquals(RadioServiceCommand.ACTION_FM_NEXT, dispatched[0].action)
        assertNull("seekUp must never dispatch headless method_seekUp", dispatched[0].method)

        // 2. Call / BT / forcepause silently switches DSP mux off FM via setaudiotogps -> isPlaying=false
        nowMs += RadioController.PLAY_GPS_GUARD_MS
        controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse("setaudiotogps must mark FM radio as not playing", controller.state.value.isPlaying)

        // Next tune MUST prepend xy.android.radio.isplay=1 so DSP crossbar routes back to FM
        dispatched.clear()
        controller.setFrequencyTenths(1058)
        assertEquals(2, dispatched.size)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, dispatched[0].action)
        assertEquals(1, dispatched[0].isPlay)
        assertEquals(RadioServiceCommand.METHOD_SET_FREQ, dispatched[1].method)
        assertEquals(105800, dispatched[1].paramFreqKhz)
        assertTrue(controller.state.value.isPlaying)

        // 3. Another setaudiotogps followed by seekDown sends xy.android.fmradio.rev directly
        //    (RadioService.parseIntent already invokes interfaceSetAudioToRadio(true) + requestAudioFocus())
        nowMs += RadioController.PLAY_GPS_GUARD_MS
        controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(controller.state.value.isPlaying)
        dispatched.clear()
        controller.seekDown()
        assertEquals(1, dispatched.size)
        assertEquals(RadioServiceCommand.ACTION_FM_PREV, dispatched[0].action)
        assertNull("seekDown must never dispatch headless method_seekDown", dispatched[0].method)
        assertTrue(controller.state.value.isPlaying)

        // 4. Broadcast frequency sync updates FM and ignores AM
        controller.onRadioBroadcast(
            action = RadioController.ACTION_FREQ_VALUE,
            fmOrAm = "AM",
            freqStr = "999 kHz",
            freqAny = 999
        )
        assertEquals(1058, controller.state.value.freqTenths)

        controller.onRadioBroadcast(
            action = RadioController.ACTION_FREQ_VALUE,
            fmOrAm = "FM1",
            freqStr = "101.8 MHz"
        )
        assertEquals(1018, controller.state.value.freqTenths)
    }

    @Test
    fun tileSinglePassDimensionsBoundsAndNightTileTinterLutWorkCleanly() {
        val validDims = TileValidation.parseValidPngTileDimensions(fakePngOfSize(4_096, width = 256, height = 512))
        assertEquals(256, TileValidation.unpackWidth(validDims))
        assertEquals(512, TileValidation.unpackHeight(validDims))
        assertEquals(-1L, TileValidation.parseValidPngTileDimensions(fakePngOfSize(2049, width = 256, height = 256)))
        assertEquals(-1L, TileValidation.parseValidPngTileDimensions(fakePngOfSize(4_096, width = 1025, height = 256)))
        assertEquals(-1L, TileValidation.parseValidPngTileDimensions(null))

        // Tile coordinate bounds validation (z0..z22)
        assertTrue(TileRepository.isValidTileCoord(0, 0, 0))
        assertFalse(TileRepository.isValidTileCoord(0, 1, 0))
        assertTrue(TileRepository.isValidTileCoord(16, 65535, 65535))
        assertFalse(TileRepository.isValidTileCoord(16, 65536, 0))
        assertFalse(TileRepository.isValidTileCoord(16, -1, 0))
        assertFalse(TileRepository.isValidTileCoord(-1, 0, 0))
        assertFalse(TileRepository.isValidTileCoord(23, 0, 0))

        // NightTileTinter pure-white OSM pixel -> dark cool slate-navy (R < G < B, all dark)
        val whiteRgb565 = 0xFFFF
        val nightWhite565 = NightTileTinter.tintRgb565Pixel(whiteRgb565).toInt() and 0xFFFF
        val r5 = (nightWhite565 ushr 11) and 0x1F
        val g6 = (nightWhite565 ushr 5) and 0x3F
        val b5 = nightWhite565 and 0x1F
        val r8 = (r5 shl 3) or (r5 ushr 2)
        val g8 = (g6 shl 2) or (g6 ushr 4)
        val b8 = (b5 shl 3) or (b5 ushr 2)
        assertTrue("Expected dark slate R < 30 for inverted white, got $r8", r8 in 8..28)
        assertTrue("Expected cool tint B > R, got R=$r8 G=$g8 B=$b8", b8 > g8 && g8 > r8)

        // NightTileTinter ARGB_8888 preserves alpha and maps black -> bright cool road/label tone
        val blackArgb = 0x80000000.toInt()
        val nightBlack = NightTileTinter.tintArgb8888Pixel(blackArgb)
        assertEquals(0x80, (nightBlack ushr 24) and 0xFF)
        assertEquals(190, (nightBlack ushr 16) and 0xFF)
        assertEquals(217, (nightBlack ushr 8) and 0xFF)
        assertEquals(255, nightBlack and 0xFF)
    }

    @Test
    fun radioControllerSyncsWarmAndColdGalaRadioRapidSeekCyrillicAmAndFocus() {
        var nowMs = 10_000L
        val commands = mutableListOf<RadioServiceCommand>()
        val broadcasts = mutableListOf<RadioSyncBroadcast>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var startedPlayingCount = 0

        val controller = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { commands += it },
            onSendBroadcast = { broadcasts += it },
            onStartedPlaying = { startedPlayingCount++ },
            scheduler = { delayMs, task -> scheduled += delayMs to task },
            clockMs = { nowMs }
        )

        // 1. Launcher tune emits xy.update.freq kHz broadcast & own echo is ignored
        controller.setFrequencyTenths(1058)
        assertEquals(1058, controller.state.value.freqTenths)
        assertTrue(controller.state.value.isPlaying)
        assertEquals(1, startedPlayingCount)
        assertEquals(listOf(RadioSyncBroadcast(RadioController.ACTION_UPDATE_FREQ, 105800)), broadcasts)

        // Own echo must be ignored
        controller.onRadioBroadcast(
            action = RadioController.ACTION_UPDATE_FREQ,
            freqAny = 105800,
            origin = RadioSyncBroadcast.ORIGIN_LAUNCHER
        )
        assertEquals(1058, controller.state.value.freqTenths)

        // 2. Cold GalaRadio open: stale OEM echo (102.3) within open window is re-asserted instead of clobbering 105.8
        broadcasts.clear()
        commands.clear()
        scheduled.clear()
        controller.onRadioAppOpened()
        assertEquals("Opening GalaRadio with pending freq schedules delayed re-asserts", 3, scheduled.size)

        nowMs += 300L
        controller.onRadioBroadcast(
            action = RadioController.ACTION_FREQ_VALUE,
            fmOrAm = "FM1",
            freqStr = "102.3 MHz"
        )
        assertEquals("Stale cold-boot echo must NOT overwrite launcher 105.8", 1058, controller.state.value.freqTenths)
        assertTrue("Re-assert must dispatch setFreq=105800", commands.any { it.paramFreqKhz == 105800 })
        assertTrue("Re-assert must broadcast xy.update.freq=105800", broadcasts.any { it.freqKhz == 105800 })

        // Matching echo from GalaRadio confirms sync & clears pending state
        controller.onRadioBroadcast(
            action = RadioController.ACTION_FREQ_VALUE,
            fmOrAm = "FM1",
            freqStr = "105.8 MHz"
        )
        assertEquals(1058, controller.state.value.freqTenths)

        // Subsequent genuine in-app tune in GalaRadio updates launcher cleanly
        controller.onRadioBroadcast(
            action = RadioController.ACTION_FREQ_VALUE,
            fmOrAm = "FM1",
            freqStr = "104.3 MHz"
        )
        assertEquals(1043, controller.state.value.freqTenths)

        // 3. AM kHz on xy.update.freq, Cyrillic "кГц", bare "AM 999"/"AM1 999" strings, and non-FM "P9 8.5" must all be ignored
        controller.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = 999)
        assertEquals(1043, controller.state.value.freqTenths)
        assertNull(RadioController.parseBroadcastFreqUpdate(null, "999 кГц", null, null))
        assertNull(RadioController.parseBroadcastFreqUpdate(null, "AM 999", null, null))
        assertNull(RadioController.parseBroadcastFreqUpdate(null, "AM1 999", null, null))
        assertNull(RadioController.parseFreqToTenths("P9 8.5", -1))
        assertEquals(1023, RadioController.parseFreqToTenths("FM1 102.3", -1))

        // 4a. Freeze-free seekUp sends xy.android.fmradio.frd; GalaRadio stepping to a new found station
        //     cancels the 450ms launcher preset fallback cleanly
        commands.clear()
        broadcasts.clear()
        scheduled.clear()
        controller.seekUp()
        assertEquals(1, commands.size)
        assertEquals(RadioServiceCommand.ACTION_FM_NEXT, commands[0].action)
        assertEquals(1, scheduled.size)
        assertEquals(RadioController.SAVED_STEP_FALLBACK_MS, scheduled[0].first)

        // GalaRadio responds with a found station (95.6 MHz != 104.3)
        controller.onRadioBroadcast(
            action = RadioController.ACTION_FREQ_VALUE,
            fmOrAm = "FM1",
            freqStr = "95.6 MHz"
        )
        assertEquals(956, controller.state.value.freqTenths)
        commands.clear()
        scheduled[0].second.invoke()
        assertTrue("Fallback must be cancelled when GalaRadio switched stations", commands.isEmpty())
        assertEquals(956, controller.state.value.freqTenths)

        // 4b. When GalaRadio has no saved stations (echoes unchanged frequency), 450ms fallback steps launcher presets
        controller.setFrequencyTenths(1023)
        commands.clear()
        broadcasts.clear()
        scheduled.clear()
        controller.seekUp()
        assertEquals(RadioServiceCommand.ACTION_FM_NEXT, commands.single().action)
        // GalaRadio's RadioService still broadcasts unchanged 102.3 when SaveNext() returns early
        controller.onRadioBroadcast(
            action = RadioController.ACTION_FREQ_VALUE,
            fmOrAm = "FM1",
            freqStr = "102.3 MHz"
        )
        controller.onRadioBroadcast(
            action = RadioController.ACTION_UPDATE_FREQ,
            freqAny = 102300
        )
        commands.clear()
        scheduled.single().second.invoke()
        assertEquals("Fallback must step to next preset 104.3", 1043, controller.state.value.freqTenths)
        assertTrue(commands.any { it.method == RadioServiceCommand.METHOD_SET_FREQ && it.paramFreqKhz == 104300 })

        // 4c. Rapid double-tap supersedes the first fallback token so only the latest fallback runs
        commands.clear()
        scheduled.clear()
        controller.seekDown()
        controller.seekDown()
        assertEquals(2, scheduled.size)
        commands.clear()
        scheduled[0].second.invoke()
        assertTrue("Superseded fallback token must be a no-op", commands.isEmpty())
        scheduled[1].second.invoke()
        assertEquals("Active fallback token steps backward to 102.3", 1023, controller.state.value.freqTenths)

        // 4d. Manual tune, mute, external audio focus loss, setaudiotogps, isplay=0, and unregister cancel pending fallback
        scheduled.clear()
        controller.seekUp()
        controller.togglePlayMute()
        commands.clear()
        scheduled.single().second.invoke()
        assertTrue("togglePlayMute must cancel pending fallback", commands.isEmpty())

        nowMs += RadioController.TERMINATE_SETTLE_MS
        scheduled.clear()
        controller.seekUp()
        controller.onExternalAudioTookFocus()
        assertFalse(controller.state.value.isPlaying)
        commands.clear()
        scheduled.single().second.invoke()
        assertTrue("onExternalAudioTookFocus must cancel pending fallback (no FM audio hijack)", commands.isEmpty())
        assertFalse(controller.state.value.isPlaying)

        nowMs += RadioController.TERMINATE_SETTLE_MS
        scheduled.clear()
        controller.seekUp()
        nowMs += RadioController.PLAY_GPS_GUARD_MS
        controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        commands.clear()
        scheduled.single().second.invoke()
        assertTrue("ACTION_SET_AUDIO_TO_GPS must cancel pending fallback", commands.isEmpty())
        assertFalse(controller.state.value.isPlaying)

        scheduled.clear()
        controller.seekUp()
        controller.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 0)
        commands.clear()
        scheduled.single().second.invoke()
        assertTrue("ACTION_IS_PLAY=0 must cancel pending fallback", commands.isEmpty())
        assertFalse(controller.state.value.isPlaying)

        scheduled.clear()
        controller.seekUp()
        controller.stepFrequency(+1)
        commands.clear()
        scheduled.single().second.invoke()
        assertTrue("stepFrequency/setFrequencyTenths must cancel pending fallback", commands.isEmpty())

        // 4e. Silent 450ms timeout (zero broadcasts from GalaRadio) triggers preset fallback cleanly
        controller.setFrequencyTenths(1018)
        scheduled.clear()
        commands.clear()
        controller.seekDown()
        commands.clear()
        scheduled.single().second.invoke()
        assertEquals("Silent timeout wraps backward 101.8 -> 105.8", 1058, controller.state.value.freqTenths)

        // 4f. stepFrequency wraps cleanly at FM band edges (87.5 <-> 108.0) and unregister cancels pending fallback
        controller.setFrequencyTenths(FmRadioPresets.MAX_TENTHS)
        controller.stepFrequency(+1)
        assertEquals(FmRadioPresets.MIN_TENTHS, controller.state.value.freqTenths)
        controller.stepFrequency(-1)
        assertEquals(FmRadioPresets.MAX_TENTHS, controller.state.value.freqTenths)

        scheduled.clear()
        controller.seekUp()
        controller.unregister()
        commands.clear()
        scheduled.single().second.invoke()
        assertTrue("unregister must cancel pending fallback", commands.isEmpty())

        // 5. External audio focus takeover marks FM not playing
        controller.setFrequencyTenths(1043)
        controller.onExternalAudioTookFocus()
        assertFalse(controller.state.value.isPlaying)
        assertEquals("104.3", controller.state.value.formattedMhz)

        // 6. Regression: ACTION_UPDATE_FREQ rejects String AM kHz ("999") & accepts Double MHz (102.3),
        //    parseFreqToTenths prefers decimal MHz over channel number ("Ch 88 102.3"), and isplay=1 signals focus
        var startedCount = 0
        val syncController = RadioController(
            initialFreqTenths = 1043,
            onDispatchCommand = {},
            onStartedPlaying = { startedCount++ }
        )
        syncController.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = "999")
        assertEquals("String AM kHz 999 on ACTION_UPDATE_FREQ must NOT alias to 99.9 MHz", 1043, syncController.state.value.freqTenths)
        syncController.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = 102.3)
        assertEquals("Double MHz 102.3 on ACTION_UPDATE_FREQ must tune cleanly", 1023, syncController.state.value.freqTenths)
        assertEquals(1023, RadioController.parseFreqToTenths("Ch 88 102.3", -1))
        syncController.onRadioBroadcast(action = RadioController.ACTION_IS_PLAY, isPlayRaw = 1)
        assertTrue(syncController.state.value.isPlaying)
        assertTrue("ACTION_IS_PLAY=1 must notify onStartedPlaying", startedCount >= 1)
    }

    @Test
    fun radioEditablePresetsPersistNormalizeAndStepFallbackCleanly() {
        // 1. FmRadioPresets parser/encoder validation, DoS length/delimiter cap & partial corruption repair
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse(null))
        assertEquals(FmRadioPresets.DEFAULTS, FmRadioPresets.parse("   "))
        assertEquals(listOf(910, 956, 1005, 1038), FmRadioPresets.parse("910,956,1005,1038"))
        assertEquals(listOf(910, 956, 1005, 1038), FmRadioPresets.parse("910|956|1005|1038"))
        assertEquals(listOf(910, 956, 1043, 1058), FmRadioPresets.parse("910,956"))
        assertEquals(listOf(910, 1023, 1043, 1058), FmRadioPresets.parse("910,abc,500,1090"))
        assertEquals(listOf(910, 956, 1005, 1038), FmRadioPresets.parse("910,956,1005,1038,1070"))
        assertEquals(
            "Oversized/high-delimiter SharedPreferences string must reject in O(1) to defaults",
            FmRadioPresets.DEFAULTS,
            FmRadioPresets.parse(",".repeat(10_000))
        )
        assertEquals(
            FmRadioPresets.DEFAULTS,
            FmRadioPresets.parse("910," + " ".repeat(FmRadioPresets.MAX_ENCODED_LEN))
        )
        assertEquals("910,1023,1043,1075", FmRadioPresets.encode(listOf(910, 100, 1043, 1075)))

        // 2. Constructor clamps out-of-range initial freq & presets; saving a found GalaRadio station persists immutably
        val persistedSnapshots = mutableListOf<List<Int>>()
        val controller = RadioController(
            initialFreqTenths = 9999,
            initialPresetsTenths = listOf(100, 1023, 1043, 2000),
            onSavePresetsTenths = { persistedSnapshots += it },
            onDispatchCommand = {}
        )
        assertEquals(FmRadioPresets.MAX_TENTHS, controller.state.value.freqTenths)
        assertEquals(listOf(1018, 1023, 1043, 1058), controller.state.value.presetsTenths)

        // GalaRadio broadcasts a found station (99.4 MHz)
        controller.onRadioBroadcast(
            action = RadioController.ACTION_FREQ_VALUE,
            fmOrAm = "FM1",
            freqStr = "99.4 MHz"
        )
        assertEquals(994, controller.state.value.freqTenths)

        val beforePresets = controller.state.value.presetsTenths
        controller.saveCurrentFreqToPreset(1)
        assertEquals(listOf(1018, 994, 1043, 1058), controller.state.value.presetsTenths)
        assertEquals(listOf(1018, 1023, 1043, 1058), beforePresets)
        assertEquals(listOf(listOf(1018, 994, 1043, 1058)), persistedSnapshots)

        // Saving identical frequency into same slot is a no-op (no redundant PrefsStore write)
        controller.saveCurrentFreqToPreset(1)
        assertEquals(1, persistedSnapshots.size)

        // Out-of-bounds slot indices must be safely ignored
        controller.saveCurrentFreqToPreset(-1)
        controller.saveCurrentFreqToPreset(4)
        assertEquals(1, persistedSnapshots.size)

        // Failed dispatch on seekUp (e.g. headless controller with null context/dispatcher) must not arm fallback
        val failedScheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val headlessController = RadioController(
            context = null,
            initialFreqTenths = 1023,
            scheduler = { d, task -> failedScheduled += d to task }
        )
        headlessController.seekUp()
        assertTrue("Failed dispatch must not schedule fallback timer", failedScheduled.isEmpty())
        assertFalse(headlessController.state.value.isPlaying)

        // 3. Fallback preset resolution covers wrap-around, custom order, between-presets, and duplicates
        val defaults = listOf(1018, 1023, 1043, 1058)
        assertEquals(1043, FmRadioPresets.resolveNextPresetTenths(1023, defaults, forward = true))
        assertEquals(1018, FmRadioPresets.resolveNextPresetTenths(1058, defaults, forward = true))
        assertEquals(1058, FmRadioPresets.resolveNextPresetTenths(1018, defaults, forward = false))
        assertEquals(1043, FmRadioPresets.resolveNextPresetTenths(1031, defaults, forward = true))
        assertEquals(1023, FmRadioPresets.resolveNextPresetTenths(1031, defaults, forward = false))
        assertEquals(1018, FmRadioPresets.resolveNextPresetTenths(1075, defaults, forward = true))
        assertEquals(1058, FmRadioPresets.resolveNextPresetTenths(880, defaults, forward = false))

        // Unsorted custom presets follow slot order when currently on a saved slot
        val customOrder = listOf(1058, 910, 1023, 985)
        assertEquals(1023, FmRadioPresets.resolveNextPresetTenths(910, customOrder, forward = true))
        assertEquals(1058, FmRadioPresets.resolveNextPresetTenths(910, customOrder, forward = false))

        // Duplicate slots collapse cleanly without stalling; all identical slots avoid pointless self-retune
        val withDupes = listOf(994, 994, 1043, 1058)
        assertEquals(1043, FmRadioPresets.resolveNextPresetTenths(994, withDupes, forward = true))
        assertEquals(1058, FmRadioPresets.resolveNextPresetTenths(994, withDupes, forward = false))
        val allSame = listOf(1023, 1023, 1023, 1023)
        assertNull(FmRadioPresets.resolveNextPresetTenths(1023, allSame, forward = true))
        assertEquals(1023, FmRadioPresets.resolveNextPresetTenths(994, allSame, forward = true))
    }

    @Test
    fun tilePaletteGatePreventsDayNightToctouUnderContentionAndGuardsOfflineMisses() {
        val gate = TilePaletteGate(initialNight = true)
        val cache = ConcurrentHashMap<Long, Boolean>()

        // 1. Idempotent flip to same palette must be a no-op
        var evictCount = 0
        assertFalse(gate.flipIfChanged(isNight = true) { evictCount++ })
        assertEquals(0, evictCount)
        assertEquals(0, gate.generation())

        // 2. Deterministic TOCTOU barrier: decode/tint completes outside lock, flip+evict occurs
        // right before commitIfCurrent -> stale Night tile must be rejected and NEVER cached.
        val decodeStarted = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val committedStale = AtomicBoolean(true)
        val worker = Thread {
            val token = gate.snapshotPacked()
            val genAtStart = TilePaletteGate.unpackGeneration(token)
            val applyNight = TilePaletteGate.unpackIsNight(token)
            assertEquals(0, genAtStart)
            assertTrue(applyNight)
            decodeStarted.countDown()
            assertTrue(allowCommit.await(5, TimeUnit.SECONDS))
            val stored = gate.commitIfCurrent(genAtStart) {
                cache[1L] = applyNight
            }
            committedStale.set(stored)
        }
        worker.start()
        assertTrue(decodeStarted.await(5, TimeUnit.SECONDS))
        assertTrue(gate.flipIfChanged(isNight = false) { cache.clear(); evictCount++ })
        assertEquals(1, gate.generation())
        allowCommit.countDown()
        worker.join(5_000)
        assertFalse("Stale Night tile must NEVER commit after Day flip", committedStale.get())
        assertTrue("Cache must remain empty after stale commit rejection", cache.isEmpty())

        // 3. Reverse order: valid Day tile commits, then Night flip atomically evicts it
        val dayToken = gate.snapshotPacked()
        assertFalse(TilePaletteGate.unpackIsNight(dayToken))
        assertTrue(gate.commitIfCurrent(TilePaletteGate.unpackGeneration(dayToken)) {
            cache[1L] = false
        })
        assertEquals(false, cache[1L])
        assertTrue(gate.flipIfChanged(isNight = true) { cache.clear() })
        assertTrue("Night flip must evict previously cached Day tile", cache.isEmpty())

        // 4. Multi-threaded contention stress test: 4 workers + 2 flippers across 10,000 concurrent ops
        val pool = Executors.newFixedThreadPool(6)
        val running = AtomicBoolean(true)
        val staleRejections = AtomicInteger(0)
        val validCommits = AtomicInteger(0)
        val mismatchObserved = AtomicBoolean(false)
        val flipCount = AtomicInteger(0)
        val startBarrier = CountDownLatch(1)
        val workersDone = CountDownLatch(6)

        // 4 tile decode/commit workers
        repeat(4) { workerId ->
            pool.execute {
                try {
                    startBarrier.await(5, TimeUnit.SECONDS)
                    var iter = 0
                    while (running.get() && iter < 4_000) {
                        val tok = gate.snapshotPacked()
                        val gen = TilePaletteGate.unpackGeneration(tok)
                        val isNight = TilePaletteGate.unpackIsNight(tok)
                        // Simulate work outside paletteLock
                        if ((iter and 3) == 0) Thread.yield()
                        val key = ((workerId * 16) + (iter and 15)).toLong()
                        val ok = gate.commitIfCurrent(gen) {
                            cache[key] = isNight
                        }
                        if (ok) validCommits.incrementAndGet() else staleRejections.incrementAndGet()
                        iter++
                    }
                } finally {
                    workersDone.countDown()
                }
            }
        }
        // 2 rapid Day<->Night flippers verifying cache palette homogeneity under paletteLock
        repeat(2) { flipperId ->
            pool.execute {
                try {
                    startBarrier.await(5, TimeUnit.SECONDS)
                    for (i in 0 until 1_000) {
                        val targetNight = ((i + flipperId) and 1) == 0
                        gate.flipIfChanged(targetNight) {
                            val previousNight = !targetNight
                            if (cache.values.any { it != previousNight }) {
                                mismatchObserved.set(true)
                            }
                            cache.clear()
                            flipCount.incrementAndGet()
                        }
                        if ((i and 7) == 0) Thread.yield()
                    }
                } finally {
                    workersDone.countDown()
                }
            }
        }

        startBarrier.countDown()
        assertTrue("Stress test threads must finish within timeout", workersDone.await(15, TimeUnit.SECONDS))
        running.set(false)
        pool.shutdownNow()

        assertFalse("Zero wrong-palette tiles may ever exist in cache across flips", mismatchObserved.get())
        val finalToken = gate.snapshotPacked()
        val finalNight = TilePaletteGate.unpackIsNight(finalToken)
        assertTrue("Final cache must contain only current palette tiles", cache.values.all { it == finalNight })
        assertTrue("Stress test must execute real commits and flips", validCommits.get() > 0 && flipCount.get() > 0)

        // 5. Phase-1->Phase-2 & rescanStorage offlineMissKeys guard
        assertFalse(TileRepository.shouldRecordOfflineMiss(externalReadyAtStart = false, storageGenAtStart = 0, currentStorageGen = 0))
        assertFalse(TileRepository.shouldRecordOfflineMiss(externalReadyAtStart = false, storageGenAtStart = 0, currentStorageGen = 1))
        assertFalse(TileRepository.shouldRecordOfflineMiss(externalReadyAtStart = true, storageGenAtStart = 1, currentStorageGen = 2))
        assertTrue(TileRepository.shouldRecordOfflineMiss(externalReadyAtStart = true, storageGenAtStart = 2, currentStorageGen = 2))

        // 6. inFlight generation superseding prevents stale tokens from blocking new palette loads
        val inFlight = ConcurrentHashMap<Long, Int>()
        val tileKey = TileRepository.packTileKey(16, 48441, 20672)
        assertTrue(TileRepository.acquireInFlightSlot(inFlight, tileKey, genToken = 1))
        assertFalse("Duplicate same-gen must dedup", TileRepository.acquireInFlightSlot(inFlight, tileKey, genToken = 1))
        assertFalse("Older stale gen must never clobber newer", TileRepository.acquireInFlightSlot(inFlight, tileKey, genToken = 0))
        assertTrue("Newer gen must supersede stale gen atomically", TileRepository.acquireInFlightSlot(inFlight, tileKey, genToken = 2))
        assertEquals(2, inFlight[tileKey])
    }

    @Test
    fun tileDiskCacheCreatesNoMediaMarkerAndBuildsSafeMediaStoreLikePattern() {
        val tempDir = Files.createTempDirectory("lacetti-nomedia-test").toFile()
        try {
            val cacheDir = File(tempDir, "hulauncher/cache")
            assertFalse(File(cacheDir, ".nomedia").exists())
            assertFalse(File(cacheDir.parentFile, ".nomedia").exists())

            assertEquals(NoMediaEnsureResult.CREATED_NOW, TileDiskCache.ensureNoMediaMarker(cacheDir))
            assertEquals(NoMediaEnsureResult.CREATED_NOW, TileDiskCache.ensureNoMediaMarker(cacheDir.parentFile!!))
            assertTrue("Cache dir must contain .nomedia to hide map tiles from Gallery", File(cacheDir, ".nomedia").isFile)
            assertTrue("Parent hulauncher dir must also contain .nomedia", File(cacheDir.parentFile, ".nomedia").isFile)

            // Idempotent when called repeatedly — returns ALREADY_PRESENT so MediaStore IPC runs at most once
            assertEquals(NoMediaEnsureResult.ALREADY_PRESENT, TileDiskCache.ensureNoMediaMarker(cacheDir))
            assertTrue(File(cacheDir, ".nomedia").isFile)

            // Non-file collision at .nomedia returns FAILED cleanly
            val blockedDir = File(tempDir, "blocked")
            assertTrue(File(blockedDir, ".nomedia").mkdirs())
            assertEquals(NoMediaEnsureResult.FAILED, TileDiskCache.ensureNoMediaMarker(blockedDir))

            // Descendant LIKE prefix escapes SQL wildcards and requires trailing slash (never matches sibling files)
            assertEquals(
                "/storage/emulated/0/hulauncher/cache/%",
                TileDiskCache.buildMediaStoreDescendantLikePattern("/storage/emulated/0/hulauncher/cache/")
            )
            assertEquals(
                "/storage/emulated/0/hulauncher/%",
                TileDiskCache.buildMediaStoreDescendantLikePattern("/storage/emulated/0/hulauncher")
            )
            assertEquals(
                "/sdcard/map\\_100\\%/cache/%",
                TileDiskCache.buildMediaStoreDescendantLikePattern("/sdcard/map_100%/cache")
            )
            assertNull(TileDiskCache.buildMediaStoreDescendantLikePattern("/"))
            assertNull(TileDiskCache.buildMediaStoreDescendantLikePattern(""))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tileValidationExactSizeBoundariesShortHeaderAndEveryMagicAndIhdrByteCorruption() {
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(500)))
        assertTrue(TileValidation.isValidPngTile(fakePngOfSize(501)))
        assertTrue(TileValidation.isValidPngTile(fakePngOfSize(TileValidation.MAX_PNG_BYTES)))
        assertFalse(TileValidation.isValidPngTile(fakePngOfSize(TileValidation.MAX_PNG_BYTES + 1)))

        // < 24 bytes rejected by parsePngDimensions
        assertEquals(-1L, TileValidation.parsePngDimensions(fakePngOfSize(23)))

        // Corrupting ANY magic byte 0..7 or IHDR length byte 8..11 must be rejected
        for (idx in 0..11) {
            val bad = fakePngOfSize(1_024)
            bad[idx] = (bad[idx].toInt() xor 0xFF).toByte()
            assertFalse("Corrupted byte at index $idx must fail validation", TileValidation.isValidPngTile(bad))
        }

        // Custom maxDim enforcement
        assertTrue(TileValidation.hasValidPngDimensions(fakePngOfSize(1_024, 256, 256), maxDim = 256))
        assertFalse(TileValidation.hasValidPngDimensions(fakePngOfSize(1_024, 257, 256), maxDim = 256))
        assertFalse(TileValidation.hasValidPngDimensions(fakePngOfSize(1_024, 256, 257), maxDim = 256))
    }

    @Test
    fun nightTileTinterExhaustive65536Rgb565LutSweepAndArgbAlphaPreservation() {
        fun unpack565(raw: Short): Triple<Int, Int, Int> {
            val v = raw.toInt() and 0xFFFF
            return Triple((v ushr 11) and 0x1F, (v ushr 5) and 0x3F, v and 0x1F)
        }

        // Sweep all 65,536 RGB565 entries to ensure zero exceptions and valid channel ranges
        var blackOut = 0
        var whiteOut = 0
        for (px in 0 until 65_536) {
            val tinted = NightTileTinter.tintRgb565Pixel(px)
            val (r5, g6, b5) = unpack565(tinted)
            assertTrue(r5 in 0..31 && g6 in 0..63 && b5 in 0..31)
            if (px == 0x0000) blackOut = tinted.toInt() and 0xFFFF
            if (px == 0xFFFF) whiteOut = tinted.toInt() and 0xFFFF
        }
        val (br, bg, bb) = unpack565(blackOut.toShort())
        val (wr, wg, wb) = unpack565(whiteOut.toShort())
        assertTrue("Inverted black must be brighter than inverted white", br > wr && bg > wg && bb > wb)

        // R/G/B primary checks and strict non-increasing inversion monotonicity across full channel ramps
        var prevR = 31
        for (r5 in 0..31) {
            val (nr, _, _) = unpack565(NightTileTinter.tintRgb565Pixel(r5 shl 11))
            assertTrue("R ramp must be monotonically non-increasing at r5=$r5 ($nr > $prevR)", nr <= prevR)
            prevR = nr
        }
        var prevG = 63
        for (g6 in 0..63) {
            val (_, ng, _) = unpack565(NightTileTinter.tintRgb565Pixel(g6 shl 5))
            assertTrue("G ramp must be monotonically non-increasing at g6=$g6 ($ng > $prevG)", ng <= prevG)
            prevG = ng
        }
        var prevB = 31
        for (b5 in 0..31) {
            val (_, _, nb) = unpack565(NightTileTinter.tintRgb565Pixel(b5))
            assertTrue("B ramp must be monotonically non-increasing at b5=$b5 ($nb > $prevB)", nb <= prevB)
            prevB = nb
        }

        // ARGB8888 alpha preservation across 0x00, 0x55, 0x80, 0xFF
        for (alpha in listOf(0x00, 0x55, 0x80, 0xFF)) {
            val argb = (alpha shl 24) or 0x008040C0
            val tinted = NightTileTinter.tintArgb8888Pixel(argb)
            assertEquals("Alpha 0x${alpha.toString(16)} must be preserved", alpha, (tinted ushr 24) and 0xFF)
        }
    }

    @Test
    fun tileRepositoryKeyPackingBoundariesCoordChecksPaletteGateAndInFlightStress() {
        val z0 = TileRepository.packTileKey(0, 0, 0)
        assertEquals(Triple(0, 0, 0), Triple(TileRepository.unpackZ(z0), TileRepository.unpackX(z0), TileRepository.unpackY(z0)))

        val max22 = (1 shl 22) - 1
        val z22 = TileRepository.packTileKey(22, max22, max22)
        assertEquals(Triple(22, max22, max22), Triple(TileRepository.unpackZ(z22), TileRepository.unpackX(z22), TileRepository.unpackY(z22)))

        assertTrue(TileRepository.isValidTileCoord(22, max22, max22))
        assertFalse(TileRepository.isValidTileCoord(22, max22 + 1, 0))
        assertFalse(TileRepository.isValidTileCoord(16, 0, -1))
        assertFalse(TileRepository.isValidTileCoord(16, 0, 1 shl 16))

        val gate = TilePaletteGate(initialNight = false)
        assertTrue(gate.isCurrent(0))
        assertFalse(gate.isCurrent(1))
        assertTrue(gate.flipIfChanged(isNight = true) {})
        assertFalse(gate.isCurrent(0))
        assertTrue(gate.isCurrent(1))

        // Multi-threaded acquireInFlightSlot stress: exactly one winner per generation, strictly monotonic
        val map = ConcurrentHashMap<Long, Int>()
        val key = TileRepository.packTileKey(15, 1000, 2000)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val winsPerGen = Array(50) { AtomicInteger(0) }
        val regressed = AtomicBoolean(false)
        repeat(4) {
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    for (g in 1..50) {
                        if (TileRepository.acquireInFlightSlot(map, key, g)) {
                            winsPerGen[g - 1].incrementAndGet()
                        }
                        val cur = map[key] ?: 0
                        if (cur < g) regressed.set(true)
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertFalse("Generation in inFlight map must never regress", regressed.get())
        assertEquals(50, map[key])
        assertTrue("Each generation wins at most once", winsPerGen.all { it.get() <= 1 })
        assertEquals("Final generation must have exactly 1 winner", 1, winsPerGen.last().get())
    }

    @Test
    fun tileDiskCachePruneCleansEmptySubdirsIgnoresNonPngAndHandlesEdgeArgs() {
        val tempDir = Files.createTempDirectory("lacetti-prune-edges").toFile()
        try {
            val cacheRoot = File(tempDir, "cache").apply { mkdirs() }
            val t1 = File(cacheRoot, "14/100/1.png").apply { parentFile?.mkdirs(); writeBytes(ByteArray(1_024)); setLastModified(1_000L) }
            val t2 = File(cacheRoot, "14/100/2.png").apply { parentFile?.mkdirs(); writeBytes(ByteArray(1_024)); setLastModified(2_000L) }
            val nonPng = File(cacheRoot, "15/200/readme.txt").apply { parentFile?.mkdirs(); writeBytes(ByteArray(8_192)); setLastModified(100L) }

            // Under limit -> deletes 0
            assertEquals(0, TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 2_048L, maxScanFiles = 100))
            assertTrue(t1.exists() && t2.exists())

            // Over limit -> deletes both PNGs, cleans empty {z}/{x} and {z}, keeps root and non-PNG file
            assertEquals(2, TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 500L, maxScanFiles = 100))
            assertFalse(File(cacheRoot, "14/100").exists())
            assertFalse(File(cacheRoot, "14").exists())
            assertTrue("Cache root itself must never be deleted", cacheRoot.isDirectory)
            assertTrue("Non-PNG files must be ignored", nonPng.isFile)

            // Edge arguments: maxScanFiles <= 0 and regular file instead of directory -> 0
            assertEquals(0, TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 0L, maxScanFiles = 0))
            assertEquals(0, TileDiskCache.pruneDirectory(cacheRoot, maxBytes = 0L, maxScanFiles = -5))
            assertEquals(0, TileDiskCache.pruneDirectory(nonPng, maxBytes = 0L, maxScanFiles = 10))

            // Backslash escaping & trailing slash/backslash trimming in MediaStore LIKE pattern
            assertEquals(
                "C:\\\\map\\_100\\%/cache/%",
                TileDiskCache.buildMediaStoreDescendantLikePattern("C:\\map_100%/cache\\\\/")
            )
            assertNull(TileDiskCache.buildMediaStoreDescendantLikePattern("///\\\\"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun osmTileHttpClientBackoffStreakEdgeCasesAndClientErrorProgression() {
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs(null, streak = -5))
        assertEquals(30_000L, OsmTileHttpClient.computeRateLimitBackoffMs("", streak = 0))
        assertEquals(60_000L, OsmTileHttpClient.computeRateLimitBackoffMs("   ", streak = 1))
        assertEquals(120_000L, OsmTileHttpClient.computeRateLimitBackoffMs("NaN", streak = 2))
        assertEquals(240_000L, OsmTileHttpClient.computeRateLimitBackoffMs("abc", streak = 3))

        assertEquals(15_000L, OsmTileHttpClient.computeClientErrorBackoffMs(streak = -3))
        assertEquals(15_000L, OsmTileHttpClient.computeClientErrorBackoffMs(streak = 0))
        assertEquals(30_000L, OsmTileHttpClient.computeClientErrorBackoffMs(streak = 1))
        assertEquals(60_000L, OsmTileHttpClient.computeClientErrorBackoffMs(streak = 2))
        assertEquals(60_000L, OsmTileHttpClient.computeClientErrorBackoffMs(streak = 99))
    }

    @Test
    fun osmTileBackoffGatePreservesRateLimitAcrossCapabilityFlapsAndClearsClientErrorsOnReconnect() {
        val gate = OsmTileBackoffGate()
        gate.setInitialOnline(true)

        // Active HTTP 429 Retry-After: 120s
        assertEquals(120_000L, gate.recordRateLimit("120", nowMonoMs = 1_000L))
        assertTrue(gate.isBackedOff(50_000L))
        assertTrue(gate.isRateLimitBackedOff(50_000L))

        // Secondary interface lost/capability flap while default active network remains online:
        // must NOT flip offline, must NOT clear 429 backoff, and must NOT trigger retry storm
        gate.onNetworkLost(stillOnline = true)
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 50_000L))
        assertTrue(gate.isRateLimitBackedOff(50_000L))

        // Genuine offline -> online while 429 Retry-After is still active preserves server Retry-After
        gate.onNetworkLost(stillOnline = false)
        assertFalse(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 60_000L))
        assertTrue("Active HTTP 429 Retry-After must not be wiped on capability update", gate.isRateLimitBackedOff(60_000L))
        assertFalse(gate.isBackedOff(121_000L))

        // Consecutive client TLS/DNS errors escalate 15s -> 30s -> 60s
        assertEquals(15_000L, gate.recordClientError(nowMonoMs = 200_000L))
        assertTrue(gate.isBackedOff(214_999L))
        assertFalse(gate.isBackedOff(215_000L))
        assertEquals(30_000L, gate.recordClientError(nowMonoMs = 220_000L))
        assertEquals(60_000L, gate.recordClientError(nowMonoMs = 260_000L))
        assertTrue(gate.isBackedOff(300_000L))

        // Genuine offline -> online clears client error backoff immediately and notifies reconnect
        gate.onNetworkLost(stillOnline = false)
        assertTrue(gate.onConnectivitySnapshot(nowOnline = true, nowMonoMs = 265_000L))
        assertFalse(gate.isBackedOff(265_000L))

        // Successful HTTP 200 resets all streaks cleanly
        assertEquals(15_000L, gate.recordClientError(nowMonoMs = 300_000L))
        gate.clearAllBackoffs()
        assertFalse(gate.isBackedOff(300_000L))
        assertEquals(30_000L, gate.recordRateLimit(null, nowMonoMs = 400_000L))
    }

    @Test
    fun mbtilesReaderClosedGuardPreventsUseAfterCloseAndResetResurrection() {
        val tempDir = Files.createTempDirectory("lacetti-mbtiles-close").toFile()
        try {
            val dbFile = File(tempDir, "siberia.mbtiles").apply { writeBytes(ByteArray(128)) }
            val reader = MbtilesReader(dbFile, isExternal = true)
            assertTrue(reader.isAvailable)

            reader.close()
            assertFalse("Closed MbtilesReader must report isAvailable=false", reader.isAvailable)

            // resetFailure() must NEVER resurrect a permanently closed reader
            reader.resetFailure()
            assertFalse("resetFailure must not resurrect closed MbtilesReader", reader.isAvailable)
            assertNull(reader.getTile(10, 500, 300))
            assertEquals(0, reader.getTileCount())
            assertFalse(reader.isAvailable)

            // Concurrent resetFailure() / isAvailable reads after close never observe isAvailable=true
            val pool = Executors.newFixedThreadPool(4)
            val start = CountDownLatch(1)
            val done = CountDownLatch(4)
            val resurrected = AtomicBoolean(false)
            repeat(4) {
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(200) {
                            reader.resetFailure()
                            if (reader.isAvailable) resurrected.set(true)
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            pool.shutdownNow()
            assertFalse("Closed reader must never resurrect under contention", resurrected.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun fmRadioPresetsFormatClampWithSlotAndEmptyInvalidResolution() {
        assertEquals("87.5", FmRadioPresets.formatTenths(875))
        assertEquals("102.3", FmRadioPresets.formatTenths(1023))
        assertEquals("108.0", FmRadioPresets.formatTenths(1080))

        assertEquals(875, FmRadioPresets.clampTenths(500))
        assertEquals(1023, FmRadioPresets.clampTenths(1023))
        assertEquals(1080, FmRadioPresets.clampTenths(1200))

        assertEquals(87.5, FmRadioPresets.clampMhz(70.0), 1e-9)
        assertEquals(102.3, FmRadioPresets.clampMhz(102.3), 1e-9)
        assertEquals(108.0, FmRadioPresets.clampMhz(120.0), 1e-9)

        val base = listOf(1018, 1023, 1043, 1058)
        assertEquals(base, FmRadioPresets.withSlot(base, -1, 999))
        assertEquals(base, FmRadioPresets.withSlot(base, 4, 999))
        assertEquals(base, FmRadioPresets.withSlot(base, 1, 1023))
        assertEquals(listOf(875, 1023, 1043, 1058), FmRadioPresets.withSlot(base, 0, 500))
        assertEquals(listOf(1018, 1023, 1043, 1080), FmRadioPresets.withSlot(base, 3, 1500))

        assertNull(FmRadioPresets.resolveNextPresetTenths(1023, emptyList(), forward = true))
        assertNull(FmRadioPresets.resolveNextPresetTenths(1023, listOf(500, 1500), forward = false))
    }

    @Test
    fun radioDispatchServiceIntentReturnsFalseWhenComponentNameIsNullAcrossApiLevels() {
        val failures = mutableListOf<String>()
        var startCalls = 0

        // API >= 26: startForegroundService returning null is failure (no startService fallback)
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++; "ok" },
                startForegroundService = { null },
                sdkInt = 28,
                onFailure = { msg, _ -> failures += msg }
            )
        )
        assertEquals(0, startCalls)
        assertEquals(1, failures.size)

        // API >= 26: FGS throws IllegalStateException -> fallback startService returns null -> false
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++; null },
                startForegroundService = { throw IllegalStateException("fgs blocked") },
                sdkInt = 28,
                onFailure = { msg, _ -> failures += msg }
            )
        )
        assertEquals(1, startCalls)
        assertEquals(2, failures.size)

        // API < 26: startService returns null -> false
        assertFalse(
            RadioController.dispatchServiceIntentWithFallback(
                startService = { startCalls++; null },
                startForegroundService = { "unused" },
                sdkInt = 25,
                onFailure = { msg, _ -> failures += msg }
            )
        )
        assertEquals(2, startCalls)
        assertEquals(3, failures.size)
    }

    @Test
    fun radioParseAnyFreqAndIsPlayCoverAllNumericAndStringEdgeTypes() {
        assertEquals(1023, RadioController.parseAnyFreqToTenths(102300L))
        assertNull(RadioController.parseAnyFreqToTenths(Int.MAX_VALUE.toLong() + 1L))
        assertNull(RadioController.parseAnyFreqToTenths(-1L))
        assertEquals(1023, RadioController.parseAnyFreqToTenths(1023.toShort()))
        assertNull(RadioController.parseAnyFreqToTenths(100.toByte()))
        assertEquals(1023, RadioController.parseAnyFreqToTenths(102.3f))
        assertNull(RadioController.parseAnyFreqToTenths(Float.NaN))
        assertNull(RadioController.parseAnyFreqToTenths(Float.POSITIVE_INFINITY))
        assertNull(RadioController.parseAnyFreqToTenths(Double.NaN))
        assertNull(RadioController.parseAnyFreqToTenths(Double.NEGATIVE_INFINITY))

        assertNull(RadioController.parseIsPlayValue(Double.NaN))
        assertNull(RadioController.parseIsPlayValue(Float.POSITIVE_INFINITY))
        assertNull(RadioController.parseIsPlayValue(2))
        assertNull(RadioController.parseIsPlayValue(-1))
        assertEquals(true, RadioController.parseIsPlayValue("true"))
        assertEquals(false, RadioController.parseIsPlayValue("FALSE"))
        assertNull(RadioController.parseIsPlayValue(Any()))
        assertNull(RadioController.parseIsPlayValue(null))
    }

    @Test
    fun radioActionUpdateFreqHandlesFloatNanCommaOverlongKhzAndOutOfRangeLong() {
        val controller = RadioController(initialFreqTenths = 1018, onDispatchCommand = {})

        controller.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = 102.3f)
        assertEquals(1023, controller.state.value.freqTenths)

        controller.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = Float.NaN)
        assertEquals(1023, controller.state.value.freqTenths)

        controller.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = "105,8")
        assertEquals(1058, controller.state.value.freqTenths)

        controller.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = "104300")
        assertEquals(1043, controller.state.value.freqTenths)

        controller.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = " ".repeat(35) + "102.3")
        assertEquals(1043, controller.state.value.freqTenths)

        controller.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = 50_000L)
        controller.onRadioBroadcast(action = RadioController.ACTION_UPDATE_FREQ, freqAny = 200_000L)
        assertEquals(1043, controller.state.value.freqTenths)
    }

    @Test
    fun radioOnRadioAppOpenedWithoutPendingWindowExpiryMaxReassertsAndFreqMhz() {
        assertEquals(104.3, RadioState(freqTenths = 1043).freqMhz, 1e-9)

        var nowMs = 10_000L
        val commands = mutableListOf<RadioServiceCommand>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val controller = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { commands += it },
            onSendBroadcast = {},
            scheduler = { delayMs, task -> scheduled += delayMs to task },
            clockMs = { nowMs }
        )

        // Calling onRadioAppOpened with no pending launcher tune schedules nothing
        controller.onRadioAppOpened()
        assertTrue(scheduled.isEmpty())

        // After OEM_OPEN_WINDOW_MS expires, OEM echo wins immediately
        controller.setFrequencyTenths(1058)
        controller.onRadioAppOpened()
        nowMs += RadioController.OEM_OPEN_WINDOW_MS + 1L
        controller.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "102.3 MHz")
        assertEquals(1023, controller.state.value.freqTenths)

        // Exhausting MAX_REASSERTS (3): first 3 mismatches re-assert 105.8, 4th mismatch lets GalaRadio win
        controller.setFrequencyTenths(1058)
        controller.onRadioAppOpened()
        nowMs += 200L
        repeat(3) {
            commands.clear()
            controller.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "101.8 MHz")
            assertEquals(1058, controller.state.value.freqTenths)
            assertTrue(commands.any { it.paramFreqKhz == 105800 })
        }
        commands.clear()
        controller.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "101.8 MHz")
        assertEquals("4th mismatch after exhausting MAX_REASSERTS must adopt OEM freq", 1018, controller.state.value.freqTenths)
        assertTrue(commands.isEmpty())
    }

    @Test
    fun radioMuteAndFocusLossTerminateOemServiceAndScopeUpdateFreq() {
        var nowMs = 10_000L
        val commands = mutableListOf<RadioServiceCommand>()
        val syncBroadcasts = mutableListOf<RadioSyncBroadcast>()
        val termBroadcasts = mutableListOf<RadioTerminateBroadcast>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var startedCount = 0

        val controller = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { commands += it },
            onSendBroadcast = { syncBroadcasts += it },
            onStartedPlaying = { startedCount++ },
            scheduler = { d, task -> scheduled += d to task },
            clockMs = { nowMs },
            onTerminateBroadcast = { termBroadcasts += it }
        )

        val expectedTerminate = listOf(
            RadioTerminateBroadcast(
                action = RadioController.ACTION_MAINUI_UPDATE,
                targetPackage = RadioServiceCommand.RADIO_PACKAGE,
                extrasKey = RadioController.EXTRA_MAINUI_EXTRAS,
                extrasValues = listOf(
                    RadioController.CMD_KILL_APP_SYNC,
                    "",
                    RadioController.KILL_APP_TARGET_EXTRADIO
                )
            ),
            RadioTerminateBroadcast(
                action = RadioController.ACTION_FM_QUIT,
                targetPackage = RadioServiceCommand.RADIO_PACKAGE
            )
        )
        assertEquals(expectedTerminate, RadioController.buildTerminateBroadcasts())
        // Ensure toIntent() builds cleanly on JVM for both sync and terminate broadcasts
        expectedTerminate.forEach { it.toIntent() }

        // 1. Play from muted uses FGS-first isplay=1 and sends zero terminate broadcasts
        controller.togglePlayMute()
        assertTrue(controller.state.value.isPlaying)
        assertEquals(1, startedCount)
        assertEquals(1, commands.size)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, commands[0].action)
        assertEquals(1, commands[0].isPlay)
        assertTrue(termBroadcasts.isEmpty())

        // 2. Tune sets pendingOemSyncTenths and scopes xy.update.freq to com.acloud.stub.extradio
        commands.clear()
        syncBroadcasts.clear()
        controller.setFrequencyTenths(1058)
        assertEquals(1, syncBroadcasts.size)
        assertEquals(RadioServiceCommand.RADIO_PACKAGE, syncBroadcasts[0].targetPackage)
        syncBroadcasts[0].toIntent()
        controller.onRadioAppOpened()
        assertEquals(3, scheduled.size)

        // 3. Mute via togglePlayMute: NEVER sends isplay=0; terminates RadioService + QtActivity & clears pending sync
        commands.clear()
        syncBroadcasts.clear()
        termBroadcasts.clear()
        controller.togglePlayMute()
        assertFalse(controller.state.value.isPlaying)
        assertTrue("Mute must NOT dispatch isplay=0 to RadioService", commands.isEmpty())
        assertEquals(expectedTerminate, termBroadcasts)

        // Armed delayed open reasserts from before mute must be cancelled via syncGeneration++
        scheduled.forEach { it.second.invoke() }
        assertTrue("Delayed reasserts must not fire after mute", commands.isEmpty())
        assertTrue("Delayed xy.update.freq must not fire after mute", syncBroadcasts.isEmpty())
        // Opening GalaRadio after mute schedules nothing (pendingOemSyncTenths cleared)
        scheduled.clear()
        controller.onRadioAppOpened()
        assertTrue("onRadioAppOpened after mute must not arm stale sync", scheduled.isEmpty())
        // Opening QtActivity re-latches oemRadioPotentiallyAlive -> focus loss cleans up once, then stops
        termBroadcasts.clear()
        controller.onExternalAudioTookFocus()
        assertEquals(expectedTerminate, termBroadcasts)

        // 4. onExternalAudioTookFocus when already muted & cleaned up must NOT spam broadcasts
        termBroadcasts.clear()
        controller.onExternalAudioTookFocus()
        assertFalse(controller.state.value.isPlaying)
        assertTrue("Focus loss while already muted & idle must not spam terminate broadcasts", termBroadcasts.isEmpty())

        // 5. onExternalAudioTookFocus while playing tears down zombie RadioService
        nowMs += RadioController.TERMINATE_SETTLE_MS
        controller.togglePlayMute()
        assertTrue(controller.state.value.isPlaying)
        termBroadcasts.clear()
        controller.onExternalAudioTookFocus()
        assertFalse(controller.state.value.isPlaying)
        assertEquals(expectedTerminate, termBroadcasts)

        // 6. onExternalAudioTookFocus when muted by setaudiotogps after steady-state play still terminates zombie RadioService
        nowMs += RadioController.TERMINATE_SETTLE_MS
        controller.setFrequencyTenths(1043)
        nowMs += RadioController.PLAY_GPS_GUARD_MS
        controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(controller.state.value.isPlaying)
        termBroadcasts.clear()
        controller.onExternalAudioTookFocus()
        assertEquals("Focus loss after setaudiotogps must still terminate zombie RadioService", expectedTerminate, termBroadcasts)
        termBroadcasts.clear()
        controller.onExternalAudioTookFocus()
        assertTrue("Subsequent focus loss after cleanup must not spam broadcasts", termBroadcasts.isEmpty())
    }

    @Test
    fun nightTileTinterBoundedScratchPoolReuseClearAndArgbLutParity() {
        NightTileTinter.clearScratchPools()
        assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())

        // ShortArray pool reuses released array instance and caps at 3 slots
        val s1 = NightTileTinter.acquireShortScratch(65_536)
        NightTileTinter.releaseShortScratch(s1)
        assertEquals(1 to 0, NightTileTinter.scratchPoolSizes())
        val sReused = NightTileTinter.acquireShortScratch(65_536)
        assertSame("Short scratch pool must reuse released buffer", s1, sReused)
        assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())

        repeat(5) { NightTileTinter.releaseShortScratch(ShortArray(65_536)) }
        assertEquals("Short pool must be bounded to 3 slots", 3 to 0, NightTileTinter.scratchPoolSizes())
        // Oversized (> 256x256) buffers are never pooled
        NightTileTinter.clearScratchPools()
        NightTileTinter.releaseShortScratch(ShortArray(512 * 512))
        assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())

        // IntArray pool reuses released array instance, caps at 3, skips oversized, and clears cleanly
        val i1 = NightTileTinter.acquireIntScratch(65_536)
        NightTileTinter.releaseIntScratch(i1)
        assertEquals(0 to 1, NightTileTinter.scratchPoolSizes())
        val iReused = NightTileTinter.acquireIntScratch(65_536)
        assertSame("Int scratch pool must reuse released buffer", i1, iReused)
        repeat(5) { NightTileTinter.releaseIntScratch(IntArray(65_536)) }
        assertEquals("Int pool must be bounded to 3 slots", 0 to 3, NightTileTinter.scratchPoolSizes())
        NightTileTinter.clearScratchPools()
        NightTileTinter.releaseIntScratch(IntArray(512 * 512))
        assertEquals(0 to 0, NightTileTinter.scratchPoolSizes())

        // Exact pixel parity between 768B ARGB LUT and float formula across all 256 channel levels
        for (v in 0..255) {
            val argb = (0xA5 shl 24) or (v shl 16) or ((255 - v) shl 8) or ((v * 3) and 0xFF)
            val actual = NightTileTinter.tintArgb8888Pixel(argb)
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val er = (-0.6888f * r + 189.68f).roundToInt().coerceIn(0, 255)
            val eg = (-0.7380f * g + 217.20f).roundToInt().coerceIn(0, 255)
            val eb = (-0.7992f * b + 278.88f).roundToInt().coerceIn(0, 255)
            val expected = (0xA5 shl 24) or (er shl 16) or (eg shl 8) or eb
            assertEquals("ARGB LUT mismatch at v=$v", expected, actual)
        }
    }

    @Test
    fun mbtilesExternalSchemaValidationAndSymlinkParentHardening() {
        // Regular tables accepted; VIRTUAL TABLE, VIEW, blank, and null rejected
        assertTrue(
            MbtilesReader.isValidExternalTilesTableSql(
                "CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob)"
            )
        )
        assertTrue(MbtilesReader.isValidExternalTilesTableSql("  create table IF NOT EXISTS tiles (a int)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE VIRTUAL TABLE tiles USING fts5(content)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("create  virtual\n\ttable tiles USING rtree(id)"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("CREATE VIEW tiles AS SELECT 1"))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql(""))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql("   "))
        assertFalse(MbtilesReader.isValidExternalTilesTableSql(null))

        // Required 4 MBTiles columns check (case-insensitive)
        assertTrue(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "tile_column", "tile_row", "tile_data")))
        assertTrue(MbtilesReader.hasRequiredTilesColumns(listOf("ZOOM_LEVEL", "Tile_Column", "tile_row", "tile_data", "extra")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "tile_column", "tile_row")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "tile_column", "tile_data")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(listOf("zoom_level", "zoom_level", "tile_column", "tile_row")))
        assertFalse(MbtilesReader.hasRequiredTilesColumns(emptyList()))

        // MbtilesStorage NOFOLLOW_LINKS candidate & parent symlink rejection
        val tempDir = Files.createTempDirectory("lacetti-mbtiles-storage").toFile()
        val outsideDir = Files.createTempDirectory("lacetti-mbtiles-outside").toFile()
        try {
            val realSub = File(tempDir, "Maps").apply { mkdirs() }
            val realFile = File(realSub, "siberia_auto.mbtiles").apply { writeBytes(ByteArray(64)) }
            assertTrue(MbtilesStorage.isSafeExternalCandidate(realFile))
            assertFalse(MbtilesStorage.isSafeExternalCandidate(File(realSub, "missing.mbtiles")))
            assertFalse(MbtilesStorage.isSafeExternalCandidate(realSub))

            val outsideFile = File(outsideDir, "secret.mbtiles").apply { writeBytes(ByteArray(64)) }
            val symFile = File(realSub, "sym.mbtiles")
            if (runCatching { Files.createSymbolicLink(symFile.toPath(), outsideFile.toPath()); true }.getOrDefault(false)) {
                assertFalse("Symlinked MBTiles file must be rejected", MbtilesStorage.isSafeExternalCandidate(symFile))
            }
            val symParent = File(tempDir, "sym_maps")
            if (runCatching { Files.createSymbolicLink(symParent.toPath(), outsideDir.toPath()); true }.getOrDefault(false)) {
                assertFalse(
                    "MBTiles inside symlinked parent dir must be rejected",
                    MbtilesStorage.isSafeExternalCandidate(File(symParent, "secret.mbtiles"))
                )
            }
        } finally {
            tempDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    private fun writeLe16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun writeLe24(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
    }

    private fun writeLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun fakeWebpVp8(size: Int, width: Int = 256, height: Int = 256): ByteArray {
        val b = ByteArray(size)
        "RIFF".toByteArray().copyInto(b, 0)
        writeLe32(b, 4, size - 8)
        "WEBP".toByteArray().copyInto(b, 8)
        "VP8 ".toByteArray().copyInto(b, 12)
        writeLe32(b, 16, size - 20)
        if (size >= 30) {
            b[20] = 0x10 // bit 0 == 0 (keyframe)
            b[23] = 0x9D.toByte(); b[24] = 0x01; b[25] = 0x2A
            writeLe16(b, 26, width and 0x3FFF)
            writeLe16(b, 28, height and 0x3FFF)
        }
        return b
    }

    private fun fakeWebpVp8l(size: Int, width: Int = 256, height: Int = 256): ByteArray {
        val b = ByteArray(size)
        "RIFF".toByteArray().copyInto(b, 0)
        writeLe32(b, 4, size - 8)
        "WEBP".toByteArray().copyInto(b, 8)
        "VP8L".toByteArray().copyInto(b, 12)
        writeLe32(b, 16, size - 20)
        if (size >= 25) {
            b[20] = 0x2F
            val packed = ((width - 1) and 0x3FFF) or (((height - 1) and 0x3FFF) shl 14)
            writeLe32(b, 21, packed)
        }
        return b
    }

    private fun fakeWebpVp8x(size: Int, width: Int = 256, height: Int = 256): ByteArray {
        val b = ByteArray(size)
        "RIFF".toByteArray().copyInto(b, 0)
        writeLe32(b, 4, size - 8)
        "WEBP".toByteArray().copyInto(b, 8)
        "VP8X".toByteArray().copyInto(b, 12)
        writeLe32(b, 16, 10)
        if (size >= 30) {
            writeLe24(b, 24, width - 1)
            writeLe24(b, 27, height - 1)
        }
        return b
    }

    @Test
    fun tileValidationSupportsWebpVp8Vp8lVp8xAndRejectsOomBombsAndCorruption() {
        // 1. Valid VP8, VP8L, VP8X across 1..512 bounds and unified PNG/WebP entry point
        for (webp in listOf(
            fakeWebpVp8(1_200, 256, 256),
            fakeWebpVp8l(900, 256, 256),
            fakeWebpVp8x(1_024, 256, 256)
        )) {
            val dims = TileValidation.parseValidTileDimensions(webp)
            assertEquals(256, TileValidation.unpackWidth(dims))
            assertEquals(256, TileValidation.unpackHeight(dims))
            assertTrue(TileValidation.isValidWebpTile(webp))
            assertTrue(TileValidation.isValidTile(webp))
            assertFalse("WebP must not falsely pass strict PNG-only check", TileValidation.isValidPngTile(webp))
        }
        assertTrue(TileValidation.isValidWebpTile(fakeWebpVp8(512, 512, 512)))
        assertTrue(TileValidation.isValidWebpTile(fakeWebpVp8l(512, 512, 512)))
        assertTrue(TileValidation.isValidWebpTile(fakeWebpVp8x(512, 512, 512)))
        // Legitimate WebP tiles matching OSM PNG stub lengths must NOT be falsely rejected
        assertTrue(TileValidation.isValidTile(fakeWebpVp8(2049, 256, 256)))
        assertTrue(TileValidation.isValidTile(fakeWebpVp8(6725, 256, 256)))
        assertTrue(TileValidation.isValidTile(fakeWebpVp8(TileValidation.MAX_TILE_BYTES, 256, 256)))

        // 2. Oversized WebP OOM-bomb dimensions (> 512px) & oversized byte payloads (> 1 MiB) rejected
        assertFalse(TileValidation.isValidTile(fakeWebpVp8(1_024, 513, 256)))
        assertFalse(TileValidation.isValidTile(fakeWebpVp8(1_024, 256, 513)))
        assertFalse(TileValidation.isValidTile(fakeWebpVp8(1_024, 0, 256)))
        assertFalse(TileValidation.isValidTile(fakeWebpVp8l(1_024, 513, 256)))
        assertFalse(TileValidation.isValidTile(fakeWebpVp8l(1_024, 256, 513)))
        assertFalse(TileValidation.isValidTile(fakeWebpVp8x(1_024, 513, 256)))
        assertFalse(TileValidation.isValidTile(fakeWebpVp8x(1_024, 16384, 16384)))
        assertFalse(TileValidation.isValidTile(fakeWebpVp8(TileValidation.MAX_TILE_BYTES + 1, 256, 256)))

        // 3. Truncated / corrupt WebP headers rejected
        assertFalse(TileValidation.isValidWebpTile(ByteArray(24)))
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8(29)))
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8x(29)))
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8(1_024).apply { this[20] = 0x01 })) // interframe
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8(1_024).apply { this[23] = 0x00 })) // bad VP8 start code
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8l(1_024).apply { this[20] = 0x00 })) // bad VP8L sig
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8l(1_024).apply { this[24] = 0x20 })) // nonzero VP8L version
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8x(1_024).apply { writeLe32(this, 16, 12) })) // bad VP8X len
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8(1_024).apply { writeLe32(this, 4, 5_000) })) // truncated RIFF
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8(1_024).apply { writeLe32(this, 16, 5_000) })) // truncated chunk
        assertFalse(TileValidation.isValidWebpTile(fakeWebpVp8(1_024).apply { this[15] = 'Z'.code.toByte() })) // bad FourCC
        assertFalse(TileValidation.isValidTile("<html>not a tile</html>".toByteArray()))

        // 4. PNG backward compatibility through unified parseValidTileDimensions
        val pngDims = TileValidation.parseValidTileDimensions(fakePngOfSize(4_096, 256, 512))
        assertEquals(256, TileValidation.unpackWidth(pngDims))
        assertEquals(512, TileValidation.unpackHeight(pngDims))
        assertFalse(TileValidation.isValidTile(fakePngOfSize(2049, 256, 256)))
        assertFalse(TileValidation.isValidTile(fakePngOfSize(4_096, 1025, 256)))
    }

    @Test
    fun radioZombieSurvivalColdBootAndRapidMutePlayRaceGuards() {
        val expectedTerminate = RadioController.buildTerminateBroadcasts()

        // (a) Normal FM -> freq echo clears pendingOemSyncTenths -> ACTION_SET_AUDIO_TO_GPS clears isPlaying
        //     -> onExternalAudioTookFocus() MUST STILL send KillAppSync + xy.fmradio.quit (once, no spam)
        var nowMs = 10_000L
        val commands = mutableListOf<RadioServiceCommand>()
        val syncBroadcasts = mutableListOf<RadioSyncBroadcast>()
        val termBroadcasts = mutableListOf<RadioTerminateBroadcast>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val controller = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { commands += it },
            onSendBroadcast = { syncBroadcasts += it },
            scheduler = { d, task -> scheduled += d to task },
            clockMs = { nowMs },
            onTerminateBroadcast = { termBroadcasts += it }
        )

        controller.setFrequencyTenths(1043)
        // GalaRadio echoes 104.3 MHz -> clears pendingOemSyncTenths to null
        controller.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "104.3 MHz")
        // Later Yandex Music requests audio focus -> GalaRadio emits ACTION_SET_AUDIO_TO_GPS BEFORE MediaSession PLAYING
        nowMs += RadioController.PLAY_GPS_GUARD_MS
        controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(controller.state.value.isPlaying)

        termBroadcasts.clear()
        controller.onExternalAudioTookFocus()
        assertEquals(
            "External audio takeover after freq echo + setaudiotogps MUST still terminate zombie RadioService",
            expectedTerminate,
            termBroadcasts
        )
        termBroadcasts.clear()
        controller.onExternalAudioTookFocus()
        assertTrue("Second focus loss after teardown must not spam", termBroadcasts.isEmpty())

        // Same race when started via togglePlayMute() (which never sets pendingOemSyncTenths)
        nowMs += RadioController.TERMINATE_SETTLE_MS
        controller.togglePlayMute()
        assertTrue(controller.state.value.isPlaying)
        nowMs += RadioController.PLAY_GPS_GUARD_MS
        controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertFalse(controller.state.value.isPlaying)
        termBroadcasts.clear()
        controller.onExternalAudioTookFocus()
        assertEquals(expectedTerminate, termBroadcasts)

        // (b) Cold-boot boot_xyapkstart=1 (pre-existing GalaRadio before launcher started):
        //     first onExternalAudioTookFocus() tears down once; second call does NOT spam;
        //     subsequent OEM FREQ_VALUE broadcast re-latches oemRadioPotentiallyAlive for teardown
        val coldTerms = mutableListOf<RadioTerminateBroadcast>()
        val coldController = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = {},
            clockMs = { nowMs },
            onTerminateBroadcast = { coldTerms += it }
        )
        coldController.onExternalAudioTookFocus()
        assertEquals("Cold-boot first external focus loss must tear down potential boot_xyapkstart RadioService", expectedTerminate, coldTerms)
        coldTerms.clear()
        coldController.onExternalAudioTookFocus()
        assertTrue("Cold-boot second focus loss must NOT spam teardown broadcasts", coldTerms.isEmpty())

        coldController.onRadioBroadcast(action = RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "105.8 MHz")
        assertFalse("FREQ_VALUE alone keeps isPlaying=false", coldController.state.value.isPlaying)
        coldController.onExternalAudioTookFocus()
        assertEquals("Incoming OEM freq broadcast must re-arm teardown once", expectedTerminate, coldTerms)
        coldTerms.clear()
        coldController.onExternalAudioTookFocus()
        assertTrue(coldTerms.isEmpty())

        // (c) Rapid Mute -> Play within 100 ms defers isplay=1 by remaining 250 ms & ignores stale setaudiotogps < 400 ms
        nowMs += RadioController.TERMINATE_SETTLE_MS
        commands.clear()
        scheduled.clear()
        termBroadcasts.clear()
        controller.togglePlayMute() // Play
        assertTrue(controller.state.value.isPlaying)
        commands.clear()

        nowMs += 500L
        controller.togglePlayMute() // Mute at t0 -> records lastTerminateUptimeMs
        assertFalse(controller.state.value.isPlaying)
        assertEquals(expectedTerminate, termBroadcasts)

        nowMs += 100L // 100 ms after Mute (< 350 ms settle window)
        controller.togglePlayMute() // Rapid Play!
        assertTrue("Optimistic UI state flips to playing immediately", controller.state.value.isPlaying)
        assertTrue("Rapid Play within 350ms of terminate must defer FGS isplay=1 dispatch", commands.isEmpty())
        assertEquals(1, scheduled.size)
        assertEquals(RadioController.TERMINATE_SETTLE_MS - 100L, scheduled[0].first)

        // Stale ACTION_SET_AUDIO_TO_GPS arriving 80 ms after explicit Play (< 400 ms) must be ignored
        nowMs += 80L
        controller.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_GPS)
        assertTrue("Stale setaudiotogps within 400ms of explicit user Play must NOT flip isPlaying=false", controller.state.value.isPlaying)

        // At 350 ms post-Mute, deferred timer fires and dispatches isplay=1 cleanly
        nowMs += 170L
        scheduled[0].second.invoke()
        assertEquals(1, commands.size)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, commands[0].action)
        assertEquals(1, commands[0].isPlay)
        assertTrue(controller.state.value.isPlaying)

        // Rapid Mute -> Play -> Preset tune supersedes deferred Play and still prepends isplay=1 before setFreq
        nowMs += 500L
        controller.togglePlayMute() // Mute
        commands.clear()
        syncBroadcasts.clear()
        scheduled.clear()
        nowMs += 100L
        controller.togglePlayMute() // Deferred Play (250 ms)
        nowMs += 50L
        controller.setFrequencyTenths(1018) // Deferred Tune (200 ms), supersedes bare Play
        assertEquals(2, scheduled.size)
        assertEquals(250L, scheduled[0].first)
        assertEquals(200L, scheduled[1].first)
        assertTrue(commands.isEmpty())
        // Superseded Play timer is a no-op
        scheduled[0].second.invoke()
        assertTrue("Superseded deferred Play must not dispatch", commands.isEmpty())
        // Active Tune timer dispatches BOTH isplay=1 and setFreq(101800) + xy.update.freq
        scheduled[1].second.invoke()
        assertEquals(2, commands.size)
        assertEquals(RadioServiceCommand.ACTION_IS_PLAY, commands[0].action)
        assertEquals(1, commands[0].isPlay)
        assertEquals(RadioServiceCommand.METHOD_SET_FREQ, commands[1].method)
        assertEquals(101800, commands[1].paramFreqKhz)
        assertEquals(1, syncBroadcasts.size)

        // Rapid Mute -> seekUp within 100 ms defers ACTION_FM_NEXT and is cancelled by focus loss before firing
        nowMs += 500L
        controller.togglePlayMute() // Mute
        commands.clear()
        scheduled.clear()
        nowMs += 100L
        controller.seekUp()
        assertTrue(commands.isEmpty())
        assertEquals(1, scheduled.size)
        assertEquals(250L, scheduled[0].first)
        controller.onExternalAudioTookFocus()
        assertFalse(controller.state.value.isPlaying)
        scheduled[0].second.invoke()
        assertTrue("Cancelled deferred seekUp must not dispatch after focus loss", commands.isEmpty())
    }
}
