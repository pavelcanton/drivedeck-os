package tools.hulauncher.service

import android.app.Notification
import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Runtime contract & concurrency tests for [MediaNotificationListener] seams:
 * - Multi-cycle BT takeover -> pause -> same-track Play resume via [MediaPublishDedupeGate] + [NavMediaHub]
 * - API 26-27 `Icon` fail-closed vs API 28+ `isSafeNavIcon` allowlist
 * - [PackageContextCache] LRU access-order eviction, updateTime invalidation, failure eviction & 8-thread stress
 * - RemoteViews package isolation, bounded Binder CharSequence, fallback & controller viability guards
 */
class MediaNotificationListenerRuntimeTest {

    @Test
    fun btTakeoverPauseSameTrackResume_survivesRepeatedMultiSourceCycles() {
        val hub = NavMediaHub()
        val gate = MediaPublishDedupeGate<String>()
        val ymController = "ru.yandex.music#1"
        val playing = PlaybackState.STATE_PLAYING
        val paused = PlaybackState.STATE_PAUSED

        repeat(5) { cycle ->
            val track = "Трек $cycle"
            // 1. Yandex Music plays
            val g1 = hub.currentTakeoverGeneration()
            val ok1 = hub.updateMediaSessionInternalAccepted(
                transport = null, hasSession = true, title = track, artist = "Исполнитель",
                sourcePackage = "ru.yandex.music", isPlaying = true, artwork = null
            )
            assertTrue(ok1)
            gate.onPublishResult(ymController, playing, g1, ok1)
            assertTrue("Duplicate identical playing callback must dedupe", gate.shouldSkip(ymController, playing, hub.currentTakeoverGeneration()))

            // 2. BT Audio takes over via OEM broadcast -> bumps takeover generation
            hub.onLegacyMediaBroadcast(NavMediaHub.ACTION_BT_PLAY_STATUS, playStatusAny = 3, track = "BT $cycle")
            assertEquals(NavMediaHub.BT_PACKAGE, hub.media.value.sourcePackage)
            assertFalse("Takeover generation bump must invalidate dedupe", gate.shouldSkip(ymController, playing, hub.currentTakeoverGeneration()))

            // 3. Yandex Music pauses (rejected by hub over active BT) -> gate clears!
            val gPause = hub.currentTakeoverGeneration()
            val okPause = hub.updateMediaSessionInternalAccepted(
                transport = null, hasSession = true, title = track, artist = "Исполнитель",
                sourcePackage = "ru.yandex.music", isPlaying = false, artwork = null
            )
            assertFalse(okPause)
            gate.onPublishResult(ymController, paused, gPause, okPause)
            assertNull("Rejected publish must clear cached controller", gate.lastController)

            // 4. User presses Play on SAME track -> gate allows publish & Yandex Music reclaims card
            assertFalse(gate.shouldSkip(ymController, playing, hub.currentTakeoverGeneration()))
            val gResume = hub.currentTakeoverGeneration()
            val okResume = hub.updateMediaSessionInternalAccepted(
                transport = null, hasSession = true, title = track, artist = "Исполнитель",
                sourcePackage = "ru.yandex.music", isPlaying = true, artwork = null
            )
            assertTrue(okResume)
            gate.onPublishResult(ymController, playing, gResume, okResume)
            assertEquals("ru.yandex.music", hub.media.value.sourcePackage)
            assertEquals(track, hub.media.value.title)
            assertTrue(hub.media.value.isPlaying)
        }

        // Session destroyed matching active controller clears gate; non-matching does not
        assertFalse(gate.clearIfMatches("other.controller"))
        assertEquals(ymController, gate.lastController)
        assertTrue(gate.clearIfMatches(ymController))
        assertNull(gate.lastController)
    }

    @Test
    fun api26To27IconGuardAndPieSafeIconTypeAllowlist_enforceFailClosedSecurity() {
        // API 26-27 never touches Icon.loadDrawable()
        for (sdk in listOf(26, 27)) {
            assertFalse(MediaNotificationListener.canSafelyLoadIcon(sdk))
            var pieInvoked = false
            val bmp = MediaNotificationListener.resolveNavBitmapForSdk(
                sdkInt = sdk,
                legacyBitmapProvider = { "extra_large_icon_bmp" },
                pieIconProvider = { pieInvoked = true; "unsafe_uri_icon" }
            )
            assertFalse("SDK $sdk must NEVER invoke pieIconProvider", pieInvoked)
            assertEquals("extra_large_icon_bmp", bmp)
        }

        // API 28+ allows BITMAP, DATA, ADAPTIVE_BITMAP, and same-pkg/android RESOURCE; blocks URI & cross-pkg RESOURCE
        assertTrue(MediaNotificationListener.canSafelyLoadIcon(28))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_BITMAP, null, "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_DATA, null, "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_ADAPTIVE_BITMAP, null, "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, null, "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, "", "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, "ru.yandex.yandexmaps", "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, "android", "ru.yandex.yandexmaps"))
        assertFalse(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_RESOURCE, "com.evil.pkg", "ru.yandex.yandexmaps"))
        assertFalse(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_URI, null, "ru.yandex.yandexmaps"))
        assertFalse(MediaNotificationListener.isSafeNavIcon(MediaNotificationListener.ICON_TYPE_URI_ADAPTIVE_BITMAP, null, "ru.yandex.yandexmaps"))
        assertFalse(MediaNotificationListener.isSafeNavIcon(99, null, "ru.yandex.yandexmaps"))

        // RemoteViews package guard, CharSequence bounding & nav/fallback clear rules
        assertTrue(MediaNotificationListener.isAllowedRemoteViewsPackage("ru.yandex.yandexmaps", "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.isAllowedRemoteViewsPackage("android", "ru.yandex.yandexmaps"))
        assertFalse(MediaNotificationListener.isAllowedRemoteViewsPackage("com.evil.pkg", "ru.yandex.yandexmaps"))
        assertFalse(MediaNotificationListener.isAllowedRemoteViewsPackage(null, "ru.yandex.yandexmaps"))
        assertNull(MediaNotificationListener.boundNotifCharSequence(null))
        assertNull(MediaNotificationListener.boundNotifCharSequence(""))
        assertNull(MediaNotificationListener.boundNotifCharSequence("abc", maxLen = 0))
        assertEquals("abc", MediaNotificationListener.boundNotifCharSequence("abcdef", maxLen = 3))
        assertTrue(MediaNotificationListener.shouldClearNavOnRouteFinished(null, "ru.yandex.yandexmaps"))
        assertTrue(MediaNotificationListener.shouldClearNavOnRouteFinished("ru.yandex.yandexmaps", "ru.yandex.yandexmaps"))
        assertFalse(MediaNotificationListener.shouldClearNavOnRouteFinished("ru.yandex.yandexmaps", "ru.dublgis.dgismobile"))
        assertTrue(MediaNotificationListener.shouldClearMediaSessionOnEmpty(hadPublishedController = true, hasActiveFallback = true))
        assertFalse(MediaNotificationListener.shouldClearMediaSessionOnEmpty(hadPublishedController = false, hasActiveFallback = true))
        assertTrue(MediaNotificationListener.isFallbackMediaNotification(isOngoing = false, category = Notification.CATEGORY_TRANSPORT, hasMediaSessionExtra = false))
        assertFalse(MediaNotificationListener.isFallbackMediaNotification(isOngoing = false, category = null, hasMediaSessionExtra = false))
        assertFalse(MediaNotificationListener.isViableController(AvrcpMediaParser.AOSP_BT_PACKAGE, hasMetadata = false, playbackStateCode = PlaybackState.STATE_PAUSED))
        assertTrue(MediaNotificationListener.isViableController(AvrcpMediaParser.AOSP_BT_PACKAGE, hasMetadata = false, playbackStateCode = PlaybackState.STATE_PLAYING))
    }

    @Test
    fun packageContextCache_lruAccessOrderEvictionNullFactoryAndEightThreadStress() {
        // Access-order LRU: touching pkg.a keeps it alive while pkg.b is evicted when pkg.c enters
        val cache = PackageContextCache<String>(maxEntries = 2)
        val creates = AtomicInteger(0)
        assertEquals("a1", cache.getOrCreate("pkg.a", 10L) { creates.incrementAndGet(); "a1" })
        assertEquals("b1", cache.getOrCreate("pkg.b", 10L) { creates.incrementAndGet(); "b1" })
        assertEquals("a1", cache.getOrCreate("pkg.a", 10L) { creates.incrementAndGet(); "a_dup" }) // touch pkg.a
        assertEquals("c1", cache.getOrCreate("pkg.c", 10L) { creates.incrementAndGet(); "c1" }) // evicts pkg.b!
        assertEquals(3, creates.get())
        assertEquals("a1", cache.getOrCreate("pkg.a", 10L) { creates.incrementAndGet(); "a_rebuilt" })
        assertEquals("pkg.a must remain cached after access-order touch", 3, creates.get())
        assertNull(cache.getOrCreate("pkg.null", 1L) { null })
        assertEquals(2, cache.size())
        cache.clear()
        assertEquals(0, cache.size())

        // 8-thread concurrent getOrCreate + version bump + evict + clear stress
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val failure = AtomicReference<Throwable?>(null)
        val stressCache = PackageContextCache<String>(maxEntries = 4)
        try {
            repeat(8) { tid ->
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        repeat(200) { i ->
                            val pkg = "pkg.${(tid + i) % 7}"
                            val ver = (i / 25).toLong()
                            stressCache.getOrCreate(pkg, ver) { "$pkg@$ver" }
                            if (i % 19 == 0) stressCache.evict(pkg)
                            if (i % 67 == 0) stressCache.clear()
                            assertTrue(stressCache.size() <= 4)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertNull("PackageContextCache concurrent stress threw: ${failure.get()}", failure.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
