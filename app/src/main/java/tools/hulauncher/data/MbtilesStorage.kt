package tools.hulauncher.data

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Owns embedded Siberia MBTiles zero-copy extraction (stamped by constant map asset version +
 * exact size rather than `VERSION_CODE` so app updates never rewrite 18.7 MiB unnecessarily)
 * and external `/sdcard` user MBTiles probing (`mmap_size=0`, table-only schema validation).
 */
internal class MbtilesStorage(private val appContext: Context) : Closeable {
    @Volatile
    private var embeddedReader: MbtilesReader? = null

    @Volatile
    private var externalReader: MbtilesReader? = null

    val isEmbeddedAvailable: Boolean
        get() = embeddedReader?.isAvailable == true

    val isExternalAvailable: Boolean
        get() = externalReader?.isAvailable == true

    fun mountEmbedded(forceReprobe: Boolean) {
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

            val tmpFile = File(embeddedDir, "$EMBEDDED_DB_FILENAME.tmp")
            try {
                copyEmbeddedAssetZeroCopy(tmpFile)
                if (replaceFileAtomically(tmpFile, targetDb)) {
                    writeStampAtomically(stampFile, expectedStamp)
                    cleanupObsoleteDbFiles(embeddedDir)
                } else {
                    Log.e(TAG, "Failed to replace embedded MBTiles atomically")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to extract embedded MBTiles: ${e.javaClass.simpleName}")
                runCatching { tmpFile.delete() }
            }
        }

        if (embeddedReader == null && targetDb.exists() && targetDb.canRead()) {
            embeddedReader = MbtilesReader(targetDb, isExternal = false)
        } else if (forceReprobe && embeddedReader?.isAvailable != true) {
            embeddedReader?.resetFailure()
        }
    }

    fun probeExternal(forceReprobe: Boolean) {
        val foundExt = externalCandidateFiles().firstOrNull { candidate ->
            isSafeExternalCandidate(candidate)
        }
        if (foundExt != null) {
            if (forceReprobe || externalReader == null || externalReader?.isAvailable != true) {
                val nextReader = MbtilesReader(foundExt, isExternal = true).also { it.resetFailure() }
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

    fun getEmbeddedTile(z: Int, x: Int, y: Int): ByteArray? = embeddedReader?.getTile(z, x, y)

    fun getExternalTile(z: Int, x: Int, y: Int): ByteArray? = externalReader?.getTile(z, x, y)

    fun getEmbeddedTileCount(): Int = embeddedReader?.getTileCount() ?: 0

    override fun close() {
        val oldExternal = externalReader
        val oldEmbedded = embeddedReader
        externalReader = null
        embeddedReader = null
        oldExternal?.close()
        oldEmbedded?.close()
    }

    private fun copyEmbeddedAssetZeroCopy(tmpFile: File) {
        val transferred = runCatching {
            val afd = appContext.assets.openFd(EMBEDDED_ASSET_PATH)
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
                FileOutputStream(tmpFile).use { outStream ->
                    val dst = outStream.channel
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

        if (!transferred) {
            appContext.assets.open(EMBEDDED_ASSET_PATH).use { input ->
                FileOutputStream(tmpFile).use { output ->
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
        }
    }

    private fun replaceFileAtomically(tmpFile: File, targetFile: File): Boolean {
        if (tmpFile.renameTo(targetFile)) return true
        val parent = targetFile.parentFile
        val bakFile = if (parent != null) File(parent, "${targetFile.name}.bak") else null
        if (targetFile.exists() && bakFile != null) {
            if (bakFile.exists()) runCatching { bakFile.delete() }
            if (targetFile.renameTo(bakFile)) {
                if (tmpFile.renameTo(targetFile)) {
                    runCatching { bakFile.delete() }
                    return true
                }
                runCatching { bakFile.renameTo(targetFile) }
            }
        }
        return try {
            tmpFile.copyTo(targetFile, overwrite = true)
            tmpFile.delete()
            true
        } catch (_: Exception) {
            runCatching { tmpFile.delete() }
            false
        }
    }

    private fun writeStampAtomically(stampFile: File, content: String) {
        val stampTmp = File(stampFile.parentFile, "${stampFile.name}.tmp")
        try {
            stampTmp.writeText(content)
            replaceFileAtomically(stampTmp, stampFile)
        } catch (_: Exception) {
            runCatching { stampTmp.delete() }
        }
    }

    private fun cleanupObsoleteDbFiles(embeddedDir: File) {
        val keepNames = setOf(EMBEDDED_DB_FILENAME, EMBEDDED_STAMP_FILENAME)
        embeddedDir.listFiles()?.forEach { f ->
            if (f.name !in keepNames &&
                (f.name.endsWith(".mbtiles") || f.name.endsWith(".tmp") || f.name.endsWith(".bak") || f.name.endsWith(".mbtiles-journal"))
            ) {
                runCatching { f.delete() }
            }
        }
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
