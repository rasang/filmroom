package dev.filmroom

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import dev.filmroom.effects.EffectKind
import dev.filmroom.effects.HomeMotionPreview
import dev.filmroom.effects.HomeMotionSnapshot
import dev.filmroom.effects.HomeMotionStage
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w360dp-h780dp-port-mdpi")
class HomeMotionActivityHostTest {
    private fun field(a:MainActivity,n:String)=MainActivity::class.java.getDeclaredField(n).apply{isAccessible=true}.get(a)
    private fun set(a:MainActivity,n:String,v:Any?)=MainActivity::class.java.getDeclaredField(n).apply{isAccessible=true}.set(a,v)
    private fun touch(a:MainActivity,action:Int,x:Float=10f){
        val e=MotionEvent.obtain(0,0,action,x,10f,0)
        try{MainActivity::class.java.getDeclaredMethod("handleHomeMotionTouch",MotionEvent::class.java).apply{isAccessible=true}.invoke(a,e)}finally{e.recycle()}
    }
    private fun withReady(block:(MainActivity)->Unit){
        CameraLayoutRenderHostTest().chosenLanguageForLegacyFixture()
        val image=Bitmap.createBitmap(160,120,Bitmap.Config.ARGB_8888)
        try{Robolectric.buildActivity(MainActivity::class.java).setup().use{host->
            val a=host.get()
            CameraLayoutRenderHostTest::class.java.getDeclaredMethod("installFixture",MainActivity::class.java,Bitmap::class.java,EditorState::class.java).apply{isAccessible=true}.invoke(CameraLayoutRenderHostTest(),a,image,EditorState())
            shadowOf(Looper.getMainLooper()).idle()
            set(a,"homeMotionKind",EffectKind.LIGHT_TABLE)
            block(a)
        }}finally{image.recycle()}
    }
    @Test fun expandedFilmPickerRetiresPendingLiveHoldAndLetsNextHoldStartAfterClose() = withReady { a ->
        set(a,"homeMotionRefreshPosted",true) // Exclude native player preparation.
        touch(a,MotionEvent.ACTION_DOWN)
        assertNotNull(field(a,"homeMotionHold"))
        set(a,"homeMotionRequestedAutoplay",true)
        val cover = MainActivity::class.java.getDeclaredMethod("pickerCoverageChanged", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        cover.invoke(a,true)
        assertNull(field(a,"homeMotionHold"))
        assertEquals(false,field(a,"homeMotionRequestedAutoplay"))
        touch(a,MotionEvent.ACTION_DOWN)
        assertNull(field(a,"homeMotionHold"))
        cover.invoke(a,false)
        touch(a,MotionEvent.ACTION_DOWN)
        assertNotNull(field(a,"homeMotionHold"))
        touch(a,MotionEvent.ACTION_UP)
    }

    @Test fun pausedLiveRestoresMagnificationAndPositionOnlyForSamePhotoAndMode(){withReady{a->
        val vm=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
        val state=vm.state.value
        fun player()=dev.filmroom.effects.HomeMotionPreview(a,EffectKind.LIGHT_TABLE,
            dev.filmroom.effects.HomeMotionSnapshot.capture(state,EffectKind.LIGHT_TABLE),false){}
        val saved=dev.filmroom.effects.HomeMotionViewport.State(2.5f,.12f,-.08f)
        set(a,"homeMotionRefreshPosted",true) // Keep native preparation outside this host lifecycle test.
        fun pause(){
            val p=player();p.restoreViewport(saved)
            set(a,"homeMotion",p);set(a,"homeMotionPhotoKey",state.photo!!.cacheKey)
            MainActivity::class.java.getDeclaredMethod("onPause").apply{isAccessible=true}.invoke(a)
            MainActivity::class.java.getDeclaredMethod("onResume").apply{isAccessible=true}.invoke(a)
            assertNull(field(a,"homeMotion"));assertNotNull(field(a,"pausedMotionViewport"))
        }
        val restore=MainActivity::class.java.getDeclaredMethod("restoreHomeMotionViewport",dev.filmroom.effects.HomeMotionPreview::class.java,String::class.java,EffectKind::class.java).apply{isAccessible=true}
        pause()
        val bundle=Bundle()
        MainActivity::class.java.getDeclaredMethod("savePausedMotionViewport",Bundle::class.java).apply{isAccessible=true}.invoke(a,bundle)
        set(a,"pausedMotionViewport",null)
        MainActivity::class.java.getDeclaredMethod("readPausedMotionViewport",Bundle::class.java).apply{isAccessible=true}.invoke(a,bundle)
        assertNotNull(field(a,"pausedMotionViewport"))
        val same=player()
        try{restore.invoke(a,same,state.photo!!.cacheKey,EffectKind.LIGHT_TABLE);assertEquals(saved,same.saveViewport());assertNull(field(a,"pausedMotionViewport"))}finally{same.close()}
        pause()
        val other=player()
        try{restore.invoke(a,other,"different-photo",EffectKind.LIGHT_TABLE);assertEquals(1f,other.saveViewport().scale,0f)}finally{other.close()}
        pause()
        val differentMode=player()
        try{restore.invoke(a,differentMode,state.photo!!.cacheKey,EffectKind.OPTICAL_LEAK);assertEquals(1f,differentMode.saveViewport().scale,0f)}finally{differentMode.close()}
    }}
    @Test fun hiddenPhotoRefinementDoesNotLeakSpinnerOrFailureIntoLive(){withReady{a->
        val vm=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
        vm.localDetailEnabled=true
        set(a,"homeMotionRefreshPosted",true)
        val update=MainActivity::class.java.getDeclaredMethod("updateDetailStatus",dev.filmroom.roi.DetailStatus::class.java).apply{isAccessible=true}
        val refining=dev.filmroom.roi.DetailStatus(dev.filmroom.roi.DetailPhase.Refining)
        val spinner=field(a,"detailLoading") as View
        update.invoke(a,refining);assertEquals(View.VISIBLE,spinner.visibility)
        val player=dev.filmroom.effects.HomeMotionPreview(a,EffectKind.LIGHT_TABLE,
            dev.filmroom.effects.HomeMotionSnapshot.capture(vm.state.value,EffectKind.LIGHT_TABLE),false){}
        set(a,"homeMotion",player)
        try {
            update.invoke(a,refining);assertEquals(View.INVISIBLE,spinner.visibility)
            val feedback=field(a,"detailFeedback") as dev.filmroom.ui.DetailFeedback
            val before=feedback.savedKeys()
            update.invoke(a,dev.filmroom.roi.DetailStatus(dev.filmroom.roi.DetailPhase.Fallback,failure=dev.filmroom.roi.DetailFailure.RenderFailed))
            assertEquals(before,feedback.savedKeys()) // Hidden failure was not consumed/toasted.
            vm.compare();update.invoke(a,refining)
            assertEquals(View.INVISIBLE,spinner.visibility) // Original comparison never refines.
            vm.compare();set(a,"homeMotion",null)
            update.invoke(a,refining);assertEquals(View.VISIBLE,spinner.visibility)
        }finally{set(a,"homeMotion",null);player.close();vm.localDetailEnabled=false}
    }}
    @Test fun entryIsBetweenRecipeAndCompare(){withReady{a->
        val recipe=field(a,"recipeButton") as View;val live=field(a,"homeMotionButton") as View;val compare=field(a,"compare") as View
        fun margin(v:View)=(v.layoutParams as ViewGroup.MarginLayoutParams).rightMargin
        assertTrue(margin(recipe)>margin(live));assertTrue(margin(live)>margin(compare))
    }}
    @Test fun shortTapCancelsPendingHold(){withReady{a->
        touch(a,MotionEvent.ACTION_DOWN);assertNotNull(field(a,"homeMotionHold"))
        touch(a,MotionEvent.ACTION_UP);assertNull(field(a,"homeMotionHold"));assertFalse(field(a,"homeMotionHeld") as Boolean)
    }}
    @Test fun dragAndMultitouchCancelPendingHold(){withReady{a->
        touch(a,MotionEvent.ACTION_DOWN);touch(a,MotionEvent.ACTION_MOVE,300f);assertNull(field(a,"homeMotionHold"))
        touch(a,MotionEvent.ACTION_DOWN);touch(a,MotionEvent.ACTION_POINTER_DOWN);assertNull(field(a,"homeMotionHold"))
    }}
    /** Drive the installed touch listener and the activity's real state collector. */
    private inner class Press(private val a:MainActivity) {
        private val photo=field(a,"photo") as View
        private val vm=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a)
        @Suppress("UNCHECKED_CAST")
        private val flow=EditorViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}.get(vm) as MutableStateFlow<EditorUiState>
        private val main=shadowOf(Looper.getMainLooper())
        private var downTime=0L
        val ready=flow.value
        val quick=ready.copy(previewRefining=true)
        val pending=quick.copy(updating=true,rendered=null,renderedParameters=null)
        val waiting get()=field(a,"homeMotionWaiting") as Boolean
        val held get()=field(a,"homeMotionHeld") as Boolean
        fun publish(state:EditorUiState){ flow.value=state;main.idle() }
        fun advance(ms:Long)=main.idleFor(Duration.ofMillis(ms))
        fun send(action:Int,x:Float=110f, y:Float=100f) {
            val now=SystemClock.uptimeMillis()
            if(action==MotionEvent.ACTION_DOWN)downTime=now
            val event=if(action==MotionEvent.ACTION_POINTER_DOWN) {
                val properties=Array(2){i->MotionEvent.PointerProperties().apply{id=i;toolType=MotionEvent.TOOL_TYPE_FINGER}}
                val positions=Array(2){i->MotionEvent.PointerCoords().apply{this.x=x+60f*i;this.y=y;pressure=1f;size=1f}}
                MotionEvent.obtain(downTime,now,action or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),2,
                    properties,positions,0,0,1f,1f,0,0,0,0)
            } else MotionEvent.obtain(downTime,now,action,x,y,0)
            try{assertTrue(photo.dispatchTouchEvent(event))}finally{event.recycle()}
        }
    }

    @Test fun livePlaybackContinuesAcrossPanelSwipesAndStopsOnTap() = withReady { a ->
        val press = Press(a)
        val player = HomeMotionPreview(a, EffectKind.LIGHT_TABLE,
            HomeMotionSnapshot.capture(press.ready, EffectKind.LIGHT_TABLE), false) {}
        set(a, "homeMotionRefreshPosted", true)
        set(a, "homeMotion", player)
        set(a, "homeMotionState", press.ready)
        set(a, "homeMotionPhotoKey", press.ready.photo!!.cacheKey)
        try {
            val panel = field(a, "batchPanel") as BatchPreviewPanel
            val root = field(a, "root") as View
            fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            root.measure(exact(360), exact(780))
            root.layout(0, 0, 360, 780)
            val open = panel.height
            assertTrue(open > 0)
            player.replay()
            fun swipe(from: Float, to: Float) {
                press.send(MotionEvent.ACTION_DOWN, y = from)
                assertTrue("Down can still be a swipe", player.isPlaying)
                press.advance(30)
                press.send(MotionEvent.ACTION_MOVE, y = (from + to) / 2)
                assertTrue(panel.resizing)
                press.advance(30)
                press.send(MotionEvent.ACTION_UP, y = to)
                press.advance(380)
                assertFalse(press.held || press.waiting)
                assertTrue(player.isPlaying)
            }
            set(a, "homeMotionRequestedAutoplay", true)
            swipe(100f, 210f)
            assertEquals(View.INVISIBLE, panel.visibility)
            swipe(210f, 100f)
            assertEquals(View.VISIBLE, panel.visibility)
            assertEquals(true, field(a, "homeMotionRequestedAutoplay"))
            press.send(MotionEvent.ACTION_DOWN)
            press.send(MotionEvent.ACTION_UP)
            assertFalse(player.isPlaying)
            assertEquals(false, field(a, "homeMotionRequestedAutoplay"))
        } finally {
            set(a, "homeMotion", null)
            player.close()
        }
    }

    @Test fun holdStartsOnFirstQuickFrameAndRefinementDoesNotInterruptReplay(){withReady{a->
        val p=Press(a)
        p.publish(p.pending)
        p.send(MotionEvent.ACTION_DOWN)
        p.advance(349)
        assertFalse(p.held || p.waiting)
        p.advance(1)
        assertTrue(p.waiting)
        assertFalse(p.held)
        // Retain a detached player so replay intent is observable without a device GL surface.
        val player=HomeMotionPreview(a,EffectKind.LIGHT_TABLE,HomeMotionSnapshot.capture(p.ready,EffectKind.LIGHT_TABLE),false){}
        val refined=Bitmap.createBitmap(320,240,Bitmap.Config.ARGB_8888)
        try {
            set(a,"homeMotion",player)
            set(a,"homeMotionState",p.quick)
            set(a,"homeMotionPhotoKey",p.ready.photo!!.cacheKey)
            p.publish(p.quick)
            assertFalse(p.waiting)
            assertTrue(p.held && player.isPlaying)
            p.send(MotionEvent.ACTION_UP)
            assertFalse(p.held || player.isPlaying)
            p.send(MotionEvent.ACTION_DOWN)
            p.advance(350)
            assertTrue(p.held && player.isPlaying)
            p.publish(p.ready.copy(rendered=refined))
            assertTrue("Detail must not restore the cover during playback",p.held && player.isPlaying)
            assertSame(p.quick.rendered,(field(a,"homeMotionState") as EditorUiState).rendered)
            set(a,"homeMotionRefreshPosted",true) // No GPU upload on the host after release.
            p.send(MotionEvent.ACTION_UP)
            assertFalse(p.held || p.waiting || player.isPlaying)
        }finally{
            set(a,"homeMotion",null)
            player.close()
            p.publish(p.ready)
            refined.recycle()
        }
    }}

    @Test fun sameRawRedevelopmentRetainsTheTimerAndWaitButNotAStalePlayer(){withReady{a->
        val p=Press(a)
        val file=File(a.cacheDir,"raw-import")
        fun raw(corrected:Boolean)=PhotoSource(file,"image.dng","image/x-adobe-dng",
            160,120,12345,rawProfileCorrections=corrected)
        val correction=p.pending.parameters.profileCorrections
        val before=raw(!correction)
        val after=raw(correction)
        val previous=p.ready.copy(photo=before,parameters=p.ready.parameters.copy(profileCorrections=!correction),
            renderedParameters=p.ready.parameters.copy(profileCorrections=!correction))
        val quick=p.quick.copy(photo=after)
        for(elapsed in listOf(120L,360L)){
            p.publish(p.pending.copy(photo=before))
            set(a,"homeMotionState",previous)
            p.send(MotionEvent.ACTION_DOWN)
            p.advance(elapsed)
            p.publish(p.pending.copy(photo=after))
            assertNull(field(a,"homeMotionState"))
            if(elapsed<350) {
                assertFalse(p.waiting)
                p.advance(350-elapsed)
            }
            assertTrue(p.waiting)
            val player=HomeMotionPreview(a,EffectKind.LIGHT_TABLE,HomeMotionSnapshot.capture(quick,EffectKind.LIGHT_TABLE,held=true),false){}
            try {
                set(a,"homeMotion",player)
                set(a,"homeMotionState",quick)
                set(a,"homeMotionPhotoKey",after.cacheKey)
                p.publish(quick)
                assertTrue(p.held && player.isPlaying)
                p.publish(quick.copy(previewRefining=false))
                assertTrue(p.held && player.isPlaying)
                p.send(MotionEvent.ACTION_UP)
                assertFalse(p.held || player.isPlaying)
            } finally {
                set(a,"homeMotion",null)
                set(a,"homeMotionState",null)
                player.close()
            }
        }
    }}
    @Test fun cancelledWaitDoesNotReplayWhenTheFirstFrameArrives(){withReady{a->
        val p=Press(a)
        val other=PhotoSource(File(a.cacheDir,"other-frame"),"other.jpg","image/jpeg",160,120,1)
        for(reason in listOf("release","cancel","drag","pinch","compare","replace")) {
            p.publish(p.pending)
            p.send(MotionEvent.ACTION_DOWN)
            p.advance(350)
            assertTrue(reason,p.waiting)
            when(reason) {
                "release" -> p.send(MotionEvent.ACTION_UP)
                "cancel" -> p.send(MotionEvent.ACTION_CANCEL)
                "drag" -> p.send(MotionEvent.ACTION_MOVE,210f)
                "pinch" -> p.send(MotionEvent.ACTION_POINTER_DOWN)
                "compare" -> p.publish(p.quick.copy(compare=true))
                "replace" -> p.publish(p.pending.copy(photo=other))
            }
            assertFalse(reason,p.waiting || p.held)
            p.publish(if(reason=="replace")p.quick.copy(photo=other) else p.quick)
            p.advance(400)
            assertFalse(reason,p.waiting || p.held || field(a,"homeMotionRequestedAutoplay") as Boolean)
            if(reason!="release" && reason!="cancel")p.send(MotionEvent.ACTION_CANCEL)
        }
    }}
    @Test fun liveOwnsZoomDemandButComparisonReturnsItToPhotoView(){withReady{a->
        val vm=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
        val snapshot=dev.filmroom.effects.HomeMotionSnapshot.capture(vm.state.value,EffectKind.LIGHT_TABLE)
        val player=dev.filmroom.effects.HomeMotionPreview(a,EffectKind.LIGHT_TABLE,snapshot,false){}
        set(a,"homeMotion",player);set(a,"homeMotionState",vm.state.value);set(a,"homeMotionPhotoKey",vm.state.value.photo?.cacheKey)
        set(a,"homeMotionRefreshPosted",true)
        val photo=field(a,"photo") as dev.filmroom.ui.PhotoView
        val controller=field(a,"zoomFrames")!!
        val zoom=controller.javaClass.getDeclaredField("zoom").apply{isAccessible=true}
        zoom.setDouble(controller,2.5)
        photo.onZoomViewportChanged?.invoke(1.0,false)
        assertEquals(2.5,zoom.getDouble(controller),0.0)
        vm.compare()
        photo.onZoomViewportChanged?.invoke(1.75,false)
        assertEquals(1.75,zoom.getDouble(controller),0.0)
        touch(a,MotionEvent.ACTION_DOWN)
        assertNull(field(a,"homeMotionHold"))
        assertFalse(field(a,"homeMotionHeld") as Boolean)
        vm.compare()
        zoom.setDouble(controller,2.5)
        photo.onZoomViewportChanged?.invoke(1.0,false)
        assertEquals(2.5,zoom.getDouble(controller),0.0)
    }}
    @Test fun selectedKindAndAutoSourceAreSaved(){withReady{a->
        set(a,"homeMotionAutoSource","already-played")
        val out=Bundle()
        MainActivity::class.java.getDeclaredMethod("onSaveInstanceState",Bundle::class.java).apply{isAccessible=true}.invoke(a,out)
        assertEquals("LIGHT_TABLE",out.getString("homeMotionKind"));assertEquals("already-played",out.getString("homeMotionAutoSource"))
    }}
    /** Host View/state regression only; no GLES player or device frame timing is exercised. */
    @Test fun compareRetainsLiveStageForBothModesAndDuringParameterUpdates(){
        for(kind in listOf(EffectKind.LIGHT_TABLE,EffectKind.OPTICAL_LEAK))withReady{a->
            val vm=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
            val frozen=vm.state.value
            val stage=HomeMotionStage(a, View(a)) { 4f/3f }
            val parent=a.findViewById<ViewGroup>(android.R.id.content)
            parent.addView(stage)
            val stageIndex=parent.indexOfChild(stage)
            set(a,"homeMotionKind",kind);set(a,"homeMotionStage",stage);set(a,"homeMotionState",frozen)
            // Avoid scheduling native preparation: exercise the synchronous bind contract.
            set(a,"homeMotionRefreshPosted",true)
            val bind=MainActivity::class.java.getDeclaredMethod("bind",EditorUiState::class.java).apply{isAccessible=true}
            bind.invoke(a,frozen.copy(compare=true))
            assertSame(stage,field(a,"homeMotionStage"));assertSame(parent,stage.parent)
            assertEquals(View.VISIBLE,stage.visibility);assertEquals(-1f,stage.translationZ,0f);assertEquals(stageIndex,parent.indexOfChild(stage));assertSame(frozen.original,field(a,"lastBitmap"))
            bind.invoke(a,frozen)
            assertSame(stage,field(a,"homeMotionStage"));assertEquals(View.VISIBLE,stage.visibility);assertEquals(0f,stage.translationZ,0f);assertEquals(stageIndex,parent.indexOfChild(stage))
            val pending=frozen.copy(parameters=frozen.parameters.copy(brightness=.3f),updating=true,previewRefining=true)
            bind.invoke(a,pending)
            assertSame(stage,field(a,"homeMotionStage"));assertEquals(View.VISIBLE,stage.visibility);assertEquals(0f,stage.translationZ,0f);assertEquals(stageIndex,parent.indexOfChild(stage))
            bind.invoke(a,pending.copy(compare=true))
            assertSame(stage,field(a,"homeMotionStage"));assertEquals(View.VISIBLE,stage.visibility);assertEquals(-1f,stage.translationZ,0f);assertEquals(stageIndex,parent.indexOfChild(stage))
            bind.invoke(a,pending)
            assertSame(stage,field(a,"homeMotionStage"));assertEquals(View.VISIBLE,stage.visibility);assertEquals(0f,stage.translationZ,0f);assertEquals(stageIndex,parent.indexOfChild(stage))
            assertSame(frozen,field(a,"homeMotionState"))
        }
    }
    @Test fun compareWithoutLiveKeepsOrdinaryPreviewBehavior(){withReady{a->
        val vm=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
        val state=vm.state.value
        val result=Bitmap.createBitmap(160,120,Bitmap.Config.ARGB_8888)
        try {
            set(a,"homeMotionKind",null)
            val bind=MainActivity::class.java.getDeclaredMethod("bind",EditorUiState::class.java).apply{isAccessible=true}
            bind.invoke(a,state.copy(rendered=result,compare=true))
            assertNull(field(a,"homeMotionStage"));assertSame(state.original,field(a,"lastBitmap"))
            bind.invoke(a,state.copy(rendered=result,compare=false))
            assertNull(field(a,"homeMotionStage"));assertSame(result,field(a,"lastBitmap"))
        }finally{result.recycle()}
    }}
    @Test fun homeChooserHasOrderedIconsAndExactlyOneSelectedRow(){withReady{a->
        val choices=listOf(null,EffectKind.LIGHT_TABLE,EffectKind.OPTICAL_LEAK)
        val names=listOf(R.string.home_motion_none,R.string.home_motion_table,R.string.home_motion_finder)
        val choose=MainActivity::class.java.getDeclaredMethod("chooseHomeMotion").apply{isAccessible=true}
        val kindField=dev.filmroom.effects.EffectPickerIcon::class.java.getDeclaredField("kind").apply{isAccessible=true}
        val tintField=dev.filmroom.effects.EffectPickerIcon::class.java.getDeclaredField("tint").apply{isAccessible=true}
        for(selected in choices){
            set(a,"homeMotionKind",selected)
            choose.invoke(a)
            val popup=field(a,"homeMotionChooser") as android.widget.PopupWindow
            val rows=popup.contentView as ViewGroup
            assertEquals(3,rows.childCount)
            for(i in choices.indices){
                val row=rows.getChildAt(i) as android.widget.TextView
                assertEquals(dev.filmroom.i18n.L10n.text(names[i]),row.text.toString())
                assertEquals(choices[i]==selected,row.isSelected)
                val icon=row.compoundDrawablesRelative[0]
                assertTrue(icon is dev.filmroom.effects.EffectPickerIcon)
                assertEquals(choices[i],kindField.get(icon))
                val expectedTint=field(a,if(choices[i]==selected)"accent" else "ink") as Int
                assertEquals(expectedTint,row.currentTextColor);assertEquals(expectedTint,tintField.get(icon))
                assertEquals(28,icon.bounds.width());assertEquals(28,icon.bounds.height())
                assertEquals(12,row.compoundDrawablePadding)
            }
            popup.dismiss();assertNull(field(a,"homeMotionChooser"))
        }
    }}
    /** Host lifecycle only: this does not execute a device GLES video renderer. */
    @Test fun liveSelectionKeepsVisibleRefinementAndLifecycleControlsIt(){
        CameraLayoutRenderHostTest().chosenLanguageForLegacyFixture()
        val host=Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val a=host.get()
            val vm=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
            val visible=EditorViewModel::class.java.getDeclaredField("previewForeground").apply{isAccessible=true}
            assertTrue(visible.getBoolean(vm))
            set(a,"homeMotionKind",EffectKind.LIGHT_TABLE)
            // Mount's idle-work action must not turn off the visible frame's refinement.
            vm.setPrewarmForeground(false);assertTrue(visible.getBoolean(vm))
            host.pause();assertFalse(visible.getBoolean(vm))
            host.resume();assertTrue(visible.getBoolean(vm))
            set(a,"homeMotionKind",null)
            MainActivity::class.java.getDeclaredMethod("stopHomeMotion").apply{isAccessible=true}.invoke(a)
            assertTrue(visible.getBoolean(vm))
        }finally{host.pause().stop().destroy()}
    }
}
