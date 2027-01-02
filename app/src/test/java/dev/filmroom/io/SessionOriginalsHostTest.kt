package dev.filmroom.io

import android.app.Application
import android.content.Intent
import android.net.Uri
import dev.filmroom.BatchSessionStore
import dev.filmroom.OperationTrace
import dev.filmroom.diagnostics.*
import dev.filmroom.lifecycle.PrivateWorkRecovery
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class SessionOriginalsHostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val cache get() = app.cacheDir.resolve("photo-sources").apply { mkdirs() }
    private val pins get() = app.noBackupFilesDir.resolve(SessionOriginals.DIRECTORY)
    private val input = byteArrayOf(1, 2, 3, 4)
    private val uri = Uri.parse("content://photos/selected")
    private val digest = SessionOriginals.hex(SessionOriginals.digest().digest(input))
    private val row = BatchSessionStore.Source("source-selected.image", "private", null, uri.toString(), digest)

    @Test fun exactVerifiedGrantRecoversOnlyTheExpectedOriginal() = runBlocking {
        val owner = SessionOriginals(app)
        val file = File(cache, row.id)
        val resolver = app.contentResolver
        resolver.takePersistableUriPermission(Uri.parse("content://photos/other"), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        shadowOf(resolver).registerInputStream(uri, input.inputStream())
        val denied = assertThrows(SessionOriginals.Unavailable::class.java) { owner.open(row, coroutineContext) }
        assertEquals(SessionRecoveryInfo.Original.UNAUTHORIZED, denied.reason)
        assertFalse(file.exists())
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        shadowOf(resolver).registerInputStream(uri, input.reversedArray().inputStream())
        val mismatch = assertThrows(SessionOriginals.Unavailable::class.java) { owner.open(row, coroutineContext) }
        assertEquals(SessionRecoveryInfo.Original.IDENTITY_MISMATCH, mismatch.reason)
        assertFalse(file.exists())
        assertTrue(cache.listFiles().orEmpty().none { it.name.endsWith(".part") })
        shadowOf(resolver).registerInputStream(uri, input.inputStream())
        val restored = owner.open(row, coroutineContext)
        assertEquals(SessionRecoveryInfo.Original.PERSISTED_URI, restored.original)
        assertArrayEquals(input, file.readBytes())
        assertArrayEquals(input, requireNotNull(restored.pin).readBytes())
        assertEquals(digest, restored.sha)
    }

    @Test fun changingSwitchKeepsACacheCopyAndNeverFollowsPrivateLinks() = runBlocking {
        val owner = SessionOriginals(app)
        val file = File(cache, row.id).apply { writeBytes(input) }
        val pin = File(pins, row.id)
        owner.reconcile(row, false, coroutineContext)
        assertFalse(pin.exists())
        owner.reconcile(row, true, coroutineContext)
        assertTrue(Files.isSameFile(file.toPath(), pin.toPath()))
        owner.reconcile(row, false, coroutineContext)
        assertFalse(pin.exists())
        assertArrayEquals(input, file.readBytes())
        val sentinel = app.filesDir.resolve("other.image").apply { writeBytes(input) }
        Files.createSymbolicLink(pin.toPath(), sentinel.toPath())
        assertNull(owner.protect(file, digest, coroutineContext))
        assertTrue(file.delete())
        assertThrows(SessionOriginals.Unavailable::class.java) { owner.open(row.copy(sha = null), coroutineContext) }
        assertThrows(SessionOriginals.Unavailable::class.java) { owner.open(row.copy(id = "../other.image"), coroutineContext) }
        assertArrayEquals(input, sentinel.readBytes())
        assertFalse(file.exists())
        Unit
    }

    @Test fun tamperedBytesAndCancelledCopiesNeverReplaceASavedOriginal() = runBlocking {
        val owner = SessionOriginals(app)
        val file = File(cache, row.id).apply { writeBytes(input) }
        val pin = requireNotNull(owner.protect(file, digest, coroutineContext))
        val stamp = SessionOriginals.stamp(file)
        val previous = file.lastModified()
        file.writeBytes(input.reversedArray())
        assertTrue(file.setLastModified(previous))
        val mismatch = assertThrows(SessionOriginals.Unavailable::class.java) {
            owner.open(row.copy(stamp = stamp), coroutineContext)
        }
        assertEquals(SessionRecoveryInfo.Original.IDENTITY_MISMATCH, mismatch.reason)
        assertTrue(file.delete())
        assertTrue(pin.delete())
        val resolver = app.contentResolver
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val job = Job()
        shadowOf(resolver).registerInputStream(uri, object : java.io.ByteArrayInputStream(input) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                job.cancel()
                return super.read(b, off, len)
            }
        })
        assertThrows(CancellationException::class.java) { owner.open(row, job) }
        assertFalse(file.exists())
        assertFalse(pin.exists())
        assertTrue(cache.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test fun recoveryCountsOwnedNamesAndKeepsBorrowedSpoolAndProtectedOriginal() {
        pins.mkdirs()
        val saved = File(pins, row.id).apply { writeBytes(input) }
        val unrelated = File(pins, "unrelated.bin").apply { writeBytes(input) }
        File(pins, "source-stale.image").writeBytes(input)
        File(pins, "restore-123.part").writeBytes(input)
        val borrowed = File(cache, "raw-source-${UUID.randomUUID()}.rgb").apply { writeBytes(input) }
        val orphan = File(cache, "raw-source-${UUID.randomUUID()}.rgb").apply { writeBytes(input) }
        RawDevelopmentCache.recordFile(orphan).writeText("{}")
        val trash = app.filesDir.resolve("export-jobs/.cleanup-trash").apply { mkdirs() }
        File(trash, "partial").writeText("test")
        val report = PrivateWorkRecovery.recover(app.cacheDir, app.filesDir, setOf(row.id),
            setOf(borrowed.name), app.noBackupFilesDir)
        assertEquals(0, report.failed)
        assertTrue(saved.exists() && borrowed.exists() && unrelated.exists())
        assertFalse(orphan.exists() || RawDevelopmentCache.recordFile(orphan).exists())
        val expected = SessionRecoveryInfo(originalsRemoved = 1, spoolsRemoved = 1, recordsRemoved = 1, exportRemoved = 1)
        assertEquals(expected, report.categories)
        assertEquals(expected, SafeInfo.parse(SafeInfo(sessionRecovery = expected).fields()).sessionRecovery)
    }

    @Test fun diagnosticGrantSurvivesClosedImportAndRestoreContainsOnlyCategories() = runBlocking {
        val root = Files.createTempDirectory("session-recovery-").toFile()
        val clock = object : DiagnosticClock {
            override fun wallMs() = 1000L
            override fun elapsedMs() = 1000L
        }
        val field = Diagnostics::class.java.getDeclaredField("store").apply { isAccessible = true }
        val previous = field.get(null)
        try {
            DiagnosticStore(root, clock).use { store ->
                field.set(null, store)
                OperationTrace.run(Operation.IMPORT) { it.commitState() }
                val grant = OriginalPhotoAccess.retainAdopted(app, uri, ImportOrigin.FILES_PICKER)
                assertEquals(OriginalPhotoGrant.PERSISTED, grant)
                val trace = SessionRecoveryTrace(true, true)
                trace.begin()
                trace.observe(SessionRecoveryInfo(original = SessionRecoveryInfo.Original.PROTECTED,
                    spool = SessionRecoveryInfo.Spool.MISSING))
                trace.result = SessionRecoveryInfo.Result.CANCELLED
                trace.end()
                val events = store.snapshot(5).events
                val closed = events.single { it.operation == Operation.IMPORT && it.stage == Stage.END }
                val result = events.single { it.info.importDiagnostic?.originalPhotoGrant == grant }
                assertTrue(result.sequence > closed.sequence)
                assertNotEquals(closed.operationId, result.operationId)
                assertEquals(Outcome.CANCELLED, events.last().outcome)
                for (event in events) {
                    assertFalse(event.line().contains(uri.toString()))
                    assertFalse(event.line().contains(row.id))
                    assertFalse(event.line().contains(digest))
                    assertEquals(event, DiagnosticEvent.parse(event.line()))
                }
                assertNull(SafeInfo.parse(mapOf("restoreOriginal" to uri.toString(), "cleanupSpools" to "-1")).sessionRecovery)
            }
        } finally { field.set(null, previous); root.deleteRecursively() }
    }
}
