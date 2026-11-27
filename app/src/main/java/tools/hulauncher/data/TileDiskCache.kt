package tools.hulauncher.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import tools.hulauncher.domain.TileValidation
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicInteger

private class CachedTileMeta(
    val file: File,
    val length: Long,
    val lastModified: Long
)

internal enum class NoMediaEnsureResult {
    FAILED,
    ALREADY_PRESENT,
    CREATED_NOW
}

/**
 * Persistent `/sdcard/hulauncher/cache/{z}/{x}/{y}.png` (app-cache fallback) tile cache:
 * - Exact-size bounded read avoiding `ByteArrayOutputStream` double-allocation on every tile
 * - Free-space guard (`MIN_FREE_DISK_BYTES = 32 MiB`) before writing
 * - Atomic temp-write + rename
 * - Automatic `.nomedia` creation + one-time `MediaStore` media_type hide on upgrade (non-destructive)
 * - 256 MiB LRU prune on init and every 50 writes, cleaning up empty `$z/$x` subdirectories
 */
internal class TileDiskCache(private val appContext: Context) {
    @Volatile
    private var rootDir: File? = null
    @Volatile
    private var isExternalRoot: Boolean = false
    @Volatile
    private var noMediaEnsured: Boolean = false
    private val writesSincePrune = AtomicInteger(0)

    fun init() {
        val dir = resolveWritableCacheDir()
        rootDir = dir
    }

    fun read(z: Int, x: Int, y: Int): ByteArray? {
        val root = rootDir ?: return null
        val file = File(root, "$z/$x/$y.png")
        if (!file.exists() || !file.isFile) return null
        return try {
            val expectedLen = file.length()
            if (expectedLen in 1L..TileValidation.MAX_PNG_BYTES.toLong()) {
                readExactOrBounded(file, expectedLen.toInt())
            } else if (expectedLen == 0L) {
                FileInputStream(file).use { readStreamBounded(it, TileValidation.MAX_PNG_BYTES) }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun writeAtomic(z: Int, x: Int, y: Int, bytes: ByteArray): Boolean {
        val root = rootDir ?: return false
        if (root.usableSpace < MIN_FREE_DISK_BYTES) return false
        val dir = File(root, "$z/$x")
        val target = File(dir, "$y.png")
        val tmp = File(dir, "$y.png.tmp")
        return try {
            dir.mkdirs()
            if (!noMediaEnsured && ensureNoMediaForDir(root, isExternalRoot)) {
                noMediaEnsured = true
            }
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
            }
            val renamed = tmp.renameTo(target) || run {
                if (target.exists()) target.delete()
                tmp.renameTo(target)
            }
            if (!renamed) {
                tmp.delete()
                false
            } else {
                if (writesSincePrune.incrementAndGet() % DISK_PRUNE_EVERY_N_WRITES == 0) {
                    pruneIfNeeded()
                }
                true
            }
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    fun pruneIfNeeded() {
        val root = rootDir ?: return
        pruneDirectory(root, MAX_DISK_CACHE_BYTES, MAX_PRUNE_SCAN_FILES)
    }

    private fun readExactOrBounded(file: File, expectedLen: Int): ByteArray? {
        FileInputStream(file).use { stream ->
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

    private fun readStreamBounded(stream: FileInputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream(16_384)
        val buf = ByteArray(8_192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    @Suppress("DEPRECATION")
    private fun resolveWritableCacheDir(): File {
        val preferred = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
            ?.let { File(it, "hulauncher/cache") }
        if (preferred != null) {
            try {
                if (preferred.exists() || preferred.mkdirs()) {
                    val probe = File(preferred, ".probe")
                    probe.writeText("ok")
                    probe.delete()
                    val parentDir = preferred.parentFile
                    val parentCreated = parentDir != null && ensureNoMediaMarker(parentDir) == NoMediaEnsureResult.CREATED_NOW
                    val cacheRes = ensureNoMediaMarker(preferred)
                    isExternalRoot = true
                    noMediaEnsured = cacheRes != NoMediaEnsureResult.FAILED
                    if (parentCreated) {
                        hideExistingMediaStoreEntries(parentDir)
                    } else if (cacheRes == NoMediaEnsureResult.CREATED_NOW) {
                        hideExistingMediaStoreEntries(preferred)
                    }
                    return preferred
                }
            } catch (_: Exception) {
            }
        }
        val fallback = File(appContext.cacheDir, "map_tiles")
        fallback.mkdirs()
        isExternalRoot = false
        noMediaEnsured = ensureNoMediaForDir(fallback, isExternalSharedStorage = false)
        return fallback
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
        private const val DISK_PRUNE_EVERY_N_WRITES = 50
        private const val MAX_PRUNE_DEPTH = 3 // matches {z}/{x}/{y}.png
        internal const val MAX_PRUNE_SCAN_FILES = 25_000
        private const val NOMEDIA_FILENAME = ".nomedia"

        internal fun isSymbolicLinkSafe(file: File): Boolean =
            runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

        /**
         * Bounded LRU prune over `{z}/{x}/{y}.png` (maxDepth=3), skipping symlinked directories
         * and files and capping scanned entries to prevent unbounded RAM/IO DoS on shared `/sdcard`.
         */
        internal fun pruneDirectory(
            root: File,
            maxBytes: Long = MAX_DISK_CACHE_BYTES,
            maxScanFiles: Int = MAX_PRUNE_SCAN_FILES
        ): Int {
            if (!root.isDirectory || maxScanFiles <= 0) return 0
            return try {
                val entries = ArrayList<CachedTileMeta>()
                var totalBytes = 0L
                var visited = 0L
                val maxVisited = (maxScanFiles.toLong() * 4L).coerceAtLeast(1_000L)
                val walk = root.walkTopDown()
                    .maxDepth(MAX_PRUNE_DEPTH)
                    .onEnter { dir -> dir == root || !isSymbolicLinkSafe(dir) }
                for (f in walk) {
                    visited++
                    if (visited > maxVisited) break
                    if (f == root || !f.name.endsWith(".png")) continue
                    val attrs = runCatching {
                        Files.readAttributes(f.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    }.getOrNull() ?: continue
                    if (attrs.isSymbolicLink || !attrs.isRegularFile) continue
                    val len = attrs.size()
                    entries.add(CachedTileMeta(f, len, attrs.lastModifiedTime().toMillis()))
                    totalBytes += len
                    if (entries.size >= maxScanFiles) break
                }
                if (totalBytes <= maxBytes) return 0
                entries.sortBy { it.lastModified }
                val targetBytes = (maxBytes * 0.85).toLong()
                val touchedParents = HashSet<File>()
                var deleted = 0
                for (entry in entries) {
                    if (totalBytes <= targetBytes) break
                    if (!isSymbolicLinkSafe(entry.file) && entry.file.delete()) {
                        totalBytes -= entry.length
                        deleted++
                        entry.file.parentFile?.let { touchedParents.add(it) }
                    }
                }
                for (dir in touchedParents) {
                    removeIfEmpty(dir, root)
                    dir.parentFile?.let { removeIfEmpty(it, root) }
                }
                deleted
            } catch (_: Exception) {
                0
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
                if (!dir.exists() && !dir.mkdirs()) return NoMediaEnsureResult.FAILED
                val marker = File(dir, NOMEDIA_FILENAME)
                when {
                    marker.isFile -> NoMediaEnsureResult.ALREADY_PRESENT
                    marker.exists() -> NoMediaEnsureResult.FAILED
                    marker.createNewFile() -> NoMediaEnsureResult.CREATED_NOW
                    marker.isFile -> NoMediaEnsureResult.ALREADY_PRESENT
                    else -> NoMediaEnsureResult.FAILED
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
