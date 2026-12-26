package dev.filmroom.ui

import android.app.AlertDialog
import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import dev.filmroom.R
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.export.ExportGeometry
import dev.filmroom.export.ExportHistorySnapshot
import dev.filmroom.export.ExportJobState
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.CropMode
import dev.filmroom.model.CropSettings
import dev.filmroom.model.EditorState
import dev.filmroom.model.ExportHistoryAction
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk=[35],application=Application::class,qualifiers="w360dp-h800dp-port-mdpi")
class ExportPanelVisualHostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun source(width:Int,height:Int) = PhotoSource(File(app.cacheDir,"size-test.jpg"),"size-test.jpg","image/jpeg",width,height,1L)
    private fun all(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))} else emptyList()

    @Test fun sizeTableMatchesActualSourceAndFinalGeometry() {
        L10n.choose(app,"zh")
        for((width,expected) in listOf(2000 to listOf(null),2560 to listOf(null),4096 to listOf(2560,null),4097 to listOf(2560,4096,null),6000 to listOf(2560,4096,null))) {
            val photo=source(width,1728)
            val params=EditorState(crop=CropSettings(CropMode.SQUARE))
            val options=exportSizeChoices(photo,params,ExportFormat.JPEG)
            assertEquals(expected,options.map{it.edge})
            options.forEach { row ->
                val size=row.edge?.let { photo.outputSize(it) }
                val actual=ExportGeometry.freeze(params,size?.width ?: width,size?.height ?: 1728,width,1728)
                assertEquals("${actual.outputWidth} × ${actual.outputHeight}",row.dimensions)
                assertTrue(row.available)
            }
        }
        val border=EditorState(independentBorder=IndependentBorderSelection.Template(IndependentBorderTemplate.SPLIT_MARKS_120,frame=9))
        val photo=source(3072,4096)
        val rows=exportSizeChoices(photo,border,ExportFormat.JPEG)
        assertEquals(listOf(2560,null),rows.map{it.edge})
        val canvas=ExportGeometry.freeze(border,3072,4096,3072,4096)
        assertEquals("${canvas.outputWidth} × ${canvas.outputHeight}",rows.last().dimensions)
    }

    @Test fun unavailableOriginalDisablesSavingUntilExplicitChoice() {
        L10n.choose(app,"zh")
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val a=host.get()
            a.setTheme(R.style.AppTheme)
            val params=EditorState(independentBorder=IndependentBorderSelection.Template(IndependentBorderTemplate.SPLIT_MARKS_120,frame=9))
            val photo=source(10000,8000)
            assertTrue(exportSizeChoices(photo,params,ExportFormat.PNG).last().available)
            assertFalse(exportSizeChoices(photo,params,ExportFormat.JPEG).last().available)
            var submitted=0
            val d=a.showPhotoExportPanel(photo,params,null,listOf(ExportFormat.PNG,ExportFormat.JPEG),null,{}){format,edge,_,_->
                submitted++
                assertEquals(ExportFormat.JPEG,format)
                assertEquals(2560,edge)
            }
            val save=d.getButton(AlertDialog.BUTTON_POSITIVE)
            assertTrue(save.isEnabled)
            val radios=all(d.window!!.decorView).filterIsInstance<RadioButton>()
            radios.single{it.text=="JPEG"}.performClick()
            assertFalse(save.isEnabled)
            save.performClick()
            assertTrue(d.isShowing)
            assertEquals(0,submitted)
            radios.single{it.text.toString().startsWith("标准")}.performClick()
            assertTrue(save.isEnabled)
            save.performClick()
            assertEquals(1,submitted)
            assertFalse(d.isShowing)
        }
    }

    private fun capture(dialog:AlertDialog,name:String,width:Int,height:Int) {
        val root=dialog.window!!.decorView as ViewGroup
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.AT_MOST))
            root.layout(0,0,width,root.measuredHeight)
        }
        val sheet=root.findViewWithTag<View>("film-sheet")
        assertNotNull(sheet)
        sheet.animate().cancel()
        sheet.translationY=0f
        val actions=listOf(AlertDialog.BUTTON_POSITIVE,AlertDialog.BUTTON_NEGATIVE)
            .mapNotNull{dialog.getButton(it)}.filter{it.visibility==View.VISIBLE}.map { button ->
                val r=Rect(0,0,button.width,button.height)
                root.offsetDescendantRectToMyCoords(button,r)
                assertTrue("$name ${button.text} $r within ${root.width} x ${root.height}",button.height>=48 && Rect(0,0,root.width,root.height).contains(r))
                assertEquals(button.text.length,button.layout.getLineEnd(button.lineCount-1))
                r
            }
        if(actions.size==2)assertFalse(Rect.intersects(actions[0],actions[1]))
        val image=Bitmap.createBitmap(root.width,root.height,Bitmap.Config.ARGB_8888)
        root.draw(Canvas(image))
        File("build/ui-host-renders/export").apply { mkdirs() }.resolve("$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
        // Match the visible button, not merely the theme's text color. Nested RippleDrawable
        // states can otherwise render an enabled primary action with the disabled dark fill.
        val primary=dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        if (primary.isEnabled && !name.startsWith("remove")) {
            val area=Rect(0,0,primary.width,primary.height)
            root.offsetDescendantRectToMyCoords(primary,area)
            val gold=(area.left until area.right).count { x -> image.getPixel(x,area.top+8)==FilmroomPalette.accent }
            assertTrue("$name enabled primary must have gold fill ($gold of ${area.width()} pixels)",gold>area.width()/2)
        }
        image.recycle()
    }

    @Test fun captureActiveExportControlsAndDeletionScope() {
        val bitmap=javaClass.getResourceAsStream("/queue/public-source.jpg").use { BitmapFactory.decodeStream(it) }
        try {
            for ((language,width,font) in listOf(Triple("zh",360,1f),Triple("en",320,1.35f),Triple("en",320,2f),Triple("ja",320,1f),Triple("ko",320,1f))) {
                RuntimeEnvironment.setQualifiers("w${width}dp-h800dp-port-mdpi")
                RuntimeEnvironment.setFontScale(font)
                L10n.choose(app,language)
                Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
                    val a=host.get()
                    a.setTheme(R.style.AppTheme)
                    val name="$language-$width-$font"
                    val photo=source(4800,6000)
                    val d=a.showPhotoExportPanel(photo,EditorState(),bitmap,ExportFormat.entries,null,{}){_,_,_,_->fail()}
                    val root=d.window!!.decorView
                    capture(d,"options-$name",width,800)
                    root.findViewWithTag<View>("export-size-toggle").performClick()
                    capture(d,"sizes-$name",width,800)
                    val radios=all(root).filterIsInstance<RadioButton>()
                    radios.single{it.text.toString().contains("4096")}.performClick()
                    assertTrue(root.findViewWithTag<TextView>("export-summary").text.contains("4096"))
                    d.cancel()
                    val record=ExportHistorySnapshot("review","fingerprint",ExportJobState.COMPLETED,null,1798185600000L,"IMG_2874.jpg")
                    val history=showHistoryChoice(a,ExportHistoryAction.SINGLE,false,record=record,preview=bitmap){_,_->fail()}
                    capture(history,"remove-$name",width,800)
                    all(history.window!!.decorView).filterIsInstance<RadioButton>().last().performClick()
                    capture(history,"remove-both-$name",width,800)
                    history.cancel()
                    a.getSharedPreferences("export-background-guidance",0).edit().clear().commit()
                    a.getSharedPreferences("export-notification-ui",0).edit().clear().commit()
                    val guidance=ExportBackgroundGuidance(a,{ExportBackgroundStatus.UNKNOWN},{false},{fail()})
                    // Permission registration happens in MainActivity before STARTED. A second host tests this row.
                    guidance.offer()
                    capture(ShadowAlertDialog.getLatestAlertDialog(),"guidance-$name",width,800)
                    guidance.close()
                }
            }
        } finally {
            bitmap.recycle()
            RuntimeEnvironment.setFontScale(1f)
            L10n.choose(app,"zh")
        }
    }
}
