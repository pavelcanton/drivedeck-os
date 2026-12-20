package tools.hulauncher.service

import android.app.Notification
import android.app.PendingIntent
import android.graphics.Bitmap
import android.media.session.PlaybackState
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.NavInstruction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class NavMediaAndAvrcpInteractionsTest {

    private class FakeTransport(
        override var isAlive: Boolean = true,
        private val succeed: Boolean = true
    ) : TransportControlsDelegate {
        val calls = mutableListOf<String>()
        override fun play(): Boolean {
            synchronized(calls) { calls += "play" }
            return succeed
        }
        override fun pause(): Boolean {
            synchronized(calls) { calls += "pause" }
            return succeed
        }
        override fun skipToNext(): Boolean {
            synchronized(calls) { calls += "next" }
            return succeed
        }
        override fun skipToPrevious(): Boolean {
            synchronized(calls) { calls += "prev" }
            return succeed
        }
    }

    private fun newStubBitmap(): Bitmap =
        Bitmap::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun newStubPendingIntent(): PendingIntent =
        PendingIntent::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun pushAvrcp(hub: NavMediaHub, title: String?, artist: String? = null) {
        val map = mutableMapOf<String, Any>()
        var count = 0
        if (title != null) {
            map["${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_$count"] = 1
            map["${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_$count"] = title
            count++
        }
        if (artist != null) {
            map["${NavMediaHub.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_$count"] = 2
            map["${NavMediaHub.EXTRA_AVRCP_PREFIX}VALUE_$count"] = artist
            count++
        }
        hub.onAvrcpElementAttributes(count, { map[it] }, { map[it] as? String })
    }

    // =========================================================================
    // Group 1: AvrcpMediaParser text & stub checks (5 tests)
    // =========================================================================

    @Test
    fun sanitizeAndFirstMeaningfulNominalPriorityCascade() {
        assertEquals("Группа крови", AvrcpMediaParser.sanitizeMediaText("  Группа крови  "))
        assertEquals("Кино", AvrcpMediaParser.sanitizeMediaText("\tКино\n"))
        assertEquals(
            "Звезда по имени Солнце",
            AvrcpMediaParser.firstMeaningfulText(
                null,
                "",
                "   ",
                "Not Provided",
                "<unknown>",
                "  Звезда по имени Солнце  ",
                "Fallback Track"
            )
        )
        assertEquals(
            "Fallback Artist",
            AvrcpMediaParser.firstMeaningfulText("NOT PROVIDED", "  <UNKNOWN> ", "Fallback Artist")
        )
    }

    @Test
    fun sanitizeMediaTextExactMaxLenBoundariesAndCustomCap() {
        val len255 = "A".repeat(255)
        val len256 = "B".repeat(256)
        val len257 = "C".repeat(257)
        assertEquals(len255, AvrcpMediaParser.sanitizeMediaText("  $len255  "))
        assertEquals(len256, AvrcpMediaParser.sanitizeMediaText("  $len256  "))
        val capped = AvrcpMediaParser.sanitizeMediaText("  $len257  ")
        assertEquals(AvrcpMediaParser.MAX_MEDIA_TEXT_LEN, capped?.length)
        assertEquals("C".repeat(256), capped)

        assertEquals("H", AvrcpMediaParser.sanitizeMediaText("  Hello  ", maxLen = 1))
        assertEquals("Hello", AvrcpMediaParser.sanitizeMediaText("  Hello World  ", maxLen = 5))
        assertNull(AvrcpMediaParser.sanitizeMediaText("Hello", maxLen = 0))
        // Truncating into an exact sentinel string must still be filtered as sentinel
        assertNull(AvrcpMediaParser.sanitizeMediaText("Not Provided Extra", maxLen = 12))
        // Non-sentinel literal titles must remain intact
        assertEquals("Unknown", AvrcpMediaParser.sanitizeMediaText("  Unknown  "))
        assertEquals("No title", AvrcpMediaParser.sanitizeMediaText("No title"))
    }

    @Test
    fun sanitizeMediaTextRejectsPlaceholdersNullBlankAndWhitespace() {
        val rejected = listOf(
            null,
            "",
            " ",
            "   \t\r\n  ",
            "Not Provided",
            "not provided",
            "NOT PROVIDED",
            "  nOt PrOvIdEd\t",
            "<unknown>",
            "<UNKNOWN>",
            "  <Unknown>  "
        )
        for (raw in rejected) {
            assertNull("Expected null for '$raw'", AvrcpMediaParser.sanitizeMediaText(raw))
        }
        assertNull(AvrcpMediaParser.firstMeaningfulText())
        assertNull(AvrcpMediaParser.firstMeaningfulText(null, "", "   ", "Not Provided", "<unknown>"))
    }

    @Test
    fun isEmptyAospBtStubExhaustiveTruthTableAndCaseInsensitivity() {
        val packages = listOf(
            AvrcpMediaParser.AOSP_BT_PACKAGE,
            "COM.ANDROID.BLUETOOTH",
            "Com.Android.Bluetooth",
            AvrcpMediaParser.BT_PACKAGE,
            "ru.yandex.music",
            "",
            null
        )
        for (pkg in packages) {
            for (title in listOf(null, "Song")) {
                for (artist in listOf(null, "Artist")) {
                    for (playing in listOf(false, true)) {
                        val expected = pkg.equals("com.android.bluetooth", ignoreCase = true) &&
                            title == null && artist == null && !playing
                        assertEquals(
                            "Mismatch for ($pkg, $title, $artist, $playing)",
                            expected,
                            AvrcpMediaParser.isEmptyAospBtStub(pkg, title, artist, playing)
                        )
                    }
                }
            }
        }
    }

    @Test
    fun sanitizeMediaTextIdempotencyAcrossRepeatedPasses() {
        val samples = listOf(
            null,
            "",
            "   ",
            "Not Provided",
            "<unknown>",
            "  Кино — Кукушка  ",
            "X".repeat(400),
            "Track 🎵 123"
        )
        for (sample in samples) {
            val once = AvrcpMediaParser.sanitizeMediaText(sample)
            val twice = AvrcpMediaParser.sanitizeMediaText(once)
            assertEquals("Idempotency failed for '$sample'", once, twice)
        }
        val first = AvrcpMediaParser.firstMeaningfulText("Not Provided", "  Valid  ", "Second", maxLen = 5)
        val second = AvrcpMediaParser.firstMeaningfulText("Not Provided", "  Valid  ", "Second", maxLen = 5)
        assertEquals("Valid", first)
        assertEquals(first, second)
    }

    // =========================================================================
    // Group 2: AvrcpMediaParser protocol parsers (5 tests)
    // =========================================================================

    @Test
    fun parseAvrcpAndLegacyBroadcastsNominalPayloads() {
        val attrs = mapOf<String, Any>(
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_0" to "  Nightcall  ",
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_1" to 2,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_1" to "  Kavinsky  "
        )
        val avrcp = AvrcpMediaParser.parseAvrcpElementAttributes(2, { attrs[it] }, { attrs[it] as? String })
        assertEquals(
            LegacyMediaUpdate(title = "Nightcall", artist = "Kavinsky", sourcePackage = AvrcpMediaParser.BT_PACKAGE, isPlaying = null),
            avrcp
        )

        val btPlay = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_BT_PLAY_STATUS,
            playStatusAny = 3.toByte(),
            track = "Resonance",
            artist = "HOME"
        )
        assertEquals(
            LegacyMediaUpdate(title = "Resonance", artist = "HOME", sourcePackage = AvrcpMediaParser.BT_PACKAGE, isPlaying = true),
            btPlay
        )

        val avrcpStatus = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS,
            playStatusAny = 2
        )
        assertEquals(
            LegacyMediaUpdate(title = null, artist = null, sourcePackage = AvrcpMediaParser.BT_PACKAGE, isPlaying = false),
            avrcpStatus
        )

        val aosp = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_AOSP_METACHANGED,
            playingAny = true,
            track = "Спокойная ночь",
            artist = "Кино"
        )
        assertEquals(
            LegacyMediaUpdate(title = "Спокойная ночь", artist = "Кино", sourcePackage = null, isPlaying = true),
            aosp
        )
    }

    @Test
    fun parseAvrcpMaxAttrCountBoundaryHexIndicesAndNumericEdges() {
        val queried = mutableListOf<String>()
        val attrs = mapOf<String, Any>(
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_f" to 1,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_f" to "IndexFifteenTitle",
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_a" to 2,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_a" to "IndexTenArtist",
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_10" to 1,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_10" to "MustNeverBeRead"
        )
        val parsed = AvrcpMediaParser.parseAvrcpElementAttributes(
            countRaw = 17,
            attrIdProvider = { k -> queried += k; attrs[k] },
            valueProvider = { k -> attrs[k] as? String }
        )
        assertEquals("IndexFifteenTitle", parsed?.title)
        assertEquals("IndexTenArtist", parsed?.artist)
        assertFalse(queried.any { it.endsWith("_10") })

        // BT_PLAY_STATUS bit-0 parity edges including negative signed bytes/ints
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = 0)?.isPlaying)
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = 1)?.isPlaying)
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = -2)?.isPlaying)
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = -1)?.isPlaying)

        // Exact string length boundary (32 accepted vs 33 rejected)
        val okStr32 = " ".repeat(31) + "1"
        val badStr33 = " ".repeat(32) + "1"
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = okStr32)?.isPlaying)
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = badStr33))

        // AVRCP_PLAYER_STATUS strict {0, 1, 2} boundary
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 0)?.isPlaying)
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1)?.isPlaying)
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 2)?.isPlaying)
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = -1))
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 3))
    }

    @Test
    fun parseProtocolRejectsHostileNonFiniteOversizedAndUnknownInputs() {
        val nonFiniteNums = listOf<Any>(
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            Float.NaN,
            Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY
        )
        for (bad in nonFiniteNums) {
            assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(bad, { 1 }, { "Song" }))
            assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = bad))
            assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = bad))
            assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_METACHANGED, playingAny = bad))
            assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED, playingAny = bad))
        }

        // Unknown action, invalid countRaw, album-only or placeholder-only attributes
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast("com.unknown.action", playStatusAny = 1, playingAny = true, track = "T"))
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(0, { 1 }, { "Song" }))
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(-5, { 1 }, { "Song" }))
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(false, { 1 }, { "Song" }))
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(Any(), { 1 }, { "Song" }))

        val albumOnly = mapOf<String, Any>(
            "ATTRIBUTE_ID_0" to 3,
            "VALUE_0" to "Album Name",
            "ATTRIBUTE_ID_1" to 1,
            "VALUE_1" to "Not Provided",
            "ATTRIBUTE_ID_2" to 2,
            "VALUE_2" to "<unknown>"
        )
        assertNull(AvrcpMediaParser.parseAvrcpElementAttributes(3, { albumOnly[it] }, { albumOnly[it] as? String }))
    }

    @Test
    fun parseProtocolPartialUpdatesAndCanonicalVsShortKeyPrecedence() {
        val mixed = mapOf<String, Any>(
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}ATTRIBUTE_ID_0" to 1,
            "${AvrcpMediaParser.EXTRA_AVRCP_PREFIX}VALUE_0" to "Canonical Title",
            "ATTRIBUTE_ID_0" to 1,
            "VALUE_0" to "Short Shadowed",
            "ATTRIBUTE_ID_1" to 2,
            "VALUE_1" to "Short Artist"
        )
        val parsed = AvrcpMediaParser.parseAvrcpElementAttributes(2, { mixed[it] }, { mixed[it] as? String })
        assertEquals("Canonical Title", parsed?.title)
        assertEquals("Short Artist", parsed?.artist)

        // AOSP partial track-only, artist-only, and playstate-only broadcasts
        val trackOnly = AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_METACHANGED, track = "Solo Track")
        assertEquals(LegacyMediaUpdate(title = "Solo Track", artist = null, sourcePackage = null, isPlaying = null), trackOnly)

        val artistOnly = AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_METACHANGED, artist = "Solo Artist")
        assertEquals(LegacyMediaUpdate(title = null, artist = "Solo Artist", sourcePackage = null, isPlaying = null), artistOnly)

        val playOnly = AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED, playingAny = 1)
        assertEquals(LegacyMediaUpdate(title = null, artist = null, sourcePackage = null, isPlaying = true), playOnly)

        // BT status with placeholder track keeps playstate while stripping sentinel title
        val btClean = AvrcpMediaParser.parseLegacyMediaBroadcast(
            action = AvrcpMediaParser.ACTION_BT_PLAY_STATUS,
            playStatusAny = 1,
            track = "Not Provided",
            artist = "<unknown>"
        )
        assertEquals(LegacyMediaUpdate(title = null, artist = null, sourcePackage = AvrcpMediaParser.BT_PACKAGE, isPlaying = true), btClean)
    }

    @Test
    fun parseProtocolDeterminismAndNumericTypeEquivalence() {
        val btVariants = listOf<Any>(1.toByte(), 1.toShort(), 1, 1L, 1.0f, 1.0, true, "1", " 1 ")
        val baseline = AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1)
        assertNotNull(baseline)
        for (variant in btVariants) {
            assertEquals(
                "Numeric variant $variant (${variant.javaClass.simpleName}) diverged",
                baseline,
                AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = variant)
            )
        }
    }

    // =========================================================================
    // Group 3: MediaNotificationListener companion gates (5 tests)
    // =========================================================================

    @Test
    fun isFallbackMediaNotificationExhaustiveTruthTable() {
        for (ongoing in listOf(false, true)) {
            for (isTransport in listOf(false, true)) {
                for (hasSession in listOf(false, true)) {
                    val cat = if (isTransport) Notification.CATEGORY_TRANSPORT else Notification.CATEGORY_PROMO
                    val expected = ongoing || isTransport || hasSession
                    assertEquals(
                        "isFallbackMediaNotification($ongoing, $cat, $hasSession)",
                        expected,
                        MediaNotificationListener.isFallbackMediaNotification(ongoing, cat, hasSession)
                    )
                }
            }
        }
        assertFalse(MediaNotificationListener.isFallbackMediaNotification(false, null, false))
        assertFalse(MediaNotificationListener.isFallbackMediaNotification(false, "", false))
        assertFalse(MediaNotificationListener.isFallbackMediaNotification(false, Notification.CATEGORY_RECOMMENDATION, false))
        assertFalse(MediaNotificationListener.isFallbackMediaNotification(false, "TRANSPORT", false))
    }

    @Test
    fun shouldClearFallbackNotificationExactMatchAndNullGuards() {
        assertTrue(MediaNotificationListener.shouldClearFallbackNotification("0|ru.yandex.music|1|null|100", "0|ru.yandex.music|1|null|100"))
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification("0|ru.yandex.music|1|null|100", "0|ru.yandex.music|2|null|100"))
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification(null, "0|ru.yandex.music|1|null|100"))
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification("0|ru.yandex.music|1|null|100", null))
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification(null, null))
        assertTrue(MediaNotificationListener.shouldClearFallbackNotification("", ""))
    }

    @Test
    fun isViableControllerAospBtVsThirdPartyStateMatrix() {
        val allStates = listOf(
            null,
            PlaybackState.STATE_NONE,
            PlaybackState.STATE_STOPPED,
            PlaybackState.STATE_PAUSED,
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_ERROR,
            PlaybackState.STATE_CONNECTING
        )
        for (hasMeta in listOf(false, true)) {
            for (st in allStates) {
                val expectedBt = hasMeta || st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
                assertEquals(
                    "AOSP BT ($hasMeta, $st)",
                    expectedBt,
                    MediaNotificationListener.isViableController(AvrcpMediaParser.AOSP_BT_PACKAGE, hasMeta, st)
                )

                val expectedThirdParty = hasMeta || (
                    st != null &&
                        st != PlaybackState.STATE_NONE &&
                        st != PlaybackState.STATE_STOPPED &&
                        st != PlaybackState.STATE_ERROR
                    )
                assertEquals(
                    "Yandex ($hasMeta, $st)",
                    expectedThirdParty,
                    MediaNotificationListener.isViableController("ru.yandex.music", hasMeta, st)
                )
                assertEquals(
                    "Null pkg ($hasMeta, $st)",
                    expectedThirdParty,
                    MediaNotificationListener.isViableController(null, hasMeta, st)
                )
            }
        }
    }

    @Test
    fun fallbackNotificationAndControllerGateLifecycleSequence() {
        // 1. Promo notification rejected
        assertFalse(
            MediaNotificationListener.isFallbackMediaNotification(
                isOngoing = false,
                category = Notification.CATEGORY_PROMO,
                hasMediaSessionExtra = false
            )
        )
        // 2. Ongoing playback notification accepted -> tracked key set
        assertTrue(
            MediaNotificationListener.isFallbackMediaNotification(
                isOngoing = true,
                category = null,
                hasMediaSessionExtra = false
            )
        )
        val trackedKey = "0|ru.yandex.music|42|null|1001"
        // 3. Unrelated notification removed does NOT clear active fallback key
        assertFalse(MediaNotificationListener.shouldClearFallbackNotification(trackedKey, "0|ru.yandex.music|99|null|1001"))
        // 4. Exact tracked key removed DOES clear
        assertTrue(MediaNotificationListener.shouldClearFallbackNotification(trackedKey, trackedKey))
        // 5. AOSP BT controller wakes from idle stub -> buffering -> playing -> paused with metadata
        assertFalse(MediaNotificationListener.isViableController(AvrcpMediaParser.AOSP_BT_PACKAGE, false, PlaybackState.STATE_PAUSED))
        assertTrue(MediaNotificationListener.isViableController(AvrcpMediaParser.AOSP_BT_PACKAGE, false, PlaybackState.STATE_BUFFERING))
        assertTrue(MediaNotificationListener.isViableController(AvrcpMediaParser.AOSP_BT_PACKAGE, false, PlaybackState.STATE_PLAYING))
        assertTrue(MediaNotificationListener.isViableController(AvrcpMediaParser.AOSP_BT_PACKAGE, true, PlaybackState.STATE_PAUSED))
    }

    @Test
    fun companionGatesIdempotencyAndZeroSideEffects() {
        repeat(5) {
            assertTrue(MediaNotificationListener.isFallbackMediaNotification(false, Notification.CATEGORY_TRANSPORT, false))
            assertFalse(MediaNotificationListener.isFallbackMediaNotification(false, Notification.CATEGORY_PROMO, false))
            assertTrue(MediaNotificationListener.shouldClearFallbackNotification("k1", "k1"))
            assertFalse(MediaNotificationListener.shouldClearFallbackNotification("k1", "k2"))
            assertFalse(MediaNotificationListener.isViableController(AvrcpMediaParser.AOSP_BT_PACKAGE, false, PlaybackState.STATE_NONE))
            assertTrue(MediaNotificationListener.isViableController("com.spotify.music", true, null))
        }
    }

    // =========================================================================
    // Group 4: NavMediaHub arbitration/sessions + NEW nav extras auto-clear (5 tests)
    // =========================================================================

    @Test
    fun navMediaHubActiveSessionSupersedesFallbackAndUpdatesArtworkLifecycle() {
        var started = 0
        val hub = NavMediaHub(onBtStartedPlaying = { started++ })
        val transport = FakeTransport()
        val art1 = newStubBitmap()

        hub.updateMediaSessionInternal(transport, true, "Звезда", "Кино", "ru.yandex.music", isPlaying = true, artwork = art1)
        assertEquals("Звезда", hub.media.value.title)
        assertEquals("Кино", hub.media.value.artist)
        assertEquals("Яндекс Музыка", hub.media.value.sourceLabel)
        assertTrue(hub.media.value.isPlaying)
        assertTrue(hub.media.value.hasActiveSession)
        assertSame(art1, hub.media.value.artwork)
        assertEquals(1, started)

        // Same-track refresh with null artwork preserves existing artwork and does not re-fire rising edge
        hub.updateMediaSessionInternal(transport, true, "Звезда", "Кино", "ru.yandex.music", isPlaying = true, artwork = null)
        assertSame(art1, hub.media.value.artwork)
        assertEquals(1, started)

        // Fallback notification cannot overwrite live active MediaSession
        hub.onFallbackNotificationPosted("ru.yandex.music", "Fallback Override", "Other", hasViableController = false)
        assertEquals("Звезда", hub.media.value.title)

        // Track change with null artwork clears stale artwork from previous track
        hub.updateMediaSessionInternal(transport, true, "Пачка сигарет", "Кино", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals("Пачка сигарет", hub.media.value.title)
        assertNull(hub.media.value.artwork)
    }

    @Test
    fun navMediaHubPendingAvrcpTtlExactBoundaryAndProtectedRomBt() {
        var nowMs = 5_000L
        val hub = NavMediaHub(clockMs = { nowMs })
        val ymTransport = FakeTransport()

        // Active Yandex Music -> paused -> AVRCP caches metadata -> applied at exact 60,000ms boundary
        hub.updateMediaSessionInternal(ymTransport, true, "YM Track", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.updateMediaSessionInternal(ymTransport, true, "YM Track", "Artist", "ru.yandex.music", isPlaying = false, artwork = null)
        pushAvrcp(hub, "Exact Boundary Song", "Daft Punk")
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)

        nowMs += NavMediaHub.PENDING_AVRCP_TTL_MS
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = 1.toByte())
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Exact Boundary Song", hub.media.value.title)
        assertEquals("Daft Punk", hub.media.value.artist)
        assertTrue(hub.media.value.isPlaying)

        // Expired at 60,001ms falls back to BT default title/artist
        hub.updateMediaSessionInternal(ymTransport, true, "YM Track", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.updateMediaSessionInternal(ymTransport, true, "YM Track", "Artist", "ru.yandex.music", isPlaying = false, artwork = null)
        pushAvrcp(hub, "Stale Song", "Old Band")
        nowMs += NavMediaHub.PENDING_AVRCP_TTL_MS + 1L
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte())
        assertEquals(NavMediaHub.BT_DEFAULT_TITLE, hub.media.value.title)
        assertEquals(NavMediaHub.BT_DEFAULT_ARTIST, hub.media.value.artist)

        // Paused ROM BT survives paused non-BT MediaSession and playstate-only AOSP, but playing AOSP with track takes over
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte(), track = "Nightcall", artist = "Kavinsky")
        assertFalse(hub.media.value.isPlaying)
        hub.updateMediaSessionInternal(ymTransport, true, "Paused YM", "Band", "ru.yandex.music", isPlaying = false, artwork = null)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED, playingAny = true)
        assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
        assertEquals("Nightcall", hub.media.value.title)

        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_METACHANGED, playingAny = true, track = "USB MP3", artist = "Local")
        assertEquals("", hub.media.value.sourcePackage)
        assertEquals("МЕДИА", hub.media.value.sourceLabel)
        assertEquals("USB MP3", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)
    }

    @Test
    fun navMediaHubIgnoresEmptyAospBtStubAndInvalidFallbackInputs() {
        val hub = NavMediaHub()
        val ymTransport = FakeTransport()
        hub.updateMediaSessionInternal(ymTransport, true, "Активный трек", "Группа", "ru.yandex.music", isPlaying = true, artwork = null)

        // Empty AOSP BT stub must not hijack active Yandex Music
        hub.updateMediaSessionInternal(FakeTransport(), true, "Not Provided", "<unknown>", NavMediaHub.AOSP_BT_PACKAGE, isPlaying = false, artwork = null)
        assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
        assertEquals("Активный трек", hub.media.value.title)

        // Invalid fallback notifications (viable controller or placeholder/blank title) are ignored
        hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
        hub.onFallbackNotificationPosted("ru.yandex.music", "Song", "Artist", hasViableController = true)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        hub.onFallbackNotificationPosted("ru.yandex.music", "Not Provided", "Artist", hasViableController = false)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        hub.onFallbackNotificationPosted("ru.yandex.music", "   ", "Artist", hasViableController = false)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)

        // Valid fallback posted then mismatched package removal ignored, matching removal clears cleanly
        hub.onFallbackNotificationPosted("ru.yandex.music", "Fallback Song", "Artist", hasViableController = false)
        assertEquals("Fallback Song", hub.media.value.title)
        hub.onFallbackNotificationRemoved("com.other.player")
        assertEquals("Fallback Song", hub.media.value.title)
        hub.onFallbackNotificationRemoved("ru.yandex.music")
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
    }

    @Test
    fun navMediaHubNavInstructionAndNavExtrasAutoClearOnNullInstruction() {
        val hub = NavMediaHub()
        assertNull(hub.nav.value)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.navContentIntent)
        assertNull(hub.currentNavContentIntent())

        val bmp1 = newStubBitmap()
        val pi1 = newStubPendingIntent()
        val nav1 = NavInstruction(
            icon = "↱",
            distance = "350 м",
            streetOrAction = "пр. Ленина",
            eta = "12 мин",
            sourcePackage = "ru.yandex.yandexmaps",
            remainingDistance = "8.4 км",
            remainingTime = "12 мин",
            arrivalTime = "18:45"
        )
        hub.updateNavInstruction(nav1)
        hub.updateNavExtras(bmp1, pi1)

        assertEquals(nav1, hub.nav.value)
        assertSame(bmp1, hub.navManeuverBitmap.value)
        assertSame(pi1, hub.navContentIntent)
        assertSame(pi1, hub.currentNavContentIntent())

        // Updating to a second non-null instruction preserves existing extras until explicitly updated
        val nav2 = nav1.copy(icon = "↰", distance = "120 м", streetOrAction = "ул. Кирова")
        hub.updateNavInstruction(nav2)
        assertEquals(nav2, hub.nav.value)
        assertSame(bmp1, hub.navManeuverBitmap.value)
        assertSame(pi1, hub.currentNavContentIntent())

        // Replacing extras updates both bitmap and contentIntent cleanly
        val bmp2 = newStubBitmap()
        val pi2 = newStubPendingIntent()
        hub.updateNavExtras(bmp2, pi2)
        assertSame(bmp2, hub.navManeuverBitmap.value)
        assertSame(pi2, hub.navContentIntent)
        assertSame(pi2, hub.currentNavContentIntent())

        // Clearing extras directly leaves active nav instruction intact
        hub.updateNavExtras(null, null)
        assertEquals(nav2, hub.nav.value)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.currentNavContentIntent())

        // Re-populate extras and prove updateNavInstruction(null) auto-clears nav, bitmap, and contentIntent atomically
        hub.updateNavExtras(bmp2, pi2)
        assertSame(bmp2, hub.navManeuverBitmap.value)
        assertSame(pi2, hub.currentNavContentIntent())

        hub.updateNavInstruction(null)
        assertNull(hub.nav.value)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.navContentIntent)
        assertNull(hub.currentNavContentIntent())

        // Repeated updateNavInstruction(null) is idempotent
        hub.updateNavInstruction(null)
        assertNull(hub.nav.value)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.currentNavContentIntent())
    }

    @Test
    fun navMediaHubExternalAudioFocusAndListenerDisconnectRecovery() {
        val hub = NavMediaHub()
        val ymTransport = FakeTransport()

        // Active MediaSession is NOT mutated by onExternalAudioTookFocus; ROM BT IS paused
        hub.setListenerConnected(true)
        hub.updateMediaSessionInternal(ymTransport, true, "YM Song", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.onExternalAudioTookFocus()
        assertTrue(hub.media.value.isPlaying)
        assertTrue(hub.media.value.hasActiveSession)

        // Listener disconnect tears down active session & transport cleanly
        hub.setListenerConnected(false)
        assertFalse(hub.media.value.listenerConnected)
        assertFalse(hub.media.value.hasActiveSession)
        assertFalse(hub.hasActiveTransport())
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)

        // ROM BT playing -> onExternalAudioTookFocus pauses it, while preserving track info
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "BT Song", artist = "Phone")
        assertTrue(hub.media.value.isPlaying)
        hub.onExternalAudioTookFocus()
        assertFalse(hub.media.value.isPlaying)
        assertEquals("BT Song", hub.media.value.title)
        // Idempotent when already paused
        hub.onExternalAudioTookFocus()
        assertFalse(hub.media.value.isPlaying)

        // Listener reconnect preserves ROM BT card cleanly
        hub.setListenerConnected(true)
        assertTrue(hub.media.value.listenerConnected)
        assertEquals("BT Song", hub.media.value.title)
    }

    // =========================================================================
    // Group 5: NavMediaHub transport + deadlock-free callbacks + concurrency (5 tests)
    // =========================================================================

    @Test
    fun navMediaHubTransportControlsDispatchLiveSessionAndIdleLaunch() {
        val broadcasts = mutableListOf<String>()
        val mediaKeys = mutableListOf<Int>()
        var launched = 0
        val hub = NavMediaHub(
            onSendBroadcast = { broadcasts += it },
            onDispatchMediaKey = { code -> mediaKeys += code; true },
            onLaunchPreferredMusic = { launched++ }
        )

        // Cold idle launches preferred music without stray broadcasts or keys
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(3, launched)
        assertTrue(broadcasts.isEmpty() && mediaKeys.isEmpty())

        // Live transport routes directly to play/pause/next/prev
        val transport = FakeTransport()
        hub.updateMediaSessionInternal(transport, true, "Track", "Artist", "ru.yandex.music", isPlaying = false, artwork = null)
        assertTrue(hub.hasActiveTransport())
        hub.playPause()
        hub.updateMediaSessionInternal(transport, true, "Track", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.playPause()
        hub.nextTrack()
        hub.previousTrack()
        assertEquals(listOf("play", "pause", "next", "prev"), transport.calls)
        assertTrue(broadcasts.isEmpty() && mediaKeys.isEmpty())
    }

    @Test
    fun navMediaHubFailingOrDeadTransportFallsBackBySourceMode() {
        // 1. Failing non-BT transport -> MEDIA_KEY when media key succeeds
        val keysOk = mutableListOf<Int>()
        val bcastsOk = mutableListOf<String>()
        val hubKeyOk = NavMediaHub(onSendBroadcast = { bcastsOk += it }, onDispatchMediaKey = { code -> keysOk += code; true })
        val failingTransport = FakeTransport(isAlive = true, succeed = false)
        hubKeyOk.updateMediaSessionInternal(failingTransport, true, "YM", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        hubKeyOk.playPause()
        hubKeyOk.nextTrack()
        hubKeyOk.previousTrack()
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS), keysOk)
        assertTrue(bcastsOk.isEmpty())

        // 2. Dead non-BT transport + failing MEDIA_KEY degrades to XY broadcast
        val bcastsDegraded = mutableListOf<String>()
        val hubDegraded = NavMediaHub(onSendBroadcast = { bcastsDegraded += it }, onDispatchMediaKey = { false })
        val deadTransport = FakeTransport(isAlive = false, succeed = true)
        hubDegraded.updateMediaSessionInternal(deadTransport, true, "YM", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        assertFalse(hubDegraded.hasActiveTransport())
        hubDegraded.playPause()
        hubDegraded.nextTrack()
        hubDegraded.previousTrack()
        assertTrue(deadTransport.calls.isEmpty())
        assertEquals(listOf(NavMediaHub.ACTION_XY_PLAY_PAUSE, NavMediaHub.ACTION_XY_NEXT_MEDIA, NavMediaHub.ACTION_XY_PREV_MEDIA), bcastsDegraded)

        // 3. BT source routes directly to XY broadcast with ZERO media key dispatch
        val btKeys = mutableListOf<Int>()
        val btBroadcasts = mutableListOf<String>()
        val hubBt = NavMediaHub(onSendBroadcast = { btBroadcasts += it }, onDispatchMediaKey = { code -> btKeys += code; true })
        hubBt.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "Song", artist = "Phone")
        hubBt.nextTrack()
        hubBt.previousTrack()
        hubBt.playPause()
        assertTrue(btKeys.isEmpty())
        assertEquals(listOf(NavMediaHub.ACTION_XY_NEXT_MEDIA, NavMediaHub.ACTION_XY_PREV_MEDIA, NavMediaHub.ACTION_XY_PLAY_PAUSE), btBroadcasts)
    }

    @Test
    fun navMediaHubStaticHelpersSourceLabelsAndBluetoothDetection() {
        assertTrue(NavMediaHub.isBluetoothPackage("com.autochips.bluetooth"))
        assertTrue(NavMediaHub.isBluetoothPackage("COM.ANDROID.BLUETOOTH"))
        assertTrue(NavMediaHub.isBluetoothPackage("com.xyauto.btmusic"))
        assertTrue(NavMediaHub.isBluetoothPackage("com.xyauto.bt"))
        assertFalse(NavMediaHub.isBluetoothPackage(""))
        assertFalse(NavMediaHub.isBluetoothPackage("   "))
        assertFalse(NavMediaHub.isBluetoothPackage("com.subtle.player"))

        assertEquals("Яндекс Музыка", NavMediaHub.resolveSourceLabel("ru.yandex.music"))
        assertEquals("Bluetooth Audio", NavMediaHub.resolveSourceLabel("com.autochips.bluetooth"))
        assertEquals("Spotify", NavMediaHub.resolveSourceLabel("com.spotify.music"))
        assertEquals("VK Музыка", NavMediaHub.resolveSourceLabel("com.vkontakte.android"))
        assertEquals("YouTube Music", NavMediaHub.resolveSourceLabel("com.google.android.apps.youtube.music"))
        assertEquals("Poweramp", NavMediaHub.resolveSourceLabel("com.maxmpz.poweramp"))
        assertEquals("МЕДИА", NavMediaHub.resolveSourceLabel(""))

        assertEquals(FallbackTransportMode.XY_BT_BROADCAST, NavMediaHub.resolveFallbackTransport("com.xyauto.bt", "МЕДИА"))
        assertEquals(FallbackTransportMode.XY_BT_BROADCAST, NavMediaHub.resolveFallbackTransport("", "Bluetooth Audio"))
        assertEquals(FallbackTransportMode.MEDIA_KEY, NavMediaHub.resolveFallbackTransport("ru.yandex.music", "Яндекс Музыка"))
        assertEquals(FallbackTransportMode.MEDIA_KEY, NavMediaHub.resolveFallbackTransport("", "МЕДИА"))
    }

    @Test
    fun navMediaHubCallbacksRunStrictlyOutsideStateLockZeroDeadlock() {
        val deadlocked = AtomicBoolean(false)
        val reentries = AtomicInteger(0)
        lateinit var hub: NavMediaHub

        fun reenterFromOtherThread() {
            val worker = Thread {
                hub.onExternalAudioTookFocus()
                hub.updateNavInstruction(NavInstruction("↑", "200 м", "пр. Советский"))
                hub.updateNavExtras(null, null)
                reentries.incrementAndGet()
            }
            worker.start()
            worker.join(3_000)
            if (worker.isAlive) {
                deadlocked.set(true)
                worker.interrupt()
            }
        }

        hub = NavMediaHub(
            onSendBroadcast = { reenterFromOtherThread() },
            onDispatchMediaKey = { reenterFromOtherThread(); true },
            onLaunchPreferredMusic = { reenterFromOtherThread() },
            onBtStartedPlaying = { reenterFromOtherThread() }
        )

        // Idle -> onLaunchPreferredMusic
        hub.playPause()
        assertFalse(deadlocked.get())
        // Session rising edge -> onBtStartedPlaying
        hub.updateMediaSessionInternal(FakeTransport(succeed = false), true, "YM", "Band", "ru.yandex.music", isPlaying = true, artwork = null)
        assertFalse(deadlocked.get())
        // Failing non-BT transport -> onDispatchMediaKey
        hub.nextTrack()
        assertFalse(deadlocked.get())
        // BT rising edge -> onBtStartedPlaying, then paused by reenter -> playPause -> onSendBroadcast + onBtStartedPlaying
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "BT", artist = "Phone")
        hub.playPause()
        assertFalse(deadlocked.get())
        assertTrue("Expected >= 5 deadlock-free cross-thread reentries, got ${reentries.get()}", reentries.get() >= 5)
    }

    @Test
    fun navMediaHubConcurrentSessionBroadcastNavAndTransportStress() {
        val hub = NavMediaHub(
            onSendBroadcast = {},
            onDispatchMediaKey = { true },
            onLaunchPreferredMusic = {},
            onBtStartedPlaying = {}
        )
        val threads = 4
        val ops = 200
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)
        val stubBmp = newStubBitmap()
        val stubPi = newStubPendingIntent()

        try {
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    val transport = FakeTransport()
                    repeat(ops) { i ->
                        if (i % 3 == 0) {
                            hub.updateMediaSessionInternal(transport, true, "Track $i", "Artist $i", "ru.yandex.music", isPlaying = i % 2 == 0, artwork = null)
                        } else {
                            hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = (i % 4).toByte(), track = "BT $i")
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(ops) { i ->
                        when (i % 3) {
                            0 -> hub.playPause()
                            1 -> hub.nextTrack()
                            else -> hub.previousTrack()
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(ops) { i ->
                        if (i % 2 == 0) {
                            hub.updateNavInstruction(NavInstruction("↱", "${i * 10} м", "ул. Тест"))
                            hub.updateNavExtras(stubBmp, stubPi)
                        } else {
                            hub.updateNavInstruction(null)
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(ops) {
                        val st = hub.media.value
                        assertTrue(st.title.isNotEmpty() && st.title.length <= NavMediaHub.MAX_MEDIA_TEXT_LEN)
                        assertTrue(st.artist.length <= NavMediaHub.MAX_MEDIA_TEXT_LEN)
                        hub.onExternalAudioTookFocus()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }

            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertNull("Unexpected concurrent failure: ${failure.get()}", failure.get())
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // Group 6: Stage 2 Atomicity, Fallback & Protocol Hardening (P1-6, P1-8, P2-4)
    // =========================================================================

    @Test
    fun navMediaHubNavClearVsUpdateNavExtrasAtomicityUnderConcurrentStress() {
        val hub = NavMediaHub()
        val stubBmp = newStubBitmap()
        val stubPi = newStubPendingIntent()
        val sampleNav = NavInstruction("↱", "200 м", "пр. Ленина")

        // Direct invariant: updateNavExtras(bmp, pi) while nav is null MUST be ignored
        hub.updateNavInstruction(null)
        hub.updateNavExtras(stubBmp, stubPi)
        assertNull(hub.nav.value)
        assertNull(hub.navManeuverBitmap.value)
        assertNull(hub.currentNavContentIntent())

        // 300-round synchronized race: Thread A clears nav to null while Thread B writes non-null extras;
        // once both complete each round, nav == null MUST NEVER coexist with leaked bitmap or PendingIntent!
        val pool = Executors.newFixedThreadPool(2)
        val failure = AtomicReference<Throwable?>(null)
        try {
            repeat(300) { round ->
                hub.updateNavInstruction(sampleNav)
                val gate = CountDownLatch(1)
                val done = CountDownLatch(2)
                pool.execute {
                    try {
                        gate.await(5, TimeUnit.SECONDS)
                        hub.updateNavInstruction(null)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
                pool.execute {
                    try {
                        gate.await(5, TimeUnit.SECONDS)
                        hub.updateNavExtras(stubBmp, stubPi)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
                gate.countDown()
                assertTrue("Round $round timed out", done.await(5, TimeUnit.SECONDS))
                assertNull("Round $round failed: ${failure.get()}", failure.get())
                assertNull("Round $round nav must be null", hub.nav.value)
                assertNull("Round $round leaked navManeuverBitmap while nav==null", hub.navManeuverBitmap.value)
                assertNull("Round $round leaked navContentIntent while nav==null", hub.currentNavContentIntent())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun navMediaHubFallbackNotificationPostedAcceptedAndDisconnectClear() {
        val hub = NavMediaHub()
        hub.setListenerConnected(true)

        // Rejected cases return false
        assertFalse(hub.onFallbackNotificationPostedAccepted("ru.yandex.music", "Track", "Artist", hasViableController = true))
        assertFalse(hub.onFallbackNotificationPostedAccepted("ru.yandex.music", "Not Provided", "Artist", hasViableController = false))
        assertFalse(hub.onFallbackNotificationPostedAccepted("ru.yandex.music", "   ", "Artist", hasViableController = false))

        // Accepted case returns true and populates card
        assertTrue(hub.onFallbackNotificationPostedAccepted("ru.yandex.music", "Кукушка", "Кино", hasViableController = false))
        assertEquals("Кукушка", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)

        // Listener disconnect sequence: onFallbackNotificationRemoved(pkg) BEFORE setListenerConnected(false) clears card
        hub.onFallbackNotificationRemoved("ru.yandex.music")
        hub.setListenerConnected(false)
        assertEquals(MediaState.DEFAULT_TITLE, hub.media.value.title)
        assertFalse(hub.media.value.isPlaying)

        // While ROM BT owns the card, fallback is rejected (returns false) and ROM BT stays intact
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 2.toByte(), track = "BT Track", artist = "Phone")
        assertFalse(hub.onFallbackNotificationPostedAccepted("ru.yandex.music", "Hijack", "Band", hasViableController = false))
        assertEquals("BT Track", hub.media.value.title)
    }

    @Test
    fun avrcpMediaParserStrictNumericParsingBoundRawCharSequenceAndTrailingDotSourceLabel() {
        val invalidNums = listOf<Any>(
            (1L shl 32) + 1L,
            (1L shl 32),
            Long.MAX_VALUE,
            Long.MIN_VALUE,
            1e20,
            -1e20,
            1.7,
            0.5,
            1.9f,
            -0.25f
        )
        for (bad in invalidNums) {
            assertNull("BT_PLAY_STATUS must reject $bad", AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_BT_PLAY_STATUS, playStatusAny = bad))
            assertNull("AVRCP_PLAYER_STATUS must reject $bad", AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AVRCP_PLAYER_STATUS, playStatusAny = bad))
            assertNull("AOSP_METACHANGED must reject $bad", AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_METACHANGED, playingAny = bad))
            assertNull("AOSP_PLAYSTATECHANGED must reject $bad", AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED, playingAny = bad))
            assertNull("AVRCP element count must reject $bad", AvrcpMediaParser.parseAvrcpElementAttributes(bad, { 1 }, { "Song" }))
        }

        // AOSP playingAny accepts strictly {0, 1} (never coerces 2 or -1 to isPlaying=false)
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED, playingAny = 2))
        assertNull(AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED, playingAny = -1))
        assertEquals(true, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED, playingAny = 1L)?.isPlaying)
        assertEquals(false, AvrcpMediaParser.parseLegacyMediaBroadcast(AvrcpMediaParser.ACTION_AOSP_PLAYSTATECHANGED, playingAny = 0.0)?.isPlaying)

        // boundRawCharSequence skips leading whitespace so whitespace-padded sentinels still sanitize to null
        val paddedSentinel = " ".repeat(250) + "Not Provided"
        val boundedSentinel = AvrcpMediaParser.boundRawCharSequence(paddedSentinel)
        assertEquals("Not Provided", boundedSentinel)
        assertNull(AvrcpMediaParser.sanitizeMediaText(boundedSentinel))

        // Excessively whitespace-padded input beyond maxRawScan returns null cleanly
        assertNull(AvrcpMediaParser.boundRawCharSequence(" ".repeat(2_000) + "Track"))
        val boundedHuge = AvrcpMediaParser.boundRawCharSequence("   " + "X".repeat(10_000))
        assertNotNull(boundedHuge)
        assertTrue(boundedHuge!!.length <= AvrcpMediaParser.MAX_MEDIA_TEXT_LEN + 16)
        assertEquals(AvrcpMediaParser.MAX_MEDIA_TEXT_LEN, AvrcpMediaParser.sanitizeMediaText(boundedHuge)?.length)

        // Trailing-dot package names fallback cleanly to "МЕДИА"
        assertEquals("МЕДИА", NavMediaHub.resolveSourceLabel("com.foo."))
        assertEquals("МЕДИА", NavMediaHub.resolveSourceLabel("."))
    }
}
