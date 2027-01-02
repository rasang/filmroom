package dev.filmroom

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportJobStore
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class, qualifiers = "w360dp-h780dp-port-mdpi")
class ExportQueueDiagnosticLocalizationHostTest {
    private fun views(v: View): List<View> =
        listOf(v) + (if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList())

    @After
    fun resetLanguage() {
        L10n.choose(RuntimeEnvironment.getApplication(), "zh")
    }

    @Test
    fun legacyFailureHasLocalizedSummaryAndAccessibleUnchangedDiagnosticInEveryLanguage() {
        val raw = "codec-original: failure 913"
        val job = ExportJob(
            ExportJobStore.newId(),
            1,
            EditorState(),
            2,
            2,
            ExportFormat.PNG,
            95,
            state = ExportJobState.FAILED,
            message = raw,
        )
        L10n.supported.forEach { tag ->
            L10n.choose(RuntimeEnvironment.getApplication(), tag)
            Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                ExportQueueActivity::class.java.getDeclaredMethod("render", List::class.java)
                    .apply { isAccessible = true }
                    .invoke(activity, listOf(job))
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                repeat(2) {
                    root.measure(
                        View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY),
                    )
                    root.layout(0, 0, 360, 780)
                    shadowOf(Looper.getMainLooper()).idle()
                }
                val card = views(root).single { it.tag == "export-job:${job.id}" }
                val status = views(card).filterIsInstance<TextView>().single { it.tag == "card-status:${job.id}" }
                assertTrue(status.text.toString().contains(L10n.text(R.string.text_6e4445df6957)))
                assertEquals(View.VISIBLE, status.visibility)

                // Tap V3 detail button -> opens V3 Export Detail Sheet with originalDiagnostics folded by default
                views(card).filterIsInstance<Button>().single { it.tag == "card-detail:${job.id}" }.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
                assertTrue(dialog.isShowing)
                val sheetViews = views(requireNotNull(dialog.window).decorView)
                val toggle = sheetViews.filterIsInstance<TextView>().single { it.tag == "history-diagnostics:${job.id}" }
                val diagnostic = sheetViews.filterIsInstance<TextView>().single { it.tag == "history-raw:${job.id}" }
                assertEquals(L10n.text(R.string.queue_original_details), toggle.text.toString())
                assertEquals(View.VISIBLE, toggle.visibility)
                assertEquals(View.GONE, diagnostic.visibility)

                toggle.performClick()
                assertEquals(View.VISIBLE, diagnostic.visibility)
                assertTrue(diagnostic.text.toString().endsWith(raw))
                dialog.dismiss()
            }
        }
    }
}
