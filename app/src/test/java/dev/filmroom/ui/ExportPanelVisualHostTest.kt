package dev.filmroom.ui

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.RadioButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import dev.filmroom.R
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.effects.EffectExportOption
import dev.filmroom.effects.EffectExportQuality
import dev.filmroom.effects.EffectExportSize
import dev.filmroom.effects.chooseEffectExportSize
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk=[35],application=Application::class,qualifiers="w360dp-h800dp-port-mdpi")
class ExportPanelVisualHostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun source(width:Int,height:Int) = PhotoSource(File(app.cacheDir,"size-test.jpg"),"size-test.jpg","image/jpeg",width,height,1L)
    private fun all(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))} else emptyList()

    private fun View.screenY() = IntArray(2).also { getLocationOnScreen(it) }[1]

    private fun withPhotoPanel(check: (AlertDialog) -> Unit) {
        L10n.choose(app,"zh")
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val activity = host.get()
            activity.setTheme(R.style.AppTheme)
            val dialog = activity.showPhotoExportPanel(source(3072,4096), EditorState(), null,
                ExportFormat.entries, null, {}) { _,_,_,_ -> fail("Unexpected export") }
            try {
                repeat(40) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
                check(dialog)
            } finally {
                dialog.dismiss()
            }
        }
    }

    @Test fun switchingPhotoOptionsMidAnimationKeepsBothActionsAnchored() {
        val scale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        setScale.invoke(null, 1f)
        try {
            withPhotoPanel { dialog ->
                val decor = dialog.window!!.decorView
                val sheet = decor.findViewWithTag<View>("film-sheet")
                val size = decor.findViewWithTag<View>("export-size-toggle")
                val space = decor.findViewWithTag<View>("export-space-toggle")
                val title = all(sheet).filterIsInstance<TextView>().single { it.text == L10n.text(R.string.flow_about) }
                val about = title.parent as ViewGroup
                assertEquals(2, about.childCount)
                assertSame(title, about.getChildAt(1))
                val arrow = about.getChildAt(0)
                assertTrue(arrow.isShown && arrow.width > 0 && arrow.right <= title.left)
                assertNull(title.compoundDrawables[0])
                val actions = listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE).map { dialog.getButton(it) }
                val actionYs = actions.map { it.screenY() }
                val top = sheet.screenY()
                val bottom = top + sheet.height
                assertTrue(sheet.height > 0 && top > decor.screenY())
                val clock = shadowOf(Looper.getMainLooper())
                var frames = 0
                fun checkFrame() {
                    assertTrue(dialog.isShowing)
                    assertEquals("Sheet bottom at frame $frames", bottom, sheet.screenY() + sheet.height)
                    assertTrue(actions.all { it.isShown && it.height >= 48 })
                    assertEquals("Action positions at frame $frames", actionYs, actions.map { it.screenY() })
                }
                val observer = ViewTreeObserver.OnPreDrawListener { frames++; checkFrame(); true }
                decor.viewTreeObserver.addOnPreDrawListener(observer)
                fun tap(row: View, ticks: Int = 18) {
                    assertTrue(row.performClick())
                    repeat(ticks) {
                        clock.idleFor(Duration.ofMillis(16))
                        checkFrame()
                    }
                }
                try {
                    tap(size, 4)
                    assertTrue("Size expansion must still be in progress", sheet.screenY() < top && sheet.height < sheet.measuredHeight)
                    tap(space)
                    assertTrue(sheet.screenY() < top)
                    assertTrue(all(sheet).filterIsInstance<RadioButton>().single { it.text == "Display P3" }.isShown)
                    tap(space, 4)
                    tap(about)
                    assertEquals(90f, arrow.rotation, 0f)
                    assertNull(title.compoundDrawables[0])
                    assertTrue(sheet.screenY() < top)
                    tap(size, 4)
                    tap(about, 4)
                    tap(size)
                    assertEquals(0f, arrow.rotation, 0f)
                    assertEquals(top, sheet.screenY())
                    assertTrue("No frames were observed", frames > 0)
                } finally {
                    decor.viewTreeObserver.removeOnPreDrawListener(observer)
                }
            }
        } finally {
            setScale.invoke(null, scale)
            ShadowChoreographer.setPaused(false)
        }
    }

    @Test fun tappingOutsidePhotoPanelHonorsCancelabilityAndNotifiesOnce() {
        withPhotoPanel { dialog ->
            val decor = dialog.window!!.decorView
            val sheet = decor.findViewWithTag<View>("film-sheet")
            val top = sheet.screenY() - decor.screenY()
            assertTrue(top > 0 && sheet.height > 0)
            var cancelled = 0
            dialog.setOnCancelListener { cancelled++ }
            dialog.setCanceledOnTouchOutside(true)
            fun tap(y: Float) {
                val start = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, decor.width / 2f, y, 0)
                    try { dialog.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            }
            dialog.setCancelable(false)
            tap(top / 2f)
            assertTrue(dialog.isShowing)
            assertEquals(0, cancelled)
            dialog.setCancelable(true)
            tap(top + 40f)
            assertTrue(dialog.isShowing)
            assertEquals(0, cancelled)
            tap(top / 2f)
            assertFalse(dialog.isShowing)
            assertEquals(1, cancelled)
        }
    }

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

    @Test fun videoAndLiveChooserShowActualPreviewAndKeepAllFourTiers() = runBlocking {
        L10n.choose(app,"zh")
        val preview=javaClass.getResourceAsStream("/queue/public-source.jpg").use { BitmapFactory.decodeStream(it) }
        val sizes=listOf(EffectExportSize(4800,6000),EffectExportSize(3072,3840),
            EffectExportSize(1536,1920),EffectExportSize(864,1080))
        try {
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
                val activity=host.get()
                activity.setTheme(R.style.AppTheme)
                for (live in listOf(false,true)) {
                    val result=async(start=CoroutineStart.UNDISPATCHED) {
                        activity.chooseEffectExportSize(live,preview=preview) {
                            EffectExportQuality.entries.mapIndexed { i,key -> EffectExportOption(key,sizes[i]) }
                        }
                    }
                    val dialog=ShadowAlertDialog.getLatestAlertDialog()
                    val looper=org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    withTimeout(8000) {
                        while(!dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled) {
                            looper.idle()
                            delay(5)
                        }
                    }
                    assertEquals(4,all(dialog.window!!.decorView).filterIsInstance<RadioButton>().size)
                    capture(dialog, if(live) "live-zh-360" else "video-zh-360",360,800)
                    dialog.cancel()
                    looper.idle()
                    assertNull(withTimeout(8000) { result.await() })
                    assertFalse(preview.isRecycled)
                }
            }
        } finally { preview.recycle() }
    }

    @Test fun nonEmptyDistinctFallbackArt() {
        val pixels=IntArray(196*94)
        val hashes=mutableSetOf<Int>()
        for (scene in StillLifeView.Scene.entries) {
            val artwork=StillLifeView(app,scene)
            artwork.layout(0,0,196,94)
            val bitmap=Bitmap.createBitmap(196,94,Bitmap.Config.ARGB_8888)
            val canvas=Canvas(bitmap)
            canvas.drawColor(FilmroomPalette.surface)
            artwork.draw(canvas)
            bitmap.getPixels(pixels,0,196,0,0,196,94)
            assertTrue("No visible artwork for $scene",pixels.count { it!=FilmroomPalette.surface }>500)
            assertTrue("Duplicate artwork for $scene",hashes.add(pixels.contentHashCode()))
            File("build/ui-host-renders/export").apply { mkdirs() }.resolve("fallback-$scene.png")
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
            bitmap.recycle()
        }
    }

    @Test fun captureActiveExportControlsAndDeletionScope() {
        val bitmap=javaClass.getResourceAsStream("/queue/public-source.jpg").use { BitmapFactory.decodeStream(it) }
        try {
            for ((language,width,font) in listOf(Triple("zh",360,1f),Triple("en",320,1.35f),Triple("en",320,2f),Triple("ja",320,1f),Triple("ko",320,1f))) {
                RuntimeEnvironment.setQualifiers("w${width}dp-h800dp-port-mdpi")
                RuntimeEnvironment.setFontScale(font)
                L10n.choose(app,language)
                val controller=Robolectric.buildActivity(ComponentActivity::class.java)
                val notifications=ExportNotificationPermission(controller.get())
                controller.setup().use { host ->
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
                    org.robolectric.Shadows.shadowOf(a.application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
                    guidance.optionalNotifications=notifications
                    guidance.offer()
                    val notice=ShadowAlertDialog.getLatestAlertDialog()
                    assertNotNull(notice.window!!.decorView.findViewWithTag<View>("export-notifications"))
                    capture(notice,"guidance-$name",width,800)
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
