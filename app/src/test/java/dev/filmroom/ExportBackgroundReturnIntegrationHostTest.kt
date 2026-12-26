package dev.filmroom

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.i18n.L10n
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import dev.filmroom.ui.ExportBackgroundGuidance
import dev.filmroom.ui.ExportBackgroundStatus
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast

/** MainActivity must open configuration exactly once and wait for an explicit export. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class,qualifiers="w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExportBackgroundReturnIntegrationHostTest {
    private fun all(view:View):List<View> = listOf(view)+if(view is ViewGroup)
        (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()
    private fun withReadyEditor(
        status: () -> ExportBackgroundStatus,
        check: (ActivityController<MainActivity>, EditorViewModel, ExportBackgroundGuidance) -> Unit
    ) {
        resetAndroidViewModelFactoryForHostTest()
        val app=RuntimeEnvironment.getApplication();L10n.choose(app,"zh")
        app.getSharedPreferences("export-notification-ui",0).edit().clear().commit()
        app.getSharedPreferences("export-background-guidance",0).edit().clear().commit()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity=controller.get();val model=ViewModelProvider(activity)[EditorViewModel::class.java]
            val operation=EditorViewModel::class.java.getDeclaredField("operationJob").apply{isAccessible=true}
            val deadline=System.nanoTime()+10_000_000_000L
            while((operation.get(model) as? Job)?.isCompleted==false && System.nanoTime()<deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10));Thread.sleep(5)
            }
            assertTrue((operation.get(model) as? Job)?.isCompleted!=false)
            model.localDetailEnabled=false
            val bitmap=checkNotNull(BitmapFactory.decodeResource(activity.resources,R.drawable.dusk_coast))
            val params=EditorState()
            val ready=EditorUiState(photo=PhotoSource(File(app.cacheDir,"return-test.png"),"fixture","image/png",bitmap.width,bitmap.height,1),
                original=bitmap,rendered=bitmap,parameters=params,renderedParameters=params)
            @Suppress("UNCHECKED_CAST")
            val flow=EditorViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}.get(model) as MutableStateFlow<EditorUiState>
            flow.value=ready;assertTrue(model.state.value.canExport)
            val guidance=MainActivity::class.java.getDeclaredField("exportBackgroundGuidance").apply{isAccessible=true}.get(activity) as ExportBackgroundGuidance
            ExportBackgroundGuidance::class.java.getDeclaredField("status").apply{isAccessible=true}.set(guidance,status)
            ExportBackgroundGuidance::class.java.getDeclaredField("openSettings").apply{isAccessible=true}.set(guidance,{true})
            check(controller,model,guidance)
        }
    }
    private fun capture(root: View, name: String, width: Int, height: Int) {
        root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.AT_MOST))
        root.layout(0,0,width,root.measuredHeight)
        val capture=Bitmap.createBitmap(width,root.height,Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(capture))
            val out=File("build/background-return-host-renders").apply{mkdirs()}
            File(out,name).outputStream().use{capture.compress(Bitmap.CompressFormat.PNG,100,it)}
        } finally { capture.recycle() }
    }
    @Test fun verifiedReturnDirectlyOpensConfigurationWithParametersIntact() {
        var status=ExportBackgroundStatus.UNKNOWN
        withReadyEditor({status}) { controller,model,guidance ->
            val app=controller.get().application
            val params=model.state.value.parameters
            guidance.offer()
            ShadowAlertDialog.getLatestAlertDialog().window!!.decorView.findViewWithTag<View>(R.string.export_background_open).performClick()
            shadowOf(Looper.getMainLooper()).idle();controller.pause()
            status=ExportBackgroundStatus.STANDARD_ALLOWED;ShadowToast.reset();controller.resume()
            val options=ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(options.isShowing)
            assertTrue(all(options.window!!.decorView).filterIsInstance<TextView>().any { it.text.toString()==L10n.text(R.string.text_cef4e28b1774) })
            assertFalse(app.getSharedPreferences("export-notification-ui",0).getBoolean("offered",false))
            assertEquals(1,ShadowToast.shownToastCount())
            assertEquals(params,model.state.value.parameters);assertFalse(model.state.value.exporting)
            guidance.onResume();assertSame(options,ShadowAlertDialog.getLatestAlertDialog());assertEquals(1,ShadowToast.shownToastCount())
            capture(options.window!!.decorView,"verified-return-export-options-zh.png",288,608)
            options.cancel();shadowOf(Looper.getMainLooper()).idle()
            guidance.onResume();assertFalse(model.state.value.exporting)
            assertEquals(params,model.state.value.parameters)
        }
    }

    @Test @Config(qualifiers="w393dp-h852dp-mdpi")
    fun ignoringBackgroundWarningKeepsNotificationsAvailableNowAndOnTheNextExport() {
        withReadyEditor({ExportBackgroundStatus.UNKNOWN}) { controller,model,guidance ->
            val activity=controller.get()
            shadowOf(activity.application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val params=model.state.value.parameters
            val main=shadowOf(Looper.getMainLooper())
            val export=MainActivity::class.java.getDeclaredField("exportButton").apply{isAccessible=true}.get(activity) as View
            main.idle()
            assertTrue(export.performClick())
            val warning=ShadowAlertDialog.getLatestAlertDialog()
            val source=warning.window!!.decorView
            val firstRow=checkNotNull(source.findViewWithTag<View>("export-notifications"))
            assertTrue(source.findViewWithTag<View>(R.string.export_background_always_ignore).performClick())
            main.idle()
            assertFalse(warning.isShowing)
            repeat(2) { attempt ->
                if(attempt==1) {
                    assertTrue(export.performClick())
                    main.idle()
                }
                val options=ShadowAlertDialog.getLatestAlertDialog()
                assertTrue(options.isShowing)
                val root=options.window!!.decorView
                assertNotNull(root.findViewWithTag<View>("export-summary"))
                assertNull(root.findViewWithTag<View>(R.string.export_background_always_ignore))
                val row=all(root).single { it.tag=="export-notifications" }
                assertNotSame(firstRow,row)
                assertTrue(row.isShown && row.isEnabled && row.isClickable)
                assertNull(shadowOf(activity).lastRequestedPermission)
                assertEquals(params,model.state.value.parameters)
                assertFalse(model.state.value.exporting)
                guidance.onResume()
                assertSame(options,ShadowAlertDialog.getLatestAlertDialog())
                if(attempt==0) capture(root,"ignore-direct-export-options-zh.png",393,852)
                options.cancel()
                main.idle()
                assertFalse(options.isShowing)
                assertFalse(model.state.value.exporting)
            }
        }
    }
}
