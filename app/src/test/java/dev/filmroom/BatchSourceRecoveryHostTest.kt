package dev.filmroom

import android.app.Application
import dev.filmroom.io.PhotoSource
import dev.filmroom.io.RawDevelopmentCache
import dev.filmroom.lifecycle.PrivateWorkRecovery
import dev.filmroom.model.EditHistory
import dev.filmroom.model.EditorPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class BatchSourceRecoveryHostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val sources get() = app.cacheDir.resolve("photo-sources")
    private val session get() = app.getSharedPreferences("local-session", 0)
    private fun file(name: String) = sources.resolve(name).apply {
        sources.mkdirs()
        writeText("test")
    }
    private fun spoolName(type: String = "raw") = "$type-source-${UUID.randomUUID()}.rgb"

    @Test fun startupKeepsEverySessionSourceAndSidecarEvenWhenAutomaticOpeningIsOff() {
        val expected = mutableSetOf<File>()
        val entries = listOf("raw", "heic", "raw", null).mapIndexed { i, type ->
            val image = file("source-$i.image")
            val linear = type?.let { file(spoolName(it)) }
            expected += image
            expected += file(image.name + ".imprint-time")
            if (linear != null) expected += linear
            if (type == "raw") expected += file(requireNotNull(linear).name + RawDevelopmentCache.SUFFIX)
            BatchEntry(PhotoSource(image, image.name, "image/test", 2, 2, image.length(),
                linearFile = linear, rawProfileCorrections = if (type == "raw") true else null),
                EditHistory(), null)
        }
        val active = entries.last().id
        val encoded = BatchSessionStore.encode(active, entries)
        assertTrue(session.edit().clear().putString("source", active)
            .putString(BatchSessionStore.KEY, encoded).commit())
        val old = file("source-old.image")
        val orphan = file(spoolName())
        val trash = listOf(old, file(old.name + ".imprint-time"), orphan,
            file(orphan.name + RawDevelopmentCache.SUFFIX), file(spoolName("heic")))
        val unrelated = file("notes.imprint-time")
        val preferences = EditorPreferences(app)
        for (enabled in listOf(false, true)) {
            preferences.restoreLastPhoto = enabled
            val report = app.recoverPrivateWork()
            assertEquals(0, report.failed)
            assertTrue(expected.all { it.isFile && it.readText() == "test" })
            assertTrue(trash.none { it.exists() })
            assertTrue(unrelated.isFile)
            assertEquals(encoded, session.getString(BatchSessionStore.KEY, null))
            if (enabled) assertEquals(0, report.removed)
        }
    }

    @Test fun legacyActivePhotoIsRetainedAndMissingOwnersDoNotKeepSidecars() {
        val source = file("source-123.image")
        val raw = file(spoolName())
        val policy = file(raw.name + RawDevelopmentCache.SUFFIX)
        assertTrue(session.edit().clear().putString("source", source.name)
            .putString("rawSource", raw.name).commit())
        assertEquals(0, app.recoverPrivateWork().failed)
        assertTrue(source.isFile && raw.isFile && policy.isFile)
        val imprint = file(source.name + ".imprint-time")
        assertTrue(raw.delete())
        assertTrue(source.delete())
        assertEquals(0, app.recoverPrivateWork().failed)
        assertFalse(policy.exists())
        assertFalse(imprint.exists())
    }

    @Test fun untrustedPathsAndSymlinksCannotPinOwnedFilesOrReachOutsideTheCache() {
        val sentinel = app.filesDir.resolve("source-123.image").apply { writeText("untouched") }
        val regular = file("source-321.image")
        val orphan = file(sentinel.name)
        val raw = file(spoolName())
        val links = listOf("source-456.image", regular.name + ".imprint-time",
            spoolName(), raw.name + RawDevelopmentCache.SUFFIX).map { name ->
            Files.createSymbolicLink(sources.resolve(name).toPath(), sentinel.toPath())
        }
        val orphanPolicy = file(links[2].fileName.toString() + RawDevelopmentCache.SUFFIX)
        val report = PrivateWorkRecovery.recover(app.cacheDir, app.filesDir,
            setOf(sentinel.absolutePath, "../" + sentinel.name, regular.name, links[0].fileName.toString()),
            setOf(raw.name, links[2].fileName.toString()))
        assertEquals(0, report.failed)
        assertTrue(links.none { Files.exists(it, NOFOLLOW_LINKS) })
        assertTrue(regular.isFile && raw.isFile)
        assertFalse(orphan.exists())
        assertFalse(orphanPolicy.exists())
        assertEquals("untouched", sentinel.readText())
    }

    @Test fun redirectedSourceRootCannotPassTheStartupGate() {
        val cache = Files.createTempDirectory(app.cacheDir.toPath(), "redirected")
        val sentinel = app.filesDir.resolve("source-123.image").apply { writeText("untouched") }
        val link = Files.createSymbolicLink(cache.resolve("photo-sources"), app.filesDir.toPath())
        try {
            val report = PrivateWorkRecovery.recover(cache.toFile(), app.filesDir, emptySet(), emptySet())
            assertTrue(report.failed > 0)
            assertEquals("untouched", sentinel.readText())
        } finally {
            Files.deleteIfExists(link)
            Files.deleteIfExists(cache)
        }
    }
}
