package dev.filmroom

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.RadioButton
import android.widget.SeekBar
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import dev.filmroom.ui.BatchExportPicker
import dev.filmroom.ui.ExportPanelViews
import dev.filmroom.ui.runBatchPhotoPanel
import dev.filmroom.ui.showPhotoExportPanel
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

/** Exercise the actual sheet, RadioGroups and buttons. No exporter or gallery is launched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29], application=Application::class)
class BatchExportPanelHostTest {
    @Before fun prepare() {
        L10n.choose(RuntimeEnvironment.getApplication(),"zh")
    }

    private data class Request(
        val ids: Set<String>,
        val format: ExportFormat,
        val edge: Int?,
        val quality: Int,
        val space: String
    )

    private fun photo(host: Activity, id: String, width: Int, height: Int): BatchPhoto {
        val file = File(host.cacheDir,"source-$id.image")
        return BatchPhoto(id,PhotoSource(file,"$id.jpg","image/jpeg",width,height,128L),
            EditorState(),null,false)
    }

    private fun controls(root: View): List<View> = listOf(root) +
        if (root is ViewGroup) (0 until root.childCount).flatMap { controls(root.getChildAt(it)) }
        else emptyList()

    private inner class Panel(host: Activity) {
        val big = photo(host,"big",6000,4000)
        val small = photo(host,"small",1200,1800)
        val photos = listOf(big,small)
        val picker = BatchExportPicker(host,photos,ExportPanelViews(host))
        val requests = mutableListOf<Request>()
        var dismissed = 0
        val dialog = runBatchPhotoPanel(host,big.source,big.parameters,
            listOf(ExportFormat.JPEG,ExportFormat.PNG), null, picker, { dismissed++ }
        ) { format,edge,quality,space ->
            requests.add(Request(picker.snapshot(),format,edge,quality,space))
        }
        val root: View get() = requireNotNull(dialog.window).decorView
        val submit: Button get() = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun tagged(tag: String) = controls(root).single { it.tag == tag }
        fun pick(item: BatchPhoto) = tagged("batch-pick-" + item.id).performClick()
        fun action(label: Int) = controls(root).filterIsInstance<Button>()
            .single { it.text.toString() == L10n.text(label) }.performClick()
        fun choose(label: String) = controls(root).filterIsInstance<RadioButton>()
            .single { it.text.toString().substringBefore(" · ") == label }.performClick()
        fun idle() { shadowOf(Looper.getMainLooper()).idle() }
    }

    private fun panel(block: Panel.() -> Unit) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val p = Panel(controller.get())
            try { p.block() }
            finally { p.dialog.dismiss(); p.idle() }
        }
    }

    @Test fun defaultSelectionClearAllAndCancellationNeverSubmit() = panel {
        assertEquals(setOf("big","small"),picker.snapshot())
        assertTrue(submit.isEnabled)
        assertEquals(L10n.text(R.string.batch_save_go,2),submit.text.toString())
        assertTrue(tagged("batch-pick-big").isSelected)
        action(R.string.batch_save_clear)
        assertEquals(0,picker.size)
        assertFalse(submit.isEnabled)
        submit.performClick()
        assertTrue(dialog.isShowing)
        assertTrue(requests.isEmpty())
        action(R.string.batch_save_select)
        assertTrue(submit.isEnabled)
        assertEquals(2,picker.size)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(1,dismissed)
        assertTrue(requests.isEmpty())
    }

    @Test fun oneNonCurrentPhotoUsesItsOwnOriginalSizeAndOneConfirmation() = panel {
        pick(big)
        assertEquals(setOf("small"),picker.snapshot())
        assertFalse(tagged("batch-pick-big").isSelected)
        assertTrue(tagged("batch-pick-small").isSelected)
        val choices = picker.choices(ExportFormat.JPEG)
        assertEquals(1,choices.size)
        assertNull(choices.single().edge)
        assertTrue(choices.single().available)
        assertEquals("1200 × 1800",choices.single().dimensions)
        assertEquals(L10n.text(R.string.batch_save_go,1),submit.text.toString())
        val save = submit
        save.performClick()
        save.performClick()
        idle()
        assertEquals(listOf(Request(setOf("small"),ExportFormat.JPEG,null,95,"sRGB")),requests)
        assertEquals(1,dismissed)
    }

    @Test fun sharedLimitDoesNotUpscaleSmallSourceAndSettingsSurviveSelectionChanges() = panel {
        val choices = picker.choices(ExportFormat.JPEG)
        assertEquals(listOf(2560,4096,null),choices.map { it.edge })
        assertTrue(choices.all { it.available })
        assertEquals(2560,big.edgeFor(2560))
        assertNull(small.edgeFor(2560))
        controls(root).filterIsInstance<SeekBar>().single().progress = 81
        tagged("export-space-toggle").performClick()
        choose("Display P3")
        tagged("export-size-toggle").performClick()
        choose(L10n.text(R.string.text_6bea77acefb3))
        val originalTile = tagged("batch-pick-small")
        pick(small)
        pick(small)
        assertSame(originalTile,tagged("batch-pick-small"))
        submit.performClick()
        idle()
        assertEquals(listOf(Request(setOf("big","small"),ExportFormat.JPEG,2560,82,"Display P3")),requests)
        assertEquals(1,dismissed)
    }

    @Test fun restoringLargePhotoRestoresTheRequestedLimitAfterSmallOnlySelection() = panel {
        tagged("export-size-toggle").performClick()
        choose(L10n.text(R.string.text_6bea77acefb3))
        pick(big)
        assertEquals(setOf(small.id),picker.snapshot())
        assertNull(picker.choices(ExportFormat.JPEG).single().edge)
        assertTrue(submit.isEnabled)
        pick(big)
        assertEquals(2,picker.size)
        submit.performClick()
        idle()
        assertEquals(listOf(Request(setOf("big","small"),ExportFormat.JPEG,2560,95,"sRGB")),requests)
        assertEquals(1,dismissed)
    }

    @Test @Config(qualifiers="w840dp-h420dp-land")
    fun compactLandscapeUsesHorizontalSelectionAndSubmitsNewFormat() = panel {
        assertTrue(controls(root).any { it is HorizontalScrollView })
        choose("PNG")
        pick(small)
        submit.performClick()
        idle()
        assertEquals(listOf(Request(setOf("big"),ExportFormat.PNG,null,95,"sRGB")),requests)
        assertEquals(1,dismissed)
    }

    @Test fun legacySinglePanelKeepsSummaryAndNoPicker() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val host = controller.get()
            val one = photo(host,"one",1280,960)
            val requests = mutableListOf<Request>()
            var dismissed = 0
            val dialog = host.showPhotoExportPanel(one.source,one.parameters,null,
                listOf(ExportFormat.JPEG),null,{ dismissed++ }
            ) { format,edge,quality,space -> requests.add(Request(setOf(one.id),format,edge,quality,space)) }
            try {
                val views = controls(requireNotNull(dialog.window).decorView)
                assertTrue(views.any { it.tag == "export-summary" })
                assertFalse(views.any { it.tag?.toString()?.startsWith("batch-pick-") == true })
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(listOf(Request(setOf("one"),ExportFormat.JPEG,null,95,"sRGB")),requests)
                assertEquals(1,dismissed)
            } finally { dialog.dismiss() }
        }
    }
}
