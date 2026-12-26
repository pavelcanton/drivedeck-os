package tools.hulauncher.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** Shared crash-safe file helpers: unpredictable temp names, best-effort dir fsync, and stale-temp reaping. */
internal object DataFileSecurity {
    private const val DEFAULT_STALE_TMP_AGE_MS = 60_000L
    private const val DEFAULT_FUTURE_TMP_SKEW_MS = 300_000L

    fun uniqueTempFile(parent: File, baseName: String): File {
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        return File(parent, "$baseName.$token.tmp")
    }

    /** Best-effort directory fsync for atomic rename durability (no-op on platforms denying dir open). */
    fun fsyncDirBestEffort(dir: File?) {
        if (dir == null) return
        runCatching {
            val path = dir.toPath()
            if (Files.isSymbolicLink(path)) return@runCatching
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
                ch.force(true)
            }
        }
    }

    /** Reaps orphaned `<baseName>.*.tmp` regular non-symlink files older than [staleAgeMs] or skewed >[futureSkewMs] ahead. */
    fun reapStaleTempFiles(
        parent: File, baseName: String, nowEpochMs: Long = System.currentTimeMillis(),
        staleAgeMs: Long = DEFAULT_STALE_TMP_AGE_MS, futureSkewMs: Long = DEFAULT_FUTURE_TMP_SKEW_MS
    ): Int {
        val prefix = "$baseName."
        val safeStaleAge = staleAgeMs.coerceAtLeast(0L)
        val safeFutureSkew = futureSkewMs.coerceAtLeast(0L)
        val staleCutoff = if (nowEpochMs < Long.MIN_VALUE + safeStaleAge) Long.MIN_VALUE else nowEpochMs - safeStaleAge
        val futureThreshold = if (nowEpochMs > Long.MAX_VALUE - safeFutureSkew) Long.MAX_VALUE else nowEpochMs + safeFutureSkew
        var reaped = 0
        runCatching {
            if (Files.isSymbolicLink(parent.toPath())) return@runCatching
            for (f in parent.listFiles() ?: return@runCatching) {
                val name = f.name
                if (!name.startsWith(prefix) || !name.endsWith(".tmp") || name.length <= prefix.length + 4) continue
                val attrs = runCatching {
                    Files.readAttributes(f.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }.getOrNull() ?: continue
                if (!attrs.isRegularFile || attrs.isSymbolicLink) continue
                val mtime = attrs.lastModifiedTime().toMillis()
                if ((mtime <= staleCutoff || mtime > futureThreshold) && runCatching { f.delete() }.getOrDefault(false)) reaped++
            }
        }
        return reaped
    }
}

/**
 * Pure-JVM NOFOLLOW atomic file persistence helper shared by [SettingsBackupCodec] and
 * [RouteRepository]. Refuses symlinks and non-regular files, fsyncs temporary payloads before
 * rename, and preserves/recovers existing targets via `.bak` rollback on FAT/Windows filesystems.
 */
internal object AtomicJsonFileStore {
    private val pathLocks = Array(64) { Any() }

    private fun lockFor(file: File): Any {
        val key = runCatching { file.toPath().toAbsolutePath().normalize().toString() }.getOrElse { file.absolutePath }
        return pathLocks[(key.hashCode() and Int.MAX_VALUE) % pathLocks.size]
    }

    fun readAttributesNoFollow(file: File): BasicFileAttributes? =
        runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()

    fun isRegularNonSymlink(attrs: BasicFileAttributes?): Boolean =
        attrs != null && attrs.isRegularFile && !attrs.isSymbolicLink

    fun deleteRegularFileNoFollow(file: File): Boolean {
        val attrs = readAttributesNoFollow(file)
        if (!isRegularNonSymlink(attrs)) return false
        return runCatching { file.delete() }.getOrDefault(false)
    }

    /** Deep atomic write encapsulating parent validation, temp reaping, fsync, commit, and cleanup. */
    fun writeAtomicBytes(
        targetFile: File,
        bytes: ByteArray,
        onBeforeSync: (() -> Unit)? = null,
        commitRunner: ((commitAction: () -> Boolean) -> Boolean)? = null
    ): Boolean {
        val parent = prepareSafeWriteParent(targetFile) ?: return false
        DataFileSecurity.reapStaleTempFiles(parent, targetFile.name)
        val tmp = DataFileSecurity.uniqueTempFile(parent, targetFile.name)
        var tmpCreated = false
        return try {
            writeTempFileFsynced(tmp, bytes, onCreated = { tmpCreated = true }, onBeforeSync = onBeforeSync)
            val commitAction: () -> Boolean = { commitTempFileToTarget(parent, tmp, targetFile) }
            val committed = if (commitRunner != null) commitRunner(commitAction) else commitAction()
            if (committed) tmpCreated = false
            committed
        } catch (_: Exception) {
            false
        } finally {
            if (tmpCreated) deleteRegularFileNoFollow(tmp)
        }
    }

    fun readAtomicBytes(
        sourceFile: File,
        maxBytes: Int,
        validator: ((ByteArray) -> Boolean)? = null
    ): ByteArray? = readBoundedRegularBytes(sourceFile, maxBytes, validator)

    /** Strictly read-only bounded regular-file reader (NOFOLLOW, zero `.bak` recovery mutation). */
    fun readRegularBytesReadOnly(sourceFile: File, maxBytes: Int): ByteArray? = synchronized(lockFor(sourceFile)) {
        runCatching {
            if (maxBytes <= 0) return@runCatching null
            val parent = sourceFile.parentFile
            if (parent != null && Files.isSymbolicLink(parent.toPath())) return@runCatching null
            val attrs = readAttributesNoFollow(sourceFile) ?: return@runCatching null
            readVerifiedRegularFile(sourceFile, attrs, maxBytes)
        }.getOrNull()
    }

    /** Returns true when [file] is a regular non-symlink file or a regular non-symlink `.bak` recovery copy exists under a safe directory. */
    fun existsOrRecoverable(file: File): Boolean {
        val parent = file.parentFile ?: return false
        val ancestor = parent.parentFile
        if (ancestor != null && Files.isSymbolicLink(ancestor.toPath())) return false
        val parentAttrs = readAttributesNoFollow(parent)
        if (parentAttrs == null || !parentAttrs.isDirectory || parentAttrs.isSymbolicLink) return false
        val targetAttrs = readAttributesNoFollow(file)
        if (targetAttrs != null) return isRegularNonSymlink(targetAttrs)
        return isRegularNonSymlink(readAttributesNoFollow(File(parent, "${file.name}.bak")))
    }

    /**
     * Returns `true` when [file], its `.bak` sibling (when [file] is absent), its parent directory,
     * or immediate parent ancestor is a symlink or non-directory/non-regular hazard that must fail closed.
     */
    fun hasUnsafeCandidatePath(file: File): Boolean {
        val parent = file.parentFile ?: return false
        val ancestor = parent.parentFile
        if (ancestor != null) {
            if (Files.isSymbolicLink(ancestor.toPath())) return true
            val ancAttrs = readAttributesNoFollow(ancestor)
            if (ancAttrs != null && (!ancAttrs.isDirectory || ancAttrs.isSymbolicLink)) return true
        }
        if (Files.isSymbolicLink(parent.toPath())) return true
        val parentAttrs = readAttributesNoFollow(parent)
        if (parentAttrs != null && (!parentAttrs.isDirectory || parentAttrs.isSymbolicLink)) return true
        if (Files.isSymbolicLink(file.toPath())) return true
        val directAttrs = readAttributesNoFollow(file)
        if (directAttrs != null) return !isRegularNonSymlink(directAttrs)
        val bak = File(parent, "${file.name}.bak")
        if (Files.isSymbolicLink(bak.toPath())) return true
        val bakAttrs = readAttributesNoFollow(bak)
        return bakAttrs != null && !isRegularNonSymlink(bakAttrs)
    }

    /**
     * Crash-safe deletion under [lockFor]: removes `.bak` FIRST + fsyncs parent dir before deleting
     * [targetFile] so a partial failure or power cut can never resurrect stale `.bak` recovery data.
     */
    fun deleteFileAndBackupNoFollow(targetFile: File): Boolean = synchronized(lockFor(targetFile)) {
        val parent = targetFile.parentFile ?: return@synchronized false
        if (Files.isSymbolicLink(parent.toPath())) return@synchronized false
        val bak = File(parent, "${targetFile.name}.bak")
        if (Files.exists(bak.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!deleteRegularFileNoFollow(bak)) return@synchronized false
            DataFileSecurity.fsyncDirBestEffort(parent)
        }
        if (!Files.exists(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return@synchronized true
        val deleted = deleteRegularFileNoFollow(targetFile)
        if (deleted) DataFileSecurity.fsyncDirBestEffort(parent)
        deleted
    }

    fun prepareSafeWriteParent(targetFile: File): File? {
        val parent = targetFile.parentFile ?: return null
        val ancestor = parent.parentFile ?: parent
        if (Files.isSymbolicLink(ancestor.toPath()) ||
            Files.isSymbolicLink(parent.toPath()) ||
            Files.isSymbolicLink(targetFile.toPath())
        ) return null
        if (!parent.exists()) parent.mkdirs()
        val parentAttrs = readAttributesNoFollow(parent)
        if (parentAttrs == null || !parentAttrs.isDirectory || parentAttrs.isSymbolicLink) return null
        val existing = readAttributesNoFollow(targetFile)
        if (existing != null && !isRegularNonSymlink(existing)) return null
        val bak = File(parent, "${targetFile.name}.bak")
        if (Files.isSymbolicLink(File(parent, "${targetFile.name}.tmp").toPath()) ||
            Files.isSymbolicLink(bak.toPath())
        ) return null
        return parent
    }

    fun writeTempFileFsynced(
        tmp: File,
        bytes: ByteArray,
        onCreated: () -> Unit,
        onBeforeSync: (() -> Unit)? = null
    ) {
        FileChannel.open(
            tmp.toPath(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS
        ).use { ch ->
            onCreated()
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) ch.write(buf)
            onBeforeSync?.invoke()
            ch.force(true)
        }
    }

    fun commitTempFileToTarget(parent: File, tmp: File, targetFile: File): Boolean = synchronized(lockFor(targetFile)) {
        val bak = File(parent, "${targetFile.name}.bak")
        if (Files.isSymbolicLink(parent.toPath()) ||
            Files.isSymbolicLink(targetFile.toPath()) ||
            Files.isSymbolicLink(bak.toPath())
        ) return false
        val tmpAttrs = readAttributesNoFollow(tmp)
        if (!isRegularNonSymlink(tmpAttrs)) return false
        val targetAttrs = readAttributesNoFollow(targetFile)
        if (targetAttrs != null && !isRegularNonSymlink(targetAttrs)) return false
        if (tmp.renameTo(targetFile)) {
            DataFileSecurity.fsyncDirBestEffort(parent)
            if (deleteRegularFileNoFollow(bak)) {
                DataFileSecurity.fsyncDirBestEffort(parent)
            }
            return true
        }
        if (targetAttrs == null) return false
        replaceTargetViaBackup(parent, tmp, targetFile, bak)
    }

    private fun replaceTargetViaBackup(parent: File, tmp: File, targetFile: File, bak: File): Boolean {
        val preBak = readAttributesNoFollow(bak)
        if (preBak != null && !isRegularNonSymlink(preBak)) return false
        if (preBak != null) runCatching { bak.delete() }
        if (!targetFile.renameTo(bak)) return false
        if (tmp.renameTo(targetFile)) {
            DataFileSecurity.fsyncDirBestEffort(parent)
            deleteRegularFileNoFollow(bak)
            DataFileSecurity.fsyncDirBestEffort(parent)
            return true
        }
        // Roll back previous valid file so user never loses persisted state on FAT rename failure
        runCatching { bak.renameTo(targetFile) }
        return false
    }

    fun readBoundedRegularBytes(
        sourceFile: File,
        maxBytes: Int,
        validator: ((ByteArray) -> Boolean)? = null
    ): ByteArray? = synchronized(lockFor(sourceFile)) {
        runCatching {
            if (maxBytes <= 0) return@runCatching null
            val parent = sourceFile.parentFile
            if (parent != null && Files.isSymbolicLink(parent.toPath())) return@runCatching null
            val attrs = readAttributesNoFollow(sourceFile)
            if (attrs != null) {
                return@runCatching readVerifiedRegularFile(sourceFile, attrs, maxBytes)
            }
            // Recover valid .bak left behind by a FAT/Windows mid-replace power cut when targetFile is missing
            val bak = parent?.let { File(it, "${sourceFile.name}.bak") } ?: return@runCatching null
            val bakAttrs = readAttributesNoFollow(bak) ?: return@runCatching null
            val recovered = readVerifiedRegularFile(bak, bakAttrs, maxBytes) ?: return@runCatching null
            if (validator != null && !validator(recovered)) return@runCatching null
            try {
                // Non-overwriting move guarantees a concurrently committed newer target is never clobbered
                Files.move(bak.toPath(), sourceFile.toPath())
                DataFileSecurity.fsyncDirBestEffort(parent)
                recovered
            } catch (_: FileAlreadyExistsException) {
                val liveAttrs = readAttributesNoFollow(sourceFile)
                if (liveAttrs != null) readVerifiedRegularFile(sourceFile, liveAttrs, maxBytes) else recovered
            } catch (_: Exception) {
                recovered
            }
        }.getOrNull()
    }

    private fun readVerifiedRegularFile(file: File, attrs: BasicFileAttributes, maxBytes: Int): ByteArray? {
        if (!isRegularNonSymlink(attrs) || attrs.size() !in 1L..maxBytes.toLong()) return null
        return Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            readStreamExactBounded(input, maxBytes)
        }
    }

    private fun readStreamExactBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val chunkSize = minOf(maxBytes, 8_192)
        val out = ByteArrayOutputStream(chunkSize)
        val chunk = ByteArray(chunkSize)
        val limit = maxBytes.toLong()
        var total = 0L
        while (true) {
            val remaining = limit - total
            if (remaining == 0L) {
                return if (input.read() >= 0) null else out.toByteArray()
            }
            val toRead = if (remaining > chunk.size.toLong()) chunk.size else remaining.toInt()
            val read = input.read(chunk, 0, toRead)
            if (read <= 0) break
            total += read.toLong()
            out.write(chunk, 0, read)
        }
        return if (total == 0L) null else out.toByteArray()
    }
}

/**
 * Shared surrogate-safe Unicode display text sanitizer for `data/` labels (vehicle name, app labels,
 * route labels, and cached weather text). Strips BiDi/format controls, noncharacters, C1 controls,
 * private-use/unpaired surrogates, collapses control/whitespace to single ASCII space, preserves
 * unassigned code points for Android 9 emoji forward-compat, and rejects mark-only invisible strings.
 */
internal object DataTextSanitizer {
    const val MAX_APP_LABEL_LEN = 64

    fun sanitizeDisplayText(raw: String?, maxLen: Int, maxScanChars: Int = 512): String {
        if (raw.isNullOrEmpty() || maxLen <= 0 || maxScanChars <= 0) return ""
        val scanLimit = minOf(raw.length, maxScanChars)
        val sb = StringBuilder(minOf(scanLimit, maxLen))
        var prevSpace = true
        var i = 0
        while (i < scanLimit) {
            val ch = raw[i]
            val cp: Int
            if (ch.isHighSurrogate()) {
                if (i + 1 < scanLimit && raw[i + 1].isLowSurrogate()) {
                    cp = Character.toCodePoint(ch, raw[i + 1])
                    i += 2
                } else {
                    i++; continue
                }
            } else if (ch.isLowSurrogate()) {
                i++; continue
            } else {
                cp = ch.code
                i++
            }
            val type = Character.getType(cp)
            if (isUnicodeNoncharacter(cp) || isInvisibleFiller(cp) || cp == 0x034F || cp in 0xE0100..0xE01EF ||
                type == Character.FORMAT.toInt() || type == Character.PRIVATE_USE.toInt() ||
                type == Character.SURROGATE.toInt()
            ) continue
            if (cp < 0x20 || cp == 0x7F || Character.isISOControl(cp) || type == Character.CONTROL.toInt() ||
                Character.isWhitespace(cp) || type == Character.SPACE_SEPARATOR.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
            ) {
                if (!prevSpace) {
                    if (sb.length < maxLen) { sb.append(' '); prevSpace = true } else break
                }
                continue
            }
            val charCount = Character.charCount(cp)
            if (sb.length + charCount > maxLen) break
            sb.appendCodePoint(cp)
            prevSpace = false
        }
        val candidate = sb.toString().trimEnd(' ')
        return if (candidate.isEmpty() || !hasVisibleCodePoint(candidate)) "" else candidate
    }

    private fun isUnicodeNoncharacter(cp: Int): Boolean =
        cp in 0xFDD0..0xFDEF || (cp and 0xFFFF) >= 0xFFFE

    private fun isInvisibleFiller(cp: Int): Boolean =
        cp == 0x2800 || cp == 0x3164 || cp == 0xFFA0 || cp == 0x115F || cp == 0x1160

    private fun hasVisibleCodePoint(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val type = Character.getType(cp)
            if (cp != ' '.code && type != Character.SPACE_SEPARATOR.toInt() &&
                type != Character.NON_SPACING_MARK.toInt() && type != Character.ENCLOSING_MARK.toInt() &&
                type != Character.COMBINING_SPACING_MARK.toInt()
            ) return true
            i += Character.charCount(cp)
        }
        return false
    }
}

/** Shared leaf tile coordinate, key packing, canonical segment & offline-miss epoch guards (keeps `data/` intra-package graph acyclic). */
internal object DataTileGuards {
    fun isValidTileCoord(z: Int, x: Int, y: Int): Boolean {
        if (z !in 0..22) return false
        val limit = 1 shl z
        return x in 0 until limit && y in 0 until limit
    }

    fun shouldRecordOfflineMiss(externalReadyAtStart: Boolean, storageGenAtStart: Int, currentStorageGen: Int): Boolean =
        externalReadyAtStart && storageGenAtStart == currentStorageGen

    fun packTileKey(z: Int, x: Int, y: Int): Long =
        ((z.toLong() and 0x3FL) shl 48) or
            ((x.toLong() and 0xFFFFFFL) shl 24) or
            (y.toLong() and 0xFFFFFFL)

    fun unpackZ(packed: Long): Int = ((packed ushr 48) and 0x3FL).toInt()
    fun unpackX(packed: Long): Int = ((packed ushr 24) and 0xFFFFFFL).toInt()
    fun unpackY(packed: Long): Int = (packed and 0xFFFFFFL).toInt()

    /** Parses strictly canonical base-10 non-negative tile path segments ("0" or "[1-9][0-9]*", <= 8 digits). */
    fun parseCanonicalNonNegInt(segment: String): Int? {
        val len = segment.length
        if (len == 0 || len > 8) return null
        if (len > 1 && segment[0] == '0') return null
        var acc = 0
        for (i in 0 until len) {
            val ch = segment[i]
            if (ch !in '0'..'9') return null
            acc = acc * 10 + (ch - '0')
        }
        return acc
    }
}

internal enum class NoMediaEnsureResult { FAILED, ALREADY_PRESENT, CREATED_NOW }

internal class CachedTileMeta(
    val file: File,
    val length: Long,
    val lastModified: Long,
    val packedKey: Long = -1L,
    var evicted: Boolean = false
)

internal class PruneScanResult(
    val entries: ArrayList<CachedTileMeta>,
    val totalBytes: Long,
    val totalOverflowed: Boolean,
    val reapedTmpCount: Int,
    val scanTruncated: Boolean,
    val cancelled: Boolean = false
)

internal class PruneSummary(
    val totalRemoved: Int,
    val remainingBytes: Long,
    val remainingCount: Int,
    val survivingKeys: HashMap<Long, Int>,
    val evictedKeys: ArrayList<Long>,
    val scanTruncated: Boolean,
    val succeeded: Boolean = true
)

/** Stateless disk-cache directory pruner & `.nomedia` guard (keeps `TileDiskCache` focused on live state/indexing). */
internal object TileDiskPruner {
    private const val MAX_PRUNE_DEPTH = 3 // matches {z}/{x}/{y}.png
    private const val NOMEDIA_FILENAME = ".nomedia"
    private const val PRUNE_META_FILENAME = ".prune_meta"
    private const val MAX_PRUNE_META_BYTES = 128L
    private const val FUTURE_TMP_SKEW_MS = 300_000L
    private const val UNKNOWN_BYTES = -1L
    private const val UNKNOWN_COUNT = -1

    /** Reads persisted `(lastPruneEpochMs, approxBytes, approxFileCount)` without following symlinks. */
    fun readPruneMeta(root: File, nowEpochMs: Long): LongArray? = runCatching {
        val metaFile = File(root, PRUNE_META_FILENAME)
        val attrs = readAttributesNoFollow(metaFile) ?: return@runCatching null
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.size() !in 1L..MAX_PRUNE_META_BYTES) return@runCatching null
        val text = Files.newInputStream(metaFile.toPath(), LinkOption.NOFOLLOW_LINKS).use { it.readBytes().toString(Charsets.UTF_8) }.trim()
        val parts = text.split(' ')
        if (parts.size != 3) return@runCatching null
        val epoch = parts[0].toLongOrNull() ?: return@runCatching null
        val bytes = parts[1].toLongOrNull() ?: return@runCatching null
        val count = parts[2].toLongOrNull() ?: return@runCatching null
        val maxEpoch = if (nowEpochMs > Long.MAX_VALUE - FUTURE_TMP_SKEW_MS) Long.MAX_VALUE else nowEpochMs + FUTURE_TMP_SKEW_MS
        if (epoch < 0L || epoch > maxEpoch || bytes < 0L || count < 0L) null else longArrayOf(epoch, bytes, count)
    }.getOrNull()

    /** Atomically persists `(lastPruneEpochMs, approxBytes, approxFileCount)` inside [root] with fsync and NOFOLLOW checks. */
    fun writePruneMeta(root: File, epochMs: Long, approxBytes: Long, approxCount: Int) {
        if (approxBytes < 0L || approxCount < 0 || isSymbolicLinkSafe(root)) return
        val target = File(root, PRUNE_META_FILENAME)
        val payload = "${epochMs.coerceAtLeast(0L)} $approxBytes $approxCount\n".toByteArray(Charsets.UTF_8)
        AtomicJsonFileStore.writeAtomicBytes(target, payload)
    }

    fun saturatingAddBytes(a: Long, b: Long): Long {
        val safeA = a.coerceAtLeast(0L); val safeB = b.coerceAtLeast(0L)
        return if (safeB > Long.MAX_VALUE - safeA) Long.MAX_VALUE else safeA + safeB
    }

    fun computePruneTargetBytes(maxBytes: Long): Long =
        (maxBytes / 100L) * 85L + ((maxBytes % 100L) * 85L) / 100L

    fun isSymbolicLinkSafe(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

    fun readAttributesNoFollow(file: File): BasicFileAttributes? =
        runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()

    fun ensureSafeSubdir(dir: File): Boolean {
        if (isSymbolicLinkSafe(dir)) return false
        readAttributesNoFollow(dir)?.let { return it.isDirectory && !it.isSymbolicLink }
        if (!dir.mkdirs() && !dir.exists()) return false
        val created = readAttributesNoFollow(dir)
        return created != null && created.isDirectory && !created.isSymbolicLink
    }

    fun parsePackedTileKey(root: File, file: File): Long {
        val yName = file.name
        if (!yName.endsWith(".png")) return -1L
        val y = DataTileGuards.parseCanonicalNonNegInt(yName.substring(0, yName.length - 4)) ?: return -1L
        val xDir = file.parentFile ?: return -1L
        val zDir = xDir.parentFile ?: return -1L
        if (zDir.parentFile != root) return -1L
        val x = DataTileGuards.parseCanonicalNonNegInt(xDir.name) ?: return -1L
        val z = DataTileGuards.parseCanonicalNonNegInt(zDir.name) ?: return -1L
        return if (DataTileGuards.isValidTileCoord(z, x, y)) DataTileGuards.packTileKey(z, x, y) else -1L
    }

    fun pruneDirectoryWithSummary(
        root: File, maxBytes: Long, maxScanFiles: Int,
        staleTmpAgeMs: Long, nowEpochMs: Long, minReclaimBytes: Long, minRetentionMs: Long,
        isCancelled: () -> Boolean = { false },
        forceEvictFresh: Boolean = false
    ): PruneSummary {
        val aborted = PruneSummary(0, UNKNOWN_BYTES, UNKNOWN_COUNT, HashMap(0), ArrayList(0), false, succeeded = false)
        val rootAttrs = readAttributesNoFollow(root)
        if (rootAttrs == null || !rootAttrs.isDirectory || rootAttrs.isSymbolicLink || maxBytes < 0L || maxScanFiles <= 0) return aborted
        return try {
            val touchedParents = HashSet<File>()
            val safeStale = staleTmpAgeMs.coerceAtLeast(0L)
            val staleTmpCutoff = if (nowEpochMs < Long.MIN_VALUE + safeStale) Long.MIN_VALUE else nowEpochMs - safeStale
            val futureTmpThreshold = if (nowEpochMs > Long.MAX_VALUE - FUTURE_TMP_SKEW_MS) Long.MAX_VALUE else nowEpochMs + FUTURE_TMP_SKEW_MS
            val scan = scanCacheDirectory(root, maxScanFiles, staleTmpCutoff, futureTmpThreshold, touchedParents, isCancelled)
            if (scan.cancelled || isCancelled()) return aborted
            val evictedKeys = ArrayList<Long>()
            val evicted = evictExcessEntries(scan, maxBytes, maxScanFiles, minReclaimBytes, nowEpochMs, minRetentionMs, touchedParents, evictedKeys, isCancelled, forceEvictFresh)
            if (isCancelled()) return aborted
            cleanupTouchedParents(touchedParents, root)
            val surviving = HashMap<Long, Int>((scan.entries.size - evicted).coerceAtLeast(0))
            var remBytes = 0L; var remCount = 0
            for (entry in scan.entries) {
                if (entry.evicted) continue
                remBytes = saturatingAddBytes(remBytes, entry.length)
                remCount++
                if (entry.packedKey != -1L) surviving[entry.packedKey] = entry.length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
            PruneSummary(scan.reapedTmpCount + evicted, remBytes, remCount, surviving, evictedKeys, scan.scanTruncated, succeeded = true)
        } catch (_: Exception) {
            aborted
        }
    }

    private fun scanCacheDirectory(
        root: File, maxScanFiles: Int, staleTmpCutoff: Long, futureTmpThreshold: Long,
        touchedParents: HashSet<File>, isCancelled: () -> Boolean
    ): PruneScanResult {
        val entries = ArrayList<CachedTileMeta>()
        var totalBytes = 0L; var totalOverflowed = false; var visited = 0L; var reapedTmp = 0; var truncated = false
        val maxVisited = (maxScanFiles.toLong() * 4L).coerceAtLeast(1_000L)
        val walk = root.walkTopDown().maxDepth(MAX_PRUNE_DEPTH).onEnter { dir -> !isCancelled() && (dir == root || !isSymbolicLinkSafe(dir)) }
        for (f in walk) {
            if (isCancelled()) return PruneScanResult(entries, totalBytes, totalOverflowed, reapedTmp, truncated, cancelled = true)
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
        touchedParents: HashSet<File>, evictedKeys: ArrayList<Long>, isCancelled: () -> Boolean,
        forceEvictFresh: Boolean = false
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
        val protectFresh = !needsReclaim && !forceEvictFresh && minRetentionMs > 0L
        for (idx in entries.indices) {
            if (isCancelled()) break
            val done = (!overBytes || totalBytes <= targetBytes) &&
                (!capReached || remainingCount <= targetCount) &&
                (!needsReclaim || reclaimedBytes >= minReclaimBytes)
            if (done) break
            val entry = entries[idx]
            if (protectFresh && nowEpochMs >= entry.lastModified && (nowEpochMs - entry.lastModified) < minRetentionMs) continue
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
        val stopPath = runCatching { root.toPath().toAbsolutePath().normalize() }.getOrNull() ?: return
        for (dir in touchedParents) {
            if (removeIfEmpty(dir, stopPath)) dir.parentFile?.let { removeIfEmpty(it, stopPath) }
        }
    }

    private fun removeIfEmpty(dir: File, stopAtPath: Path): Boolean {
        val dirPath = runCatching { dir.toPath().toAbsolutePath().normalize() }.getOrNull() ?: return false
        if (dirPath == stopAtPath || !dirPath.startsWith(stopAtPath) || isSymbolicLinkSafe(dir) || !dir.isDirectory) return false
        val children = dir.list()
        return if (children != null && children.isEmpty()) runCatching { dir.delete() }.getOrDefault(false) else false
    }

    fun ensureNoMediaMarker(dir: File): NoMediaEnsureResult = try {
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

    fun buildMediaStoreDescendantLikePattern(dirPath: String): String? {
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
