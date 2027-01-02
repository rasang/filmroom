package dev.filmroom.roi

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import dev.filmroom.engine.EngineException
import dev.filmroom.engine.EngineFailure
import dev.filmroom.engine.ZoomPlanProbe
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
class ZoomFrameControllerHostTest {
    private class Provider : ZoomFrameProvider {
        var sample:dev.filmroom.diagnostics.DetailMemorySample?=null
        override suspend fun maximumZoomSample()=sample
        val calls=mutableListOf<Int>()
        val automaticCalls=mutableListOf<Int>()
        val results=mutableListOf<Bitmap>()
        var gate:CompletableDeferred<Unit>?=null
        var prepare:suspend (PhotoSource,String)->Unit={_,_->}
        var sourceReady=true
        override fun zoomSourceReady(photo:PhotoSource,revision:String)=sourceReady
        override suspend fun prepareSource(photo:PhotoSource,revision:String)=prepare(photo,revision)
        var failEdge:Int?=null
        var failure:Exception?=null
        var retirements=0
        var retire:suspend ()->Unit={}
        var busyAttempts=0
        var cancelled=0
        var trims=0
        @Volatile var closed=false
        override suspend fun render(photo:PhotoSource,parameters:EditorState,baseBitmap:Bitmap,edge:Int,automatic:Boolean):Bitmap {
            calls+=edge
            if(automatic)automaticCalls+=edge
            if(busyAttempts>0){busyAttempts--;throw dev.filmroom.engine.ZoomWorkBusy()}
            gate?.let{withContext(NonCancellable){it.await()}}
            if(edge==failEdge)throw (failure ?: IllegalStateException("budget"))
            val size=dev.filmroom.io.PhotoLimits.fit(photo.originalWidth,photo.originalHeight,edge)
            return Bitmap.createBitmap(size.width,size.height,Bitmap.Config.ARGB_8888).also{results+=it}
        }
        override fun cancel(){cancelled++}
        override fun trimCaches(){trims++}
        override suspend fun retireForOriginalDetail(){retirements++;retire()}
        override fun close(){closed=true}
    }
    private class Fixture(timeout:Long=8_000,width:Int=4000,height:Int=3000,baseWidth:Int=64,direct:Boolean=false) {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val provider=Provider()
        val base=Bitmap.createBitmap(baseWidth,(baseWidth*height+width/2)/width,Bitmap.Config.ARGB_8888)
        val photo=PhotoSource(File("zoom"),"zoom","image/jpeg",width,height,0)
        val params=EditorState(filmBorder=true,filmBorderStage=1,useGpu=true)
        var leases=0
        var pressure:(()->Unit)?=null
        var changed:()->Unit={}
        val observations=mutableListOf<dev.filmroom.diagnostics.DetailTimingSnapshot>()
        val controller=ZoomFrameController(provider,scope,{changed()},retain={_,callback->leases++;pressure=callback;AutoCloseable{leases--}},settleMillis=250,refinementTimeoutMillis=timeout,directViewport={_,_,_->direct},recordFrame=observations::add)
        fun bind(eligible:Boolean=true,exporting:Boolean=false)=controller.bind(photo,params,base,eligible,exporting=exporting)
        fun close(){controller.close();scope.cancel();base.recycle()}
    }
    private fun pump(ms:Long=300){shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))}
    private fun await(test:()->Boolean){repeat(500){pump(10);if(test())return;Thread.sleep(1)};error("Timed out")}
    private fun linear()=PhotoSource(File("zoom"),"zoom","image/dng",4000,3000,0,linearFile=File("zoom.linear"))
    @Test fun settledDeepPinchYieldsRunningTierOnlyAfterNativeDrainAndKeepsAnyPaidUnderlay() {
        for(edge in listOf(2048,3072)) {
            val f=Fixture(baseWidth=1536,direct=true)
            val gate=CompletableDeferred<Unit>()
            try {
                if(edge==2048)f.provider.gate=gate
                f.controller.bind(f.photo,f.params.copy(filmBorder=false),f.base,true,viewportZoom=if(edge==2048)1.5 else 2.5)
                pump(255)
                if(edge==3072){f.provider.gate=gate;pump(30)}
                assertEquals(edge,f.provider.calls.last())
                val shown=f.controller.bitmap
                assertEquals(edge==3072,shown!=null)
                f.controller.viewport(4.0,true)
                assertEquals(0,f.provider.cancelled)
                f.controller.viewport(4.0,false)
                pump(500)
                assertEquals(1,f.provider.cancelled)
                assertEquals(0,f.provider.retirements)
                assertSame(shown,f.controller.bitmap)
                assertTrue(f.controller.ownsDetail)
                assertFalse(f.controller.allowNativeDetail)
                assertNull(f.controller.originalBase)
                gate.complete(Unit)
                await{f.controller.originalBase===f.base}
                assertEquals(1,f.provider.retirements)
                assertSame(shown,f.controller.bitmap)
                assertFalse(shown?.isRecycled==true)
                assertEquals(if(edge==3072)1 else 0,f.leases)
                assertEquals(edge,f.provider.calls.last())
            } finally {gate.complete(Unit);f.close()}
        }
    }
    @Test fun wholeFramePublicationAndCanvasDrawAreSeparateAndStaleOwnersNeverComplete() {
        val f=Fixture(baseWidth=1536)
        try {
            f.bind()
            f.controller.viewport(1.5)
            pump(260)
            val first=checkNotNull(f.controller.bitmap)
            assertTrue(f.observations.isEmpty())
            f.controller.onFrameDrawn(f.base)
            assertTrue(f.observations.isEmpty())
            f.controller.viewport(2.25)
            pump(270)
            val second=checkNotNull(f.controller.bitmap)
            assertNotSame(first,second)
            assertEquals("RETIRED",f.observations.single().terminal.name)
            f.controller.onFrameDrawn(first)
            assertEquals(1,f.observations.size)
            pump(8)
            f.controller.onFrameDrawn(second)
            f.controller.onFrameDrawn(second)
            assertEquals(2,f.observations.size)
            val event=f.observations.last()
            assertEquals("WHOLE_FRAME",event.kind.name)
            assertEquals("DRAW_CALLBACK",event.terminal.name)
            assertEquals(3072,event.width)
            val times=event.fields()
            assertTrue((times["detailTimingFIRST_DRAW"] as Long) > (times["detailTimingADOPTED"] as Long))
            assertEquals(event,dev.filmroom.diagnostics.DetailTimingSnapshot.parse(times.mapValues{it.value.toString()}))
        } finally { f.close() }
    }

    @Test fun hiddenWholeFrameCannotChargeIdleTimeToASubsequentWarmDraw() {
        for(picker in listOf(false,true)) {
            val f=Fixture(baseWidth=1536)
            try {
                f.bind()
                f.controller.viewport(1.5)
                pump(260)
                val frame=checkNotNull(f.controller.bitmap)
                if(picker)f.controller.setPickerCovered(true) else f.controller.setParameterEditing(true)
                pump(1000)
                if(picker)f.controller.setPickerCovered(false) else f.controller.setParameterEditing(false)
                f.controller.onFrameDrawn(frame)
                assertEquals("STALE",f.observations.single().terminal.name)
                assertSame(frame,f.controller.bitmap)
            } finally { f.close() }
        }
    }

    @Test fun onlyOneGestureQuietPeriodIsChargedAcrossBothTiers() {
        val f=Fixture(baseWidth=1536)
        try {
            f.bind()
            f.controller.viewport(2.5,true)
            pump(800)
            f.controller.viewport(2.5,false)
            pump(249);assertTrue(f.provider.calls.isEmpty())
            pump(1);assertEquals(listOf(2048),f.provider.calls)
            pump(20);assertEquals(listOf(2048,3072),f.provider.calls)
            assertEquals(3072,f.controller.bitmap?.width)
        }finally{f.close()}
    }
    @Test fun repeatedExpensiveInterruptionsWaitForIdleThenRecoverWithoutReplacingThePaidTier() {
        val f=Fixture(baseWidth=1536,timeout=1_000)
        try {
            f.controller.bind(linear(),f.params.copy(filmBorder=false),f.base,true,viewportZoom=1.5)
            pump(260)
            val paid=checkNotNull(f.controller.bitmap)
            assertEquals(2048,paid.width)
            repeat(2) { index->
                val gate=CompletableDeferred<Unit>()
                f.provider.gate=gate
                f.controller.viewport(2.4)
                pump(810)
                assertEquals(index+2,f.provider.calls.size)
                assertTrue(f.controller.loading)
                f.controller.viewport(1.6,true)
                assertEquals(index+1,f.provider.cancelled)
                gate.complete(Unit)
                f.provider.gate=null
                f.controller.viewport(1.6)
                pump(30)
                assertSame(paid,f.controller.bitmap)
                assertFalse(f.controller.failed)
            }
            f.controller.viewport(2.4)
            pump(350)
            assertFalse(f.controller.loading)
            assertSame(paid,f.controller.bitmap)
            // One more pan cancels a pending quiet interval, not a render.
            f.controller.viewport(2.4,true)
            pump(500)
            f.controller.viewport(2.4,false)
            pump(645)
            assertEquals(listOf(2048,3072,3072),f.provider.calls)
            assertSame(paid,f.controller.bitmap)
            pump(10)
            assertEquals(listOf(2048,3072,3072,3072),f.provider.calls)
            assertEquals(3072,f.controller.bitmap?.width)
            assertEquals(2,f.provider.cancelled)
        }finally{f.provider.gate?.complete(Unit);f.close()}
    }
    @Test fun settledPinchRetriesOnlyAnActualMissAndOnlyOnceBeforeRendering() {
        for(hit in listOf(true,false)) {
            val f=Fixture(baseWidth=1536)
            val raw=linear()
            var reads=0
            f.provider.prepare={_,_->reads++}
            f.provider.sourceReady=hit
            try {
                f.controller.bind(raw,EditorState(useGpu=true),f.base,true)
                repeat(8){f.controller.viewport(1.6,true)}
                assertEquals(1,reads)
                repeat(8){f.controller.viewport(1.6,false)}
                assertEquals(if(hit)1 else 2,reads)
                pump(350)
                assertEquals(listOf(2048),f.provider.calls)
                assertEquals(if(hit)1 else 2,reads)
            }finally{f.close()}
        }
    }
    @Test fun acceleratingDuringAPendingHdReadCancelsOnlyTheSpeculativeInput() {
        val f=Fixture(baseWidth=1536)
        val raw=linear()
        var started=0
        var cancelled=0
        f.provider.sourceReady=false
        f.provider.prepare={_,_->
            if(++started==1)try{awaitCancellation()}finally{cancelled++}
        }
        try {
            f.controller.bind(raw,EditorState(useGpu=true,filmBorder=false),f.base,true)
            f.controller.viewport(1.2,true)
            pump(20)
            assertEquals(1,started)
            f.controller.viewport(1.9,true)
            pump(20)
            assertEquals(1,cancelled)
            assertTrue(f.provider.calls.isEmpty())
            f.controller.viewport(1.9,false)
            pump(300)
            assertEquals(2,started)
            assertEquals(listOf(2048),f.provider.calls)
            assertEquals(2048,f.controller.bitmap?.width)
        } finally { f.close() }
    }
    @Test fun rawZoomPreparesOnceDuringPinchAndKeepsReadingWhileRenderSettles(){
        val f=Fixture();val raw=linear();val plain=EditorState(useGpu=true,filmBorder=false)
        val gate=CompletableDeferred<Unit>()
        var started=0;var finished=false
        f.provider.prepare={photo,revision->
            assertSame(raw,photo);assertEquals(raw.previewSourceRevision(),revision)
            started++;try{gate.await()}finally{finished=true}
        }
        f.provider.gate=gate
        try {
            f.controller.bind(raw,plain,f.base,true)
            f.controller.viewport(1.05,true);pump(1000)
            assertEquals(0,started)
            repeat(8){f.controller.viewport(1.6,true);pump(30)}
            assertEquals(1,started);assertTrue(f.provider.calls.isEmpty());assertFalse(f.controller.loading)
            f.controller.viewport(1.6,false);pump(100)
            assertTrue(f.provider.calls.isEmpty())
            await{f.provider.calls.isNotEmpty()}
            assertFalse(finished);assertEquals(listOf(2048),f.provider.calls)
            gate.complete(Unit);await{f.controller.bitmap!=null}
            assertTrue(finished)
            f.controller.viewport(1.0);pump(500);f.controller.viewport(1.6);pump(1000)
            assertEquals(1,started);assertEquals(listOf(2048),f.provider.calls)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun nonLinearAndTransformedSourcesDoNotSpeculateAndAMissStillRenders(){
        val f=Fixture();val raw=linear();val plain=EditorState(useGpu=true,filmBorder=false)
        var attempts=0
        f.provider.prepare={_,_->attempts++;throw IllegalStateException("unavailable")}
        try {
            f.controller.bind(f.photo,plain,f.base,true)
            f.controller.viewport(1.5,true);pump()
            f.controller.bind(raw,f.params,f.base,true);pump()
            assertEquals(0,attempts)
            f.controller.bind(raw,plain,f.base,true)
            f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            assertEquals(1,attempts);assertFalse(f.controller.failed)
            assertEquals(listOf(2048),f.provider.calls)
        }finally{f.close()}
    }
    @Test fun foregroundPressurePickerAndSourceExitStopSpeculationWithoutSchedulingGpuWork(){
        val plain=EditorState(useGpu=true,filmBorder=false)
        for(action in 0..6){
            val f=Fixture();val raw=linear()
            var reading=false
            f.provider.prepare={_,_->
                reading=true;try{awaitCancellation()}finally{reading=false}
            }
            try {
                f.controller.bind(raw,plain,f.base,true)
                f.controller.viewport(1.4,true);await{reading}
                when(action){
                    0->f.controller.bind(raw,plain,f.base,true,exporting=true)
                    1->f.controller.foreground(false)
                    2->f.controller.releaseForPressure()
                    3->f.controller.bind(f.photo,plain,f.base,true)
                    4->f.controller.setPickerCovered(true)
                    5->f.controller.viewport(1.0)
                    else->f.controller.close()
                }
                await{!reading};pump(1000)
                assertTrue(f.provider.calls.isEmpty());assertFalse(f.controller.loading)
            }finally{f.close()}
        }
    }
    @Test fun plainPhotoRefinesBeforeAnyExportAndPresentationChangesRetireFrame(){
        val f=Fixture(width=4096,height=2048)
        val plain=EditorState(useGpu=true,filmBorder=false)
        try {
            f.controller.bind(f.photo,plain,f.base,true)
            f.controller.viewport(3.0)
            await{f.controller.bitmap?.width==3072}
            assertEquals(listOf(2048,3072),f.provider.calls)
            val ready=f.controller.bitmap!!
            // A post-imaging border must never display the uncomposed photo frame.
            f.controller.bind(f.photo,plain.copy(filmBorder=true,filmBorderStage=0),f.base,true)
            pump(1000)
            assertNull(f.controller.bitmap);assertTrue(ready.isRecycled)
            assertEquals(2,f.provider.calls.size)
        } finally {f.close()}
    }
    @Test fun unframedZoomUsesActualCropAndKeepsSavedRailPreferences() {
        val f=Fixture(baseWidth=1536)
        val plain=EditorState(useGpu=true,filmBorder=false)
        val date=plain.copy(imprint=plain.imprint.copy(dateEnabled=true))
        val saved=plain.copy(imprint=plain.imprint.copy(dateEnabled=false,exposure=true))
        val same=saved.copy(crop=dev.filmroom.model.CropSettings(dev.filmroom.model.CropMode.RATIO_4_3))
        try {
            assertTrue(ZoomFramePolicy.usesWholeFrame(date))
            assertTrue(ZoomFramePolicy.usesWholeFrame(saved))
            assertTrue(ZoomFramePolicy.usesWholeFrame(same,f.photo))
            assertFalse(ZoomFramePolicy.usesWholeFrame(same,PhotoSource(File("portrait"),"portrait","image/jpeg",3000,4000,0)))
            for(p in listOf(date,saved,same)) {
                f.provider.calls.clear()
                f.controller.bind(f.photo,p,f.base,true,viewportZoom=3.0)
                pump(1000)
                await { f.controller.bitmap?.width==3072 }
                assertEquals(listOf(2048,3072),f.provider.calls)
            }
        } finally { f.close() }
    }
    @Test fun unsupportedPresentationsAndCpuKeepExistingRoute(){
        val plain=EditorState(useGpu=true,filmBorder=false)
        val unsupported=listOf(
            plain.copy(useGpu=false),
            plain.copy(filmBorder=true,filmBorderStage=0),
            plain.copy(outputRoute="direct", independentBorder=dev.filmroom.border.IndependentBorderSelection.Template(
                dev.filmroom.border.IndependentBorderTemplate.BARCODE_135)),
            plain.copy(crop=dev.filmroom.model.CropSettings(dev.filmroom.model.CropMode.SQUARE)),
            plain.copy(filmBorder=true,filmBorderStage=0,imprint=plain.imprint.copy(dateEnabled=true))
        )
        assertTrue(ZoomFramePolicy.usesWholeFrame(plain))
        assertTrue(ZoomFramePolicy.usesWholeFrame(plain.copy(filmBorder=true,filmBorderStage=1)))
        for(parameters in unsupported){
            assertFalse(ZoomFramePolicy.usesWholeFrame(parameters))
            val f=Fixture()
            try {
                f.controller.bind(f.photo,parameters,f.base,true);f.controller.viewport(3.0);pump(1000)
                assertTrue(f.provider.calls.isEmpty());assertNull(f.controller.bitmap)
            }finally{f.close()}
        }
    }
    @Test fun firstTierFailureReleasesOwnershipForExistingRoiFallback(){
        val f=Fixture();f.provider.failEdge=2048
        try {
            f.controller.bind(f.photo,EditorState(filmBorder=false,useGpu=true),f.base,true)
            f.controller.viewport(1.5)
            assertTrue(f.controller.ownsDetail)
            await{f.controller.failed}
            assertFalse(f.controller.ownsDetail)
            assertNull(f.controller.bitmap)
        }finally{f.close()}
    }
    @Test fun firstBudgetRefusalAllowsOneSettledVisibleOriginalAfterRetirementWithoutRetryingHd(){
        val f=Fixture(baseWidth=1536,direct=true)
        val photo=linear()
        val params=f.params.copy(filmBorder=false)
        val retired=CompletableDeferred<Unit>()
        try {
            f.provider.failEdge=2048
            f.provider.failure=EngineException(EngineFailure.BUDGET)
            f.provider.retire={retired.await()}
            f.controller.bind(photo,params,f.base,true,viewportZoom=1.5)
            await{f.controller.failed}
            assertFalse(f.controller.ownsDetail)
            f.controller.viewport(2.5)
            f.controller.viewport(3.5,true)
            f.controller.setParameterEditing(true)
            f.controller.viewport(3.5,false)
            pump(1000)
            assertEquals(0,f.provider.retirements)
            assertNull(f.controller.originalBase)
            f.controller.setParameterEditing(false)
            await{f.provider.retirements==1}
            assertFalse(f.controller.allowNativeDetail)
            retired.complete(Unit)
            await{f.controller.originalBase===f.base}
            assertTrue(f.controller.ownsDetail)
            assertTrue(f.controller.allowNativeDetail)
            assertFalse(f.controller.allowFallbackWarmup)
            repeat(3){f.controller.bind(photo,params,f.base,true,viewportZoom=3.5)}
            assertSame(f.base,f.controller.originalBase)
            f.controller.originalFailed(DetailFailure.MemoryAdmission)
            repeat(3){f.controller.viewport(1.8);f.controller.viewport(3.5)}
            pump(1000)
            assertNull(f.controller.originalBase)
            assertFalse(f.controller.ownsDetail)
            assertEquals(1,f.provider.retirements)
            assertEquals(listOf(2048),f.provider.calls)
        }finally{retired.complete(Unit);f.close()}
    }
    @Test fun firstWatchdogFallbackCannotStartBeforeTheCancelledRenderDrains(){
        val f=Fixture(timeout=500,baseWidth=1536,direct=true)
        val gate=CompletableDeferred<Unit>()
        try {
            f.provider.gate=gate
            f.controller.bind(f.photo,f.params.copy(filmBorder=false),f.base,true,viewportZoom=1.5)
            await{f.controller.loading}
            pump(600)
            f.controller.viewport(3.5)
            pump(600)
            assertTrue(f.controller.failed)
            assertTrue(f.controller.ownsDetail)
            assertEquals(1,f.provider.cancelled)
            assertEquals(0,f.provider.retirements)
            assertNull(f.controller.originalBase)
            gate.complete(Unit)
            await{f.controller.originalBase===f.base}
            assertEquals(1,f.provider.retirements)
            assertTrue(f.provider.results.all{it.isRecycled})
            assertEquals(listOf(2048),f.provider.calls)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun firstFailureNeverBypassesPressureInvalidViewportUncertainGpuOrCleanupFailure(){
        for(reason in listOf("pressure","viewport","uncertain","cleanup","render","retirement")) {
            val f=Fixture(baseWidth=1536,direct=reason!="viewport")
            try {
                f.provider.failEdge=2048
                f.provider.failure=when(reason) {
                    "uncertain"->EngineException(EngineFailure.GPU_COMPLETION_UNCERTAIN)
                    "render"->EngineException(EngineFailure.INTERNAL)
                    "cleanup"->EngineException(EngineFailure.BUDGET).apply{addSuppressed(IllegalStateException())}
                    else->EngineException(EngineFailure.BUDGET)
                }
                if(reason=="retirement")f.provider.retire={error("retirement failed")}
                f.controller.bind(f.photo,f.params.copy(filmBorder=false),f.base,true,viewportZoom=1.5)
                await{f.controller.failed}
                if(reason=="pressure")f.controller.releaseForPressure()
                repeat(3){f.controller.viewport(3.5,true);f.controller.viewport(3.5)}
                pump(1000)
                assertNull(reason,f.controller.originalBase)
                assertFalse(reason,f.controller.allowNativeDetail)
                assertEquals(reason,if(reason=="retirement")1 else 0,f.provider.retirements)
                assertEquals(reason,listOf(2048),f.provider.calls)
            }finally{f.close()}
        }
    }
    @Test fun timeoutDoesNotReleaseRoiOwnershipUntilNativeDrain(){
        val f=Fixture(timeout=500);val gate=CompletableDeferred<Unit>();f.provider.gate=gate
        try {
            f.controller.bind(f.photo,EditorState(filmBorder=false,useGpu=true),f.base,true)
            f.controller.viewport(1.5);await{f.controller.loading};pump(600)
            assertTrue(f.controller.failed);assertTrue(f.controller.ownsDetail)
            gate.complete(Unit);await{!f.controller.ownsDetail}
            assertNull(f.controller.bitmap)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun pressureDuringNativeDrainNotifiesRoiOwnershipRelease(){
        val f=Fixture();val gate=CompletableDeferred<Unit>();f.provider.gate=gate
        val observed=mutableListOf<Boolean>();f.changed={observed+=f.controller.ownsDetail}
        try {
            f.controller.bind(f.photo,EditorState(filmBorder=false,useGpu=true),f.base,true)
            f.controller.viewport(1.5);await{f.controller.loading}
            f.controller.releaseForPressure()
            assertTrue(f.controller.ownsDetail);assertTrue(observed.last())
            gate.complete(Unit);await{!f.controller.ownsDetail && observed.last()==false}
            assertNull(f.controller.bitmap)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun timedOutTierStopsSpinnerWithoutRetryAndWaitsForNativeDrain(){
        val f=Fixture(timeout=500)
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            val ready=f.controller.bitmap
            val gate=CompletableDeferred<Unit>();f.provider.gate=gate
            f.controller.viewport(3.0);await{f.controller.loading}
            pump(600)
            assertFalse(f.controller.loading);assertTrue(f.controller.failed)
            assertSame(ready,f.controller.bitmap);assertEquals(1,f.provider.cancelled)
            repeat(10){f.bind();f.controller.viewport(3.0)}
            assertEquals(listOf(2048,3072),f.provider.calls)
            gate.complete(Unit);await{f.provider.results.size==2}
            pump(1000)
            assertTrue(f.provider.results.last().isRecycled)
            assertSame(ready,f.controller.bitmap);assertEquals(2,f.provider.calls.size)
        }finally{f.close()}
    }
    @Test fun uncertainZoomCompletionNeverStartsOriginalOrRetriesAfterAnotherGesture() {
        for(tier in listOf(2048,3072)){
            val f=Fixture(baseWidth=1536)
            f.provider.failEdge=tier
            f.provider.failure=EngineException(EngineFailure.GPU_COMPLETION_UNCERTAIN)
            try {
                val raw=linear()
                val p=EditorState(useGpu=true)
                f.controller.bind(raw,p,f.base,true)
                f.controller.viewport(3.5)
                await{f.controller.failed}
                val attempts=f.provider.calls.toList()
                assertFalse(f.controller.allowNativeDetail)
                assertTrue(f.controller.ownsDetail)
                if(tier==3072)assertEquals(2048,f.controller.bitmap?.width)
                f.controller.viewport(1.0)
                f.controller.viewport(4.0)
                f.controller.bind(raw,p.copy(brightness=.5f),f.base,true)
                pump(2000)
                assertEquals(attempts,f.provider.calls)
            }finally{f.close()}
        }
    }
    @Test fun timedOutTierAlsoCancelsPendingSourceRead(){
        val f=Fixture(timeout=500)
        val gate=CompletableDeferred<Unit>()
        var reading=false
        f.provider.gate=gate
        f.provider.prepare={_,_->reading=true;try{awaitCancellation()}finally{reading=false}}
        try{
            f.controller.bind(linear(),EditorState(useGpu=true,filmBorder=false),f.base,true)
            f.controller.viewport(1.5)
            await{f.controller.loading};assertTrue(reading)
            pump(600)
            assertFalse(reading);assertFalse(f.controller.loading);assertTrue(f.controller.failed)
            assertEquals(1,f.provider.cancelled)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun policyNeedsRealExtraSamplesAndUsesBoundedLevels(){
        // Tier requests remain subject to the real budget; 3072 is not promised on 512 MiB.
        assertTrue(dev.filmroom.engine.NativeMemoryPolicy.zoomFrameFloorFits(2048,1365,512))
        assertFalse(dev.filmroom.engine.NativeMemoryPolicy.zoomFrameFloorFits(3072,2048,512))
        assertNull(ZoomFramePolicy.target(1.1,6000,1536))
        assertNull(ZoomFramePolicy.target(Double.NaN,6000,1536))
        assertNull(ZoomFramePolicy.target(3.0,1000,1000))
        assertEquals(2048,ZoomFramePolicy.target(1.5,6000,1536))
        assertEquals(3072,ZoomFramePolicy.target(3.0,6000,1536))
        assertEquals(2048,ZoomFramePolicy.next(3072,0,1536))
        assertEquals(3072,ZoomFramePolicy.next(3072,2048,1536))
        assertNull(ZoomFramePolicy.next(2048,3072,1536))
        assertTrue(ZoomFramePolicy.matchesFrame(2048,1365,1536,1024,2048))
        assertFalse(ZoomFramePolicy.matchesFrame(2048,1200,1536,1024,2048))
        assertFalse(ZoomFramePolicy.matchesFrame(1536,1024,1536,1024,2048))
    }
    @Test fun settlesThenRendersOnceAndPanReusesOwnedFrame(){
        val f=Fixture()
        try {
            f.bind();f.controller.viewport(1.5,true);pump(1000)
            assertTrue(f.provider.calls.isEmpty());assertFalse(f.controller.loading)
            f.controller.viewport(1.5,false);pump(100)
            assertTrue(f.provider.calls.isEmpty());assertFalse(f.controller.loading)
            await{f.controller.bitmap!=null}
            val ready=f.controller.bitmap
            repeat(20){f.bind();f.controller.viewport(1.5,true);f.controller.viewport(1.5,false)}
            pump(1000);assertEquals(listOf(2048),f.provider.calls);assertSame(ready,f.controller.bitmap);assertEquals(1,f.leases)
        }finally{f.close()}
        assertEquals(0,f.leases)
    }
    @Test fun maximumTierRejectsOnlyKnownImpossibleGridsAndUsesActualInputType(){
        val rgba=PhotoSource(File("r"),"r","image/jpeg",6000,4000,0)
        val linear=PhotoSource(File("l"),"l","image/heic",6000,4000,0,linearFile=File("spool"))
        val plain=EditorState(useGpu=true)
        assertEquals(3072,ZoomFramePolicy.target(3.0,rgba,plain,1536))
        assertEquals(3072,ZoomFramePolicy.target(3.0,linear,plain,1536))
        assertEquals(3072,ZoomFramePolicy.target(3.0,linear,plain.copy(filmBorder=true,filmBorderStage=1),1536))
        val policy=dev.filmroom.engine.NativeMemoryPolicy
        assertEquals(8L*3072*2048,policy.zoomExternalFloorBytes(3072,2048,false))
        assertEquals(16L*3072*2048,policy.zoomExternalFloorBytes(3072,2048,true))
        // 96 MiB + 68 B/pixel is exactly 504 MiB, still missing at least one tile.
        assertFalse(policy.zoomFrameFloorFits(3072,2048,504,false))
        assertTrue(policy.zoomFrameFloorFits(3072,2048,505,false))
        assertFalse(policy.zoomFrameFloorFits(3072,2048,512,true))
        assertTrue(policy.zoomFrameFloorFits(3072,1728,512,true))
        assertTrue(policy.zoomFrameFloorFits(1728,3072,512,true))
        assertFalse(policy.zoomFrameFloorFits(3072,2304,512,false))
        for(linearInput in listOf(false,true)){
            assertTrue(policy.zoomFrameFloorFits(3072,2304,768,linearInput))
            assertTrue(policy.zoomFrameFloorFits(2304,3072,1024,linearInput))
        }
        assertEquals(2048,ZoomFramePolicy.target(3.0,PhotoSource(File("s"),"s","image/jpeg",1744,1308,0),plain,1536))
        assertNull(ZoomFramePolicy.target(3.0,PhotoSource(File("s"),"s","image/jpeg",1744,1308,0),plain,1744))
    }
    @Test fun sourceLimitedMaximumDoesNotStartOrAdvertiseAFailedTier(){
        for(f in listOf(Fixture(width=2048,height=1536),Fixture(width=1800,height=1350)))try {
            f.controller.bind(f.photo,EditorState(useGpu=true),f.base,true)
            f.controller.viewport(3.0);await{f.controller.bitmap!=null}
            repeat(10){f.controller.viewport(3.0);pump(300)}
            assertEquals(listOf(2048),f.provider.calls)
            assertEquals(minOf(2048,f.photo.originalWidth),f.controller.bitmap!!.width)
            assertFalse(f.controller.loading);assertFalse(f.controller.failed)
        }finally{f.close()}
    }
    @Test fun fittedHdRunsOnceSilentlyAfter1536AndSurvivesRebindAndZoomOut(){
        val f=Fixture(baseWidth=1536)
        val gate=CompletableDeferred<Unit>()
        try {
            f.provider.gate=gate
            val plain=EditorState(useGpu=true)
            fun bind()=f.controller.bind(f.photo,plain,f.base,true)
            bind();pump(649)
            assertTrue(f.provider.calls.isEmpty())
            pump(2);assertEquals(listOf(2048),f.provider.calls)
            assertEquals(listOf(2048),f.provider.automaticCalls)
            assertFalse(f.controller.loading);assertNull(f.controller.bitmap)
            gate.complete(Unit);await{f.controller.bitmap!=null}
            val shown=f.controller.bitmap!!
            assertEquals(2048,shown.width);assertEquals(1,f.leases)
            f.controller.viewport(1.5);f.controller.viewport(1.0)
            repeat(10){bind();pump(700)}
            assertSame(shown,f.controller.bitmap)
            assertEquals(listOf(2048),f.provider.calls)
            assertFalse(f.controller.allowNativeDetail)
            f.controller.releaseForPressure()
            repeat(4){bind();f.controller.viewport(1.0);pump(1200)}
            assertEquals(0,f.leases);assertNull(f.controller.bitmap)
            assertEquals(listOf(2048),f.provider.calls)
        } finally {gate.complete(Unit);f.close()}
    }
    @Test fun fitDoesNotCompeteWithQuickFallbackOrLiveOrRenderDuringEdits(){
        val f=Fixture(baseWidth=1536)
        try {
            val p=EditorState(useGpu=true)
            for(edge in listOf(512,768)){
                val quick=Bitmap.createBitmap(edge,edge*3/4,Bitmap.Config.ARGB_8888)
                f.controller.bind(f.photo,p,quick,true);pump(2000)
                assertTrue(f.provider.calls.isEmpty());quick.recycle()
            }
            f.controller.bind(f.photo,p,f.base,true,idleUpgrade=false);pump(1800)
            f.controller.bind(f.photo,p,f.base,true);pump(400)
            f.controller.setParameterEditing(true);pump(1200)
            assertTrue(f.provider.calls.isEmpty())
            f.controller.bind(f.photo,p.copy(brightness=0.4f),f.base,true)
            pump(1700);assertTrue(f.provider.calls.isEmpty())
            f.controller.setParameterEditing(false);pump(640)
            assertTrue(f.provider.calls.isEmpty())
            await{f.controller.bitmap!=null};assertEquals(listOf(2048),f.provider.calls)
        } finally {f.close()}
    }
    @Test fun unzoomedSourceReadDoesNotStartOnEditsAndPinchPromotesPendingWork(){
        val f=Fixture(baseWidth=1536)
        try {
            val p=EditorState(useGpu=true)
            var reads=0
            f.provider.prepare={_,_->reads++}
            val raw=linear()
            repeat(12){
                f.controller.bind(raw,p.copy(brightness=it*0.05f),f.base,true)
                pump(220)
            }
            assertEquals(0,reads);assertTrue(f.provider.calls.isEmpty())
            f.controller.viewport(2.5,true)
            pump(700);assertEquals(1,reads);assertTrue(f.provider.calls.isEmpty())
            f.controller.viewport(2.5,false);pump(260)
            assertEquals(listOf(2048),f.provider.calls)
            assertFalse(f.controller.allowNativeDetail)
            await{f.controller.allowNativeDetail}
            assertEquals(listOf(2048,3072),f.provider.calls)
            assertTrue(f.provider.automaticCalls.isEmpty())
            assertEquals(3072,f.controller.bitmap!!.width)
            f.controller.setParameterEditing(true)
            assertFalse(f.controller.allowNativeDetail)
            f.controller.setParameterEditing(false)
            f.controller.viewport(1.0)
            assertFalse(f.controller.allowNativeDetail)
            assertEquals(1,f.leases)
        } finally {f.close()}
    }
    @Test fun lateHdCannotReplaceNewParametersOrBlockTheirBase(){
        val f=Fixture(baseWidth=1536)
        val gate=CompletableDeferred<Unit>()
        try {
            f.provider.gate=gate
            f.bind();pump(700);assertEquals(1,f.provider.calls.size)
            f.controller.setParameterEditing(true)
            f.controller.bind(f.photo,f.params.copy(brightness=1f),f.base,false)
            assertEquals(1,f.provider.cancelled)
            assertNull(f.controller.bitmap);assertFalse(f.controller.loading)
            gate.complete(Unit);await{f.provider.results.isNotEmpty()}
            assertTrue(f.provider.results.single().isRecycled);assertEquals(0,f.leases)
            assertFalse(f.base.isRecycled)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun queuedBusyBeyondRetryWindowWakesOnlyTheCurrentTier()=runBlocking {
        for(exit in listOf("hold","edit","replace","background")){
            val f=Fixture(baseWidth=1536)
            try {
                dev.filmroom.engine.ExportWorkAdmissions.withQueueActivity {
                    f.bind();f.controller.viewport(1.5)
                    pump(5000)
                    assertTrue(f.provider.calls.isEmpty());assertFalse(f.controller.failed)
                    assertFalse(f.base.isRecycled);assertEquals(0,f.leases)
                    when(exit){
                        "edit"->f.controller.setParameterEditing(true)
                        "replace"->f.bind(eligible=false)
                        "background"->f.controller.foreground(false)
                    }
                }
                pump(1000)
                if(exit=="hold") {
                    val result=checkNotNull(f.controller.bitmap)
                    f.controller.onFrameDrawn(result)
                    assertEquals(listOf(2048),f.provider.calls)
                    val facts=f.observations.single().nativeMetrics
                    assertTrue(facts.getValue(dev.filmroom.diagnostics.DetailNativeMetric.EXPORT_WAIT_MS)>=4700.0)
                    assertEquals(2048.0,facts[dev.filmroom.diagnostics.DetailNativeMetric.REQUEST_EDGE])
                }else {
                    assertTrue(f.provider.calls.isEmpty())
                    val timed=f.observations.single()
                    assertEquals(dev.filmroom.diagnostics.DetailTimingTerminal.CANCELLED,timed.terminal)
                    assertNotNull(timed.retirementReason)
                }
            } finally {f.close()}
        }
    }

    @Test fun occupiedNativeLaneDuringSecondTierPreservesUnderlayUntilRelease()=runBlocking {
        val f=Fixture(baseWidth=1536)
        val memory=dev.filmroom.engine.NativeMemorySnapshot(4L*1024*1024*1024,0,false)
        val admitted=CompletableDeferred<Unit>()
        val release=CompletableDeferred<Unit>()
        try {
            f.bind();f.controller.viewport(1.5);pump(320)
            val first=checkNotNull(f.controller.bitmap)
            f.controller.onFrameDrawn(first)
            val worker=launch(Dispatchers.IO) {
                dev.filmroom.engine.NativeWorkReservations.run(64L*1024*1024,{memory}) {
                    admitted.complete(Unit)
                    release.await()
                }
            }
            withTimeout(5000){admitted.await()}
            f.controller.viewport(2.5)
            pump(4500)
            assertEquals(listOf(2048),f.provider.calls)
            assertSame(first,f.controller.bitmap);assertFalse(first.isRecycled)
            release.complete(Unit);worker.join()
            await{f.controller.bitmap?.width==3072}
            f.controller.onFrameDrawn(checkNotNull(f.controller.bitmap))
            assertTrue(f.observations.last().nativeMetrics.getValue(dev.filmroom.diagnostics.DetailNativeMetric.WORKER_BUSY_MS)>=4200.0)
            assertEquals(listOf(2048,3072),f.provider.calls)
            assertEquals(1,f.leases)
        } finally {release.complete(Unit);f.close()}
    }

    @Test fun stableFitReadsLinearInputLateAndCancelsBeforeAnEdit(){
        val f=Fixture(baseWidth=1536)
        val raw=linear()
        var reads=0
        var cancelled=false
        f.provider.sourceReady=false
        f.provider.prepare={_,_->reads++;try{awaitCancellation()}finally{cancelled=true}}
        try {
            f.controller.bind(raw,EditorState(useGpu=true),f.base,true)
            pump(450);assertEquals(0,reads)
            pump(30);assertEquals(1,reads);assertTrue(f.provider.calls.isEmpty())
            f.controller.setParameterEditing(true)
            pump(500)
            assertTrue(cancelled);assertTrue(f.provider.calls.isEmpty())
        } finally {f.close()}
    }
    @Test fun transientBusyRetriesAreBoundedAndNeverDiscardTheBase(){
        val f=Fixture(baseWidth=1536)
        try {
            f.provider.busyAttempts=10
            f.bind();pump(4000)
            assertEquals(3,f.provider.calls.size)
            assertTrue(f.controller.failed);assertNull(f.controller.bitmap)
            repeat(10){f.bind();f.controller.viewport(1.0);pump(900)}
            assertEquals(3,f.provider.calls.size)
            f.provider.busyAttempts=0
            f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            assertFalse(f.controller.failed);assertFalse(f.base.isRecycled)
        }finally{f.close()}
    }
    @Test fun realZoomSurvivesRejected3072AndEnablesOnlyAlignedSourceDetail(){
        val f=Fixture(baseWidth=1536)
        try {
            f.provider.failEdge=3072
            f.controller.bind(linear(),EditorState(useGpu=true),f.base,true)
            f.controller.viewport(3.0)
            await{f.controller.failed}
            assertEquals(2048,f.controller.bitmap!!.width)
            assertTrue(f.controller.allowNativeDetail)
            assertFalse(f.controller.allowFallbackWarmup)
            assertEquals(0,f.provider.retirements)
            f.controller.setPickerCovered(true);assertFalse(f.controller.allowNativeDetail)
            f.controller.setPickerCovered(false);assertTrue(f.controller.allowNativeDetail)
            f.controller.foreground(false);assertFalse(f.controller.allowNativeDetail)
            assertEquals(0,f.leases)
        }finally{f.close()}
    }
    @Test fun budgetFloorSkipsImpossibleProviderCallKeepsFrameAndRetriesAfterNewGesture(){
        val f=Fixture(baseWidth=1536)
        try {
            val sample=dev.filmroom.diagnostics.DetailMemorySample(1200,120,512)
            f.provider.sample=sample
            f.controller.bind(linear(),EditorState(useGpu=true),f.base,true)
            f.controller.viewport(2.2)
            await{f.controller.allowFallbackWarmup}
            val frame=checkNotNull(f.controller.bitmap)
            assertEquals(2048,frame.width)
            assertEquals(listOf(2048),f.provider.calls)
            assertEquals(1,f.provider.retirements)
            assertEquals(1,f.observations.count{it.memory==sample &&
                it.terminal==dev.filmroom.diagnostics.DetailTimingTerminal.RETIRED &&
                it.failure==dev.filmroom.diagnostics.DetailDiagnosticFailure.MEMORY_BUDGET})
            f.provider.sample=sample.copy(budgetMiB=624)
            f.controller.viewport(2.3)
            pump(350)
            assertSame(frame,f.controller.bitmap)
            f.controller.viewport(1.5)
            f.controller.viewport(2.3)
            await{f.controller.bitmap?.width==3072}
            assertEquals(listOf(2048,3072),f.provider.calls)
        }finally{f.close()}
    }
    @Test fun rejectedMaximumDrainsInputAndZoomCachesOnceWhileKeepingTheChargedFrame(){
        val f=Fixture(baseWidth=1536)
        val raw=linear();val params=EditorState(useGpu=true)
        val gate=CompletableDeferred<Unit>()
        var reads=0;var reading=false
        f.provider.prepare={_,_->reads++;reading=true;try{awaitCancellation()}finally{reading=false}}
        f.provider.failEdge=3072
        f.provider.failure=EngineException(EngineFailure.BUDGET)
        f.provider.retire={gate.await()}
        try {
            f.controller.bind(raw,params,f.base,true)
            f.controller.viewport(2.2)
            await{f.provider.retirements==1}
            val mid=checkNotNull(f.controller.bitmap)
            assertEquals(2048,mid.width)
            assertFalse(reading);assertEquals(1,reads)
            assertTrue(f.controller.ownsDetail);assertEquals(1,f.leases)
            assertFalse(f.controller.allowNativeDetail);assertFalse(f.controller.allowFallbackWarmup)
            gate.complete(Unit)
            await{f.controller.allowFallbackWarmup}
            repeat(5) {
                f.controller.viewport(2.4,true)
                f.controller.bind(raw,params,f.base,true)
                f.controller.viewport(2.4,false)
                pump(300)
            }
            assertSame(mid,f.controller.bitmap);assertFalse(mid.isRecycled)
            assertEquals(1,f.leases);assertEquals(1,reads);assertEquals(1,f.provider.retirements)
            assertEquals(listOf(2048,3072),f.provider.calls)
            f.controller.setParameterEditing(true)
            assertFalse(f.controller.allowNativeDetail);assertFalse(f.controller.allowFallbackWarmup)
            f.controller.setParameterEditing(false)
            assertTrue(f.controller.allowFallbackWarmup)
            f.controller.viewport(1.5)
            assertFalse(f.controller.allowFallbackWarmup)
            f.provider.failEdge=null
            f.controller.viewport(2.5)
            await{f.controller.bitmap?.width==3072}
            assertTrue(mid.isRecycled);assertFalse(f.controller.allowFallbackWarmup)
            assertEquals(listOf(2048,3072,3072),f.provider.calls)
            assertEquals(1,reads)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun sourceReplacementCannotRaceARejectedMaximumHandoff(){
        val f=Fixture(baseWidth=1536);val params=EditorState(useGpu=true)
        val gate=CompletableDeferred<Unit>()
        f.provider.failEdge=3072
        f.provider.failure=dev.filmroom.engine.NativeWorkUnavailable()
        f.provider.retire={gate.await()}
        var reads=0
        f.provider.prepare={_,_->reads++}
        var staleWarmup=false
        f.changed={if(f.controller.allowFallbackWarmup)staleWarmup=true}
        try {
            f.controller.bind(linear(),params,f.base,true)
            f.controller.viewport(2.2)
            await{f.provider.retirements==1}
            val old=checkNotNull(f.controller.bitmap)
            f.provider.failEdge=null
            f.controller.bind(linear(),params,f.base,true)
            pump(2000)
            assertTrue(old.isRecycled);assertNull(f.controller.bitmap)
            assertEquals(1,reads);assertEquals(0,f.provider.trims)
            assertEquals(listOf(2048,3072),f.provider.calls)
            gate.complete(Unit)
            await{f.controller.bitmap?.width==3072}
            assertFalse(staleWarmup);assertFalse(f.controller.failed)
            assertEquals(listOf(2048,3072,2048,3072),f.provider.calls)
            assertEquals(1,f.leases)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun backgroundDuringFailedHandoffDrainsBeforeRestartAndNeverWarmsStalePhoto(){
        val f=Fixture(baseWidth=1536)
        val gate=CompletableDeferred<Unit>()
        f.provider.failEdge=3072
        f.provider.failure=EngineException(EngineFailure.BUDGET)
        f.provider.retire={if(f.provider.retirements==1){gate.await();error("retirement not confirmed")}}
        try {
            f.controller.bind(linear(),EditorState(useGpu=true),f.base,true)
            f.controller.viewport(2.2)
            await{f.provider.retirements==1}
            f.controller.foreground(false)
            gate.complete(Unit)
            await{f.provider.retirements==2}
            assertNull(f.controller.bitmap);assertEquals(0,f.leases)
            assertFalse(f.controller.allowFallbackWarmup)
            f.provider.failEdge=null
            f.controller.foreground(true)
            await{f.controller.bitmap?.width==3072}
            assertFalse(f.controller.allowFallbackWarmup)
            assertEquals(2,f.provider.retirements)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun failedCacheAcknowledgementPreservesVisibleDemandWithoutSpeculating(){
        val f=Fixture(baseWidth=1536)
        f.provider.failEdge=3072
        f.provider.failure=EngineException(EngineFailure.BUDGET)
        f.provider.retire={error("cache still charged")}
        try {
            f.controller.bind(linear(),EditorState(useGpu=true),f.base,true)
            f.controller.viewport(2.2)
            await{f.controller.failed}
            assertTrue(f.controller.allowNativeDetail);assertFalse(f.controller.allowFallbackWarmup)
            assertEquals(1,f.provider.retirements)
            f.controller.releaseForPressure()
            assertEquals(1,f.provider.trims);assertEquals(0,f.leases)
        }finally{f.close()}
    }
    @Test fun cleanZoomPlanCancellationPreservesTheLowerTierOnlyBeforeHandoff(){
        val waiting=ZoomPlanProbe()
        val before=Job().apply{cancel()}
        val early=assertThrows(CancellationException::class.java){waiting.requireFit(before){error("unexpected probe")}}
        assertTrue(waiting.canKeepHandle(before,early))
        for(result in listOf(true,false)){
            val probe=ZoomPlanProbe()
            val running=Job()
            val stopped=assertThrows(CancellationException::class.java){
                probe.requireFit(running){running.cancel();result}
            }
            assertTrue(probe.canKeepHandle(running,stopped))
            stopped.addSuppressed(IllegalStateException("cleanup"))
            assertFalse(probe.canKeepHandle(running,stopped))
        }
        val handedOff=ZoomPlanProbe()
        val job=Job()
        handedOff.requireFit(job){true}
        job.cancel()
        assertFalse(handedOff.canKeepHandle(job,CancellationException()))
    }
    @Test fun rejectedZoomPlanKeepsTheLowerTierButUnknownNativeErrorsDoNot(){
        val denied=ZoomPlanProbe()
        val job=Job()
        val budget=assertThrows(EngineException::class.java){denied.requireFit(job){false}}
        assertEquals(EngineFailure.BUDGET,budget.failure)
        assertTrue(denied.canKeepHandle(job,budget))
        val failed=ZoomPlanProbe()
        val error=assertThrows(CancellationException::class.java){
            failed.requireFit(job){job.cancel();throw CancellationException("no native acknowledgement")}
        }
        assertFalse(failed.canKeepHandle(job,error))
    }
    @Test fun zoomOutHidesButKeepsOneChargedFrameUntilExpiryAndRebindDoesNotExtendIt(){
        val f=Fixture()
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            val frame=f.controller.bitmap!!
            f.controller.viewport(1.0)
            assertNull(f.controller.bitmap);assertFalse(f.controller.ownsDetail);assertEquals(1,f.leases)
            pump(1200);f.controller.viewport(1.5);pump(3500)
            assertSame(frame,f.controller.bitmap);assertEquals(listOf(2048),f.provider.calls)
            assertEquals(0,f.provider.trims)
            f.controller.viewport(1.0)
            repeat(4){pump(800);f.bind()}
            assertTrue(frame.isRecycled);assertEquals(0,f.leases);assertEquals(1,f.provider.trims)
            f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            assertEquals(listOf(2048,2048),f.provider.calls)
        }finally{f.close()}
    }
    @Test fun replacementBaseReusesValidSamplingButSourceAndPressureRetireHiddenFrames(){
        val f=Fixture()
        val replacement=Bitmap.createBitmap(128,96,Bitmap.Config.ARGB_8888)
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            val frame=f.controller.bitmap!!
            f.controller.bind(f.photo,f.params,replacement,true);pump(500)
            assertSame(frame,f.controller.bitmap);assertEquals(listOf(2048),f.provider.calls)
            f.controller.viewport(1.0)
            val next=PhotoSource(File("zoom"),"zoom","image/jpeg",4000,3000,0)
            f.controller.bind(next,f.params,replacement,true)
            assertTrue(frame.isRecycled);assertEquals(1,f.provider.trims)
            f.controller.viewport(1.5);await{f.controller.bitmap!=null};pump(3200)
            val latest=f.controller.bitmap!!
            f.controller.viewport(1.0);f.pressure!!.invoke();pump()
            assertTrue(latest.isRecycled);assertEquals(0,f.leases);assertEquals(2,f.provider.trims)
        }finally{f.close();replacement.recycle()}
    }
    @Test fun hiddenFrameCannotReviveAfterSourceRevisionChangesWithoutRebind(){
        val f=Fixture()
        val file=File.createTempFile("zoom-revision",".jpg")
        try {
            val source=PhotoSource(file,"zoom","image/jpeg",4000,3000,0)
            f.controller.bind(source,f.params,f.base,true);f.controller.viewport(1.5)
            await{f.controller.bitmap!=null}
            val stale=f.controller.bitmap!!
            f.controller.viewport(1.0)
            file.writeBytes(byteArrayOf(1))
            f.controller.viewport(1.5)
            assertNull(f.controller.bitmap);assertTrue(stale.isRecycled)
            await{f.controller.bitmap!=null}
            assertEquals(listOf(2048,2048),f.provider.calls)
        }finally{f.close();file.delete()}
    }
    @Test fun reducingZoomCancelsOnlyUnneededMaximumAndDiscardsLatePixels(){
        val f=Fixture();val gate=CompletableDeferred<Unit>()
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            val first=f.controller.bitmap!!
            f.provider.gate=gate;f.controller.viewport(3.0);await{f.controller.loading}
            f.controller.viewport(1.5,true)
            assertEquals(1,f.provider.cancelled);assertSame(first,f.controller.bitmap)
            assertFalse(f.controller.loading);assertFalse(f.controller.failed)
            gate.complete(Unit);f.controller.viewport(1.5)
            await{f.provider.results.size==2 && f.provider.results.last().isRecycled}
            assertSame(first,f.controller.bitmap);assertEquals(listOf(2048,3072),f.provider.calls)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun pickerKeepsReadyFrameAndCancelsOnlyOutstandingTier(){
        val f=Fixture()
        val gate=CompletableDeferred<Unit>()
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            val ready=f.controller.bitmap!!
            f.provider.gate=gate
            f.controller.viewport(3.0);await{f.controller.loading}
            f.controller.setPickerCovered(true)
            assertEquals(1,f.provider.cancelled)
            assertFalse(f.controller.loading)
            assertSame(ready,f.controller.bitmap);assertEquals(1,f.leases)
            gate.complete(Unit)
            await{f.provider.results.size==2 && f.provider.results.last().isRecycled}
            f.bind();f.controller.viewport(3.0);pump(1000)
            assertEquals(listOf(2048,3072),f.provider.calls)
            assertSame(ready,f.controller.bitmap)
            f.controller.setPickerCovered(false)
            assertSame(ready,f.controller.bitmap)
            await{f.controller.bitmap?.width==3072}
            assertEquals(listOf(2048,3072,3072),f.provider.calls)
            val full=f.controller.bitmap!!
            f.controller.setPickerCovered(true);f.controller.setPickerCovered(false);pump(1000)
            assertSame(full,f.controller.bitmap);assertEquals(3,f.provider.calls.size)
        } finally {gate.complete(Unit);f.close()}
    }
    @Test fun pickerDoesNotProtectFramesFromPressureOrBackgroundRetirement(){
        val f=Fixture()
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            f.controller.setPickerCovered(true)
            f.pressure!!.invoke()
            await{f.leases==0}
            f.controller.setPickerCovered(false);pump(1000)
            assertNull(f.controller.bitmap);assertEquals(1,f.provider.calls.size)
            f.controller.viewport(1.0);f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            f.controller.setPickerCovered(true)
            f.controller.foreground(false)
            assertNull(f.controller.bitmap);assertEquals(0,f.leases)
            f.controller.foreground(true);pump(1000)
            assertEquals(2,f.provider.calls.size)
            f.controller.setPickerCovered(false);await{f.controller.bitmap!=null}
            assertEquals(3,f.provider.calls.size)
        } finally {f.close()}
    }
    @Test fun higherTierFailureKeeps2048WithoutAutomaticRetry(){
        val f=Fixture();f.provider.failEdge=3072
        try {
            f.bind();f.controller.viewport(3.0);await{f.controller.failed}
            assertEquals(listOf(2048,3072),f.provider.calls)
            assertEquals(2048,f.controller.bitmap!!.width);assertFalse(f.controller.loading)
            repeat(10){f.bind();f.controller.viewport(3.0)};pump(1000)
            assertEquals(2,f.provider.calls.size);assertEquals(1,f.leases)
        }finally{f.close()}
    }
    @Test fun aNewDeepPinchRechecksBudgetWithoutRepeating2048OrRetryingOnPan(){
        val f=Fixture(baseWidth=1536)
        try {
            f.provider.failEdge=3072
            f.bind();f.controller.viewport(2.3);await{f.controller.failed}
            f.provider.failEdge=null
            repeat(5){f.bind();f.controller.viewport(2.4,true);f.controller.viewport(2.5,false)}
            pump(1500)
            assertEquals(listOf(2048,3072),f.provider.calls)
            f.controller.viewport(1.8,true);f.controller.viewport(2.1,true)
            pump(1500);assertEquals(2048,f.controller.bitmap?.width)
            f.controller.viewport(2.1,false)
            await{f.controller.bitmap?.width==3072}
            assertEquals(listOf(2048,3072,3072),f.provider.calls)
            f.controller.releaseForPressure()
            f.controller.viewport(1.8);f.controller.viewport(2.1);pump(1500)
            assertEquals(3,f.provider.calls.size)
        }finally{f.close()}
    }
    @Test fun failureCanRetryAfterLeavingZoomButNotOnRepeatedBind(){
        val f=Fixture();f.provider.failEdge=2048
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.failed}
            repeat(5){f.bind()};pump(1000);assertEquals(1,f.provider.calls.size)
            f.controller.viewport(1.0);f.provider.failEdge=null;f.controller.viewport(1.5)
            await{f.controller.bitmap!=null};assertEquals(2,f.provider.calls.size)
        }finally{f.close()}
    }
    @Test fun lateCancelledFrameIsRecycledBeforeNewRenderStarts(){
        val f=Fixture();val gate=CompletableDeferred<Unit>();f.provider.gate=gate
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.loading}
            val replacement=f.params.copy(brightness=.25f)
            f.controller.bind(f.photo,replacement,f.base,true)
            pump(1000);assertEquals(1,f.provider.calls.size)
            f.provider.gate=null;gate.complete(Unit)
            await{f.controller.bitmap!=null}
            assertEquals(2,f.provider.calls.size);assertTrue(f.provider.results.first().isRecycled)
            assertFalse(f.controller.bitmap!!.isRecycled)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun repeatedlyCancelledWaitersCannotBreakNativeDrainChain(){
        val f=Fixture();val gate=CompletableDeferred<Unit>();f.provider.gate=gate
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.loading}
            repeat(3){ index->
                f.controller.bind(f.photo,f.params.copy(brightness=(index+1)*.1f),f.base,true)
                assertEquals(1,f.provider.calls.size)
            }
            pump(1000);assertEquals(1,f.provider.calls.size)
            f.provider.gate=null;gate.complete(Unit)
            await{f.controller.bitmap!=null}
            assertEquals(2,f.provider.calls.size)
            assertTrue(f.provider.results.first().isRecycled)
        }finally{gate.complete(Unit);f.close()}
    }
    @Test fun exportComparisonAndBackgroundRemoveOverlayAndLease(){
        val f=Fixture()
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            val first=f.controller.bitmap!!;f.bind(exporting=true)
            assertNull(f.controller.bitmap);assertTrue(first.isRecycled);assertEquals(0,f.leases)
            f.bind();await{f.controller.bitmap!=null}
            f.controller.bind(f.photo,f.params,f.base,true,compareOriginal=true)
            assertNull(f.controller.bitmap);assertEquals(0,f.leases)
            f.bind();await{f.controller.bitmap!=null};f.controller.foreground(false)
            assertNull(f.controller.bitmap);assertEquals(0,f.leases)
        }finally{f.close()}
    }
    @Test fun pressureEvictsOverlayWithoutRestartingWork(){
        val f=Fixture()
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            f.pressure!!.invoke();pump()
            assertNull(f.controller.bitmap);assertEquals(0,f.leases);assertEquals(1,f.provider.calls.size)
            repeat(10){f.bind();f.controller.viewport(1.5,true);f.controller.viewport(1.5,false)}
            pump(1000);assertEquals(1,f.provider.calls.size);assertTrue(f.controller.failed)
            f.controller.viewport(1.0);f.controller.viewport(1.5)
            await{f.controller.bitmap!=null};assertEquals(2,f.provider.calls.size)
        }finally{f.close()}
    }
    @Test fun explicitPressureBlocksRebindButForegroundReentryCanRetry(){
        val f=Fixture()
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            f.controller.releaseForPressure();assertNull(f.controller.bitmap);assertEquals(0,f.leases)
            repeat(10){f.bind();f.controller.viewport(1.6)};pump(1000)
            assertEquals(1,f.provider.calls.size)
            f.controller.foreground(false);f.controller.foreground(true)
            await{f.controller.bitmap!=null};assertEquals(2,f.provider.calls.size)
        }finally{f.close()}
    }
    @Test fun pressureBlockDoesNotPreventNewScientificRequest(){
        val f=Fixture()
        try {
            f.bind();f.controller.viewport(1.5);await{f.controller.bitmap!=null}
            f.controller.releaseForPressure()
            f.controller.bind(f.photo,f.params.copy(brightness=.2f),f.base,true)
            await{f.controller.bitmap!=null};assertEquals(2,f.provider.calls.size)
        }finally{f.close()}
    }
    @Test fun closeWaitsForNonCooperativeRenderThenClosesProvider(){
        val f=Fixture();val gate=CompletableDeferred<Unit>();f.provider.gate=gate
        f.bind();f.controller.viewport(1.5);await{f.controller.loading}
        f.close();assertFalse(f.provider.closed)
        gate.complete(Unit);await{f.provider.closed}
        assertTrue(f.provider.results.all{it.isRecycled});assertEquals(0,f.leases)
    }
}
