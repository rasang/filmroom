package dev.filmroom

import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportQueue
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.time.Duration
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class,qualifiers="w400dp-h1200dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExportCompletionBoundsHostTest {
    private fun views(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{views(v.getChildAt(it))}else emptyList())
    private fun render(a:ExportQueueActivity,jobs:List<ExportJob>){
        ExportQueueActivity::class.java.getDeclaredMethod("render",List::class.java).apply{isAccessible=true}.invoke(a,jobs)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun field(a:ExportQueueActivity,name:String)=ExportQueueActivity::class.java.getDeclaredField(name).apply{isAccessible=true}.get(a)
    private fun queue(a:ExportQueueActivity)=field(a,"queue") as? ExportQueue
    private fun root(a:ExportQueueActivity)=a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    private fun recycler(a:ExportQueueActivity)=a.findViewById<RecyclerView>(R.id.export_queue_scroll)
    private fun layout(a:ExportQueueActivity) {
        val r=root(a);val c=a.resources.configuration
        r.measure(View.MeasureSpec.makeMeasureSpec(c.screenWidthDp,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(c.screenHeightDp,View.MeasureSpec.EXACTLY))
        r.layout(0,0,c.screenWidthDp,c.screenHeightDp)
        r.viewTreeObserver.dispatchOnPreDraw()
    }
    private fun card(a:ExportQueueActivity,j:ExportJob)=views(root(a)).single{it.tag=="export-job:${j.id}"}
    private fun frame(a:ExportQueueActivity,j:ExportJob)=views(root(a)).single{it.tag=="job-thumbnail:${j.id}"}.parent as View
    private fun rect(v:View)=Rect(v.left,v.top,v.right,v.bottom)
    private fun tick(ms:Long)=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun job(state:ExportJobState=ExportJobState.RUNNING,created:Long=10)=ExportJob(UUID.randomUUID().toString(),created,EditorState(),4000,3000,ExportFormat.JPEG,95,state,ExportDisplayProgress(7,1,10))
    private fun done(j:ExportJob)=j.copy(state=ExportJobState.COMPLETED,progress=ExportDisplayProgress(8,100,100),mediaUri="content://media/external/images/media/123")
    private fun TestScope.ready(a:ExportQueueActivity) {
        a.previewSequenceEnabled=false // This suite isolates bounds; real sequence/dwell is tested in LoadingHostTest.
        repeat(500){tick(1);runCurrent();if(queue(a)!=null)return;Thread.sleep(5)}
        error("Queue did not initialize")
    }
    @Test fun nativePathAnimatorChildSeekProducesIntermediateCoordinates() {
        class PointTarget { var point=android.graphics.PointF() }
        val target=PointTarget()
        val property=object:android.util.Property<PointTarget,android.graphics.PointF>(android.graphics.PointF::class.java,"point") {
            override fun get(t:PointTarget)=t.point
            override fun set(t:PointTarget,p:android.graphics.PointF){t.point=android.graphics.PointF(p.x,p.y)}
        }
        val path=android.graphics.Path().apply{moveTo(0f,0f);lineTo(100f,200f)}
        val child=android.animation.ObjectAnimator.ofObject(target,property,null,path)
        val set=android.animation.AnimatorSet().apply{playTogether(child);duration=320;start()}
        child.setCurrentFraction(.35f)
        assertTrue("Real native path must interpolate x=${target.point.x}",target.point.x>0f && target.point.x<100f)
        assertTrue(target.point.y>0f && target.point.y<200f)
        set.end()
        assertEquals(100f,target.point.x,.01f)
    }
    @Test fun completionInterpolatesPreviewAndCardBoundsWhileStatusIsAlreadyComplete()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { c ->
            val a=c.get();ready(a);val running=job();render(a,listOf(running));layout(a);tick(20)
            val oldFrame=rect(frame(a,running))
            val completed=done(running);render(a,listOf(completed));layout(a)
            assertTrue("Completed state is immediate",views(card(a,running)).filterIsInstance<TextView>().any{it.text.toString().startsWith(ExportJobPresentation.from(completed).progress)})
            val endFrame=rect(frame(a,running))
            // V3 uses stable compact cover bounds (92x100dp) without jarring 176dp->100dp height jumps.
            assertEquals(oldFrame.width(),endFrame.width())
            assertEquals(100,endFrame.height())
            render(a,listOf(completed.copy(completionViewed=true)));layout(a)
            assertEquals("Completion acknowledgement never replays resizing",endFrame,rect(frame(a,running)))
        }} finally {runCurrent();Dispatchers.resetMain()}
    }
    @Test fun simultaneousCompletionsMoveFollowingCardsTogether()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { c ->
            val a=c.get();ready(a);val one=job(created=30);val two=job(created=20);val third=job(ExportJobState.PENDING,10)
            render(a,listOf(one,two,third));layout(a);tick(20)
            render(a,listOf(done(one),done(two),third));layout(a)
            assertEquals(100,frame(a,one).height)
            assertEquals(100,frame(a,two).height)
            assertTrue(card(a,third).top>=card(a,two).bottom)
            assertEquals(0f,card(a,third).translationY,0f)
        }} finally {runCurrent();Dispatchers.resetMain()}
    }
    @Test fun detailsAnimateBothWaysAndReverseFromDisplayedBounds()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { c ->
            val a=c.get();ready(a)
            val jobs=List(16){done(job(created=100L-it))}
            render(a,jobs);layout(a);tick(20)
            val rv=recycler(a);val lm=rv.layoutManager as LinearLayoutManager
            lm.scrollToPositionWithOffset(5,8);layout(a)
            val j=jobs[5];val row=card(a,j);val next=card(a,jobs[6])
            val small=rect(row);val compactTop=next.top;val anchorPos=lm.findFirstVisibleItemPosition()
            val title=row.findViewWithTag<View>("card-title:${j.id}")
            assertTrue(title.performClick());layout(a)
            val sheet=ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("V3 opens Export Detail Sheet",sheet)
            assertTrue(sheet.isShowing)
            assertEquals("Card bounds stay rock-steady behind detail sheet",small,rect(row))
            assertEquals("Following card never shifts",compactTop,next.top)
            sheet.dismiss();layout(a)
            assertEquals(small,rect(row))
            assertEquals(anchorPos,lm.findFirstVisibleItemPosition())
        }} finally {runCurrent();Dispatchers.resetMain()}
    }
    @Test fun finalCardKeepsItsButtonsInViewAtTheScrollLimit()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { c ->
            val a=c.get();ready(a)
            val jobs=List(16){done(job(created=100L-it))}
            render(a,jobs);layout(a);tick(20)
            val rv=recycler(a);val lm=rv.layoutManager as LinearLayoutManager
            lm.scrollToPosition(jobs.lastIndex);layout(a)
            val row=card(a,jobs.last())
            val preview=row.findViewWithTag<View>("card-preview:${jobs.last().id}")
            assertTrue(preview.getGlobalVisibleRect(Rect()))
            val beforeTop=row.top
            row.findViewWithTag<View>("card-title:${jobs.last().id}").performClick()
            val sheet=ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(sheet);sheet.dismiss();layout(a)
            assertEquals(beforeTop,row.top)
            assertTrue(preview.getGlobalVisibleRect(Rect()))
        }} finally {runCurrent();Dispatchers.resetMain()}
    }
    @Test fun detailsRespectDisabledAnimationEvenForNonCompactJobs()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scale=android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale",Float::class.javaPrimitiveType).apply{isAccessible=true}
        try {Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { c ->
            val a=c.get();ready(a)
            scale.invoke(null,0f)
            for(j in listOf(done(job()),job(ExportJobState.FAILED))) {
                render(a,listOf(j));layout(a)
                val row=card(a,j)
                val small=rect(row)
                row.findViewWithTag<View>("card-title:${j.id}").performClick();layout(a)
                val sheet=ShadowAlertDialog.getLatestAlertDialog()
                assertNotNull(sheet);assertTrue(sheet.isShowing)
                sheet.dismiss();layout(a)
                assertEquals(small,rect(row))
            }
        }} finally {scale.invoke(null,1f);runCurrent();Dispatchers.resetMain()}
    }
    @Test fun historyFailureCancellationAndReducedMotionUseDirectFinalLayout()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scale=android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale",Float::class.javaPrimitiveType).apply{isAccessible=true}
        try {Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { c ->
            val a=c.get();ready(a)
            val historical=done(job());render(a,listOf(historical));layout(a)
            assertEquals(100,frame(a,historical).height);val historicalRect=rect(card(a,historical));tick(100)
            assertEquals(historicalRect,rect(card(a,historical)))
            for(state in listOf(ExportJobState.FAILED,ExportJobState.CANCELLED,ExportJobState.COMPLETED)) {
                val running=job();render(a,listOf(running));layout(a)
                if(state==ExportJobState.COMPLETED)scale.invoke(null,0f)
                render(a,listOf(running.copy(state=state)));layout(a)
                val initial=rect(card(a,running));val preview=rect(frame(a,running));tick(100)
                assertEquals(initial,rect(card(a,running)));assertEquals(preview,rect(frame(a,running)))
                scale.invoke(null,1f)
            }
        }} finally {scale.invoke(null,1f);runCurrent();Dispatchers.resetMain()}
    }
    @Test fun touchPauseAndRecreationFinishWithoutReplayingOrMovingScroll()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { c ->
            val a=c.get();ready(a);val running=job();val completed=done(running)
            render(a,listOf(running));layout(a);render(a,listOf(completed));layout(a);tick(70)
            val rv=recycler(a)
            val down=MotionEvent.obtain(0,0,MotionEvent.ACTION_DOWN,20f,20f,0)
            try{rv.dispatchTouchEvent(down)}finally{down.recycle()}
            assertEquals(100,frame(a,running).height)
            val y=rv.computeVerticalScrollOffset();tick(400);assertEquals(y,rv.computeVerticalScrollOffset())
            val next=job();render(a,listOf(next));layout(a);render(a,listOf(done(next)));layout(a);tick(70)
            c.pause();assertEquals(100,frame(a,next).height)
            c.resume();render(a,listOf(done(next)));layout(a);assertEquals(100,frame(a,next).height)
            c.recreate();val restored=c.get();ready(restored);render(restored,listOf(done(next)));layout(restored)
            assertEquals(100,frame(restored,next).height);tick(100);assertEquals(100,frame(restored,next).height)
        }} finally {runCurrent();Dispatchers.resetMain()}
    }
    @Test @Config(qualifiers="w800dp-h400dp-land-mdpi")
    fun landscapePreviewAndCardAlsoInterpolate()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { c ->
            val a=c.get();ready(a);val running=job();render(a,listOf(running));layout(a);tick(20)
            val old=rect(frame(a,running));render(a,listOf(done(running)));layout(a)
            val end=rect(frame(a,running))
            assertEquals(old.width(),end.width())
            assertEquals(100,end.height())
            assertEquals("Wide landscape enters split preview pane",View.VISIBLE,a.previewPane.visibility)
        }} finally {runCurrent();Dispatchers.resetMain()}
    }
}
