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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private class CachedTileMeta(
    val file: File,
    val length: Long,
    val lastModified: Long
)

private class CacheRootState(
    val dir: File,
    val isExternal: Boolean,
    val noMediaEnsured: AtomicBoolean,
    val presentZoomDirs: AtomicInteger
)

internal enum class NoMediaEnsureResult {
    FAILED,
    ALREADY_PRESENT,
    CREATED_NOW
}

/**
 * Persistent `/sdcard/hulauncher/cache/{z}/{x}/{y}.png` (app-cache fallback) tile cache:
 * - Single-syscall NOFOLLOW_LINKS symlink protection on root, subdirs, tiles, `.probe`, and `.nomedia`
 * - Exact-size bounded read avoiding `ByteArrayOutputStream` double-allocation on every tile
 * - Free-space guard (`MIN_FREE_DISK_BYTES = 32 MiB`) and unique per-call `CREATE_NEW` `.tmp` rename
 * - Automatic `.nomedia` creation + one-time `MediaStore` media_type hide on upgrade (non-destructive)
 * - 256 MiB LRU prune + stale `*.tmp` reaper on init and every 50 writes, cleaning empty `$z/$x` dirs
 */
internal class TileDiskCache(
    private val appContext: Context,
    private val nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val usableSpaceProvider: (File) -> Long = { it.usableSpace },
    private val minFreeDiskBytes: Long = MIN_FREE_DISK_BYTES,
    private val maxPruneScanFiles: Int = MAX_PRUNE_SCAN_FILES
) {
    @Volatile
    private var rootState: CacheRootState? = null
    private val zoomIndexLock = Any()
    private val writesSincePrune = AtomicInteger(0)
    private val lastEmergencyPruneMonoMs = AtomicLong(Long.MIN_VALUE)

    fun init() {
        installRootState(resolveWritableCacheDir())
    }

    internal fun initForTesting(dir: File, isExternal: Boolean) {
        installRootState(
            CacheRootState(
                dir = dir,
                isExternal = isExternal,
                noMediaEnsured = AtomicBoolean(true),
                presentZoomDirs = AtomicInteger(0)
            )
        )
    }

    private fun installRootState(candidate: CacheRootState) {
        synchronized(zoomIndexLock) {
            val prev = rootState
            val scanned = scanZoomDirs(candidate.dir)
            if (prev != null && prev.isExternal == candidate.isExternal && isSameDir(prev.dir, candidate.dir)) {
                prev.presentZoomDirs.set(scanned or prev.presentZoomDirs.get())
                if (candidate.noMediaEnsured.get()) {
                    prev.noMediaEnsured.set(true)
                }
            } else {
                candidate.presentZoomDirs.set(scanned)
                rootState = candidate
            }
        }
    }

    private fun isSameDir(a: File, b: File): Boolean {
        if (a == b) return true
        return runCatching { a.toPath().toAbsolutePath().normalize() == b.toPath().toAbsolutePath().normalize() }
            .getOrDefault(false)
    }

    internal fun rescanZoomIndex() {
        val state = rootState ?: return
        refreshZoomIndex(state)
    }

    internal fun presentZoomMaskForTest(): Int = rootState?.presentZoomDirs?.get() ?: 0

    private fun scanZoomDirs(root: File): Int {
        if (isSymbolicLinkSafe(root)) return 0
        val children = runCatching { root.listFiles() }.getOrNull() ?: return 0
        var mask = 0
        for (child in children) {
            val z = child.name.toIntOrNull() ?: continue
            if (z in 0..22 && !isSymbolicLinkSafe(child) && child.isDirectory) {
                mask = mask or (1 shl z)
            }
        }
        return mask
    }

    private fun refreshZoomIndex(state: CacheRootState) {
        synchronized(zoomIndexLock) {
            state.presentZoomDirs.set(scanZoomDirs(state.dir))
        }
    }

    private fun markZoomDirPresent(state: CacheRootState, z: Int) {
        val bit = 1 shl z
        synchronized(zoomIndexLock) {
            state.presentZoomDirs.set(state.presentZoomDirs.get() or bit)
            val current = rootState
            if (current != null && current !== state && isSameDir(current.dir, state.dir)) {
                current.presentZoomDirs.set(current.presentZoomDirs.get() or bit)
            }
        }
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
        if ((state.presentZoomDirs.get() and (1 shl z)) == 0) return null
        if (!isRootSafe(state)) return null
        val root = state.dir
        val zDir = File(root, z.toString())
        if (isSymbolicLinkSafe(zDir)) return null
        val xDir = File(zDir, x.toString())
        if (isSymbolicLinkSafe(xDir)) return null
        val file = File(xDir, "$y.png")
        return try {
            val attrs = readAttributesNoFollow(file) ?: return null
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
        if (!isRootSafe(state)) return false
        val zDir = File(state.dir, z.toString())
        if (isSymbolicLinkSafe(zDir)) return false
        val xDir = File(zDir, x.toString())
        if (isSymbolicLinkSafe(xDir)) return false
        val file = File(xDir, "$y.png")
        return try {
            val attrs = readAttributesNoFollow(file) ?: return false
            if (!attrs.isRegularFile || attrs.isSymbolicLink) return false
            file.delete()
        } catch (_: Exception) {
            false
        }
    }

    fun writeAtomic(z: Int, x: Int, y: Int, bytes: ByteArray): Boolean {
        if (!DataTileGuards.isValidTileCoord(z, x, y) || bytes.isEmpty() || bytes.size > TileValidation.MAX_PNG_BYTES) {
            return false
        }
        val state = rootState ?: return false
        if (!isRootSafe(state) || !ensureFreeSpaceForWrite(state)) return false
        val zDir = File(state.dir, z.toString())
        val xDir = File(zDir, x.toString())
        if (isSymbolicLinkSafe(zDir) || isSymbolicLinkSafe(xDir)) return false
        return writeTileToSafeDir(state, z, zDir, xDir, File(xDir, "$y.png"), DataFileSecurity.uniqueTempFile(xDir, "$y.png"), bytes)
    }

    private fun ensureFreeSpaceForWrite(state: CacheRootState): Boolean {
        var usable = usableSpaceProvider(state.dir)
        if (usable >= minFreeDiskBytes) return true
        maybeRunEmergencyPrune(state, minFreeDiskBytes - usable)
        usable = usableSpaceProvider(state.dir)
        return usable >= minFreeDiskBytes
    }

    private fun writeTileToSafeDir(
        state: CacheRootState, z: Int, zDir: File, xDir: File, target: File, tmp: File, bytes: ByteArray
    ): Boolean {
        var tmpCreated = false
        return try {
            if (!ensureSafeSubdir(zDir) || !ensureSafeSubdir(xDir)) return false
            markZoomDirPresent(state, z)
            if (!state.noMediaEnsured.get() && ensureNoMediaForDir(state.dir, state.isExternal)) {
                state.noMediaEnsured.set(true)
            }
            if (isUnsafeExistingTarget(target)) return false
            writeTempBytesNoFollow(tmp, bytes) { tmpCreated = true }
            if (isUnsafeExistingTarget(target) || !renameTileSafely(tmp, target)) return false
            tmpCreated = false
            markZoomDirPresent(state, z)
            if (writesSincePrune.incrementAndGet() % DISK_PRUNE_EVERY_N_WRITES == 0) pruneIfNeeded()
            true
        } catch (_: Exception) {
            false
        } finally {
            if (tmpCreated && !isSymbolicLinkSafe(tmp)) runCatching { tmp.delete() }
        }
    }

    private fun isUnsafeExistingTarget(target: File): Boolean {
        val attrs = readAttributesNoFollow(target) ?: return false
        return attrs.isSymbolicLink || !attrs.isRegularFile
    }

    private fun writeTempBytesNoFollow(tmp: File, bytes: ByteArray, onCreated: () -> Unit) {
        FileChannel.open(
            tmp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
        ).use { ch ->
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
        pruneDirectory(
            root = state.dir,
            maxBytes = MAX_DISK_CACHE_BYTES,
            maxScanFiles = maxPruneScanFiles,
            minReclaimBytes = deficitBytes.coerceAtLeast(1L)
        )
        refreshZoomIndex(state)
    }

    fun pruneIfNeeded() {
        val state = rootState ?: return
        if (!isRootSafe(state)) return
        pruneDirectory(state.dir, MAX_DISK_CACHE_BYTES, maxPruneScanFiles)
        refreshZoomIndex(state)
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
            // If file grew concurrently beyond expectedLen, read remainder bounded to avoid truncation
            if (offset == expectedLen) {
                val extra = stream.read()
                if (extra < 0) return buf
                if (expectedLen >= TileValidation.MAX_PNG_BYTES) return null
                val out = ByteArrayOutputStream(expectedLen + 4_096)
                out.write(buf)
                out.write(extra)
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
        val preferred = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
            ?.let { File(it, "hulauncher/cache") }
        preferred?.let { tryResolveExternalCacheDir(it) }?.let { return it }
        val fallback = File(appContext.cacheDir, "map_tiles")
        ensureSafeSubdir(fallback)
        val ensured = ensureNoMediaForDir(fallback, isExternalSharedStorage = false)
        return CacheRootState(
            dir = fallback,
            isExternal = false,
            noMediaEnsured = AtomicBoolean(ensured),
            presentZoomDirs = AtomicInteger(0)
        )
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
        CacheRootState(
            dir = preferred,
            isExternal = true,
            noMediaEnsured = AtomicBoolean(cacheRes != NoMediaEnsureResult.FAILED),
            presentZoomDirs = AtomicInteger(0)
        )
    }.getOrNull()

    private fun probeDirectoryWritable(dir: File) {
        val probe = File(dir, ".probe")
        if (isSymbolicLinkSafe(probe)) throw IOException("Symlinked cache probe")
        var probeOpened = false
        try {
            FileChannel.open(
                probe.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS
            ).use { ch ->
                probeOpened = true
                ch.write(ByteBuffer.wrap(PROBE_BYTES))
            }
        } finally {
            if (probeOpened && !isSymbolicLinkSafe(probe)) runCatching { probe.delete() }
        }
    }

    private fun ensureNoMediaForDir(dir: File, isExternalSharedStorage: Boolean): Boolean {
        val result = ensureNoMediaMarker(dir)
        if (result == NoMediaEnsureResult.CREATED_NOW && isExternalSharedStorage) {
            hideExistingMediaStoreEntries(dir)
        }
        return result != NoMediaEnsureResult.FAILED
    }

    /**
     * When `.nomedia` is newly created on an existing head unit that already cached OSM tiles,
     * hides pre-existing `MediaStore` rows inside [dir] by updating `media_type = MEDIA_TYPE_NONE`
     * (NEVER `delete()`, which on Android 9 unlinks the physical `.png` files on disk) and
     * notifies `MediaScannerConnection` so Gallery albums disappear immediately without a reboot.
     */
    private fun hideExistingMediaStoreEntries(dir: File) {
        if (isSymbolicLinkSafe(dir)) return
        runCatching {
            val canonicalDir = runCatching { dir.canonicalFile }.getOrDefault(dir)
            val likePattern = buildMediaStoreDescendantLikePattern(canonicalDir.absolutePath)
            if (likePattern != null) {
                val values = ContentValues(1).apply {
                    put(MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.Files.FileColumns.MEDIA_TYPE_NONE)
                }
                @Suppress("DEPRECATION")
                val selection = "${MediaStore.MediaColumns.DATA} LIKE ? ESCAPE '\\' AND " +
                    "${MediaStore.Files.FileColumns.MEDIA_TYPE} != ${MediaStore.Files.FileColumns.MEDIA_TYPE_NONE}"
                appContext.contentResolver.update(
                    MediaStore.Files.getContentUri("external"),
                    values,
                    selection,
                    arrayOf(likePattern)
                )
            }
            val markerPath = File(canonicalDir, NOMEDIA_FILENAME).absolutePath
            MediaScannerConnection.scanFile(appContext, arrayOf(markerPath), null, null)
        }
    }

    companion object {
        private const val MAX_DISK_CACHE_BYTES = 256L * 1024L * 1024L
        private const val MIN_FREE_DISK_BYTES = 32L * 1024L * 1024L
        internal const val EMERGENCY_PRUNE_COOLDOWN_MS = 30_000L
        private const val DISK_PRUNE_EVERY_N_WRITES = 50
        private const val MAX_PRUNE_DEPTH = 3 // matches {z}/{x}/{y}.png
        internal const val MAX_PRUNE_SCAN_FILES = 25_000
        internal const val DEFAULT_STALE_TMP_AGE_MS = 60_000L
        internal const val FUTURE_TMP_SKEW_MS = 300_000L
        private const val NOMEDIA_FILENAME = ".nomedia"
        private val PROBE_BYTES = byteArrayOf('o'.code.toByte(), 'k'.code.toByte())

        internal fun saturatingAddBytes(a: Long, b: Long): Long {
            val safeA = a.coerceAtLeast(0L)
            val safeB = b.coerceAtLeast(0L)
            return if (safeB > Long.MAX_VALUE - safeA) Long.MAX_VALUE else safeA + safeB
        }

        internal fun computePruneTargetBytes(maxBytes: Long): Long =
            (maxBytes / 100L) * 85L + ((maxBytes % 100L) * 85L) / 100L

        internal fun isSymbolicLinkSafe(file: File): Boolean =
            runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

        private fun readAttributesNoFollow(file: File): BasicFileAttributes? =
            runCatching {
                Files.readAttributes(
                    file.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS
                )
            }.getOrNull()

        private fun ensureSafeSubdir(dir: File): Boolean {
            if (isSymbolicLinkSafe(dir)) return false
            val existing = readAttributesNoFollow(dir)
            if (existing != null) {
                return existing.isDirectory && !existing.isSymbolicLink
            }
            if (!dir.mkdirs() && !dir.exists()) return false
            val created = readAttributesNoFollow(dir)
            return created != null && created.isDirectory && !created.isSymbolicLink
        }

        private class PruneScanResult(
            val entries: ArrayList<CachedTileMeta>,
            val totalBytes: Long,
            val totalOverflowed: Boolean,
            val reapedTmpCount: Int
        )

        /**
         * Bounded LRU prune over `{z}/{x}/{y}.png` (maxDepth=3) plus stale `*.tmp` reaper,
         * rejecting symlinked roots/dirs/files and capping scanned entries against `/sdcard` DoS.
         */
        internal fun pruneDirectory(
            root: File,
            maxBytes: Long = MAX_DISK_CACHE_BYTES,
            maxScanFiles: Int = MAX_PRUNE_SCAN_FILES,
            staleTmpAgeMs: Long = DEFAULT_STALE_TMP_AGE_MS,
            nowEpochMs: Long = System.currentTimeMillis(),
            minReclaimBytes: Long = 0L
        ): Int {
            val rootAttrs = readAttributesNoFollow(root)
            if (rootAttrs == null || !rootAttrs.isDirectory || rootAttrs.isSymbolicLink || maxBytes < 0L || maxScanFiles <= 0) {
                return 0
            }
            return try {
                val touchedParents = HashSet<File>()
                val staleTmpCutoff = nowEpochMs - staleTmpAgeMs.coerceAtLeast(0L)
                val futureTmpThreshold = if (nowEpochMs > Long.MAX_VALUE - FUTURE_TMP_SKEW_MS) {
                    Long.MAX_VALUE
                } else nowEpochMs + FUTURE_TMP_SKEW_MS
                val scan = scanCacheDirectory(root, maxScanFiles, staleTmpCutoff, futureTmpThreshold, touchedParents)
                val evicted = evictExcessEntries(scan, maxBytes, maxScanFiles, minReclaimBytes, touchedParents)
                cleanupTouchedParents(touchedParents, root)
                scan.reapedTmpCount + evicted
            } catch (_: Exception) {
                0
            }
        }

        private fun scanCacheDirectory(
            root: File, maxScanFiles: Int, staleTmpCutoff: Long, futureTmpThreshold: Long, touchedParents: HashSet<File>
        ): PruneScanResult {
            val entries = ArrayList<CachedTileMeta>()
            var totalBytes = 0L
            var totalOverflowed = false
            var visited = 0L
            var reapedTmp = 0
            val maxVisited = (maxScanFiles.toLong() * 4L).coerceAtLeast(1_000L)
            val walk = root.walkTopDown().maxDepth(MAX_PRUNE_DEPTH).onEnter { dir -> dir == root || !isSymbolicLinkSafe(dir) }
            for (f in walk) {
                if (++visited > maxVisited) break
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
                entries.add(CachedTileMeta(f, len, attrs.lastModifiedTime().toMillis()))
                if (len > Long.MAX_VALUE - totalBytes) { totalBytes = Long.MAX_VALUE; totalOverflowed = true }
                else totalBytes += len
                if (entries.size >= maxScanFiles) break
            }
            return PruneScanResult(entries, totalBytes, totalOverflowed, reapedTmp)
        }

        private fun maybeReapStaleTemp(
            file: File, staleTmpCutoff: Long, futureTmpThreshold: Long, touchedParents: HashSet<File>
        ): Boolean {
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
            scan: PruneScanResult, maxBytes: Long, maxScanFiles: Int, minReclaimBytes: Long, touchedParents: HashSet<File>
        ): Int {
            val entries = scan.entries
            val capReached = entries.size >= maxScanFiles
            val overBytes = scan.totalBytes > maxBytes
            val needsReclaim = minReclaimBytes > 0L
            if (!overBytes && !capReached && !needsReclaim) return 0
            entries.sortBy { it.lastModified }
            val targetBytes = computePruneTargetBytes(maxBytes)
            val targetCount = if (capReached) (maxScanFiles * 85) / 100 else Int.MAX_VALUE
            var totalBytes = scan.totalBytes
            var totalOverflowed = scan.totalOverflowed
            var remainingCount = entries.size
            var reclaimedBytes = 0L
            var evicted = 0
            for (idx in entries.indices) {
                val done = (!overBytes || totalBytes <= targetBytes) &&
                    (!capReached || remainingCount <= targetCount) &&
                    (!needsReclaim || reclaimedBytes >= minReclaimBytes)
                if (done) break
                val entry = entries[idx]
                if (!deleteCacheFileIfSafe(entry.file, touchedParents)) continue
                evicted++; remainingCount--
                reclaimedBytes = saturatingAddBytes(reclaimedBytes, entry.length)
                if (totalOverflowed) {
                    val recomputed = recomputeRemainingBytes(entries, idx + 1)
                    totalBytes = recomputed.first
                    totalOverflowed = recomputed.second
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
            if (children != null && children.isEmpty()) {
                runCatching { dir.delete() }
            }
        }

        /**
         * Creates an empty `.nomedia` marker file in [dir] so Android MediaScanner / Gallery
         * never indexes cached 256×256 OSM map PNG tiles as user photo albums.
         */
        internal fun ensureNoMediaMarker(dir: File): NoMediaEnsureResult {
            return try {
                if (!ensureSafeSubdir(dir)) return NoMediaEnsureResult.FAILED
                val marker = File(dir, NOMEDIA_FILENAME)
                val existing = readAttributesNoFollow(marker)
                if (existing != null) {
                    return if (existing.isRegularFile && !existing.isSymbolicLink) {
                        NoMediaEnsureResult.ALREADY_PRESENT
                    } else {
                        NoMediaEnsureResult.FAILED
                    }
                }
                try {
                    Files.newByteChannel(
                        marker.toPath(),
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS
                    ).close()
                    NoMediaEnsureResult.CREATED_NOW
                } catch (_: FileAlreadyExistsException) {
                    val attrs = readAttributesNoFollow(marker)
                    if (attrs != null && attrs.isRegularFile && !attrs.isSymbolicLink) {
                        NoMediaEnsureResult.ALREADY_PRESENT
                    } else {
                        NoMediaEnsureResult.FAILED
                    }
                }
            } catch (_: Exception) {
                NoMediaEnsureResult.FAILED
            }
        }

        /**
         * Builds a SQL-escaped `LIKE ... ESCAPE '\'` prefix matching ONLY descendants inside
         * [dirPath] (`"<escaped>/%"`) so sibling files like `/storage/emulated/0/hulauncher_screen.png`
         * are never matched.
         */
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
