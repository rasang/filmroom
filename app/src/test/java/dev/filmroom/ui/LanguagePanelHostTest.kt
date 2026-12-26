package dev.filmroom.ui

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import dev.filmroom.R
import dev.filmroom.i18n.LanguagePicker
import dev.filmroom.i18n.L10n
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk=[35],qualifiers="zh-rCN-w360dp-h800dp-port-mdpi")
class LanguagePanelHostTest {
    private fun verify(width:Int,height:Int,showGlow:Boolean) {
        L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val a=host.get()
            a.setTheme(R.style.AppTheme)
            var confirmed=false
            val d=LanguagePicker.show(a,true){confirmed=true}
            shadowOf(Looper.getMainLooper()).idle()
            val panel=requireNotNull(d.window).decorView.findViewWithTag<View>("film-sheet")
            panel.animate().cancel()
            panel.translationY=0f
            panel.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.AT_MOST))
            panel.layout(0,0,width,panel.measuredHeight)
            assertTrue(panel.height in 1..(height*.7f+1).toInt())
            assertNull(panel.findViewWithTag<View>("language-print"))
            val glow = panel.findViewWithTag<View>("film-sheet-header")
            assertEquals(showGlow,glow != null)
            assertEquals(4,d.listView.count)
            assertEquals(0,d.listView.checkedItemPosition)
            assertTrue(d.listView.height>0)
            if(showGlow) {
                assertEquals(4,d.listView.childCount)
                assertTrue(d.listView.getChildAt(0).height>=48)
                assertEquals(width, glow.width)
                assertTrue(glow.height in 50..100)
                assertEquals(glow.height,d.listView.top)
                val header=panel.findViewWithTag<View>("film-sheet-title")
                assertTrue(header.height > 0 && header.height < glow.height)
            }
            val action=d.getButton(AlertDialog.BUTTON_POSITIVE)
            assertTrue(action.height>=48)
            assertFalse(confirmed)
            val file=File("build/ui-host-renders/language/$width-$height.png")
            file.parentFile?.mkdirs()
            val bitmap=Bitmap.createBitmap(width,panel.height,Bitmap.Config.ARGB_8888)
            panel.draw(Canvas(bitmap))
            file.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
            bitmap.recycle()
            d.listView.performItemClick(d.listView.getChildAt(1),1,1L)
            assertEquals("Continue",action.text.toString())
            assertEquals("Choose a language",panel.findViewWithTag<android.widget.TextView>("film-sheet-title").text)
            assertFalse(confirmed)
            action.performClick()
            assertTrue(confirmed)
            assertEquals("en",L10n.language(a))
            val settings=LanguagePicker.show(a,false){}
            assertNull(settings.window!!.decorView.findViewWithTag<View>("film-sheet-header"))
            settings.dismiss()
            L10n.choose(a,"zh")
        }
    }
    @Test fun tallPhoneKeepsFourChoicesAndGlowBehindTitle() = verify(360,800,true)
    @Test @Config(qualifiers="zh-rCN-w320dp-h568dp-port-mdpi")
    fun compactPhoneKeepsFourChoicesAndGlowBehindTitle() = verify(320,568,true)
    @Test @Config(qualifiers="zh-rCN-w600dp-h320dp-land-mdpi")
    fun shortPhonePrioritizesScrollableListAndConfirmation() = verify(560,320,false)
}
