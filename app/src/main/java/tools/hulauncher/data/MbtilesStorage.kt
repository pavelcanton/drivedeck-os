package tools.hulauncher.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Log
import androidx.core.content.ContextCompat
import tools.hulauncher.automotive.MbtilesDiagnosticCode
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Owns embedded Siberia MBTiles zero-copy extraction (stamped by constant map asset version +
 * exact size rather than `VERSION_CODE` so app updates never rewrite 12.34 MiB WebP unnecessarily)
 * and external `/sdcard` user MBTiles TOCTOU-safe staging into `noBackupFilesDir/ext_mbtiles_stage/`
 * (`<= 512 MiB` cap, `>= fileSize + 256 MiB` free margin, `mmap_size=0`, full `sqlite_master` allowlist).
 */
internal class MbtilesStorage(
    private val appContext: Context,
    private val assetSizeProvider: (() -> Long)? = null,
    private val assetCopier: ((File, () -> Unit) -> Unit)? = null,
    private val externalCandidatesProvider: (() -> List<File>)? = null,
    private val freeSpaceProvider: ((File) -> Long)? = null,
    private val maxExternalBytes: Long = MAX_EXTERNAL_MBTILES_BYTES,
    private val externalArchiveValidator: ((File) -> Boolean)? = null,
    private val externalTileCountProvider: ((File, MbtilesReader) -> Int)? = null,
    private val storagePermissionChecker: (() -> Boolean)? = null
) : Closeable {
    internal constructor(
        appContext: Context,
        assetSizeProvider: (() -> Long)?,
        assetCopier: ((File, () -> Unit) -> Unit)?,
        externalCandidatesProvider: (() -> List<File>)?,
        freeSpaceProvider: ((File) -> Long)?,
        maxExternalBytes: Long,
        externalArchiveValidator: ((File) -> Boolean)?
    ) : this(appContext, assetSizeProvider, assetCopier, externalCandidatesProvider, freeSpaceProvider, maxExternalBytes, externalArchiveValidator, null, null)

    // Strict lock ordering: embeddedMountLock -> storageLock, stageLock -> storageLock (disjoint outer locks)
    private val storageLock = Any()
    private val stageLock = Any()
    private val embeddedMountLock = Any()

    @Volatile private var closed = false
    @Volatile private var embeddedReader: MbtilesReader? = null
    @Volatile private var externalReader: MbtilesReader? = null
    @Volatile private var externalStagedStamp: String? = null
    @Volatile var externalDiagnosticCode: MbtilesDiagnosticCode = MbtilesDiagnosticCode.UNVALIDATED
        private set
    @Volatile var externalTileCount: Int = 0
        private set
    @Volatile private var lastStageFailureCode: MbtilesDiagnosticCode = MbtilesDiagnosticCode.CORRUPT_SQLITE

    private data class StagedExternal(val file: File, val stamp: String)

    val isEmbeddedAvailable: Boolean
        get() = !closed && embeddedReader?.isAvailable == true

    val isExternalAvailable: Boolean
        get() = !closed && externalReader?.isAvailable == true

    fun runtimeExternalDiagnostic(): MbtilesDiagnosticCode = synchronized(storageLock) {
        val reader = externalReader
        if (reader != null && (reader.isCorrupt || !reader.isAvailable)) {
            MbtilesDiagnosticCode.CORRUPT_SQLITE
        } else {
            externalDiagnosticCode
        }
    }

    fun mountEmbedded(forceReprobe: Boolean) {
        if (closed) return
        synchronized(embeddedMountLock) {
            if (closed) return
            val embeddedDir = File(appContext.filesDir, "map")
            embeddedDir.mkdirs()
            val targetDb = File(embeddedDir, EMBEDDED_DB_FILENAME)
            val stampFile = File(embeddedDir, EMBEDDED_STAMP_FILENAME)

            val expectedAssetSize = assetSizeProvider?.invoke() ?: runCatching {
                appContext.assets.openFd(EMBEDDED_ASSET_PATH).use { it.length }
            }.getOrDefault(-1L)
            val expectedStamp = "$EMBEDDED_ASSET_VERSION:$expectedAssetSize"
            val currentStamp = runCatching {
                if (stampFile.exists()) stampFile.readText().trim() else ""
            }.getOrDefault("")

            val readerCorrupt = synchronized(storageLock) {
                if (closed) return
                embeddedReader?.isCorrupt == true
            }
            val needsExtract = !targetDb.exists() ||
                currentStamp != expectedStamp ||
                (expectedAssetSize > 0L && targetDb.length() != expectedAssetSize) ||
                targetDb.length() < 100_000L ||
                !MbtilesReader.hasValidSafeSqliteHeader(targetDb, rejectWal = false) ||
                readerCorrupt

            var extractSucceeded = !needsExtract
            if (needsExtract) {
                val oldEmbedded = synchronized(storageLock) {
                    if (closed) return
                    embeddedReader.also { embeddedReader = null }
                }
                oldEmbedded?.close()
                reapStaleStagingFiles(embeddedDir, EMBEDDED_DB_FILENAME, EMBEDDED_STAMP_FILENAME)

                val tmpFile = DataFileSecurity.uniqueTempFile(embeddedDir, EMBEDDED_DB_FILENAME)
                var tmpCreated = false
                try {
                    if (assetCopier != null) {
                        assetCopier.invoke(tmpFile) { tmpCreated = true }
                    } else {
                        copyEmbeddedAssetZeroCopy(tmpFile) { tmpCreated = true }
                    }
                    if (!closed &&
                        MbtilesReader.hasValidSafeSqliteHeader(tmpFile, rejectWal = false) &&
                        replaceFileAtomically(tmpFile, targetDb)
                    ) {
                        tmpCreated = false
                        extractSucceeded = true
                        writeStampAtomically(stampFile, expectedStamp)
                        cleanupObsoleteDbFiles(embeddedDir)
                    } else if (!closed) {
                        Log.e(TAG, "Failed to replace embedded MBTiles atomically")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to extract embedded MBTiles: ${e.javaClass.simpleName}")
                } finally {
                    if (tmpCreated && isRegularNonSymlink(tmpFile)) {
                        runCatching { tmpFile.delete() }
                    }
                }
            }

            synchronized(storageLock) {
                if (closed) return
                if (extractSucceeded && embeddedReader == null && targetDb.exists() && targetDb.canRead()) {
                    embeddedReader = MbtilesReader(targetDb, isExternal = false)
                } else if (extractSucceeded && forceReprobe && embeddedReader?.isAvailable != true) {
                    embeddedReader?.resetFailure()
                }
            }
        }
    }

    /**
     * Validates and atomically stages the external `/sdcard` MBTiles into private `noBackupFilesDir`
     * OUTSIDE [storageLock] so embedded/disk-cache operations are never blocked by SD copy I/O.
     */
    internal fun prepareExternalMbtiles(): File? = prepareExternalMbtilesWithStamp()?.file

    /**
     * Stages and eagerly validates external `/sdcard` MBTiles candidates, falling through invalid
     * archives to subsequent candidates and deleting obsolete staged copies when none remain.
     *
     * @return `true` iff external MBTiles state changed (added, removed, or replaced in-place).
     */
    fun probeExternal(forceReprobe: Boolean): Boolean {
        if (closed) return false
        synchronized(stageLock) {
            if (closed) return false
            val prevStamp: String?
            val hadReaderBefore: Boolean
            val wasHealthyBefore: Boolean
            synchronized(storageLock) {
                if (closed) return false
                prevStamp = externalStagedStamp
                hadReaderBefore = externalReader != null
                wasHealthyBefore = externalReader?.let { it.isAvailable && !it.isCorrupt } == true
            }

            val forceRestage = forceReprobe || (hadReaderBefore && !wasHealthyBefore)
            val candidates = externalCandidatesProvider?.invoke() ?: externalCandidateFiles()
            var mountedReader: MbtilesReader? = null
            var mountedStamp: String? = null
            var mountedTileCount = 0
            var reusedExisting = false
            var lastDiag: MbtilesDiagnosticCode = MbtilesDiagnosticCode.MISSING_FILE

            for (candidate in candidates) {
                if (closed) break
                val preDiag = diagnoseExternalCandidate(candidate, maxExternalBytes)
                if (preDiag != null) {
                    if (lastDiag == MbtilesDiagnosticCode.MISSING_FILE || preDiag != MbtilesDiagnosticCode.MISSING_FILE) {
                        lastDiag = preDiag
                    }
                    continue
                }
                val staged = stageExternalCandidateLocked(candidate, forceRestage = forceRestage)
                if (staged == null) {
                    lastDiag = lastStageFailureCode
                    continue
                }

                val canReuse = synchronized(storageLock) {
                    if (!closed &&
                        !forceReprobe &&
                        externalStagedStamp == staged.stamp &&
                        externalReader?.let { it.isAvailable && !it.isCorrupt } == true
                    ) {
                        externalDiagnosticCode = MbtilesDiagnosticCode.OK
                        true
                    } else false
                }
                if (canReuse) {
                    reusedExisting = true
                    mountedStamp = staged.stamp
                    break
                }

                val candidateReader = MbtilesReader(staged.file, isExternal = true)
                val valid = validateStagedExternalArchive(staged.file, candidateReader)
                if (valid) {
                    val countProvider = externalTileCountProvider
                    val checkCount = countProvider != null || externalArchiveValidator == null
                    val count = when {
                        countProvider != null ->
                            runCatching { countProvider.invoke(staged.file, candidateReader) }.getOrDefault(0)
                        externalArchiveValidator == null ->
                            runCatching { candidateReader.getTileCount() }.getOrDefault(0)
                        else -> 0
                    }
                    if (!checkCount || count > 0) {
                        mountedReader = candidateReader
                        mountedStamp = staged.stamp
                        mountedTileCount = count
                        break
                    }
                    lastDiag = MbtilesDiagnosticCode.EMPTY_TILES
                } else {
                    lastDiag = MbtilesDiagnosticCode.CORRUPT_SQLITE
                }
                candidateReader.close()
                closeActiveExternalReaderLocked()
                cleanupStagedExternalFilesLocked()
            }

            if (closed) {
                mountedReader?.close()
                return false
            }
            if (reusedExisting) return false

            if (mountedReader != null && mountedStamp != null) {
                val oldExternal: MbtilesReader?
                val changed: Boolean
                synchronized(storageLock) {
                    if (closed) {
                        mountedReader.close()
                        return false
                    }
                    oldExternal = externalReader
                    externalReader = mountedReader
                    externalStagedStamp = mountedStamp
                    externalTileCount = mountedTileCount
                    externalDiagnosticCode = MbtilesDiagnosticCode.OK
                    changed = !wasHealthyBefore || prevStamp != mountedStamp
                }
                oldExternal?.close()
                return changed
            }

            val oldExternal: MbtilesReader?
            val removed: Boolean
            synchronized(storageLock) {
                if (closed) return false
                oldExternal = externalReader
                externalReader = null
                externalStagedStamp = null
                externalTileCount = 0
                externalDiagnosticCode = lastDiag
                removed = hadReaderBefore || prevStamp != null
            }
            oldExternal?.close()
            if (!closed) cleanupStagedExternalFilesLocked()
            return removed
        }
    }

    private fun diagnoseExternalCandidate(candidate: File, maxBytes: Long): MbtilesDiagnosticCode? {
        val parent = candidate.parentFile
        if (parent != null && Files.isSymbolicLink(parent.toPath())) return MbtilesDiagnosticCode.SYMLINK_BLOCKED
        if (Files.isSymbolicLink(candidate.toPath())) return MbtilesDiagnosticCode.SYMLINK_BLOCKED
        if (!hasExternalReadPermission()) return MbtilesDiagnosticCode.PERMISSION_DENIED
        if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return if (hasUnreadableAncestor(parent)) {
                MbtilesDiagnosticCode.PERMISSION_DENIED
            } else {
                MbtilesDiagnosticCode.MISSING_FILE
            }
        }
        val attrs = try {
            Files.readAttributes(candidate.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: AccessDeniedException) {
            return MbtilesDiagnosticCode.PERMISSION_DENIED
        } catch (_: SecurityException) {
            return MbtilesDiagnosticCode.PERMISSION_DENIED
        } catch (_: Exception) {
            null
        }
        if (!candidate.canRead()) return MbtilesDiagnosticCode.PERMISSION_DENIED
        if (attrs == null || !attrs.isRegularFile || attrs.isSymbolicLink) return MbtilesDiagnosticCode.CORRUPT_SQLITE
        val size = attrs.size()
        if (size > maxBytes) return MbtilesDiagnosticCode.OVERSIZE_ARCHIVE
        if (size < MIN_SQLITE_BYTES) return MbtilesDiagnosticCode.CORRUPT_SQLITE
        if (MbtilesReader.isWalModeSqliteHeader(candidate)) return MbtilesDiagnosticCode.WAL_UNSUPPORTED
        return if (isValidExternalArchiveCandidate(candidate, maxBytes)) null else MbtilesDiagnosticCode.CORRUPT_SQLITE
    }

    internal fun checkExternalReadPermission(sdkInt: Int, targetSdkVersion: Int): Boolean {
        if (shouldBypassLegacyExternalReadCheck(sdkInt, targetSdkVersion)) return true
        return runCatching {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_DENIED
        }.getOrDefault(true)
    }

    private fun hasExternalReadPermission(): Boolean {
        storagePermissionChecker?.let { return it.invoke() }
        if (externalCandidatesProvider != null) return true
        val targetSdk = runCatching { appContext.applicationInfo?.targetSdkVersion ?: 28 }.getOrDefault(28)
        return checkExternalReadPermission(Build.VERSION.SDK_INT, targetSdk)
    }

    private fun hasUnreadableAncestor(startDir: File?): Boolean {
        var cur = startDir
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur.exists()) {
                if (!cur.canRead() || !cur.canExecute()) return true
                val denied = try {
                    Files.newDirectoryStream(cur.toPath()).use { }
                    false
                } catch (_: AccessDeniedException) {
                    true
                } catch (_: Exception) {
                    false
                }
                if (denied) return true
                return false
            }
            val next = cur.parentFile
            if (next == null || next == cur) break
            cur = next
            depth++
        }
        return false
    }

    private fun validateStagedExternalArchive(stagedFile: File, reader: MbtilesReader): Boolean =
        if (externalArchiveValidator != null) {
            try {
                externalArchiveValidator.invoke(stagedFile)
            } catch (e: Exception) {
                DataNetSecurity.warn(TAG, "External archive validator failed: ${e.javaClass.simpleName}")
                false
            }
        } else {
            reader.validateOpenable()
        }

    private fun closeActiveExternalReaderLocked() {
        val oldExternal = synchronized(storageLock) {
            val prev = externalReader
            externalReader = null
            externalStagedStamp = null
            externalTileCount = 0
            prev
        }
        oldExternal?.close()
    }

    private fun cleanupStagedExternalFilesLocked() {
        val stageDir = resolveExistingExternalStageDir() ?: return
        deleteRegularFileNoFollowSafe(File(stageDir, STAGED_EXTERNAL_FILENAME))
        deleteRegularFileNoFollowSafe(File(stageDir, STAGED_EXTERNAL_STAMP_FILENAME))
        deleteRegularFileNoFollowSafe(File(stageDir, "$STAGED_EXTERNAL_FILENAME.bak"))
        deleteRegularFileNoFollowSafe(File(stageDir, "$STAGED_EXTERNAL_STAMP_FILENAME.bak"))
        DataFileSecurity.reapStaleTempFiles(stageDir, STAGED_EXTERNAL_FILENAME, staleAgeMs = 0L)
        DataFileSecurity.reapStaleTempFiles(stageDir, STAGED_EXTERNAL_STAMP_FILENAME, staleAgeMs = 0L)
    }

    private fun resolveExistingExternalStageDir(): File? {
        val baseDir = runCatching { appContext.noBackupFilesDir }.getOrNull() ?: appContext.filesDir
        val stageDir = File(baseDir, EXTERNAL_STAGE_DIR_NAME)
        val attrs = readAttributesNoFollow(stageDir) ?: return null
        return if (attrs.isDirectory && !attrs.isSymbolicLink) stageDir else null
    }

    private fun deleteRegularFileNoFollowSafe(file: File) {
        if (isRegularNonSymlink(file)) {
            runCatching { file.delete() }
        }
    }

    fun getEmbeddedTile(z: Int, x: Int, y: Int): ByteArray? =
        if (closed) null else embeddedReader?.getTile(z, x, y)

    fun getExternalTile(z: Int, x: Int, y: Int): ByteArray? =
        if (closed) null else externalReader?.getTile(z, x, y)

    fun getEmbeddedTileCount(): Int =
        if (closed) 0 else embeddedReader?.getTileCount() ?: 0

    override fun close() {
        val oldExternal: MbtilesReader?
        val oldEmbedded: MbtilesReader?
        synchronized(storageLock) {
            closed = true
            oldExternal = externalReader
            oldEmbedded = embeddedReader
            externalReader = null
            embeddedReader = null
            externalStagedStamp = null
            externalTileCount = 0
        }
        oldExternal?.close()
        oldEmbedded?.close()
    }

    private fun prepareExternalMbtilesWithStamp(): StagedExternal? {
        if (closed) return null
        synchronized(stageLock) {
            if (closed) return null
            val candidates = externalCandidatesProvider?.invoke() ?: externalCandidateFiles()
            for (candidate in candidates) {
                if (closed) return null
                if (!isValidExternalArchiveCandidate(candidate, maxExternalBytes)) continue
                val staged = stageExternalCandidateLocked(candidate)
                if (staged != null) return staged
            }
            return null
        }
    }

    private fun reapStaleStagingFiles(dir: File, vararg baseNames: String) {
        for (base in baseNames) {
            DataFileSecurity.reapStaleTempFiles(dir, base, staleAgeMs = 0L)
            deleteRegularFileNoFollowSafe(File(dir, "$base.bak"))
        }
    }

    private fun stageExternalCandidateLocked(candidate: File, forceRestage: Boolean = false): StagedExternal? {
        lastStageFailureCode = MbtilesDiagnosticCode.CORRUPT_SQLITE
        val srcAttrs = readAttributesNoFollow(candidate) ?: return null
        val srcSize = srcAttrs.size()
        if (!srcAttrs.isRegularFile || srcAttrs.isSymbolicLink || srcSize < MIN_SQLITE_BYTES || srcSize > maxExternalBytes) {
            if (srcSize > maxExternalBytes) lastStageFailureCode = MbtilesDiagnosticCode.OVERSIZE_ARCHIVE
            Log.w(TAG, "Skipping external MBTiles exceeding size/type guard (size=$srcSize)")
            return null
        }
        val stageDir = resolveExternalStageDir() ?: return null
        val targetStaged = File(stageDir, STAGED_EXTERNAL_FILENAME)
        val stampFile = File(stageDir, STAGED_EXTERNAL_STAMP_FILENAME)
        val srcMtimeMs = srcAttrs.lastModifiedTime().toMillis()
        val expectedStamp = "${candidate.absolutePath}|$srcSize|$srcMtimeMs"
        if (!forceRestage && isStagedCopyCurrent(targetStaged, stampFile, srcSize, expectedStamp)) {
            return StagedExternal(targetStaged, expectedStamp)
        }
        reapStaleStagingFiles(stageDir, STAGED_EXTERNAL_FILENAME, STAGED_EXTERNAL_STAMP_FILENAME)
        val requiredBytes = saturatingAddBytes(srcSize, EXTERNAL_FREE_SPACE_MARGIN_BYTES)
        var freeBytes = availableBytesForStaging(stageDir)
        if (freeBytes < requiredBytes) {
            val existingAttrs = readAttributesNoFollow(targetStaged)
            val reclaimable = if (existingAttrs != null && existingAttrs.isRegularFile && !existingAttrs.isSymbolicLink) {
                existingAttrs.size().coerceAtLeast(0L)
            } else 0L
            if (reclaimable > 0L && saturatingAddBytes(freeBytes, reclaimable) >= requiredBytes) {
                closeActiveExternalReaderLocked()
                deleteRegularFileNoFollowSafe(targetStaged)
                deleteRegularFileNoFollowSafe(stampFile)
                reapStaleStagingFiles(stageDir, STAGED_EXTERNAL_FILENAME, STAGED_EXTERNAL_STAMP_FILENAME)
                freeBytes = availableBytesForStaging(stageDir)
            }
        }
        if (freeBytes < requiredBytes) {
            lastStageFailureCode = MbtilesDiagnosticCode.INSUFFICIENT_SPACE
            Log.w(TAG, "Skipping external MBTiles: insufficient free space ($freeBytes < $requiredBytes)")
            return null
        }
        return if (copyExternalToStageAtomically(candidate, targetStaged, stampFile, srcSize, srcMtimeMs, expectedStamp)) {
            StagedExternal(targetStaged, expectedStamp)
        } else {
            null
        }
    }

    private fun saturatingAddBytes(a: Long, b: Long): Long {
        val safeA = a.coerceAtLeast(0L)
        val safeB = b.coerceAtLeast(0L)
        return if (safeB > Long.MAX_VALUE - safeA) Long.MAX_VALUE else safeA + safeB
    }

    private fun resolveExternalStageDir(): File? {
        val baseDir = runCatching { appContext.noBackupFilesDir }.getOrNull() ?: appContext.filesDir
        val stageDir = File(baseDir, EXTERNAL_STAGE_DIR_NAME)
        val existingAttrs = readAttributesNoFollow(stageDir)
        if (existingAttrs != null && (!existingAttrs.isDirectory || existingAttrs.isSymbolicLink)) {
            return null
        }
        if (!stageDir.exists() && !stageDir.mkdirs()) return null
        val finalAttrs = readAttributesNoFollow(stageDir) ?: return null
        return if (finalAttrs.isDirectory && !finalAttrs.isSymbolicLink) stageDir else null
    }

    private fun isStagedCopyCurrent(
        targetStaged: File,
        stampFile: File,
        expectedSize: Long,
        expectedStamp: String
    ): Boolean {
        val attrs = readAttributesNoFollow(targetStaged) ?: return false
        if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.size() != expectedSize) return false
        val currentStamp = runCatching {
            if (isRegularNonSymlink(stampFile)) stampFile.readText(StandardCharsets.UTF_8).trim() else ""
        }.getOrDefault("")
        return currentStamp == expectedStamp && MbtilesReader.hasValidSafeSqliteHeader(targetStaged, rejectWal = true)
    }

    // Fallback to File.usableSpace when StatFs throws on legacy FUSE/Pie mounts.
    @Suppress("UsableSpace")
    private fun availableBytesForStaging(stageDir: File): Long {
        freeSpaceProvider?.let { return it.invoke(stageDir) }
        val statFsBytes = runCatching { StatFs(stageDir.absolutePath).availableBytes }.getOrDefault(-1L)
        return if (statFsBytes > 0L) statFsBytes else runCatching { stageDir.usableSpace }.getOrDefault(0L)
    }

    private fun copyExternalToStageAtomically(
        candidate: File,
        targetStaged: File,
        stampFile: File,
        expectedSize: Long,
        expectedMtimeMs: Long,
        expectedStamp: String
    ): Boolean {
        val stageDir = targetStaged.parentFile ?: return false
        DataFileSecurity.reapStaleTempFiles(stageDir, STAGED_EXTERNAL_FILENAME)
        val tmpFile = DataFileSecurity.uniqueTempFile(stageDir, STAGED_EXTERNAL_FILENAME)
        var tmpCreated = false
        try {
            val copied = copyChannelBounded(candidate, tmpFile, expectedSize) { tmpCreated = true }
            val postAttrs = readAttributesNoFollow(candidate)
            val sourceUnchanged = postAttrs != null && postAttrs.isRegularFile && !postAttrs.isSymbolicLink &&
                postAttrs.size() == expectedSize && postAttrs.lastModifiedTime().toMillis() == expectedMtimeMs
            if (closed || copied != expectedSize || !sourceUnchanged ||
                !MbtilesReader.hasValidSafeSqliteHeader(tmpFile, rejectWal = true)
            ) {
                Log.w(TAG, "External MBTiles staging validation failed (copied=$copied, expected=$expectedSize)")
                return false
            }
            if (!replaceFileAtomically(tmpFile, targetStaged)) return false
            tmpCreated = false
            if (!writeStampAtomically(stampFile, expectedStamp)) {
                deleteRegularFileNoFollowSafe(targetStaged)
                deleteRegularFileNoFollowSafe(stampFile)
                return false
            }
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stage external MBTiles: ${e.javaClass.simpleName}")
            return false
        } finally {
            if (tmpCreated && isRegularNonSymlink(tmpFile)) runCatching { tmpFile.delete() }
        }
    }

    private fun copyChannelBounded(source: File, tmpFile: File, maxBytes: Long, onCreated: () -> Unit): Long {
        FileChannel.open(source.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { src ->
            if (src.size() > maxExternalBytes || src.size() != maxBytes) return -1L
            FileChannel.open(
                tmpFile.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS
            ).use { dst ->
                onCreated()
                val buf = ByteBuffer.allocate(65_536)
                var total = 0L
                while (!closed) {
                    buf.clear()
                    val read = src.read(buf)
                    if (read <= 0) break
                    total += read.toLong()
                    if (total > maxBytes || total > maxExternalBytes) return -1L
                    buf.flip()
                    while (buf.hasRemaining()) dst.write(buf)
                }
                if (closed) return -1L
                dst.force(true)
                return total
            }
        }
    }

    private fun copyEmbeddedAssetZeroCopy(tmpFile: File, onCreated: () -> Unit) {
        val afd = runCatching { appContext.assets.openFd(EMBEDDED_ASSET_PATH) }.getOrNull()
        if (afd != null) {
            val transferred = runCatching {
                val startOffset = afd.startOffset
                val length = afd.length
                val input = try {
                    afd.createInputStream()
                } catch (t: Throwable) {
                    runCatching { afd.close() }
                    throw t
                }
                input.use { srcStream ->
                    val src = srcStream.channel
                    FileChannel.open(
                        tmpFile.toPath(),
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS
                    ).use { dst ->
                        onCreated()
                        var offset = startOffset
                        var remaining = length
                        while (remaining > 0L && !closed) {
                            val copied = src.transferTo(offset, minOf(remaining, 262_144L), dst)
                            if (copied <= 0L) break
                            offset += copied
                            remaining -= copied
                        }
                        if (!closed && remaining == 0L) {
                            dst.force(true)
                            true
                        } else {
                            false
                        }
                    }
                }
            }.getOrDefault(false)
            if (transferred) return
            if (isRegularNonSymlink(tmpFile)) runCatching { tmpFile.delete() }
        }

        appContext.assets.open(EMBEDDED_ASSET_PATH).use { input ->
            FileChannel.open(
                tmpFile.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS
            ).use { dst ->
                onCreated()
                val buf = ByteArray(65_536)
                while (!closed) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val bb = ByteBuffer.wrap(buf, 0, read)
                    while (bb.hasRemaining()) dst.write(bb)
                }
                if (!closed) dst.force(true)
            }
        }
    }

    private fun replaceFileAtomically(tmpFile: File, targetFile: File): Boolean {
        val targetAttrs = readAttributesNoFollow(targetFile)
        if (targetAttrs != null && (targetAttrs.isSymbolicLink || !targetAttrs.isRegularFile)) {
            return false
        }
        val parent = targetFile.parentFile
        if (tmpFile.renameTo(targetFile)) {
            DataFileSecurity.fsyncDirBestEffort(parent)
            return true
        }
        val bakFile = if (parent != null) File(parent, "${targetFile.name}.bak") else null
        if (targetAttrs != null && bakFile != null) {
            val bakAttrs = readAttributesNoFollow(bakFile)
            if (bakAttrs == null || (bakAttrs.isRegularFile && !bakAttrs.isSymbolicLink)) {
                if (bakAttrs != null) runCatching { bakFile.delete() }
                if (targetFile.renameTo(bakFile)) {
                    if (tmpFile.renameTo(targetFile)) {
                        if (isRegularNonSymlink(bakFile)) runCatching { bakFile.delete() }
                        DataFileSecurity.fsyncDirBestEffort(parent)
                        return true
                    }
                    runCatching { bakFile.renameTo(targetFile) }
                }
            }
        }
        return false
    }

    private fun writeStampAtomically(stampFile: File, content: String): Boolean {
        val parent = stampFile.parentFile
        if (parent == null) {
            DataNetSecurity.warn(TAG, "Missing parent directory for MBTiles stamp")
            return false
        }
        val stampTmp = DataFileSecurity.uniqueTempFile(parent, stampFile.name)
        var tmpCreated = false
        return try {
            val bytes = content.toByteArray(StandardCharsets.UTF_8)
            FileChannel.open(
                stampTmp.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS
            ).use { ch ->
                tmpCreated = true
                val bb = ByteBuffer.wrap(bytes)
                while (bb.hasRemaining()) ch.write(bb)
                ch.force(true)
            }
            if (replaceFileAtomically(stampTmp, stampFile)) {
                tmpCreated = false
                true
            } else {
                DataNetSecurity.warn(TAG, "Failed to replace MBTiles stamp atomically")
                false
            }
        } catch (e: Exception) {
            DataNetSecurity.warn(TAG, "Failed to write MBTiles stamp: ${e.javaClass.simpleName}")
            false
        } finally {
            if (tmpCreated && isRegularNonSymlink(stampTmp)) {
                runCatching { stampTmp.delete() }
            }
        }
    }

    private fun cleanupObsoleteDbFiles(embeddedDir: File) {
        val keepNames = setOf(EMBEDDED_DB_FILENAME, EMBEDDED_STAMP_FILENAME)
        embeddedDir.listFiles()?.forEach { f ->
            val name = f.name
            if (name !in keepNames &&
                (name.endsWith(".mbtiles") || name.endsWith(".tmp") || name.endsWith(".bak") ||
                    name.endsWith(".mbtiles-journal") || name.endsWith(".mbtiles-wal") || name.endsWith(".mbtiles-shm")) &&
                runCatching { !Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)
            ) {
                runCatching { f.delete() }
            }
        }
    }

    private fun readAttributesNoFollow(file: File): BasicFileAttributes? =
        runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()

    private fun isRegularNonSymlink(file: File): Boolean {
        val attrs = readAttributesNoFollow(file) ?: return false
        return attrs.isRegularFile && !attrs.isSymbolicLink
    }

    companion object {
        private const val TAG = "MbtilesStorage"
        private const val EMBEDDED_ASSET_PATH = "map/siberia_base.mbtiles"
        private const val EMBEDDED_DB_FILENAME = "siberia_base_v3.mbtiles"
        private const val EMBEDDED_STAMP_FILENAME = "siberia_base_v3.stamp"
        private const val EMBEDDED_ASSET_VERSION = "v3"
        internal const val EXTERNAL_STAGE_DIR_NAME = "ext_mbtiles_stage"
        internal const val STAGED_EXTERNAL_FILENAME = "external_staged.mbtiles"
        private const val STAGED_EXTERNAL_STAMP_FILENAME = "external_staged.stamp"
        internal const val MAX_EXTERNAL_MBTILES_BYTES = 512L * 1024L * 1024L
        internal const val EXTERNAL_FREE_SPACE_MARGIN_BYTES = 256L * 1024L * 1024L
        private const val MIN_SQLITE_BYTES = 100L

        internal fun shouldBypassLegacyExternalReadCheck(sdkInt: Int, targetSdkVersion: Int): Boolean =
            sdkInt >= 33 && targetSdkVersion >= 33

        internal fun isSafeExternalCandidate(candidate: File): Boolean =
            MbtilesReader.isSafeExternalCandidate(candidate)

        internal fun isValidExternalArchiveCandidate(
            candidate: File,
            maxBytes: Long = MAX_EXTERNAL_MBTILES_BYTES
        ): Boolean {
            if (!MbtilesReader.isSafeExternalCandidate(candidate)) return false
            val size = runCatching {
                Files.readAttributes(candidate.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).size()
            }.getOrDefault(-1L)
            if (size < MIN_SQLITE_BYTES || size > maxBytes) return false
            return MbtilesReader.hasValidSafeSqliteHeader(candidate, rejectWal = true)
        }

        @Suppress("DEPRECATION")
        private fun externalCandidateFiles(): List<File> {
            val sdRoot = runCatching { Environment.getExternalStorageDirectory() }.getOrNull() ?: return emptyList()
            return listOf(
                File(sdRoot, "Maps/siberia_auto.mbtiles"),
                File(sdRoot, "hulauncher/siberia_auto.mbtiles")
            )
        }
    }
}
