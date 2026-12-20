package tools.hulauncher.service

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.NavInstruction
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Behavioral, protocol, concurrency, architecture, and performance TDD suite for Lane L3b (19 SPEC IDs):
 * MediaListenerSupport, MediaNotificationListener, NavMediaHub, and RadioController.
 */
class L3bMediaRadioV7Test {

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

    // =========================================================================
    // 1. MediaListenerSupport & MediaNotificationListener:
    //    BUG-047, BUG-048, CONCURRENCY-022, BUG-120, CONCURRENCY-039, PERF-017
    // =========================================================================

    @Test
    fun bug047_dedupeGateTracksSeekSpeedAndProgressAnchorUsesLastPositionUpdateTime() {
        val gate = MediaPublishDedupeGate<String>()
        val shouldSkip6 = MediaPublishDedupeGate::class.java.declaredMethods.firstOrNull {
            it.name == "shouldSkip" && !it.isSynthetic && it.parameterCount == 6
        }
        val onPublish7 = MediaPublishDedupeGate::class.java.declaredMethods.firstOrNull {
            it.name == "onPublishResult" && !it.isSynthetic && it.parameterCount == 7
        }
        assertNotNull("MediaPublishDedupeGate must include position/updateTime/speed in shouldSkip", shouldSkip6)
        assertNotNull("MediaPublishDedupeGate must record position/updateTime/speed in onPublishResult", onPublish7)

        onPublish7!!.invoke(gate, "c1", PlaybackState.STATE_PLAYING, 1, true, 10_000L, 500_000L, 1.0f)
        // Exact duplicate still dedupes
        assertTrue(shouldSkip6!!.invoke(gate, "c1", PlaybackState.STATE_PLAYING, 1, 10_000L, 500_000L, 1.0f) as Boolean)
        // Same-state seek (position changed) MUST NOT skip!
        assertFalse(
            "Same-state seek must not be dropped by MediaPublishDedupeGate",
            shouldSkip6.invoke(gate, "c1", PlaybackState.STATE_PLAYING, 1, 45_000L, 500_500L, 1.0f) as Boolean
        )
        // Same-state speed change (1.0x -> 1.5x) MUST NOT skip!
        assertFalse(
            "Same-state playbackSpeed change must not be dropped by MediaPublishDedupeGate",
            shouldSkip6.invoke(gate, "c1", PlaybackState.STATE_PLAYING, 1, 10_000L, 500_000L, 1.5f) as Boolean
        )

        // Pure anchor helper must anchor to PlaybackState.lastPositionUpdateTime and map PLAYBACK_POSITION_UNKNOWN (-1L) to 0/0
        val supportCls = Class.forName("tools.hulauncher.service.MediaListenerSupportKt")
        val resolveAnchor = supportCls.declaredMethods.firstOrNull {
            it.name.startsWith("resolvePlaybackProgressAnchor") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 4
        }
        assertNotNull("MediaListenerSupport must expose resolvePlaybackProgressAnchor helper", resolveAnchor)
        resolveAnchor!!.isAccessible = true

        // Position reported at lastUpdate=100_000 when nowMono=105_000 -> anchor MUST be 100_000 (not 105_000!)
        val anchored = resolveAnchor.invoke(null, 30_000L, 100_000L, 105_000L, 1.0f)!!
        val posGetter = anchored.javaClass.getMethod("getPositionMs")
        val monoGetter = anchored.javaClass.getMethod("getAnchorMonoMs")
        assertEquals(30_000L, posGetter.invoke(anchored))
        assertEquals("Progress anchor must use PlaybackState.lastPositionUpdateTime", 100_000L, monoGetter.invoke(anchored))

        // Future lastPositionUpdateTime clamped to nowMonoMs
        val clamped = resolveAnchor.invoke(null, 30_000L, 120_000L, 105_000L, 1.0f)!!
        assertEquals(105_000L, monoGetter.invoke(clamped))

        // PLAYBACK_POSITION_UNKNOWN (-1L) maps cleanly to 0 position & 0 anchor
        val unknown = resolveAnchor.invoke(null, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 100_000L, 105_000L, 1.0f)!!
        assertEquals(0L, posGetter.invoke(unknown))
        assertEquals(0L, monoGetter.invoke(unknown))
    }

    @Test
    fun bug048_isViableControllerRejectsEmptyDeadSessionsAndBtPausedPropagatesOverOlderPausedNonBt() {
        // Empty STATE_NONE / STATE_STOPPED / STATE_ERROR non-BT sessions MUST be rejected
        for (deadState in listOf(PlaybackState.STATE_NONE, PlaybackState.STATE_STOPPED, PlaybackState.STATE_ERROR)) {
            assertFalse(
                "Empty non-BT controller in state=$deadState must NOT be viable",
                MediaNotificationListener.isViableController("com.example.player", hasMetadata = false, playbackStateCode = deadState)
            )
        }
        // Playing or metadata-bearing non-BT session stays viable
        assertTrue(MediaNotificationListener.isViableController("ru.yandex.music", hasMetadata = false, playbackStateCode = PlaybackState.STATE_PLAYING))
        assertTrue(MediaNotificationListener.isViableController("ru.yandex.music", hasMetadata = true, playbackStateCode = PlaybackState.STATE_STOPPED))

        // When BT pauses while an older paused non-BT controller precedes it in the list, BT MUST be selected!
        val supportCls = Class.forName("tools.hulauncher.service.MediaListenerSupportKt")
        val selector = supportCls.declaredMethods.firstOrNull {
            it.name.startsWith("selectBestControllerIndex") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 3
        }
        assertNotNull("MediaListenerSupport must expose selectBestControllerIndex", selector)
        selector!!.isAccessible = true

        val candCls = Class.forName("tools.hulauncher.service.ControllerSelectionCandidate")
        val candCtor = candCls.getDeclaredConstructor(String::class.java, Integer::class.java, Boolean::class.javaPrimitiveType).apply {
            isAccessible = true
        }
        val candidates = listOf(
            candCtor.newInstance("ru.yandex.music", PlaybackState.STATE_PAUSED, true),
            candCtor.newInstance(AvrcpMediaParser.AOSP_BT_PACKAGE, PlaybackState.STATE_PAUSED, true)
        )
        val pickedIdx = selector.invoke(null, candidates, 1, true) as Int
        assertEquals(
            "Paused BT controller must be selected ahead of earlier paused non-BT controller so BT STATE_PAUSED propagates",
            1,
            pickedIdx
        )
    }

    @Test
    fun concurrency022_artworkAndRemoteViewsOffloadedOffMainThreadWithGenerationGuard() {
        // 1) MediaNotificationListener must hold dedicated off-main artworkWorker (LatestWinsSerialExecutor)
        val artWorkerField = MediaNotificationListener::class.java.declaredFields.firstOrNull { it.name == "artworkWorker" }
        assertNotNull("MediaNotificationListener must offload artwork scaling via dedicated artworkWorker", artWorkerField)

        // 2) NavMediaHub must expose generation-guarded updateMediaArtworkIfCurrent so late async bitmap never clobbers a newer track
        val hub = NavMediaHub()
        val updateArtMethod = NavMediaHub::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("updateMediaArtworkIfCurrent") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 4
        }
        assertNotNull("NavMediaHub must expose updateMediaArtworkIfCurrent(expectedGen, pkg, title, artwork)", updateArtMethod)
        updateArtMethod!!.isAccessible = true

        hub.updateMediaSessionInternal(FakeTransport(), true, "Track A", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        val genA = hub.currentTakeoverGeneration()
        // Switch to Track B -> stale Track A artwork MUST be rejected!
        hub.updateMediaSessionInternal(FakeTransport(), true, "Track B", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        val acceptedStale = updateArtMethod.invoke(hub, genA, "ru.yandex.music", "Track A", null) as Boolean
        assertFalse("Stale async artwork for superseded Track A must be rejected", acceptedStale)
        val acceptedCurrent = updateArtMethod.invoke(hub, hub.currentTakeoverGeneration(), "ru.yandex.music", "Track B", null) as Boolean
        assertTrue("Current-generation artwork update must succeed", acceptedCurrent)
    }

    @Test
    fun bug120_boundNotifCharSequencePreservesUtf16SurrogatesAndCapsActionsAndLines() {
        // Emoji U+1F3B5 ("🎵") is a surrogate pair (\uD83C\uDFB5): maxLen=3 on "ab🎵c" must NOT emit lone high surrogate \uD83C!
        val input = "ab\uD83C\uDFB5c"
        val bounded = MediaNotificationListener.boundNotifCharSequence(input, maxLen = 3)
        assertEquals("boundNotifCharSequence must back off before splitting a UTF-16 high surrogate", "ab", bounded)
        assertFalse(
            "Truncated notification text must never end with a dangling high surrogate",
            bounded != null && bounded.isNotEmpty() && Character.isHighSurrogate(bounded.last())
        )
        // Single emoji with maxLen=1 must return null rather than a broken lone high surrogate
        assertNull(MediaNotificationListener.boundNotifCharSequence("\uD83C\uDFB5", maxLen = 1))
        // Exact surrogate boundary maxLen=4 keeps the whole emoji intact
        assertEquals("ab\uD83C\uDFB5", MediaNotificationListener.boundNotifCharSequence(input, maxLen = 4))

        // Action count bound constant must exist on MediaNotificationListener
        val maxActionsField = MediaNotificationListener::class.java.declaredFields.firstOrNull { it.name == "MAX_NOTIF_ACTIONS" }
        assertNotNull("MediaNotificationListener must cap notification action iteration via MAX_NOTIF_ACTIONS", maxActionsField)
    }

    @Test
    fun concurrency039_packageContextCacheEvictPreventsInFlightFactoryFromResurrectingStaleContext() {
        val cache = PackageContextCache<String>(maxEntries = 4)
        val factoryEntered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val factoryCalls = AtomicInteger(0)

        val t = Thread {
            cache.getOrCreate("ru.yandex.yandexmaps", 100L) {
                factoryCalls.incrementAndGet()
                factoryEntered.countDown()
                allowFinish.await(3, TimeUnit.SECONDS)
                "stale_ctx_v1"
            }
        }.apply { isDaemon = true }
        t.start()
        assertTrue(factoryEntered.await(2, TimeUnit.SECONDS))

        // Concurrent evict(pkg) runs while factory is in flight!
        cache.evict("ru.yandex.yandexmaps")
        allowFinish.countDown()
        t.join(2_000L)

        // Next lookup MUST invoke factory fresh instead of receiving the evicted stale_ctx_v1!
        val fresh = cache.getOrCreate("ru.yandex.yandexmaps", 100L) {
            factoryCalls.incrementAndGet()
            "fresh_ctx_v2"
        }
        assertEquals(
            "In-flight factory from before evict(pkg) must NOT resurrect stale context into cache",
            "fresh_ctx_v2",
            fresh
        )
        assertEquals(2, factoryCalls.get())
    }

    @Test
    fun perf017_updateTimeCacheEliminatesPerTickPmIpcAndLazySelectionSkipsMetadataOnNonWinningControllers() {
        // 1) PackageUpdateTimeCache eliminates per-tick PackageManager IPC until invalidated
        val cacheCls = runCatching { Class.forName("tools.hulauncher.service.PackageUpdateTimeCache") }.getOrNull()
        assertNotNull("MediaListenerSupport must expose PackageUpdateTimeCache to cache lastUpdateTime", cacheCls)
        val ctor = cacheCls!!.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
        val cache = ctor.newInstance(8)
        val getOrLoad = cacheCls.declaredMethods.first { it.name == "getOrLoad" && !it.isSynthetic && it.parameterCount == 2 }.apply { isAccessible = true }
        val evict = cacheCls.declaredMethods.first { it.name == "evict" && !it.isSynthetic && it.parameterCount == 1 }.apply { isAccessible = true }

        val pmCalls = AtomicInteger(0)
        val t1 = getOrLoad.invoke(cache, "ru.yandex.yandexmaps", { pmCalls.incrementAndGet(); 12345L }) as Long
        val t2 = getOrLoad.invoke(cache, "ru.yandex.yandexmaps", { pmCalls.incrementAndGet(); 99999L }) as Long
        assertEquals(12345L, t1)
        assertEquals(12345L, t2)
        assertEquals("Cached nav package lastUpdateTime must incur 0 repeat PM IPCs", 1, pmCalls.get())
        evict.invoke(cache, "ru.yandex.yandexmaps")
        val t3 = getOrLoad.invoke(cache, "ru.yandex.yandexmaps", { pmCalls.incrementAndGet(); 54321L }) as Long
        assertEquals(54321L, t3)
        assertEquals(2, pmCalls.get())

        // 2) Lazy controller selector checks playbackState BEFORE unparceling metadata on non-selected paused sessions
        val supportCls = Class.forName("tools.hulauncher.service.MediaListenerSupportKt")
        val lazySelect = supportCls.declaredMethods.firstOrNull {
            it.name.startsWith("selectBestControllerLazy") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 6
        }
        assertNotNull("MediaListenerSupport must expose selectBestControllerLazy prioritizing playbackState before metadata", lazySelect)
        lazySelect!!.isAccessible = true

        val metaReads = CopyOnWriteArrayList<String>()
        val controllers = listOf("paused_a", "paused_b", "playing_c")
        val winner = lazySelect.invoke(
            null,
            controllers,
            { c: String -> if (c == "playing_c") "ru.yandex.music" else "com.other.$c" },
            { c: String -> if (c == "playing_c") PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED },
            { c: String -> metaReads.add(c); c == "playing_c" },
            null,
            false
        )
        assertEquals("playing_c", winner)
        assertEquals(
            "When a PLAYING session exists, non-selected paused controllers must incur 0 metadata IPC reads",
            listOf("playing_c"),
            metaReads
        )
    }

    // =========================================================================
    // 2. NavMediaHub: BUG-049, BUG-050, BUG-051, CONCURRENCY-023,
    //    ARCH-011, BUG-121, BUG-122, CONCURRENCY-040
    // =========================================================================

    @Test
    fun bug049_progressAndDurationResetAcrossTrackSourceBtFallbackAndLegacyTransitions() {
        val hub = NavMediaHub(clockMs = { 10_000L })
        val ym = FakeTransport()
        hub.updateMediaSessionInternal(ym, true, "Track 1", "Artist 1", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.updateMediaPlaybackProgress(positionMs = 60_000L, durationMs = 200_000L, monoMs = 10_000L, playbackSpeed = 1.5f)
        assertEquals(60_000L, hub.media.value.positionMs)
        assertEquals(200_000L, hub.media.value.durationMs)

        // 1) Track change on same package MUST reset stale progress/duration/anchor/speed
        hub.updateMediaSessionInternal(ym, true, "Track 2", "Artist 1", "ru.yandex.music", isPlaying = true, artwork = null)
        assertEquals("Track change must reset positionMs to 0", 0L, hub.media.value.positionMs)
        assertEquals("Track change must reset durationMs to 0", 0L, hub.media.value.durationMs)
        assertEquals("Track change must reset positionUpdatedAtMonoMs to 0", 0L, hub.media.value.positionUpdatedAtMonoMs)
        assertEquals("Track change must reset playbackSpeed to 1f", 1f, hub.media.value.playbackSpeed, 1e-6f)

        // 2) BT takeover MUST reset stale progress/duration
        hub.updateMediaPlaybackProgress(positionMs = 30_000L, durationMs = 120_000L, monoMs = 12_000L, playbackSpeed = 1.25f)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "BT Song", artist = "BT Artist")
        assertEquals("BT takeover must reset positionMs to 0", 0L, hub.media.value.positionMs)
        assertEquals("BT takeover must reset durationMs to 0", 0L, hub.media.value.durationMs)

        // 3) Legacy AOSP takeover MUST reset progress/duration
        hub.updateMediaSessionInternal(ym, true, "Track 3", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        hub.updateMediaPlaybackProgress(positionMs = 40_000L, durationMs = 150_000L, monoMs = 15_000L, playbackSpeed = 1f)
        hub.updateMediaSessionInternal(null, false, null, null, null, isPlaying = false, artwork = null)
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_METACHANGED, playingAny = true, track = "USB MP3", artist = "Local")
        assertEquals(0L, hub.media.value.positionMs)
        assertEquals(0L, hub.media.value.durationMs)
    }

    @Test
    fun bug050_legacyBroadcastDoesNotInheritFallbackPackageOrLockIdlePlaceholder() {
        // 1) Trackless AOSP playstate=true on idle card MUST NOT lock DEFAULT_TITLE into protected playing state
        val idleHub = NavMediaHub()
        idleHub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_PLAYSTATECHANGED, playingAny = true)
        assertFalse(
            "Trackless AOSP playstate on idle placeholder must NOT lock DEFAULT_TITLE as playing",
            idleHub.media.value.isPlaying
        )
        assertFalse("Idle placeholder must NEVER be protected legacy media", idleHub.hasActiveLegacyMedia())

        // 2) Package-less legacy broadcast after fallback notification MUST NOT inherit fallback sourcePackage
        val fbHub = NavMediaHub()
        fbHub.onFallbackNotificationPosted("ru.yandex.music", "Fallback Track", "Band", hasViableController = false)
        assertEquals("ru.yandex.music", fbHub.media.value.sourcePackage)
        fbHub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_METACHANGED, playingAny = true, track = "USB Track", artist = "USB")
        assertEquals(
            "Package-less legacy broadcast must NOT inherit unrelated fallback sourcePackage",
            "",
            fbHub.media.value.sourcePackage
        )
        // Dismissing unrelated Yandex Music fallback notification MUST NOT wipe active USB Track!
        fbHub.onFallbackNotificationRemoved("ru.yandex.music")
        assertEquals("USB Track", fbHub.media.value.title)
        assertTrue(fbHub.media.value.isPlaying)
    }

    @Test
    fun bug051_btMediaSessionWithNullOrPlaceholderTitlePreservesFreshAvrcpMetadata() {
        val clock = AtomicLong(10_000L)
        val hub = NavMediaHub(clockMs = { clock.get() })

        // 1) Fresh pending AVRCP arrives while non-BT is active, then BT MediaSession plays with placeholder "Not Provided"
        hub.updateMediaSessionInternal(FakeTransport(), true, "YM Song", "Band", "ru.yandex.music", isPlaying = false, artwork = null)
        hub.onAvrcpElementAttributes(
            countRaw = 2,
            attrIdProvider = { k -> when (k) { "ATTRIBUTE_ID_0" -> 1; "ATTRIBUTE_ID_1" -> 2; else -> null } },
            valueProvider = { k -> when (k) { "VALUE_0" -> "Midnight City"; "VALUE_1" -> "M83"; else -> null } }
        )
        clock.addAndGet(1_000L)
        hub.updateMediaSessionInternal(
            FakeTransport(), true, title = "Not Provided", artist = "<unknown>",
            sourcePackage = NavMediaHub.AOSP_BT_PACKAGE, isPlaying = true, artwork = null
        )
        assertEquals("BT MediaSession with placeholder title must preserve pending AVRCP title", "Midnight City", hub.media.value.title)
        assertEquals("BT MediaSession with placeholder artist must preserve pending AVRCP artist", "M83", hub.media.value.artist)

        // 2) Subsequent BT MediaSession tick with null title must keep active AVRCP track intact
        hub.updateMediaSessionInternal(
            FakeTransport(), true, title = null, artist = null,
            sourcePackage = NavMediaHub.AOSP_BT_PACKAGE, isPlaying = true, artwork = null
        )
        assertEquals("Active BT AVRCP title must survive null-title MediaSession update", "Midnight City", hub.media.value.title)
        assertEquals("M83", hub.media.value.artist)
    }

    @Test
    fun concurrency023_updateMediaPlaybackProgressChecksActiveSessionGenAndSourcePackage() {
        val hub = NavMediaHub(clockMs = { 5_000L })
        // 1) Idle hub (hasActiveSession == false) must reject phantom progress injection
        hub.updateMediaPlaybackProgress(positionMs = 40_000L, durationMs = 180_000L, monoMs = 5_000L, playbackSpeed = 1f)
        assertEquals("Idle hub must reject phantom playback progress", 0L, hub.media.value.positionMs)
        assertEquals("Idle hub must reject phantom playback duration", 0L, hub.media.value.durationMs)

        // 2) Active session accepts matching (gen, pkg) and discards stale gen or mismatched pkg
        val guarded = NavMediaHub::class.java.declaredMethods.firstOrNull {
            it.name == "updateMediaPlaybackProgress" && !it.isSynthetic && it.parameterCount == 6
        }
        assertNotNull("NavMediaHub must expose generation/package-guarded updateMediaPlaybackProgress", guarded)
        hub.updateMediaSessionInternal(FakeTransport(), true, "Song A", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        val genA = hub.currentTakeoverGeneration()

        val okMatch = guarded!!.invoke(hub, 25_000L, 180_000L, 5_000L, 1f, genA, "ru.yandex.music") as Boolean
        assertTrue(okMatch)
        assertEquals(25_000L, hub.media.value.positionMs)

        // Wrong sourcePackage discarded
        val wrongPkg = guarded.invoke(hub, 99_000L, 180_000L, 6_000L, 1f, genA, "com.spotify.music") as Boolean
        assertFalse("Mismatched sourcePackage progress must be discarded", wrongPkg)
        assertEquals(25_000L, hub.media.value.positionMs)

        // BT takeover bumps takeoverGen -> stale genA discarded!
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3.toByte(), track = "BT Track")
        val staleGen = guarded.invoke(hub, 88_000L, 180_000L, 7_000L, 1f, genA, "ru.yandex.music") as Boolean
        assertFalse("Stale takeoverGen progress must be discarded after BT takeover", staleGen)
        assertEquals(0L, hub.media.value.positionMs)
    }

    @Test
    fun arch011_navHudHubAndMediaSessionHubSeparatedAndDuplicateAcceptedWrapperRemoved() {
        val navHudCls = runCatching { Class.forName("tools.hulauncher.service.NavHudHub") }.getOrNull()
        assertNotNull("ARCH-011: Navigation HUD arbitration must be extracted into cohesive NavHudHub", navHudCls)
        val dupAccepted = NavMediaHub::class.java.declaredMethods.firstOrNull { it.name.startsWith("updateMediaSessionAccepted") }
        assertNull("ARCH-011: Redundant duplicate updateMediaSessionAccepted wrapper must be removed", dupAccepted)

        val navHubField = NavMediaHub::class.java.declaredFields.firstOrNull { it.type == navHudCls }
        assertNotNull("NavMediaHub must delegate navigation HUD state to NavHudHub", navHubField)
    }

    @Test
    fun bug121_controllerTransportAdapterClearsDeadWeakRefAndHubDropsZombieSession() {
        val adapterCls = Class.forName("tools.hulauncher.service.ControllerTransportAdapter")
        val deadField = adapterCls.declaredFields.firstOrNull { it.name == "dead" }
        assertNotNull("ControllerTransportAdapter must track dead Binder state explicitly", deadField)

        // When active transport transitions from alive -> dead during playPause(), hub must clear zombie hasActiveSession!
        val mediaKeys = AtomicInteger(0)
        val hub = NavMediaHub(onDispatchMediaKey = { mediaKeys.incrementAndGet(); true })
        lateinit var dyingTransport: FakeTransport
        dyingTransport = FakeTransport(isAlive = true, succeed = false, onCall = { dyingTransport.isAlive = false })
        hub.updateMediaSessionInternal(dyingTransport, true, "Track", "Artist", "ru.yandex.music", isPlaying = true, artwork = null)
        assertTrue(hub.media.value.hasActiveSession)

        hub.playPause()
        assertFalse("Dead transport after failed invoke must clear zombie hasActiveSession", hub.media.value.hasActiveSession)
        assertFalse("Dead transport must be cleared from activeTransportRef", hub.hasActiveTransport())
        assertEquals(1, mediaKeys.get())
    }

    @Test
    fun bug122_pausedFallbackNotificationNeverHijacksActiveLegacyAospMedia() {
        val hub = NavMediaHub()
        hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_AOSP_METACHANGED, playingAny = true, track = "USB MP3", artist = "Local")
        assertTrue(hub.media.value.isPlaying)
        assertEquals("USB MP3", hub.media.value.title)

        val accepted = hub.onFallbackNotificationPostedAccepted(
            sourcePackage = "ru.yandex.music", title = "Paused YM", artist = "Band",
            hasViableController = false, isPlaying = false
        )
        assertFalse("Paused fallback notification must NOT hijack actively playing legacy AOSP media", accepted)
        assertEquals("USB MP3", hub.media.value.title)
        assertTrue(hub.media.value.isPlaying)
    }

    @Test
    fun concurrency040_twoArgUpdateNavExtrasIncrementsNavEpochAndReceiverUsesLock() {
        val hub = NavMediaHub()
        val epoch1 = hub.updateNavWithEpoch(NavInstruction("↑", "300 м", "пр. Ленина"), null, null)
        // 2-arg updateNavExtras MUST increment navEpoch so a delayed async decode tagged with epoch1 is rejected!
        hub.updateNavExtras(null, null)
        assertFalse(
            "2-arg updateNavExtras must bump navEpoch so stale epoch1 async writes are rejected",
            hub.updateNavExtras(epoch1, null, null)
        )

        val lockField = NavMediaHub::class.java.declaredFields.firstOrNull { it.name == "receiverLock" }
        assertNotNull("NavMediaHub must synchronize legacy receiver registration under receiverLock (no bare CAS race)", lockField)
    }

    // =========================================================================
    // 3. RadioController: CONCURRENCY-024, CONCURRENCY-025, CONCURRENCY-026,
    //    PROTO-018, BUG-123
    // =========================================================================

    @Test
    fun proto018_terminateSettleEchoGuardSuppressesStaleIsPlayAndDeferredTunePrependsIsPlay() {
        var nowMs = 10_000L
        val commands = mutableListOf<RadioServiceCommand>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var startedCount = 0
        val radio = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { commands += it },
            onStartedPlaying = { startedCount++ },
            scheduler = { delay, block -> scheduled += delay to block },
            clockMs = { nowMs },
            onTerminateBroadcast = {}
        )
        // Start playing then mute (entering 350ms TERMINATE_SETTLE_MS window)
        radio.togglePlayMute()
        assertTrue(radio.state.value.isPlaying)
        radio.togglePlayMute()
        assertFalse(radio.state.value.isPlaying)
        startedCount = 0

        // 1) Stale ACTION_IS_PLAY(1) and ACTION_SET_AUDIO_TO_RADIO inside 350ms settle window MUST be suppressed!
        nowMs += 100L
        radio.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 1)
        assertFalse("Stale ACTION_IS_PLAY(1) inside TERMINATE_SETTLE_MS must NOT flip isPlaying=true", radio.state.value.isPlaying)
        assertEquals("Suppressed ACTION_IS_PLAY(1) must NOT fire onStartedPlaying", 0, startedCount)

        radio.onRadioBroadcast(RadioController.ACTION_SET_AUDIO_TO_RADIO)
        assertFalse("Stale ACTION_SET_AUDIO_TO_RADIO inside TERMINATE_SETTLE_MS must NOT flip isPlaying=true", radio.state.value.isPlaying)
        assertEquals("Suppressed ACTION_SET_AUDIO_TO_RADIO must NOT fire onStartedPlaying", 0, startedCount)

        // 2) Deferred tune/seek while muted inside settle window (even if an external echo/state flipped isPlaying earlier) MUST prepend isplay=1!
        commands.clear()
        scheduled.clear()
        // Advance past settle -> honor legitimate ACTION_IS_PLAY(1) once settle elapsed!
        nowMs += RadioController.TERMINATE_SETTLE_MS
        radio.onRadioBroadcast(RadioController.ACTION_IS_PLAY, isPlayRaw = 1)
        assertTrue("ACTION_IS_PLAY(1) after TERMINATE_SETTLE_MS elapsed must be honored", radio.state.value.isPlaying)
        assertEquals(1, startedCount)

        // Force scenario where delayMs > 0L AND isPlaying was flipped to true (e.g. external broadcast right before settle):
        // setFrequencyTenths MUST still prepend isplay=1 whenever delayMs > 0L!
        radio.togglePlayMute() // mute -> starts fresh settle window at nowMs
        nowMs += 50L
        val stateField = RadioController::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val stateFlow = stateField.get(radio) as kotlinx.coroutines.flow.MutableStateFlow<RadioState>
        stateFlow.value = stateFlow.value.copy(isPlaying = true)
        commands.clear()
        scheduled.clear()
        radio.setFrequencyTenths(1043)
        assertEquals(1, scheduled.size)
        nowMs += RadioController.TERMINATE_SETTLE_MS
        scheduled.removeAt(0).second.invoke()
        assertEquals(
            "Deferred post-terminate tune (delayMs > 0) MUST always prepend isplay=1 before setFreq",
            RadioServiceCommand.ACTION_IS_PLAY,
            commands.firstOrNull()?.action
        )
    }

    @Test
    fun concurrency024_staleTerminateDoesNotKillFreshRadioStart() {
        var nowMs = 10_000L
        val terminateEntered = CountDownLatch(1)
        val allowTerminate = CountDownLatch(1)
        val termCount = AtomicInteger(0)
        val dispatchCount = AtomicInteger(0)
        lateinit var radio: RadioController
        radio = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { dispatchCount.incrementAndGet() },
            scheduler = { _, _ -> },
            clockMs = { nowMs },
            onTerminateBroadcast = {
                termCount.incrementAndGet()
            }
        )
        // Verify terminateOemRadioService takes expectedGen and checks dispatchLock + syncGeneration
        val termMethod = RadioController::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("terminateOemRadioService") && !it.name.contains("lambda") && !it.isSynthetic && it.parameterCount == 1
        }
        assertNotNull("RadioController.terminateOemRadioService must require a generation token parameter", termMethod)
        termMethod!!.isAccessible = true

        // Start radio -> mute -> immediately re-start radio (advancing syncGeneration!) -> invoking stale terminate(oldGen) MUST be no-op!
        radio.togglePlayMute() // play (gen 1)
        nowMs += 500L
        radio.togglePlayMute() // mute (gen 2)
        val syncGenField = RadioController::class.java.getDeclaredField("syncGeneration").apply { isAccessible = true }
        val staleMuteGen = syncGenField.getInt(radio)
        nowMs += 500L
        radio.togglePlayMute() // fresh play (gen 3)
        assertTrue(radio.state.value.isPlaying)
        termCount.set(0)

        // Late terminate from staleMuteGen MUST NOT fire teardown broadcasts onto freshly playing radio!
        termMethod.invoke(radio, staleMuteGen)
        assertEquals("Stale-generation terminateOemRadioService must NOT fire teardown onto fresh radio start", 0, termCount.get())
        // Hold dispatchLock on another thread and confirm terminateOemRadioService blocks on dispatchLock
        val dispatchLock = RadioController::class.java.getDeclaredField("dispatchLock").apply { isAccessible = true }.get(radio)!!
        radio.togglePlayMute() // mute again
        val curMuteGen = syncGenField.getInt(radio)
        val termDone = CountDownLatch(1)
        val holder = Thread {
            synchronized(dispatchLock) {
                terminateEntered.countDown()
                allowTerminate.await(3, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        holder.start()
        assertTrue(terminateEntered.await(2, TimeUnit.SECONDS))
        val caller = Thread {
            termMethod.invoke(radio, curMuteGen)
            termDone.countDown()
        }.apply { isDaemon = true }
        caller.start()
        try {
            assertFalse("terminateOemRadioService must serialize inside dispatchLock", termDone.await(150, TimeUnit.MILLISECONDS))
        } finally {
            allowTerminate.countDown()
            holder.join(2_000L)
            caller.join(2_000L)
        }
        assertTrue(termDone.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun concurrency025_stepSavedStationMidIpcOemFrequencyCancels450msFallback() {
        var nowMs = 10_000L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val commands = mutableListOf<RadioServiceCommand>()
        lateinit var radio: RadioController
        radio = RadioController(
            initialFreqTenths = 1023,
            initialPresetsTenths = listOf(1018, 1023, 1043, 1058),
            onDispatchCommand = { cmd ->
                commands += cmd
                // GalaRadio responds with new station 105.0 MHz MID-IPC before stepSavedStation commits!
                if (cmd.action == RadioServiceCommand.ACTION_FM_NEXT) {
                    radio.onRadioBroadcast(RadioController.ACTION_FREQ_VALUE, fmOrAm = "FM1", freqStr = "105.0 MHz")
                }
            },
            scheduler = { delay, block -> scheduled += delay to block },
            clockMs = { nowMs },
            onTerminateBroadcast = {}
        )
        radio.seekUp()
        assertEquals(1050, radio.state.value.freqTenths)
        // Advance past 450ms fallback -> MUST NOT clobber 105.0 MHz with preset 104.3 MHz!
        nowMs += RadioController.SAVED_STEP_FALLBACK_MS + 10L
        scheduled.forEach { it.second.invoke() }
        assertEquals(
            "Mid-IPC OEM frequency response must suppress/cancel 450ms preset fallback",
            1050,
            radio.state.value.freqTenths
        )
    }

    @Test
    fun concurrency026_presetSaveAndReloadPresetsSerializedUnderPersistLockAndEpoch() {
        val saveEntered = CountDownLatch(1)
        val allowSave = CountDownLatch(1)
        val persistedWrites = CopyOnWriteArrayList<List<Int>>()
        val radio = RadioController(
            initialFreqTenths = 999,
            initialPresetsTenths = listOf(1018, 1023, 1043, 1058),
            onSavePresetsTenths = { list ->
                persistedWrites.add(list)
                saveEntered.countDown()
                allowSave.await(2, TimeUnit.SECONDS)
            },
            onDispatchCommand = {}
        )
        val epochField = RadioController::class.java.declaredFields.firstOrNull { it.name == "presetEpoch" }
        assertNotNull("RadioController must guard preset persistence with monotonic presetEpoch", epochField)

        val persistLock = RadioController::class.java.getDeclaredField("persistLock").apply { isAccessible = true }.get(radio)!!
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val reloadDone = CountDownLatch(1)
        val holder = Thread {
            synchronized(persistLock) {
                lockHeld.countDown()
                releaseLock.await(3, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        holder.start()
        assertTrue(lockHeld.await(2, TimeUnit.SECONDS))

        // Start a save while persistLock is held -> then run reloadPresets -> stale save MUST NOT write stale presets!
        val saver = Thread { radio.saveCurrentFreqToPreset(0) }.apply { isDaemon = true }
        saver.start()
        Thread.sleep(60L) // saver waits on persistLock after claiming epoch 1

        val reloader = Thread {
            radio.reloadPresets(listOf(880, 912, 1005, 1079))
            reloadDone.countDown()
        }.apply { isDaemon = true }
        reloader.start()
        try {
            assertFalse("reloadPresets must serialize on persistLock", reloadDone.await(150, TimeUnit.MILLISECONDS))
        } finally {
            allowSave.countDown()
            releaseLock.countDown()
            holder.join(2_000L)
            saver.join(2_000L)
            reloader.join(2_000L)
        }
        assertTrue(reloadDone.await(2, TimeUnit.SECONDS))
        assertEquals(listOf(880, 912, 1005, 1079), radio.state.value.presetsTenths)
    }

    @Test
    fun bug123_unregisterClearsOptimisticDeferredPlayingAndGuardsNonDeferredIpc() {
        var nowMs = 10_000L
        val commands = mutableListOf<RadioServiceCommand>()
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val radio = RadioController(
            initialFreqTenths = 1023,
            onDispatchCommand = { commands += it },
            scheduler = { delay, block -> scheduled += delay to block },
            clockMs = { nowMs },
            onTerminateBroadcast = {}
        )
        // Enter settle window then request deferred play -> optimistic isPlaying becomes true
        radio.togglePlayMute() // play
        radio.togglePlayMute() // mute -> settle window
        nowMs += 50L
        radio.togglePlayMute() // deferred play -> optimistic isPlaying=true
        assertTrue(radio.state.value.isPlaying)

        // unregister() MUST clear optimistic isPlaying=false!
        radio.unregister()
        assertFalse(
            "unregister() must reset optimistic isPlaying=false when cancelling pending deferred play",
            radio.state.value.isPlaying
        )

        // Advance past settle window (non-deferred path!) -> post-unregister IPC calls MUST be refused!
        nowMs += RadioController.TERMINATE_SETTLE_MS + 100L
        commands.clear()
        radio.setFrequencyTenths(1058)
        radio.seekUp()
        radio.togglePlayMute()
        assertTrue("Post-unregister non-deferred IPC calls must dispatch 0 commands", commands.isEmpty())
        assertFalse("Post-unregister non-deferred calls must keep isPlaying=false", radio.state.value.isPlaying)
    }
}
