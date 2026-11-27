package tools.hulauncher.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import tools.hulauncher.domain.TileCoordMath
import java.io.Closeable
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Thread-safe pooled read-only reader for SQLite MBTiles archives.
 * - Converts Slippy Map OSM Y coordinates to MBTiles TMS Y automatically
 * - Applies read-only PRAGMAs (`mmap_size`, `cache_size`, `temp_store`) for fast eMMC reads
 * - Validates `tiles` schema presence on open and latches `openFailed` on corrupt archives
 * - Enforces SQLite-side 1 MiB tile blob cap (`LENGTH(tile_data) <= 1048576`) against OOM bombs
 * - Coordinates concurrent queries safely against `close()` and `resetFailure()` via [ReentrantReadWriteLock]
 */
class MbtilesReader(
    private val file: File,
    private val isExternal: Boolean = false
) : Closeable {
    private val rwLock = ReentrantReadWriteLock()
    @Volatile
    private var db: SQLiteDatabase? = null
    @Volatile
    private var openFailed = false
    @Volatile
    private var closed = false
    @Volatile
    private var cachedTileCount = -1

    val isAvailable: Boolean
        get() = !closed && !openFailed && file.exists() && file.isFile && file.canRead()

    fun resetFailure() {
        rwLock.write {
            if (closed) return
            closeUnlocked()
            openFailed = false
            cachedTileCount = -1
        }
    }

    fun getTileCount(): Int {
        if (closed) return 0
        val cached = cachedTileCount
        if (cached >= 0) return cached
        if (ensureOpen() == null) return 0
        var corrupt = false
        val count = rwLock.read {
            val database = db
            if (database == null || !database.isOpen) return@read 0
            try {
                // Fast metadata lookup first if present, falling back lazily to COUNT(*).
                // On untrusted external archives, verify metadata is a real table (not a crafted VIEW).
                val canQueryMetadata = !isExternal || runCatching {
                    database.rawQuery(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='metadata' LIMIT 1",
                        null
                    ).use { it.moveToFirst() }
                }.getOrDefault(false)
                val metaCount = if (canQueryMetadata) {
                    runCatching {
                        database.rawQuery(
                            "SELECT value FROM metadata WHERE name='tile_count' LIMIT 1",
                            null
                        ).use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.toIntOrNull() else null
                        }
                    }.getOrNull()
                } else {
                    null
                }
                if (metaCount != null && metaCount >= 0) {
                    cachedTileCount = metaCount
                    return@read metaCount
                }
                database.rawQuery("SELECT COUNT(*) FROM tiles", null).use { cursor ->
                    val c = if (cursor.moveToFirst()) cursor.getInt(0) else 0
                    cachedTileCount = c
                    c
                }
            } catch (e: SQLiteDatabaseCorruptException) {
                Log.w(TAG, "Corrupt MBTiles during count: ${e.javaClass.simpleName}")
                corrupt = true
                0
            } catch (e: Exception) {
                Log.w(TAG, "MBTiles count error: ${e.javaClass.simpleName}")
                0
            }
        }
        if (corrupt) latchCorrupt()
        return count
    }

    private fun ensureOpen(): SQLiteDatabase? {
        if (closed) return null
        val current = db
        if (current != null && current.isOpen) return current
        if (openFailed || !file.exists() || !file.canRead()) return null
        return rwLock.write {
            if (closed) return@write null
            val again = db
            if (again != null && again.isOpen) return@write again
            if (openFailed || !file.exists() || !file.canRead()) return@write null
            var opened: SQLiteDatabase? = null
            try {
                opened = SQLiteDatabase.openDatabase(
                    file.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                )
                // Validate MBTiles schema presence before accepting archives.
                // External /sdcard files require a real `table` (reject recursive/crafted SQLite VIEW DoS);
                // app-private embedded archives may also use MBTiles 1.3 deduplicated view-backed `tiles`.
                val schemaSql = if (isExternal) {
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='tiles' LIMIT 1"
                } else {
                    "SELECT 1 FROM sqlite_master WHERE type IN ('table', 'view') AND name='tiles' LIMIT 1"
                }
                val hasTilesTable = opened.rawQuery(schemaSql, null).use { it.moveToFirst() }
                if (!hasTilesTable) {
                    runCatching { opened.close() }
                    openFailed = true
                    return@write null
                }

                // Read-only tuning for low-RAM eMMC head units.
                // External /sdcard archives MUST disable mmap (mmap_size = 0) to prevent uncatchable
                // native SIGBUS crashes if another app or USB MTP truncates/overwrites the file.
                val mmapPragma = if (isExternal) "PRAGMA mmap_size = 0" else "PRAGMA mmap_size = 8388608"
                runCatching { opened.rawQuery(mmapPragma, null).use { it.moveToFirst() } }
                runCatching { opened.rawQuery("PRAGMA cache_size = -512", null).use { it.moveToFirst() } }
                runCatching { opened.rawQuery("PRAGMA temp_store = 2", null).use { it.moveToFirst() } }

                db = opened
                opened
            } catch (e: SQLiteDatabaseCorruptException) {
                Log.w(TAG, "Corrupt MBTiles archive: ${e.javaClass.simpleName}")
                runCatching { opened?.close() }
                openFailed = true
                null
            } catch (e: Exception) {
                Log.w(TAG, "Unable to open MBTiles: ${e.javaClass.simpleName}")
                runCatching { opened?.close() }
                openFailed = true
                null
            }
        }
    }

    fun getTile(z: Int, x: Int, osmY: Int): ByteArray? {
        if (ensureOpen() == null) return null
        val tmsY = TileCoordMath.osmYToTmsY(z, osmY)
        var corrupt = false
        val blob = rwLock.read {
            val database = db
            if (database == null || !database.isOpen) return@read null
            try {
                database.rawQuery(
                    "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? AND LENGTH(tile_data) <= 1048576 LIMIT 1",
                    arrayOf(z.toString(), x.toString(), tmsY.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getBlob(0) else null
                }
            } catch (e: SQLiteDatabaseCorruptException) {
                Log.w(TAG, "Corrupt MBTiles during query: ${e.javaClass.simpleName}")
                corrupt = true
                null
            } catch (e: Exception) {
                Log.w(TAG, "MBTiles query error: ${e.javaClass.simpleName}")
                null
            }
        }
        if (corrupt) latchCorrupt()
        return blob
    }

    private fun latchCorrupt() {
        rwLock.write {
            closeUnlocked()
            openFailed = true
        }
    }

    private fun closeUnlocked() {
        try {
            db?.close()
        } catch (_: Exception) {
        } finally {
            db = null
        }
    }

    override fun close() {
        rwLock.write {
            closed = true
            closeUnlocked()
        }
    }

    companion object {
        private const val TAG = "MbtilesReader"
    }
}
