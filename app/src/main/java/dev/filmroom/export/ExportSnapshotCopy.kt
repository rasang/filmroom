package dev.filmroom.export

import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

/** The source descriptor was opened before enqueue. A new import can unlink its path. */
internal object ExportSnapshotCopy {
    private const val CHUNK = 8L * 1024 * 1024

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
