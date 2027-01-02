package dev.filmroom

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.filmroom.effects.EffectKind
import dev.filmroom.effects.EffectPreviewEntry
import dev.filmroom.effects.EffectStageController
import dev.filmroom.effects.EffectStageMode
import dev.filmroom.effects.PhotoEffectActivity
import dev.filmroom.export.*
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

/**
 * Verifies V3 in-app Live entry binds the exact ID, original URI, exported URI, and effect mode
 * to the single shared EffectStageController (without legacy 2-item chooser popup), while keeping
 * legacy EffectPreviewEntry standalone Activity routing compatible.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class, qualifiers = "w412dp-h915dp-port-mdpi")
class EffectHistoryEntryHostTest {
    private fun all(v: View): List<View> =
        listOf(v) + (if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList())

    private fun layout(a: ExportQueueActivity, w: Int = 412, h: Int = 915) {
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

    @Test
    fun bothHistoryOptionsCarryOriginalAndExportedUris() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { host ->
            val activity = host.get()
            activity.previewSequenceEnabled = false
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
            val job = ExportJob(
                java.util.UUID.randomUUID().toString(),
                1,
                EditorState(),
                20,
                20,
                ExportFormat.JPEG,
                95,
                ExportJobState.COMPLETED,
            ).copy(
                mediaUri = "content://media/external/images/media/123",
                originalUri = "content://photos/original/456",
            )
            ExportQueueActivity::class.java.getDeclaredMethod("render", List::class.java)
                .apply { isAccessible = true }
                .invoke(activity, listOf(job))
            layout(activity)

            val action = all(activity.window.decorView).single { it.tag == "history-effects:${job.id}" } as Button
            assertEquals(View.VISIBLE, action.visibility)
            assertTrue(action.isEnabled)
            assertNotNull(action.compoundDrawablesRelative[0])
            assertFalse(action.contentDescription.toString().contains("Beta", ignoreCase = true))

            // V3 Live tap enters shared in-app preview directly (no 2-item AlertDialog, no external Activity launch)
            assertTrue(action.performClick())
            layout(activity)
            assertNull(ShadowAlertDialog.getLatestAlertDialog())
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(activity.uiState.fullscreen)

            val ctrl = activity.previewPane.stageController
            fun ctrlField(name: String): Any? =
                EffectStageController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(ctrl)

            // Verify both LIGHT_TABLE and OPTICAL_LEAK bind the exact same ID, originalUri, and resultUri
            for ((btnTag, expectedMode) in listOf(
                "preview-mode-table" to EffectStageMode.LIGHT_TABLE,
                "preview-mode-finder" to EffectStageMode.OPTICAL_LEAK,
            )) {
                val modeBtn = requireNotNull(activity.window.decorView.findViewWithTag<Button>(btnTag))
                modeBtn.performClick()
                layout(activity)
                assertEquals(expectedMode, activity.uiState.mode)
                assertEquals(expectedMode, ctrl.activeMode)
                assertEquals(job.id, ctrl.currentBoundJobId())
                assertEquals(job.mediaUri, ctrlField("resultUri"))
                assertEquals(job.originalUri, ctrlField("sourceUri"))
            }
        }
    }

    @Test
    fun legacyEffectPreviewEntryStillLaunchesStandaloneActivityWithSameUris() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { host ->
            val activity = host.get()
            val job = ExportJob(
                java.util.UUID.randomUUID().toString(),
                1,
                EditorState(),
                20,
                20,
                ExportFormat.JPEG,
                95,
                ExportJobState.COMPLETED,
            ).copy(
                mediaUri = "content://media/external/images/media/123",
                originalUri = "content://photos/original/456",
            )
            for (kind in listOf(EffectKind.LIGHT_TABLE, EffectKind.OPTICAL_LEAK)) {
                EffectPreviewEntry(activity, job).use { entry ->
                    entry.launch(kind)
                    var intent = shadowOf(activity).nextStartedActivity
                    val deadline = System.nanoTime() + 2_000_000_000L
                    while (intent == null && System.nanoTime() < deadline) {
                        shadowOf(Looper.getMainLooper()).idle()
                        Thread.sleep(5)
                        intent = shadowOf(activity).nextStartedActivity
                    }
                    assertNotNull(intent)
                    assertEquals(PhotoEffectActivity::class.java.name, intent!!.component!!.className)
                    assertEquals(kind.name, intent.getStringExtra(PhotoEffectActivity.KIND))
                    assertEquals(job.mediaUri, intent.getStringExtra(PhotoEffectActivity.RESULT_URI))
                    assertEquals(job.originalUri, intent.getStringExtra(PhotoEffectActivity.SOURCE_URI))
                    assertEquals(job.id, intent.getStringExtra(PhotoEffectActivity.JOB_ID))
                }
            }
        }
    }
}
