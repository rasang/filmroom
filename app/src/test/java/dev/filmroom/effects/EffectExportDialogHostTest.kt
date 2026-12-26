package dev.filmroom.effects

import android.app.AlertDialog
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import androidx.activity.ComponentActivity
import dev.filmroom.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class EffectExportDialogHostTest {
    @Test fun bothMotionFormatsRequireConfirmationAndReturnTheSelectedTier() = runBlocking {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val activity = host.get()
            activity.setTheme(R.style.AppTheme)
            val preview = Bitmap.createBitmap(96,144,Bitmap.Config.ARGB_8888)
            for (live in listOf(false, true)) {
                val estimate = CompletableDeferred<List<EffectExportOption>>()
                val notification = View(activity)
                val confirmed = async(start = CoroutineStart.UNDISPATCHED) {
                    if (live) activity.chooseEffectExportSize(live, notification, preview) { estimate.await() }
                    else activity.chooseEffectExportSize(live) { estimate.await() }
                }
                val dialog = ShadowAlertDialog.getLatestAlertDialog()
                assertEquals(live, views(dialog.window!!.decorView).any { it === notification })
                assertTrue(views(dialog.window!!.decorView).any { it.tag=="film-sheet" })
                assertEquals(live, views(dialog.window!!.decorView).any { it.tag=="motion-size-preview" })
                val export = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                assertFalse(export.isEnabled)
                estimate.complete(listOf(
                    EffectExportOption(EffectExportQuality.ORIGINAL, EffectExportSize(2580, 1600)),
                    EffectExportOption(EffectExportQuality.P1080, EffectExportSize(1080, 668)),
                ))
                await { export.isEnabled }
                val rows = views(dialog.window!!.decorView).filterIsInstance<RadioButton>().toList()
                assertEquals(2, rows.size)
                assertTrue(rows.first().isChecked)
                assertTrue(rows.first().buttonDrawable==null)
                assertTrue(rows.first().compoundDrawablesRelative[2]!=null)
                assertTrue(rows.last().text.contains("1080 × 668"))
                rows.last().performClick()
                assertFalse(confirmed.isCompleted)
                export.performClick()
                await { confirmed.isCompleted }
                assertEquals(EffectExportQuality.P1080, confirmed.await())
                assertFalse(preview.isRecycled)
            }
            preview.recycle()
        }
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }

    private suspend fun await(condition: () -> Boolean) = withTimeout(5000) {
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(5)
        }
    }
}
