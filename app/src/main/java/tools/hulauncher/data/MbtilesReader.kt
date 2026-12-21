package tools.hulauncher.data

import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDiskIOException
import android.util.Log
import tools.hulauncher.domain.TileCoordMath
import tools.hulauncher.domain.TileHeaderConstants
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
    @Volatile
    private var externalTileLookupSql: String = TILE_LOOKUP_SQL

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
        if (closed || openFailed) return 0
        val cached = cachedTileCount
        if (cached >= 0) return cached
        if (ensureOpen() == null) return 0
        var failedDb: SQLiteDatabase? = null
        var markCorrupt = false
        val count = rwLock.read {
            val database = db
            if (database == null || !database.isOpen) return@read 0
            try {
                queryTileCountUnlocked(database)
            } catch (e: SQLiteDatabaseCorruptException) {
                Log.w(TAG, "Corrupt MBTiles during count: ${e.javaClass.simpleName}")
                failedDb = database; markCorrupt = true; 0
            } catch (e: SQLiteDiskIOException) {
                Log.w(TAG, "MBTiles disk IO error during count: ${e.javaClass.simpleName}")
                failedDb = database; 0
            } catch (e: SQLiteCantOpenDatabaseException) {
                Log.w(TAG, "MBTiles cant-open error during count: ${e.javaClass.simpleName}")
                failedDb = database; 0
            } catch (e: Exception) {
                Log.w(TAG, "MBTiles count error: ${e.javaClass.simpleName}")
                0
            }
        }
        failedDb?.let { latchFailure(it, markCorrupt) }
        return count
    }

    private fun queryTileCountUnlocked(database: SQLiteDatabase): Int {
        val metaCount = readMetadataTileCount(database)
        if (metaCount != null && metaCount >= 0) {
            cachedTileCount = metaCount
            return metaCount
        }
        return database.rawQuery("SELECT COUNT(*) FROM tiles", null).use { cursor ->
            val c = if (cursor.moveToFirst()) cursor.getInt(0) else 0
            cachedTileCount = c
            c
        }
    }

    private fun readMetadataTileCount(database: SQLiteDatabase): Int? = try {
        database.rawQuery(METADATA_TILE_COUNT_SQL, null).use { c ->
            if (!c.moveToFirst()) null
            else c.getString(0)?.takeIf { it.indexOf('\u0000') < 0 }?.trim()?.toIntOrNull()
        }
    } catch (e: SQLiteDatabaseCorruptException) { throw e }
    catch (e: SQLiteDiskIOException) { throw e }
    catch (e: SQLiteCantOpenDatabaseException) { throw e }
    catch (_: Exception) { null }

    internal fun validateOpenable(): Boolean = ensureOpen() != null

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
            openAndValidateLocked()
        }
    }

    private fun openAndValidateLocked(): SQLiteDatabase? {
        if (!hasValidSafeSqliteHeader(file, rejectWal = isExternal)) {
            isCorrupt = true; openFailed = true; cachedTileCount = 0
            return null
        }
        var opened: SQLiteDatabase? = null
        var committed = false
        return try {
            val database = SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            if (database == null) {
                openFailed = true; cachedTileCount = 0
                return null
            }
            opened = database
            configureReadPragmas(database)
            if (!hasValidSchema(database)) {
                isCorrupt = true; openFailed = true; cachedTileCount = 0
                return null
            }
            db = database; committed = true
            database
        } catch (e: SQLiteDatabaseCorruptException) {
            Log.w(TAG, "Corrupt MBTiles archive: ${e.javaClass.simpleName}")
            isCorrupt = true; openFailed = true; cachedTileCount = 0; null
        } catch (e: Exception) {
            Log.w(TAG, "Unable to open MBTiles: ${e.javaClass.simpleName}")
            openFailed = true; cachedTileCount = 0; null
        } finally {
            if (!committed) runCatching { opened?.close() }
        }
    }

    private fun configureReadPragmas(database: SQLiteDatabase) {
        if (isExternal) {
            runCatching { database.rawQuery("PRAGMA mmap_size = 0", null).use { it.moveToFirst() } }
            runCatching { database.rawQuery("PRAGMA cache_size = -512", null).use { it.moveToFirst() } }
            runCatching { database.rawQuery("PRAGMA cell_size_check = ON", null).use { it.moveToFirst() } }
        } else {
            val effectiveMmap = runCatching {
                database.rawQuery("PRAGMA mmap_size = 16777216", null).use { c ->
                    if (c.moveToFirst()) c.getLong(0) else 0L
                }
            }.getOrDefault(0L)
            val cachePragma = if (effectiveMmap <= 0L) "PRAGMA cache_size = -1536" else "PRAGMA cache_size = -512"
            runCatching { database.rawQuery(cachePragma, null).use { it.moveToFirst() } }
        }
        runCatching { database.rawQuery("PRAGMA query_only = ON", null).use { it.moveToFirst() } }
        runCatching { database.rawQuery("PRAGMA temp_store = 2", null).use { it.moveToFirst() } }
        runCatching { database.rawQuery("PRAGMA trusted_schema = OFF", null).use { it.moveToFirst() } }
    }

    private fun hasValidSchema(database: SQLiteDatabase): Boolean {
        if (!isExternal) {
            return database.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type IN ('table', 'view') AND name='tiles' LIMIT 1",
                null
            ).use { it.moveToFirst() }
        }
        // Android 9 Pie ships SQLite 3.22.0 which ignores PRAGMA trusted_schema=OFF;
        // inspect EVERY sqlite_master row against strict table/index allowlist before querying.
        val rows = ArrayList<MasterRow>(8)
        database.rawQuery(EXTERNAL_MASTER_QUERY_SQL, null).use { cursor ->
            while (cursor.moveToNext()) {
                val sqlBytes = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                if (sqlBytes > MAX_EXTERNAL_DDL_CHARS.toLong()) return false
                rows.add(
                    MasterRow(
                        type = if (cursor.isNull(0)) null else cursor.getString(0),
                        name = if (cursor.isNull(1)) null else cursor.getString(1),
                        tblName = if (cursor.isNull(2)) null else cursor.getString(2),
                        sql = if (cursor.isNull(3)) null else cursor.getString(3)
                    )
                )
            }
        }
        if (!validateExternalMasterRows(rows) || !hasRequiredTilesColumns(database)) return false
        externalTileLookupSql = buildExternalTileLookupSql(resolveCoveringTilesIndexName(rows))
        return true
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
                    if (isExternal) externalTileLookupSql else TILE_LOOKUP_SQL,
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
                cachedTileCount = 0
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

    internal data class MasterRow(
        val type: String?,
        val name: String?,
        val tblName: String?,
        val sql: String?
    )

    companion object {
        private const val TAG = "MbtilesReader"
        internal const val MAX_EXTERNAL_DDL_CHARS = 8_192
        internal const val MAX_EXTERNAL_MASTER_ROWS = 128
        private const val MAX_EXTERNAL_IDENT_CHARS = 128
        internal const val EXTERNAL_MASTER_QUERY_SQL =
            "SELECT type, name, tbl_name, CASE WHEN sql IS NULL OR LENGTH(CAST(sql AS BLOB)) <= $MAX_EXTERNAL_DDL_CHARS THEN sql ELSE NULL END, " +
                "COALESCE(LENGTH(CAST(sql AS BLOB)), 0) FROM sqlite_master LIMIT ${MAX_EXTERNAL_MASTER_ROWS + 1}"
        private const val TILE_LOOKUP_WHERE_SUFFIX =
            " WHERE zoom_level = CAST(? AS INTEGER) AND tile_column = CAST(? AS INTEGER) AND tile_row = CAST(? AS INTEGER) " +
                "AND typeof(tile_data) = 'blob' AND LENGTH(tile_data) BETWEEN ${TileHeaderConstants.MIN_VALID_WEBP_BYTES} AND ${TileHeaderConstants.MAX_TILE_BYTES} LIMIT 1"
        internal const val METADATA_TILE_COUNT_SQL =
            "SELECT value FROM metadata WHERE name='tile_count' AND typeof(value) IN ('text','integer') " +
                "AND LENGTH(CAST(value AS BLOB)) <= 16 AND INSTR(CAST(value AS BLOB), X'00') = 0 LIMIT 1"
        internal const val TILE_LOOKUP_SQL = "SELECT tile_data FROM tiles$TILE_LOOKUP_WHERE_SUFFIX"
        private val SQLITE_SIDECAR_SUFFIXES = arrayOf("-wal", "-shm", "-journal")
        private val REQUIRED_TILES_COLUMNS = setOf("zoom_level", "tile_column", "tile_row", "tile_data")
        private val REQUIRED_TILE_INDEX_COLS = setOf("zoom_level", "tile_column", "tile_row")
        private val ALLOWED_EXTERNAL_TABLES = setOf("tiles", "metadata", "android_metadata")
        private val ALLOWED_EXTERNAL_INDEX_TABLES = setOf("tiles", "metadata")
        private val INTEGER_AFFINITY_TYPE_WORDS = setOf(
            "INTEGER", "INT", "TINYINT", "SMALLINT", "MEDIUMINT", "BIGINT", "INT2", "INT8"
        )
        private val ALLOWED_SQL_TYPE_WORDS = setOf(
            "INTEGER", "INT", "TINYINT", "SMALLINT", "MEDIUMINT", "BIGINT", "UNSIGNED", "BIG",
            "INT2", "INT8", "TEXT", "CHARACTER", "VARCHAR", "VARYING", "NCHAR", "NVARCHAR",
            "NATIVE", "CLOB", "BLOB", "REAL", "DOUBLE", "PRECISION", "FLOAT", "NUMERIC",
            "DECIMAL", "BOOLEAN", "ANY"
        )
        private val FORBIDDEN_BARE_COLUMN_NAMES = setOf(
            "CHECK", "CONSTRAINT", "FOREIGN", "PRIMARY", "UNIQUE", "GENERATED", "DEFAULT", "AS"
        )
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private const val SQL_IDENT = """(?:"[A-Za-z0-9_]+"|\[[A-Za-z0-9_]+\]|`[A-Za-z0-9_]+`|[A-Za-z_][A-Za-z0-9_]*)"""
        private const val SQL_INDEX_COL = """$SQL_IDENT(?:\s+(?:ASC|DESC))?"""
        private val ALLOWED_EXTERNAL_INDEX_SQL_REGEX = Regex(
            """^CREATE\s+(UNIQUE\s+)?INDEX\s+$SQL_IDENT\s+ON\s+(?:"(tiles|metadata)"|\[(tiles|metadata)\]|`(tiles|metadata)`|(tiles|metadata))\s*\(\s*$SQL_INDEX_COL(?:\s*,\s*$SQL_INDEX_COL)*\s*\)\s*$""",
            RegexOption.IGNORE_CASE
        )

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
                if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.size() < TileHeaderConstants.SQLITE_HEADER_BYTES.toLong()) {
                    return@runCatching false
                }
                if (rejectWal) {
                    val parent = file.parentFile
                    for (suffix in SQLITE_SIDECAR_SUFFIXES) {
                        val sidecar = if (parent != null) File(parent, "${file.name}$suffix") else File("${file.path}$suffix")
                        if (Files.exists(sidecar.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sidecar.toPath())) {
                            return@runCatching false
                        }
                    }
                }
                val hdr = ByteArray(TileHeaderConstants.SQLITE_HEADER_BYTES)
                Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
                    if (ch.size() < TileHeaderConstants.SQLITE_HEADER_BYTES.toLong()) return@runCatching false
                    val buf = ByteBuffer.wrap(hdr)
                    while (buf.hasRemaining()) {
                        val read = ch.read(buf)
                        if (read <= 0) return@runCatching false
                    }
                }
                if (!TileHeaderConstants.hasSqliteHeaderMagic(hdr)) return@runCatching false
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

        internal fun isWalModeSqliteHeader(file: File): Boolean = runCatching {
            if (!hasValidSafeSqliteHeader(file, rejectWal = false)) return@runCatching false
            val parent = file.parentFile
            for (suffix in listOf("-wal", "-shm")) {
                val sc = if (parent != null) File(parent, "${file.name}$suffix") else File("${file.path}$suffix")
                if (Files.exists(sc.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sc.toPath())) return@runCatching true
            }
            val hdr = ByteArray(20)
            Files.newByteChannel(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
                val buf = ByteBuffer.wrap(hdr)
                while (buf.hasRemaining()) { if (ch.read(buf) <= 0) return@runCatching false }
            }
            (hdr[18].toInt() and 0xFF) == 2 || (hdr[19].toInt() and 0xFF) == 2
        }.getOrDefault(false)

        internal fun stripSqlComments(sql: String): String? {
            val sb = StringBuilder(sql.length)
            var i = 0
            val len = sql.length
            while (i < len) {
                val ch = sql[i]
                when {
                    ch == '\'' || ch == '"' || ch == '`' -> {
                        val end = copyQuotedSqlSegment(sql, i, ch, sb) ?: return null
                        i = end
                    }
                    ch == '[' -> {
                        val close = sql.indexOf(']', i + 1)
                        if (close < 0) return null
                        sb.append(sql, i, close + 1)
                        i = close + 1
                    }
                    ch == '/' && i + 1 < len && sql[i + 1] == '*' -> {
                        val end = sql.indexOf("*/", i + 2)
                        if (end < 0) return null
                        sb.append(' ')
                        i = end + 2
                    }
                    ch == '-' && i + 1 < len && sql[i + 1] == '-' -> {
                        val nl = sql.indexOf('\n', i + 2)
                        sb.append(' ')
                        i = if (nl < 0) len else nl + 1
                    }
                    else -> {
                        sb.append(ch)
                        i++
                    }
                }
            }
            return sb.toString()
        }

        private fun copyQuotedSqlSegment(sql: String, start: Int, quote: Char, out: StringBuilder): Int? {
            out.append(quote)
            var i = start + 1
            val len = sql.length
            while (i < len) {
                val c = sql[i]
                out.append(c)
                if (c == quote) {
                    if (i + 1 < len && sql[i + 1] == quote) {
                        out.append(quote)
                        i += 2
                        continue
                    }
                    return i + 1
                }
                i++
            }
            return null
        }

        private sealed class DdlToken {
            data class Ident(val text: String, val quoted: Boolean) : DdlToken() {
                val upper: String get() = text.uppercase(Locale.ROOT)
                val lower: String get() = text.lowercase(Locale.ROOT)
            }
            data class Digits(val text: String) : DdlToken()
            data class Punct(val ch: Char) : DdlToken()
        }

        private data class ParsedExternalTable(
            val tableNameLower: String,
            val inlineKeyColumnGroups: List<List<String>>,
            val integerCoordColumns: Set<String>
        )

        private fun tokenizePlainCreateTable(stripped: String): List<DdlToken>? {
            val tokens = ArrayList<DdlToken>(32)
            var i = 0
            val len = stripped.length
            while (i < len) {
                val ch = stripped[i]
                when {
                    ch.isWhitespace() -> i++
                    ch == '(' || ch == ')' || ch == ',' -> {
                        tokens.add(DdlToken.Punct(ch))
                        i++
                    }
                    ch == '"' || ch == '`' || ch == '[' -> {
                        val closeCh = if (ch == '[') ']' else ch
                        val end = stripped.indexOf(closeCh, i + 1)
                        if (end < 0) return null
                        val inner = stripped.substring(i + 1, end)
                        if (!isSimpleSqlIdent(inner)) return null
                        tokens.add(DdlToken.Ident(inner, quoted = true))
                        i = end + 1
                    }
                    ch in 'A'..'Z' || ch in 'a'..'z' || ch == '_' -> {
                        val start = i
                        i++
                        while (i < len && isIdentPart(stripped[i])) i++
                        val word = stripped.substring(start, i)
                        if (word.length > MAX_EXTERNAL_IDENT_CHARS) return null
                        tokens.add(DdlToken.Ident(word, quoted = false))
                    }
                    ch in '0'..'9' -> {
                        val start = i
                        while (i < len && stripped[i] in '0'..'9') i++
                        if (i - start > 10) return null
                        tokens.add(DdlToken.Digits(stripped.substring(start, i)))
                    }
                    else -> return null
                }
            }
            return tokens
        }

        private fun isIdentPart(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_'

        private fun isSimpleSqlIdent(s: String): Boolean {
            if (s.isEmpty() || s.length > MAX_EXTERNAL_IDENT_CHARS) return false
            val first = s[0]
            if (!(first in 'A'..'Z' || first in 'a'..'z' || first == '_')) return false
            for (k in 1 until s.length) if (!isIdentPart(s[k])) return false
            return true
        }

        private fun parseValidExternalCreateTable(sql: String?): ParsedExternalTable? {
            if (sql.isNullOrBlank() || sql.length > MAX_EXTERNAL_DDL_CHARS) return null
            val stripped = stripSqlComments(sql) ?: return null
            if (';' in stripped || '\'' in stripped) return null
            val tokens = tokenizePlainCreateTable(stripped) ?: return null
            var idx = 0
            fun peek(): DdlToken? = tokens.getOrNull(idx)
            fun matchKeyword(kw: String): Boolean {
                val tok = peek() as? DdlToken.Ident ?: return false
                if (tok.quoted || tok.upper != kw) return false
                idx++; return true
            }
            fun matchPunct(ch: Char): Boolean {
                val tok = peek() as? DdlToken.Punct ?: return false
                if (tok.ch != ch) return false
                idx++; return true
            }
            fun consumeIdent(): DdlToken.Ident? {
                val tok = peek() as? DdlToken.Ident ?: return null
                idx++; return tok
            }

            if (!matchKeyword("CREATE") || !matchKeyword("TABLE")) return null
            if (matchKeyword("IF")) {
                if (!matchKeyword("NOT") || !matchKeyword("EXISTS")) return null
            }
            val tableName = consumeIdent() ?: return null
            if (!matchPunct('(')) return null

            val inlineKeys = ArrayList<List<String>>(2)
            val integerCoordCols = HashSet<String>(4)
            var itemCount = 0
            while (true) {
                itemCount++
                if (itemCount > 64) return null
                val startIdx = idx
                val savedConstraint = matchKeyword("CONSTRAINT")
                if (savedConstraint && consumeIdent() == null) return null

                val isTablePk = matchKeyword("PRIMARY") && matchKeyword("KEY")
                val isTableUnique = !isTablePk && matchKeyword("UNIQUE")
                if (isTablePk || isTableUnique) {
                    if (!matchPunct('(')) return null
                    val keyCols = ArrayList<String>(4)
                    while (true) {
                        val col = consumeIdent() ?: return null
                        keyCols.add(col.lower)
                        matchKeyword("ASC") || matchKeyword("DESC")
                        if (matchPunct(',')) continue
                        if (matchPunct(')')) break
                        return null
                    }
                    if (keyCols.isEmpty()) return null
                    inlineKeys.add(keyCols)
                } else {
                    if (savedConstraint || idx != startIdx) return null
                    val colName = consumeIdent() ?: return null
                    if (!colName.quoted && colName.upper in FORBIDDEN_BARE_COLUMN_NAMES) return null

                    // Optional plain column type (e.g. INTEGER, TEXT, BLOB, DOUBLE PRECISION, VARCHAR(255))
                    var typeWords = 0
                    var hasIntAffinity = false
                    while (typeWords < 3) {
                        val next = peek() as? DdlToken.Ident ?: break
                        if (next.quoted || next.upper !in ALLOWED_SQL_TYPE_WORDS) break
                        if (next.upper in INTEGER_AFFINITY_TYPE_WORDS) hasIntAffinity = true
                        idx++; typeWords++
                    }
                    if (tableName.lower == "tiles" && colName.lower in REQUIRED_TILE_INDEX_COLS) {
                        if (!hasIntAffinity) return null
                        integerCoordCols.add(colName.lower)
                    }
                    if (typeWords > 0 && matchPunct('(')) {
                        if (peek() !is DdlToken.Digits) return null
                        idx++
                        if (matchPunct(',')) {
                            if (peek() !is DdlToken.Digits) return null
                            idx++
                        }
                        if (!matchPunct(')')) return null
                    }

                    // Optional strict zero-expression column constraints (NOT NULL / NULL / PRIMARY KEY / UNIQUE)
                    var constraints = 0
                    while (constraints < 4) {
                        val matched = when {
                            matchKeyword("NOT") -> {
                                if (!matchKeyword("NULL")) return null
                                true
                            }
                            matchKeyword("NULL") -> true
                            matchKeyword("PRIMARY") -> {
                                if (!matchKeyword("KEY")) return null
                                matchKeyword("ASC") || matchKeyword("DESC")
                                matchKeyword("AUTOINCREMENT")
                                inlineKeys.add(listOf(colName.lower))
                                true
                            }
                            matchKeyword("UNIQUE") -> {
                                inlineKeys.add(listOf(colName.lower))
                                true
                            }
                            else -> false
                        }
                        if (!matched) break
                        constraints++
                    }
                }

                if (matchPunct(',')) continue
                if (matchPunct(')')) break
                return null
            }

            // Optional trailing WITHOUT ROWID / STRICT table options
            var opts = 0
            while (idx < tokens.size && opts < 2) {
                if (opts > 0) matchPunct(',')
                val matched = when {
                    matchKeyword("WITHOUT") -> {
                        if (!matchKeyword("ROWID")) return null
                        true
                    }
                    matchKeyword("STRICT") -> true
                    else -> false
                }
                if (!matched) return null
                opts++
            }
            if (idx != tokens.size) return null
            return ParsedExternalTable(tableName.lower, inlineKeys, integerCoordCols)
        }

        internal fun isValidExternalTilesTableSql(sql: String?): Boolean =
            parseValidExternalCreateTable(sql) != null

        internal fun hasRequiredTilesColumns(columnNames: Collection<String>): Boolean {
            if (columnNames.size < REQUIRED_TILES_COLUMNS.size) return false
            val lower = columnNames.mapTo(HashSet(columnNames.size)) { it.trim().lowercase(Locale.ROOT) }
            return REQUIRED_TILES_COLUMNS.all { it in lower }
        }

        private fun isCoveringTileCoordKey(cols: List<String>): Boolean =
            cols.size == 3 && cols.toSet() == REQUIRED_TILE_INDEX_COLS

        private fun buildExternalTileLookupSql(indexName: String?): String =
            if (indexName != null && isSimpleSqlIdent(indexName)) {
                "SELECT tile_data FROM tiles INDEXED BY \"$indexName\"$TILE_LOOKUP_WHERE_SUFFIX"
            } else TILE_LOOKUP_SQL

        private fun resolveCoveringTilesIndexName(rows: Iterable<MasterRow>): String? = rows.firstNotNullOfOrNull { row ->
            val rawName = row.name?.trim() ?: return@firstNotNullOfOrNull null
            if (!row.type?.trim().equals("index", true) || !row.tblName?.trim().equals("tiles", true) || row.sql == null || !isSimpleSqlIdent(rawName)) {
                return@firstNotNullOfOrNull null
            }
            val norm = stripSqlComments(row.sql)?.trim()?.replace(WHITESPACE_REGEX, " ") ?: return@firstNotNullOfOrNull null
            val m = ALLOWED_EXTERNAL_INDEX_SQL_REGEX.matchEntire(norm) ?: return@firstNotNullOfOrNull null
            if (m.groupValues[1].isNotEmpty() && extractIndexColumns(norm)?.let(::isCoveringTileCoordKey) == true) rawName else null
        }

        private fun extractIndexColumns(normalizedIndexSql: String): List<String>? {
            val open = normalizedIndexSql.indexOf('(')
            val close = normalizedIndexSql.lastIndexOf(')')
            if (open < 0 || close <= open + 1) return null
            val parts = normalizedIndexSql.substring(open + 1, close).split(',')
            val cols = ArrayList<String>(parts.size)
            for (part in parts) {
                val firstTok = part.trim().split(WHITESPACE_REGEX, limit = 2).firstOrNull().orEmpty()
                if (firstTok.isEmpty()) return null
                val unquoted = when {
                    firstTok.length >= 2 && (
                        (firstTok.startsWith('"') && firstTok.endsWith('"')) ||
                            (firstTok.startsWith('`') && firstTok.endsWith('`')) ||
                            (firstTok.startsWith('[') && firstTok.endsWith(']'))
                        ) -> firstTok.substring(1, firstTok.length - 1)
                    else -> firstTok
                }
                cols.add(unquoted.lowercase(Locale.ROOT))
            }
            return cols
        }

        internal fun validateExternalMasterRows(rows: Iterable<MasterRow>): Boolean {
            var count = 0
            var hasTilesTable = false
            var hasCoveringTilesIndex = false
            for (row in rows) {
                count++
                if (count > MAX_EXTERNAL_MASTER_ROWS) return false
                if (!isAllowedExternalMasterRow(row.type, row.name, row.tblName, row.sql)) return false
                val normType = row.type?.trim()?.lowercase(Locale.ROOT)
                val normTbl = row.tblName?.trim()?.lowercase(Locale.ROOT)
                if (normType == "table" && row.name?.trim().equals("tiles", ignoreCase = true)) {
                    val parsed = parseValidExternalCreateTable(row.sql) ?: return false
                    if (parsed.integerCoordColumns != REQUIRED_TILE_INDEX_COLS) return false
                    hasTilesTable = true
                    if (parsed.inlineKeyColumnGroups.any(::isCoveringTileCoordKey)) {
                        hasCoveringTilesIndex = true
                    }
                } else if (normType == "index" && normTbl == "tiles" && row.sql != null) {
                    val stripped = stripSqlComments(row.sql) ?: return false
                    val normalized = stripped.trim().replace(WHITESPACE_REGEX, " ")
                    val match = ALLOWED_EXTERNAL_INDEX_SQL_REGEX.matchEntire(normalized) ?: return false
                    if (match.groupValues[1].isNotEmpty()) {
                        val cols = extractIndexColumns(normalized)
                        if (cols != null && isCoveringTileCoordKey(cols)) {
                            hasCoveringTilesIndex = true
                        }
                    }
                }
            }
            return hasTilesTable && hasCoveringTilesIndex
        }

        internal fun isAllowedExternalMasterRow(
            type: String?,
            name: String?,
            tblName: String?,
            sql: String?
        ): Boolean {
            val normType = type?.trim()?.lowercase(Locale.ROOT) ?: return false
            val normName = name?.trim() ?: return false
            val normTbl = tblName?.trim()?.lowercase(Locale.ROOT) ?: return false
            if (normName.isEmpty() || normName.length > MAX_EXTERNAL_IDENT_CHARS) return false
            if (sql != null && sql.length > MAX_EXTERNAL_DDL_CHARS) return false
            return when (normType) {
                "table" -> isAllowedExternalTableRow(normName.lowercase(Locale.ROOT), normTbl, sql)
                "index" -> isAllowedExternalIndexRow(normName, normTbl, sql)
                else -> false
            }
        }

        private fun isAllowedExternalTableRow(tableNameLower: String, tblLower: String, sql: String?): Boolean {
            if (tableNameLower !in ALLOWED_EXTERNAL_TABLES || tblLower != tableNameLower) return false
            val parsed = parseValidExternalCreateTable(sql) ?: return false
            return parsed.tableNameLower == tableNameLower
        }

        private fun isAllowedExternalIndexRow(indexName: String, tblLower: String, sql: String?): Boolean {
            if (tblLower !in ALLOWED_EXTERNAL_INDEX_TABLES) return false
            if (sql == null) return indexName.startsWith("sqlite_autoindex_")
            val stripped = stripSqlComments(sql) ?: return false
            val normalized = stripped.trim().replace(WHITESPACE_REGEX, " ")
            val match = ALLOWED_EXTERNAL_INDEX_SQL_REGEX.matchEntire(normalized) ?: return false
            val onTable = (2..5).firstNotNullOfOrNull { g -> match.groupValues[g].takeIf { it.isNotEmpty() } }
                ?.lowercase(Locale.ROOT) ?: return false
            return onTable == tblLower
        }
    }
}
