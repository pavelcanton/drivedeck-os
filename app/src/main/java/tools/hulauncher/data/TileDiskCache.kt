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
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private class CachedTileMeta(
    val file: File,
    val length: Long,
    val lastModified: Long,
    val packedKey: Long = -1L,
    var evicted: Boolean = false
)

private class CacheRootState(
    val dir: File,
    val isExternal: Boolean,
    val noMediaEnsured: AtomicBoolean,
    val presentZoomDirs: AtomicInteger,
    val indexedZoomDirs: AtomicInteger = AtomicInteger(0),
    val indexResetGen: AtomicLong = AtomicLong(0L),
    val writeSeq: AtomicLong = AtomicLong(0L),
    val cachedKeySizes: ConcurrentHashMap<Long, Int> = ConcurrentHashMap(),
    val indexOverflowed: AtomicBoolean = AtomicBoolean(false),
    val approxBytes: AtomicLong = AtomicLong(-1L),
    val approxFileCount: AtomicInteger = AtomicInteger(-1),
    val pruneInFlight: AtomicBoolean = AtomicBoolean(false)
)

internal enum class NoMediaEnsureResult { FAILED, ALREADY_PRESENT, CREATED_NOW }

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
    @Volatile private var closed = false
    private val zoomIndexLock = Any()
    private val pruneLock = Any()
    private val pruneExecutorLock = Any()
    private var ownedPruneExecutor: ExecutorService? = null
    private val writesSincePrune = AtomicInteger(0)
    private val lastEmergencyPruneMonoMs = AtomicLong(Long.MIN_VALUE)
    private val diskWriteHealthy = AtomicBoolean(true)
    private val diskWriteBackoffUntilMonoMs = AtomicLong(0L)

    /** Returns true when disk cache storage is mounted & writable (auto-recovers after cooldown if free space returns). */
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
    }

    fun init() { diskWriteHealthy.set(true); diskWriteBackoffUntilMonoMs.set(0L); installRootState(resolveWritableCacheDir()) }

    internal fun initForTesting(dir: File, isExternal: Boolean) {
        diskWriteHealthy.set(true); diskWriteBackoffUntilMonoMs.set(0L)
        installRootState(CacheRootState(dir, isExternal, AtomicBoolean(true), AtomicInteger(0)))
    }

    fun close() {
        closed = true
        val exec = synchronized(pruneExecutorLock) { ownedPruneExecutor.also { ownedPruneExecutor = null } }
        runCatching { exec?.shutdownNow() }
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
            val z = child.name.toIntOrNull() ?: continue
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
        if ((state.indexedZoomDirs.get() and zBit) != 0 || state.indexOverflowed.get()) return
        val genBefore = state.indexResetGen.get()
        if (!isRootSafe(state)) return
        val zDir = File(state.dir, z.toString())
        if (isSymbolicLinkSafe(zDir)) return
        val xNames = runCatching { zDir.list() }.getOrNull() ?: return
        val found = ArrayList<Long>(64)
        var overflowed = false
        for (xName in xNames) {
            val x = xName.toIntOrNull() ?: continue
            if (!DataTileGuards.isValidTileCoord(z, x, 0)) continue
            val xDir = File(zDir, xName)
            if (isSymbolicLinkSafe(xDir)) continue
            val yNames = runCatching { xDir.list() }.getOrNull() ?: continue
            for (yName in yNames) {
                if (!yName.endsWith(".png")) continue
                val y = yName.substring(0, yName.length - 4).toIntOrNull() ?: continue
                if (!DataTileGuards.isValidTileCoord(z, x, y)) continue
                found.add(TileRepository.packTileKey(z, x, y))
                if (found.size >= MAX_INDEXED_KEYS) { overflowed = true; break }
            }
            if (overflowed) break
        }
        synchronized(zoomIndexLock) {
            if (state.indexResetGen.get() != genBefore) return
            if (overflowed || state.cachedKeySizes.size + found.size > MAX_INDEXED_KEYS) {
                state.indexOverflowed.set(true)
            } else {
                for (i in 0 until found.size) state.cachedKeySizes.putIfAbsent(found[i], UNKNOWN_TILE_SIZE)
                state.indexedZoomDirs.set(state.indexedZoomDirs.get() or zBit)
            }
        }
    }

    private fun recordTileWritten(state: CacheRootState, z: Int, x: Int, y: Int, sizeBytes: Int) {
        val packed = TileRepository.packTileKey(z, x, y)
        val prevSize: Int?
        synchronized(zoomIndexLock) {
            markZoomDirPresentLocked(state, z)
            state.writeSeq.incrementAndGet()
            prevSize = if (!state.indexOverflowed.get() && state.cachedKeySizes.size < MAX_INDEXED_KEYS) {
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

    private fun evictIndexedKey(state: CacheRootState, packed: Long, deletedSize: Long = -1L) {
        val prev = state.cachedKeySizes.remove(packed)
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
        if (!DataTileGuards.isValidTileCoord(z, x, y)) return null
        val state = rootState ?: return null
        val zBit = 1 shl z
        if ((state.presentZoomDirs.get() and zBit) == 0) return null
        val packed = TileRepository.packTileKey(z, x, y)
        if (!state.indexOverflowed.get()) {
            if ((state.indexedZoomDirs.get() and zBit) == 0) ensureZoomKeysIndexed(state, z)
            if (!state.indexOverflowed.get() && (state.indexedZoomDirs.get() and zBit) != 0 && !state.cachedKeySizes.containsKey(packed)) {
                return null
            }
        }
        if (!isRootSafe(state)) return null
        val zDir = File(state.dir, z.toString())
        if (isSymbolicLinkSafe(zDir)) return null
        val xDir = File(zDir, x.toString())
        if (isSymbolicLinkSafe(xDir)) return null
        val file = File(xDir, "$y.png")
        return try {
            val attrs = readAttributesNoFollow(file) ?: run { evictIndexedKey(state, packed); return null }
            if (!attrs.isRegularFile || attrs.isSymbolicLink) return null
            val expectedLen = attrs.size()
            if (expectedLen !in 1L..TileValidation.MAX_PNG_BYTES.toLong()) return null
            readExactOrBounded(file, expectedLen.toInt())
        } catch (_: Exception) {
            null
        }
    }

    fun deleteCorrupt(z: Int, x: Int, y: Int): Boolean {
        if (!DataTileGuards.isValidTileCoord(z, x, y)) return false
        val state = rootState ?: return false
        val packed = TileRepository.packTileKey(z, x, y)
        if (!isRootSafe(state)) return false
        val zDir = File(state.dir, z.toString())
        if (isSymbolicLinkSafe(zDir)) return false
        val xDir = File(zDir, x.toString())
        if (isSymbolicLinkSafe(xDir)) return false
        val file = File(xDir, "$y.png")
        return try {
            val attrs = readAttributesNoFollow(file) ?: run { evictIndexedKey(state, packed); return false }
            if (!attrs.isRegularFile || attrs.isSymbolicLink) return false
            val deleted = file.delete()
            if (deleted) evictIndexedKey(state, packed, attrs.size().coerceAtLeast(0L))
            deleted
        } catch (_: Exception) {
            false
        }
    }

    fun writeAtomic(z: Int, x: Int, y: Int, bytes: ByteArray): Boolean {
        if (!DataTileGuards.isValidTileCoord(z, x, y) || bytes.isEmpty() || bytes.size > TileValidation.MAX_PNG_BYTES) return false
        val state = rootState ?: run { markDiskWriteUnhealthy(); return false }
        if (!isRootSafe(state) || !ensureFreeSpaceForWrite(state)) { markDiskWriteUnhealthy(); return false }
        val zDir = File(state.dir, z.toString())
        val xDir = File(zDir, x.toString())
        if (isSymbolicLinkSafe(zDir) || isSymbolicLinkSafe(xDir)) { markDiskWriteUnhealthy(); return false }
        val ok = writeTileToSafeDir(state, z, x, y, zDir, xDir, File(xDir, "$y.png"), DataFileSecurity.uniqueTempFile(xDir, "$y.png"), bytes)
        if (ok) diskWriteHealthy.set(true) else markDiskWriteUnhealthy()
        return ok
    }

    private fun ensureFreeSpaceForWrite(state: CacheRootState): Boolean {
        var usable = usableSpaceProvider(state.dir)
        if (usable >= minFreeDiskBytes) return true
        maybeRunEmergencyPrune(state, minFreeDiskBytes - usable)
        usable = usableSpaceProvider(state.dir)
        return usable >= minFreeDiskBytes
    }

    private fun writeTileToSafeDir(
        state: CacheRootState, z: Int, x: Int, y: Int, zDir: File, xDir: File, target: File, tmp: File, bytes: ByteArray
    ): Boolean {
        var tmpCreated = false
        return try {
            if (!ensureSafeSubdir(zDir) || !ensureSafeSubdir(xDir)) return false
            markZoomDirPresent(state, z)
            if (!state.noMediaEnsured.get() && ensureNoMediaForDir(state.dir, state.isExternal)) state.noMediaEnsured.set(true)
            if (isUnsafeExistingTarget(target)) return false
            writeTempBytesNoFollow(tmp, bytes) { tmpCreated = true }
            if (isUnsafeExistingTarget(target) || !renameTileSafely(tmp, target)) return false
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

    private fun maybeTriggerBudgetPrune(state: CacheRootState) {
        val capBytes = maxCacheBytes.coerceAtLeast(0L)
        val bytes = state.approxBytes.get()
        val count = state.approxFileCount.get()
        val hardCapBytes = saturatingAddBytes(capBytes, maxOf(capBytes / 4L, 4_096L))
        val hardCapCount = maxPruneScanFiles + maxOf(maxPruneScanFiles / 4, 32)
        if ((bytes >= 0L && bytes > hardCapBytes) || (count >= 0 && count >= hardCapCount)) {
            runPruneLocked(state, minReclaimBytes = 0L)
            return
        }
        if ((bytes >= 0L && bytes > capBytes) || (count >= 0 && count >= maxPruneScanFiles)) {
            scheduleSingleFlightAsyncPrune(state)
            return
        }
        if (bytes < 0L && writesSincePrune.incrementAndGet() % DISK_PRUNE_EVERY_N_WRITES == 0) {
            scheduleSingleFlightAsyncPrune(state)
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

    fun pruneIfNeeded() {
        val state = rootState ?: return
        if (!isRootSafe(state)) return
        runPruneLocked(state, minReclaimBytes = 0L)
    }

    private fun runPruneLocked(state: CacheRootState, minReclaimBytes: Long) {
        synchronized(pruneLock) {
            if (!isRootSafe(state)) return
            val seqBefore = state.writeSeq.get()
            val retentionFloor = if (maxCacheBytes >= MIN_RETENTION_ENFORCEMENT_CAP_BYTES) MIN_TILE_RETENTION_MS else 0L
            val summary = pruneDirectoryWithSummary(
                root = state.dir,
                maxBytes = maxCacheBytes.coerceAtLeast(0L),
                maxScanFiles = maxPruneScanFiles,
                minReclaimBytes = minReclaimBytes,
                minRetentionMs = retentionFloor
            )
            val scanned = scanZoomDirs(state.dir)
            synchronized(zoomIndexLock) {
                state.indexResetGen.incrementAndGet()
                if (state.writeSeq.get() == seqBefore) {
                    state.presentZoomDirs.set(scanned)
                    state.cachedKeySizes.clear()
                    if (summary.survivingKeys.size <= MAX_INDEXED_KEYS && !summary.scanTruncated) {
                        state.cachedKeySizes.putAll(summary.survivingKeys)
                        state.indexOverflowed.set(false)
                        state.indexedZoomDirs.set(ALL_ZOOMS_MASK)
                    } else {
                        state.indexOverflowed.set(true)
                        state.indexedZoomDirs.set(0)
                    }
                } else {
                    state.presentZoomDirs.set(scanned or state.presentZoomDirs.get())
                    for (evictedKey in summary.evictedKeys) state.cachedKeySizes.remove(evictedKey)
                    state.indexedZoomDirs.set(ALL_ZOOMS_MASK and scanned.inv())
                }
                state.approxBytes.set(summary.remainingBytes)
                state.approxFileCount.set(summary.remainingCount)
            }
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
        val probe = File(dir, ".probe")
        if (isSymbolicLinkSafe(probe)) throw IOException("Symlinked cache probe")
        var probeOpened = false
        try {
            FileChannel.open(probe.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { ch ->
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
        private const val DISK_PRUNE_EVERY_N_WRITES = 50
        private const val MAX_PRUNE_DEPTH = 3 // matches {z}/{x}/{y}.png
        internal const val MAX_PRUNE_SCAN_FILES = 25_000
        private const val MAX_INDEXED_KEYS = 65_536
        private const val ALL_ZOOMS_MASK = (1 shl 23) - 1
        private const val UNKNOWN_BYTES = -1L
        private const val UNKNOWN_COUNT = -1
        private const val UNKNOWN_TILE_SIZE = -1
        internal const val DEFAULT_STALE_TMP_AGE_MS = 60_000L
        internal const val FUTURE_TMP_SKEW_MS = 300_000L
        private const val NOMEDIA_FILENAME = ".nomedia"
        private val PROBE_BYTES = byteArrayOf('o'.code.toByte(), 'k'.code.toByte())

        internal fun saturatingAddBytes(a: Long, b: Long): Long {
            val safeA = a.coerceAtLeast(0L); val safeB = b.coerceAtLeast(0L)
            return if (safeB > Long.MAX_VALUE - safeA) Long.MAX_VALUE else safeA + safeB
        }

        internal fun computePruneTargetBytes(maxBytes: Long): Long =
            (maxBytes / 100L) * 85L + ((maxBytes % 100L) * 85L) / 100L

        internal fun isSymbolicLinkSafe(file: File): Boolean =
            runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

        private fun readAttributesNoFollow(file: File): BasicFileAttributes? =
            runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()

        private fun ensureSafeSubdir(dir: File): Boolean {
            if (isSymbolicLinkSafe(dir)) return false
            readAttributesNoFollow(dir)?.let { return it.isDirectory && !it.isSymbolicLink }
            if (!dir.mkdirs() && !dir.exists()) return false
            val created = readAttributesNoFollow(dir)
            return created != null && created.isDirectory && !created.isSymbolicLink
        }

        private class PruneScanResult(
            val entries: ArrayList<CachedTileMeta>, val totalBytes: Long,
            val totalOverflowed: Boolean, val reapedTmpCount: Int, val scanTruncated: Boolean
        )

        private class PruneSummary(
            val totalRemoved: Int, val remainingBytes: Long, val remainingCount: Int,
            val survivingKeys: HashMap<Long, Int>, val evictedKeys: ArrayList<Long>, val scanTruncated: Boolean
        )

        private fun parsePackedTileKey(root: File, file: File): Long {
            val yName = file.name
            if (!yName.endsWith(".png")) return -1L
            val y = yName.substring(0, yName.length - 4).toIntOrNull() ?: return -1L
            val xDir = file.parentFile ?: return -1L
            val zDir = xDir.parentFile ?: return -1L
            if (zDir.parentFile != root) return -1L
            val x = xDir.name.toIntOrNull() ?: return -1L
            val z = zDir.name.toIntOrNull() ?: return -1L
            return if (DataTileGuards.isValidTileCoord(z, x, y)) TileRepository.packTileKey(z, x, y) else -1L
        }

        internal fun pruneDirectory(
            root: File, maxBytes: Long = MAX_DISK_CACHE_BYTES, maxScanFiles: Int = MAX_PRUNE_SCAN_FILES,
            staleTmpAgeMs: Long = DEFAULT_STALE_TMP_AGE_MS, nowEpochMs: Long = System.currentTimeMillis(),
            minReclaimBytes: Long = 0L, minRetentionMs: Long = MIN_TILE_RETENTION_MS
        ): Int = pruneDirectoryWithSummary(root, maxBytes, maxScanFiles, staleTmpAgeMs, nowEpochMs, minReclaimBytes, minRetentionMs).totalRemoved

        private fun pruneDirectoryWithSummary(
            root: File, maxBytes: Long = MAX_DISK_CACHE_BYTES, maxScanFiles: Int = MAX_PRUNE_SCAN_FILES,
            staleTmpAgeMs: Long = DEFAULT_STALE_TMP_AGE_MS, nowEpochMs: Long = System.currentTimeMillis(),
            minReclaimBytes: Long = 0L, minRetentionMs: Long = MIN_TILE_RETENTION_MS
        ): PruneSummary {
            val empty = PruneSummary(0, 0L, 0, HashMap(0), ArrayList(0), false)
            val rootAttrs = readAttributesNoFollow(root)
            if (rootAttrs == null || !rootAttrs.isDirectory || rootAttrs.isSymbolicLink || maxBytes < 0L || maxScanFiles <= 0) return empty
            return try {
                val touchedParents = HashSet<File>()
                val staleTmpCutoff = nowEpochMs - staleTmpAgeMs.coerceAtLeast(0L)
                val futureTmpThreshold = if (nowEpochMs > Long.MAX_VALUE - FUTURE_TMP_SKEW_MS) Long.MAX_VALUE else nowEpochMs + FUTURE_TMP_SKEW_MS
                val scan = scanCacheDirectory(root, maxScanFiles, staleTmpCutoff, futureTmpThreshold, touchedParents)
                val evictedKeys = ArrayList<Long>()
                val evicted = evictExcessEntries(scan, maxBytes, maxScanFiles, minReclaimBytes, nowEpochMs, minRetentionMs, touchedParents, evictedKeys)
                cleanupTouchedParents(touchedParents, root)
                val surviving = HashMap<Long, Int>((scan.entries.size - evicted).coerceAtLeast(0))
                var remBytes = 0L; var remCount = 0
                for (entry in scan.entries) {
                    if (entry.evicted) continue
                    remBytes = saturatingAddBytes(remBytes, entry.length)
                    remCount++
                    if (entry.packedKey != -1L) surviving[entry.packedKey] = entry.length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                PruneSummary(scan.reapedTmpCount + evicted, remBytes, remCount, surviving, evictedKeys, scan.scanTruncated)
            } catch (_: Exception) {
                empty
            }
        }

        private fun scanCacheDirectory(
            root: File, maxScanFiles: Int, staleTmpCutoff: Long, futureTmpThreshold: Long, touchedParents: HashSet<File>
        ): PruneScanResult {
            val entries = ArrayList<CachedTileMeta>()
            var totalBytes = 0L; var totalOverflowed = false; var visited = 0L; var reapedTmp = 0; var truncated = false
            val maxVisited = (maxScanFiles.toLong() * 4L).coerceAtLeast(1_000L)
            val walk = root.walkTopDown().maxDepth(MAX_PRUNE_DEPTH).onEnter { dir -> dir == root || !isSymbolicLinkSafe(dir) }
            for (f in walk) {
                if (++visited > maxVisited) { truncated = true; break }
                if (f == root) continue
                val name = f.name
                if (name.endsWith(".tmp")) {
                    if (maybeReapStaleTemp(f, staleTmpCutoff, futureTmpThreshold, touchedParents)) reapedTmp++
                    continue
                }
                if (!name.endsWith(".png")) continue
                val attrs = readAttributesNoFollow(f) ?: continue
                if (attrs.isSymbolicLink || !attrs.isRegularFile) continue
                val len = attrs.size().coerceAtLeast(0L)
                entries.add(CachedTileMeta(f, len, attrs.lastModifiedTime().toMillis(), parsePackedTileKey(root, f)))
                if (len > Long.MAX_VALUE - totalBytes) { totalBytes = Long.MAX_VALUE; totalOverflowed = true } else totalBytes += len
                if (entries.size >= maxScanFiles) { truncated = true; break }
            }
            return PruneScanResult(entries, totalBytes, totalOverflowed, reapedTmp, truncated)
        }

        private fun maybeReapStaleTemp(file: File, staleTmpCutoff: Long, futureTmpThreshold: Long, touchedParents: HashSet<File>): Boolean {
            val attrs = readAttributesNoFollow(file) ?: return false
            val mtime = attrs.lastModifiedTime().toMillis()
            if (attrs.isSymbolicLink || !attrs.isRegularFile) return false
            if (mtime > staleTmpCutoff && mtime <= futureTmpThreshold) return false
            return deleteCacheFileIfSafe(file, touchedParents)
        }

        private fun deleteCacheFileIfSafe(file: File, touchedParents: HashSet<File>): Boolean {
            val parent = file.parentFile
            if ((parent != null && isSymbolicLinkSafe(parent)) || isSymbolicLinkSafe(file) || !file.delete()) return false
            parent?.let { touchedParents.add(it) }
            return true
        }

        private fun evictExcessEntries(
            scan: PruneScanResult, maxBytes: Long, maxScanFiles: Int, minReclaimBytes: Long,
            nowEpochMs: Long, minRetentionMs: Long,
            touchedParents: HashSet<File>, evictedKeys: ArrayList<Long>
        ): Int {
            val entries = scan.entries
            val capReached = entries.size >= maxScanFiles
            val overBytes = scan.totalBytes > maxBytes
            val needsReclaim = minReclaimBytes > 0L
            if (!overBytes && !capReached && !needsReclaim) return 0
            entries.sortBy { it.lastModified }
            val targetBytes = computePruneTargetBytes(maxBytes)
            val targetCount = if (capReached) ((maxScanFiles.toLong() * 85L) / 100L).toInt() else Int.MAX_VALUE
            var totalBytes = scan.totalBytes; var totalOverflowed = scan.totalOverflowed
            var remainingCount = entries.size; var reclaimedBytes = 0L; var evicted = 0
            val protectFresh = !needsReclaim && minRetentionMs > 0L
            for (idx in entries.indices) {
                val done = (!overBytes || totalBytes <= targetBytes) &&
                    (!capReached || remainingCount <= targetCount) &&
                    (!needsReclaim || reclaimedBytes >= minReclaimBytes)
                if (done) break
                val entry = entries[idx]
                if (protectFresh && nowEpochMs >= entry.lastModified && (nowEpochMs - entry.lastModified) < minRetentionMs) {
                    continue
                }
                if (!deleteCacheFileIfSafe(entry.file, touchedParents)) continue
                entry.evicted = true
                if (entry.packedKey != -1L) evictedKeys.add(entry.packedKey)
                evicted++; remainingCount--
                reclaimedBytes = saturatingAddBytes(reclaimedBytes, entry.length)
                if (totalOverflowed) {
                    val recomputed = recomputeRemainingBytes(entries, idx + 1)
                    totalBytes = recomputed.first; totalOverflowed = recomputed.second
                } else {
                    totalBytes = (totalBytes - entry.length).coerceAtLeast(0L)
                }
            }
            return evicted
        }

        private fun recomputeRemainingBytes(entries: List<CachedTileMeta>, startIdx: Int): Pair<Long, Boolean> {
            var sum = 0L
            for (j in startIdx until entries.size) {
                val remLen = entries[j].length
                if (remLen > Long.MAX_VALUE - sum) return Long.MAX_VALUE to true
                sum += remLen
            }
            return sum to false
        }

        private fun cleanupTouchedParents(touchedParents: Set<File>, root: File) {
            for (dir in touchedParents) {
                removeIfEmpty(dir, root)
                dir.parentFile?.let { removeIfEmpty(it, root) }
            }
        }

        private fun removeIfEmpty(dir: File, stopAt: File) {
            if (dir == stopAt || isSymbolicLinkSafe(dir) || !dir.isDirectory) return
            val children = dir.list()
            if (children != null && children.isEmpty()) runCatching { dir.delete() }
        }

        internal fun ensureNoMediaMarker(dir: File): NoMediaEnsureResult = try {
            if (!ensureSafeSubdir(dir)) NoMediaEnsureResult.FAILED else {
                val marker = File(dir, NOMEDIA_FILENAME)
                val existing = readAttributesNoFollow(marker)
                if (existing != null) {
                    if (existing.isRegularFile && !existing.isSymbolicLink) NoMediaEnsureResult.ALREADY_PRESENT else NoMediaEnsureResult.FAILED
                } else try {
                    Files.newByteChannel(marker.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).close()
                    NoMediaEnsureResult.CREATED_NOW
                } catch (_: FileAlreadyExistsException) {
                    val attrs = readAttributesNoFollow(marker)
                    if (attrs != null && attrs.isRegularFile && !attrs.isSymbolicLink) NoMediaEnsureResult.ALREADY_PRESENT else NoMediaEnsureResult.FAILED
                }
            }
        } catch (_: Exception) {
            NoMediaEnsureResult.FAILED
        }

        internal fun buildMediaStoreDescendantLikePattern(dirPath: String): String? {
            val trimmed = dirPath.trimEnd('/', '\\')
            if (trimmed.isEmpty()) return null
            val escaped = buildString(trimmed.length + 4) {
                for (ch in trimmed) {
                    if (ch == '\\' || ch == '%' || ch == '_') append('\\')
                    append(ch)
                }
            }
            return "$escaped/%"
        }
    }
}
