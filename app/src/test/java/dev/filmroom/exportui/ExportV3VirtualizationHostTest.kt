package dev.filmroom.exportui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.recyclerview.widget.RecyclerView
import dev.filmroom.ExportQueueActivity
import dev.filmroom.R
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.export.BatchTag
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportJobStore
import dev.filmroom.export.ExportQueue
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import dev.filmroom.resetAndroidViewModelFactoryForHostTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * Virtualization, O(viewport) ViewHolder caps, pure-progress payload isolation,
 * and anti-stale-image cancellation tests (README Section 7 & 8.2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class, qualifiers = "w360dp-h780dp-port-mdpi")
class ExportV3VirtualizationHostTest {

    @Before
    fun setup() {
        resetAndroidViewModelFactoryForHostTest()
        val singleton = ExportQueue::class.java.getDeclaredField("instance").apply { isAccessible = true }
        singleton.set(null, null)
        L10n.choose(RuntimeEnvironment.getApplication(), "zh")
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")
        RuntimeEnvironment.setFontScale(1f)
    }

    private fun render(a: ExportQueueActivity, jobs: List<ExportJob>) {
        a.previewSequenceEnabled = false
        ExportQueueActivity::class.java.getDeclaredMethod("render", List::class.java)
            .apply { isAccessible = true }
            .invoke(a, jobs)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun layout(a: ExportQueueActivity, w: Int = 360, h: Int = 780) {
        val root = a.findViewById<ViewGroup>(android.R.id.content)
        repeat(2) {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, w, h)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun awaitItems(rv: RecyclerView, expected: Int) {
        repeat(300) {
            shadowOf(Looper.getMainLooper()).idle()
            if ((rv.adapter?.itemCount ?: 0) == expected) return
            Thread.sleep(5)
        }
        assertEquals(expected, rv.adapter?.itemCount)
    }

    private fun single(index: Int, state: ExportJobState = ExportJobState.COMPLETED) = ExportJob(
        id = ExportJobStore.newId(),
        createdAt = 1000L + index,
        parameters = EditorState(),
        width = 4000,
        height = 3000,
        format = ExportFormat.JPEG,
        quality = 95,
        state = state,
        progress = ExportDisplayProgress(if (state == ExportJobState.COMPLETED) 8 else 4, 20, 100),
        mediaUri = if (state == ExportJobState.COMPLETED) "content://media/external/images/media/$index" else null,
    )

    @Test
    fun listOf300And1000ItemsCreatesStrictlyViewportBoundedViewHolders() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            val rv = a.findViewById<RecyclerView>(R.id.export_queue_scroll)

            // 300 items
            val list300 = List(300) { single(it) }
            a.metrics.reset()
            render(a, list300)
            awaitItems(rv, 300)
            layout(a)
            val created300 = a.metrics.createdHolders.get()
            assertTrue("300-item list must create O(viewport) holders (<= 20), actual=$created300", created300 in 1..20)
            assertTrue("Attached children must be viewport-bounded, actual=${rv.childCount}", rv.childCount in 1..20)

            // Scale up to 1,000 items -> created ViewHolders MUST NOT scale linearly with N!
            val list1000 = List(1000) { single(it) }
            render(a, list1000)
            awaitItems(rv, 1000)
            layout(a)
            val created1000 = a.metrics.createdHolders.get()
            assertTrue("1000-item list must remain O(viewport) (<= 25), actual=$created1000", created1000 in 1..25)
            assertTrue("Attached children for 1000 items must remain viewport-bounded, actual=${rv.childCount}", rv.childCount in 1..20)
        }
    }

    @Test
    fun expanded300PhotoBatchVirtualizesGridRowsInsteadOfCreating300Tiles() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            val rv = a.findViewById<RecyclerView>(R.id.export_queue_scroll)
            val batchId = ExportJobStore.newId()
            val batch300 = List(300) { i ->
                ExportJob(
                    id = ExportJobStore.newId(),
                    createdAt = 2000L + i,
                    parameters = EditorState(),
                    width = 4000,
                    height = 3000,
                    format = ExportFormat.JPEG,
                    quality = 95,
                    state = ExportJobState.COMPLETED,
                    progress = ExportDisplayProgress(8, 100, 100),
                    mediaUri = "content://media/external/images/media/${i + 1}",
                    batch = BatchTag(batchId, i, 300),
                )
            }
            a.metrics.reset()
            render(a, batch300)
            awaitItems(rv, 1)
            layout(a)

            // Expand 300-photo batch -> flattened rows = 1 batch card + 1 header + 100 3-cell rows = 102 items!
            val expandBtn = requireNotNull(a.window.decorView.findViewWithTag<Button>("batch-expand:$batchId"))
            assertTrue(expandBtn.performClick())
            awaitItems(rv, 102)
            layout(a)

            val created = a.metrics.createdHolders.get()
            assertTrue("300-photo expanded batch must create O(viewport) row holders (<= 25), actual=$created", created in 2..25)
            assertTrue("Attached children must be viewport-bounded, actual=${rv.childCount}", rv.childCount in 2..20)
        }
    }

    @Test
    fun pureProgressTicksUsePayloadBindsWithoutFullRebindOrSelectionJumpOrLiveRestart() {
        RuntimeEnvironment.setQualifiers("w768dp-h920dp-mdpi")
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            val completed = single(1, ExportJobState.COMPLETED)
            var running = single(2, ExportJobState.RUNNING)
            render(a, listOf(completed, running))
            layout(a, 768, 920)

            // Select the completed job on right pane
            requireNotNull(a.window.decorView.findViewWithTag<Button>("card-preview:${completed.id}")).performClick()
            layout(a, 768, 920)
            assertEquals(completed.id, a.uiState.selectedJobId)

            val fullBefore = a.metrics.fullBinds.get()
            val liveInitsBefore = a.metrics.liveInits.get()
            val payloadBefore = a.metrics.payloadBinds.get()

            // Emit 15 pure progress ticks on the running job
            for (pct in 25..95 step 5) {
                running = running.copy(progress = ExportDisplayProgress(5, pct.toLong(), 100))
                render(a, listOf(completed, running))
                layout(a, 768, 920)
            }

            assertTrue("Progress ticks must trigger payload binds", a.metrics.payloadBinds.get() > payloadBefore)
            assertEquals("Pure progress ticks must NOT trigger full rebinds", fullBefore, a.metrics.fullBinds.get())
            assertEquals("Pure progress ticks must NOT re-initialize Live", liveInitsBefore, a.metrics.liveInits.get())
            assertEquals("Selection on right pane must never jump on progress ticks", completed.id, a.uiState.selectedJobId)
        }
    }

    @Test
    fun imageLoaderDropsStaleAsyncResultsAndCountsStaleDrop() = runTest {
        val gate = CompletableDeferred<Bitmap?>()
        val app = RuntimeEnvironment.getApplication()
        val dir = File(app.cacheDir, "stale-loader-test").apply { mkdirs() }
        val file = File(dir, "final-preview.jpg").apply { writeText("stub") }
        val metrics = ExportV3Metrics()
        val loader = ExportListImageLoader(
            context = app,
            scope = this,
            directoryForJob = { dir },
            fileDecoder = { gate.await() },
            savedDecoder = { null },
            metrics = metrics,
        )
        try {
            val job = single(99, ExportJobState.COMPLETED)
            var current = true
            var delivered = 0
            val task = loader.loadStaticPreview(
                job = job,
                highResolution = false,
                isCurrent = { current },
            ) { _, _ -> delivered++ }

            // Simulate holder recycle / photo switch before decode completes
            current = false
            val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            gate.complete(bmp)
            task.join()

            assertEquals("Stale result must never overwrite rebound view", 0, delivered)
            assertTrue("Stale drop counter must increment", metrics.staleDrops.get() >= 1)
        } finally {
            file.delete()
            dir.deleteRecursively()
        }
    }
}
