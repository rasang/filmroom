package dev.filmroom

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.filmroom.diagnostics.ImportOrigin
import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.export.ExportQueue
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditHistory
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29], application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatchSessionHostTest {
    @Test fun groupUndoThenDivergeAndForgetOneTarget() {
        val t = BatchTimeline()
        val h = mapOf("a" to EditHistory(), "b" to EditHistory(), "c" to EditHistory())
        fun edit(ids: Set<String>, brightness: Float) {
            ids.forEach { h.getValue(it).update(EditorState(brightness = brightness)) }
            t.commit(ids, h::get)
        }
        edit(setOf("a"), .1f)
        edit(setOf("b","c"), .5f)
        edit(setOf("b"), .6f)
        assertEquals(setOf("b"), t.move(false, h::get))
        assertEquals(setOf("b","c"), t.move(false, h::get))
        assertEquals(.1f, h.getValue("a").current.brightness)
        assertEquals(EditorState(), h.getValue("b").current)
        assertEquals(EditorState(), h.getValue("c").current)
        t.move(true, h::get)
        edit(setOf("a"), .7f)
        assertFalse(t.canRedo)
        assertFalse(h.getValue("b").canRedo)
        t.forget(setOf("b"))
        assertEquals(setOf("a"), t.move(false, h::get))
        assertEquals(setOf("c"), t.move(false, h::get))
        assertEquals(EditorState(), h.getValue("c").current)
        assertEquals(.5f, h.getValue("b").current.brightness)
    }

    @Test fun cancellingDuringCaptureSettlesAcceptedJobsAndClosesTheGate() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        org.robolectric.shadows.ShadowStatFs.registerStats(app.filesDir.path,4096,1_000_000,1_000_000)
        val batch = java.util.UUID.randomUUID().toString()
        val entering = CompletableDeferred<Unit>()
        val queue = ExportQueue(app, beforeCapture = { job ->
            if (job.batch?.index == 1) {
                entering.complete(Unit)
                awaitCancellation()
            }
        })
        val input = app.cacheDir.resolve("batch-interrupt.png")
        val b = Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888)
        input.outputStream().use { assertTrue(b.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val photo = dev.filmroom.io.PhotoSource(input,input.name,"image/png",64,64,input.length())
        suspend fun submit(index: Int) = queue.enqueue(photo,EditorState(),ExportFormat.PNG,null,95,b,
            batch = dev.filmroom.export.BatchTag(batch,index,3))
        val first = submit(0)
        val next = async { submit(1) }
        try {
            withTimeout(8000) {
                entering.await()
                queue.cancelBatch(batch)
                next.join()
            }
            assertTrue(next.isCancelled)
            assertTrue(queue.isBatchCancelled(batch))
            assertTrue(runCatching { submit(2) }.exceptionOrNull() is CancellationException)
            val jobs = queue.jobs.value.filter { it.batch?.id == batch }
            assertEquals(2,jobs.size)
            assertTrue(jobs.all { it.state == dev.filmroom.export.ExportJobState.CANCELLED })
            assertFalse(queue.store.directory(first.id).resolve("source.image").exists())
            assertTrue(input.isFile)
        } finally {
            queue.finishBatchIntake(batch)
            b.recycle()
            input.delete()
        }
        assertFalse(queue.isBatchCancelled(batch))
    }

    @Test fun stopFromQueueKeepsOnlyDurableUnfinishedInputsAndResumesAfterRestart() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        org.robolectric.shadows.ShadowStatFs.registerStats(app.filesDir.path,4096,1_000_000,1_000_000)
        val batch = java.util.UUID.randomUUID().toString()
        val queue = ExportQueue(app)
        val input = app.cacheDir.resolve("batch-resume.png")
        val b = Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888)
        input.outputStream().use { assertTrue(b.compress(Bitmap.CompressFormat.PNG,100,it)) }
        val photo = dev.filmroom.io.PhotoSource(input,input.name,"image/png",64,64,input.length())
        try {
            val jobs = (0..2).map { i -> queue.enqueue(photo,EditorState(brightness = i * .1f),ExportFormat.PNG,null,95,b,
                batch = dev.filmroom.export.BatchTag(batch,i,3)) }
            queue.finishBatchIntake(batch)
            val done = jobs.first().copy(state=dev.filmroom.export.ExportJobState.COMPLETED,mediaUri="content://media/external/images/media/42")
            queue.store.update(done)
            queue.cancelBatch(batch, allowResume = true)
            val restored = ExportQueue(app)
            for (job in jobs.drop(1)) {
                val cancelled = requireNotNull(restored.store.get(job.id))
                assertEquals(dev.filmroom.export.ExportJobState.CANCELLED,cancelled.state)
                assertTrue(cancelled.retainedBatchInput)
                val held = restored.store.directory(job.id).resolve("source.image")
                assertArrayEquals(input.readBytes(),held.readBytes())
                restored.retry(job.id)
                val resumed = requireNotNull(restored.store.get(job.id))
                assertEquals(dev.filmroom.export.ExportJobState.RETRY,resumed.state)
                assertEquals(job.parameters,resumed.parameters)
                assertFalse(resumed.retainedBatchInput)
                restored.cancel(job.id)
                assertFalse(held.exists())
            }
            restored.retry(done.id)
            assertEquals(done.mediaUri,restored.store.get(done.id)?.mediaUri)
            assertEquals(dev.filmroom.export.ExportJobState.COMPLETED,restored.store.get(done.id)?.state)
            assertTrue(input.exists())
        } finally {
            queue.finishBatchIntake(batch)
            b.recycle()
            input.delete()
        }
    }

    // Real picker streams, private copies, Binder-independent queue and file journal.
    // The host has no phone JNI renderer. Only the preview renderer is substituted here.
    @Suppress("UNCHECKED_CAST")
    @Test fun importSwitchSyncExportAndRemoveUseDistinctFilesAndHistory() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("local-session",0).edit().clear().commit()
        org.robolectric.shadows.ShadowStatFs.registerStats(app.filesDir.path,4096,1_000_000,1_000_000)
        org.robolectric.shadows.ShadowStatFs.registerStats(app.cacheDir.path,4096,1_000_000,1_000_000)
        val singleton = ExportQueue::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val previous = singleton.get(null)
        singleton.set(null,null)
        try {
            val vm = EditorViewModel(app)
            val flow = EditorViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
                .get(vm) as MutableStateFlow<EditorUiState>
            val op = EditorViewModel::class.java.getDeclaredField("operationJob").apply { isAccessible = true }
            suspend fun await(done: () -> Boolean) {
                withTimeout(15000) {
                    while (!done()) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16)); delay(5) }
                }
            }
            await { vm.state.value.startupReady && (op.get(vm) as? Job)?.isCompleted == true }
            vm.localDetailEnabled = false
            vm.borderMemorySnapshot = { NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false) }
            vm.renderPreview = { b, _, _, _ -> b.copy(Bitmap.Config.ARGB_8888,false) }
            vm.detailPreviewEdge = { 96 }
            val uris = (0..3).map { i ->
                val data = ByteArrayOutputStream()
                if (i != 1) Bitmap.createBitmap(96 + i,64,Bitmap.Config.ARGB_8888).apply {
                    eraseColor(0xff587b86.toInt() + i)
                    assertTrue(compress(Bitmap.CompressFormat.PNG,100,data))
                    recycle()
                }
                Uri.parse("content://batch-import-test/photo$i.png").also {
                    shadowOf(app.contentResolver).registerInputStream(it, data.toByteArray().inputStream())
                }
            }
            vm.importPhotos(uris,ImportOrigin.UNKNOWN)
            await { (op.get(vm) as? Job)?.isCompleted == true }
            val photos = vm.batchPhotos
            assertEquals(vm.state.value.message, listOf(96,98,99), photos.map { it.source.originalWidth })
            assertEquals(3, photos.map { it.id }.toSet().size)
            assertTrue(photos.all { it.source.localFile.isFile && it.thumbnail != null })
            val (a,b,c) = photos
            assertEquals(a.id,vm.currentPhotoId)
            flow.value = flow.value.copy(engineUnavailable = null)
            vm.parameters(a.parameters.copy(brightness = .5f))
            await { flow.value.canExport }
            val edits = mapOf(b.id to b.parameters.copy(brightness = .6f), c.id to c.parameters.copy(brightness = .7f))
            vm.applyBatchSync(edits)
            vm.applyBatchSync(edits)
            vm.undo()
            assertEquals(b.parameters,vm.batchPhotos[1].parameters)
            assertEquals(c.parameters,vm.batchPhotos[2].parameters)
            vm.redo()
            vm.selectBatchPhoto(b.id)
            assertEquals(b.id, vm.navigationPhotoId)
            vm.selectBatchPhoto(a.id)
            assertEquals(a.id, vm.navigationPhotoId)
            repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16)); delay(5) }
            assertEquals(a.id,vm.currentPhotoId)
            vm.selectBatchPhoto(c.id)
            await { vm.currentPhotoId == c.id && flow.value.canExport }
            assertEquals(.7f,flow.value.parameters.brightness)
            vm.exportSelection(setOf(b.id,a.id), ExportFormat.PNG, 2560, 95, "sRGB")
            vm.exportSelection(setOf(b.id,a.id), ExportFormat.PNG, 2560, 95, "sRGB")
            vm.processingScreenLeft()
            await { !flow.value.exporting }
            val q = withContext(Dispatchers.IO) { ExportQueue.get(app) }
            val children = q.jobs.value.filter { it.batch != null }.sortedBy { it.batch!!.index }
            assertEquals(flow.value.message,2,children.size)
            assertEquals(1,children.map { it.batch!!.id }.distinct().size)
            assertEquals(listOf(.5f,.6f),children.map { it.parameters.brightness })
            assertTrue(children.all { it.inputReady && it.maxEdge == null })
            vm.removeBatchPhotos(setOf(a.id,b.id,c.id))
            assertEquals(3,vm.batchPhotos.size)
            vm.removeBatchPhotos(setOf(b.id,c.id))
            await { vm.currentPhotoId == a.id }
            assertEquals(1,vm.batchPhotos.size)
            await { !b.source.localFile.exists() && !c.source.localFile.exists() }
            assertTrue(a.source.localFile.exists())
            assertTrue(children.all { q.store.directory(it.id).resolve("source.image").length() > 0 })
            withContext(Dispatchers.IO) { children.forEach { q.cancel(it.id) } }
        } finally { singleton.set(null,previous) }
    }
}
