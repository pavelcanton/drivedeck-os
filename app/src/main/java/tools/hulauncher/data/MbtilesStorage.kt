package tools.hulauncher.data

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.util.Log
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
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
    private val maxExternalBytes: Long = MAX_EXTERNAL_MBTILES_BYTES
) : Closeable {
    private val storageLock = Any()
    private val stageLock = Any()

    @Volatile
    private var closed = false

    @Volatile
    private var embeddedReader: MbtilesReader? = null

    @Volatile
    private var externalReader: MbtilesReader? = null

    @Volatile
    private var externalStagedStamp: String? = null

    private data class StagedExternal(val file: File, val stamp: String)

    val isEmbeddedAvailable: Boolean
        get() = !closed && embeddedReader?.isAvailable == true

    val isExternalAvailable: Boolean
        get() = !closed && externalReader?.isAvailable == true

    fun mountEmbedded(forceReprobe: Boolean) {
        synchronized(storageLock) {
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

            val needsExtract = !targetDb.exists() ||
                currentStamp != expectedStamp ||
                (expectedAssetSize > 0L && targetDb.length() != expectedAssetSize) ||
                targetDb.length() < 100_000L ||
                !MbtilesReader.hasValidSafeSqliteHeader(targetDb, rejectWal = false) ||
                embeddedReader?.isCorrupt == true

            var extractSucceeded = !needsExtract
            if (needsExtract) {
                val oldEmbedded = embeddedReader
                embeddedReader = null
                oldEmbedded?.close()

                val tmpFile = DataFileSecurity.uniqueTempFile(embeddedDir, EMBEDDED_DB_FILENAME)
                var tmpCreated = false
                try {
                    if (assetCopier != null) {
                        assetCopier.invoke(tmpFile) { tmpCreated = true }
                    } else {
                        copyEmbeddedAssetZeroCopy(tmpFile) { tmpCreated = true }
                    }
                    if (MbtilesReader.hasValidSafeSqliteHeader(tmpFile, rejectWal = false) &&
                        replaceFileAtomically(tmpFile, targetDb)
                    ) {
                        tmpCreated = false
                        extractSucceeded = true
                        writeStampAtomically(stampFile, expectedStamp)
                        cleanupObsoleteDbFiles(embeddedDir)
                    } else {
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

            if (closed) return
            if (extractSucceeded && embeddedReader == null && targetDb.exists() && targetDb.canRead()) {
                embeddedReader = MbtilesReader(targetDb, isExternal = false)
            } else if (extractSucceeded && forceReprobe && embeddedReader?.isAvailable != true) {
                embeddedReader?.resetFailure()
            }
        }
    }

    /**
     * Validates and atomically stages the external `/sdcard` MBTiles into private `noBackupFilesDir`
     * OUTSIDE [storageLock] so embedded/disk-cache operations are never blocked by SD copy I/O.
     */
    internal fun prepareExternalMbtiles(): File? = prepareExternalMbtilesWithStamp()?.file

    fun probeExternal(forceReprobe: Boolean) {
        if (closed) return
        val staged = prepareExternalMbtilesWithStamp()
        synchronized(storageLock) {
            if (closed) return
            if (staged != null) {
                val stampChanged = externalStagedStamp != staged.stamp
                if (forceReprobe || stampChanged || externalReader == null || externalReader?.isAvailable != true) {
                    val nextReader = MbtilesReader(staged.file, isExternal = true)
                    val oldExternal = externalReader
                    externalReader = nextReader
                    externalStagedStamp = staged.stamp
                    oldExternal?.close()
                }
            } else if (externalReader != null) {
                val oldExternal = externalReader
                externalReader = null
                externalStagedStamp = null
                oldExternal?.close()
            }
        }
    }

    fun getEmbeddedTile(z: Int, x: Int, y: Int): ByteArray? =
        if (closed) null else embeddedReader?.getTile(z, x, y)

    fun getExternalTile(z: Int, x: Int, y: Int): ByteArray? =
        if (closed) null else externalReader?.getTile(z, x, y)

    fun getEmbeddedTileCount(): Int =
        if (closed) 0 else embeddedReader?.getTileCount() ?: 0

    override fun close() {
        synchronized(storageLock) {
            closed = true
            val oldExternal = externalReader
            val oldEmbedded = embeddedReader
            externalReader = null
            embeddedReader = null
            externalStagedStamp = null
            oldExternal?.close()
            oldEmbedded?.close()
        }
    }

    private fun prepareExternalMbtilesWithStamp(): StagedExternal? {
        if (closed) return null
        synchronized(stageLock) {
            if (closed) return null
            val candidates = externalCandidatesProvider?.invoke() ?: externalCandidateFiles()
            val foundExt = candidates.firstOrNull { isValidExternalArchiveCandidate(it, maxExternalBytes) }
                ?: return null
            return stageExternalCandidateLocked(foundExt)
        }
    }

    private fun stageExternalCandidateLocked(candidate: File): StagedExternal? {
        val srcAttrs = readAttributesNoFollow(candidate) ?: return null
        val srcSize = srcAttrs.size()
        if (!srcAttrs.isRegularFile || srcAttrs.isSymbolicLink || srcSize < MIN_SQLITE_BYTES || srcSize > maxExternalBytes) {
            Log.w(TAG, "Skipping external MBTiles exceeding size/type guard (size=$srcSize)")
            return null
        }
        val stageDir = resolveExternalStageDir() ?: return null
        val targetStaged = File(stageDir, STAGED_EXTERNAL_FILENAME)
        val stampFile = File(stageDir, STAGED_EXTERNAL_STAMP_FILENAME)
        val srcMtimeMs = srcAttrs.lastModifiedTime().toMillis()
        val expectedStamp = "${candidate.absolutePath}|$srcSize|$srcMtimeMs"
        if (isStagedCopyCurrent(targetStaged, stampFile, srcSize, expectedStamp)) {
            return StagedExternal(targetStaged, expectedStamp)
        }
        val freeBytes = availableBytesForStaging(stageDir)
        if (freeBytes < srcSize + EXTERNAL_FREE_SPACE_MARGIN_BYTES) {
            Log.w(TAG, "Skipping external MBTiles: insufficient free space ($freeBytes < ${srcSize + EXTERNAL_FREE_SPACE_MARGIN_BYTES})")
            return null
        }
        return if (copyExternalToStageAtomically(candidate, targetStaged, stampFile, srcSize, srcMtimeMs, expectedStamp)) {
            StagedExternal(targetStaged, expectedStamp)
        } else {
            null
        }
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
            writeStampAtomically(stampFile, expectedStamp)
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
                        while (remaining > 0L) {
                            val copied = src.transferTo(offset, remaining, dst)
                            if (copied <= 0L) break
                            offset += copied
                            remaining -= copied
                        }
                        if (remaining == 0L) {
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
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val bb = ByteBuffer.wrap(buf, 0, read)
                    while (bb.hasRemaining()) dst.write(bb)
                }
                dst.force(true)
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

    private fun writeStampAtomically(stampFile: File, content: String) {
        val parent = stampFile.parentFile ?: return
        val stampTmp = DataFileSecurity.uniqueTempFile(parent, stampFile.name)
        var tmpCreated = false
        try {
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
            }
        } catch (_: Exception) {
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
