package tools.hulauncher.data

import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDiskIOException
import android.util.Log
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TileValidation
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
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
    var isCorrupt: Boolean = false
        internal set
    @Volatile
    private var closed = false
    @Volatile
    private var cachedTileCount = -1

    val isAvailable: Boolean
        get() = !closed && !openFailed && isFileCandidateReadable()

    private fun isFileCandidateReadable(): Boolean =
        if (isExternal) {
            isSafeExternalCandidate(file)
        } else {
            file.exists() && file.isFile && file.canRead()
        }

    fun resetFailure() {
        rwLock.write {
            if (closed) return
            closeUnlocked()
            openFailed = false
            isCorrupt = false
            cachedTileCount = -1
        }
    }

    fun getTileCount(): Int {
        if (closed) return 0
        val cached = cachedTileCount
        if (cached >= 0) return cached
        if (ensureOpen() == null) return 0
        var failedDb: SQLiteDatabase? = null
        var markCorrupt = false
        val count = rwLock.read {
            val database = db
            if (database == null || !database.isOpen) return@read 0
            try {
                // Fast metadata lookup first if present, falling back lazily to COUNT(*).
                // On untrusted external archives, verify metadata is a real table (not a crafted VIEW or VIRTUAL TABLE).
                val canQueryMetadata = !isExternal || runCatching {
                    val metaDdl = database.rawQuery(
                        "SELECT sql FROM sqlite_master WHERE type='table' AND name='metadata' AND sql IS NOT NULL AND LENGTH(sql) <= $MAX_EXTERNAL_DDL_CHARS LIMIT 1",
                        null
                    ).use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                    isValidExternalTilesTableSql(metaDdl)
                }.getOrDefault(false)
                val metaCount = if (canQueryMetadata) {
                    runCatching {
                        database.rawQuery(
                            "SELECT value FROM metadata WHERE name='tile_count' AND typeof(value) IN ('text','integer') AND LENGTH(value) <= 16 LIMIT 1",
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
                failedDb = database
                markCorrupt = true
                0
            } catch (e: SQLiteDiskIOException) {
                Log.w(TAG, "MBTiles disk IO error during count: ${e.javaClass.simpleName}")
                failedDb = database
                0
            } catch (e: SQLiteCantOpenDatabaseException) {
                Log.w(TAG, "MBTiles cant-open error during count: ${e.javaClass.simpleName}")
                failedDb = database
                0
            } catch (e: Exception) {
                Log.w(TAG, "MBTiles count error: ${e.javaClass.simpleName}")
                0
            }
        }
        failedDb?.let { latchFailure(it, markCorrupt) }
        return count
    }

    private fun ensureOpen(): SQLiteDatabase? {
        if (closed) return null
        val current = db
        if (current != null && current.isOpen) return current
        if (openFailed || !isFileCandidateReadable()) return null
        return rwLock.write {
            if (closed) return@write null
            val again = db
            if (again != null && again.isOpen) return@write again
            if (openFailed || !isFileCandidateReadable()) return@write null
            if (!hasValidSafeSqliteHeader(file, rejectWal = isExternal)) {
                isCorrupt = true
                openFailed = true
                return@write null
            }
            var opened: SQLiteDatabase? = null
            var committed = false
            try {
                val database: SQLiteDatabase? = SQLiteDatabase.openDatabase(
                    file.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                )
                if (database == null) {
                    openFailed = true
                    return@write null
                }
                opened = database

                // Apply read-only & mmap PRAGMAs IMMEDIATELY before any schema/table queries.
                // External /sdcard archives MUST disable mmap (mmap_size = 0) to prevent uncatchable
                // native SIGBUS crashes if another app or USB MTP truncates/overwrites the file.
                if (isExternal) {
                    runCatching { database.rawQuery("PRAGMA mmap_size = 0", null).use { it.moveToFirst() } }
                    runCatching { database.rawQuery("PRAGMA cache_size = -512", null).use { it.moveToFirst() } }
                    runCatching { database.rawQuery("PRAGMA cell_size_check = ON", null).use { it.moveToFirst() } }
                } else {
                    val effectiveMmap = runCatching {
                        database.rawQuery("PRAGMA mmap_size = 16777216", null).use { cursor ->
                            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
                        }
                    }.getOrDefault(0L)
                    val cachePragma = if (effectiveMmap <= 0L) "PRAGMA cache_size = -1536" else "PRAGMA cache_size = -512"
                    runCatching { database.rawQuery(cachePragma, null).use { it.moveToFirst() } }
                }
                runCatching { database.rawQuery("PRAGMA query_only = ON", null).use { it.moveToFirst() } }
                runCatching { database.rawQuery("PRAGMA temp_store = 2", null).use { it.moveToFirst() } }
                runCatching { database.rawQuery("PRAGMA trusted_schema = OFF", null).use { it.moveToFirst() } }

                // Validate MBTiles schema presence before accepting archives.
                // External /sdcard files require a real non-virtual `table` with all 4 MBTiles columns
                // (reject recursive VIEW / VIRTUAL TABLE DoS and missing-column query loops);
                // app-private embedded archives may also use MBTiles 1.3 deduplicated view-backed `tiles`.
                val hasValidTilesTable = if (isExternal) {
                    val ddl = database.rawQuery(
                        "SELECT sql FROM sqlite_master WHERE type='table' AND name='tiles' AND sql IS NOT NULL AND LENGTH(sql) <= $MAX_EXTERNAL_DDL_CHARS LIMIT 1",
                        null
                    ).use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                    isValidExternalTilesTableSql(ddl) && hasRequiredTilesColumns(database)
                } else {
                    database.rawQuery(
                        "SELECT 1 FROM sqlite_master WHERE type IN ('table', 'view') AND name='tiles' LIMIT 1",
                        null
                    ).use { it.moveToFirst() }
                }
                if (!hasValidTilesTable) {
                    isCorrupt = true
                    openFailed = true
                    return@write null
                }

                db = database
                committed = true
                database
            } catch (e: SQLiteDatabaseCorruptException) {
                Log.w(TAG, "Corrupt MBTiles archive: ${e.javaClass.simpleName}")
                isCorrupt = true
                openFailed = true
                null
            } catch (e: Exception) {
                Log.w(TAG, "Unable to open MBTiles: ${e.javaClass.simpleName}")
                openFailed = true
                null
            } finally {
                if (!committed) {
                    runCatching { opened?.close() }
                }
            }
        }
    }

    fun getTile(z: Int, x: Int, osmY: Int): ByteArray? {
        if (!DataTileGuards.isValidTileCoord(z, x, osmY)) return null
        if (ensureOpen() == null) return null
        val tmsY = TileCoordMath.osmYToTmsY(z, osmY)
        var failedDb: SQLiteDatabase? = null
        var markCorrupt = false
        val blob = rwLock.read {
            val database = db
            if (database == null || !database.isOpen) return@read null
            try {
                database.rawQuery(
                    "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? AND typeof(tile_data)='blob' AND LENGTH(tile_data) BETWEEN $MIN_TILE_BLOB_BYTES AND ${TileValidation.MAX_TILE_BYTES} LIMIT 1",
                    arrayOf(z.toString(), x.toString(), tmsY.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getBlob(0) else null
                }
            } catch (e: SQLiteDatabaseCorruptException) {
                Log.w(TAG, "Corrupt MBTiles during query: ${e.javaClass.simpleName}")
                failedDb = database
                markCorrupt = true
                null
            } catch (e: SQLiteDiskIOException) {
                Log.w(TAG, "MBTiles disk IO error during query: ${e.javaClass.simpleName}")
                failedDb = database
                null
            } catch (e: SQLiteCantOpenDatabaseException) {
                Log.w(TAG, "MBTiles cant-open error during query: ${e.javaClass.simpleName}")
                failedDb = database
                null
            } catch (e: Exception) {
                Log.w(TAG, "MBTiles query error: ${e.javaClass.simpleName}")
                null
            }
        }
        failedDb?.let { latchFailure(it, markCorrupt) }
        return blob
    }

    private fun latchFailure(failedDb: SQLiteDatabase, corrupt: Boolean) {
        rwLock.write {
            if (db === failedDb) {
                closeUnlocked()
                if (corrupt) isCorrupt = true
                openFailed = true
            }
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

    private fun hasRequiredTilesColumns(database: SQLiteDatabase): Boolean {
        val cols = HashSet<String>(8)
        database.rawQuery("PRAGMA table_info(tiles)", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name").takeIf { it >= 0 } ?: 1
            while (cursor.moveToNext()) {
                cursor.getString(nameIdx)?.let { cols.add(it.lowercase(Locale.ROOT)) }
            }
        }
        return hasRequiredTilesColumns(cols)
    }

    override fun close() {
        rwLock.write {
            closed = true
            closeUnlocked()
        }
    }

    companion object {
        private const val TAG = "MbtilesReader"
        internal const val MAX_EXTERNAL_DDL_CHARS = 8_192
        private const val SQLITE_HEADER_BYTES = 100
        private const val MIN_TILE_BLOB_BYTES = 25 // mirrors private TileValidation.MIN_VALID_WEBP_BYTES
        private val SQLITE_HEADER_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        private val SQLITE_SIDECAR_SUFFIXES = arrayOf("-wal", "-shm", "-journal")
        private val REQUIRED_TILES_COLUMNS = setOf("zoom_level", "tile_column", "tile_row", "tile_data")
        private val WHITESPACE_REGEX = Regex("""\s+""")

        internal fun isSafeExternalCandidate(candidate: File): Boolean {
            return runCatching {
                val parent = candidate.parentFile
                if (parent != null) {
                    val parentAttrs = Files.readAttributes(
                        parent.toPath(),
                        BasicFileAttributes::class.java,
                        LinkOption.NOFOLLOW_LINKS
                    )
                    if (!parentAttrs.isDirectory || parentAttrs.isSymbolicLink) return@runCatching false
                }
                val fileAttrs = Files.readAttributes(
                    candidate.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS
                )
                fileAttrs.isRegularFile && !fileAttrs.isSymbolicLink && candidate.canRead()
            }.getOrDefault(false)
        }

        /**
         * Pre-validates the 100-byte SQLite3 database header without following symlinks.
         * When [rejectWal] is `true` (external `/sdcard` archives), rejects WAL-mode header bytes
         * (`hdr[18..19] != 1`) so native SQLite never opens and `mmap()`s a `-shm` file on `/sdcard`
         * (preventing uncatchable `SIGBUS`), and rejects symlinked `-wal`/`-shm`/`-journal` sidecars.
         */
        internal fun hasValidSafeSqliteHeader(file: File, rejectWal: Boolean): Boolean {
            return runCatching {
                val path = file.toPath()
                val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.size() < SQLITE_HEADER_BYTES.toLong()) {
                    return@runCatching false
                }
                if (rejectWal) {
                    val parent = file.parentFile
                    for (suffix in SQLITE_SIDECAR_SUFFIXES) {
                        val sidecar = if (parent != null) File(parent, "${file.name}$suffix") else File("${file.path}$suffix")
                        if (Files.isSymbolicLink(sidecar.toPath())) return@runCatching false
                    }
                }
                val hdr = ByteArray(SQLITE_HEADER_BYTES)
                Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
                    if (ch.size() < SQLITE_HEADER_BYTES.toLong()) return@runCatching false
                    val buf = ByteBuffer.wrap(hdr)
                    while (buf.hasRemaining()) {
                        val read = ch.read(buf)
                        if (read <= 0) return@runCatching false
                    }
                }
                for (i in SQLITE_HEADER_MAGIC.indices) {
                    if (hdr[i] != SQLITE_HEADER_MAGIC[i]) return@runCatching false
                }
                val pageSize = ((hdr[16].toInt() and 0xFF) shl 8) or (hdr[17].toInt() and 0xFF)
                val validPageSize = pageSize == 1 || (pageSize in 512..32768 && (pageSize and (pageSize - 1)) == 0)
                if (!validPageSize) return@runCatching false

                val writeVer = hdr[18].toInt() and 0xFF
                val readVer = hdr[19].toInt() and 0xFF
                if (rejectWal) {
                    writeVer == 1 && readVer == 1
                } else {
                    writeVer in 1..2 && readVer in 1..2
                }
            }.getOrDefault(false)
        }

        private fun stripSqlComments(sql: String): String? {
            val sb = StringBuilder(sql.length)
            var i = 0
            val len = sql.length
            while (i < len) {
                val ch = sql[i]
                if (ch == '/' && i + 1 < len && sql[i + 1] == '*') {
                    val end = sql.indexOf("*/", i + 2)
                    if (end < 0) return null
                    sb.append(' ')
                    i = end + 2
                } else if (ch == '-' && i + 1 < len && sql[i + 1] == '-') {
                    val nl = sql.indexOf('\n', i + 2)
                    sb.append(' ')
                    i = if (nl < 0) len else nl + 1
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }

        internal fun isValidExternalTilesTableSql(sql: String?): Boolean {
            if (sql.isNullOrBlank() || sql.length > MAX_EXTERNAL_DDL_CHARS) return false
            val stripped = stripSqlComments(sql) ?: return false
            val normalized = stripped.trim().replace(WHITESPACE_REGEX, " ").uppercase(Locale.ROOT)
            if (normalized.startsWith("CREATE VIRTUAL TABLE")) return false
            return normalized.startsWith("CREATE TABLE ") || normalized.startsWith("CREATE TABLE(")
        }

        internal fun hasRequiredTilesColumns(columnNames: Collection<String>): Boolean {
            if (columnNames.size < REQUIRED_TILES_COLUMNS.size) return false
            val lower = columnNames.mapTo(HashSet(columnNames.size)) { it.trim().lowercase(Locale.ROOT) }
            return REQUIRED_TILES_COLUMNS.all { it in lower }
        }
    }
}
