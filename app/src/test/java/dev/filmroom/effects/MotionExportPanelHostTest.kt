package dev.filmroom.effects

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.Button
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
    @Test fun videoFollowsRealProgressAndOnlyFinishesOnce() {
        L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val a=host.get();a.setTheme(R.style.AppTheme)
            val source=Bitmap.createBitmap(400,320,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.rgb(201,152,98))}
            var viewed=0;var closed=0
            val v=MotionExportPanel(a,source,false){fail()}
            v.update(.48f)
            v.update(.30f)
            val progress=render(v,"working")
            assertTrue(all(v).any{it.contentDescription=="48%"})
            assertTrue(Color.red(progress.getPixel(85,368)) > Color.red(progress.getPixel(269,368)))
            v.update(1f)
            assertTrue(all(v).any{it.contentDescription=="99%"})
            assertFalse(v.completed)
            v.finish("视频已保存",true,false,{closed++},{viewed++})
            v.update(0f)
            assertTrue(v.completed)
            assertTrue(all(v).any{it.contentDescription=="100%"})
            render(v,"saved")
            val buttons=all(v).filterIsInstance<Button>()
            assertEquals(2,buttons.size)
            assertTrue(buttons.all{it.height>=48 && it.width>=48})
            buttons.last().performClick();buttons.first().performClick()
            assertEquals(1,viewed);assertEquals(1,closed)
            assertFalse(source.isRecycled)
        }
    }
    @Test fun liveCancellationAndRetryAreSeparateAndKeepOriginalBitmap() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val a=host.get()
            var cancel=0;var retry=0
            val v=MotionExportPanel(a,null,true){cancel++}
            render(v,"live",640,320)
            val button=all(v).filterIsInstance<Button>().single()
            button.performClick()
            assertFalse(button.isEnabled)
            assertEquals(1,cancel)
            var restarted=0
            v.finish("已取消导出",false,false,{},{restarted++})
            val actions=all(v).filterIsInstance<Button>()
            assertEquals(2,actions.size)
            assertNotEquals(actions.first().text, actions.last().text)
            actions.last().performClick()
            assertEquals(1,restarted)
            val failed=MotionExportPanel(a,null,true){}
            failed.finish("导出失败",false,true,{},{retry++})
            render(failed,"failed",320,600)
            all(failed).filterIsInstance<Button>().last().performClick()
            assertEquals(1,retry)
        }
    }
}
