package tools.hulauncher.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import tools.hulauncher.domain.TileValidation
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

private class CacheRootState(
    val dir: File,
    val isExternal: Boolean,
    val noMediaEnsured: AtomicBoolean,
    val presentZoomDirs: AtomicInteger,
    val indexedZoomDirs: AtomicInteger = AtomicInteger(0),
    val indexResetGen: AtomicLong = AtomicLong(0L),
    val writeSeq: AtomicLong = AtomicLong(0L),
    val cachedKeySizes: ConcurrentHashMap<Long, Int> = ConcurrentHashMap(),
    val keyWriteGens: ConcurrentHashMap<Long, Long> = ConcurrentHashMap(),
    val indexOverflowed: AtomicBoolean = AtomicBoolean(false),
    val approxBytes: AtomicLong = AtomicLong(-1L),
    val approxFileCount: AtomicInteger = AtomicInteger(-1),
    val pruneInFlight: AtomicBoolean = AtomicBoolean(false),
    val freeSpaceLock: Any = Any(),
    var cachedFreeBytes: Long = -1L,
    var cachedFreeMonoMs: Long = Long.MIN_VALUE,
    var writesSinceFreeCheck: Int = 0,
    var bytesSinceFreeCheck: Long = 0L
)

/**
 * Persistent `/sdcard/hulauncher/cache/{z}/{x}/{y}.png` (app-cache fallback) tile cache:
 * - Single-syscall NOFOLLOW_LINKS symlink protection on root, subdirs, tiles, `.probe`, and `.nomedia`
 * - O(1) in-memory cached-key index skipping `/sdcard` syscalls on misses while preserving hit precedence
 * - Amortized byte budget + single-flight off-critical-path 256 MiB LRU prune with hard overflow backstop
 * - Free-space guard (`MIN_FREE_DISK_BYTES = 32 MiB`) and unique per-call `CREATE_NEW` `.tmp` rename
 * - Automatic `.nomedia` creation + one-time `MediaStore` media_type hide on upgrade (non-destructive)
 */
internal class TileDiskCache(
    private val appContext: Context,
    private val nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val usableSpaceProvider: (File) -> Long = { it.usableSpace },
    private val minFreeDiskBytes: Long = MIN_FREE_DISK_BYTES,
    private val maxPruneScanFiles: Int = MAX_PRUNE_SCAN_FILES,
    private val maxCacheBytes: Long = MAX_DISK_CACHE_BYTES,
    private val pruneAsyncExecutor: ((Runnable) -> Unit)? = null
) {
    @Volatile private var rootState: CacheRootState? = null
    @Volatile private var testingDirOverride: Pair<File, Boolean>? = null
    @Volatile private var closed = false
    private val lifecycleLock = ReentrantReadWriteLock()
    private val zoomIndexLock = Any()
    private val zoomIndexInFlight = Array(23) { Any() }
    private val pruneLock = Any()
    private val pruneExecutorLock = Any()
    private var ownedPruneExecutor: ExecutorService? = null
    private var maxZoomIndexVisited: Int = MAX_ZOOM_INDEX_VISITED
    private val writesSincePrune = AtomicInteger(0)
    private val lastEmergencyPruneMonoMs = AtomicLong(Long.MIN_VALUE)
    private val lastPruneMonoMs = AtomicLong(Long.MIN_VALUE)
    private val softPruneBackoffUntilMonoMs = AtomicLong(Long.MIN_VALUE)
    private val hardCapBackoffUntilMonoMs = AtomicLong(Long.MIN_VALUE)
    private val lastPruneEpochMs = AtomicLong(Long.MIN_VALUE)
    private val metaPersistedOnce = AtomicBoolean(false)
    private val diskWriteHealthy = AtomicBoolean(true)
    private val diskWriteBackoffUntilMonoMs = AtomicLong(0L)

    fun isWritableForOnlineCaching(): Boolean {
        if (closed) return false
        val state = rootState ?: return false
        if (diskWriteHealthy.get()) return true
        val now = nowMonoMs()
        if (now < diskWriteBackoffUntilMonoMs.get()) return false
        if (isRootSafe(state) && usableSpaceProvider(state.dir) >= minFreeDiskBytes) { diskWriteHealthy.set(true); return true }
        markDiskWriteUnhealthy()
        return false
    }

    private fun markDiskWriteUnhealthy() {
        diskWriteHealthy.set(false)
        val now = nowMonoMs()
        diskWriteBackoffUntilMonoMs.set(if (now > Long.MAX_VALUE - EMERGENCY_PRUNE_COOLDOWN_MS) Long.MAX_VALUE else now + EMERGENCY_PRUNE_COOLDOWN_MS)
        rootState?.let(::invalidateFreeSpaceCache)
    }

    fun init() {
        lifecycleLock.read {
            if (closed) return
            diskWriteHealthy.set(true); diskWriteBackoffUntilMonoMs.set(0L)
            val override = testingDirOverride
            val candidate = if (override != null) {
                CacheRootState(override.first, override.second, AtomicBoolean(true), AtomicInteger(0))
            } else {
                resolveWritableCacheDir()
            }
            installRootState(candidate)
        }
    }

    internal fun initForTesting(dir: File, isExternal: Boolean) {
        lifecycleLock.read {
            if (closed) return
            testingDirOverride = dir to isExternal
            diskWriteHealthy.set(true); diskWriteBackoffUntilMonoMs.set(0L)
            installRootState(CacheRootState(dir, isExternal, AtomicBoolean(true), AtomicInteger(0)))
        }
    }

    fun close() {
        closed = true
        val exec = synchronized(pruneExecutorLock) { ownedPruneExecutor.also { ownedPruneExecutor = null } }
        var pruneTerminated = true
        if (exec != null) {
            runCatching { exec.shutdownNow() }
            pruneTerminated = try {
                exec.awaitTermination(CLOSE_PRUNE_AWAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
        lifecycleLock.write {
            val stateToFlush = synchronized(zoomIndexLock) { rootState.also { rootState = null } }
            if (pruneTerminated && stateToFlush != null && isRootSafe(stateToFlush)) {
                val bytes = stateToFlush.approxBytes.get()
                val count = stateToFlush.approxFileCount.get()
                if (bytes >= 0L && count >= 0) {
                    TileDiskPruner.writePruneMeta(stateToFlush.dir, lastPruneEpochMs.get().coerceAtLeast(0L), bytes, count)
                }
            }
        }
    }

    private fun installRootState(candidate: CacheRootState) {
        synchronized(zoomIndexLock) {
            val prev = rootState
            val scanned = scanZoomDirs(candidate.dir)
            if (prev != null && prev.isExternal == candidate.isExternal && isSameDir(prev.dir, candidate.dir)) {
                val oldPresent = prev.presentZoomDirs.get()
                val newlyFound = scanned and oldPresent.inv()
                prev.presentZoomDirs.set(scanned or oldPresent)
                if (newlyFound != 0) {
                    prev.indexResetGen.incrementAndGet()
                    prev.indexedZoomDirs.set(prev.indexedZoomDirs.get() and newlyFound.inv())
                    prev.approxBytes.set(UNKNOWN_BYTES)
                    prev.approxFileCount.set(UNKNOWN_COUNT)
                }
                if (candidate.noMediaEnsured.get()) prev.noMediaEnsured.set(true)
            } else {
                candidate.presentZoomDirs.set(scanned)
                candidate.indexedZoomDirs.set(ALL_ZOOMS_MASK and scanned.inv())
                if (scanned == 0) {
                    candidate.approxBytes.set(0L)
                    candidate.approxFileCount.set(0)
                } else {
                    val meta = TileDiskPruner.readPruneMeta(candidate.dir, System.currentTimeMillis())
                    if (meta != null) {
                        if (meta[0] > 0L) lastPruneEpochMs.set(meta[0])
                        candidate.approxBytes.set(meta[1])
                        candidate.approxFileCount.set(meta[2].coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                        metaPersistedOnce.set(true)
                    }
                }
                rootState = candidate
            }
        }
    }

    private fun isSameDir(a: File, b: File): Boolean =
        a == b || runCatching { a.toPath().toAbsolutePath().normalize() == b.toPath().toAbsolutePath().normalize() }.getOrDefault(false)

    internal fun rescanZoomIndex() { rootState?.let(::refreshZoomIndex) }
    internal fun presentZoomMaskForTest(): Int = rootState?.presentZoomDirs?.get() ?: 0

    private fun scanZoomDirs(root: File): Int {
        if (isSymbolicLinkSafe(root)) return 0
        val children = runCatching { root.listFiles() }.getOrNull() ?: return 0
        var mask = 0
        for (child in children) {
            val z = DataTileGuards.parseCanonicalNonNegInt(child.name) ?: continue
            if (z in 0..22 && !isSymbolicLinkSafe(child) && child.isDirectory) mask = mask or (1 shl z)
        }
        return mask
    }

    private fun refreshZoomIndex(state: CacheRootState) {
        synchronized(zoomIndexLock) {
            val scanned = scanZoomDirs(state.dir)
            state.indexResetGen.incrementAndGet()
            state.presentZoomDirs.set(scanned)
            state.indexedZoomDirs.set(ALL_ZOOMS_MASK and scanned.inv())
            state.cachedKeySizes.clear()
            state.keyWriteGens.clear()
            state.indexOverflowed.set(false)
            state.approxBytes.set(if (scanned == 0) 0L else UNKNOWN_BYTES)
            state.approxFileCount.set(if (scanned == 0) 0 else UNKNOWN_COUNT)
        }
    }

    private fun markZoomDirPresent(state: CacheRootState, z: Int) {
        synchronized(zoomIndexLock) { markZoomDirPresentLocked(state, z) }
    }

    private fun markZoomDirPresentLocked(state: CacheRootState, z: Int) {
        val bit = 1 shl z
        state.presentZoomDirs.set(state.presentZoomDirs.get() or bit)
        val current = rootState
        if (current != null && current !== state && isSameDir(current.dir, state.dir)) {
            current.presentZoomDirs.set(current.presentZoomDirs.get() or bit)
        }
    }

    private fun ensureZoomKeysIndexed(state: CacheRootState, z: Int) {
        val zBit = 1 shl z
        if (closed || (state.indexedZoomDirs.get() and zBit) != 0 || state.indexOverflowed.get()) return
        synchronized(zoomIndexInFlight[z]) {
            if (closed || (state.indexedZoomDirs.get() and zBit) != 0 || state.indexOverflowed.get()) return
            val genBefore = state.indexResetGen.get()
            if (!isRootSafe(state)) return
            val zDir = File(state.dir, z.toString())
            if (isSymbolicLinkSafe(zDir)) return
            val xNames = runCatching { zDir.list() }.getOrNull() ?: return
            val found = ArrayList<Long>(64)
            var overflowed = false
            var visited = 0
            val visitLimit = maxZoomIndexVisited.coerceAtLeast(1)
            for (xName in xNames) {
                if (closed || ++visited > visitLimit) { overflowed = !closed; break }
                val x = DataTileGuards.parseCanonicalNonNegInt(xName) ?: continue
                if (!DataTileGuards.isValidTileCoord(z, x, 0)) continue
                val xDir = File(zDir, xName)
                if (isSymbolicLinkSafe(xDir)) continue
                val yNames = runCatching { xDir.list() }.getOrNull() ?: continue
                for (yName in yNames) {
                    if (closed || ++visited > visitLimit) { overflowed = !closed; break }
                    if (!yName.endsWith(".png")) continue
                    val y = DataTileGuards.parseCanonicalNonNegInt(yName.substring(0, yName.length - 4)) ?: continue
                    if (!DataTileGuards.isValidTileCoord(z, x, y)) continue
                    if (found.size >= MAX_INDEXED_KEYS) { overflowed = true; break }
                    found.add(DataTileGuards.packTileKey(z, x, y))
                }
                if (overflowed || closed) break
            }
            if (closed) return
            synchronized(zoomIndexLock) {
                if (closed || state.indexResetGen.get() != genBefore) return
                var newKeys = 0
                if (!overflowed) {
                    val remainingCap = MAX_INDEXED_KEYS - state.cachedKeySizes.size
                    for (i in 0 until found.size) {
                        if (!state.cachedKeySizes.containsKey(found[i]) && ++newKeys > remainingCap) {
                            overflowed = true
                            break
                        }
                    }
                }
                if (overflowed) {
                    state.indexOverflowed.set(true)
                } else {
                    for (i in 0 until found.size) state.cachedKeySizes.putIfAbsent(found[i], UNKNOWN_TILE_SIZE)
                    state.indexedZoomDirs.set(state.indexedZoomDirs.get() or zBit)
                }
            }
        }
    }

    private fun recordTileWritten(state: CacheRootState, z: Int, x: Int, y: Int, sizeBytes: Int) {
        val packed = DataTileGuards.packTileKey(z, x, y)
        val prevSize: Int?
        synchronized(zoomIndexLock) {
            if (closed) return
            markZoomDirPresentLocked(state, z)
            val gen = state.writeSeq.incrementAndGet()
            val alreadyIndexed = state.cachedKeySizes.containsKey(packed)
            prevSize = if (!state.indexOverflowed.get() && (alreadyIndexed || state.cachedKeySizes.size < MAX_INDEXED_KEYS)) {
                state.keyWriteGens[packed] = gen
                state.cachedKeySizes.put(packed, sizeBytes)
            } else {
                state.indexOverflowed.set(true); null
            }
        }
        val oldBytes = if (prevSize != null && prevSize > 0) prevSize.toLong() else 0L
        val delta = sizeBytes.toLong() - oldBytes
        state.approxBytes.getAndUpdate { cur ->
            if (cur < 0L) cur else if (delta >= 0L) saturatingAddBytes(cur, delta) else (cur + delta).coerceAtLeast(0L)
        }
        if (prevSize == null) state.approxFileCount.getAndUpdate { cur -> if (cur < 0) cur else cur + 1 }
    }

    private fun evictIndexedKey(state: CacheRootState, packed: Long, deletedSize: Long = -1L, expectedWriteGen: Long = Long.MAX_VALUE) =
        evictIndexedKeyWithResetGen(state, packed, deletedSize, expectedWriteGen, Long.MIN_VALUE)

    private fun evictIndexedKeyWithResetGen(
        state: CacheRootState, packed: Long, deletedSize: Long, expectedWriteGen: Long, expectedResetGen: Long
    ) {
        val prev: Int?
        synchronized(zoomIndexLock) {
            if (expectedResetGen != Long.MIN_VALUE && state.indexResetGen.get() != expectedResetGen) return
            if (expectedWriteGen != Long.MAX_VALUE && (state.keyWriteGens[packed] ?: 0L) > expectedWriteGen) return
            prev = state.cachedKeySizes.remove(packed)
            state.keyWriteGens.remove(packed)
        }
        val reclaimed = when {
            deletedSize >= 0L -> deletedSize
            prev != null && prev > 0 -> prev.toLong()
            else -> 0L
        }
        if (reclaimed > 0L) state.approxBytes.getAndUpdate { cur -> if (cur < 0L) cur else (cur - reclaimed).coerceAtLeast(0L) }
        if (prev != null || deletedSize >= 0L) state.approxFileCount.getAndUpdate { cur -> if (cur <= 0) cur else cur - 1 }
    }

    private fun isRootSafe(state: CacheRootState): Boolean {
        if (isSymbolicLinkSafe(state.dir)) return false
        if (state.isExternal) {
            val parent = state.dir.parentFile
            if (parent != null && isSymbolicLinkSafe(parent)) return false
        }
        return true
    }

    fun read(z: Int, x: Int, y: Int): ByteArray? {
        if (closed || !DataTileGuards.isValidTileCoord(z, x, y)) return null
        val state = rootState ?: return null
        val zBit = 1 shl z
        if ((state.presentZoomDirs.get() and zBit) == 0) return null
        val packed = DataTileGuards.packTileKey(z, x, y)
        if (!state.indexOverflowed.get()) {
            if ((state.indexedZoomDirs.get() and zBit) == 0) ensureZoomKeysIndexed(state, z)
            if (!state.indexOverflowed.get() && (state.indexedZoomDirs.get() and zBit) != 0 && !state.cachedKeySizes.containsKey(packed)) {
                return null
            }
        }
        if (!isRootSafe(state)) return null
        val resetGenBeforeRead = state.indexResetGen.get()
        val genBeforeRead = state.writeSeq.get()
        val zDir = File(state.dir, z.toString())
        if (isSymbolicLinkSafe(zDir)) return null
        val xDir = File(zDir, x.toString())
        if (isSymbolicLinkSafe(xDir)) return null
        val file = File(xDir, "$y.png")
        return try {
            val attrs = readAttributesNoFollow(file) ?: run {
                evictIndexedKeyWithResetGen(state, packed, -1L, genBeforeRead, resetGenBeforeRead)
                return null
            }
            if (!attrs.isRegularFile || attrs.isSymbolicLink) return null
            val expectedLen = attrs.size()
            if (expectedLen !in 1L..TileValidation.MAX_PNG_BYTES.toLong()) return null
            readExactOrBounded(file, expectedLen.toInt())
        } catch (_: Exception) {
            null
        }
    }

    fun deleteCorrupt(z: Int, x: Int, y: Int): Boolean {
        if (closed || !DataTileGuards.isValidTileCoord(z, x, y)) return false
        val state = rootState ?: return false
        val packed = DataTileGuards.packTileKey(z, x, y)
        if (!isRootSafe(state)) return false
        val resetGenBefore = state.indexResetGen.get()
        val genBefore = state.writeSeq.get()
        val zDir = File(state.dir, z.toString())
        if (isSymbolicLinkSafe(zDir)) return false
        val xDir = File(zDir, x.toString())
        if (isSymbolicLinkSafe(xDir)) return false
        val file = File(xDir, "$y.png")
        return try {
            val attrs = readAttributesNoFollow(file) ?: run {
                evictIndexedKeyWithResetGen(state, packed, -1L, genBefore, resetGenBefore)
                return false
            }
            if (!attrs.isRegularFile || attrs.isSymbolicLink) return false
            val deleted = file.delete()
            if (deleted) evictIndexedKeyWithResetGen(state, packed, attrs.size().coerceAtLeast(0L), genBefore, resetGenBefore)
            deleted
        } catch (_: Exception) {
            false
        }
    }

    fun writeAtomic(z: Int, x: Int, y: Int, bytes: ByteArray): Boolean {
        if (closed || !DataTileGuards.isValidTileCoord(z, x, y) || bytes.isEmpty() || bytes.size > TileValidation.MAX_PNG_BYTES) return false
        return lifecycleLock.read {
            if (closed) return@read false
            val state = rootState ?: run { markDiskWriteUnhealthy(); return@read false }
            if (isHardCapBackoffActive(state)) { markDiskWriteUnhealthy(); return@read false }
            if (!isRootSafe(state) || !ensureFreeSpaceForWrite(state, bytes.size.toLong())) { markDiskWriteUnhealthy(); return@read false }
            val zDir = File(state.dir, z.toString())
            val xDir = File(zDir, x.toString())
            if (isSymbolicLinkSafe(zDir) || isSymbolicLinkSafe(xDir)) { markDiskWriteUnhealthy(); return@read false }
            val ok = writeTileToSafeDir(state, z, x, y, zDir, xDir, File(xDir, "$y.png"), DataFileSecurity.uniqueTempFile(xDir, "$y.png"), bytes)
            if (ok) diskWriteHealthy.set(true) else markDiskWriteUnhealthy()
            ok
        }
    }

    private fun invalidateFreeSpaceCache(state: CacheRootState) = synchronized(state.freeSpaceLock) {
        state.cachedFreeBytes = -1L; state.cachedFreeMonoMs = Long.MIN_VALUE; state.writesSinceFreeCheck = 0; state.bytesSinceFreeCheck = 0L
    }

    private fun ensureFreeSpaceForWrite(state: CacheRootState, payloadBytes: Long): Boolean {
        val now = nowMonoMs()
        val safeMargin = saturatingAddBytes(minFreeDiskBytes, minFreeDiskBytes)
        synchronized(state.freeSpaceLock) {
            val est = state.cachedFreeBytes - state.bytesSinceFreeCheck - payloadBytes
            if (state.cachedFreeBytes >= 0L &&
                state.writesSinceFreeCheck < FREE_SPACE_CACHE_WRITES &&
                now >= state.cachedFreeMonoMs && (now - state.cachedFreeMonoMs) < FREE_SPACE_CACHE_MS &&
                est >= safeMargin
            ) {
                state.writesSinceFreeCheck++
                state.bytesSinceFreeCheck = saturatingAddBytes(state.bytesSinceFreeCheck, payloadBytes)
                return true
            }
        }
        var usable = usableSpaceProvider(state.dir)
        if (usable < minFreeDiskBytes) {
            maybeRunEmergencyPrune(state, minFreeDiskBytes - usable)
            usable = usableSpaceProvider(state.dir)
        }
        synchronized(state.freeSpaceLock) {
            state.cachedFreeBytes = usable; state.cachedFreeMonoMs = now
            state.writesSinceFreeCheck = 1; state.bytesSinceFreeCheck = payloadBytes
        }
        return usable >= minFreeDiskBytes
    }

    private fun writeTileToSafeDir(
        state: CacheRootState, z: Int, x: Int, y: Int, zDir: File, xDir: File, target: File, tmp: File, bytes: ByteArray
    ): Boolean {
        var tmpCreated = false
        return try {
            if (closed || !ensureSafeSubdir(zDir) || !ensureSafeSubdir(xDir)) return false
            markZoomDirPresent(state, z)
            if (!state.noMediaEnsured.get() && ensureNoMediaForDir(state.dir, state.isExternal)) state.noMediaEnsured.set(true)
            if (closed || isUnsafeExistingTarget(target)) return false
            writeTempBytesNoFollow(tmp, bytes) { tmpCreated = true }
            if (closed || isUnsafeExistingTarget(target) || !renameTileSafely(tmp, target)) return false
            tmpCreated = false
            recordTileWritten(state, z, x, y, bytes.size)
            maybeTriggerBudgetPrune(state)
            true
        } catch (_: Exception) {
            false
        } finally {
            if (tmpCreated && !isSymbolicLinkSafe(tmp)) runCatching { tmp.delete() }
        }
    }

    private fun computeHardCapBytes(capBytes: Long): Long = saturatingAddBytes(capBytes, maxOf(capBytes / 4L, 4_096L))
    private fun computeHardCapCount(): Int = (maxPruneScanFiles.toLong() + maxOf(maxPruneScanFiles.toLong() / 4L, 32L)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    private fun isHardCapBackoffActive(state: CacheRootState): Boolean {
        val until = hardCapBackoffUntilMonoMs.get()
        if (until == Long.MIN_VALUE || nowMonoMs() >= until) return false
        val bytes = state.approxBytes.get(); val count = state.approxFileCount.get()
        return (bytes >= 0L && bytes > computeHardCapBytes(maxCacheBytes.coerceAtLeast(0L))) || (count >= 0 && count >= computeHardCapCount())
    }

    private fun maybeTriggerBudgetPrune(state: CacheRootState) {
        if (closed) return
        val capBytes = maxCacheBytes.coerceAtLeast(0L)
        val bytes = state.approxBytes.get(); val count = state.approxFileCount.get()
        if ((bytes >= 0L && bytes > computeHardCapBytes(capBytes)) || (count >= 0 && count >= computeHardCapCount())) {
            val backoff = hardCapBackoffUntilMonoMs.get()
            if (backoff == Long.MIN_VALUE || nowMonoMs() >= backoff) runPruneLocked(state, minReclaimBytes = 0L, forceHardCap = true)
            return
        }
        if ((bytes >= 0L && bytes > capBytes) || (count >= 0 && count >= maxPruneScanFiles)) {
            val softBackoff = softPruneBackoffUntilMonoMs.get()
            if (softBackoff == Long.MIN_VALUE || nowMonoMs() >= softBackoff) scheduleSingleFlightAsyncPrune(state)
            return
        }
        val writeNum = writesSincePrune.incrementAndGet()
        if (bytes < 0L && writeNum % DISK_PRUNE_EVERY_N_WRITES == 0) {
            scheduleSingleFlightAsyncPrune(state)
        } else if (bytes >= 0L && count >= 0 && (metaPersistedOnce.compareAndSet(false, true) || writeNum % DISK_PRUNE_EVERY_N_WRITES == 0)) {
            TileDiskPruner.writePruneMeta(state.dir, lastPruneEpochMs.get().coerceAtLeast(0L), bytes, count)
        }
    }

    private fun scheduleSingleFlightAsyncPrune(state: CacheRootState) {
        if (closed || !state.pruneInFlight.compareAndSet(false, true)) return
        val task = Runnable {
            try {
                if (!closed && rootState === state && isRootSafe(state)) runPruneLocked(state, minReclaimBytes = 0L)
            } finally {
                state.pruneInFlight.set(false)
            }
        }
        val dispatched = try {
            val custom = pruneAsyncExecutor
            if (custom != null) { custom.invoke(task); true }
            else obtainOwnedPruneExecutor()?.let { it.execute(task); true } ?: false
        } catch (_: Throwable) {
            false
        }
        if (!dispatched) state.pruneInFlight.set(false)
    }

    private fun obtainOwnedPruneExecutor(): ExecutorService? = synchronized(pruneExecutorLock) {
        if (closed) null
        else ownedPruneExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "LacettiDiskPrune").apply { isDaemon = true }
        }.also { ownedPruneExecutor = it }
    }

    private fun isUnsafeExistingTarget(target: File): Boolean {
        val attrs = readAttributesNoFollow(target) ?: return false
        return attrs.isSymbolicLink || !attrs.isRegularFile
    }

    private fun writeTempBytesNoFollow(tmp: File, bytes: ByteArray, onCreated: () -> Unit) {
        FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { ch ->
            onCreated()
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) ch.write(buf)
        }
    }

    private fun renameTileSafely(tmp: File, target: File): Boolean {
        if (tmp.renameTo(target)) return true
        val retryAttrs = readAttributesNoFollow(target)
        if (retryAttrs != null && (retryAttrs.isSymbolicLink || !retryAttrs.isRegularFile)) return false
        if (retryAttrs != null) target.delete()
        return tmp.renameTo(target)
    }

    private fun maybeRunEmergencyPrune(state: CacheRootState, deficitBytes: Long) {
        val now = nowMonoMs()
        val prev = lastEmergencyPruneMonoMs.get()
        if (prev != Long.MIN_VALUE && now - prev < EMERGENCY_PRUNE_COOLDOWN_MS) return
        if (!lastEmergencyPruneMonoMs.compareAndSet(prev, now)) return
        runPruneLocked(state, minReclaimBytes = deficitBytes.coerceAtLeast(1L))
    }

    fun pruneIfNeeded(force: Boolean = true) {
        if (closed) return
        val state = rootState ?: return
        if (!isRootSafe(state)) return
        if (!force) {
            if (state.presentZoomDirs.get() == 0) return
            val bytes = state.approxBytes.get()
            val count = state.approxFileCount.get()
            val cap = maxCacheBytes.coerceAtLeast(0L)
            val underWatermark = bytes in 0L..cap && count in 0 until maxPruneScanFiles
            val now = nowMonoMs()
            val lastMono = lastPruneMonoMs.get()
            val withinMonoInterval = lastMono != Long.MIN_VALUE && now >= lastMono && (now - lastMono) < MIN_BG_PRUNE_INTERVAL_MS
            val nowEpoch = System.currentTimeMillis()
            val lastEpoch = lastPruneEpochMs.get()
            val withinEpochInterval = lastEpoch > 0L && nowEpoch >= lastEpoch && (nowEpoch - lastEpoch) < MIN_BG_PRUNE_INTERVAL_MS
            if (underWatermark || ((withinMonoInterval || withinEpochInterval) && bytes <= cap && count < maxPruneScanFiles)) return
        }
        runPruneLocked(state, minReclaimBytes = 0L)
    }

    private fun runPruneLocked(state: CacheRootState, minReclaimBytes: Long, forceHardCap: Boolean = false) {
        synchronized(pruneLock) {
            if (closed || !isRootSafe(state)) return
            val seqBefore = state.writeSeq.get()
            val retentionFloor = if (maxCacheBytes >= MIN_RETENTION_ENFORCEMENT_CAP_BYTES) MIN_TILE_RETENTION_MS else 0L
            val summary = TileDiskPruner.pruneDirectoryWithSummary(
                root = state.dir,
                maxBytes = maxCacheBytes,
                maxScanFiles = maxPruneScanFiles,
                staleTmpAgeMs = DEFAULT_STALE_TMP_AGE_MS,
                nowEpochMs = System.currentTimeMillis(),
                minReclaimBytes = minReclaimBytes,
                minRetentionMs = retentionFloor,
                isCancelled = { closed || Thread.currentThread().isInterrupted },
                forceEvictFresh = forceHardCap
            )
            if (closed) return
            if (!summary.succeeded) {
                synchronized(zoomIndexLock) {
                    state.approxBytes.set(UNKNOWN_BYTES)
                    state.approxFileCount.set(UNKNOWN_COUNT)
                }
                return
            }
            val scanned = scanZoomDirs(state.dir)
            synchronized(zoomIndexLock) {
                if (closed) return
                state.indexResetGen.incrementAndGet()
                if (state.writeSeq.get() == seqBefore) {
                    state.presentZoomDirs.set(scanned)
                    state.cachedKeySizes.clear()
                    state.keyWriteGens.clear()
                    if (summary.survivingKeys.size <= MAX_INDEXED_KEYS && !summary.scanTruncated) {
                        state.cachedKeySizes.putAll(summary.survivingKeys)
                        state.indexOverflowed.set(false)
                        state.indexedZoomDirs.set(ALL_ZOOMS_MASK)
                    } else {
                        state.indexOverflowed.set(true)
                        state.indexedZoomDirs.set(0)
                    }
                } else {
                    val mergedPresent = scanned or state.presentZoomDirs.get()
                    state.presentZoomDirs.set(mergedPresent)
                    for (evictedKey in summary.evictedKeys) {
                        if ((state.keyWriteGens[evictedKey] ?: 0L) <= seqBefore) {
                            state.cachedKeySizes.remove(evictedKey)
                            state.keyWriteGens.remove(evictedKey)
                        }
                    }
                    state.indexedZoomDirs.set(ALL_ZOOMS_MASK and mergedPresent.inv())
                }
                if (summary.scanTruncated) {
                    state.approxBytes.set(UNKNOWN_BYTES)
                    state.approxFileCount.set(maxOf(summary.remainingCount, maxPruneScanFiles))
                } else {
                    state.approxBytes.set(summary.remainingBytes)
                    state.approxFileCount.set(summary.remainingCount)
                }
            }
            val nowMono = nowMonoMs()
            lastPruneMonoMs.set(nowMono)
            val capBytes = maxCacheBytes.coerceAtLeast(0L)
            val stillOverSoft = summary.remainingBytes > capBytes || summary.remainingCount >= maxPruneScanFiles
            val stillOverHard = summary.remainingBytes > computeHardCapBytes(capBytes) || summary.remainingCount >= computeHardCapCount()
            if (!forceHardCap && minReclaimBytes == 0L && summary.evictedKeys.isEmpty() && stillOverSoft) {
                softPruneBackoffUntilMonoMs.set(saturatingAddBytes(nowMono.coerceAtLeast(0L), SOFT_PRUNE_NO_EVICT_COOLDOWN_MS))
            } else if (!stillOverSoft) {
                softPruneBackoffUntilMonoMs.set(Long.MIN_VALUE)
            }
            if (forceHardCap && stillOverHard) {
                hardCapBackoffUntilMonoMs.set(saturatingAddBytes(nowMono.coerceAtLeast(0L), EMERGENCY_PRUNE_COOLDOWN_MS))
                markDiskWriteUnhealthy()
            } else if (!stillOverHard) {
                hardCapBackoffUntilMonoMs.set(Long.MIN_VALUE)
            }
            val doneEpoch = System.currentTimeMillis()
            lastPruneEpochMs.set(doneEpoch)
            if (!summary.scanTruncated) {
                TileDiskPruner.writePruneMeta(state.dir, doneEpoch, summary.remainingBytes, summary.remainingCount)
                metaPersistedOnce.set(true)
            }
            invalidateFreeSpaceCache(state)
        }
    }

    internal fun readExactOrBounded(file: File, expectedLen: Int): ByteArray? {
        Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { stream ->
            val buf = ByteArray(expectedLen)
            var offset = 0
            while (offset < expectedLen) {
                val r = stream.read(buf, offset, expectedLen - offset)
                if (r <= 0) break
                offset += r
            }
            if (offset == expectedLen) {
                val extra = stream.read()
                if (extra < 0) return buf
                if (expectedLen >= TileValidation.MAX_PNG_BYTES) return null
                val out = ByteArrayOutputStream(expectedLen + 4_096)
                out.write(buf); out.write(extra)
                val chunk = ByteArray(4_096)
                var total = expectedLen + 1
                while (true) {
                    val r = stream.read(chunk)
                    if (r <= 0) break
                    total += r
                    if (total > TileValidation.MAX_PNG_BYTES) return null
                    out.write(chunk, 0, r)
                }
                return out.toByteArray()
            }
            return if (offset > 0) buf.copyOf(offset) else null
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveWritableCacheDir(): CacheRootState {
        val preferred = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { File(it, "hulauncher/cache") }
        preferred?.let { tryResolveExternalCacheDir(it) }?.let { return it }
        val fallback = File(appContext.cacheDir, "map_tiles")
        ensureSafeSubdir(fallback)
        return CacheRootState(fallback, false, AtomicBoolean(ensureNoMediaForDir(fallback, false)), AtomicInteger(0))
    }

    private fun tryResolveExternalCacheDir(preferred: File): CacheRootState? = runCatching {
        val parentDir = preferred.parentFile
        if ((parentDir != null && !ensureSafeSubdir(parentDir)) || !ensureSafeSubdir(preferred)) return null
        probeDirectoryWritable(preferred)
        val parentToHide = if (parentDir != null && !isSymbolicLinkSafe(parentDir) &&
            ensureNoMediaMarker(parentDir) == NoMediaEnsureResult.CREATED_NOW
        ) parentDir else null
        val cacheRes = ensureNoMediaMarker(preferred)
        val dirToHide = parentToHide ?: if (cacheRes == NoMediaEnsureResult.CREATED_NOW) preferred else null
        if (dirToHide != null) hideExistingMediaStoreEntries(dirToHide)
        CacheRootState(preferred, true, AtomicBoolean(cacheRes != NoMediaEnsureResult.FAILED), AtomicInteger(0))
    }.getOrNull()

    private fun probeDirectoryWritable(dir: File) {
        val probe = DataFileSecurity.uniqueTempFile(dir, ".probe")
        if (isSymbolicLinkSafe(probe)) throw IOException("Symlinked cache probe")
        var probeOpened = false
        try {
            FileChannel.open(probe.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { ch ->
                probeOpened = true
                ch.write(ByteBuffer.wrap(PROBE_BYTES))
            }
        } finally {
            if (probeOpened && !isSymbolicLinkSafe(probe)) runCatching { probe.delete() }
        }
    }

    private fun ensureNoMediaForDir(dir: File, isExternalSharedStorage: Boolean): Boolean {
        val result = ensureNoMediaMarker(dir)
        if (result == NoMediaEnsureResult.CREATED_NOW && isExternalSharedStorage) hideExistingMediaStoreEntries(dir)
        return result != NoMediaEnsureResult.FAILED
    }

    private fun hideExistingMediaStoreEntries(dir: File) {
        if (isSymbolicLinkSafe(dir)) return
        runCatching {
            val canonicalDir = runCatching { dir.canonicalFile }.getOrDefault(dir)
            buildMediaStoreDescendantLikePattern(canonicalDir.absolutePath)?.let { likePattern ->
                val values = ContentValues(1).apply { put(MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.Files.FileColumns.MEDIA_TYPE_NONE) }
                @Suppress("DEPRECATION")
                val selection = "${MediaStore.MediaColumns.DATA} LIKE ? ESCAPE '\\' AND ${MediaStore.Files.FileColumns.MEDIA_TYPE} != ${MediaStore.Files.FileColumns.MEDIA_TYPE_NONE}"
                appContext.contentResolver.update(MediaStore.Files.getContentUri("external"), values, selection, arrayOf(likePattern))
            }
            MediaScannerConnection.scanFile(appContext, arrayOf(File(canonicalDir, NOMEDIA_FILENAME).absolutePath), null, null)
        }
    }

    companion object {
        private const val MAX_DISK_CACHE_BYTES = 256L * 1024L * 1024L
        private const val MIN_FREE_DISK_BYTES = 32L * 1024L * 1024L
        internal const val MIN_TILE_RETENTION_MS = OsmTileHttpClient.MIN_TILE_CACHE_RETENTION_MS
        private const val MIN_RETENTION_ENFORCEMENT_CAP_BYTES = 1024L * 1024L
        internal const val EMERGENCY_PRUNE_COOLDOWN_MS = 30_000L
        internal const val SOFT_PRUNE_NO_EVICT_COOLDOWN_MS = 60_000L
        private const val CLOSE_PRUNE_AWAIT_MS = 1_000L
        private const val DISK_PRUNE_EVERY_N_WRITES = 50
        private const val MIN_BG_PRUNE_INTERVAL_MS = 10L * 60_000L
        private const val FREE_SPACE_CACHE_WRITES = 16
        private const val FREE_SPACE_CACHE_MS = 5_000L
        private const val MAX_PRUNE_DEPTH = 3 // matches {z}/{x}/{y}.png
        internal const val MAX_PRUNE_SCAN_FILES = 25_000
        private const val MAX_INDEXED_KEYS = 65_536
        private const val MAX_ZOOM_INDEX_VISITED = MAX_INDEXED_KEYS * 2
        private const val ALL_ZOOMS_MASK = (1 shl 23) - 1
        private const val UNKNOWN_BYTES = -1L
        private const val UNKNOWN_COUNT = -1
        private const val UNKNOWN_TILE_SIZE = -1
        internal const val DEFAULT_STALE_TMP_AGE_MS = 60_000L
        internal const val FUTURE_TMP_SKEW_MS = 300_000L
        private const val NOMEDIA_FILENAME = ".nomedia"
        private val PROBE_BYTES = byteArrayOf('o'.code.toByte(), 'k'.code.toByte())

        internal fun saturatingAddBytes(a: Long, b: Long): Long = TileDiskPruner.saturatingAddBytes(a, b)
        internal fun computePruneTargetBytes(maxBytes: Long): Long = TileDiskPruner.computePruneTargetBytes(maxBytes)
        internal fun isSymbolicLinkSafe(file: File): Boolean = TileDiskPruner.isSymbolicLinkSafe(file)
        private fun readAttributesNoFollow(file: File): BasicFileAttributes? = TileDiskPruner.readAttributesNoFollow(file)
        private fun ensureSafeSubdir(dir: File): Boolean = TileDiskPruner.ensureSafeSubdir(dir)
        internal fun ensureNoMediaMarker(dir: File): NoMediaEnsureResult = TileDiskPruner.ensureNoMediaMarker(dir)
        internal fun buildMediaStoreDescendantLikePattern(dirPath: String): String? = TileDiskPruner.buildMediaStoreDescendantLikePattern(dirPath)
        internal fun pruneDirectory(
            root: File, maxBytes: Long = MAX_DISK_CACHE_BYTES, maxScanFiles: Int = MAX_PRUNE_SCAN_FILES,
            staleTmpAgeMs: Long = DEFAULT_STALE_TMP_AGE_MS, nowEpochMs: Long = System.currentTimeMillis(),
            minReclaimBytes: Long = 0L, minRetentionMs: Long = MIN_TILE_RETENTION_MS
        ): Int = TileDiskPruner.pruneDirectoryWithSummary(root, maxBytes, maxScanFiles, staleTmpAgeMs, nowEpochMs, minReclaimBytes, minRetentionMs).totalRemoved
    }
}
