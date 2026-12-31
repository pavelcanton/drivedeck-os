package tools.hulauncher.service

import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tools.hulauncher.domain.NavInstruction
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Shared Bluetooth Audio head-unit package set (single source of truth; zero intra-package cycle). */
private val BLUETOOTH_MEDIA_PACKAGES: Set<String> = setOf(
    "com.autochips.bluetooth", "com.android.bluetooth", "com.xyauto.bluetooth",
    "com.xygala.bluetooth", "com.xyauto.btmusic", "com.xyauto.bt",
    "com.syu.bt", "com.qf.btmusic", "com.ts.bt", "com.tw.bt", "com.microntek.bluetooth"
)

internal fun isBluetoothMediaPackage(pkg: String?): Boolean =
    !pkg.isNullOrBlank() && pkg.lowercase(Locale.ROOT) in BLUETOOTH_MEDIA_PACKAGES

internal fun resolveMediaSourceLabel(pkg: String): String = when {
    pkg.contains("yandex.music", ignoreCase = true) -> "Яндекс Музыка"
    isBluetoothMediaPackage(pkg) -> "Bluetooth Audio"
    pkg.contains("zvooq", ignoreCase = true) -> "Звук"
    pkg.contains("aimp", ignoreCase = true) -> "AIMP"
    pkg.contains("maxmpz.audioplayer", ignoreCase = true) -> "Poweramp"
    pkg.contains("spotify", ignoreCase = true) -> "Spotify"
    pkg.contains("vkontakte", ignoreCase = true) -> "VK Музыка"
    pkg.contains("youtube", ignoreCase = true) -> "YouTube Music"
    pkg.isNotEmpty() -> pkg.substringAfterLast('.').replaceFirstChar { it.uppercase(Locale.ROOT) }.ifEmpty { "МЕДИА" }
    else -> "МЕДИА"
}

internal interface TransportControlsDelegate {
    val isAlive: Boolean
    fun play(): Boolean
    fun pause(): Boolean
    fun skipToNext(): Boolean
    fun skipToPrevious(): Boolean
}

/** Dead-binder-aware WeakReference transport wrapper clearing dead sessions cleanly (BUG-121). */
internal class ControllerTransportAdapter(controller: MediaController) : TransportControlsDelegate {
    private val ref = WeakReference(controller)
    @Volatile private var dead = false
    override val isAlive: Boolean get() = !dead && ref.get() != null
    private fun markDead(): Boolean { dead = true; ref.clear(); return false }
    private fun invokeIfLive(action: (MediaController.TransportControls) -> Unit): Boolean {
        if (dead) return false
        val c = ref.get() ?: return markDead()
        val alive = runCatching { c.playbackState != null || c.playbackInfo != null }.getOrDefault(false)
        if (!alive) return markDead()
        return runCatching { action(c.transportControls) }.onFailure { markDead() }.isSuccess
    }
    override fun play(): Boolean = invokeIfLive { it.play() }
    override fun pause(): Boolean = invokeIfLive { it.pause() }
    override fun skipToNext(): Boolean = invokeIfLive { it.skipToNext() }
    override fun skipToPrevious(): Boolean = invokeIfLive { it.skipToPrevious() }
}

/** Off-main thread-safe bitmap downscaler for Turn-by-Turn maneuver icons. */
internal fun downscaleNavIconBitmap(src: Bitmap, maxDim: Int): Bitmap? {
    var swCopy: Bitmap? = null
    var out: Bitmap? = null
    return try {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        val drawableSrc = if (src.config == Bitmap.Config.HARDWARE) {
            swCopy = src.copy(Bitmap.Config.ARGB_8888, false) ?: return null; swCopy
        } else src
        val ratio = minOf(maxDim.toFloat() / drawableSrc.width, maxDim.toFloat() / drawableSrc.height, 1f)
        val targetW = (drawableSrc.width * ratio).toInt().coerceAtLeast(1)
        val targetH = (drawableSrc.height * ratio).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        out = bmp
        Canvas(bmp).drawBitmap(drawableSrc, null, Rect(0, 0, targetW, targetH), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        bmp
    } catch (_: Throwable) {
        out?.recycle(); null
    } finally {
        swCopy?.recycle()
    }
}

/** Off-main thread-safe rounded album-art downscaler (zero FBO passes on PowerVR GE8320). */
internal fun downscaleRoundedArtworkBitmap(src: Bitmap, maxDim: Int): Bitmap? {
    var swCopy: Bitmap? = null
    var out: Bitmap? = null
    return try {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        val drawableSrc = if (src.config == Bitmap.Config.HARDWARE) {
            swCopy = src.copy(Bitmap.Config.ARGB_8888, false) ?: return null; swCopy
        } else src
        val targetW: Int
        val targetH: Int
        if (drawableSrc.width <= maxDim && drawableSrc.height <= maxDim) {
            targetW = drawableSrc.width; targetH = drawableSrc.height
        } else {
            val ratio = minOf(maxDim.toFloat() / drawableSrc.width, maxDim.toFloat() / drawableSrc.height)
            targetW = (drawableSrc.width * ratio).toInt().coerceAtLeast(1)
            targetH = (drawableSrc.height * ratio).toInt().coerceAtLeast(1)
        }
        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        out = bmp
        val canvas = Canvas(bmp)
        val radius = minOf(targetW, targetH) * 0.22f
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
        val srcInPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        }
        canvas.drawRoundRect(RectF(0f, 0f, targetW.toFloat(), targetH.toFloat()), radius, radius, maskPaint)
        canvas.drawBitmap(drawableSrc, null, Rect(0, 0, targetW, targetH), srcInPaint)
        bmp
    } catch (_: Throwable) {
        out?.recycle(); null
    } finally {
        swCopy?.recycle()
    }
}

/** Anchored media playback position resolved from `PlaybackState.lastPositionUpdateTime` (BUG-047). */
internal data class PlaybackProgressAnchor(
    val positionMs: Long,
    val anchorMonoMs: Long,
    val playbackSpeed: Float
)

internal fun resolvePlaybackProgressAnchor(
    positionMs: Long,
    lastPositionUpdateTimeMs: Long,
    nowMonoMs: Long,
    playbackSpeed: Float
): PlaybackProgressAnchor {
    val safeSpeed = if (playbackSpeed.isFinite() && playbackSpeed > 0f) playbackSpeed.coerceIn(0.25f, 4f) else 1f
    if (positionMs < 0L || positionMs == PlaybackState.PLAYBACK_POSITION_UNKNOWN) {
        return PlaybackProgressAnchor(positionMs = 0L, anchorMonoMs = 0L, playbackSpeed = safeSpeed)
    }
    val safeNow = nowMonoMs.coerceAtLeast(0L)
    val anchor = if (lastPositionUpdateTimeMs > 0L) lastPositionUpdateTimeMs.coerceAtMost(safeNow) else safeNow
    return PlaybackProgressAnchor(positionMs = positionMs, anchorMonoMs = anchor, playbackSpeed = safeSpeed)
}

/** Lightweight viability predicate rejecting empty dead non-BT sessions (BUG-048). */
internal fun isViableMediaController(packageName: String?, hasMetadata: Boolean, playbackStateCode: Int?): Boolean =
    if (packageName == AvrcpMediaParser.AOSP_BT_PACKAGE) {
        hasMetadata || playbackStateCode == PlaybackState.STATE_PLAYING || playbackStateCode == PlaybackState.STATE_BUFFERING
    } else {
        hasMetadata || (
            playbackStateCode != null &&
                playbackStateCode != PlaybackState.STATE_NONE &&
                playbackStateCode != PlaybackState.STATE_STOPPED &&
                playbackStateCode != PlaybackState.STATE_ERROR
            )
    }

internal data class ControllerSelectionCandidate(
    val pkg: String?,
    val stateCode: Int?,
    val hasMeaningfulMeta: Boolean
)

/**
 * Selects the winning controller index among viable snapshots, propagating BT `STATE_PAUSED`
 * ahead of older paused non-BT sessions so BT playback never wedges as playing (BUG-048).
 */
internal fun selectBestControllerIndex(
    candidates: List<ControllerSelectionCandidate>,
    lastPublishedIndex: Int,
    hubActiveSourceIsBt: Boolean
): Int {
    if (candidates.isEmpty()) return -1
    candidates.indexOfFirst { it.stateCode == PlaybackState.STATE_PLAYING }.let { if (it >= 0) return it }
    candidates.indexOfFirst { it.stateCode == PlaybackState.STATE_BUFFERING }.let { if (it >= 0) return it }
    if (hubActiveSourceIsBt && lastPublishedIndex in candidates.indices) {
        val last = candidates[lastPublishedIndex]
        if (isBluetoothMediaPackage(last.pkg) &&
            (last.stateCode == PlaybackState.STATE_PAUSED || last.stateCode == PlaybackState.STATE_STOPPED)
        ) return lastPublishedIndex
    }
    if (hubActiveSourceIsBt) {
        candidates.indexOfFirst { isBluetoothMediaPackage(it.pkg) && it.stateCode == PlaybackState.STATE_PAUSED }
            .let { if (it >= 0) return it }
        candidates.indexOfFirst { isBluetoothMediaPackage(it.pkg) && it.stateCode == PlaybackState.STATE_STOPPED }
            .let { if (it >= 0) return it }
        candidates.indexOfFirst { isBluetoothMediaPackage(it.pkg) }.let { if (it >= 0) return it }
    }
    candidates.indexOfFirst { it.hasMeaningfulMeta }.let { if (it >= 0) return it }
    return 0
}

/**
 * Lazy controller selector inspecting lightweight `playbackState` before unparceling `metadata`
 * on non-winning paused sessions (PERF-017 + BUG-048).
 */
internal fun <T : Any> selectBestControllerLazy(
    controllers: List<T>,
    readPkg: (T) -> String?,
    readStateCode: (T) -> Int?,
    readHasMeta: (T) -> Boolean,
    lastPublishedController: T?,
    hubActiveSourceIsBt: Boolean
): T? {
    if (controllers.isEmpty()) return null
    val pkgs = arrayOfNulls<String>(controllers.size)
    val states = arrayOfNulls<Int>(controllers.size)
    var playingIdx = -1
    var bufferingIdx = -1
    for (i in controllers.indices) {
        val c = controllers[i]
        pkgs[i] = readPkg(c)
        val st = readStateCode(c)
        states[i] = st
        if (playingIdx < 0 && st == PlaybackState.STATE_PLAYING) playingIdx = i
        if (bufferingIdx < 0 && st == PlaybackState.STATE_BUFFERING) bufferingIdx = i
    }
    if (playingIdx >= 0) {
        val winner = controllers[playingIdx]
        readHasMeta(winner)
        return winner
    }
    if (bufferingIdx >= 0) {
        val winner = controllers[bufferingIdx]
        readHasMeta(winner)
        return winner
    }
    val viableIndices = ArrayList<Int>(controllers.size)
    val candidates = ArrayList<ControllerSelectionCandidate>(controllers.size)
    var lastViableIdx = -1
    for (i in controllers.indices) {
        val c = controllers[i]
        val pkg = pkgs[i]
        val st = states[i]
        val hasMeta = readHasMeta(c)
        val retainedActiveBt = hubActiveSourceIsBt &&
            isBluetoothMediaPackage(pkg) &&
            (c === lastPublishedController || lastPublishedController == null) &&
            (st == PlaybackState.STATE_PAUSED || st == PlaybackState.STATE_STOPPED)
        if (!isViableMediaController(pkg, hasMeta, st) && !retainedActiveBt) continue
        if (c === lastPublishedController) lastViableIdx = viableIndices.size
        viableIndices.add(i)
        candidates.add(ControllerSelectionCandidate(pkg, st, hasMeta))
    }
    val picked = selectBestControllerIndex(candidates, lastViableIdx, hubActiveSourceIsBt)
    return if (picked in viableIndices.indices) controllers[viableIndices[picked]] else null
}

/** Pure-JVM deduplication gate invalidating cached publish state on hub rejection, seek, speed change, or BT takeover. */
internal class MediaPublishDedupeGate<T : Any> {
    private val lock = Any()
    @Volatile var lastController: T? = null; private set
    private var lastStateCode: Int? = null
    private var lastTakeoverGen: Int = -1
    private var lastPositionMs: Long = Long.MIN_VALUE
    private var lastPositionUpdateTimeMs: Long = Long.MIN_VALUE
    private var lastPlaybackSpeedBits: Int = Float.NaN.toRawBits()

    fun shouldSkip(
        controller: T,
        stateCode: Int?,
        takeoverGen: Int,
        positionMs: Long = Long.MIN_VALUE,
        positionUpdateTimeMs: Long = Long.MIN_VALUE,
        playbackSpeed: Float = Float.NaN
    ): Boolean = synchronized(lock) {
        controller === lastController &&
            stateCode == lastStateCode &&
            takeoverGen == lastTakeoverGen &&
            positionMs == lastPositionMs &&
            positionUpdateTimeMs == lastPositionUpdateTimeMs &&
            playbackSpeed.toRawBits() == lastPlaybackSpeedBits
    }

    fun onPublishResult(
        controller: T,
        stateCode: Int?,
        takeoverGen: Int,
        accepted: Boolean,
        positionMs: Long = Long.MIN_VALUE,
        positionUpdateTimeMs: Long = Long.MIN_VALUE,
        playbackSpeed: Float = Float.NaN
    ) {
        synchronized(lock) {
            if (accepted) {
                lastController = controller
                lastStateCode = stateCode
                lastTakeoverGen = takeoverGen
                lastPositionMs = positionMs
                lastPositionUpdateTimeMs = positionUpdateTimeMs
                lastPlaybackSpeedBits = playbackSpeed.toRawBits()
            } else {
                clearLocked()
            }
        }
    }

    fun clearIfMatches(controller: T): Boolean = synchronized(lock) {
        if (controller !== lastController) return@synchronized false
        clearLocked()
        true
    }

    fun clear() {
        synchronized(lock) { clearLocked() }
    }

    private fun clearLocked() {
        lastController = null
        lastStateCode = null
        lastTakeoverGen = -1
        lastPositionMs = Long.MIN_VALUE
        lastPositionUpdateTimeMs = Long.MIN_VALUE
        lastPlaybackSpeedBits = Float.NaN.toRawBits()
    }
}

/** Bounded LRU cache for `PackageInfo.lastUpdateTime` eliminating per-tick PM Binder IPC (PERF-017). */
internal class PackageUpdateTimeCache(private val maxEntries: Int = 16) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Long>(maxEntries.coerceAtLeast(1), 0.75f, true)
    private val pkgVersions = HashMap<String, Long>(maxEntries.coerceAtLeast(1))
    private var clearGen: Long = 0L

    fun getIfCached(pkg: String): Long? = synchronized(lock) { entries[pkg] }

    fun getOrLoad(pkg: String, loader: () -> Long): Long {
        val (gen, ver) = synchronized(lock) {
            entries[pkg]?.let { return it }
            clearGen to (pkgVersions[pkg] ?: 0L)
        }
        val loaded = loader()
        if (loaded >= 0L) {
            synchronized(lock) {
                if (gen == clearGen && (pkgVersions[pkg] ?: 0L) == ver) {
                    entries[pkg] = loaded
                    while (entries.size > maxEntries.coerceAtLeast(1)) {
                        val oldestKey = entries.entries.firstOrNull()?.key ?: break
                        entries.remove(oldestKey)
                    }
                }
            }
        }
        return loaded
    }

    fun evict(pkg: String) {
        synchronized(lock) {
            entries.remove(pkg)
            pkgVersions[pkg] = (pkgVersions[pkg] ?: 0L) + 1L
        }
    }

    fun clear() {
        synchronized(lock) {
            clearGen++
            entries.clear()
            pkgVersions.clear()
        }
    }
}

/** Bounded LRU cache for foreign package contexts with per-package eviction version guard (CONCURRENCY-039). */
internal class PackageContextCache<T : Any>(private val maxEntries: Int = 8) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Pair<Long, T>>(maxEntries.coerceAtLeast(1), 0.75f, true)
    private val pkgVersions = HashMap<String, Long>(maxEntries.coerceAtLeast(1))
    private var clearGen: Long = 0L

    fun getOrCreate(pkg: String, lastUpdateTime: Long, factory: () -> T?): T? {
        val (gen, pkgVer) = synchronized(lock) {
            val cached = entries[pkg]
            if (cached != null && cached.first == lastUpdateTime) return cached.second
            if (cached != null) entries.remove(pkg)
            clearGen to (pkgVersions[pkg] ?: 0L)
        }
        val created = factory() ?: return null
        synchronized(lock) {
            if (gen != clearGen || (pkgVersions[pkg] ?: 0L) != pkgVer) return created
            entries[pkg] = lastUpdateTime to created
            while (entries.size > maxEntries.coerceAtLeast(1)) {
                val oldestKey = entries.entries.firstOrNull()?.key ?: break
                entries.remove(oldestKey)
            }
        }
        return created
    }

    fun evict(pkg: String) {
        synchronized(lock) {
            entries.remove(pkg)
            pkgVersions[pkg] = (pkgVersions[pkg] ?: 0L) + 1L
        }
    }

    fun clear() {
        synchronized(lock) {
            clearGen++
            entries.clear()
            pkgVersions.clear()
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }
}

/**
 * Cohesive Turn-by-Turn navigation HUD state holder separated from media transport arbitration (ARCH-011),
 * guarding asynchronous maneuver bitmap writes behind a monotonic epoch (CONCURRENCY-040).
 */
internal class NavHudHub {
    private val navLock = Any()
    private var navEpoch: Long = 0L

    private val _nav = MutableStateFlow<NavInstruction?>(null)
    val nav: StateFlow<NavInstruction?> = _nav.asStateFlow()

    private val _navManeuverBitmap = MutableStateFlow<Bitmap?>(null)
    val navManeuverBitmap: StateFlow<Bitmap?> = _navManeuverBitmap.asStateFlow()

    @Volatile private var contentIntentRef: PendingIntent? = null
    val contentIntent: PendingIntent? get() = contentIntentRef

    fun updateWithEpoch(instruction: NavInstruction?, maneuverBitmap: Bitmap?, contentIntent: PendingIntent?): Long =
        synchronized(navLock) {
            val epoch = ++navEpoch
            if (instruction == null) {
                contentIntentRef = null; _navManeuverBitmap.value = null; _nav.value = null
            } else {
                _navManeuverBitmap.value = maneuverBitmap; contentIntentRef = contentIntent; _nav.value = instruction
            }
            epoch
        }

    fun updatePreservingBitmapWithEpoch(instruction: NavInstruction, contentIntent: PendingIntent?): Long =
        synchronized(navLock) {
            val epoch = ++navEpoch; contentIntentRef = contentIntent; _nav.value = instruction; epoch
        }

    fun updateInstruction(instruction: NavInstruction?) {
        synchronized(navLock) {
            ++navEpoch
            if (instruction == null) { contentIntentRef = null; _navManeuverBitmap.value = null }
            _nav.value = instruction
        }
    }

    fun updateExtras(maneuverBitmap: Bitmap?, contentIntent: PendingIntent?) {
        synchronized(navLock) {
            if (_nav.value == null && (maneuverBitmap != null || contentIntent != null)) return
            ++navEpoch
            _navManeuverBitmap.value = maneuverBitmap; contentIntentRef = contentIntent
        }
    }

    fun updateExtras(expectedEpoch: Long, maneuverBitmap: Bitmap?, contentIntent: PendingIntent?): Boolean =
        synchronized(navLock) {
            if (expectedEpoch != navEpoch) return false
            if (_nav.value == null && (maneuverBitmap != null || contentIntent != null)) return false
            ++navEpoch
            _navManeuverBitmap.value = maneuverBitmap; contentIntentRef = contentIntent; true
        }

    fun trimBitmap() {
        synchronized(navLock) { ++navEpoch; _navManeuverBitmap.value = null }
    }
}

/**
 * Tracks in-flight asynchronous RemoteViews navigation parses with a dedicated generation counter
 * independent of `navBitmapGen` (CONCURRENCY-007):
 * 1) `onNotificationRemoved(key)` cancels any pending parse matching `key` (preventing stuck ghost HUDs).
 * 2) An older commit incrementing `navBitmapGen` never aborts a newer queued RemoteViews parse.
 */
internal class PendingRemoteViewsNavCoordinator {
    private val lock = Any()
    private var generation: Long = 0L
    private var pendingKey: String? = null

    fun beginParse(key: String?): Long = synchronized(lock) {
        pendingKey = key
        ++generation
    }

    fun isStillValid(expectedGen: Long, key: String?): Boolean = synchronized(lock) {
        generation == expectedGen && pendingKey == key
    }

    fun tryCommit(expectedGen: Long, key: String?): Boolean = synchronized(lock) {
        if (generation != expectedGen || pendingKey != key) return false
        pendingKey = null
        true
    }

    fun clearIfCurrent(expectedGen: Long, key: String?) {
        synchronized(lock) {
            if (generation == expectedGen && pendingKey == key) {
                pendingKey = null
            }
        }
    }

    fun cancelIfKeyMatches(removedKey: String?): Boolean = synchronized(lock) {
        if (pendingKey != null && pendingKey == removedKey) {
            pendingKey = null
            ++generation
            true
        } else {
            false
        }
    }

    fun cancelAll() {
        synchronized(lock) {
            pendingKey = null
            ++generation
        }
    }
}

internal interface SerialTaskBackend {
    fun post(task: Runnable): Boolean
    fun shutdown()
}

private class ExecutorTaskBackend(private val executor: ExecutorService) : SerialTaskBackend {
    override fun post(task: Runnable): Boolean = runCatching {
        executor.execute(task)
        true
    }.getOrDefault(false)

    override fun shutdown() {
        runCatching { executor.shutdownNow() }
    }
}

private class HandlerThreadTaskBackend(
    private val thread: HandlerThread,
    private val handler: Handler
) : SerialTaskBackend {
    override fun post(task: Runnable): Boolean = runCatching { handler.post(task) }.getOrDefault(false)

    override fun shutdown() {
        runCatching { handler.removeCallbacksAndMessages(null) }
        runCatching { thread.quitSafely() }
    }
}

/**
 * Bounded 1-slot latest-wins serial background worker for notification icon / artwork decodes
 * and optional Android [HandlerThread] Looper execution (required by `RemoteViews.apply()`
 * when inflating views such as `Chronometer`/`ProgressBar` that construct a `Handler`).
 * Drops superseded burst tasks immediately (bounding queued references to <= 1).
 */
internal class LatestWinsSerialExecutor @JvmOverloads constructor(
    private val threadName: String = "LacettiNotifIcon",
    private val useAndroidLooper: Boolean = false,
    private val looperBackendFactory: ((String) -> SerialTaskBackend?)? = null
) {
    private val lock = Any()
    private val pending = AtomicReference<Runnable?>(null)
    private val scheduled = AtomicBoolean(false)
    @Volatile
    private var closed = false
    private var backend: SerialTaskBackend? = null

    private val drainTask = Runnable {
        try {
            while (!closed) {
                val next = pending.getAndSet(null) ?: break
                runCatching { next.run() }
            }
        } finally {
            scheduled.set(false)
            if (!closed && pending.get() != null) {
                ensureScheduled()
            }
        }
    }

    fun submitLatest(task: Runnable): Boolean {
        if (closed) return false
        pending.set(task)
        return ensureScheduled()
    }

    fun clearPending() {
        pending.set(null)
    }

    fun shutdown() {
        closed = true
        pending.set(null)
        val activeBackend = synchronized(lock) { backend.also { backend = null } }
        activeBackend?.shutdown()
    }

    private fun ensureScheduled(): Boolean {
        if (closed || !scheduled.compareAndSet(false, true)) return !closed
        val activeBackend = synchronized(lock) {
            if (closed) null
            else backend ?: createBackend().also { backend = it }
        }
        if (activeBackend == null) {
            scheduled.set(false)
            return false
        }
        return if (activeBackend.post(drainTask)) {
            true
        } else {
            scheduled.set(false)
            false
        }
    }

    private fun createBackend(): SerialTaskBackend {
        if (useAndroidLooper) {
            val custom = runCatching { looperBackendFactory?.invoke(threadName) }.getOrNull()
            if (custom != null) return custom
            createAndroidLooperBackend(threadName)?.let { return it }
        }
        return ExecutorTaskBackend(
            Executors.newSingleThreadExecutor { r ->
                Thread(r, threadName).apply { isDaemon = true }
            }
        )
    }

    private fun createAndroidLooperBackend(name: String): SerialTaskBackend? = runCatching {
        val thread = HandlerThread(name).apply {
            isDaemon = true
            start()
        }
        val looper = thread.looper
        if (looper == null) {
            runCatching { thread.quitSafely() }
            null
        } else {
            HandlerThreadTaskBackend(thread, Handler(looper))
        }
    }.getOrNull()
}
