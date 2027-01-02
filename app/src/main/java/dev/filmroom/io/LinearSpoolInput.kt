package dev.filmroom.io

import android.os.ParcelFileDescriptor
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files

/** Only for completed, private linear images. Both the native and streaming
 * readers use the same open file, even if the owning job unlinks its name. */
internal class LinearSpoolInput private constructor(private val source: Source, buffered: Boolean) :
    DataInputStream(if (buffered) source.stream.buffered(256 * 1024) else source.stream) {
    constructor(file: File, allowMapping: Boolean = true, buffered: Boolean = true) :
        this(open(file, allowMapping), buffered)

    private class Source(val stream: FileInputStream, val fd: Int)
    val channel get() = source.stream.channel
    val fdAtStart get() = if (source.fd >= 0 && channel.position() == 0L) source.fd else -1

    // mmap and positioned reads leave the streaming cursor unchanged.
    fun consumed(length: Long) { channel.position(length) }

    companion object {
        private fun open(file: File, allowMapping: Boolean): Source {
            if (allowMapping && !Files.isSymbolicLink(file.toPath())) {
                val descriptor = try {
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                } catch (_: IOException) {
                    null
                } catch (_: RuntimeException) {
                    // Host JVMs may not implement Android descriptors.
                    null
                }
                if (descriptor != null) {
                    try {
                        val fd = descriptor.fd
                        return Source(ParcelFileDescriptor.AutoCloseInputStream(descriptor), fd)
                    } catch (failure: Throwable) {
                        descriptor.close()
                        throw failure
                    }
                }
            }
            return Source(file.inputStream(), -1)
        }
    }
}
