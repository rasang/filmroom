package dev.filmroom.io

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RawDevelopmentCacheTest {
    @Test fun aliasPinsUntilTheFinalJobAndNeverFollowsALeafSymlink() {
        val root=Files.createTempDirectory("raw-alias").toFile()
        val files=File(root,"files").apply{mkdir()}
        val alias=File(root,"alias")
        try {
            Files.createSymbolicLink(alias.toPath(),files.toPath())
            val raw=File(files,"raw").apply{writeText("pinned")}
            val record=RawDevelopmentCache.recordFile(raw).apply{writeText("policy")}
            val viaAlias=File(alias,"raw")
            RawDevelopmentCache.retainForExport(File(alias,"job1"),raw)
            RawDevelopmentCache.retainForExport(File(files,"job2"),viaAlias)
            RawDevelopmentCache.delete(viaAlias)
            RawDevelopmentCache.releaseExport(File(files,"job1"))
            assertTrue(raw.isFile);assertTrue(record.isFile)
            RawDevelopmentCache.releaseExport(File(alias,"job2"))
            assertFalse(raw.exists());assertFalse(record.exists())
            raw.writeText("outside")
            val link=File(alias,"link")
            Files.createSymbolicLink(link.toPath(),raw.toPath())
            RawDevelopmentCache.delete(link)
            assertFalse(link.exists())
            assertEquals("outside",raw.readText())
        } finally {
            alias.delete()
            root.deleteRecursively()
        }
    }
}
