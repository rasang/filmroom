package dev.filmroom.imprint

import android.app.Activity
import android.app.AlertDialog
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.SeekBar
import dev.filmroom.i18n.L10n
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

internal fun SeekBar.dragImprintSlider(checkDuringDrag: () -> Unit) {
    val start = SystemClock.uptimeMillis()
    fun send(action: Int, x: Float) {
        val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, width * x, height / 2f, 0)
        try { assertTrue(dispatchTouchEvent(e)) } finally { e.recycle() }
    }
    send(MotionEvent.ACTION_DOWN, .2f)
    send(MotionEvent.ACTION_MOVE, .72f)
    try { checkDuringDrag() } finally { send(MotionEvent.ACTION_UP, .72f) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImprintAdjustmentHostTest {
    private val metadata = PhotoMetadata.fromAttributes(mapOf("DateTimeOriginal" to "2026:11:05 12:34:56"))
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))

    @Test @Config(qualifiers = "w320dp-h680dp-port-mdpi")
    fun dateLabelIsReadableAndTappingItTogglesWithoutOpeningThePicker() {
        val app = RuntimeEnvironment.getApplication()
        val originalLanguage = L10n.language(app)
        val originalScale = app.resources.configuration.fontScale
        try {
            for (language in L10n.supported) for (scale in listOf(1f, 2f)) {
                RuntimeEnvironment.setFontScale(scale)
                L10n.choose(app, language)
                Robolectric.buildActivity(Activity::class.java).setup().use { host ->
                    for (source in listOf(metadata, PhotoMetadata.fromAttributes(emptyMap()))) {
                        var preview: ImprintSettings? = null
                        val dialog = ImprintDialog.show(host.get(), EditorState(), source,
                            android.os.Bundle().apply { putBoolean("imprint-date-only", true) },
                            onPreview = { preview = it }, previewSource = View(host.get())) { fail("Unexpected apply") }
                        settle()
                        val root = dialog.window!!.decorView
                        val toggle = root.findViewWithTag<android.widget.Switch>("imprint-date-switch")
                        val date = root.findViewWithTag<TextView>("imprint-date-value")
                        val restore = root.findViewWithTag<View>("imprint-restore-capture")
                        val context = "$language $scale ${date.text}"
                        assertEquals(context, ImprintText.SHOW_DATE.text(host.get()), toggle.text.toString())
                        assertTrue(context, toggle.text.isNotBlank() && toggle.isShown)
                        assertEquals(context, toggle.text, toggle.contentDescription)
                        assertTrue(context, toggle.right < date.left && date.right <= restore.left)
                        for (view in listOf(toggle, date)) {
                            assertTrue(context, view.width > view.compoundPaddingLeft + view.compoundPaddingRight)
                            val layout = checkNotNull(view.layout)
                            assertEquals(context, view.text.length, layout.getLineEnd(layout.lineCount - 1))
                            for (line in 0 until layout.lineCount) assertEquals(context, 0, layout.getEllipsisCount(line))
                            if (scale == 1f) assertEquals(context, 1, layout.lineCount)
                        }
                        val before = toggle.isChecked
                        val down = SystemClock.uptimeMillis()
                        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 8f, toggle.height / 2f, 0)
                            try { assertTrue(context, toggle.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                        settle()
                        assertEquals(context, !before, toggle.isChecked)
                        assertEquals(context, !before, preview!!.dateEnabled)
                        assertFalse(context, ImprintDialog.capture(dialog).containsKey("imprint-picker"))
                        dialog.cancel()
                        settle()
                    }
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
            L10n.choose(app, originalLanguage)
        }
    }

    @Test @Config(qualifiers = "w360dp-h800dp-port-mdpi")
    fun bothSlidersKeepTheWholeSheetVisibleAndUpdateTheDraftWhileDragging() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val original = ImprintSettings(dateStyle = "contax_t2", dateEnabled = true)
            val source = View(host.get()).apply { layout(0, 0, 300, 400) }
            var draft: ImprintSettings? = null
            val dialog = ImprintDialog.show(host.get(), EditorState(imprint=original), metadata,
                android.os.Bundle().apply { putBoolean("imprint-date-only", true) },
                onPreview={ draft = it }, previewSource = source) { fail("Unexpected apply") }
            settle()
            val root = dialog.window!!.decorView
            val dim = dialog.window!!.attributes.dimAmount
            val panel = root.findViewWithTag<View>("film-sheet")
            val mirror = root.findViewWithTag<View>("imprint-live-sample")
            val controls = root.findViewWithTag<ScrollView>("imprint-scroll")
            val size = root.findViewWithTag<SeekBar>("imprint-size")
            val glow = root.findViewWithTag<SeekBar>("imprint-glow")
            val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            val apply = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val toggle = root.findViewWithTag<android.widget.Switch>("imprint-date-switch")
            val date = root.findViewWithTag<View>("imprint-date-value")
            val restore = root.findViewWithTag<View>("imprint-restore-capture")
            assertSame(toggle.parent, date.parent)
            assertSame(date.parent, restore.parent)
            assertTrue(toggle.right < date.left && date.right <= restore.left)
            assertTrue(toggle.width >= 48 && toggle.height >= 48)
            assertFalse(toggle.contentDescription.isNullOrEmpty())
            toggle.performClick()
            assertFalse(draft!!.dateEnabled)
            toggle.performClick()
            assertTrue(draft!!.dateEnabled)
            fun top(view: View) = IntArray(2).also { view.getLocationInWindow(it) }[1]
            assertEquals(cancel.parent, apply.parent)
            assertEquals(cancel.width, apply.width)
            assertTrue(cancel.left < apply.left)
            assertTrue(top(apply) >= top(controls) + controls.height)
            assertTrue(top(mirror) + mirror.height <= top(controls))
            assertTrue(mirror.height >= 96)
            assertFalse("Normal phone should show both sliders", controls.canScrollVertically(1))
            assertTrue(size.height >= 48 && glow.height >= 48)
            assertTrue(top(size) + size.height <= top(glow))
            val buttonTop = top(apply)
            for (bar in listOf(size, glow)) {
                val previous = bar.progress
                bar.dragImprintSlider {
                    settle()
                    assertNotEquals(previous, bar.progress)
                    if (bar === size) assertEquals(.60 + bar.progress / 100.0, draft!!.size, .0001)
                    else assertEquals(bar.progress / 100.0, draft!!.glow, .0001)
                    val value = root.findViewWithTag<TextView>("${bar.tag}-number")
                    assertEquals("${bar.progress + if (bar === size) 60 else 0}%", value.text.toString())
                    assertEquals(1, value.lineCount)
                    assertEquals(dim, dialog.window!!.attributes.dimAmount, 0f)
                    assertEquals(255, panel.background.alpha)
                    assertEquals(buttonTop, top(apply))
                    for (v in listOf(panel, mirror, size, glow, apply, cancel, value)) {
                        assertTrue(v.isEnabled && v.isShown)
                        assertEquals(1f, v.alpha, 0f)
                        assertNotEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, v.importantForAccessibility)
                    }
                }
            }
            cancel.performClick()
            settle()
            assertNull(draft)
        }
    }

    @Test @Config(qualifiers = "w360dp-h800dp-port-mdpi")
    fun mediumFormatKeepsTheDateAndSwitchTogetherAndTheFooterSteady() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val state = EditorState(filmBorder = true, mediumFormat = dev.filmroom.border.MediumFormat.MF66)
            var draft: ImprintSettings? = null
            val dialog = ImprintDialog.show(host.get(), state, metadata,
                android.os.Bundle().apply { putBoolean("imprint-date-only", true) },
                onPreview = { draft = it }, previewSource = View(host.get())) { fail("Unexpected apply") }
            settle()
            val root = dialog.window!!.decorView
            val toggle = root.findViewWithTag<android.widget.Switch>("imprint-date-switch")
            val date = root.findViewWithTag<TextView>("imprint-date-value")
            val row = root.findViewWithTag<View>("imprint-dialog-date-row")
            val placement = root.findViewWithTag<View>("imprint-placement")
            val controls = root.findViewWithTag<ScrollView>("imprint-scroll")
            val apply = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun top(v: View) = IntArray(2).also { v.getLocationInWindow(it) }[1]
            assertSame(row, toggle.parent)
            assertSame(row, date.parent)
            assertTrue(toggle.right < date.left && date.lineCount == 1)
            assertTrue(placement.isShown && top(placement) >= top(row) + row.height)
            assertFalse("overflow ${controls.getChildAt(0).height - controls.height}", controls.canScrollVertically(1))
            val buttonTop = top(apply)
            val size = root.findViewWithTag<SeekBar>("imprint-size")
            for (target in listOf("edge", "photo")) {
                root.findViewWithTag<View>("imprint-placement:$target").performClick()
                settle()
                assertEquals(target, draft!!.datePlacement)
                assertEquals(target == "photo", size.isShown)
                assertTrue(root.findViewWithTag<SeekBar>("imprint-glow").isEnabled)
                assertEquals(buttonTop, top(apply))
            }
            dialog.cancel()
        }
    }

    @Test @Config(qualifiers = "w740dp-h360dp-land-mdpi")
    fun shortLandscapeKeepsTheSampleAndActionsPinnedWhileScrolling() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val dialog = ImprintDialog.show(host.get(), EditorState(), metadata,
                android.os.Bundle().apply { putBoolean("imprint-date-only", true) },
                previewSource = View(host.get())) {}
            settle()
            val root = dialog.window!!.decorView
            val sample = root.findViewWithTag<View>("imprint-live-sample")
            val controls = root.findViewWithTag<ScrollView>("imprint-scroll")
            val toggle = root.findViewWithTag<android.widget.Switch>("imprint-date-switch")
            val date = root.findViewWithTag<TextView>("imprint-date-value")
            assertTrue(toggle.text.isNotBlank() && toggle.right < date.left)
            assertEquals(1, date.lineCount)
            val apply = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            assertTrue(sample.width > 0 && sample.height > 0 && sample.right <= controls.left)
            val styles = root.findViewWithTag<android.widget.RadioGroup>("imprint-style")
            for (i in 0 until styles.childCount) {
                val button = styles.getChildAt(i) as TextView
                val bounds = button.compoundDrawables[1]!!.bounds
                assertTrue(bounds.width() in 1..(button.width - button.paddingLeft - button.paddingRight))
            }
            assertTrue(controls.canScrollVertically(1))
            val before = IntArray(2).also { sample.getLocationInWindow(it) }
            controls.scrollTo(0, controls.getChildAt(0).height)
            settle()
            val glow = root.findViewWithTag<SeekBar>("imprint-glow")
            val visible = android.graphics.Rect()
            assertTrue(glow.getGlobalVisibleRect(visible) && visible.height() >= 48)
            assertArrayEquals(before, IntArray(2).also { sample.getLocationInWindow(it) })
            assertTrue(apply.getGlobalVisibleRect(visible) && visible.height() >= 48)
            dialog.cancel()
        }
    }

    @Test fun previewIsDraftOnlyAndCancelAndRecreationNeverApplyIt() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            var preview: ImprintSettings? = null
            var applyCount = 0
            val original = ImprintSettings(dateStyle="contax_t2", dateEnabled=false)
            val state = EditorState(imprint=original)
            val dialog = ImprintDialog.show(host.get(), state, metadata, onPreview={ preview=it }) { applyCount++ }
            settle()
            val root = dialog.window!!.decorView
            assertFalse("Opening a disabled date never paints it", preview!!.dateEnabled)
            root.findViewWithTag<android.widget.Switch>("imprint-date-switch").performClick()
            root.findViewWithTag<SeekBar>("imprint-size").progress = 83
            root.findViewWithTag<SeekBar>("imprint-glow").progress = 19
            assertEquals(1.43, preview!!.size, 0.0001)
            assertEquals(.19, preview!!.glow, 0.0001)
            assertTrue(preview!!.dateEnabled)
            assertEquals(original, state.imprint)
            // Keyboard/accessibility progress changes preserve all dialog content.
            assertEquals(1f, root.findViewWithTag<View>("imprint-dialog-date-row").alpha, 0f)
            root.findViewWithTag<android.widget.Switch>("imprint-date-switch").performClick()
            assertFalse("Turning the date off removes it from the draft preview", preview!!.dateEnabled)
            val saved = ImprintDialog.capture(dialog)
            dialog.cancel(); settle()
            assertNull(preview); assertEquals(0, applyCount)
            val restored = ImprintDialog.show(host.get(), state, metadata, saved, onPreview={ preview=it }) { applyCount++ }
            settle()
            assertEquals(83, restored.window!!.decorView.findViewWithTag<SeekBar>("imprint-size").progress)
            assertEquals(1f, restored.window!!.decorView.findViewWithTag<View>("imprint-dialog-date-row").alpha, 0f)
            restored.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
            assertNull(preview); assertEquals(0, applyCount)
        } finally { host.pause().stop().destroy() }
    }
    @Test fun photoPreviewReplacesOldDateAndRestoresSettledPixels() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        val width = 400; val height = 300
        val source = android.graphics.Bitmap.createBitmap(width,height,android.graphics.Bitmap.Config.ARGB_8888)
        source.eraseColor(android.graphics.Color.DKGRAY)
        val original = ImprintSettings(dateStyle="contax_t2", size=.6, glow=.1)
        val oldPlan = ImprintPlan.create(original,metadata,width,height)
        val crop = dev.filmroom.crop.CropSnapshot.create(width,height)
        val settled = dev.filmroom.crop.CropPreview.compose(source,crop,oldPlan) {}
        val photo = dev.filmroom.ui.PhotoView(host.get())
        fun pixels(): IntArray {
            val bitmap = android.graphics.Bitmap.createBitmap(width,height,android.graphics.Bitmap.Config.ARGB_8888)
            photo.draw(android.graphics.Canvas(bitmap))
            return IntArray(width*height).also { bitmap.getPixels(it,0,width,0,0,width,height); bitmap.recycle() }
        }
        try {
            photo.bitmap=settled
            photo.layout(0,0,width,height)
            photo.bindCrop(crop,source,dev.filmroom.model.CropSettings(),false) { _, _ -> }
            photo.bindImprint(oldPlan)
            val before=pixels()
            photo.bindImprint(ImprintPlan.create(original.copy(size=1.6,glow=1.0,corner="top_left"),metadata,width,height),true)
            val during=pixels()
            assertFalse(before.contentEquals(during))
            // The old bottom-right lettering must be erased, not doubled beneath the draft.
            for(stamp in oldPlan.stamps) for(y in stamp.top until stamp.bottom) for(x in stamp.left until stamp.right)
                assertEquals(android.graphics.Color.DKGRAY,during[y*width+x])
            photo.bindImprint(oldPlan)
            assertArrayEquals(before,pixels())
            // Switching dates off also removes the already-composited date from the photo,
            // while cancelling restores the exact committed pixels.
            photo.bindImprint(ImprintPlan.create(original.copy(dateEnabled=false),metadata,width,height),true)
            val disabled=pixels()
            for(stamp in oldPlan.stamps) for(y in stamp.top until stamp.bottom) for(x in stamp.left until stamp.right)
                assertEquals(android.graphics.Color.DKGRAY,disabled[y*width+x])
            photo.bindImprint(oldPlan)
            assertArrayEquals(before,pixels())
        } finally { photo.close(); settled.recycle(); source.recycle(); host.pause().stop().destroy() }
    }

    @Test fun delayedDismissalFromAnOlderEditorCannotClearNewPreview() {
        val session = ImprintPreviewSession()
        var shown: ImprintSettings? = null
        val oldEditor = session.begin { shown=it }
        oldEditor(ImprintSettings(size=.7))
        val newEditor = session.begin { shown=it }
        val latest = ImprintSettings(size=1.5)
        newEditor(latest)
        oldEditor(null)
        assertEquals(latest,shown)
        oldEditor(ImprintSettings(size=.6))
        assertEquals(latest,shown)
        newEditor(null)
        assertNull(shown)
    }

}
