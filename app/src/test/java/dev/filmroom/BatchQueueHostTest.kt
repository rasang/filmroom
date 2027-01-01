package dev.filmroom

import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.export.*
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
class BatchQueueHostTest {
    @Before fun prepare() {
        resetAndroidViewModelFactoryForHostTest()
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
    }

    private val batchId = ExportJobStore.newId()
    private fun job(index: Int, state: ExportJobState, total: Int = 3) = ExportJob(
        ExportJobStore.newId(),100L + index,EditorState(),2000,1500,ExportFormat.JPEG,95,state,
        ExportDisplayProgress(2,50,100),
        mediaUri=if (state == ExportJobState.COMPLETED) "content://media/external/images/media/${index + 1}" else null,
        batch=BatchTag(batchId,index,total)
    )

    @Test fun orderProgressAndPartialCaptureNeverImplyComplete() {
        val done = job(0,ExportJobState.COMPLETED)
        val running = job(1,ExportJobState.RUNNING)
        val pending = job(2,ExportJobState.PENDING)
        assertFalse(BatchQueueRow(listOf(done)).complete)
        val row = BatchQueueRow(listOf(pending,done,running))
        assertEquals(listOf(done,running,pending),row.jobs)
        assertEquals((1f + 1.5f / 7f) / 3f,row.fraction,.0001f)
        assertFalse(row.complete)
        assertTrue(BatchQueueRow(row.jobs.map { it.copy(state=ExportJobState.COMPLETED) }).complete)
        assertFalse(BatchQueueRow(listOf(done,done,done)).complete)
        assertTrue(runCatching { BatchTag(batchId,3,3) }.isFailure)
        assertTrue(runCatching { BatchTag(batchId,-1,3) }.isFailure)
    }

    @Test fun mixedSizeSummaryUsesRequestedCapEvenWithASmallFirstPhoto() {
        val small = job(0,ExportJobState.COMPLETED)
        val large = job(1,ExportJobState.COMPLETED).copy(maxEdge=2560)
        assertEquals(2560,BatchQueueRow(listOf(small,large)).edge)
    }

    @Test fun galleryUsesOnlyTheSelectedSavedContentUriWithTemporaryReadAccess() {
        val done = job(0,ExportJobState.COMPLETED)
        val intent = requireNotNull(done.batchPhotoIntent())
        assertEquals(Intent.ACTION_VIEW,intent.action)
        assertEquals(done.mediaUri,intent.dataString)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,intent.flags)
        assertNull(intent.component)
        assertNull(done.copy(state=ExportJobState.RUNNING).batchPhotoIntent())
        assertNull(done.copy(state=ExportJobState.CANCELLED).batchPhotoIntent())
        assertNull(done.copy(mediaUri=null).batchPhotoIntent())
        assertNull(done.copy(mediaUri="file:///private/path.jpg").batchPhotoIntent())
        assertNull(done.copy(batch=null).batchPhotoIntent())
    }

    @Test fun onlyRecoverableMembersCanResume() {
        val paused = job(0,ExportJobState.PAUSED)
        val failed = job(1,ExportJobState.FAILED)
        val cancelled = job(2,ExportJobState.CANCELLED)
        assertTrue(paused.batchRetryable)
        assertTrue(failed.batchRetryable)
        assertFalse(cancelled.batchRetryable)
        assertFalse(failed.copy(inputReady=false).batchRetryable)
        assertFalse(failed.copy(failure=ExportJobFailure.RECOVERY_INVALID).batchRetryable)
        assertFalse(failed.copy(archivedHistory=true).batchRetryable)
        assertFalse(failed.batchCancellable)
        assertFalse(cancelled.batchCancellable)
        assertTrue(paused.batchCancellable)
    }

    @Test fun restartPreservesPerPhotoJournalAndLegacyRecords() {
        val root = Files.createTempDirectory("batch-history").toFile()
        try {
            val store = ExportJobStore(root)
            val done = job(0,ExportJobState.COMPLETED)
            val busy = job(1,ExportJobState.RUNNING)
            val draft = job(2,ExportJobState.PAUSED).copy(inputReady=false)
            val old = done.copy(id=ExportJobStore.newId(),batch=null)
            listOf(done,busy,draft,old).forEach(store::update)
            store.markCompletionsViewed(listOf(done))
            val loaded = ExportJobStore(root)
            assertNull(loaded.get(old.id)?.batch)
            assertFalse(requireNotNull(loaded.get(old.id)).completionViewed)
            assertTrue(requireNotNull(loaded.get(done.id)).completionViewed)
            assertEquals(done.batch,loaded.get(done.id)?.batch)
            assertEquals(busy.batch,loaded.get(busy.id)?.batch)
            assertEquals(ExportJobState.PAUSED,loaded.get(busy.id)?.state)
            assertEquals(ExportJobState.FAILED,loaded.get(draft.id)?.state)
            assertFalse(requireNotNull(loaded.get(draft.id)).batchRetryable)
        } finally { root.deleteRecursively() }
    }

    private fun render(a: ExportQueueActivity, jobs: List<ExportJob>) {
        ExportQueueActivity::class.java.getDeclaredMethod("render", List::class.java)
            .apply { isAccessible = true }.invoke(a,jobs)
    }
    private fun views(v: View): List<View> = listOf(v) +
        if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    @Test fun globalClearCannotRemoveOnlyTheFinishedPartOfAnActiveBatch() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val clear = views(activity.window.decorView).single { it.tag == "history-clear" }
            val done = job(0,ExportJobState.COMPLETED,2)
            val paused = job(1,ExportJobState.PAUSED,2)
            render(activity,listOf(done,paused))
            assertFalse(clear.isEnabled)
            render(activity,listOf(done,paused.copy(state=ExportJobState.RUNNING)))
            assertFalse(clear.isEnabled)
            render(activity,listOf(done,paused.copy(state=ExportJobState.FAILED)))
            assertFalse(clear.isEnabled)
            render(activity,listOf(done,paused.copy(state=ExportJobState.FAILED,inputReady=false)))
            assertTrue(clear.isEnabled)
            render(activity,listOf(done,paused,done.copy(id=ExportJobStore.newId(),batch=null)))
            assertTrue(clear.isEnabled)
            render(activity,listOf(done,paused.copy(state=ExportJobState.CANCELLED)))
            assertTrue(clear.isEnabled)
        }
    }

    @Test fun notificationOpensBatchAndStableTilesFollowIndividualStates() {
        val done = job(0,ExportJobState.COMPLETED)
        val current = job(1,ExportJobState.RUNNING)
        val waiting = job(2,ExportJobState.PENDING)
        val old = done.copy(id=ExportJobStore.newId(),batch=null)
        val intent = Intent(RuntimeEnvironment.getApplication(),ExportQueueActivity::class.java)
            .putExtra(ExportQueueActivity.EXTRA_JOB_ID,current.id)
        Robolectric.buildActivity(ExportQueueActivity::class.java,intent).setup().use { controller ->
            val activity = controller.get()
            val root = activity.window.decorView
            render(activity,listOf(old,done,current,waiting))
            fun view(tag: String) = views(root).single { it.tag == tag }
            val card = view("export-batch:$batchId")
            assertNotNull(view("export-job:${old.id}"))
            val tile = view("batch-tile:${done.id}")
            assertTrue(tile.isEnabled)
            assertFalse(view("batch-tile:${waiting.id}").isEnabled)
            render(activity,listOf(old,done,current.copy(progress=ExportDisplayProgress(3,30,100)),waiting))
            assertSame(card,view("export-batch:$batchId"))
            assertSame(tile,view("batch-tile:${done.id}"))
            val stack = view("batch-cover-stack:batch:$batchId")
            val info = view("batch-info:batch:$batchId")
            val grid = tile.parent as View
            assertEquals("Cover stack must hide when expanded so first photos are not duplicated", View.GONE, stack.visibility)
            assertEquals(View.VISIBLE, grid.visibility)
            assertTrue("Grid must sit before info column when expanded",
                (grid.parent as ViewGroup).indexOfChild(grid) < (info.parent as ViewGroup).indexOfChild(info))
            assertEquals(android.widget.LinearLayout.VERTICAL, (grid.parent as android.widget.LinearLayout).orientation)
            val collapse = views(card).filterIsInstance<Button>().single {
                it.text.toString() == dev.filmroom.ui.HistoryText.COLLAPSE.text(activity)
            }
            collapse.performClick()
            assertFalse(views(card).any { it.tag == "batch-tile:${done.id}" })
            assertEquals(View.VISIBLE, stack.visibility)
            assertEquals(View.GONE, grid.visibility)
            collapse.performClick()
            assertTrue(view("batch-tile:${done.id}").isEnabled)
            assertEquals(View.GONE, stack.visibility)
            assertEquals(View.VISIBLE, grid.visibility)
        }
    }
}
