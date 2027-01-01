package dev.filmroom.export

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

/** The source descriptor was opened before enqueue. A new import can unlink its path. */
internal object ExportSnapshotCopy {
    private const val CHUNK = 8L * 1024 * 1024

    /** Capture the file key at open time. Never trust a later path alone:
     * re-import can replace it with a different file having the same size. */
    fun fileKey(file: File): Any? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            .takeIf { it.isRegularFile }?.fileKey()
    } catch (_: Exception) { null }

    enum class LinkResult { LINKED, ACCESS_DENIED, FAILED }

    fun tryLink(source: File, destination: File, originalKey: Any?): LinkResult {
        if (originalKey == null) return LinkResult.FAILED
        try {
            Files.createLink(destination.toPath(), source.toPath())
        } catch (e: java.nio.file.AccessDeniedException) {
            return if (fileKey(source) == originalKey) LinkResult.ACCESS_DENIED else LinkResult.FAILED
        } catch (e: java.nio.file.FileSystemException) {
            val msg = e.reason?.lowercase().orEmpty()
            val denied = msg.contains("permission") || msg.contains("operation not permitted") || msg.contains("access")
            return if (denied && fileKey(source) == originalKey) LinkResult.ACCESS_DENIED else LinkResult.FAILED
        } catch (_: Exception) {
            return LinkResult.FAILED
        }
        if (fileKey(destination) == originalKey) return LinkResult.LINKED
        Files.delete(destination.toPath())
        return LinkResult.FAILED
    }

    fun link(source: File, destination: File, originalKey: Any?): Boolean =
        tryLink(source, destination, originalKey) == LinkResult.LINKED

    fun copy(
        source: FileInputStream, target: FileOutputStream, expected: Long, job: CoroutineContext,
        transfer: (FileChannel, Long, Long, FileChannel) -> Long = { input, pos, count, out ->
            input.transferTo(pos, count, out)
        },
    ) {
        val input = source.channel
        val out = target.channel
        var copied = 0L
        if (expected >= CHUNK) {
            while (copied < expected) {
                job.ensureActive()
                val count = minOf(CHUNK, expected - copied)
                val written = try {
                    transfer(input, copied, count, out)
                } catch (_: IOException) {
                    // An unsuccessful call may already have changed the destination.
                    job.ensureActive()
                    out.truncate(copied)
                    break
                }
                if (written == 0L) break
                check(written in 1..count)
                copied += written
            }
            input.position(copied)
            out.position(copied)
        }
        if (copied < expected) {
            val buffer = ByteArray(256 * 1024)
            while (copied < expected) {
                job.ensureActive()
                val n = source.read(buffer, 0, minOf(buffer.size.toLong(), expected - copied).toInt())
                if (n <= 0) throw IOException("Incomplete export snapshot")
                target.write(buffer, 0, n)
                copied += n
            }
        }
        job.ensureActive()
        check(source.read() == -1 && out.size() == expected) { "Export source length changed" }
        target.fd.sync()
    }
}
