package dev.filmroom

import android.app.Application
import android.graphics.Bitmap
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
class PreviewSchedulingHostTest {
    @Suppress("UNCHECKED_CAST")
    private fun state(vm:EditorViewModel)=EditorViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}.get(vm) as MutableStateFlow<EditorUiState>
    private fun TestScope.setup():Pair<EditorViewModel,MutableStateFlow<EditorUiState>> {
        val app=org.robolectric.RuntimeEnvironment.getApplication()
        app.getSharedPreferences("local-session",0).edit().clear().commit()
        val vm=EditorViewModel(app).apply{borderMemorySnapshot={dev.filmroom.engine.NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false)}}
        // Repository startup uses Dispatchers.IO. Finish it before injecting a photo,
        // otherwise it can see the test's newly saved session and try to reopen it.
        val operation=EditorViewModel::class.java.getDeclaredField("operationJob").apply{isAccessible=true}
        repeat(500) {
            runCurrent()
            if((operation.get(vm) as? Job)?.isCompleted==true)return vm to state(vm)
            Thread.sleep(10)
        }
        error("startup did not finish")
    }
    private fun seed(s:MutableStateFlow<EditorUiState>){
        s.value=EditorUiState(photo=PhotoSource(File("unused"),"test","image/jpeg",6000,4000,0),original=Bitmap.createBitmap(768,512,Bitmap.Config.ARGB_8888))
    }
    @Test fun newlyLoadedPhotoStartsImmediatelyAndCountsQuickTimeTowardSettling()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for(cost in listOf(8L,300L)){
                val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
                val calls=mutableListOf<Pair<Long,Boolean>>()
                val start=testScheduler.currentTime
                vm.renderPreview={_,_,_,detail->
                    calls+=(testScheduler.currentTime-start) to detail
                    if(!detail){
                        delay(cost)
                        org.robolectric.shadows.ShadowSystemClock.advanceBy(cost,java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                }
                vm.renderLoadedPhoto();runCurrent()
                assertEquals(listOf(0L to false),calls)
                advanceUntilIdle()
                assertEquals(listOf(0L to false,maxOf(cost,EditorViewModel.REFINEMENT_SETTLE_MS) to true),calls)
                assertTrue(s.value.canExport)
                vm.cancel()
            }
        } finally {Dispatchers.resetMain()}
    }
    @Test fun committedFilterCountsDrainAndQuickAgainstBothDeadlines()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            vm.setPreviewForeground(true)
            val calls=mutableListOf<Triple<String,Long,Boolean>>()
            var draining=false
            suspend fun spend(ms:Long) {
                delay(ms)
                org.robolectric.shadows.ShadowSystemClock.advanceBy(ms,java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            vm.renderPreview={_,p,_,detail->
                calls+=Triple(p.diffusionFilter,testScheduler.currentTime,detail)
                if(detail && p.diffusionFilter=="glimmerglass") {
                    draining=true
                    try{awaitCancellation()}finally{withContext(NonCancellable){spend(22)};draining=false}
                }
                check(!draining)
                if(!detail && p.diffusionFilter=="black_pro_mist")spend(58)
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            vm.parameters(EditorState());advanceUntilIdle()
            calls.clear()
            val start=testScheduler.currentTime
            vm.parameters(s.value.parameters.copy(diffusionFilter="glimmerglass"))
            advanceTimeBy(70);runCurrent()
            assertTrue(draining)
            assertEquals(16L,calls.first().second-start)
            val change=testScheduler.currentTime
            vm.parameters(s.value.parameters.copy(diffusionFilter="black_pro_mist"))
            advanceUntilIdle()
            assertEquals(listOf(Triple("black_pro_mist",change+22,false),
                Triple("black_pro_mist",change+80,true)),calls.takeLast(2))
            assertEquals("black_pro_mist",s.value.renderedParameters?.diffusionFilter)
            assertTrue(s.value.canExport)
            vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun filmSwitchStartsEarlyAndCountsQuickTimeTowardSettling()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<Long,Boolean>>()
            var cost=0L
            vm.renderPreview={_,_,_,detail->
                calls+=testScheduler.currentTime to detail
                if(!detail && cost>0){
                    delay(cost)
                    org.robolectric.shadows.ShadowSystemClock.advanceBy(cost,java.util.concurrent.TimeUnit.MILLISECONDS)
                }
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            vm.parameters(EditorState());advanceUntilIdle()
            for((stock,ms) in listOf("kodak_ektar_100" to 140L,"kodak_portra_400" to 10L)){
                calls.clear();cost=ms
                val start=testScheduler.currentTime
                vm.parameters(s.value.parameters.copy(filmStock=stock));advanceUntilIdle()
                assertEquals(listOf(false,true),calls.map{it.second})
                assertEquals(24L,calls.first().first-start)
                assertEquals(maxOf(ms,EditorViewModel.REFINEMENT_SETTLE_MS),calls.last().first-calls.first().first)
                assertEquals(stock,s.value.renderedParameters?.filmStock);assertTrue(s.value.canExport)
            }
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun pickerStockQuickRunsDuringFoldButOnlyCurrentVisibleStockCanRefine()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for(scenario in listOf("fold","background","superseded")){
                val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
                val calls=mutableListOf<Pair<EditorState,Boolean>>()
                val initial=EditorState()
                val choice=initial.copy(filmStock="kodak_ektar_100")
                vm.renderPreview={_,p,_,detail->
                    calls+=p to detail
                    if(!detail && p==choice){
                        delay(140)
                        org.robolectric.shadows.ShadowSystemClock.advanceBy(140,java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                }
                vm.parameters(initial);advanceUntilIdle();calls.clear()
                vm.filmPickerExpanded=true
                vm.parameters(choice)
                advanceTimeBy(24);runCurrent()
                assertEquals(listOf(choice to false),calls)
                advanceTimeBy(140);runCurrent()
                assertEquals(choice,s.value.renderedParameters);assertTrue(s.value.canExport)
                advanceTimeBy(80);runCurrent()
                assertEquals(listOf(choice to false),calls)
                val latest=choice.copy(brightness=.6f)
                if(scenario=="superseded")vm.parameters(latest)
                if(scenario=="background")vm.setPreviewForeground(false)
                advanceTimeBy(1);runCurrent() // 245 ms picker fold
                vm.filmPickerExpanded=false;runCurrent()
                if(scenario=="superseded"){
                    assertEquals(listOf(choice to false),calls)
                    advanceUntilIdle()
                    assertEquals(listOf(choice to false,latest to false,latest to true),calls)
                    assertEquals(latest,s.value.renderedParameters)
                }else{
                    if(scenario=="background"){
                        advanceUntilIdle();assertEquals(listOf(choice to false),calls)
                        vm.setPreviewForeground(true);runCurrent()
                    }
                    assertEquals(listOf(choice to false,choice to true),calls)
                    assertEquals(choice,s.value.renderedParameters);assertEquals(768,s.value.rendered!!.width)
                }
                vm.cancel()
            }
        } finally {Dispatchers.resetMain()}
    }
    @Test fun firstPrintAndBrightnessMovesLeadButOnlyFinalValueRefines()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for(print in listOf(false,true)) {
                val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
                val calls=mutableListOf<Pair<EditorState,Boolean>>()
                vm.renderPreview={_,p,_,detail->
                    calls+=p to detail
                    if(!detail)delay(90)
                    Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                }
                val first=EditorState(brightness=.1f)
                fun setting(value:Float)=if(print)first.copy(printExposureEv=value) else first.copy(brightness=value)
                vm.parameters(first);advanceUntilIdle();calls.clear()
                val drag=vm.beginParameterDrag()
                vm.moveParameterDrag(drag,setting(.2f))
                advanceTimeBy(15);runCurrent();assertTrue(calls.isEmpty())
                advanceTimeBy(1);runCurrent();assertEquals(listOf(setting(.2f) to false),calls)
                for(i in 3..7)vm.moveParameterDrag(drag,setting(i/10f))
                vm.finishParameterDrag(drag,touchUp=true)
                advanceUntilIdle()
                assertEquals(listOf(setting(.2f) to false,setting(.7f) to false,setting(.7f) to true),calls)
                assertEquals(setting(.7f),s.value.renderedParameters)
                assertTrue(s.value.canExport)
                vm.cancel()
            }
        } finally {Dispatchers.resetMain()}
    }
    @Test fun upDuringQuickLinksBothActualDrawsWithoutAdoptingAnObsoleteMove()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            vm.renderPreview={_,_,_,detail->
                delay(if(detail)70 else 90)
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            val initial=EditorState(brightness=.1f)
            vm.parameters(initial);advanceUntilIdle()
            val frames=mutableListOf<dev.filmroom.diagnostics.PreviewTimingSnapshot>()
            vm.previewAdoptionSink={record->
                if(record.disposition==dev.filmroom.diagnostics.PreviewDisposition.ADOPTED) {
                    val timing=checkNotNull(record.context.timing)
                    timing.mark(dev.filmroom.diagnostics.PreviewTimingPoint.NEXT_DRAW)
                    frames+=checkNotNull(timing.snapshot(dev.filmroom.diagnostics.PreviewTimingTerminal.DRAW_CALLBACK))
                }
            }
            val drag=vm.beginParameterDrag()
            vm.moveParameterDrag(drag,initial.copy(brightness=.2f))
            advanceTimeBy(40)
            vm.finishParameterDrag(drag,touchUp=true)
            advanceUntilIdle()
            assertEquals(2,frames.size)
            for(frame in frames) {
                assertNotNull(frame.releaseToDrawMs)
                assertEquals(drag.slider.id,frame.slider?.gesture)
                assertEquals(1,frame.slider?.move)
                assertEquals(dev.filmroom.diagnostics.SliderFramePhase.RELEASE,frame.slider?.phase)
            }
            assertNull(frames.first().slider?.intervalMs)
            assertNotNull(frames.last().slider?.intervalMs)
            assertEquals(.2f,s.value.renderedParameters!!.brightness,0f)
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun stableFirstMistMoveStartsEarlyAndUpUsesTheInFlightQuick()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<Float,Boolean>>()
            vm.renderPreview={_,p,_,detail->
                calls+=p.diffusionStrength to detail
                if(!detail)delay(90)
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            val first=EditorState(diffusionFilter="black_pro_mist")
            vm.parameters(first);advanceUntilIdle();calls.clear()
            val drag=vm.beginParameterDrag()
            val latest=first.copy(diffusionStrength=1.18f)
            vm.moveParameterDrag(drag,latest)
            advanceTimeBy(15);runCurrent();assertTrue(calls.isEmpty())
            advanceTimeBy(1);runCurrent();assertEquals(listOf(1.18f to false),calls)
            advanceTimeBy(22);vm.finishParameterDrag(drag,touchUp=true)
            advanceTimeBy(68);runCurrent()
            assertEquals(listOf(1.18f to false,1.18f to true),calls)
            assertEquals(latest,s.value.renderedParameters);assertTrue(s.value.canExport)
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun overdueFirstMistSampleRunsImmediatelyAndReleaseRefinesItOnlyOnce()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<Float,Boolean>>()
            vm.renderPreview={_,p,_,detail->
                calls+=p.diffusionStrength to detail
                if(!detail)delay(70)
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            val first=EditorState(diffusionFilter="black_pro_mist")
            vm.parameters(first);advanceUntilIdle();calls.clear()
            val drag=vm.beginParameterDrag()
            val latest=first.copy(diffusionStrength=1.2f)
            vm.moveParameterDrag(drag,latest)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(22,java.util.concurrent.TimeUnit.MILLISECONDS)
            runCurrent() // dispatch after the 16ms window, with no further virtual time
            assertEquals(listOf(1.2f to false),calls)
            vm.finishParameterDrag(drag,touchUp=true)
            advanceTimeBy(70);runCurrent()
            assertEquals(listOf(1.2f to false,1.2f to true),calls)
            assertEquals(latest,s.value.renderedParameters);assertTrue(s.value.canExport)
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun delayedMainDoesNotChargeAnotherFullMistWindowOrReviveAnOldSource()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<Float,Boolean>>()
            vm.renderPreview={_,p,_,detail->
                calls+=p.diffusionStrength to detail
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            val first=EditorState(diffusionFilter="black_pro_mist")
            vm.parameters(first);advanceUntilIdle();calls.clear()
            val drag=vm.beginParameterDrag()
            vm.moveParameterDrag(drag,first.copy(diffusionStrength=.8f))
            org.robolectric.shadows.ShadowSystemClock.advanceBy(12,java.util.concurrent.TimeUnit.MILLISECONDS)
            advanceTimeBy(3);runCurrent();assertTrue(calls.isEmpty())
            advanceTimeBy(1);runCurrent();assertEquals(listOf(.8f to false),calls)
            vm.moveParameterDrag(drag,first.copy(diffusionStrength=1.2f))
            seed(s)
            vm.renderLoadedPhoto();advanceUntilIdle()
            assertEquals(listOf(.8f to false,.5f to false,.5f to true),calls)
            assertEquals(EditorState(),s.value.renderedParameters)
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun releaseAfterOvertakingAnEarlyMistQuickDrainsItAndSkipsTheNextTimer()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<Float,Boolean>>()
            var late:Bitmap?=null
            vm.renderPreview={_,p,_,detail->
                calls+=p.diffusionStrength to detail
                if(p.diffusionStrength==.8f)delay(90)
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                    .also{if(p.diffusionStrength==.8f)late=it}
            }
            val first=EditorState(diffusionFilter="black_pro_mist")
            vm.parameters(first);advanceUntilIdle();calls.clear()
            val drag=vm.beginParameterDrag()
            vm.moveParameterDrag(drag,first.copy(diffusionStrength=.8f));advanceTimeBy(32)
            vm.moveParameterDrag(drag,first.copy(diffusionStrength=1.2f))
            vm.moveParameterDrag(drag,first.copy(diffusionStrength=1.6f))
            vm.finishParameterDrag(drag,touchUp=true)
            advanceTimeBy(73);runCurrent()
            assertEquals(listOf(.8f to false),calls)
            assertEquals(first,s.value.renderedParameters);assertFalse(s.value.canExport)
            advanceTimeBy(1);runCurrent()
            assertTrue(checkNotNull(late).isRecycled)
            assertEquals(listOf(.8f to false,1.6f to false,1.6f to true),calls)
            assertEquals(first.copy(diffusionStrength=1.6f),s.value.renderedParameters);assertTrue(s.value.canExport)
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun movingOrInterruptedMistKeepsNormalDeadlineAndOnlyLatestQuick()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for(scenario in listOf("moving","interrupted","released","replaced","busyMain","delayedMove")){
                val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
                val calls=mutableListOf<Pair<Float,Boolean>>()
                vm.renderPreview={_,p,_,detail->
                    calls+=p.diffusionStrength to detail
                    Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                }
                val first=EditorState(diffusionFilter="black_pro_mist")
                vm.parameters(first);advanceUntilIdle();calls.clear()
                val drag=vm.beginParameterDrag()
                vm.moveParameterDrag(drag,first.copy(diffusionStrength=.8f))
                // A superseding MOVE at t=15ms must still use the original
                // 64ms deadline, even if Main did not start work until t=12.
                val dispatchDelay=if(scenario=="delayedMove")12L else 0L
                org.robolectric.shadows.ShadowSystemClock.advanceBy(dispatchDelay,java.util.concurrent.TimeUnit.MILLISECONDS)
                advanceTimeBy(15L-dispatchDelay)
                when(scenario){
                    "interrupted"->vm.finishParameterDrag(drag,touchUp=false)
                    "replaced"->vm.moveParameterDrag(vm.beginParameterDrag(),first.copy(diffusionStrength=1.2f))
                    else->vm.moveParameterDrag(drag,first.copy(diffusionStrength=1.2f))
                }
                advanceTimeBy(1)
                if(scenario=="busyMain"){
                    org.robolectric.shadows.ShadowSystemClock.advanceBy(80,java.util.concurrent.TimeUnit.MILLISECONDS)
                    advanceTimeBy(8);runCurrent()
                    assertEquals(listOf(1.2f to false),calls)
                    vm.cancel();continue
                }
                advanceTimeBy(20);runCurrent()
                assertTrue(calls.isEmpty())
                if(scenario=="released"){
                    vm.finishParameterDrag(drag,touchUp=true);runCurrent()
                    assertEquals(listOf(1.2f to false,1.2f to true),calls)
                }else{
                    advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS-37);runCurrent()
                    assertTrue(calls.isEmpty())
                    advanceTimeBy(1);runCurrent()
                    assertEquals(listOf((if(scenario=="interrupted").8f else 1.2f) to false),calls)
                }
                vm.cancel()
            }
        } finally {Dispatchers.resetMain()}
    }
    @Test fun liveDisabledIdlePrewarmStillRefinesFilmAndParameterChanges()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);s.value.original!!.recycle();s.value=s.value.copy(original=Bitmap.createBitmap(1536,1024,Bitmap.Config.ARGB_8888));vm.detailPreviewEdge={1536}
            vm.setPreviewForeground(true);vm.setPrewarmForeground(false)
            val calls=mutableListOf<Pair<EditorState,Boolean>>()
            vm.renderPreview={source,p,_,detail->
                if(detail)assertEquals(1536,maxOf(source.width,source.height))
                calls+=p to detail
                Bitmap.createBitmap(if(detail)1536 else 512,if(detail)1024 else 341,Bitmap.Config.ARGB_8888)}
            val first=EditorState(brightness=.1f)
            vm.parameters(first);advanceUntilIdle()
            assertEquals(listOf(false,true),calls.map{it.second})
            val oldState=s.value
            val oldSnapshot=dev.filmroom.effects.HomeMotionSnapshot.capture(oldState,dev.filmroom.effects.EffectKind.LIGHT_TABLE)
            val film=first.copy(filmStock="kodak_ektar_100")
            vm.parameters(film);advanceUntilIdle()
            val adjusted=film.copy(brightness=.4f)
            vm.parameters(adjusted);advanceUntilIdle()
            assertEquals(listOf(false,true,false,true,false,true),calls.map{it.second})
            assertEquals(listOf(first,first,film,film,adjusted,adjusted),calls.map{it.first})
            assertEquals(adjusted,s.value.renderedParameters);assertEquals(1536,s.value.rendered!!.width)
            assertTrue(dev.filmroom.effects.HomeMotionSnapshot.canRetain(oldState,s.value))
            assertFalse(dev.filmroom.effects.HomeMotionSnapshot.matches(oldState,s.value))
            dev.filmroom.effects.HomeMotionSnapshot.capture(s.value,dev.filmroom.effects.EffectKind.LIGHT_TABLE).use{fresh->
                assertEquals(1536,fresh.result.width);assertNotSame(oldSnapshot.result,fresh.result)
            }
            oldSnapshot.close();vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun livePrewarmDisabledDoesNotAdoptLateOldRefinement()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);s.value.original!!.recycle();s.value=s.value.copy(original=Bitmap.createBitmap(1536,1024,Bitmap.Config.ARGB_8888));vm.detailPreviewEdge={1536};vm.setPrewarmForeground(false)
            val calls=mutableListOf<Pair<Float,Boolean>>();var stale:Bitmap?=null;var active=0;var peak=0
            vm.cancelPreviewEngine={}
            vm.renderPreview={source,p,_,detail->
                if(detail)assertEquals(1536,maxOf(source.width,source.height))
                active++;peak=maxOf(peak,active);calls+=p.brightness to detail
                try {
                    if(detail && p.brightness==.1f)withContext(NonCancellable){delay(200)}
                    Bitmap.createBitmap(if(detail)1536 else 512,1,Bitmap.Config.ARGB_8888).also{if(detail && p.brightness==.1f)stale=it}
                }finally{active--}
            }
            vm.parameters(EditorState(brightness=.1f))
            advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+EditorViewModel.REFINEMENT_SETTLE_MS+1);runCurrent()
            assertEquals(listOf(.1f to false,.1f to true),calls)
            vm.parameters(EditorState(brightness=.7f));advanceUntilIdle()
            assertEquals(listOf(.1f to false,.1f to true,.7f to false,.7f to true),calls)
            assertEquals(1,peak);assertTrue(stale!!.isRecycled)
            assertEquals(.7f,s.value.renderedParameters!!.brightness,0f);assertEquals(1536,s.value.rendered!!.width)
            vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun livePreviewForegroundResumesWhileIdlePrewarmingRemainsDisabled()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);s.value.original!!.recycle();s.value=s.value.copy(original=Bitmap.createBitmap(1536,1024,Bitmap.Config.ARGB_8888));vm.detailPreviewEdge={1536};vm.setPrewarmForeground(false)
            val calls=mutableListOf<Boolean>()
            vm.renderPreview={source,_,_,detail->
                if(detail)assertEquals(1536,maxOf(source.width,source.height))
                calls+=detail;delay(100)
                Bitmap.createBitmap(if(detail)1536 else 512,1,Bitmap.Config.ARGB_8888)}
            vm.parameters(EditorState(brightness=.2f));advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+1);runCurrent()
            vm.setPreviewForeground(false);advanceUntilIdle()
            assertEquals(listOf(false),calls);assertEquals(512,s.value.rendered!!.width)
            // Resuming the visible Live cover must not need to re-enable speculative work.
            vm.setPreviewForeground(true);advanceUntilIdle()
            assertEquals(listOf(false,true),calls);assertEquals(1536,s.value.rendered!!.width)
            vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun interruptedSeekBarCommitsTheEditAndKeepsTheOrdinaryDeadlines()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Boolean>()
            vm.renderPreview={_,_,_,detail->
                calls+=detail
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            val drag=vm.beginParameterDrag()
            vm.moveParameterDrag(drag,EditorState(brightness=.4f));runCurrent()
            vm.finishParameterDrag(drag,touchUp=false)
            vm.finishParameterDrag(drag,touchUp=true)
            assertTrue(s.value.canUndo)
            advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS-1);runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(1);runCurrent()
            assertEquals(listOf(false),calls)
            advanceTimeBy(EditorViewModel.REFINEMENT_SETTLE_MS-1);runCurrent()
            assertEquals(listOf(false),calls)
            advanceTimeBy(1);runCurrent()
            assertEquals(listOf(false,true),calls)
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun releaseWhileDebouncingRunsOnlyLatestQuickThenRefinedWithoutAnotherTimer()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<Float,Boolean>>()
            vm.renderPreview={_,p,_,detail->
                calls+=p.printExposureEv to detail
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            val drag=vm.beginParameterDrag()
            vm.moveParameterDrag(drag,EditorState(printExposureEv=.2f))
            advanceTimeBy(10);runCurrent()
            vm.moveParameterDrag(drag,EditorState(printExposureEv=.6f))
            advanceTimeBy(10);runCurrent()
            assertTrue(calls.isEmpty())
            vm.finishParameterDrag(drag,touchUp=true);runCurrent()
            assertEquals(listOf(.6f to false,.6f to true),calls)
            assertEquals(768,s.value.rendered!!.width)
            assertTrue(s.value.canExport)
            vm.finishParameterDrag(drag,touchUp=true)
            vm.finishParameterDrag(vm.beginParameterDrag(),touchUp=true)
            advanceUntilIdle()
            assertEquals(2,calls.size)
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun releaseUsesAlreadyRunningOrCompletedQuickAndWaitsForStaleNativeWork()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for(scenario in listOf("running","complete","queued")) {
                val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
                val calls=mutableListOf<Pair<Float,Boolean>>()
                val gate=CompletableDeferred<Unit>()
                var first:Bitmap?=null
                var active=0
                vm.renderPreview={_,p,_,detail->
                    assertEquals(0,active++)
                    try {
                        calls+=p.brightness to detail
                        if(calls.size==1 && scenario!="complete")gate.await()
                        Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                            .also{if(first==null)first=it}
                    } finally {active--}
                }
                val drag=vm.beginParameterDrag()
                vm.moveParameterDrag(drag,EditorState(brightness=.2f))
                advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS);runCurrent()
                assertEquals(listOf(.2f to false),calls)
                if(scenario=="queued")vm.moveParameterDrag(drag,EditorState(brightness=.5f))
                vm.finishParameterDrag(drag,touchUp=true);runCurrent()
                if(scenario!="complete")assertEquals(1,calls.size)
                gate.complete(Unit);runCurrent()
                val expected=if(scenario=="queued")listOf(.2f to false,.5f to false,.5f to true)
                    else listOf(.2f to false,.2f to true)
                assertEquals(scenario,expected,calls)
                assertEquals(scenario=="queued",checkNotNull(first).isRecycled)
                assertTrue(s.value.canExport)
                assertEquals(768,s.value.rendered!!.width)
                vm.cancel()
            }
        } finally {Dispatchers.resetMain()}
    }
    @Test fun exactQuickWithBorderIsNotRecomposedOrRelabeledOnRelease()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gate=CompletableDeferred<Unit>()
        try {
            val (vm,s)=setup();seed(s);vm.detailPreviewEdge={192}
            val calls=mutableListOf<Boolean>()
            val raster=object:dev.filmroom.border.BorderRaster {
                override val stock="kodak_portra_400";override val version="release-fixture"
                override val railRatio=.2;override val endRatio=.03;override val residentBytes=12L;override val featherTotalAt3072=4.0
                override fun sample(snapshot:dev.filmroom.border.BorderSnapshot,x:Double,y:Double,rgb:FloatArray){rgb.fill(.25f)}
            }
            vm.borderProvider=object:dev.filmroom.border.BorderProvider {
                override fun snapshot(stock:String,width:Int,height:Int)=dev.filmroom.border.BorderSnapshot.create(stock,raster.version,width,height,.2,.03,4.0)
                override fun resolve(snapshot:dev.filmroom.border.BorderSnapshot)=raster
            }
            vm.renderPreview={_,_,_,detail->
                calls+=detail
                if(detail)gate.await()
                Bitmap.createBitmap(if(detail)192 else 96,if(detail)128 else 64,Bitmap.Config.ARGB_8888)
            }
            fun awaitFrame(width:Int) {
                repeat(500) {
                    advanceUntilIdle();runCurrent()
                    if(s.value.compositionSource?.width==width && !s.value.previewRefining)return
                    Thread.sleep(5)
                }
                error("No frame of width $width")
            }
            val drag=vm.beginParameterDrag()
            vm.moveParameterDrag(drag,EditorState(brightness=.2f,filmBorder=true,filmBorderStage=0))
            awaitFrame(96)
            val quick=s.value
            assertEquals(1,vm.exactBorderCompositionCalls)
            assertNotSame(quick.rendered,quick.compositionSource)
            assertEquals(dev.filmroom.diagnostics.PreviewFrameKind.QUICK,quick.renderedDiagnosticContext?.kind)
            vm.finishParameterDrag(drag,touchUp=true);runCurrent()
            assertEquals(listOf(false,true),calls)
            assertSame(quick.rendered,s.value.rendered)
            assertSame(quick.renderedDiagnosticContext,s.value.renderedDiagnosticContext)
            assertEquals(1,vm.exactBorderCompositionCalls)
            gate.complete(Unit);awaitFrame(192)
            assertEquals(2,vm.exactBorderCompositionCalls)
            assertTrue(s.value.canExport)
            vm.cancel()
        } finally {gate.complete(Unit);Dispatchers.resetMain()}
    }
    @Test fun presentationEditAfterReleaseMustCatchUpBeforeRefining()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gate=CompletableDeferred<Unit>()
        try {
            val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<EditorState,Boolean>>()
            vm.renderPreview={_,p,_,detail->
                calls+=p to detail
                if(detail)gate.await()
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            val drag=vm.beginParameterDrag()
            val quick=EditorState(brightness=.3f)
            vm.moveParameterDrag(drag,quick);advanceUntilIdle()
            vm.finishParameterDrag(drag,touchUp=true)
            val latest=quick.copy(negativeWhiteHoles=!quick.negativeWhiteHoles)
            vm.parameters(latest);runCurrent()
            assertEquals(listOf(quick to false,latest to true),calls)
            assertEquals(latest,s.value.renderedParameters)
            assertEquals(dev.filmroom.diagnostics.PreviewFrameKind.CACHED,s.value.renderedDiagnosticContext?.kind)
            gate.complete(Unit);advanceUntilIdle()
            assertEquals(latest,s.value.renderedParameters)
            assertEquals(768,s.value.rendered!!.width)
            vm.cancel()
        } finally {gate.complete(Unit);Dispatchers.resetMain()}
    }
    @Test fun oldSliderReleaseCannotCommitOrRemoveTheNextSlidersDebounce()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<Float,Boolean>>()
            vm.renderPreview={_,p,_,detail->
                calls+=p.brightness to detail
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            val first=vm.beginParameterDrag()
            vm.moveParameterDrag(first,EditorState(brightness=.1f));advanceTimeBy(10);runCurrent()
            vm.finishParameterDrag(first,touchUp=true)
            val second=vm.beginParameterDrag()
            vm.moveParameterDrag(second,EditorState(brightness=.5f))
            vm.moveParameterDrag(first,EditorState(brightness=.9f))
            vm.finishParameterDrag(first,touchUp=true)
            advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS-1);runCurrent()
            assertTrue(calls.isEmpty())
            advanceTimeBy(1);runCurrent()
            assertEquals(listOf(.5f to false),calls)
            val third=vm.beginParameterDrag()
            vm.moveParameterDrag(third,EditorState(brightness=.7f))
            vm.finishParameterDrag(second,touchUp=true);advanceUntilIdle()
            assertEquals(listOf(.5f to false,.7f to false),calls)
            vm.finishParameterDrag(third,touchUp=true);runCurrent()
            assertEquals(listOf(.5f to false,.7f to false,.7f to true),calls)
            assertEquals(.7f,s.value.parameters.brightness,0f)
            vm.cancel()
        } finally {Dispatchers.resetMain()}
    }
    @Test fun releaseCannotRefineInBackgroundAndCancelCannotRearmIt()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Boolean>()
            vm.renderPreview={_,_,_,detail->
                calls+=detail
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            vm.setPreviewForeground(false)
            val drag=vm.beginParameterDrag()
            vm.moveParameterDrag(drag,EditorState(brightness=.4f));vm.finishParameterDrag(drag,touchUp=true)
            advanceUntilIdle()
            assertEquals(listOf(false),calls)
            assertTrue(s.value.canExport)
            vm.setPreviewForeground(true);runCurrent()
            assertEquals(listOf(false,true),calls)
            val cancelled=vm.beginParameterDrag()
            vm.moveParameterDrag(cancelled,EditorState(brightness=.8f));runCurrent()
            vm.cancel();vm.finishParameterDrag(cancelled,touchUp=true);advanceUntilIdle()
            assertEquals(listOf(false,true),calls)
        } finally {Dispatchers.resetMain()}
    }
    @Test fun continuousInputKeepsFirstDeadlineAndOnlyLatestEntersScience()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);val calls=mutableListOf<Float>()
            vm.renderPreview={_,p,_,_->calls+=p.brightness;Bitmap.createBitmap(512,1,Bitmap.Config.ARGB_8888)}
            vm.parameters(EditorState(brightness=.1f),commit=false);runCurrent()
            repeat(5){advanceTimeBy(10);vm.parameters(EditorState(brightness=.2f+it*.1f),commit=false);runCurrent()}
            assertTrue(calls.isEmpty())
            advanceTimeBy(15);runCurrent()
            assertEquals(1,calls.size);assertEquals(.6f,calls.single(),.0001f)
            assertEquals(s.value.parameters,s.value.renderedParameters);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun queuedMovePaysOnlyTheRemainingDebounceAndCannotBorrowFromFutureTime() {
        assertEquals(64L,EditorViewModel.moveDelay(80L,79L))
        assertEquals(64L,EditorViewModel.moveDelay(80L,80L))
        assertEquals(24L,EditorViewModel.moveDelay(80L,120L))
        assertEquals(0L,EditorViewModel.moveDelay(80L,144L))
        assertEquals(0L,EditorViewModel.moveDelay(80L,1200L))
    }
    @Test fun sustainedDragMakesProgressWithoutRefiningIntermediateStates()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);val starts=mutableListOf<Long>();val details=mutableListOf<Boolean>()
            vm.renderPreview={_,_,_,detail->starts+=testScheduler.currentTime;details+=detail;delay(20);Bitmap.createBitmap(512,1,Bitmap.Config.ARGB_8888)}
            repeat(40){vm.parameters(EditorState(brightness=it*.01f),commit=false);advanceTimeBy(10);runCurrent()}
            assertTrue("Continuous input must not postpone all native starts until pointer-up",starts.size>=3)
            assertTrue(starts.zipWithNext().all{(a,b)->b-a>=EditorViewModel.SCIENCE_DEBOUNCE_MS})
            assertTrue(details.none{it});advanceUntilIdle()
            assertEquals(s.value.parameters,s.value.renderedParameters);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun slowQuickFramesReachTheEditorWhilePrintExposureIsStillMoving()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for(cost in listOf(20L,100L)) {
                val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
                val frames=mutableMapOf<Bitmap,EditorState>()
                val refined=mutableListOf<EditorState>()
                val seen=mutableListOf<EditorState>()
                val first=EditorState(printExposureEv=-1.6f)
                var active=0
                vm.renderPreview={_,p,_,detail->
                    assertEquals(0,active++)
                    try {
                        if(detail)refined+=p
                        delay(cost)
                        Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888).also{frames[it]=p}
                    } finally { active-- }
                }
                vm.parameters(first);advanceUntilIdle()
                val initial=s.value.rendered
                assertNotNull(initial)
                refined.clear()
                repeat(60){i->
                    val wanted=first.copy(printExposureEv=-4f+8f*(61+i)/200)
                    vm.parameters(wanted,commit=false)
                    advanceTimeBy(16);runCurrent()
                    val state=s.value
                    assertEquals(wanted,state.parameters)
                    val shown=checkNotNull(state.rendered)
                    if(shown!==initial) {
                        val actual=frames.getValue(shown)
                        assertEquals(actual,state.renderedParameters)
                        assertFalse(shown.isRecycled)
                        if(seen.lastOrNull()!=actual)seen+=actual
                        if(actual!=wanted) {
                            assertTrue(state.updating)
                            assertFalse(state.canExport)
                            assertNull(vm.filmPickerFrame(state))
                        }
                    }
                }
                assertTrue("Frame time $cost ms, visible edits: $seen",seen.size>=2)
                assertTrue(seen.zipWithNext().all{(a,b)->a.printExposureEv<b.printExposureEv})
                assertTrue(refined.isEmpty())
                val final=s.value.parameters
                vm.parameters(final,true);advanceUntilIdle()
                assertEquals(listOf(final),refined)
                assertEquals(final,s.value.renderedParameters)
                assertEquals(final,frames[s.value.rendered])
                assertTrue(s.value.canExport)
                vm.cancel()
            }
        }finally{Dispatchers.resetMain()}
    }
    @Test fun draggingBackToTheVisibleValueKeepsThePreciseFrame()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val a=EditorState(brightness=.2f)
            var late:Bitmap?=null
            var calls=0
            vm.renderPreview={_,p,_,detail->
                calls++
                if(p!=a)delay(100)
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                    .also{if(p!=a)late=it}
            }
            vm.parameters(a);advanceUntilIdle()
            val precise=checkNotNull(s.value.rendered)
            vm.parameters(a.copy(brightness=.4f),false)
            advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+1);runCurrent()
            vm.parameters(a,false)
            advanceUntilIdle()
            assertTrue(checkNotNull(late).isRecycled)
            assertSame(precise,s.value.rendered)
            vm.parameters(a,true);advanceUntilIdle()
            assertEquals(3,calls)
            assertSame(precise,s.value.rendered)
            assertTrue(s.value.canExport)
            vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun tappingAnotherSliderCanCommitAnInterruptedDrag()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val a=EditorState(brightness=.2f)
            val calls=mutableListOf<Boolean>()
            vm.renderPreview={_,_,_,detail->
                calls+=detail
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
            }
            vm.parameters(a,false);advanceUntilIdle()
            vm.beginParameterDrag()
            vm.parameters(a,true);advanceUntilIdle()
            assertEquals(listOf(false,true),calls)
            assertTrue(s.value.canExport)
            vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun anotherSliderOrCommitEndsTheOldDragEvenWhenTheValueReturns()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for(newSlider in listOf(false,true)) {
                val (vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
                val a=EditorState(brightness=.2f)
                val b=a.copy(brightness=.4f)
                val final=if(newSlider)b.copy(printExposureEv=1f) else a
                var late:Bitmap?=null
                vm.renderPreview={_,_,_,detail->
                    if(late==null)delay(100)
                    Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                        .also{if(late==null)late=it}
                }
                vm.beginParameterDrag()
                vm.parameters(a,false)
                advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+1);runCurrent()
                vm.parameters(b,false)
                if(newSlider)vm.beginParameterDrag()
                vm.parameters(final,false)
                if(!newSlider)vm.parameters(final,true)
                advanceTimeBy(100);runCurrent()
                assertTrue(checkNotNull(late).isRecycled)
                assertNull(s.value.rendered)
                if(newSlider)vm.parameters(final,true)
                advanceUntilIdle()
                assertEquals(final,s.value.renderedParameters)
                assertEquals(768,s.value.rendered!!.width)
                assertTrue(s.value.canExport)
                vm.cancel()
            }
        }finally{Dispatchers.resetMain()}
    }
    @Test fun queuedEditCannotBorrowTheNextSlidersGestureWhileDraining()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val a=EditorState(brightness=.2f)
            val b=a.copy(brightness=.4f)
            val c=b.copy(printExposureEv=1f)
            val started=mutableListOf<EditorState>()
            var queuedFrame:Bitmap?=null
            vm.renderPreview={_,p,_,detail->
                started+=p
                delay(100)
                Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888)
                    .also{if(p==b)queuedFrame=it}
            }
            vm.parameters(a,false)
            advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+1);runCurrent()
            vm.parameters(b,false)
            vm.beginParameterDrag() // Second DOWN before the first slider's queued edit starts.
            advanceTimeBy(100+EditorViewModel.SCIENCE_DEBOUNCE_MS);runCurrent()
            assertEquals(listOf(a,b),started)
            vm.parameters(c,false)
            advanceTimeBy(100);runCurrent()
            assertTrue(checkNotNull(queuedFrame).isRecycled)
            assertNull(s.value.rendered)
            vm.parameters(c,true);advanceUntilIdle()
            assertEquals(c,s.value.renderedParameters)
            assertEquals(768,s.value.rendered!!.width)
            assertTrue(s.value.canExport)
            vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun slowFlightIsNotCancelledAndMailboxRetainsOnlyLatest()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);val calls=mutableListOf<Pair<Float,Boolean>>()
            var active=0;var peak=0;var cancelled=0;var old:Bitmap?=null
            vm.cancelPreviewEngine={cancelled++};vm.detailPreviewEdge={768}
            vm.renderPreview={_,p,_,detail->
                calls+=p.brightness to detail;active++;peak=maxOf(peak,active)
                try {delay(200);Bitmap.createBitmap(if(detail)768 else 512,1,Bitmap.Config.ARGB_8888).also{if(p.brightness==.1f)old=it}}
                finally {active--}
            }
            vm.parameters(EditorState(brightness=.1f),commit=false);advanceTimeBy(65);runCurrent()
            val before=cancelled
            repeat(8){vm.parameters(EditorState(brightness=.2f+it*.05f),commit=false);advanceTimeBy(10);runCurrent()}
            val latest=EditorState(brightness=.9f);vm.parameters(latest,commit=true)
            assertEquals(before,cancelled);assertNull(s.value.rendered)
            advanceUntilIdle()
            assertEquals(listOf(.1f to false,.9f to false,.9f to true),calls)
            assertEquals(1,peak);assertTrue(old!!.isRecycled);assertEquals(latest,s.value.renderedParameters)
            assertEquals(768,s.value.rendered!!.width);assertFalse(s.value.previewRefining);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun newScienceCancelsOnlyRefinementAndWaitsForLateReleaseBeforeLatestQuick()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Pair<Float,Boolean>>()
            var active=0;var peak=0;var cancels=0;var stale:Bitmap?=null
            vm.cancelPreviewEngine={cancels++}
            vm.renderPreview={_,p,_,detail->
                active++;peak=maxOf(peak,active);calls+=p.brightness to detail
                try {
                    if(detail)withContext(NonCancellable){delay(200)}
                    Bitmap.createBitmap(if(detail)1536 else 512,1,Bitmap.Config.ARGB_8888).also{if(detail)stale=it}
                }finally{active--}
            }
            vm.parameters(EditorState(brightness=.1f));advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+EditorViewModel.REFINEMENT_SETTLE_MS+1);runCurrent()
            assertEquals(listOf(.1f to false,.1f to true),calls)
            val previous=checkNotNull(s.value.rendered);assertEquals(512,previous.width)
            val before=cancels
            repeat(5){vm.parameters(EditorState(brightness=.2f+it*.1f),commit=false);advanceTimeBy(10);runCurrent()}
            assertEquals(before+1,cancels);assertSame(previous,s.value.rendered);assertFalse(previous.isRecycled)
            assertEquals(2,calls.size) // No overlap while cancelled native work still owns resources.
            advanceUntilIdle()
            assertEquals(1,peak);assertEquals(listOf(.1f to false,.1f to true,.6f to false),calls)
            assertTrue(stale!!.isRecycled);assertEquals(.6f,s.value.renderedParameters!!.brightness,.0001f)
            assertEquals(512,s.value.rendered!!.width);assertFalse(s.value.previewRefining);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }

    @Test fun closingWhilePreemptedRefinementDrainsCannotRestartQueuedQuick()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Boolean>();var stale:Bitmap?=null
            vm.cancelPreviewEngine={}
            vm.renderPreview={_,_,_,detail->calls+=detail
                if(detail)withContext(NonCancellable){delay(200)}
                Bitmap.createBitmap(if(detail)1536 else 512,1,Bitmap.Config.ARGB_8888).also{if(detail)stale=it}
            }
            vm.parameters(EditorState(brightness=.1f));advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+EditorViewModel.REFINEMENT_SETTLE_MS+1);runCurrent()
            vm.parameters(EditorState(brightness=.2f),commit=false);runCurrent()
            EditorViewModel::class.java.getDeclaredMethod("onCleared").apply{isAccessible=true}.invoke(vm)
            advanceUntilIdle();assertEquals(listOf(false,true),calls);assertTrue(stale!!.isRecycled)
            vm.retry();advanceUntilIdle();assertEquals(2,calls.size)
        }finally{Dispatchers.resetMain()}
    }

    @Test fun sameSciencePresentationDoesNotCancelRefinement()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Boolean>();var cancels=0
            vm.cancelPreviewEngine={cancels++}
            vm.renderPreview={_,_,_,detail->calls+=detail;if(detail)delay(200)
                Bitmap.createBitmap(if(detail)1536 else 512,1,Bitmap.Config.ARGB_8888)}
            val original=EditorState(brightness=.1f)
            vm.parameters(original);advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+EditorViewModel.REFINEMENT_SETTLE_MS+1);runCurrent()
            val before=cancels
            vm.parameters(original);vm.parameters(original.copy(negativeWhiteHoles=true))
            advanceUntilIdle()
            assertEquals(before,cancels);assertEquals(listOf(false,true),calls)
            assertEquals(1536,s.value.rendered!!.width);assertTrue(s.value.renderedParameters!!.negativeWhiteHoles);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }

    @Test fun expandedPickerAllowsQuickButDefersOnlyTheLatestRefinementUntilVisible()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val (vm, s) = setup()
            seed(s)
            vm.detailPreviewEdge = { 768 }
            val calls = mutableListOf<Pair<Float,Boolean>>()
            vm.renderPreview = { _, p, _, detail ->
                calls += p.printExposureEv to detail
                delay(100)
                Bitmap.createBitmap(if (detail) 768 else 512, 1, Bitmap.Config.ARGB_8888)
            }
            val edited = EditorState(printExposureEv = 1f)
            vm.parameters(edited)
            advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS + 1)
            runCurrent()
            vm.filmPickerExpanded = true
            advanceUntilIdle()
            assertEquals(listOf(1f to false), calls)
            assertTrue(s.value.canExport)
            assertSame(s.value.rendered, vm.filmPickerFrame(s.value))
            vm.setPreviewForeground(false)
            vm.setPreviewForeground(true)
            vm.setPrewarmForeground(false)
            advanceUntilIdle()
            assertEquals(1, calls.size)
            vm.parameters(edited.copy(printExposureEv = -1f))
            assertNull(vm.filmPickerFrame(s.value))
            advanceUntilIdle()
            assertEquals(listOf(1f to false, -1f to false), calls)
            vm.setPreviewForeground(false)
            vm.filmPickerExpanded = false
            advanceUntilIdle()
            assertEquals(2, calls.size)
            vm.setPreviewForeground(true)
            advanceUntilIdle()
            assertEquals(listOf(1f to false, -1f to false, -1f to true), calls)
            assertEquals(768, s.value.rendered!!.width)
            vm.cancel()
        } finally { Dispatchers.resetMain() }
    }

    @Test fun pickerInterruptsRefinementAndNeverReusesPresentationOrOldSourcePixels()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val (vm, s) = setup()
            seed(s)
            vm.detailPreviewEdge = { 768 }
            var refinements = 0
            vm.renderPreview = { _, _, _, detail ->
                if (detail && ++refinements == 1) awaitCancellation()
                Bitmap.createBitmap(if (detail) 768 else 512, 1, Bitmap.Config.ARGB_8888)
            }
            vm.parameters(EditorState(printExposureEv = .5f))
            advanceUntilIdle()
            assertEquals(1, refinements)
            vm.filmPickerExpanded = true
            advanceUntilIdle()
            val quick = s.value
            assertFalse(quick.previewRefining)
            assertTrue(quick.pickerFrameCropped)
            assertSame(quick.rendered, vm.filmPickerFrame(quick))
            val sameFile = PhotoSource(File("unused"), "test", "image/jpeg", 6000, 4000, 0)
            assertNull(vm.filmPickerFrame(quick.copy(photo = sameFile)))
            val overlay = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
            fun presented(p: EditorState) = quick.copy(parameters = p, renderedParameters = p, rendered = overlay)
            val dated = presented(quick.parameters.copy(imprint = quick.parameters.imprint.copy(dateEnabled = true)))
            assertFalse(dated.pickerFrameCropped)
            assertSame(quick.compositionSource, vm.filmPickerFrame(dated))
            val border = quick.parameters.copy(filmBorder = true, filmBorderStage = 0)
            assertSame(quick.compositionSource, vm.filmPickerFrame(presented(border)))
            assertNull(vm.filmPickerFrame(presented(border.copy(filmBorderStage = 1))))
            vm.filmPickerExpanded = false
            advanceUntilIdle()
            assertEquals(2, refinements)
            assertSame(s.value.rendered, vm.filmPickerFrame(s.value))
            assertNull(vm.filmPickerFrame(quick))
            vm.cancel()
        } finally { Dispatchers.resetMain() }
    }

    @Test fun backgroundRetiresRefinementAndForegroundResumesOnlyAfterRelease()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Boolean>();var stale:Bitmap?=null;var active=0;var peak=0
            vm.cancelPreviewEngine={}
            vm.renderPreview={_,_,_,detail->calls+=detail;active++;peak=maxOf(peak,active)
                try {
                    if(detail && calls.size==2)withContext(NonCancellable){delay(200)}
                    Bitmap.createBitmap(if(detail)1536 else 512,1,Bitmap.Config.ARGB_8888).also{if(calls.size==2)stale=it}
                }finally{active--}}
            vm.parameters(EditorState(brightness=.1f));advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+EditorViewModel.REFINEMENT_SETTLE_MS+1);runCurrent()
            val previous=s.value.rendered
            vm.processingScreenLeft();advanceTimeBy(20);runCurrent()
            assertSame(previous,s.value.rendered);assertEquals(listOf(false,true),calls)
            // Returning before the cancelled JNI call drains must not overlap it.
            vm.setPreviewForeground(true);runCurrent();assertEquals(2,calls.size)
            advanceUntilIdle()
            assertTrue(stale!!.isRecycled);assertEquals(1,peak);assertEquals(listOf(false,true,true),calls)
            assertEquals(1536,s.value.rendered!!.width);assertFalse(s.value.previewRefining);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }

    @Test fun backgroundAllowsQuickToFinishButDefersRefinementUntilForeground()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);vm.detailPreviewEdge={768}
            val calls=mutableListOf<Boolean>();var cancels=0
            vm.cancelPreviewEngine={cancels++}
            vm.renderPreview={_,_,_,detail->calls+=detail;delay(200)
                Bitmap.createBitmap(if(detail)1536 else 512,1,Bitmap.Config.ARGB_8888)}
            vm.parameters(EditorState(brightness=.1f));advanceTimeBy(EditorViewModel.SCIENCE_DEBOUNCE_MS+1);runCurrent()
            val before=cancels;vm.processingScreenLeft();advanceUntilIdle()
            assertEquals(before,cancels);assertEquals(listOf(false),calls);assertEquals(512,s.value.rendered!!.width)
            assertFalse(s.value.previewRefining);assertTrue(s.value.canExport)
            vm.setPreviewForeground(true);advanceUntilIdle()
            assertEquals(listOf(false,true),calls);assertEquals(1536,s.value.rendered!!.width);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }

    @Test fun failedObsoleteFlightStillDrainsLatest()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);val calls=mutableListOf<Float>()
            vm.renderPreview={_,p,_,_->calls+=p.brightness;delay(100);if(p.brightness==.1f)error("old failure");Bitmap.createBitmap(512,1,Bitmap.Config.ARGB_8888)}
            vm.parameters(EditorState(brightness=.1f),commit=false);advanceTimeBy(65);runCurrent()
            vm.parameters(EditorState(brightness=.7f),commit=false);advanceUntilIdle()
            assertEquals(listOf(.1f,.7f),calls);assertEquals(.7f,s.value.renderedParameters!!.brightness,0f)
            assertNull(s.value.message);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun cancelDropsMailboxAndRecyclesLateFrame()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);var calls=0;var stale:Bitmap?=null;var cancels=0
            vm.cancelPreviewEngine={cancels++}
            vm.renderPreview={_,_,_,_->calls++;withContext(NonCancellable){delay(200)};Bitmap.createBitmap(512,1,Bitmap.Config.ARGB_8888).also{stale=it}}
            vm.parameters(EditorState(brightness=.1f),commit=false);advanceTimeBy(65);runCurrent()
            vm.parameters(EditorState(brightness=.7f),commit=false);val before=cancels;vm.cancel();advanceUntilIdle()
            assertEquals(before+1,cancels);assertEquals(1,calls);assertTrue(stale!!.isRecycled);assertNull(s.value.rendered)
            assertFalse(s.value.updating)
            assertFalse(s.value.previewRefining)
        }finally{Dispatchers.resetMain()}
    }
    @Test fun replacingSourceNeverDrainsOldMailbox()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);var calls=0;var stale:Bitmap?=null
            vm.renderPreview={_,_,_,_->calls++;delay(200);Bitmap.createBitmap(512,1,Bitmap.Config.ARGB_8888).also{stale=it}}
            vm.parameters(EditorState(brightness=.1f),commit=false);advanceTimeBy(65);runCurrent()
            vm.parameters(EditorState(brightness=.7f),commit=false);seed(s);advanceUntilIdle()
            assertEquals(1,calls);assertTrue(stale!!.isRecycled);assertNull(s.value.rendered);vm.cancel()
        }finally{Dispatchers.resetMain()}
    }
    @Test fun clearingOwnerCancelsAndCannotResurrectMailbox()=runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val(vm,s)=setup();seed(s);var calls=0;var stale:Bitmap?=null
            vm.renderPreview={_,_,_,_->calls++;withContext(NonCancellable){delay(200)};Bitmap.createBitmap(512,1,Bitmap.Config.ARGB_8888).also{stale=it}}
            val drag=vm.beginParameterDrag()
            vm.moveParameterDrag(drag,EditorState(brightness=.1f));advanceTimeBy(65);runCurrent()
            vm.moveParameterDrag(drag,EditorState(brightness=.7f))
            EditorViewModel::class.java.getDeclaredMethod("onCleared").apply{isAccessible=true}.invoke(vm)
            vm.moveParameterDrag(drag,EditorState(brightness=.8f));vm.finishParameterDrag(drag,touchUp=true)
            assertEquals(.7f,s.value.parameters.brightness,0f)
            advanceUntilIdle();assertEquals(1,calls);assertTrue(stale!!.isRecycled);assertNull(s.value.rendered)
            vm.retry();advanceUntilIdle();assertEquals(1,calls)
        }finally{Dispatchers.resetMain()}
    }

}
