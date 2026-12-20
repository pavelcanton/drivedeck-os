package tools.hulauncher.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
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

/** Shared leaf tile coordinate & offline-miss epoch guards (keeps `data/` intra-package graph acyclic). */
internal object DataTileGuards {
    fun isValidTileCoord(z: Int, x: Int, y: Int): Boolean {
        if (z !in 0..22) return false
        val limit = 1 shl z
        return x in 0 until limit && y in 0 until limit
    }

    fun shouldRecordOfflineMiss(externalReadyAtStart: Boolean, storageGenAtStart: Int, currentStorageGen: Int): Boolean =
        externalReadyAtStart && storageGenAtStart == currentStorageGen
}
