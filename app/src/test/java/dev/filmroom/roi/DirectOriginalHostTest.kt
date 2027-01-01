package dev.filmroom.roi

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.MotionEvent
import dev.filmroom.PreviewExperiment
import dev.filmroom.diagnostics.DetailTiming
import dev.filmroom.diagnostics.DetailAttemptKind
import dev.filmroom.diagnostics.DetailTimingSnapshot
import dev.filmroom.diagnostics.DetailTimingTerminal
import dev.filmroom.crop.CropSnapshot
import dev.filmroom.engine.DetailUnavailable
import dev.filmroom.engine.NativeWorkUnavailable
import dev.filmroom.engine.OriginalBuildProgress
import dev.filmroom.engine.OriginalRegionGrid
import dev.filmroom.imprint.ImprintPlan
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.io.PhotoLimits
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import dev.filmroom.ui.PhotoView
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs both owners and the real Canvas integration. No native or device timing assumptions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
class DirectOriginalHostTest {
    private fun advance(ms:Long)=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun await(predicate:()->Boolean) {
        repeat(1000) {advance(3);if(predicate())return;Thread.sleep(2)}
        error("Timed out")
    }
    private class Fixture : AutoCloseable {
        val app=RuntimeEnvironment.getApplication()
        val view=PhotoView(app)
        val source=PhotoSource(File("raw"),"original","image/x-adobe-dng",6144,8192,0,linearFile=File("raw.linear"))
        val params=EditorState(filmBorder=false,useGpu=true)
        val base=Bitmap.createBitmap(1152,1536,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.MAGENTA)}
        val fake=EditorDetailControllerTest.FakeProvider().apply{regionGrid=OriginalRegionGrid(448,448)}
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val frames=mutableListOf<Int>()
        var gate:CompletableDeferred<Unit>?=null
        var firstGate:CompletableDeferred<Unit>?=null
        var maxGate:CompletableDeferred<Unit>?=null
        var cancellations=0
        var handoffs=0
        var reads=0
        val zoom=ZoomFrameController(object:ZoomFrameProvider {
            override suspend fun prepareSource(photo:PhotoSource,revision:String){reads++}
            override suspend fun retireForOriginalDetail(){handoffs++;gate?.let{it.await()}}
            override suspend fun awaitDetailRetirement()=view.awaitDetailRetirement()
            override suspend fun render(photo:PhotoSource,parameters:EditorState,baseBitmap:Bitmap,edge:Int,automatic:Boolean):Bitmap {
                frames+=edge
                if(edge==2048)firstGate?.let{withContext(NonCancellable){it.await()}}
                if(edge==3072)maxGate?.let{withContext(NonCancellable){it.await()}}
                val size=PhotoLimits.fit(photo.originalWidth,photo.originalHeight,edge)
                return Bitmap.createBitmap(size.width,size.height,Bitmap.Config.ARGB_8888)
            }
            override fun cancel(){cancellations++}
            override fun close(){}
        },scope,{present()},{_,_->AutoCloseable{}},directViewport=view::canStartOriginal,
            warmViewport=view::canWarmOriginal)
        fun present(){
            view.presentZoomFrame(zoom.bitmap,zoom.ownsDetail,zoom.allowNativeDetail,zoom.allowFallbackWarmup,
                zoom.originalBase,zoom.interactionPaused,false)
        }
        init {
            view.layout(0,0,225,300)
            view.configureDetail(fake)
            view.onOriginalFailure=zoom::originalFailed
            view.onZoomViewportChanged=zoom::viewport
        }
        fun bind(photo:PhotoSource=source,parameters:EditorState=params,bitmap:Bitmap=base,
                 eligible:Boolean=true,compare:Boolean=false,exporting:Boolean=false,live:Boolean=false) {
            view.updatePresentation {
                view.bitmap=bitmap
                view.bindDetail(photo,parameters,eligible && !exporting,compare,presentedBorder=true)
                view.bindCrop(CropSnapshot.create(bitmap.width,bitmap.height,photo.originalWidth,photo.originalHeight,parameters.crop),
                    bitmap,parameters.crop,false){_,_->}
                zoom.bind(photo,parameters,bitmap,eligible,compare,exporting,idleUpgrade=!live,
                    viewportZoom=view.viewport.zoom,viewportMoving=view.zoomViewportMoving)
                present()
            }
        }
        fun deep(){view.restoreViewerState(floatArrayOf(4f,.5f,.5f));bind()}
        private var downTime=0L
        fun touch(action:Int){
            val now=android.os.SystemClock.uptimeMillis()
            if(action==MotionEvent.ACTION_DOWN)downTime=now
            val event=MotionEvent.obtain(downTime,now,action,110f,150f,0)
            try{view.onTouchEvent(event)}finally{event.recycle()}
        }
        override fun close(){gate?.complete(Unit);firstGate?.complete(Unit);maxGate?.complete(Unit);zoom.close();scope.cancel();view.close();base.recycle()}
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun refinedBaseIsTemporaryAndEveryVisiblePixelComesFromOriginalCells() {
        Fixture().use { f->
            val output=Bitmap.createBitmap(225,300,Bitmap.Config.ARGB_8888)
            try {
                f.deep()
                assertSame(f.base,f.zoom.originalBase)
                assertTrue(f.zoom.ownsDetail)
                assertNull(f.zoom.bitmap)
                f.view.draw(Canvas(output))
                assertEquals(Color.MAGENTA,output.getPixel(110,150))
                repeat(3) { index->
                    if(index>0)f.view.pan(27.0,-15.0)
                    await{f.view.detailStatus.phase==DetailPhase.Ready && f.view.detailStatus.readyCells>1}
                    f.view.draw(Canvas(output))
                    val pixels=IntArray(output.width*output.height)
                    output.getPixels(pixels,0,output.width,0,0,output.width,output.height)
                    assertTrue("hole or seam on pan $index",pixels.all{it==Color.GREEN})
                }
                advance(3_000)
                assertEquals(1,f.fake.openCalls)
                assertEquals(0,f.reads)
                assertTrue(f.frames.isEmpty())
                assertEquals(ORIGINAL_REGION_REVISION,f.view.detailKey?.algorithmRevision)
                f.bind(compare=true)
                assertNull(f.view.detailKey)
                f.view.draw(Canvas(output))
                assertEquals(Color.MAGENTA,output.getPixel(110,150))
            } finally {output.recycle()}
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun defaultCropWithPhotoDateAdmitsOriginalAndPreservesOnlyTheStampArea() {
        Fixture().use { f->
            val params=f.params.copy(imprint=ImprintSettings(dateStyle="contax_t2",manualDateTime="2026-12-31 15:10:00"))
            val plan=ImprintPlan.create(params.imprint,f.source.photoMetadata,f.base.width,f.base.height)
            val stamp=plan.stamps.single()
            val output=Bitmap.createBitmap(f.view.width,f.view.height,Bitmap.Config.ARGB_8888)
            try {
                f.view.bindImprint(plan)
                f.view.restoreViewerState(floatArrayOf(4f,1f,1f))
                f.bind(parameters=params)
                assertSame(f.base,f.zoom.originalBase)
                assertTrue(f.zoom.ownsDetail)
                await{f.view.detailStatus.phase==DetailPhase.Ready && f.view.detailStatus.readyCells>0}
                val key=checkNotNull(f.view.detailKey)
                assertEquals(ORIGINAL_REGION_REVISION,key.algorithmRevision)
                assertEquals(6144,key.virtualFullWidth)
                assertEquals(8192,key.virtualFullHeight)
                assertTrue(f.frames.isEmpty())
                f.view.draw(Canvas(output))
                val v=f.view.viewport
                val x=(v.left+(stamp.right-stamp.raster.width*.25)*v.imageWidth/plan.width).toInt()
                val y=(v.top+(stamp.top+stamp.bottom)*.5*v.imageHeight/plan.height).toInt()
                assertEquals(Color.MAGENTA,output.getPixel(x,y))
                assertEquals(Color.GREEN,output.getPixel(x,(v.top+stamp.top*v.imageHeight/plan.height).toInt()-2))
                assertEquals(Color.GREEN,output.getPixel(10,10))
            } finally {output.recycle()}
        }
    }

    @Test fun failedOpenFailedTileAndMissingActualDrawEachFallBackExactlyOnce() {
        for(mode in listOf("admission","tile","noDraw"))Fixture().use { f->
            when(mode){
                "admission"->f.fake.openFailure=NativeWorkUnavailable()
                "tile"->f.fake.tileFailure=DetailUnavailable("BUDGET_EXCEEDED")
            }
            f.deep()
            if(mode=="noDraw"){
                await{f.view.detailStatus.phase==DetailPhase.Ready && f.view.detailStatus.readyCells>0}
                assertTrue(f.frames.isEmpty())
                advance(2_500)
            }
            await{f.frames.size>=2}
            repeat(5){f.bind();f.view.pan(1.0,0.0)}
            advance(5_500)
            assertEquals(mode,listOf(2048,3072),f.frames)
            assertEquals(mode,1,f.fake.openCalls)
            assertEquals(3072,f.view.zoomFrame?.height)
            assertFalse(f.zoom.allowNativeDetail)
            assertNull(f.view.detailKey)
            assertNull(f.zoom.originalBase)
        }
    }
    @Test fun recentlyCompletedProofHasOneFrameWindowWithoutExtendingSlowIo() {
        assertEquals(0L,firstDrawGraceMs(null,2500,2500))
        assertEquals(0L,firstDrawGraceMs(2400,2500,2500))
        assertEquals(0L,firstDrawGraceMs(2501,2500,2500))
        assertEquals(77L,firstDrawGraceMs(2477,2500,2500))
        assertEquals(100L,firstDrawGraceMs(2500,2500,2500))
        assertEquals(8L,firstDrawGraceMs(2500,2500,8))
        Fixture().use { f->
            val epoch=android.os.SystemClock.uptimeMillis()
            f.view.configureDetail(object:EditorDetailProvider by f.fake {
                override suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession {
                    val progress=checkNotNull(currentCoroutineContext()[OriginalBuildProgress])
                    delay((epoch+2477-android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L))
                    progress.duringBuild { Unit }
                    return f.fake.openOriginal(source,parameters,initialRegion)
                }
            })
            f.deep()
            advance(2501)
            assertSame(f.base,f.zoom.originalBase)
            advance(110)
            assertNull(f.zoom.originalBase)
        }
    }
    @Test fun onlyAnActiveNativeBuildCanBorrowOneBoundedWatchdogExtension() {
        for(mode in listOf("waiting","resume","stuck","edit"))Fixture().use { f->
            val entered=CountDownLatch(1)
            val release=CountDownLatch(1)
            f.view.configureDetail(object:EditorDetailProvider by f.fake {
                override suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession {
                    val progress=checkNotNull(currentCoroutineContext()[OriginalBuildProgress])
                    withContext(Dispatchers.IO) {
                        fun block() {
                            entered.countDown()
                            check(release.await(10,TimeUnit.SECONDS))
                        }
                        if(mode=="waiting")block() else progress.duringBuild { block() }
                    }
                    return f.fake.openOriginal(source,parameters,initialRegion)
                }
            })
            try {
                f.deep()
                advance(80)
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                advance(2_500)
                if(mode=="waiting")assertNull(f.zoom.originalBase) else assertSame(f.base,f.zoom.originalBase)
                when(mode){
                    "resume"->{
                        release.countDown()
                        await{f.view.detailCacheBytes>0}
                        assertEquals(1,f.fake.openCalls)
                    }
                    "stuck"->{advance(5_000);assertNull(f.zoom.originalBase)}
                    "edit"->{f.zoom.setParameterEditing(true);assertNull(f.zoom.originalBase)}
                }
                // Even after the timeout, no replacement HD may own the lane
                // before this non-cooperative open actually returns.
                assertTrue(f.frames.isEmpty())
            } finally {release.countDown()}
        }
    }
    @Test fun validPixelsButTooManyCellsResumeHdWithoutWaitingForTheWatchdog() {
        Fixture().use { f->
            f.fake.regionGrid=OriginalRegionGrid(64,64)
            f.deep()
            // Decline immediately, well before the 2500 ms watchdog. The
            // replacement frame then waits on a real, off-main retirement.
            advance(100)
            assertNull(f.zoom.originalBase)
            await{f.frames.size>=2}
            assertEquals(listOf(2048,3072),f.frames)
            assertTrue(f.fake.sessions.single().calls.isEmpty())
            assertEquals(0L,f.view.detailCacheBytes)
        }
    }
    @Test fun unknownGpuCompletionNeverFallsBackToAnotherSubmission() {
        Fixture().use { f->
            f.fake.openFailure=DetailUnavailable("GPU_COMPLETION_UNCERTAIN")
            f.deep()
            repeat(6){advance(1000);f.bind()}
            assertEquals(DetailFailure.GpuCompletionUncertain,f.view.detailStatus.failure)
            assertFalse(f.zoom.allowNativeDetail);assertNull(f.zoom.originalBase)
            assertTrue(f.frames.isEmpty());assertEquals(1,f.fake.openCalls)
            f.view.resetZoom();advance(1000)
            assertTrue(f.frames.isEmpty())
        }
    }
    @Test fun directPromotionWaitsForZoomDrainAndRechecksCurrentViewport() {
        for(exit in listOf("keep","shrink","background","export"))Fixture().use { f->
            f.gate=CompletableDeferred()
            f.bind()
            f.view.pinch(1.5,100.0,100.0)
            assertEquals(1,f.reads)
            f.view.pinch(3.0,100.0,100.0)
            advance(1000)
            assertEquals(1,f.handoffs)
            assertFalse(f.zoom.allowNativeDetail)
            assertEquals(0,f.fake.openCalls)
            when(exit){
                "shrink"->f.view.pinch(.4,100.0,100.0)
                "background"->{f.view.setForeground(false);f.zoom.foreground(false)}
                "export"->f.bind(exporting=true)
            }
            f.gate!!.complete(Unit)
            advance(600)
            assertEquals(exit,if(exit=="keep")1 else 0,f.fake.openCalls)
            assertEquals(exit,if(exit=="shrink")listOf(2048) else emptyList(),f.frames)
        }
    }
    @Test fun pickerAndUntouchedSliderRetainOnlyOneBoundedPaidSession() {
        Fixture().use { f->
            f.deep()
            await{f.view.detailCacheBytes>0}
            val first=f.fake.sessions.single()
            f.zoom.setParameterEditing(true)
            assertNull(f.view.detailKey)
            advance(1500)
            f.zoom.setParameterEditing(false)
            assertSame(first.key,f.view.detailKey)
            f.zoom.setPickerCovered(true)
            assertEquals(DetailPhase.Paused,f.view.detailStatus.phase)
            advance(500)
            f.zoom.setPickerCovered(false)
            assertSame(first.key,f.view.detailKey)
            f.zoom.setPickerCovered(true)
            repeat(5){advance(450);f.bind()}
            await{first.closed}
            assertEquals(0L,f.view.detailCacheBytes)
            assertEquals(1,f.fake.openCalls)
            f.zoom.setPickerCovered(false)
            await{f.fake.openCalls==2}
            f.zoom.setParameterEditing(true)
            f.bind(parameters=f.params.copy(brightness=.2f),eligible=false)
            assertNull(f.view.detailKey)
            await{f.fake.sessions.last().closed}
            assertEquals(0L,f.view.detailCacheBytes)
        }
    }
    @Test fun quickStaleAndComposedUnderlaysCannotAuthorizeDirectOriginal() {
        Fixture().use { f->
            f.deep()
            val other=Bitmap.createBitmap(384,512,Bitmap.Config.ARGB_8888)
            try {
                assertTrue(f.view.canStartOriginal(f.source,f.params,f.base))
                assertFalse(f.view.canStartOriginal(f.source,f.params.copy(brightness=.1f),f.base))
                assertFalse(f.view.canStartOriginal(f.source,f.params,other))
                f.bind(bitmap=other)
                assertNull(f.zoom.originalBase)
                f.bind(parameters=f.params.copy(filmBorder=true,filmBorderStage=1))
                assertNull(f.zoom.originalBase)
                f.bind(live=true)
                assertNull(f.zoom.originalBase)
                f.bind(eligible=false)
                assertNull(f.zoom.originalBase)
                f.bind(compare=true)
                assertNull(f.zoom.originalBase)
                f.bind(exporting=true)
                assertNull(f.zoom.originalBase)
                f.bind()
                assertSame(f.base,f.zoom.originalBase)
                f.view.pinch(.75,110.0,150.0) // 50 MP at 3x still exceeds the sample cap.
                assertNull(f.zoom.originalBase)
                advance(1000)
                assertEquals(listOf(2048,3072),f.frames)
                assertTrue(f.fake.initialRegions.size<=1) // at most a hidden HD prewarm
                assertNull(f.view.detailKey)
            } finally {other.recycle()}
        }
    }
    @Test fun sustainedInwardRawPinchWarmsLatestPositionWithoutDispatchingVisibleWork() {
        for(outcome in listOf("promote","reverse","busy","nonLinear","power"))Fixture().use { f->
            val photo=if(outcome=="nonLinear")PhotoSource(File("jpeg"),"jpeg","image/jpeg",6144,8192,0) else f.source
            f.view.restoreViewerState(floatArrayOf(4f,.5f,.5f))
            var focus:Pair<Double,Double>?=3000.0 to 4200.0
            val provider=object:EditorDetailProvider by f.fake {override fun prefetchAllowed()=outcome!="power"}
            val c=EditorDetailController(provider,f.view.viewport,{},retryIdle={outcome!="busy"},warmFocus={focus})
            try {
                c.bind(photo,f.params,true,originalGrid=true,directOriginal=true,moving=true)
                advance(60)
                assertEquals(0,f.fake.openCalls)
                if(outcome=="reverse")focus=null
                f.view.viewport.drag(15.0,12.0)
                c.demand(true)
                advance(45)
                if(outcome=="promote"){
                    val session=f.fake.sessions.single()
                    assertEquals(f.view.viewport.visibleRect(session.key),f.fake.initialRegions.single())
                    assertTrue(session.calls.isEmpty())
                    assertNull(c.key)
                }else assertTrue(f.fake.sessions.isEmpty())
                c.demand(false)
                await{c.cacheBytes>0}
                assertEquals(1,f.fake.openCalls)
            }finally{c.close()}
        }
    }

    @Test fun inwardPinchBorrowsTheExistingSettleThenPromotesOnTheRealFootprint() {
        Fixture().use { f->
            f.bind()
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(2.25,105.0,145.0)
            advance(40)
            assertEquals(0,f.fake.openCalls)
            f.view.pinch(1.08,80.0,98.0)
            advance(30)
            val session=f.fake.sessions.single()
            val hint=checkNotNull(f.fake.initialRegions.single()).sampleRect(session.key)
            assertTrue(dev.filmroom.engine.originalSampleFits(hint.width,hint.height))
            assertTrue(session.calls.isEmpty());assertNull(f.view.detailKey)
            f.touch(MotionEvent.ACTION_UP)
            advance(160)
            // Even 3x is too large for this 50 MP viewport. The hint must
            // never be treated as a request to draw its predicted rectangle.
            f.view.pinch(1.25,100.0,145.0)
            advance(20)
            assertTrue(session.calls.isEmpty());assertNull(f.view.detailKey)
            f.view.pinch(1.4,100.0,145.0)
            await{f.view.detailCacheBytes>0}
            assertSame(session.key,f.view.detailKey)
            assertEquals(1,f.fake.openCalls);assertTrue(f.frames.isEmpty())
        }
    }
    @Test fun paid2048StaysVisibleAndStableMediumZoomResumes3072OnlyAfterOriginalDrains() {
        Fixture().use { f->
            val retire=CompletableDeferred<Unit>()
            try {
                f.bind()
                f.view.pinch(2.4,110.0,145.0)
                advance(250)
                assertEquals(listOf(2048),f.frames)
                val mid=checkNotNull(f.view.zoomFrame)
                advance(80)
                val session=f.fake.sessions.single()
                session.retirementGate=retire
                repeat(6){f.bind();advance(180)}
                await{session.closed}
                assertSame(mid,f.view.zoomFrame);assertFalse(mid.isRecycled)
                assertEquals(listOf(2048),f.frames);assertTrue(session.calls.isEmpty())
                retire.complete(Unit)
                await{f.view.zoomFrame?.height==3072}
                repeat(3){f.bind();advance(300)}
                assertEquals(listOf(2048,3072),f.frames)
                assertEquals(1,f.fake.openCalls)
                f.view.pinch(1.8,110.0,145.0)
                await{f.view.detailCacheBytes>0}
                assertEquals(2,f.fake.openCalls)
            }finally{retire.complete(Unit)}
        }
    }
    @Test fun running3072YieldsOnlyToInwardMotionAfterNativeDrain() {
        Fixture().use { f->
            f.maxGate=CompletableDeferred()
            f.bind()
            f.view.pinch(2.0,110.0,145.0)
            advance(400)
            val mid=checkNotNull(f.view.zoomFrame)
            assertEquals(listOf(2048,3072),f.frames)
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(1.01,110.0,145.0)
            advance(120)
            assertEquals(0,f.cancellations)
            f.view.pinch(1.2,110.0,145.0)
            advance(120)
            assertEquals(1,f.cancellations)
            assertEquals(0,f.fake.openCalls);assertSame(mid,f.view.zoomFrame)
            f.maxGate!!.complete(Unit)
            advance(100)
            val session=f.fake.sessions.single()
            assertSame(mid,f.view.zoomFrame);assertTrue(session.calls.isEmpty())
            f.touch(MotionEvent.ACTION_UP)
            advance(540)
            f.view.pinch(1.8,110.0,145.0)
            await{f.view.detailCacheBytes>0}
            assertSame(session.key,f.view.detailKey)
            assertEquals(1,f.fake.openCalls);assertEquals(listOf(2048,3072),f.frames)
        }
    }
    @Test fun deepInwardPinchSkippingThePredictionWindowYieldsEitherTierAndWarmsOnlyAfterDrain() {
        for(edge in listOf(2048,3072))Fixture().use { f->
            val gate=CompletableDeferred<Unit>()
            if(edge==2048)f.firstGate=gate else f.maxGate=gate
            f.bind()
            f.view.pinch(if(edge==2048)1.5 else 2.0,110.0,145.0)
            advance(300)
            assertEquals(edge,f.frames.last())
            val underlay=f.view.zoomFrame
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(if(edge==2048)2.8 else 2.1,110.0,145.0)
            advance(150)
            assertEquals(1,f.cancellations)
            assertEquals(0,f.fake.openCalls)
            assertSame(underlay,f.view.zoomFrame)
            gate.complete(Unit)
            advance(150)
            val session=f.fake.sessions.single()
            assertTrue(session.calls.isEmpty())
            assertNull(f.view.detailKey)
            assertSame(underlay,f.view.zoomFrame)
            f.touch(MotionEvent.ACTION_UP)
            await{f.view.detailCacheBytes>0}
            assertSame(session.key,f.view.detailKey)
            assertEquals(1,f.fake.openCalls)
            assertEquals(edge,f.frames.last())
        }
    }
    @Test fun earlyWarmupHonorsDirectionPowerAndInteractionBoundaries() {
        for(exit in listOf("power","reverse","pan","cancel","pressure","edit","background","export","change"))Fixture().use { f->
            if(exit=="power")f.view.configureDetail(object:EditorDetailProvider by f.fake {
                override fun prefetchAllowed()=false
            })
            f.bind()
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(2.3,90.0,105.0)
            advance(32)
            when(exit) {
                "reverse"->f.view.pinch(.96,110.0,145.0)
                "pan"->f.view.pan(2.0,4.0)
                "cancel"->f.touch(MotionEvent.ACTION_CANCEL)
                "pressure"->f.zoom.releaseForPressure()
                "edit"->f.zoom.setParameterEditing(true)
                "background"->{f.view.setForeground(false);f.zoom.foreground(false)}
                "export"->f.bind(exporting=true)
                "change"->f.bind(parameters=f.params.copy(brightness=.5f))
            }
            advance(160)
            assertEquals(exit,0,f.fake.openCalls)
            assertNull(f.view.detailKey)
        }
    }

    @Test fun predictedBudgetMissDoesNotBlacklistDirectDemandOrRetryHiddenWork() {
        Fixture().use { f->
            f.fake.openFailure=DetailUnavailable("BUDGET_EXCEEDED")
            f.bind()
            f.view.pinch(2.4,90.0,105.0)
            advance(330)
            assertEquals(1,f.fake.openCalls)
            assertNull(f.view.detailKey);assertEquals(2048,f.view.zoomFrame?.height)
            f.fake.openFailure=null
            f.view.pinch(1.8,100.0,145.0)
            await{f.view.detailCacheBytes>0}
            assertEquals(2,f.fake.openCalls)
            assertEquals(listOf(2048),f.frames)
        }
    }
    @Test fun sameRectUpDuringSettleDoesNotLoseTheWarmRequest() {
        Fixture().use { f->
            f.bind()
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(2.3,110.0,140.0)
            advance(30)
            f.touch(MotionEvent.ACTION_UP)
            advance(40)
            val session=f.fake.sessions.single()
            assertTrue(session.calls.isEmpty());assertNull(f.view.detailKey)
            f.view.pinch(1.8,100.0,145.0)
            await{f.view.detailCacheBytes>0}
            assertSame(session.key,f.view.detailKey)
            assertTrue(f.frames.isEmpty())
        }
    }
    @Test fun nestedPresentationCannotReadBeforeTheOldOriginalLeaseDrains() {
        Fixture().use { f->
            val gate=CompletableDeferred<Unit>()
            try {
                f.deep()
                await{f.view.detailCacheBytes>0}
                val session=f.fake.sessions.single()
                session.retirementGate=gate
                f.view.updatePresentation {
                    f.view.restoreViewerState(floatArrayOf(1.5f,.5f,.5f))
                    f.bind()
                    assertEquals(0,f.reads)
                }
                await{session.closed}
                advance(500)
                assertEquals(0,f.reads);assertTrue(f.frames.isEmpty())
                gate.complete(Unit)
                await{f.frames==listOf(2048)}
                assertEquals(1,f.reads)
            }finally{gate.complete(Unit)}
        }
    }
    @Test fun hiddenUnknownGpuCompletionRevokesBothGrantsWithoutLosing2048() {
        Fixture().use { f->
            f.fake.openFailure=DetailUnavailable("GPU_COMPLETION_UNCERTAIN")
            f.bind()
            f.view.pinch(2.4,90.0,105.0)
            advance(400)
            val mid=checkNotNull(f.view.zoomFrame)
            assertEquals(2048,mid.height)
            f.fake.openFailure=null
            f.view.pinch(1.8,100.0,130.0)
            repeat(3){f.bind();advance(1000)}
            assertSame(mid,f.view.zoomFrame);assertNull(f.zoom.originalBase)
            assertFalse(f.zoom.allowNativeDetail)
            assertEquals(DetailFailure.GpuCompletionUncertain,f.view.detailStatus.failure)
            assertEquals(1,f.fake.openCalls);assertEquals(listOf(2048),f.frames)
        }
    }
    @Test fun validatedUpNeedsOnlyOneQuietFrameForAColdOpen() {
        for(cancelled in listOf(false,true))Fixture().use { f->
            f.bind()
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(4.0,110.0,145.0)
            f.touch(if(cancelled)MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
            advance(12)
            assertEquals(0,f.fake.openCalls)
            advance(10)
            assertEquals(if(cancelled)0 else 1,f.fake.openCalls)
            advance(40)
            assertEquals(1,f.fake.openCalls)
            assertTrue(f.frames.isEmpty())
        }
    }
    @Test fun visibleGestureClockIncludesThePendingNativeHandoff() {
        Fixture().use { f->
            f.gate=CompletableDeferred()
            f.bind()
            f.view.pinch(1.4,110.0,140.0)
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(3.0,100.0,130.0)
            assertNull(f.view.visibleGestureAtMs())
            val up=android.os.SystemClock.elapsedRealtime()
            f.touch(MotionEvent.ACTION_UP)
            advance(300)
            assertEquals(up,f.view.visibleGestureAtMs())
            assertEquals(0,f.fake.openCalls)
            f.gate!!.complete(Unit)
            await{f.view.detailCacheBytes>0}
            assertEquals(up,f.view.visibleGestureAtMs())
            f.touch(MotionEvent.ACTION_DOWN)
            assertNull(f.view.visibleGestureAtMs())
        }
    }
    @Test fun cancelledWarmOpenCanStillQuarantineAGpuBefore3072TakesTheLane() {
        for(outcome in listOf("GPU_COMPLETION_UNCERTAIN","BUDGET_EXCEEDED","cancel","late"))Fixture().use { f->
            val gate=CompletableDeferred<Unit>()
            var entered=0
            try {
                f.view.configureDetail(object:EditorDetailProvider by f.fake {
                    override suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession {
                        entered++
                        withContext(NonCancellable){gate.await()}
                        return when(outcome){
                            "late"->f.fake.openOriginal(source,parameters,initialRegion)
                            "cancel"->throw CancellationException("preempted")
                            else->throw DetailUnavailable(outcome)
                        }
                    }
                })
                f.bind()
                f.view.pinch(2.4,110.0,145.0)
                advance(1500)
                assertEquals(1,entered)
                assertEquals(listOf(2048),f.frames)
                gate.complete(Unit)
                if(outcome=="GPU_COMPLETION_UNCERTAIN"){
                    repeat(4){advance(400);f.bind()}
                    assertEquals(listOf(2048),f.frames);assertFalse(f.zoom.allowNativeDetail)
                    assertEquals(DetailFailure.GpuCompletionUncertain,f.view.detailStatus.failure)
                }else{
                    await{f.frames==listOf(2048,3072)}
                    assertTrue(f.zoom.allowNativeDetail)
                    assertTrue(f.fake.sessions.all{it.closed && it.calls.isEmpty()})
                }
                assertEquals(1,entered)
            }finally{gate.complete(Unit)}
        }
    }
    @Test fun gestureClockNeverSurvivesCancellationOrAChangedPresentation() {
        for(exit in listOf("cancel","footprint","focus","picker","edit","export","photo","parameter","background","pan"))Fixture().use { f->
            f.bind()
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(if(exit=="footprint")3.0 else 4.0,100.0,145.0)
            if(exit=="focus")f.view.onWindowFocusChanged(false)
            f.touch(if(exit=="cancel")MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
            if(exit !in setOf("cancel","footprint","focus"))assertNotNull(exit,f.view.visibleGestureAtMs())
            when(exit){
                "picker"->{f.zoom.setPickerCovered(true);f.zoom.setPickerCovered(false)}
                "edit"->{f.zoom.setParameterEditing(true);f.zoom.setParameterEditing(false)}
                "export"->f.bind(exporting=true)
                "photo"->f.bind(photo=PhotoSource(File("new"),"other","image/dng",6144,8192,0,linearFile=File("new.raw")))
                "parameter"->f.bind(parameters=f.params.copy(brightness=.5f))
                "background"->{f.view.setForeground(false);f.view.setForeground(true)}
                "pan"->f.view.pan(3.0,2.0)
            }
            assertNull(exit,f.view.visibleGestureAtMs())
        }
    }
    @Test fun visibleOpenWaitsBeforePlanningAndKeepsItsFirstDrawBudgetAfterLongExport()=runBlocking {
        for(exit in listOf("keep","close","background","different")) Fixture().use { f ->
            f.view.restoreViewerState(floatArrayOf(4f,.5f,.5f))
            val failures=mutableListOf<DetailFailure>()
            val c=EditorDetailController(f.fake,f.view.viewport,{},originalFailed={failures+=it})
            try {
                dev.filmroom.engine.ExportWorkAdmissions.withQueueActivity {
                    c.bind(f.source,f.params,true,originalGrid=true,directOriginal=true)
                    advance(8000)
                    assertEquals(0,f.fake.openCalls)
                    assertTrue(failures.isEmpty())
                    when(exit) {
                        "close" -> c.close()
                        "background" -> c.foreground(false)
                        "different" -> c.bind(null,f.params,false,originalGrid=true,directOriginal=true)
                    }
                }
                advance(600)
                assertEquals(if(exit=="keep")1 else 0,f.fake.openCalls)
                assertTrue(failures.isEmpty())
                if(exit=="keep")assertNotNull(c.key)
            } finally { if(exit!="close")c.close() }
        }
    }

    @Test fun visibleDemandWaitsForQueueTailAndRetirementCancelsRetry() = runBlocking {
        for (retire in listOf(false,true)) Fixture().use { f ->
            f.view.restoreViewerState(floatArrayOf(4f,.5f,.5f))
            val failures=mutableListOf<DetailFailure>()
            val c=EditorDetailController(f.fake,f.view.viewport,{},originalFailed={failures+=it},awaitIdle={true})
            try {
                f.fake.openFailure=DetailUnavailable("WORKER_BUSY")
                c.bind(f.source,f.params,true,originalGrid=true,directOriginal=true)
                // Race an export into the 24 ms backoff after the first busy
                // opener. The normal preflight wait has already completed.
                advance(50)
                assertEquals(1,f.fake.openCalls)
                dev.filmroom.engine.ExportWorkAdmissions.withQueueActivity {
                    advance(5000)
                    assertEquals(1,f.fake.openCalls)
                    assertTrue(failures.isEmpty())
                    f.fake.openFailure=null
                    if(retire)c.close()
                }
                advance(600)
                assertEquals(if(retire)1 else 2,f.fake.openCalls)
                assertTrue(failures.isEmpty())
                if(!retire)assertNotNull(c.key)
            } finally { if(!retire)c.close() }
        }
    }
    @Test fun transientContentionUsesReleaseNotificationsAndCapsRetries() {
        for(stuck in listOf(false,true))Fixture().use { f->
            f.view.restoreViewerState(floatArrayOf(4f,.5f,.5f))
            var signals=0
            val failures=mutableListOf<DetailFailure>()
            val c=EditorDetailController(f.fake,f.view.viewport,{},originalFailed={failures+=it},
                awaitIdle={signals++;if(!stuck)f.fake.openFailure=null;true})
            try {
                f.fake.openFailure=DetailUnavailable("WORKER_BUSY")
                c.bind(f.source,f.params,true,originalGrid=true,directOriginal=true)
                advance(600)
                if(stuck){
                    assertEquals(2,signals);assertEquals(3,f.fake.openCalls)
                    assertEquals(listOf(DetailFailure.WorkerBusy),failures)
                    advance(30_000);assertEquals(3,f.fake.openCalls)
                } else {
                    assertEquals(1,signals);assertEquals(2,f.fake.openCalls)
                    assertNotNull(c.key);assertTrue(failures.isEmpty())
                }
            } finally {c.close()}
        }
    }
    @Test fun viewportPlanningCoalescesMovesAndFlushesCancelImmediately() {
        val activity=Robolectric.buildActivity(Activity::class.java).setup()
        val view=PhotoView(activity.get())
        try {
            activity.get().setContentView(view)
            view.layout(0,0,360,480)
            view.configureDetail(EditorDetailControllerTest.FakeProvider())
            view.pinch(4.0,180.0,240.0)
            val events=mutableListOf<Boolean>()
            view.onZoomViewportChanged={_,moving->events+=moving}
            fun event(action:Int,t:Long,x:Float) {
                val e=MotionEvent.obtain(100,t,action,x,200f,0)
                try{view.onTouchEvent(e)}finally{e.recycle()}
            }
            event(MotionEvent.ACTION_DOWN,100,160f)
            repeat(20){event(MotionEvent.ACTION_MOVE,101L+it,160f+it)}
            assertTrue(view.viewport.centerX<.5)
            assertEquals(listOf(true),events)
            event(MotionEvent.ACTION_CANCEL,130,180f)
            assertEquals(listOf(true,false),events)
            advance(32)
            assertEquals(1,events.count{it})
        } finally {view.close();activity.pause().stop().destroy()}
    }
    @Test fun admissionIncludesBothSamplingGuttersAndFocalPredictionStaysInsideImage() {
        val source=PhotoSource(File("wide"),"wide","image/jpeg",8192,6144,0)
        fun fits(rect:PixelRect)=originalVisibleRegion(source){rect}!=null
        assertTrue(fits(PixelRect(1,1,4095,1151))) // 4096 × 1152
        assertFalse(fits(PixelRect(1,1,4096,1151)))
        assertFalse(fits(PixelRect(1,1,4095,1152)))
        assertTrue(fits(PixelRect(0,0,4095,1151)))
        assertFalse(fits(PixelRect(-1,0,100,100)))
        val current=PixelRect(300,550,5300,4350)
        val centered=current.warmHint(2.0)
        val predicted=current.warmHint(2.0,5100.0 to 800.0)
        assertTrue(current.covers(predicted))
        assertTrue(predicted.top<centered.top && predicted.left>centered.left)
        assertEquals(centered.width,predicted.width)
        assertEquals(centered.height,predicted.height)
    }

    @Test fun rapidTransitionSkipsOnlyTheUnusedHdSourceRead() {
        for(stop in listOf(false,true))Fixture().use { f->
            f.bind()
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(1.6,110.0,145.0)
            advance(12)
            assertEquals(0,f.reads)
            if(!stop)f.view.pinch(2.8,110.0,145.0)
            f.touch(MotionEvent.ACTION_UP)
            if(stop) {
                advance(300)
                assertEquals(1,f.reads)
                assertEquals(listOf(2048),f.frames)
            } else {
                await{f.view.detailCacheBytes>0}
                assertEquals(0,f.reads)
                assertTrue(f.frames.isEmpty())
            }
        }
    }
    @Test fun onlyShortNearPeakPinchJitterKeepsTheWarmFocus() {
        assertTrue(preserveInwardFocus(3.0,2.99,30,2.0,-3.0,8.0))
        assertFalse(preserveInwardFocus(3.0,2.94,30,2.0,-3.0,8.0))
        assertFalse(preserveInwardFocus(3.0,2.99,81,2.0,-3.0,8.0))
        assertFalse(preserveInwardFocus(3.0,2.99,30,7.0,-7.0,8.0))
        Fixture().use { f->
            f.bind()
            f.touch(MotionEvent.ACTION_DOWN)
            f.view.pinch(2.35,110.0,145.0)
            advance(30)
            f.view.pinch(.998,110.0,145.0)
            advance(40)
            assertEquals(1,f.fake.openCalls)
            assertTrue(f.fake.sessions.single().calls.isEmpty())
        }
    }
    @Test fun onlyValidUpCanCorrectAStillBuildingOriginalProof() {
        Fixture().use { f->
            val gate=CompletableDeferred<Unit>()
            var build:OriginalBuildProgress?=null
            f.view.configureDetail(object:EditorDetailProvider by f.fake {
                override suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession {
                    build=currentCoroutineContext()[OriginalBuildProgress]
                    gate.await()
                    return f.fake.openOriginal(source,parameters,initialRegion)
                }
            })
            try {
                f.bind()
                f.touch(MotionEvent.ACTION_DOWN)
                f.view.pinch(2.4,85.0,110.0)
                advance(80)
                val sender=OriginalBuildProgress.Publisher(checkNotNull(build))
                val sent=mutableListOf<Pair<Int,Int>>()
                fun poll()=sender.poll{x,y->sent+=x to y;true}
                f.view.pinch(2.0,128.0,200.0)
                poll();assertTrue(sent.isEmpty())
                f.touch(MotionEvent.ACTION_UP)
                poll();poll()
                val region=checkNotNull(originalVisibleRegion(f.source,visibleRegion=f.view.viewport::visibleRect))
                assertEquals(listOf((region.left+region.width/2) to (region.top+region.height/2)),sent)
                f.touch(MotionEvent.ACTION_DOWN)
                poll()
                assertEquals(-1 to -1,sent.last())
                f.touch(MotionEvent.ACTION_CANCEL)
                poll();assertEquals(2,sent.size)
            } finally {gate.complete(Unit)}
        }
    }
    @Test fun proofUpdatesCoalesceRetryContentionAndTolerateAnOlderBridge() {
        val progress=OriginalBuildProgress()
        val sender=OriginalBuildProgress.Publisher(progress)
        val sent=mutableListOf<Pair<Int,Int>>()
        fun poll(ok:Boolean)=sender.poll{x,y->sent+=x to y;ok}
        progress.target(1,2);progress.target(3,4)
        poll(false);poll(true);poll(true)
        progress.retract();poll(true);poll(true)
        assertEquals(listOf(3 to 4,3 to 4,-1 to -1),sent)
        progress.target(0,0)
        sender.poll{_,_->throw UnsatisfiedLinkError()}
        poll(true)
        assertEquals(3,sent.size)
    }
    @Test fun testHooksCannotDriveTheOrdinaryEditor() {
        Fixture().use { f->
            f.bind()
            assertFalse(f.view.testViewport(6.0))
            assertEquals(1.0,f.view.viewport.zoom,0.0)
            assertNull(f.zoom.testSettledEdge)
            f.view.forEachTestTile{fail("editor output escaped")}
        }
    }

    @Test fun coldSourceEvictionPreservesReadersAndAllowsTheNextDecode()=runBlocking {
        val cache=dev.filmroom.io.DetailGridCache(original=true,enqueueCleanup={it()})
        var builds=0
        var releases=0
        suspend fun acquire()=cache.acquire("photo") {
            builds++
            dev.filmroom.io.DetailGridCache.Built(
                dev.filmroom.io.DetailSource(2048,1536,"source","grid","test") { releases++ }
            ){true}
        }.source
        try {
            val old=acquire()
            acquire().use{assertTrue(it.cacheHit)}
            cache.evictOriginal()
            assertEquals(0,releases)
            acquire().use{assertFalse(it.cacheHit)}
            assertEquals(2,builds)
            old.close()
            assertEquals(1,releases)
            cache.evictOriginal()
            assertEquals(2,releases)
            cache.evictOriginal()
            assertEquals(2,releases)
        } finally {cache.close()}
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun benchGestureDrainsAndReopensWithRealCanvasAndNoJni() {
        // Only the product app-ID and native arm switch are bypassed. Keep the
        // production Main-thread, eligibility, worker, draw and observer paths.
        val flag=PreviewExperiment::class.java.getDeclaredField("running").apply{isAccessible=true}
        val output=Bitmap.createBitmap(225,300,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(output)
        flag.setBoolean(null,true)
        try {
            Fixture().use { f->
                f.view.configureDetail(object:EditorDetailProvider by f.fake {
                    override suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession {
                        val token=checkNotNull(currentCoroutineContext()[DetailTiming]).context
                        val delegate=f.fake.openOriginal(source,parameters,initialRegion)
                        return object:EditorDetailSession by delegate { override val diagnosticContext=token }
                    }
                })
                fun runOnMain(block:suspend ()->Unit) {
                    var failure:Throwable?=null
                    val task=f.scope.launch{try{block()}catch(t:Throwable){failure=t}}
                    await{task.isCompleted}
                    failure?.let{throw it}
                }
                val draws=mutableListOf<DetailTimingSnapshot>()
                var panAccepted=false
                PreviewViewportEvents.listener={event->
                    if(event.kind==DetailAttemptKind.VIEWPORT && event.terminal==DetailTimingTerminal.DRAW_CALLBACK) {
                        draws.add(event)
                        if(draws.size==1)panAccepted=f.view.testViewport(6.0,panX=.14)
                    }
                }
                f.bind()
                runOnMain{f.view.resetTestViewport(f.zoom,coldSource=true)}
                assertTrue(f.view.testViewport(6.0))
                await{f.view.draw(canvas);draws.size>=2}
                assertTrue(panAccepted)
                assertEquals(draws.first().context,draws.last().context)
                assertNotEquals(draws.first().viewportRevision,draws.last().viewportRevision)
                assertTrue(draws.all{"detailUpToCompleteMs" in it.fields()})
                assertNull(draws.last().visibleRequest)
                assertEquals(true,draws.last().fields()["detailPan"])
                var tiles=0
                f.view.forEachTestTile{tiles++}
                assertTrue(tiles>0)
                assertTrue(f.view.testViewport(1.0))
                f.zoom.releaseForPressure()
                f.view.releaseDetail()
                runOnMain{f.view.resetTestViewport(f.zoom)}
                assertEquals(0L,f.view.detailCacheBytes)
                assertTrue(f.fake.sessions.all{it.closed})
                f.firstGate=CompletableDeferred()
                assertTrue(f.view.testViewport(2.0))
                assertFalse(f.zoom.testRendering)
                advance(280)
                assertTrue(f.zoom.testRendering)
                assertNull(f.zoom.testSettledEdge)
                f.firstGate!!.complete(Unit)
                await{f.zoom.testSettledEdge==3072}
                var drawn=0
                f.view.onTestHdDraw={edge,_->drawn=edge}
                f.view.draw(canvas)
                assertEquals(3072,drawn)
                runOnMain{f.view.resetTestViewport(f.zoom)}
                runOnMain{check(f.view.testWarmViewport(6.0,.41,.55))}
                await{f.view.draw(canvas);draws.size>=3}
                assertNotEquals(draws.first().context,draws.last().context)
                assertTrue("detailUpToCompleteMs" in draws.last().fields())
            }
        } finally {
            PreviewViewportEvents.listener=null
            flag.setBoolean(null,false)
            output.recycle()
        }
    }
}
