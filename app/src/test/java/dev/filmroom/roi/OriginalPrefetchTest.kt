package dev.filmroom.roi

import android.os.Looper
import dev.filmroom.diagnostics.*
import dev.filmroom.engine.DetailUnavailable
import dev.filmroom.engine.NativeWorkUnavailable
import dev.filmroom.engine.OriginalRegionGrid
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class OriginalPrefetchTest {
    private val key=RenderKey("photo","params",ORIGINAL_REGION_REVISION,"data","map",8192,6144)
    private val grid=OriginalRegionGrid(64,64)
    private val cell=PixelRect(256,256,320,320)
    private val bytes=cell.outputBytes(key)
    private val worker=ProgressiveTilesTest.Controlled()
    private val fake=ProgressiveTilesTest.Fake()
    private fun advance(ms:Long)=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test fun visibleChainDrainsWithoutMainAndRetiringEveryPostNeverPublishesStalePixels() {
        val tight=grid.copy(patchOnly=true)
        val s=RegionScheduler(fake,12*bytes,worker,tight)
        val view=PixelRect(256,256,448,448)
        s.update(key,view)
        assertEquals(1,worker.tasks.size)
        worker.runWithoutPublication()
        assertEquals(9,fake.calls.size)
        assertEquals(9,fake.calls.distinct().size)
        assertTrue(fake.calls.sumOf { it.outputBytes(key) } <= s.byteBudget)
        assertTrue(fake.calls.first().covers(PixelRect(352,352,353,353)))
        assertEquals(0,s.drawableCount)
        val fresh=key.copy(parametersRevision="replacement")
        s.update(fresh,cell)
        advance(1)
        assertTrue(fake.results.all{it.bitmap.isRecycled})
        assertEquals(0,s.drawableCount)
        assertEquals(1,worker.tasks.size)
        worker.drain()
        assertEquals(fresh,s.drawableTiles().single().key)
        assertTrue(s.ready)
        s.close()
    }

    @Test fun workerReportsOnlyDispatchWaitNotPredecessors() {
        var now=0L
        val records=mutableListOf<DetailTimingSnapshot>()
        val provider=object:TileProvider by fake {
            override fun startTiming()=DetailTiming(DetailAttemptKind.REGION,7L,now={now},record=records::add)
            override fun renderTimed(key:RenderKey,rect:PixelRect,cancelled:()->Boolean,timing:DetailTiming?):TileResult {
                timing!!.mark(DetailTimingPoint.WORKER_STARTED)
                now+=50L
                return fake.render(key,rect,cancelled).copy(diagnosticTiming=timing)
            }
        }
        val s=RegionScheduler(provider,12*bytes,worker,grid.copy(patchOnly=true))
        try {
            s.update(key,PixelRect(256,256,448,448))
            now=7L
            worker.next()
            assertTrue(s.ready)
            s.onTileDrawn()
            assertEquals(457L,now)
            assertEquals(7.0,records.single().nativeMetrics.getValue(DetailNativeMetric.WORKER_QUEUE_MS),0.0)
        } finally { s.close() }
    }

    @Test fun invalidOrUncertainFirstPatchNeverStartsItsFollower() {
        for(uncertain in listOf(true,false)) {
            var calls=0
            val provider=TileProvider{k,r,c->
                calls++
                if(uncertain)throw DetailUnavailable("GPU_COMPLETION_UNCERTAIN")
                fake.render(k,r,c).copy(quality=TileQuality.ApproximateTestOnly)
            }
            val s=RegionScheduler(provider,16*bytes,worker,grid.copy(patchOnly=true))
            s.update(key,PixelRect(256,256,448,448))
            worker.drain()
            assertEquals(1,calls)
            assertFalse(s.ready)
            assertEquals(0,s.drawableCount)
            if(uncertain)assertEquals(DetailFailure.GpuCompletionUncertain,detailFailure(s.lastFailure))
            else assertEquals(DetailFailure.InvalidResult,detailFailure(s.lastFailure))
            s.close()
        }
    }

    @Test fun visibleBusyTileWaitsForLongExportWithoutExhaustingRetries()=kotlinx.coroutines.runBlocking {
        var attempts=0
        val records=mutableListOf<DetailTimingSnapshot>()
        val provider=object:TileProvider {
            override fun startTiming()=DetailTiming(DetailAttemptKind.REGION,9L,record=records::add)
            override fun render(k:RenderKey,rect:PixelRect,cancelled:()->Boolean):TileResult {
                attempts++
                if(dev.filmroom.engine.ExportWorkAdmissions.prewarmBlocked)throw DetailUnavailable("WORKER_BUSY")
                return fake.render(k,rect,cancelled)
            }
        }
        val s=RegionScheduler(provider,12*bytes,worker,grid.copy(patchOnly=true))
        try {
            dev.filmroom.engine.ExportWorkAdmissions.withQueueActivity {
                s.update(key,cell)
                worker.drain()
                advance(5000)
                worker.drain()
                assertEquals(1,attempts)
                assertNull(s.lastFailure)
            }
            advance(10)
            worker.drain()
            assertTrue(s.ready)
            assertEquals(2,attempts)
            s.onTileDrawn()
            assertTrue(records.single().nativeMetrics.getValue(DetailNativeMetric.EXPORT_WAIT_MS)>=5000.0)
        } finally {s.close()}
    }

    @Test fun aPartlyDrawnViewportPreservesItsWithdrawalReasonWithoutInventingCompletion() {
        for(reason in listOf(DetailRetirementReason.SOURCE_CHANGED,DetailRetirementReason.BACKGROUND,
            DetailRetirementReason.MOTION,DetailRetirementReason.INTERACTION,DetailRetirementReason.CLOSED)) {
            val records=mutableListOf<DetailTimingSnapshot>()
            val provider=object:TileProvider {
                override fun startTiming()=DetailTiming(DetailAttemptKind.REGION,10L,record=records::add)
                override fun render(k:RenderKey,rect:PixelRect,cancelled:()->Boolean)=fake.render(k,rect,cancelled)
            }
            val s=RegionScheduler(provider,12*bytes,worker,grid.copy(patchOnly=true))
            s.update(key,cell.copy(right=448))
            worker.next()
            s.onTileDrawn(s.drawableTiles().first())
            when(reason){
                DetailRetirementReason.MOTION->s.setPaused(true)
                DetailRetirementReason.INTERACTION->s.yieldToInteraction()
                else->s.retire(reason)
            }
            s.close();worker.drain()
            val row=records.single { it.kind==DetailAttemptKind.VIEWPORT }
            assertEquals(reason,row.retirementReason)
            assertFalse("detailRequestToCompleteMs" in row.fields())
            assertEquals(reason,DetailTimingSnapshot.parse(row.fields().mapValues{it.value.toString()})!!.retirementReason)
        }
    }

    @Test fun busyIsBoundedAndKeepsAlreadyDisplayedPixels() {
        var remaining=1
        val provider=TileProvider{k,r,c->
            if(r!=cell && remaining-- > 0)throw DetailUnavailable("WORKER_BUSY")
            fake.render(k,r,c)
        }
        val s=RegionScheduler(provider,12*bytes,worker,grid.copy(patchOnly=true))
        s.update(key,cell);worker.drain()
        val old=s.drawableTiles().single()
        s.update(key,cell.copy(right=384))
        worker.next()
        advance(5)
        assertNull(s.lastError)
        assertSame(old,s.drawableTiles().single())
        worker.drain()
        assertTrue(s.ready)
        remaining=10
        s.update(key,cell.copy(right=448))
        repeat(8){worker.drain();advance(10)}
        assertEquals(6,remaining)
        assertEquals(DetailFailure.WorkerBusy,detailFailure(s.lastFailure))
        assertSame(old.bitmap,s.drawableTiles().first{it.coreRect==cell}.bitmap)
        s.close()
    }

    @Test fun stationaryFirstFrameUsesOnePredictionAndAdoptsExactInFlightHitWithoutRerender() {
        val s=RegionScheduler(fake,12*bytes,worker,grid.copy(patchOnly=true))
        s.update(key,cell);worker.drain();s.onTileDrawn();advance(250)
        worker.runWithoutPublication()
        val candidate=fake.results.last()
        s.setPaused(true) // ACTION_DOWN must not revoke a still-useful token.
        s.update(key,candidate.coreRect)
        s.setPaused(false)
        assertEquals(1,s.runningCount)
        advance(1)
        assertTrue(s.ready)
        assertSame(candidate,s.drawableTiles().single())
        assertFalse(candidate.bitmap.isRecycled)
        assertEquals(2,fake.calls.size)
        assertTrue(worker.tasks.isEmpty())
        s.close()
    }

    @Test fun powerOrHeatBlocksSpeculationOnlyAndColdStaticBatchCapsAtOne() {
        for(allow in listOf(true,false)){
            val provider=object:TileProvider by fake {override fun prefetchAllowed()=allow}
            val s=RegionScheduler(provider,12*bytes,worker,grid.copy(patchOnly=true))
            s.update(key,cell);worker.drain()
            val calls=fake.calls.size
            s.onTileDrawn();advance(250);worker.drain();advance(1000);worker.drain()
            assertEquals(calls+(if(allow)1 else 0),fake.calls.size)
            assertTrue(s.ready);assertEquals(cell,s.drawableTiles().single().coreRect)
            s.close()
        }
    }

    @Test fun editingCancelsQueuedOrUndeliveredWorkAndKeepsOnlyPublishedPixels() {
        for(posted in listOf(false,true)) {
            val f=ProgressiveTilesTest.Fake()
            val s=RegionScheduler(f,12*bytes,worker,grid.copy(patchOnly=true))
            s.update(key,cell);worker.drain()
            val center=s.drawableTiles().single()
            s.update(key,cell.copy(right=448))
            if(posted)worker.runWithoutPublication()
            s.yieldToInteraction()
            worker.drain();advance(5)
            assertTrue(f.results.drop(1).all{it.bitmap.isRecycled})
            assertSame(center,s.drawableTiles().single())
            assertFalse(center.bitmap.isRecycled)
            assertTrue(worker.tasks.isEmpty())
            assertNull(s.lastError)
            s.setPaused(false);worker.drain()
            assertTrue(s.ready)
            assertEquals(3,s.drawableCount)
            assertSame(center,s.drawableTiles().single{it.coreRect==cell})
            s.close()
        }
    }

    @Test fun editingRetiresIdlePrefetchEvenBeforeTheNextMove() {
        val s=RegionScheduler(fake,12*bytes,worker,grid.copy(patchOnly=true))
        s.update(key,cell);worker.drain()
        s.onTileDrawn();advance(250)
        worker.runWithoutPublication()
        s.yieldToInteraction()
        advance(1)
        assertTrue(fake.results.last().bitmap.isRecycled)
        s.setPaused(false)
        advance(500)
        assertTrue(s.ready && worker.tasks.isEmpty())
        assertEquals(bytes,s.cacheBytes)
        s.close()
    }

    @Test fun ninetyPercentDrawCountsOnlyDistinctVisibleAreaInOneFrame() {
        val records=mutableListOf<DetailTimingSnapshot>()
        val provider=object:TileProvider by fake {
            override fun startTiming()=DetailTiming(DetailAttemptKind.REGION,7L,record=records::add)
        }
        val s=RegionScheduler(provider,16*bytes,worker,grid.copy(patchOnly=true))
        s.update(key,PixelRect(256,256,576,384))
        worker.drain()
        val tiles=s.drawableTiles()
        assertEquals(10,tiles.size)
        tiles.forEach{s.onTileDrawn(it.copy())}
        s.onFrameDrawn()
        assertTrue(records.isEmpty())
        repeat(10){s.onTileDrawn(tiles.first())}
        s.onFrameDrawn()
        advance(5)
        assertTrue(records.isEmpty())
        tiles.dropLast(1).forEach{s.onTileDrawn(it)}
        s.onFrameDrawn()
        advance(5)
        assertTrue(records.isEmpty())
        tiles.forEach{s.onTileDrawn(it)}
        s.onFrameDrawn()
        val points=records.single().offsets
        assertTrue(points.getValue(DetailTimingPoint.CENTER_DRAW)<points.getValue(DetailTimingPoint.NINETY_DRAW))
        assertTrue(points.getValue(DetailTimingPoint.NINETY_DRAW)<points.getValue(DetailTimingPoint.FIRST_DRAW))
        s.close()
    }

    @Test fun centerAndFullDrawRequireActualCoverageInTheSameFrame() {
        val records=mutableListOf<DetailTimingSnapshot>()
        val provider=object:TileProvider by fake {
            override fun startTiming()=DetailTiming(DetailAttemptKind.REGION,7L,record=records::add)
        }
        val s=RegionScheduler(provider,16*bytes,worker,grid.copy(patchOnly=true))
        s.update(key,PixelRect(256,256,448,448))
        worker.drain()
        val tiles=s.drawableTiles()
        s.onTileDrawn(tiles.last());s.onFrameDrawn();advance(5)
        assertTrue(records.isEmpty())
        s.onTileDrawn(tiles.first());s.onFrameDrawn();advance(6)
        assertTrue(records.isEmpty())
        tiles.forEach{s.onTileDrawn(it)}
        s.onFrameDrawn()
        val points=records.single().offsets
        assertTrue(points.getValue(DetailTimingPoint.FIRST_PATCH_DRAW)<points.getValue(DetailTimingPoint.CENTER_DRAW))
        assertTrue(points.getValue(DetailTimingPoint.CENTER_DRAW)<points.getValue(DetailTimingPoint.FIRST_DRAW))
        s.close()
    }

    @Test fun tightPlanPreservesEveryPixelAndTheGuttersForRandomPans() {
        val rng=kotlin.random.Random(20261230)
        val tight=OriginalRegionGrid(360,293,patchOnly=true)
        for(k in listOf(key,key.copy(virtualFullWidth=6144,virtualFullHeight=8192))) {
            repeat(500) {
                val w=rng.nextInt(32,1830);val h=rng.nextInt(32,1950)
                val x=rng.nextInt(k.virtualFullWidth-w+1);val y=rng.nextInt(k.virtualFullHeight-h+1)
                val view=PixelRect(x,y,x+w,y+h)
                val cap=dev.filmroom.engine.OriginalPatchBudget.DISPLAY_BYTES
                val plan=tight.plan(k,view,cap){null}!!
                val cx=x+w/2;val cy=y+h/2
                assertTrue(plan.first().output.covers(PixelRect(cx,cy,cx+1,cy+1)))
                assertEquals(plan.size,plan.map{it.cell}.distinct().size)
                assertTrue(plan.sumOf{it.output.outputBytes(k)}<=cap)
                assertTrue(plan.all{it.cell.covers(it.output)})
                assertEquals(w*h,plan.sumOf{p->
                    val r=p.output
                    (minOf(r.right,view.right)-maxOf(r.left,x))*(minOf(r.bottom,view.bottom)-maxOf(r.top,y))
                })
            }
        }
    }

    @Test fun thinStripsKeepStableNearestFirstOrder() {
        for(count in 4..5) {
            val horizontal=grid.plan(key,PixelRect(0,0,64*count,64),8*bytes){null}!!
            val vertical=grid.plan(key,PixelRect(0,0,64,64*count),8*bytes){null}!!
            val expected=listOf(128,64,192,0,256).take(count)
            assertEquals(expected,horizontal.map{it.cell.left})
            assertEquals(expected,vertical.map{it.cell.top})
        }
    }

    @Test fun centerOutWalkKeepsThePreviousExpandedSourceWindowUseful() {
        val w=330
        val h=322
        val pad=348+1 // representative optical halo plus display gutter
        val ew=w+2*pad
        val eh=h+2*pad
        val g=OriginalRegionGrid(w,h)
        fun overlap(cells:List<PixelRect>):Double {
            val pixels=cells.zipWithNext().sumOf{(a,b)->
                (ew-abs(a.left-b.left)).coerceAtLeast(0).toLong()*(eh-abs(a.top-b.top)).coerceAtLeast(0)
            }
            return pixels.toDouble()/ew/eh/(cells.size-1)
        }
        for((columns,rows) in listOf(5 to 5,6 to 6,4 to 6,6 to 4)) {
            val view=PixelRect(8*w,5*h,(8+columns)*w,(5+rows)*h)
            val cx=8+columns/2
            val cy=5+rows/2
            val cells=g.plan(key,view,18L*1024*1024){null}!!.map{it.cell}
            assertEquals(columns*rows,cells.size)
            assertEquals(cx*w,cells.first().left)
            assertEquals(cy*h,cells.first().top)
            val radii=cells.map{maxOf(abs(it.left/w-cx),abs(it.top/h-cy))}
            assertEquals(radii.sorted(),radii)
            val radial=cells.sortedWith(compareBy<PixelRect>{
                val x=it.left/w-cx
                val y=it.top/h-cy
                x*x+y*y
            }.thenBy{it.top}.thenBy{it.left})
            val before=overlap(radial)
            val after=overlap(cells)
            assertTrue("source overlap for ${columns}x$rows: $before -> $after",after>0.60 && after-before>0.33)
        }
    }

    @Test fun completeDrawStartsOneQuietBatchWithSeparateTimingAndRealCacheHits() {
        val records=mutableListOf<DetailTimingSnapshot>()
        val observed=object:TileProvider by fake {
            override fun startTiming()=DetailTiming(DetailAttemptKind.REGION,7L,record=records::add)
            override fun renderTimed(key:RenderKey,outputRect:PixelRect,cancelled:()->Boolean,timing:DetailTiming?):TileResult {
                timing!!.validatedBackend(JSONObject().put("quality","ApproximateSameWorkingGrid")
                    .put("backend",JSONObject().put("actualBackend","wgpu").put("requestedGpu",true)
                        .put("cpuFallback",false).put("reason","approximate_resident_detail").put("gpuBatches",7))
                    .put("identity",JSONObject().put("width",8192).put("height",6144))
                    .put("detailPerformance",JSONObject().put("tileCacheMisses",1)))
                timing.returned()
                return fake.render(key,outputRect,cancelled).copy(diagnosticTiming=timing)
            }
        }
        var changes=0
        val s=RegionScheduler(observed,32*bytes,worker,grid){changes++}
        val view=PixelRect(256,256,448,448)
        s.update(key,view)
        worker.next()
        s.onTileDrawn()
        worker.drain()
        advance(1000)
        assertTrue(worker.tasks.isEmpty()) // No idle work before a complete frame is drawn.
        val visible=s.drawableTiles()
        val settledChanges=changes
        repeat(10){s.onTileDrawn()}
        advance(249)
        assertTrue(worker.tasks.isEmpty())
        advance(1)
        repeat(8) {
            assertEquals(1,worker.tasks.size)
            assertTrue(s.ready)
            assertEquals(0,s.runningCount)
            worker.next()
            assertTrue(worker.tasks.isEmpty())
            advance(16)
        }
        s.onTileDrawn()
        advance(1000)
        assertTrue(worker.tasks.isEmpty())
        assertEquals(settledChanges,changes)
        assertEquals(visible,s.drawableTiles())
        assertEquals(17*bytes,s.cacheBytes)
        assertEquals(listOf(DetailAttemptKind.VIEWPORT,DetailAttemptKind.PREFETCH),records.map{it.kind})
        assertEquals(listOf(9.0,8.0),records.map{it.nativeMetrics[DetailNativeMetric.TILE_CACHE_MISSES]})
        assertEquals(DetailTimingTerminal.PREFETCH_READY,records.last().terminal)
        assertTrue(DetailTimingPoint.PREFETCH_END in records.last().offsets)
        val prediction=fake.results.last()
        s.update(key,prediction.coreRect)
        assertTrue(worker.tasks.isEmpty())
        assertSame(prediction.bitmap,s.drawableTiles().single().bitmap)
        s.onTileDrawn()
        assertEquals(1,records.last().reusedCells)
        s.close()
        advance(1000)
        assertTrue(worker.tasks.isEmpty())
    }

    @Test fun stablePanPrefersTheEntireLeadingStripAndStaysInsideImage() {
        val view=PixelRect(192,192,512,512)
        val previous=PixelRect(128,190,448,510)
        val ahead=grid.neighbours(key,view,previous)
        assertEquals(5,ahead.take(5).count{it.left==512})
        assertEquals(320,ahead.first().top)
        val diagonal=grid.neighbours(key,view,previous.copy(top=128,bottom=448))
        assertTrue(PixelRect(512,512,576,576) in diagonal.take(3))
        val edge=key.copy(virtualFullWidth=2001,virtualFullHeight=1537)
        for(r in listOf(PixelRect(0,0,32,32),PixelRect(1920,1408,1984,1536),PixelRect(1990,1510,2001,1537))) {
            val ring=grid.neighbours(edge,r,null)
            assertTrue(ring.isNotEmpty())
            assertEquals(ring.size,ring.distinct().size)
            assertTrue(ring.all{!it.intersects(r) && it.width>0 && it.height>0 && it.left>=0 && it.top>=0 &&
                it.right<=2001 && it.bottom<=1537 && it.left%64==0 && it.top%64==0})
        }
    }

    @Test fun prefetchNeverEvictsPreviouslyVisitedCellsAndIsFirstToBeEvicted() {
        val s=RegionScheduler(fake,3*bytes,worker,grid)
        val b=PixelRect(320,256,384,320)
        for(r in listOf(cell,b)) {
            s.update(key,r)
            worker.drain()
            s.onTileDrawn()
        }
        advance(250)
        worker.next()
        advance(1000)
        assertEquals(3*bytes,s.cacheBytes)
        assertTrue(worker.tasks.isEmpty())
        s.update(key,PixelRect(960,960,1024,1024))
        worker.next()
        assertEquals(3*bytes,s.cacheBytes)
        for(r in listOf(cell,b)) {
            s.update(key,r)
            s.onTileDrawn()
            advance(1000)
            assertTrue(worker.tasks.isEmpty())
            assertTrue(s.ready)
        }
        assertEquals(4,fake.calls.size)
        s.close()
    }

    @Test fun motionAndRecipeChangesDiscardLatePredictionsAndPrioritizeTheNewViewport() {
        var cancelled:(()->Boolean)?=null
        val s=RegionScheduler(TileProvider{k,r,c->cancelled=c;fake.render(k,r,c)},8*bytes,worker,grid)
        s.update(key,cell)
        worker.drain()
        s.onTileDrawn()
        advance(250)
        worker.runWithoutPublication()
        val old=fake.results.last()
        assertFalse(cancelled!!())
        s.setPaused(true)
        assertTrue(cancelled!!())
        s.update(key,old.coreRect)
        s.setPaused(false)
        assertTrue(worker.tasks.isEmpty()) // The old call must drain before visible work starts.
        advance(1)
        assertTrue(old.bitmap.isRecycled)
        assertEquals(1,s.runningCount)
        worker.next()
        assertTrue(s.ready)
        s.onTileDrawn()
        advance(250)
        worker.runWithoutPublication()
        val late=fake.results.last()
        val fresh=key.copy(parametersRevision="fresh")
        s.update(fresh,cell)
        advance(1)
        assertTrue(late.bitmap.isRecycled)
        assertEquals(0L,s.cacheBytes)
        worker.next()
        assertEquals(fresh,s.drawableTiles().single().key)
        s.onTileDrawn()
        advance(250)
        s.close()
        val count=fake.calls.size
        worker.drain()
        advance(1000)
        assertEquals(count,fake.calls.size)
        assertTrue(worker.tasks.isEmpty())
        assertEquals(0L,s.cacheBytes)
    }

    @Test fun busyWorkerAndRejectedBitmapLeaveReadyViewportButGpuUncertaintyStopsWork() {
        for(variant in 0..2) {
            val s=RegionScheduler(TileProvider{k,r,c->
                when {
                    r==cell->fake.render(k,r,c)
                    variant==0->throw NativeWorkUnavailable()
                    variant==1->fake.render(k,r,c).copy(quality=TileQuality.ApproximateTestOnly)
                    else->throw DetailUnavailable("GPU_COMPLETION_UNCERTAIN")
                }
            },8*bytes,worker,grid)
            s.update(key,cell)
            worker.next()
            val shown=s.drawableTiles().single()
            s.onTileDrawn()
            advance(250)
            worker.next()
            assertEquals(bytes,s.cacheBytes)
            assertSame(shown,s.drawableTiles().single())
            if(variant==2)assertEquals(DetailFailure.GpuCompletionUncertain,detailFailure(s.lastFailure))
            else assertTrue(s.ready)
            if(variant==1)assertTrue(fake.results.last().bitmap.isRecycled)
            s.onTileDrawn()
            advance(1000)
            assertTrue(worker.tasks.isEmpty())
            s.close()
        }
    }

    @Test fun timeoutAndCellCeilingLimitExtraWorkEvenWithFreeBytes() {
        val s=RegionScheduler(fake,256*bytes,worker,grid)
        s.update(key,cell)
        worker.next()
        s.onTileDrawn()
        advance(250)
        advance(1000)
        worker.next()
        advance(1000)
        assertEquals(2,fake.calls.size)
        assertTrue(worker.tasks.isEmpty())
        val large=PixelRect(1024,1024,2048,1536) // 16 x 8 visible cells
        s.update(key,large)
        worker.drain()
        s.onTileDrawn()
        advance(1000)
        assertTrue(worker.tasks.isEmpty())
        assertEquals(128,s.drawableTiles().size)
        assertEquals(128*bytes,s.cacheBytes)
        s.close()
    }

    @Test fun expensivePredictionsRequireDirectionAccuracyAndEnoughTime() {
        assertEquals(0,predictionLimit(3,75,0,false,false))
        assertEquals(0,predictionLimit(3,75,0,true,true))
        assertEquals(3,predictionLimit(3,75,0,true,false))
        assertEquals(1,predictionLimit(1,65,0,false,false))
        assertEquals(0,predictionLimit(1,150,0,false,false))
        assertEquals(0,predictionLimit(4,279,0,true,true))
        assertEquals(1,predictionLimit(8,279,0,true,false))
        assertEquals(0,predictionLimit(8,279,635,true,false))
        assertEquals(0,predictionLimit(8,910,0,true,false))
        assertEquals(3,predictionLimit(8,50,750,true,false))
        assertEquals(0,predictionLimit(0,10,0,true,false))
    }
    @Test fun placementDistinguishesPredictionFromRealProofAndDoesNotRecordCoordinates() {
        val shifted=grid.copy(placement=OriginalRegionGrid.Placement(32,dev.filmroom.engine.DetailRect(256,256,64,64)))
        assertEquals(DetailPlacementSample(0,0,1000),shifted.measurePrediction(cell,cell))
        assertEquals(DetailPlacementSample(2,0,0),
            shifted.measurePrediction(PixelRect(128,256,192,320),cell))
        assertEquals(DetailPlacementSample(0,1,1000),
            shifted.measurePrediction(PixelRect(320,256,384,320),PixelRect(320,256,384,320)))
        assertEquals(500,shifted.measurePrediction(PixelRect(288,256,352,320),cell)!!.coveragePermille)
        assertNull(grid.measurePrediction(cell,cell))
    }
    @Test fun movingFramesRetireStaleTimingAndRebindCannotChargeAnEarlierUp() {
        var now=130L
        var up=100L
        val records=mutableListOf<DetailTimingSnapshot>()
        val provider=object:TileProvider by fake {
            override fun startTiming()=DetailTiming(DetailAttemptKind.REGION,7L,now={now},record=records::add)
            override fun visibleGestureAtMs()=up
        }
        val s=RegionScheduler(provider,16*bytes,worker,grid.copy(patchOnly=true))
        try {
            s.update(key,cell)
            worker.drain()
            s.setPaused(true)
            s.onTileDrawn(s.drawableTiles().single())
            s.onFrameDrawn()
            assertEquals(DetailTimingTerminal.STALE,records.single().terminal)
            assertNull(records.single().fields()["detailUpToCompleteMs"])
            now=250;up=240
            s.setPaused(false)
            now+=5
            s.onTileDrawn(s.drawableTiles().single())
            s.onFrameDrawn()
            assertEquals(15L,records.last().fields()["detailUpToCompleteMs"])
            val next=cell.copy(right=384)
            s.update(key,next);worker.drain()
            s.drawableTiles().forEach{s.onTileDrawn(it)}
            s.onFrameDrawn()
            assertEquals(DetailTimingTerminal.DRAW_CALLBACK,records.last().terminal)
            assertNull(records.last().panUpWaitMs)
            assertEquals(s.viewportRevision,records.last().viewportRevision)
        } finally {s.close()}
    }
}
