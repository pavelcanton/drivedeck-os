package tools.hulauncher.data

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Pure-JVM NOFOLLOW atomic file persistence helper shared by [SettingsBackupCodec] and
 * [RouteRepository]. Refuses symlinks and non-regular files, fsyncs temporary payloads before
 * rename, and preserves existing targets via `.bak` rollback on FAT/Windows filesystems.
 */
internal object AtomicJsonFileStore {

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

    fun prepareSafeWriteParent(targetFile: File): File? {
        val parent = targetFile.parentFile ?: return null
        if (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(targetFile.toPath())) return null
        if (!parent.exists() && !parent.mkdirs()) return null
        if (Files.isSymbolicLink(parent.toPath())) return null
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

    fun commitTempFileToTarget(parent: File, tmp: File, targetFile: File): Boolean {
        val bak = File(parent, "${targetFile.name}.bak")
        if (Files.isSymbolicLink(parent.toPath()) ||
            Files.isSymbolicLink(targetFile.toPath()) ||
            Files.isSymbolicLink(File(parent, "${targetFile.name}.tmp").toPath()) ||
            Files.isSymbolicLink(bak.toPath())
        ) return false
        val targetAttrs = readAttributesNoFollow(targetFile)
        if (targetAttrs != null && !isRegularNonSymlink(targetAttrs)) return false
        if (tmp.renameTo(targetFile)) {
            DataFileSecurity.fsyncDirBestEffort(parent)
            return true
        }
        if (targetAttrs == null) return false
        return replaceTargetViaBackup(parent, tmp, targetFile, bak)
    }

    private fun replaceTargetViaBackup(parent: File, tmp: File, targetFile: File, bak: File): Boolean {
        val preBak = readAttributesNoFollow(bak)
        if (preBak != null && !isRegularNonSymlink(preBak)) return false
        if (preBak != null) runCatching { bak.delete() }
        if (!targetFile.renameTo(bak)) return false
        if (tmp.renameTo(targetFile)) {
            deleteRegularFileNoFollow(bak)
            DataFileSecurity.fsyncDirBestEffort(parent)
            return true
        }
        // Roll back previous valid file so user never loses persisted state on FAT rename failure
        runCatching { bak.renameTo(targetFile) }
        return false
    }

    fun readBoundedRegularBytes(sourceFile: File, maxBytes: Int): ByteArray? = runCatching {
        val parent = sourceFile.parentFile
        if (parent != null && Files.isSymbolicLink(parent.toPath())) return@runCatching null
        val attrs = readAttributesNoFollow(sourceFile) ?: return@runCatching null
        if (!isRegularNonSymlink(attrs) || attrs.size() !in 1L..maxBytes.toLong()) return@runCatching null
        Files.newInputStream(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            readStreamExactBounded(input, maxBytes)
        }
    }.getOrNull()

    private fun readStreamExactBounded(input: java.io.InputStream, maxBytes: Int): ByteArray? {
        val buf = ByteArray(maxBytes + 1)
        var total = 0
        while (total < buf.size) {
            val read = input.read(buf, total, buf.size - total)
            if (read <= 0) break
            total += read
        }
        return if (total == 0 || total > maxBytes) null else buf.copyOf(total)
    }
}
