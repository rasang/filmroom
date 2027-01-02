package dev.filmroom

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import dev.filmroom.diagnostics.ImportOrigin
import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.export.ExportQueue
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditHistory
import dev.filmroom.model.EditorPreferences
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
    /** New owner on every launch. The previous editor really receives onCleared(). */
    private class Session(val app: Application) {
        private val operation = EditorViewModel::class.java.getDeclaredField("operationJob").apply {
            isAccessible = true
        }

        suspend fun await(done: () -> Boolean) = withTimeout(15_000L) {
            while (!done()) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
                delay(5)
            }
        }

        @Suppress("UNCHECKED_CAST")
        suspend fun awaitOperation(vm: EditorViewModel) {
            await { vm.state.value.startupReady && (operation.get(vm) as? Job)?.isCompleted == true }
            // The only unavailable part on the host is the native film renderer.
            if (vm.state.value.engineUnavailable != null) {
                val flow = EditorViewModel::class.java.getDeclaredField("mutable")
                    .apply { isAccessible = true }.get(vm) as MutableStateFlow<EditorUiState>
                flow.value = flow.value.copy(engineUnavailable = null)
                if (vm.currentPhotoId.isNotEmpty()) vm.renderLoadedPhoto()
            }
            if (vm.currentPhotoId.isNotEmpty()) await { vm.state.value.canExport }
        }

        suspend fun <T> launchEditor(block: suspend (EditorViewModel) -> T): T {
            val owner = object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
            try {
                val vm = ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory(app))[EditorViewModel::class.java]
                vm.localDetailEnabled = false
                vm.borderMemorySnapshot = { NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false) }
                vm.renderPreview = { b, _, _, _ -> b.copy(Bitmap.Config.ARGB_8888, false) }
                vm.detailPreviewEdge = { 96 }
                awaitOperation(vm)
                return block(vm)
            } finally {
                owner.viewModelStore.clear()
            }
        }

        suspend fun importThree(vm: EditorViewModel): List<BatchPhoto> {
            val inputs = listOf(0xffb13026, 0xff23ac72, 0xff2266bb).mapIndexed { i, color ->
                val png = Bitmap.createBitmap(96 + i, 64, Bitmap.Config.ARGB_8888)
                png.eraseColor(color.toInt())
                val bytes = ByteArrayOutputStream()
                assertTrue(png.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                png.recycle()
                Uri.parse("content://batch-restart-test/photo$i.png").also {
                    shadowOf(app.contentResolver).registerInputStream(it, bytes.toByteArray().inputStream())
                }
            }
            vm.importPhotos(inputs, ImportOrigin.UNKNOWN)
            awaitOperation(vm)
            val photos = vm.batchPhotos
            assertEquals(vm.state.value.message, listOf(96,97,98), photos.map { it.source.originalWidth })
            assertEquals(3, photos.map { it.id }.distinct().size)
            return photos
        }

        suspend fun select(vm: EditorViewModel, photo: BatchPhoto) {
            vm.selectBatchPhoto(photo.id)
            await { vm.currentPhotoId == photo.id && vm.state.value.canExport }
            assertEquals(photo.source.originalWidth, vm.state.value.original?.width)
            assertEquals(photo.parameters, vm.state.value.parameters)
        }

        suspend fun edit(vm: EditorViewModel, brightness: Float) {
            vm.parameters(vm.state.value.parameters.copy(brightness = brightness))
            await { vm.state.value.canExport }
            assertEquals(brightness, vm.state.value.parameters.brightness, 0f)
        }

        suspend fun removeCurrent(vm: EditorViewModel, next: BatchPhoto) {
            vm.removeBatchPhoto(vm.currentPhotoId)
            await { vm.currentPhotoId == next.id && vm.state.value.canExport }
        }

        fun disableRestore() { EditorPreferences(app).restoreLastPhoto = false }
    }

    private fun restartScenario(test: suspend Session.() -> Unit) = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        if (app is FilmroomApplication) {
            assertTrue(app.recoveryGate.awaitAttempt() is dev.filmroom.lifecycle.StartupRecoveryGate.State.Ready)
        }
        val preferences = EditorPreferences(app)
        val previous = preferences.restoreLastPhoto
        val session = app.getSharedPreferences("local-session", 0)
        session.edit().clear().commit()
        org.robolectric.shadows.ShadowStatFs.registerStats(app.filesDir.path,4096,1_000_000,1_000_000)
        org.robolectric.shadows.ShadowStatFs.registerStats(app.cacheDir.path,4096,1_000_000,1_000_000)
        try {
            preferences.restoreLastPhoto = true
            Session(app).test()
        } finally {
            preferences.restoreLastPhoto = previous
            session.edit().clear().commit()
        }
    }

    @Test fun restartPreservesOrderSelectionIndependentEditsAndInactiveSync() = restartScenario {
        val saved = launchEditor { vm ->
            val (_, b, c) = importThree(vm)
            edit(vm, .25f)
            select(vm, c)
            edit(vm, .75f)
            select(vm, b)
            edit(vm, .5f)
            vm.batchPhotos
        }
        assertTrue(saved.all { it.source.localFile.isFile })
        val synced = launchEditor { vm ->
            val restored = vm.batchPhotos
            assertEquals(saved.map { it.id }, restored.map { it.id })
            assertEquals(saved.map { it.parameters }, restored.map { it.parameters })
            assertEquals(saved[1].id, vm.currentPhotoId)
            assertEquals(saved[1].parameters, vm.state.value.parameters)
            restored.zip(saved).forEach { (now, old) -> assertNotSame(old.source, now.source) }
            for (photo in listOf(saved[2], saved[0], saved[1])) select(vm, photo)
            // Do not switch or edit the active photo after syncing an inactive target.
            vm.applyBatchSync(mapOf(saved[0].id to saved[0].parameters.copy(contrast = 1.25f)))
            assertEquals(listOf(1.25f, 1f, 1f), vm.batchPhotos.map { it.parameters.contrast })
            vm.batchPhotos
        }
        launchEditor { vm ->
            assertEquals(saved[1].id, vm.currentPhotoId)
            assertEquals(synced.map { it.parameters }, vm.batchPhotos.map { it.parameters })
            assertEquals(saved[2].parameters, vm.batchPhotos[2].parameters)
            select(vm, synced[0])
        }
    }

    @Test fun copyingFromHeldPhotoCanUpdateTheVisiblePhotoAndUndoAsOneStep() = restartScenario {
        val saved = launchEditor { vm ->
            val (a, b, c) = importThree(vm)
            select(vm, b)
            edit(vm, .75f)
            select(vm, a)
            val from = vm.batchPhotos[1].parameters
            vm.applyBatchSync(mapOf(a.id to from, b.id to a.parameters, c.id to from), b.id)
            assertEquals(a.id, vm.currentPhotoId)
            assertEquals(from, vm.state.value.parameters)
            assertEquals(listOf(from, from, from), vm.batchPhotos.map { it.parameters })
            vm.undo()
            assertEquals(a.parameters, vm.state.value.parameters)
            assertEquals(listOf(a.parameters, from, c.parameters), vm.batchPhotos.map { it.parameters })
            vm.redo()
            assertEquals(from, vm.state.value.parameters)
            vm.batchPhotos
        }
        launchEditor { vm ->
            assertEquals(saved[0].id, vm.currentPhotoId)
            assertEquals(saved.map { it.parameters }, vm.batchPhotos.map { it.parameters })
        }
    }

    @Test fun removingInactiveThenCurrentPhotoSurvivesRestartEvenWithLeasedInput() = restartScenario {
        val saved = launchEditor { vm -> importThree(vm) }
        val (a, b, c) = saved
        val lease = launchEditor { vm ->
            val source = vm.batchPhotos.single { it.id == b.id }.source
            source.retainDetailSource().also {
                vm.removeBatchPhoto(b.id)
                assertEquals(listOf(a.id, c.id), vm.batchPhotos.map { it.id })
            }
        }
        try {
            // A reader keeps the removed file alive. Only the saved membership can hide it.
            assertTrue(b.source.localFile.isFile)
            launchEditor { vm ->
                assertEquals(listOf(a.id, c.id), vm.batchPhotos.map { it.id })
                assertEquals(a.id, vm.currentPhotoId)
                removeCurrent(vm, c)
            }
            launchEditor { vm ->
                assertEquals(listOf(c.id), vm.batchPhotos.map { it.id })
                assertEquals(c.id, vm.currentPhotoId)
            }
        } finally { lease.close() }
    }

    @Test fun missingActiveFileFallsBackToFirstSurvivorAndMissingSiblingDoesNotBlockIt() = restartScenario {
        val saved = launchEditor { vm ->
            val (_, b, _) = importThree(vm)
            edit(vm, .25f)
            select(vm, b)
            edit(vm, .5f)
            vm.batchPhotos
        }
        val (a, b, c) = saved
        // Remove both private names. Losing only the cache name is recoverable.
        assertTrue(requireNotNull(b.source.sessionPin).delete())
        assertTrue(b.source.localFile.delete())
        launchEditor { vm ->
            assertEquals(listOf(a.id, c.id), vm.batchPhotos.map { it.id })
            assertEquals(a.id, vm.currentPhotoId)
            assertEquals(a.parameters, vm.state.value.parameters)
            select(vm, c)
        }
        assertTrue(requireNotNull(a.source.sessionPin).delete())
        assertTrue(a.source.localFile.delete())
        launchEditor { vm ->
            assertEquals(listOf(c.id), vm.batchPhotos.map { it.id })
            assertEquals(c.id, vm.currentPhotoId)
            assertEquals(c.parameters, vm.state.value.parameters)
        }
    }

    @Test fun cacheEvictionRecoversEntireBatchFromProtectedOriginals() = restartScenario {
        val saved = launchEditor { vm ->
            val (_, b, _) = importThree(vm)
            edit(vm, .25f)
            select(vm, b)
            edit(vm, .5f)
            vm.batchPhotos
        }
        for (entry in saved) {
            val pin = requireNotNull(entry.source.sessionPin)
            assertTrue(pin.isFile)
            assertTrue(java.nio.file.Files.isSameFile(pin.toPath(), entry.source.localFile.toPath()))
            assertTrue(entry.source.localFile.delete())
        }
        launchEditor { vm ->
            assertEquals(saved.map { it.id }, vm.batchPhotos.map { it.id })
            assertEquals(saved.map { it.parameters }, vm.batchPhotos.map { it.parameters })
            assertEquals(saved[1].id, vm.currentPhotoId)
            assertTrue(vm.batchPhotos.all { it.source.localFile.isFile })
        }
    }

    @Test fun missingEntireBatchPreservesEditsAcrossWrongReselectionThenMatchesByBytes() = restartScenario {
        val saved = launchEditor { vm ->
            val (_, b, _) = importThree(vm)
            edit(vm, .25f)
            select(vm, b)
            edit(vm, .5f)
            vm.batchPhotos
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val original = saved[1].source.localFile.readBytes()
        val sameName = Uri.parse(requireNotNull(saved[1].source.originalUri))
        val wrong = Bitmap.createBitmap(97, 64, Bitmap.Config.ARGB_8888)
        wrong.eraseColor(0xffb43115.toInt())
        val bytes = ByteArrayOutputStream()
        assertTrue(wrong.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        wrong.recycle()
        val prefs = app.getSharedPreferences("local-session", 0)
        val initial = prefs.all
        for (entry in saved) {
            assertTrue(requireNotNull(entry.source.sessionPin).delete())
            assertTrue(entry.source.localFile.delete())
        }
        launchEditor { vm ->
            assertTrue(vm.state.value.restoreRetryAvailable)
            assertEquals(initial, prefs.all)
            vm.postponeRestore()
            shadowOf(app.contentResolver).registerInputStream(sameName, bytes.toByteArray().inputStream())
            vm.importPhoto(sameName, ImportOrigin.UNKNOWN)
            awaitOperation(vm)
            assertEquals(97, vm.state.value.photo!!.originalWidth)
            assertNotEquals(saved[1].parameters.brightness, vm.state.value.parameters.brightness)
            assertEquals(4, BatchSessionStore.retained(prefs.all).first.size)
        }
        launchEditor { vm ->
            val newUri = Uri.parse("content://batch-restart-test/other-name.png")
            shadowOf(app.contentResolver).registerInputStream(newUri, original.inputStream())
            vm.importPhoto(newUri, ImportOrigin.UNKNOWN)
            awaitOperation(vm)
            assertEquals(saved[1].parameters, vm.state.value.parameters)
            assertEquals(4, BatchSessionStore.retained(prefs.all).first.size)
            assertFalse(saved[1].id in BatchSessionStore.retained(prefs.all).first)
        }
        launchEditor { vm ->
            assertEquals(saved[1].parameters, vm.state.value.parameters)
            assertEquals(2, vm.batchPhotos.size)
        }
    }

    @Test fun disabledRestoreSkipsBothSavedBatchAndActivePhoto() = restartScenario {
        val saved = launchEditor { vm -> importThree(vm) }
        assertTrue(saved.all { it.source.localFile.isFile })
        disableRestore()
        launchEditor { vm ->
            assertTrue(vm.batchPhotos.isEmpty())
            assertNull(vm.state.value.photo)
            assertNull(vm.state.value.original)
            assertFalse(vm.state.value.restoreRetryAvailable)
        }
    }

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

    @Test(timeout = 60000)
    fun multiImportFollowsResetOnImportPreferenceWithoutOverwritingPriorPhoto() = restartScenario {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = EditorPreferences(app)
        val previousReset = prefs.resetOnImport
        try {
            for (reset in listOf(false, true)) {
                prefs.resetOnImport = reset
                launchEditor { vm ->
                    fun pngUri(name: String, width: Int, color: Int): Uri {
                        val png = Bitmap.createBitmap(width, 64, Bitmap.Config.ARGB_8888)
                        png.eraseColor(color)
                        val bytes = ByteArrayOutputStream()
                        assertTrue(png.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                        png.recycle()
                        return Uri.parse("content://multi-default-test/$reset/$name.png").also {
                            shadowOf(app.contentResolver).registerInputStream(it, bytes.toByteArray().inputStream())
                        }
                    }

                    // 1. Import a single initial photo and heavily customize its parameters + border drafts.
                    val firstUri = pngUri("initial", 96, 0xffc04030.toInt())
                    vm.importPhoto(firstUri, ImportOrigin.PHOTO_PICKER)
                    awaitOperation(vm)
                    val initialPhoto = vm.batchPhotos.single()
                    val frame = dev.filmroom.border.IndependentBorderSelection.Template(
                        dev.filmroom.border.IndependentBorderTemplate.BARCODE_135,
                        frame = 19,
                        format135 = dev.filmroom.border.Format135.XPAN,
                    )
                    val withFrame = EditorState(
                        filmStock = "cinestill_800t",
                        paperStock = "kodak_2383",
                        brightness = 1.4f,
                        contrast = 1.3f,
                        grain = 0.4f,
                        diffusionFilter = "black_pro_mist",
                        diffusionStrength = 0.7f,
                    ).selectIndependentBorder(frame)
                    vm.parameters(withFrame)
                    val customized = withFrame.selectIndependentBorder(dev.filmroom.border.IndependentBorderSelection.Off)
                    vm.parameters(customized)
                    await { vm.state.value.canExport }
                    assertEquals(customized, vm.state.value.parameters)
                    assertEquals(frame, vm.state.value.disabledBorder)

                    // 2. Multi-import two new photos: respect resetOnImport just like single-photo import.
                    val batchUris = listOf(
                        pngUri("batch0", 97, 0xff309050.toInt()),
                        pngUri("batch1", 98, 0xff3050b0.toInt()),
                    )
                    vm.importPhotos(batchUris, ImportOrigin.PHOTO_PICKER)
                    awaitOperation(vm)

                    val photos = vm.batchPhotos
                    assertEquals(3, photos.size)
                    val imported = photos.filter { it.id != initialPhoto.id }
                    assertEquals(2, imported.size)
                    val expectedParams = if (reset) {
                        customized.processingDefaults("kodak_2383", "print").selectFilmBorder(false)
                    } else {
                        customized
                    }
                    for (photo in imported) {
                        assertEquals("Multi-imported photo must follow resetOnImport=$reset", expectedParams, photo.parameters)
                    }
                    assertEquals(expectedParams, vm.state.value.parameters)
                    if (reset) {
                        assertEquals(dev.filmroom.model.BorderDrafts(), vm.state.value.borderDrafts)
                        assertNull(vm.state.value.disabledBorder)
                    } else {
                        assertEquals(frame, vm.state.value.disabledBorder)
                    }

                    // 3. Previously edited photo must keep its custom parameters & border drafts intact when selected back.
                    val prior = photos.single { it.id == initialPhoto.id }
                    assertEquals(customized, prior.parameters)
                    select(vm, prior)
                    assertEquals(customized, vm.state.value.parameters)
                    assertEquals(frame, vm.state.value.disabledBorder)
                }
                app.getSharedPreferences("local-session", 0).edit().clear().commit()
            }
        } finally {
            prefs.resetOnImport = previousReset
        }
    }

    private fun Session.pin(id: String) =
        app.noBackupFilesDir.resolve(dev.filmroom.io.SessionOriginals.DIRECTORY).resolve(id)

    @Config(application = FilmroomApplication::class)
    @Test fun enablingRestoreBySettingsBackupProtectsAndTracksTheActiveBatch() = restartScenario {
        disableRestore()
        launchEditor { vm ->
            val (a, b, c) = importThree(vm)
            assertFalse(pin(b.id).isFile)
            // BackupSettings writes this key directly, bypassing the typed setter.
            assertTrue(app.getSharedPreferences("editor-preferences", 0).edit()
                .putBoolean("restore-last-photo", true).commit())
            await { vm.batchPhotos.all { it.source.sessionPin == pin(it.id) && pin(it.id).isFile } }
            edit(vm, .5f)
            val prefs = app.getSharedPreferences("local-session", 0)
            val rows = BatchSessionStore.read(prefs.all, a.id, "")
            assertEquals(3, rows.size)
            assertTrue(rows.all { it.source.sha != null })
            vm.removeBatchPhoto(b.id)
            await { !b.source.localFile.exists() && !pin(b.id).exists() }
            assertFalse(b.id in BatchSessionStore.retained(prefs.all).first)
            assertTrue(pin(a.id).isFile && pin(c.id).isFile)
        }
    }

    private fun png(): ByteArray {
        val data = ByteArrayOutputStream()
        val image = Bitmap.createBitmap(98, 64, Bitmap.Config.ARGB_8888)
        image.eraseColor(0xff557799.toInt())
        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, data))
        image.recycle()
        return data.toByteArray()
    }

    @Config(application = FilmroomApplication::class)
    @Test fun enablingRestoreRetainsTheDigestForAuthorizedUriRecovery() = restartScenario {
        disableRestore()
        val uri = Uri.parse("content://session-test/selected.png")
        val data = png()
        val saved = launchEditor { vm ->
            shadowOf(app.contentResolver).registerInputStream(uri, data.inputStream())
            vm.importPhoto(uri, ImportOrigin.FILES_PICKER)
            awaitOperation(vm)
            assertTrue(app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission })
            EditorPreferences(app).restoreLastPhoto = true
            await { vm.batchPhotos.single().source.sessionPin?.isFile == true }
            edit(vm, .625f)
            vm.batchPhotos.single()
        }
        shadowOf(app.contentResolver).registerInputStream(uri, data.inputStream())
        assertTrue(pin(saved.id).delete())
        assertTrue(saved.source.localFile.delete())
        assertEquals(0, app.recoverPrivateWork().failed)
        launchEditor { vm ->
            assertEquals(saved.id, vm.currentPhotoId)
            assertEquals(saved.parameters, vm.state.value.parameters)
        }
    }

    private suspend fun Session.toggleDuringRead(vm: EditorViewModel, enabled: Boolean) {
        val uri = Uri.parse("content://session-test/blocked.png")
        val hold = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        shadowOf(app.contentResolver).registerInputStream(uri, object : java.io.ByteArrayInputStream(png()) {
            override fun read(buf: ByteArray, off: Int, len: Int): Int {
                entered.countDown()
                check(hold.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return super.read(buf, off, len)
            }
        })
        try {
            vm.importPhoto(uri, ImportOrigin.UNKNOWN)
            await { entered.count == 0L }
            EditorPreferences(app).restoreLastPhoto = enabled
        } finally { hold.countDown() }
        awaitOperation(vm)
        assertNotNull(vm.batchPhotos.single().source.sessionSha)
        assertEquals(enabled, pin(vm.currentPhotoId).isFile)
    }

    @Config(application = FilmroomApplication::class)
    @Test fun disablingRestoreDuringImportDoesNotLeaveAPrivateCopy() = restartScenario {
        launchEditor { vm -> toggleDuringRead(vm, false) }
    }

    @Config(application = FilmroomApplication::class)
    @Test fun enablingRestoreDuringImportProtectsTheNewOriginal() = restartScenario {
        disableRestore()
        launchEditor { vm -> toggleDuringRead(vm, true) }
    }
}
