package dev.filmroom

import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.export.*
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class ExportQueueActivityHostTest {
    @org.junit.Before fun chosenLanguageForLegacyFixture(){resetAndroidViewModelFactoryForHostTest();dev.filmroom.i18n.L10n.choose(org.robolectric.RuntimeEnvironment.getApplication(),"zh")} 
    private fun views(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{views(v.getChildAt(it))}else emptyList())
    private fun render(a:ExportQueueActivity,jobs:List<ExportJob>){
        ExportQueueActivity::class.java.getDeclaredMethod("render",List::class.java).apply{isAccessible=true}.invoke(a,jobs)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }
    private fun layout(a:ExportQueueActivity,w:Int=360,h:Int=780):ViewGroup {
        val root=a.findViewById<ViewGroup>(android.R.id.content)
        root.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY))
        root.layout(0,0,w,h)
        return root
    }
    private fun recycler(root:View):androidx.recyclerview.widget.RecyclerView = root.findViewById(R.id.export_queue_scroll)
    private fun job(state:ExportJobState)=ExportJob(UUID.randomUUID().toString(),0,EditorState(),4000,3000,ExportFormat.JPEG,95,state,ExportDisplayProgress(5,65,100))
    private fun cards(a:ExportQueueActivity)=views(a.window.decorView).filter{it.tag?.toString()?.startsWith("export-job:")==true}
    @Test fun emptyIllustrationSurvivesRebindingButLeavesWhenAJobArrives() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            fun illustrations() = views(activity.window.decorView).filterIsInstance<dev.filmroom.ui.DuskEmptyState>()
            render(activity, emptyList());layout(activity)
            val first = illustrations().single()
            assertTrue(first.isShown)
            render(activity, emptyList());layout(activity)
            assertSame(first, illustrations().single())
            render(activity, listOf(job(ExportJobState.PENDING)));layout(activity)
            assertTrue(illustrations().isEmpty())
            assertEquals(1, cards(activity).size)
            render(activity, emptyList());layout(activity)
            assertNotSame(first, illustrations().single())
            assertTrue(cards(activity).isEmpty())
        }
    }
    @Test fun newestAddedFirstWithStableTiesAndNoMovementOnRetryProgressOrRead(){
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
            val jobs=listOf(job(ExportJobState.FAILED).copy(createdAt=1),job(ExportJobState.RUNNING).copy(createdAt=2),job(ExportJobState.COMPLETED).copy(createdAt=2))
            render(c.get(),jobs);layout(c.get())
            val expected=listOf(jobs[1],jobs[2],jobs[0]).map{"export-job:${it.id}"}
            val original=cards(c.get())
            assertEquals(expected,original.map{it.tag})
            val updated=jobs.mapIndexed{index,j->when(index){0->j.copy(state=ExportJobState.RETRY);1->j.copy(progress=ExportDisplayProgress(5,90,100));else->j.copy(completionViewed=true)}}
            render(c.get(),updated);layout(c.get())
            assertEquals(expected,cards(c.get()).map{it.tag})
            original.zip(cards(c.get())).forEach{(before,after)->assertSame(before,after)}
            render(c.get(),updated.map{it.copy(completionViewed=true)});layout(c.get())
            assertEquals(expected,cards(c.get()).map{it.tag})
            assertEquals(listOf(1L,2L,2L),jobs.map{it.createdAt}) // Presentation never mutates FIFO input.
        }
    }
    @Test fun addingNewestAtTopKeepsScrolledVisualAnchorAndExistingCards(){
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
            val jobs=(0..15).map{job(ExportJobState.PAUSED).copy(createdAt=it.toLong())}
            val a=c.get();render(a,jobs)
            val root=layout(a,360,780)
            val rv=recycler(root)
            val lm=rv.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            lm.scrollToPositionWithOffset(6,-20);layout(a,360,780)
            val anchorPos=lm.findFirstVisibleItemPosition()
            assertTrue("Must be scrolled past top",anchorPos>=4)
            val anchor=lm.findViewByPosition(anchorPos)!!
            val anchorTag=anchor.tag;val anchorTop=anchor.top
            val newest=job(ExportJobState.PENDING).copy(createdAt=16)
            render(a,jobs+newest);layout(a,360,780)
            assertEquals("single:${newest.id}",a.queueAdapter.currentList.first().stableKey)
            val afterPos=lm.findFirstVisibleItemPosition()
            val afterAnchor=lm.findViewByPosition(afterPos)!!
            assertEquals(anchorTag,afterAnchor.tag)
            assertEquals(anchorTop,afterAnchor.top)
            // At the top, newly added work should be visible without scrolling.
            lm.scrollToPositionWithOffset(0,0);layout(a,360,780)
            val next=job(ExportJobState.PENDING).copy(createdAt=17)
            render(a,jobs+newest+next);layout(a,360,780)
            assertEquals(0,lm.findFirstVisibleItemPosition())
            assertEquals("export-job:${next.id}",lm.findViewByPosition(0)?.tag)
        }
    }
    @Test fun persistentEntryOpensQueueDirectlyBesideExport(){
        Robolectric.buildActivity(MainActivity::class.java).setup().use{c->
            val controls=views(c.get().window.decorView)
            val entry=controls.filterIsInstance<dev.filmroom.ui.ExportQueueEntry>().single()
            val export=controls.filterIsInstance<Button>().single{it.contentDescription=="导出"}
            assertTrue(entry.isShown)
            assertSame(export.parent,entry.parent)
            entry.performClick()
            assertEquals(ExportQueueActivity::class.java.name,org.robolectric.Shadows.shadowOf(c.get()).nextStartedActivity.component!!.className)
        }
    }
    @Test fun compactProgressSurvivesDetailToggleAndRowsAreReused(){
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
            val a=c.get();a.previewSequenceEnabled=false;val job=job(ExportJobState.RUNNING);render(a,listOf(job));layout(a)
            val before=views(a.window.decorView).filterIsInstance<TextView>().single{it.tag=="card-status:${job.id}"}
            assertTrue(before.text.toString().contains("生成颗粒"))
            assertTrue(before.text.toString().contains("65%"))
            views(a.window.decorView).filterIsInstance<Button>().single{it.tag=="card-detail:${job.id}"}.performClick()
            val sheet=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(sheet);assertTrue(sheet.isShowing)
            assertTrue(before.isShown)
            sheet.dismiss()
            render(a,listOf(job.copy(progress=ExportDisplayProgress(5,70,100))));layout(a)
            val after=views(a.window.decorView).filterIsInstance<TextView>().single{it.tag=="card-status:${job.id}"}
            assertSame(before,after)
            assertTrue(after.text.toString().contains("70%"))
        }
    }
    @Test fun scrolledQueueProgressKeepsPositionAndSameJobCard(){
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
            val jobs=(0..15).map{job(ExportJobState.RUNNING).copy(createdAt=it.toLong())}
            render(c.get(),jobs);val root=layout(c.get(),360,780)
            val rv=recycler(root)
            val lm=rv.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            lm.scrollToPositionWithOffset(5,-16);layout(c.get(),360,780)
            val beforePos=lm.findFirstVisibleItemPosition()
            val target=lm.findViewByPosition(beforePos)!!
            val beforeTop=target.top
            render(c.get(),jobs.map{it.copy(progress=ExportDisplayProgress(5,70,100))});layout(c.get(),360,780)
            assertEquals(beforePos,lm.findFirstVisibleItemPosition())
            assertSame(target,lm.findViewByPosition(beforePos))
            assertEquals(beforeTop,target.top)
        }
    }
    @Test fun rotationRestoresVisibleJobAnchorRatherThanAnUnrelatedPixelOffset(){
        val jobs=(0..15).map{job(ExportJobState.PAUSED).copy(createdAt=it.toLong())}
        val saved=android.os.Bundle();var expected:String?=null;var portraitEvidence=""
        try {
            org.robolectric.RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")
            Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
                render(c.get(),jobs);val root=layout(c.get(),360,780)
                val rv=recycler(root);val lm=rv.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
                lm.scrollToPositionWithOffset(7,-10);layout(c.get(),360,780)
                val firstPos=lm.findFirstVisibleItemPosition()
                expected=lm.findViewByPosition(firstPos)?.tag?.toString()
                c.saveInstanceState(saved)
                portraitEvidence="portraitPos=$firstPos expected=$expected"
            }
            org.robolectric.RuntimeEnvironment.setQualifiers("w740dp-h360dp-land-mdpi")
            Robolectric.buildActivity(ExportQueueActivity::class.java).create(saved).start().resume().visible().use{c->
                render(c.get(),jobs);val root=layout(c.get(),740,360)
                val rv=recycler(root);val lm=rv.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
                val firstPos=lm.findFirstVisibleItemPosition()
                val actual=lm.findViewByPosition(firstPos)?.tag?.toString()
                val evidence="$portraitEvidence; actual=$actual firstPos=$firstPos"
                assertEquals(evidence,expected,actual)
            }
        }finally{org.robolectric.RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")}
    }
    @Test fun pausedAndCancelledRowsExposeOnlySafeActions(){
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
            render(c.get(),listOf(job(ExportJobState.PAUSED)));layout(c.get())
            var buttons=views(c.get().window.decorView).filterIsInstance<Button>().filter{it.isShown}
            assertTrue(buttons.any{it.text=="继续"});assertTrue(buttons.any{it.text=="取消"})
            render(c.get(),listOf(job(ExportJobState.CANCELLED)));layout(c.get())
            buttons=views(c.get().window.decorView).filterIsInstance<Button>().filter{it.isShown}
            assertFalse(buttons.any{it.text=="继续"||it.text=="重试"||it.text=="取消"})
        }
    }
    private fun applyPublicReference(root:View) {
        // Public CC0 camera scene; this is a source reference, not fabricated engine output.
        val photo=javaClass.getResourceAsStream("/queue/public-source.jpg").use{android.graphics.BitmapFactory.decodeStream(it)}
        views(root).filterIsInstance<dev.filmroom.ui.ExportPreviewView>().filter{it.tag?.toString()?.startsWith("job-thumbnail:")==true}.forEach{
            it.show(photo,"host-reference");it.contentDescription="原图 · 非处理结果"
            (it.parent as ViewGroup).let{frame->(0 until frame.childCount).map(frame::getChildAt).filterIsInstance<android.widget.ImageView>().forEach{v->v.visibility=View.GONE}}
        }
    }
    @Test fun stateVariantsUseContextualActionsAndShowFailures() {
        val out=java.io.File("build/ui-host-renders/queue/states").apply{mkdirs()}
        org.robolectric.RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")
        org.robolectric.RuntimeEnvironment.setFontScale(1f)
        for(state in ExportJobState.entries) {
            Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
                c.get().previewSequenceEnabled=false
                val job=job(state).let{if(state==ExportJobState.FAILED)it.copy(progress=ExportDisplayProgress(7),message="导出未完成，保留任务以便重试")else if(state==ExportJobState.COMPLETED)it.copy(progress=ExportDisplayProgress(8,1,1),mediaUri="content://media/external/images/media/42")else it}
                render(c.get(),listOf(job))
                val root=layout(c.get(),360,780).getChildAt(0)
                applyPublicReference(root)
                if(state==ExportJobState.FAILED) {
                    // Legacy persisted prose is diagnostic data, not a translatable status.
                    // Keep a localized failure summary visible and prove the original remains
                    // accessible through the details sheet, without rewriting it.
                    val summary=views(root).filterIsInstance<TextView>().single{it.tag=="card-status:${job.id}"}
                    assertTrue(summary.isShown)
                    assertTrue(summary.text.toString().contains(dev.filmroom.i18n.L10n.text(R.string.text_6e4445df6957)))
                    assertTrue(views(root).filterIsInstance<Button>().single{it.tag=="card-retry:${job.id}"}.isShown)
                    val detail=views(root).filterIsInstance<Button>().single{it.tag=="card-detail:${job.id}"}
                    detail.performClick()
                    val sheet=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                    assertNotNull(sheet)
                    val dialogViews=views(sheet.window!!.decorView)
                    val diagnostic=dialogViews.filterIsInstance<TextView>().single{it.tag=="history-raw:${job.id}"}
                    val rawToggle=dialogViews.filterIsInstance<Button>().single{it.tag=="history-diagnostics:${job.id}"}
                    assertEquals(View.GONE,diagnostic.visibility)
                    assertTrue(diagnostic.text.toString().endsWith("导出未完成，保留任务以便重试"))
                    rawToggle.performClick()
                    assertEquals(View.VISIBLE,diagnostic.visibility)
                    sheet.dismiss()
                }
                if(state==ExportJobState.COMPLETED) {
                    assertTrue(views(root).filterIsInstance<Button>().single{it.tag=="card-preview:${job.id}"}.isShown)
                    assertTrue(views(root).filterIsInstance<Button>().single{it.tag=="history-effects:${job.id}"}.isShown)
                }
                val bitmap=android.graphics.Bitmap.createBitmap(360,780,android.graphics.Bitmap.Config.ARGB_8888)
                root.draw(android.graphics.Canvas(bitmap))
                java.io.File(out,"${state.name.lowercase()}.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
            }
        }
    }
    @Test fun portraitLandscapeAndLargeTextKeepActionsReadable(){
        val out=java.io.File("build/ui-host-renders/queue").apply{mkdirs()}
        try {
            for((w,h) in listOf(320 to 640,360 to 780,740 to 320))for(scale in listOf(1f,2f)){
                org.robolectric.RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-mdpi")
                org.robolectric.RuntimeEnvironment.setFontScale(scale)
                Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
                    c.get().previewSequenceEnabled=false
                    render(c.get(),listOf(job(ExportJobState.RUNNING),job(ExportJobState.PENDING),job(ExportJobState.COMPLETED).copy(progress=ExportDisplayProgress(8,1,1),mediaUri="content://media/external/images/media/42")))
                    val root=layout(c.get(),w,h).getChildAt(0)
                    applyPublicReference(root)
                    assertFalse(views(root).filterIsInstance<TextView>().any{it.text.toString() in setOf("原图参考","负片示意","导出成片","暂无预览")})
                    if(w>h){
                        val progress=views(root).filterIsInstance<TextView>().first{it.text.toString().contains("生成颗粒")}
                        val visible=android.graphics.Rect();assertTrue("Landscape progress must not hide below the thumbnail",progress.getGlobalVisibleRect(visible));assertTrue(visible.height()>10)
                    }
                    for(button in views(root).filterIsInstance<Button>().filter{it.isShown})assertTrue("Button ${button.text} width=${button.width}",button.width>=48)
                    val bitmap=android.graphics.Bitmap.createBitmap(w,h,android.graphics.Bitmap.Config.ARGB_8888)
                    root.draw(android.graphics.Canvas(bitmap))
                    java.io.File(out,"${w}x${h}-font${scale.toInt()}.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
                }
            }
        } finally {org.robolectric.RuntimeEnvironment.setFontScale(1f);org.robolectric.RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")}
    }
    @Test fun progressTicksPreserveTheGapBeforeVisibleCard() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
            val jobs=(0..15).map{job(ExportJobState.RUNNING).copy(createdAt=it.toLong())}
            render(c.get(),jobs);val root=layout(c.get(),360,780)
            val rv=recycler(root);val lm=rv.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            lm.scrollToPositionWithOffset(3,8);layout(c.get(),360,780)
            val next=lm.findViewByPosition(3)!!;val beforeTop=next.top
            render(c.get(),jobs.map{it.copy(progress=ExportDisplayProgress(5,70,100))});layout(c.get(),360,780)
            assertEquals(beforeTop,next.top)
        }
    }
    @Test fun compactStateTransitionPreservesVisibleAnchorAndDetailsCanExpandPhoto() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
            // This layout-only fixture has no preview files. Real image dwell/size is covered
            // by ExportPreviewLoadingHostTest; do not expect its active sequence to shrink early.
            c.get().previewSequenceEnabled=false
            val jobs=(0..15).map{job(ExportJobState.RUNNING).copy(createdAt=100L-it)}
            render(c.get(),jobs);val root=layout(c.get(),360,780)
            val rv=recycler(root);val lm=rv.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            lm.scrollToPositionWithOffset(5,-12);layout(c.get(),360,780)
            val anchored=lm.findViewByPosition(5)!!;val anchorTag=anchored.tag;val anchorTop=anchored.top
            render(c.get(),jobs.mapIndexed{index,j->if(index<2)j.copy(state=ExportJobState.COMPLETED,mediaUri="content://media/external/images/media/42")else j})
            layout(c.get(),360,780)
            val afterAnchor=lm.findViewByPosition(lm.findFirstVisibleItemPosition())!!
            assertEquals(anchorTag,afterAnchor.tag)
            assertEquals(anchorTop,afterAnchor.top)
            // Scroll back to completed job 0 and open in-app fullscreen preview.
            lm.scrollToPositionWithOffset(0,0);layout(c.get(),360,780)
            val completed=views(root).single{it.tag=="export-job:${jobs[0].id}"}
            val thumbnail=views(completed).single{it.tag=="job-thumbnail:${jobs[0].id}"}
            val before=thumbnail.height
            views(completed).filterIsInstance<Button>().single{it.tag=="card-preview:${jobs[0].id}"}.performClick()
            layout(c.get(),360,780)
            assertTrue(c.get().uiState.fullscreen)
            assertEquals(View.VISIBLE,c.get().previewPane.visibility)
            assertTrue(c.get().previewPane.height>before)
        }
    }
    @Test fun notificationJobOpensWithDetailsExpanded(){
        val job=job(ExportJobState.PAUSED)
        val intent=Intent().putExtra(ExportQueueActivity.EXTRA_JOB_ID,job.id)
        Robolectric.buildActivity(ExportQueueActivity::class.java,intent).setup().use{c->
            render(c.get(),listOf(job));layout(c.get())
            assertEquals(job.id,c.get().uiState.selectedRowKey)
            val rv=recycler(c.get().window.decorView)
            val lm=rv.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            assertEquals("export-job:${job.id}",lm.findViewByPosition(lm.findFirstVisibleItemPosition())?.tag)
        }
    }
}
