package dev.filmroom.export

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ExportAttemptFilesTest {
    @Test fun neverFollowLinksOrDeleteAnUnrecognizedCheckpoint() {
        val root = Files.createTempDirectory("retry-cleanup")
        try {
            val job = Files.createDirectory(root.resolve("job"))
            val checkpoint = job.resolve("checkpoint")
            val namespace = "gpu-v41-approx-filmlog-ae-v8"
            val foreign = Files.createDirectories(root.resolve("other").resolve(namespace))
            val marker = Files.createFile(foreign.resolve("staging-output.tmp"))
            Files.createSymbolicLink(checkpoint, foreign.parent)
            ExportAttemptFiles.clear(job.toFile())
            assertTrue(Files.exists(marker))
            Files.delete(checkpoint)
            Files.createDirectory(checkpoint)
            Files.createSymbolicLink(checkpoint.resolve(namespace), foreign)
            val untouched = Files.createFile(Files.createDirectory(checkpoint.resolve("different")).resolve("staging-output.tmp"))
            ExportAttemptFiles.clear(job.toFile())
            assertTrue(Files.exists(marker))
            assertTrue(Files.exists(untouched))
        } finally {
            Files.walk(root).use { all -> all.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
