package tools.hulauncher.data

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Owns embedded Siberia MBTiles zero-copy extraction (stamped by constant map asset version +
 * exact size rather than `VERSION_CODE` so app updates never rewrite 18.7 MiB unnecessarily)
 * and external `/sdcard` user MBTiles probing (`mmap_size=0`, table-only schema validation).
 */
internal class MbtilesStorage(private val appContext: Context) : Closeable {
    private val storageLock = Any()

    @Volatile
    private var closed = false

    @Volatile
    private var embeddedReader: MbtilesReader? = null

    @Volatile
    private var externalReader: MbtilesReader? = null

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

            val expectedAssetSize = runCatching {
                appContext.assets.openFd(EMBEDDED_ASSET_PATH).use { it.length }
            }.getOrDefault(-1L)
            val expectedStamp = "$EMBEDDED_ASSET_VERSION:$expectedAssetSize"
            val currentStamp = runCatching {
                if (stampFile.exists()) stampFile.readText().trim() else ""
            }.getOrDefault("")

            val needsExtract = !targetDb.exists() ||
                currentStamp != expectedStamp ||
                (expectedAssetSize > 0L && targetDb.length() != expectedAssetSize) ||
                targetDb.length() < 100_000L

            if (needsExtract) {
                val oldEmbedded = embeddedReader
                embeddedReader = null
                oldEmbedded?.close()

                val tmpFile = DataFileSecurity.uniqueTempFile(embeddedDir, EMBEDDED_DB_FILENAME)
                var tmpCreated = false
                try {
                    copyEmbeddedAssetZeroCopy(tmpFile) { tmpCreated = true }
                    if (replaceFileAtomically(tmpFile, targetDb)) {
                        tmpCreated = false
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
            if (embeddedReader == null && targetDb.exists() && targetDb.canRead()) {
                embeddedReader = MbtilesReader(targetDb, isExternal = false)
            } else if (forceReprobe && embeddedReader?.isAvailable != true) {
                embeddedReader?.resetFailure()
            }
        }
    }

    fun probeExternal(forceReprobe: Boolean) {
        synchronized(storageLock) {
            if (closed) return
            val foundExt = externalCandidateFiles().firstOrNull { candidate ->
                isSafeExternalCandidate(candidate)
            }
            if (foundExt != null) {
                if (forceReprobe || externalReader == null || externalReader?.isAvailable != true) {
                    val nextReader = MbtilesReader(foundExt, isExternal = true)
                    val oldExternal = externalReader
                    externalReader = nextReader
                    oldExternal?.close()
                }
            } else if (externalReader != null) {
                val oldExternal = externalReader
                externalReader = null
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
            oldExternal?.close()
            oldEmbedded?.close()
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
        if (tmpFile.renameTo(targetFile)) return true
        val parent = targetFile.parentFile
        val bakFile = if (parent != null) File(parent, "${targetFile.name}.bak") else null
        if (targetAttrs != null && bakFile != null) {
            val bakAttrs = readAttributesNoFollow(bakFile)
            if (bakAttrs == null || (bakAttrs.isRegularFile && !bakAttrs.isSymbolicLink)) {
                if (bakAttrs != null) runCatching { bakFile.delete() }
                if (targetFile.renameTo(bakFile)) {
                    if (tmpFile.renameTo(targetFile)) {
                        if (isRegularNonSymlink(bakFile)) runCatching { bakFile.delete() }
                        return true
                    }
                    runCatching { bakFile.renameTo(targetFile) }
                }
            }
        }
        return try {
            val recheck = readAttributesNoFollow(targetFile)
            if (recheck != null && (recheck.isSymbolicLink || !recheck.isRegularFile)) return false
            FileInputStream(tmpFile).use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buf = ByteArray(65_536)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (isRegularNonSymlink(tmpFile)) runCatching { tmpFile.delete() }
            true
        } catch (_: Exception) {
            false
        }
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
