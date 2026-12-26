package dev.filmroom

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.HistoryText
import dev.filmroom.ui.ProcessingAnimationView
import dev.filmroom.engine.ExportDisplayProgress
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

/** Host dialog/state checks only; no device rendering or processing success claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class ExportProgressDialogHostTest {
    @org.junit.Before fun chosenLanguageForLegacyFixture(){resetAndroidViewModelFactoryForHostTest();dev.filmroom.i18n.L10n.choose(org.robolectric.RuntimeEnvironment.getApplication(),"zh")} 
    private fun descendants(v:View):List<View> = listOf(v)+(if(v is ViewGroup)
        (0 until v.childCount).flatMap{descendants(v.getChildAt(it))}else emptyList())
    private fun update(activity:MainActivity,state:EditorUiState){
        MainActivity::class.java.getDeclaredMethod("updateExportProgress",EditorUiState::class.java).apply{isAccessible=true}.invoke(activity,state)
    }
    @Test fun stageUpdatesReuseDialogAndCompletionDismissesIt(){
        Robolectric.buildActivity(MainActivity::class.java).setup().use{controller->
            val activity=controller.get()
            update(activity,EditorUiState(exporting=true,busy="读取照片数据 · 可取消"))
            val dialog=ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.isShowing)
            assertEquals(1,descendants(dialog.window!!.decorView).filterIsInstance<ProcessingAnimationView>().size)
            update(activity,EditorUiState(exporting=true,busy="正在编码并保存照片 · 可取消",exportProgress=ExportDisplayProgress(7)))
            assertSame(dialog,ShadowAlertDialog.getLatestAlertDialog())
            assertTrue(descendants(dialog.window!!.decorView).filterIsInstance<TextView>().any{it.text.toString()=="保存照片\n第 7/7 步"})
            update(activity,EditorUiState(exporting=false,busy=null,message="处理未完成"))
            assertFalse(dialog.isShowing)
        }
    }
    @Test fun cancellingKeepsVisibleStatusDisablesRepeatCancelAndRetainsLogs(){
        Robolectric.buildActivity(MainActivity::class.java).setup().use{controller->
            update(controller.get(),EditorUiState(exporting=true,cancelling=true,busy="正在取消并清理临时文件…"))
            val dialog=ShadowAlertDialog.getLatestAlertDialog()
            val buttons=descendants(dialog.window!!.decorView).filterIsInstance<Button>()
            assertFalse(buttons.first{it.text.toString()=="正在清理"}.isEnabled)
            assertTrue(buttons.first{it.text.toString()=="诊断日志"}.isEnabled)
            assertTrue(dialog.isShowing)
        }
    }
    @Test fun stoppingActivityDismissesProgressWindow(){
        Robolectric.buildActivity(MainActivity::class.java).setup().use{controller->
            update(controller.get(),EditorUiState(exporting=true,busy="读取照片数据 · 可取消"))
            val dialog=ShadowAlertDialog.getLatestAlertDialog()
            controller.pause().stop()
            assertFalse(dialog.isShowing)
        }
    }
    @Test fun technicalBudgetIsCollapsedUntilDetailsRequested(){
        Robolectric.buildActivity(MainActivity::class.java).setup().use{c->
            val note="本次预算：约 12.34 GiB 可用空间；算法暂存 10.00 GiB"
            update(c.get(),EditorUiState(exporting=true,busy="印相柔光",exportSpaceNote=note,exportProgress=ExportDisplayProgress(6,35,100)))
            val labels=descendants(ShadowAlertDialog.getLatestAlertDialog().window!!.decorView).filterIsInstance<TextView>()
            val details=labels.single{it.text.contains(note)}
            assertFalse(details.isShown)
            assertTrue(labels.any{it.text.toString()=="印相和扫描\n第 6/7 步 · 35%"})
            labels.filterIsInstance<Button>().single{it.text.toString()=="详情"}.performClick()
            assertTrue(details.isShown)
            assertTrue(details.text.contains("印相柔光"))
        }
    }

    @Test fun detailsUseOnlyThePreviewSlotAndKeepActionsInPlace(){
        val app=RuntimeEnvironment.getApplication()
        try {
            for(language in L10n.supported)for(scale in listOf(1f,2f)){
                RuntimeEnvironment.setQualifiers("w320dp-h640dp-port-mdpi")
                RuntimeEnvironment.setFontScale(scale)
                L10n.choose(app,language)
                Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
                    val activity=c.get()
                    val state=EditorUiState(exporting=true,busy="RAW",exportSpaceNote="12.34 GiB\n".repeat(24),
                        exportProgress=ExportDisplayProgress(5,45,100))
                    update(activity,state)
                    val root=ShadowAlertDialog.getLatestAlertDialog().window!!.decorView as ViewGroup
                    val views=descendants(root)
                    val preview=views.filterIsInstance<ProcessingAnimationView>().single()
                    val progress=views.filterIsInstance<TextView>().single{it.text==state.exportProgress!!.compactText}
                    fun action(id:Int)=views.filterIsInstance<Button>().single { it.text==activity.getString(id) }
                    val toggle=action(R.string.text_979a332955c8)
                    val cancel=action(R.string.text_7eefaaff791f)
                    val logs=action(R.string.text_bb1d19b85634)
                    val pane=logs.parent.parent as ScrollView
                    fun bounds(view:View)=Rect(0,0,view.width,view.height).apply {
                        root.offsetDescendantRectToMyCoords(view,this)
                    }
                    fun positions():List<Rect>{
                        root.measure(View.MeasureSpec.makeMeasureSpec(288,View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(600,View.MeasureSpec.AT_MOST))
                        root.layout(0,0,288,root.measuredHeight)
                        assertTrue(cancel.height>=48 && toggle.height>=48 && toggle.width>=48)
                        assertFalse(Rect.intersects(bounds(toggle),bounds(cancel)))
                        return listOf(root,progress,cancel,toggle).map(::bounds)
                    }
                    val before=positions()
                    val slot=bounds(preview)
                    assertEquals(148,slot.height())
                    assertTrue(preview.isShown && !logs.isShown)
                    toggle.performClick()
                    assertEquals("$language $scale",before,positions())
                    assertEquals(HistoryText.COLLAPSE.text(activity),toggle.text.toString())
                    assertEquals(slot,bounds(pane))
                    assertTrue(!preview.isShown && logs.isShown && logs.isEnabled)
                    pane.scrollTo(0,pane.getChildAt(0).height)
                    assertTrue(pane.scrollY>0 && !pane.canScrollVertically(1))
                    assertTrue(slot.contains(bounds(logs)))
                    toggle.performClick()
                    assertEquals(before,positions())
                    assertTrue(preview.isShown && !logs.isShown)
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(1f)
            L10n.choose(app,"zh")
        }
    }

    @Test @Config(qualifiers="w360dp-h780dp-port-mdpi")
    fun largeTextToolViewportKeepsItsHeightAcrossContentChanges(){
        RuntimeEnvironment.setFontScale(1.6f)
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
                val activity=c.get()
                fun field(name:String)=MainActivity::class.java.getDeclaredField(name).apply { isAccessible=true }
                field("selected").set(activity,"filmExposure")
                MainActivity::class.java.getDeclaredMethod("mountTools").apply { isAccessible=true }.invoke(activity)
                val host=field("toolHost").get(activity) as ViewGroup
                host.getChildAt(0).performClick()
                val tools=field("tools").get(activity) as ViewGroup
                val scroll=tools.parent as ScrollView
                val decor=ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
                fun height():Int{
                    decor.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(780,View.MeasureSpec.AT_MOST))
                    decor.layout(0,0,360,decor.measuredHeight)
                    assertTrue(scroll.height in 1..546)
                    return decor.height
                }
                val before=height()
                val extra=View(activity)
                tools.addView(extra,-1,1200)
                assertEquals(before,height())
                assertTrue(scroll.canScrollVertically(1))
                tools.removeView(extra)
                assertEquals(before,height())
            }
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun collapsedProgressStaysVisibleAcrossPassChangesAndDetailsToggle(){
        Robolectric.buildActivity(MainActivity::class.java).setup().use{c->
            update(c.get(),EditorUiState(exporting=true,busy="生成颗粒 · 本遍 100%",exportProgress=ExportDisplayProgress(5,45,100)))
            val dialog=ShadowAlertDialog.getLatestAlertDialog()
            val labels=descendants(dialog.window!!.decorView).filterIsInstance<TextView>()
            val main=labels.single{it.text.toString()=="生成颗粒\n第 5/7 步 · 45%"}
            assertTrue(main.isShown)
            val details=labels.filterIsInstance<Button>().single{it.text.toString()=="详情"}
            details.performClick()
            update(c.get(),EditorUiState(exporting=true,busy="形成颗粒云 · 本遍 2%",exportProgress=ExportDisplayProgress(5,46,100)))
            assertEquals("生成颗粒\n第 5/7 步 · 46%",main.text.toString())
            assertEquals(dev.filmroom.ui.ProcessingVisualStage.GRAIN,labels.let{descendants(dialog.window!!.decorView).filterIsInstance<ProcessingAnimationView>().single().stage})
            details.performClick()
            assertTrue(main.isShown)
            assertSame(dialog,ShadowAlertDialog.getLatestAlertDialog())
            val root=dialog.window!!.decorView
            fun height():Int {
                root.measure(View.MeasureSpec.makeMeasureSpec(328,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(700,View.MeasureSpec.AT_MOST))
                root.layout(0,0,328,root.measuredHeight)
                return root.height
            }
            val before=height()
            update(c.get(),EditorUiState(exporting=true,busy="生成颗粒",exportProgress=ExportDisplayProgress(5,100,100)))
            assertEquals(before,height())
        }
    }

    @Test fun renderCompactProgressAtNormalAndLargeText(){
        val target=java.io.File("build/ui-host-renders").apply{mkdirs()}
        for(scale in listOf(1f,2f)){
            org.robolectric.RuntimeEnvironment.setQualifiers("w360dp-h780dp-mdpi")
            org.robolectric.RuntimeEnvironment.setFontScale(scale)
            Robolectric.buildActivity(MainActivity::class.java).setup().use{c->
                val bitmap=android.graphics.Bitmap.createBitmap(384,512,android.graphics.Bitmap.Config.ARGB_8888)
                val canvas=android.graphics.Canvas(bitmap)
                val paint=android.graphics.Paint().apply{shader=android.graphics.LinearGradient(0f,0f,384f,512f,intArrayOf(0xff244658.toInt(),0xffc99a61.toInt(),0xff334536.toInt()),null,android.graphics.Shader.TileMode.CLAMP)}
                canvas.drawPaint(paint)
                val preview=System.getenv("FILMROOM_UI_PHOTO")?.let{android.graphics.BitmapFactory.decodeFile(it,android.graphics.BitmapFactory.Options().apply{inSampleSize=8})} ?: bitmap
                for(stage in listOf("读取照片数据","显影扩散 · 本遍74% · 可取消","正在编码并保存照片")){
                    update(c.get(),EditorUiState(exporting=true,busy=stage,exportProgress=ExportDisplayProgress(if(stage.contains("显影"))4 else if(stage.contains("保存"))7 else 1,74,100),rendered=preview,exportSpaceNote="算法暂存 1.56 GiB"))
                    val root=ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
                    root.measure(View.MeasureSpec.makeMeasureSpec(328,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(700,View.MeasureSpec.AT_MOST))
                    root.layout(0,0,328,root.measuredHeight)
                    assertTrue("Compact dialog became a wall of text",root.height<500)
                    val output=android.graphics.Bitmap.createBitmap(root.width,root.height,android.graphics.Bitmap.Config.ARGB_8888)
                    root.draw(android.graphics.Canvas(output))
                    java.io.File(target,"progress-font${scale.toInt()}-${dev.filmroom.ui.ProcessingVisualStage.fromMessage(stage)}.png").outputStream().use{output.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
                }
            }
        }
        org.robolectric.RuntimeEnvironment.setFontScale(1f)
    }

}
