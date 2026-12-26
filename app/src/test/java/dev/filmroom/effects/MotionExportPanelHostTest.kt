package dev.filmroom.effects

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class,qualifiers="w360dp-h760dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MotionExportPanelHostTest {
    private fun all(v: View):List<View> = listOf(v)+
        if(v is ViewGroup)(0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()

    private fun render(view:View,name:String,w:Int=360,h:Int=760):Bitmap {
        view.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY))
        view.layout(0,0,w,h)
        val output=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        view.draw(Canvas(output))
        val dir=File("build/ui-host-renders/motion").apply{mkdirs()}
        File(dir,"$name.png").outputStream().use{output.compress(Bitmap.CompressFormat.PNG,100,it)}
        return output
    }
    private fun checkLayout(panel: MotionExportPanel, expected: String): Button {
        val views = all(panel)
        val cancel = views.filterIsInstance<Button>().single()
        val percent = views.filterIsInstance<TextView>().single { it !== cancel }
        assertEquals(expected, percent.text.toString())
        assertEquals(1, percent.lineCount)
        assertTrue(cancel.height >= 48 && cancel.width >= 48)
        assertEquals(0, cancel.layout.getEllipsisCount(0))
        assertTrue(cancel.height >= cancel.compoundPaddingTop + cancel.layout.height + cancel.compoundPaddingBottom)
        val group = cancel.parent as ViewGroup
        assertSame(group, percent.parent)
        assertTrue(percent.bottom <= cancel.top)
        assertTrue(group.top + percent.top >= 0)
        assertTrue(group.top + cancel.bottom <= panel.height)
        assertEquals(panel.width / 2f, group.left + (cancel.left + cancel.right) / 2f, 1f)
        assertEquals(panel.height / 2f, group.top + (percent.top + cancel.bottom) / 2f, 1f)
        return cancel
    }

    @Test fun videoFollowsRealProgressAndOnlyFinishesOnce() {
        L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val a=host.get();a.setTheme(R.style.AppTheme)
            val source=Bitmap.createBitmap(400,320,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.rgb(201,152,98))}
            val v=MotionExportPanel(a,source,false){fail("Late cancellation")}
            v.update(.48f)
            v.update(.30f)
            v.update(Float.NaN)
            val progress=render(v,"working",328,460)
            val cancel=checkLayout(v,"48%")
            assertEquals(L10n.text(R.string.review_cancel_video),cancel.text.toString())
            assertTrue(all(v).any{it.contentDescription=="48%"})
            // Sample the photo away from the text and button, on opposite sides of the scan line.
            assertTrue(Color.red(progress.getPixel(65,130)) > Color.red(progress.getPixel(260,130)))
            v.update(1f)
            assertTrue(all(v).any{it.contentDescription=="99%"})
            assertFalse(v.completed)
            v.finish(success=true)
            v.finish(success=false)
            v.update(0f)
            cancel.performClick()
            assertTrue(v.completed)
            assertTrue(all(v).any{it.contentDescription=="100%"})
            val saved=render(v,"saved",328,460)
            assertTrue(all(v).none{it is Button})
            assertEquals(Color.red(saved.getPixel(65,130)),Color.red(saved.getPixel(260,130)))
            assertFalse(source.isRecycled)
        }
    }

    @Test fun liveCancelFiresOnceAndLeavesNoResultControls() {
        L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val a=host.get();a.setTheme(R.style.AppTheme)
            var cancel=0
            val v=MotionExportPanel(a,null,true){cancel++}
            render(v,"live",640,132)
            val button=checkLayout(v,"0%")
            button.performClick()
            button.performClick()
            assertFalse(button.isEnabled)
            assertEquals(L10n.text(R.string.review_cancel_wait),button.text.toString())
            assertEquals(1,cancel)
            v.finish(success=false)
            v.finish(success=true)
            v.update(1f)
            button.performClick()
            assertTrue(v.completed)
            assertEquals(1,cancel)
            assertTrue(all(v).none{it is Button || it.contentDescription=="100%"})
            render(v,"cancelled",640,132)
        }
    }

    @Test fun largeTextAndShallowPreviewsKeepCancelBelowProgressInEachLanguage() {
        try {
            RuntimeEnvironment.setFontScale(2f)
            for(language in L10n.supported) {
                L10n.choose(RuntimeEnvironment.getApplication(),language)
                Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
                    val a=host.get();a.setTheme(R.style.AppTheme)
                    val panel=MotionExportPanel(a,null,true){}
                    panel.update(.67f)
                    render(panel,"short-$language",608,88)
                    val cancel=checkLayout(panel,"67%")
                    assertEquals(L10n.text(R.string.review_cancel_video),cancel.text.toString())
                    cancel.performClick()
                    render(panel,"narrow-$language",280,150)
                    checkLayout(panel,"67%")
                    assertEquals(L10n.text(R.string.review_cancel_wait),cancel.text.toString())
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(1f)
            L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        }
    }
}
