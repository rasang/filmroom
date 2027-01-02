package dev.filmroom

import android.app.AlertDialog
import android.app.Application
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.RadioButton
import dev.filmroom.export.*
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import dev.filmroom.model.ExportHistoryAction.CLEAR
import dev.filmroom.model.ExportHistoryAction.SINGLE
import dev.filmroom.model.ExportHistoryMode
import dev.filmroom.model.ExportHistoryMode.*
import dev.filmroom.model.ExportHistoryPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowContentResolver
import java.time.Duration

/** Exercise the real batch card and confirmation sheet against a fake MediaStore. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class, qualifiers = "w390dp-h850dp-port-mdpi")
class BatchRemovalHostTest {
    private val batchId = ExportJobStore.newId()
    private val deleteTag = "history-delete:batch:$batchId"
    private val provider = ExportMediaDeletionCoordinatorHostTest.Provider()
    private lateinit var store: ExportJobStore
    private lateinit var prefs: ExportHistoryPreferences
    private lateinit var host: ExportQueueActivity
    private lateinit var root: View
    private lateinit var members: List<ExportJob>
    private lateinit var other: ExportJob

    private fun output(job: ExportJob): Uri = Uri.parse(requireNotNull(job.mediaUri))

    private fun seed(number: Int, state: ExportJobState, tag: BatchTag? = null): ExportJob {
        val stamp = 1730000000000L + number
        val job = ExportJob(
            ExportJobStore.newId(), stamp, EditorState(), 20, 20, ExportFormat.PNG, 95, state,
            mediaUri = "content://media/external_primary/images/media/$number",
            exportMillis = stamp, outputName = "export_${stamp}_abcdef.png", batch = tag,
            completionViewed = state == ExportJobState.COMPLETED,
            retainedBatchInput = state == ExportJobState.CANCELLED
        )
        store.update(job)
        provider.rows[output(job)] = ContentValues().apply {
            put("_id", number.toLong())
            put("owner_package_name", RuntimeEnvironment.getApplication().packageName)
            put("relative_path", "Pictures/暗房/")
            put("_display_name", job.outputName)
        }
        return job
    }

    private fun await(message: String, ready: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(1000) {
            main.idleFor(Duration.ofMillis(16))
            if (ready()) return
            Thread.sleep(5)
        }
        fail(message)
    }

    private fun withQueue(
        single: ExportHistoryMode, clear: ExportHistoryMode,
        states: List<ExportJobState> = List(2) { ExportJobState.COMPLETED },
        test: () -> Unit
    ) {
        resetAndroidViewModelFactoryForHostTest()
        val app = RuntimeEnvironment.getApplication()
        L10n.choose(app, "zh")
        provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        prefs = ExportHistoryPreferences(app)
        val oldSingle = prefs.get(SINGLE)
        val oldClear = prefs.get(CLEAR)
        val instance = ExportQueue::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val previous = instance.get(null)
        try {
            instance.set(null, null)
            prefs.set(SINGLE, single)
            prefs.set(CLEAR, clear)
            store = runBlocking(Dispatchers.IO) { ExportQueue.get(app).store }
            other = seed(41, ExportJobState.COMPLETED)
            members = states.mapIndexed { index, state -> seed(42 + index, state, BatchTag(batchId, index, states.size)) }
            Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
                host = controller.get()
                root = host.window.decorView
                await("No batch overflow button") {
                    layoutHost()
                    root.findViewWithTag<View>("card-more:batch:$batchId")?.isShown == true
                }
                test()
                assertNotNull(store.get(other.id))
                assertTrue(output(other) in provider.rows)
                assertEquals(clear, prefs.get(CLEAR))
                assertFalse(members.any { store.historyReserved(it.id) })
            }
        } finally {
            instance.set(null, previous)
            prefs.set(SINGLE, oldSingle)
            prefs.set(CLEAR, oldClear)
        }
    }

    private fun layoutHost() {
        val content = host.findViewById<ViewGroup>(android.R.id.content)
        content.measure(
            View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(850, View.MeasureSpec.EXACTLY),
        )
        content.layout(0, 0, 390, 850)
    }

    private fun openOverflowAndClickDelete(): AlertDialog? {
        layoutHost()
        assertTrue(requireNotNull(root.findViewWithTag<View>("card-more:batch:$batchId")).performClick())
        shadowOf(Looper.getMainLooper()).idle()
        val menu = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(menu.isShowing)
        val deleteBtn = requireNotNull(requireNotNull(menu.window).decorView.findViewWithTag<View>(deleteTag))
        assertTrue(deleteBtn.isEnabled)
        assertTrue(deleteBtn.performClick())
        shadowOf(Looper.getMainLooper()).idle()
        val latest = ShadowAlertDialog.getLatestAlertDialog()
        return if (latest !== menu && latest?.isShowing == true) latest else null
    }

    private fun open(): AlertDialog {
        val dialog = requireNotNull(openOverflowAndClickDelete())
        assertTrue(dialog.isShowing)
        assertTrue(provider.deleted.isEmpty())
        assertTrue(members.all { store.get(it.id) != null && !store.historyReserved(it.id) })
        return dialog
    }

    private fun confirm(dialog: AlertDialog) {
        assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
        // The unrelated single record keeps Clear available once the controller is idle.
        await("Removal did not settle") {
            !dialog.isShowing && root.findViewWithTag<View>("history-clear")?.isEnabled == true
        }
    }

    private fun assertRemoved(vararg photos: ExportJob) {
        members.forEach { assertNull(store.get(it.id)) }
        assertEquals(photos.size, provider.deleted.size)
        assertEquals(photos.map(::output).toSet(), provider.deleted.toSet())
        members.forEach { assertEquals(it !in photos, output(it) in provider.rows) }
    }

    @Test fun oneBatchUsesSingleScopeAndLeavesOtherExportsAlone() =
        withQueue(RECORDS_AND_PHOTOS, RECORDS_ONLY) {
            confirm(open())
            assertRemoved(*members.toTypedArray())
        }

    @Test fun clearingWithPhotosDoesNotOverrideRecordsOnlyOnTheCard() =
        withQueue(RECORDS_ONLY, RECORDS_AND_PHOTOS) {
            confirm(open())
            assertRemoved()
        }

    private fun views(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()

    private fun choosePhotosAndRemember(dialog: AlertDialog) {
        val body = requireNotNull(dialog.window).decorView
        val photos = views(body).filterIsInstance<RadioButton>().single { !it.isChecked }
        photos.performClick()
        assertTrue(photos.isChecked)
        val remember = requireNotNull(body.findViewWithTag<CheckBox>("history-remember"))
        remember.performClick()
        assertTrue(remember.isChecked)
    }

    @Test fun askOnlyRemembersTheConfirmedScopeAndOnlyUnderSingle() =
        withQueue(ASK, RECORDS_ONLY) {
            val cancelled = open()
            choosePhotosAndRemember(cancelled)
            cancelled.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            await("Cancel did not dismiss") { !cancelled.isShowing }
            assertEquals(ASK, prefs.get(SINGLE))
            val approved = open()
            choosePhotosAndRemember(approved)
            confirm(approved)
            assertRemoved(*members.toTypedArray())
            assertEquals(RECORDS_AND_PHOTOS, prefs.get(SINGLE))
        }

    @Test fun changingThePublishedPhotoBeforeTheCardRefreshesCannotDeleteIt() =
        withQueue(RECORDS_AND_PHOTOS, RECORDS_ONLY, listOf(ExportJobState.COMPLETED, ExportJobState.CANCELLED)) {
            // Model the last displayed frame while a newer store emission is outstanding.
            val displayed = store.jobs.value
            store.update(members.last().copy(state = ExportJobState.COMPLETED,
                retainedBatchInput = false, completionViewed = true))
            ExportQueueActivity::class.java.getDeclaredMethod("render",List::class.java)
                .apply { isAccessible = true }.invoke(host,displayed)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("Protected batch must not open confirmation dialog", openOverflowAndClickDelete())
            assertTrue(provider.deleted.isEmpty())
            assertTrue(members.all { store.get(it.id) != null && output(it) in provider.rows })
        }

    @Test fun incompleteBatchWithoutSavedPhotosOnlyConfirmsRecordRemoval() =
        withQueue(ASK, RECORDS_AND_PHOTOS, listOf(ExportJobState.FAILED,ExportJobState.CANCELLED)) {
            val dialog = open()
            assertTrue(views(requireNotNull(dialog.window).decorView).none { it is RadioButton })
            confirm(dialog)
            assertRemoved()
            assertEquals(ASK,prefs.get(SINGLE))
        }

    @Test fun changedMemberBeforeConfirmationProtectsTheEntireBatch() =
        withQueue(RECORDS_AND_PHOTOS, RECORDS_ONLY, listOf(ExportJobState.COMPLETED, ExportJobState.FAILED)) {
            val dialog = open()
            store.update(members.last().copy(state = ExportJobState.PAUSED))
            confirm(dialog)
            assertTrue(provider.deleted.isEmpty())
            assertTrue(members.all { store.get(it.id) != null && output(it) in provider.rows })
        }

    @Test fun failedMediaDeleteKeepsRecordsAndAllowsExplicitRetry() =
        withQueue(RECORDS_AND_PHOTOS, RECORDS_ONLY) {
            provider.deleteError = IllegalStateException("provider failure")
            confirm(open())
            assertTrue(members.all { store.get(it.id) != null && output(it) in provider.rows })
            provider.deleteError = null
            confirm(open())
            assertRemoved(*members.toTypedArray())
        }

    @Test fun failedAndCancelledPreparedUrisAreNeverDeletedAsSavedPhotos() =
        withQueue(RECORDS_AND_PHOTOS, RECORDS_ONLY,
            listOf(ExportJobState.COMPLETED, ExportJobState.FAILED, ExportJobState.CANCELLED)) {
            confirm(open())
            assertRemoved(members.first())
        }
}
