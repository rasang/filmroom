package dev.filmroom.export

import dev.filmroom.io.OriginalSpool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files

class ExportSnapshotCopyTest {
    private fun withInput(block: (File, File) -> Unit) {
        val dir = Files.createTempDirectory("filmroom-copy").toFile()
        try {
            val source = File(dir, "in")
            source.writeBytes(ByteArray(8 * 1024 * 1024 + 12345) { (it * 17 + it / 4096).toByte() })
            block(source, File(dir, "out"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun shortTransferZeroAndPartialFailureResumeExactlyOnce() = withInput { source, target ->
        for (mode in 0..2) {
            var calls = 0
            source.inputStream().use { input ->
                target.outputStream().use { output ->
                    ExportSnapshotCopy.copy(input, output, source.length(), Job()) { src, pos, count, dst ->
                        calls++
                        when {
                            calls == 1 -> src.transferTo(pos, 12345, dst)
                            mode == 1 -> 0L
                            mode == 2 -> {
                                dst.write(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
                                throw IOException("transfer failed after write")
                            }
                            else -> src.transferTo(pos, count, dst)
                        }
                    }
                }
            }
            assertTrue(calls >= 2)
            assertArrayEquals(source.readBytes(), target.readBytes())
        }
    }

    @Test fun cancelledCopyAndTruncatedInputDoNotSucceed() = withInput { source, target ->
        val job = Job()
        source.inputStream().use { input ->
            target.outputStream().use { output ->
                assertThrows(CancellationException::class.java) {
                    ExportSnapshotCopy.copy(input, output, source.length(), job) { src, pos, _, dst ->
                        job.cancel()
                        src.transferTo(pos, 16, dst)
                    }
                }
            }
        }
        assertTrue(target.length() < source.length())
        source.inputStream().use { input ->
            target.outputStream().use { output ->
                assertThrows(IOException::class.java) {
                    ExportSnapshotCopy.copy(input, output, source.length() + 1, Job())
                }
            }
        }
    }

    @Test fun adaptiveBandsStayWithinNativeAllocationAndKeepTheSmallFallback() {
        val limit = 96L * 1024 * 1024
        assertEquals(1024, OriginalSpool.stripRows(4000, 6000, limit, true))
        assertEquals(64, OriginalSpool.stripRows(4000, 6000, limit - 1, true))
        assertEquals(64, OriginalSpool.stripRows(4000, 6000, limit, false))
        for (width in listOf(1, 35, 4000, 6000, 8192, 17341, 30000)) {
            for (height in listOf(1, 13, 65, 6000, 30000)) {
                val rows = OriginalSpool.stripRows(width, height, limit, true)
                assertTrue(rows in 1..minOf(1024, height))
                assertTrue(width * rows <= 4194304)
            }
        }
    }
}
