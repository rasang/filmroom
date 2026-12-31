package dev.filmroom.roi

import dev.filmroom.engine.DetailUnavailable
import dev.filmroom.engine.DetailRect
import dev.filmroom.engine.OriginalRegionGrid
import dev.filmroom.engine.ORIGINAL_DETAIL_PIXELS
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class OriginalRegionPlanTest {
    private val key=RenderKey("source","science",ORIGINAL_REGION_REVISION,"data","mapping",8192,6144)
    private val budget=ORIGINAL_DETAIL_PIXELS*4
    private val grid=OriginalRegionGrid(330,322)
    private val portrait=key.copy(virtualFullWidth=6144,virtualFullHeight=8192)
    private val warm=OriginalRegionGrid(342,310,OriginalRegionGrid.Placement(348,DetailRect(2736,4030,342,310)))
    private val wide=OriginalRegionGrid(360,293,OriginalRegionGrid.Placement(348,DetailRect(2880,3809,360,293),1_230_000))
    private val wideView=PixelRect(2886,2921,4315,4535)

    @Test fun firstRealViewportKeepsTheCenterHitOrPaysForTheLostProof() {
        val centered=PixelRect(2389,3324,3755,4868)
        assertSame(warm,warm.forFirstViewport(portrait,centered,budget))
        assertEquals(PixelRect(2736,4030,3078,4340),warm.plan(portrait,centered,budget){null}!!.first().cell)
        // Synthetic views with a visible proof that does not cover the actual center.
        for((view,before,after) in listOf(
            Triple(PixelRect(2500,3270,3760,5030),28,24),
            Triple(PixelRect(2430,3250,3830,5050),35,25),
            Triple(PixelRect(2935,2956,4745,5004),48,40),
            Triple(PixelRect(2447,3378,3813,4922),30,24)
        )) {
            val chosen=warm.forFirstViewport(portrait,view,budget)
            assertEquals(before.toLong(),warm.cellCount(view))
            assertEquals(after.toLong(),chosen.cellCount(view))
            assertEquals(chosen,warm.forFirstViewport(portrait,view,budget))
            assertTrue((chosen.coreWidth+698)*(chosen.coreHeight+698)<=(342+698)*(310+698))
            assertTrue(chosen.coreWidth*chosen.coreHeight*100>=342*310*98)
            val plan=chosen.plan(portrait,view,budget){null}!!
            val x=view.left+view.width/2
            val y=view.top+view.height/2
            assertTrue(plan.first().output.covers(PixelRect(x,y,x+1,y+1)))
            assertEquals(view.width*view.height,plan.sumOf{it.output.overlap(view)})
            assertTrue(plan.sumOf{it.output.outputBytes(portrait)}<=budget)
            assertSame(warm,warm.forFirstViewport(portrait,view,1))
        }
        // This image-edge center is already cheaper on the canonical layout.
        assertSame(warm,warm.forFirstViewport(portrait,PixelRect(0,0,780,780),budget))
    }

    @Test fun fullEnvelopeKeepsTheProofAndSavesOneColumnOnlyOnOtherRows() {
        val view=PixelRect(2372,3196,3772,4996)
        val center=PixelRect(2976,3968,3472,4464)
        val cap=1020*1020
        val base=OriginalRegionGrid(496,496,OriginalRegionGrid.Placement(261,DetailRect(
            center.left,center.top,center.width,center.height),cap),patchOnly=true)
        val chosen=base.forFirstViewport(portrait,view,budget)
        val before=base.plan(portrait,view,budget){null}!!
        val after=chosen.plan(portrait,view,budget){null}!!
        assertEquals(center,after.first().output)
        assertEquals(before.first(),after.first())
        assertEquals(20,before.size)
        assertEquals(16,after.size)
        assertEquals(after.size.toLong(),chosen.cellCount(view))
        assertEquals(view.width*view.height,after.sumOf{it.output.overlap(view)})
        assertTrue(after.all{(it.cell.width+524L)*(it.cell.height+524L)<=cap})
        assertTrue(after.sumOf{it.output.outputBytes(portrait)}<=budget)
        assertTrue(after.all{chosen.centerCell(portrait,it.cell)==it.cell})
        for(i in after.indices)for(j in 0 until i)assertFalse(after[i].cell.intersects(after[j].cell))
        assertSame(base,base.forFirstViewport(portrait,view,1L))
        val legacy=base.copy(patchOnly=false)
        assertSame(legacy,legacy.forFirstViewport(portrait,view,budget))
        val tiny=base.copy(placement=base.placement!!.copy(expandedPixelLimit=cap-1))
        assertSame(tiny,tiny.forFirstViewport(portrait,view,budget))
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val scheduler=RegionScheduler(fake,budget,worker,base)
        scheduler.update(portrait,view)
        worker.drain()
        val first=scheduler.drawableTiles().first()
        assertEquals(center,first.coreRect)
        assertEquals(after.size,fake.calls.size)
        for(x in listOf(350,-350,0)) {
            val moved=PixelRect(view.left+x,view.top,view.right+x,view.bottom)
            scheduler.update(portrait,moved)
            worker.drain()
            assertTrue(scheduler.ready)
            assertEquals(moved.width*moved.height,scheduler.drawableTiles().sumOf{it.coreRect.overlap(moved)})
            assertSame(first,scheduler.drawableTiles().single{it.coreRect==center})
        }
        scheduler.close()
    }

    @Test fun largerSurroundingCellsPreserveTheCenterAndItsDisplayMargin() {
        val extended=warm.copy(placement=warm.placement!!.copy(expandedPixelLimit=1_230_000))
        val centered=PixelRect(2389,3324,3755,4868)
        assertEquals(PixelRect(2736,4030,3078,4340),
            extended.forFirstViewport(portrait,centered,budget).centerCell(portrait,centered))
        for((base,view,expected) in listOf(
            Triple(wide,wideView,20),
            Triple(extended,PixelRect(2474,3241,4011,4978),20),
            Triple(extended,PixelRect(2447,3255,4247,5289),25)
        )) {
            val selected=base.forFirstViewport(portrait,view,budget)
            val plan=selected.plan(portrait,view,budget){null}!!
            assertEquals(expected,plan.size)
            val x=view.left+view.width/2
            val y=view.top+view.height/2
            val first=plan.first().cell
            assertTrue(first.covers(PixelRect(x-16,y-16,x+16,y+16)))
            assertEquals(base.coreWidth,first.width)
            assertEquals(base.coreHeight,first.height)
            assertTrue((first.width+698)*(first.height+698)<=1024*1024)
            assertTrue(plan.all{(it.cell.width+698)*(it.cell.height+698)<=1_230_000})
            assertTrue(plan.sumOf{it.output.outputBytes(portrait)}<=budget)
            assertEquals(view.width*view.height,plan.sumOf{it.output.overlap(view)})
            // An older engine advertises only the initial dispatch envelope.
            val legacy=base.copy(placement=base.placement!!.copy(expandedPixelLimit=null))
            val old=legacy.forFirstViewport(portrait,view,budget)
            assertTrue((old.coreWidth+698)*(old.coreHeight+698)<=1024*1024)
            assertTrue(old.centerCell(portrait,view).covers(PixelRect(x,y,x+4,y+4)))
        }
    }

    @Test fun offsetProofKeepsItsFirstDrawWithoutForcingEveryRowToRepeatItsSeams() {
        val cap=1_268_720
        val view=PixelRect(2372,3196,3772,4996)
        val first=PixelRect(2862,4008,3180,4342)
        val original=OriginalRegionGrid(318,334,OriginalRegionGrid.Placement(
            348,DetailRect(first.left,first.top,first.width,first.height),cap),patchOnly=true)
        val chosen=original.forFirstViewport(portrait,view,budget)
        val uniform=OriginalRegionGrid(490,369,anchor=original.placement!!.proof,patchOnly=true)
        assertEquals(24L,uniform.cellCount(view))
        assertNotNull(chosen.outerColumns)
        val patches=chosen.plan(portrait,view,budget){null}!!
        assertEquals(20,patches.size)
        assertEquals(OriginalPatch(first,first),patches.first())
        fun work(plan:List<OriginalPatch>)=plan.drop(1).sumOf{(it.output.width+698L)*(it.output.height+698L)}
        assertTrue(work(patches)<work(uniform.plan(portrait,view,budget){null}!!))
        assertEquals(chosen,original.forFirstViewport(portrait,view,budget))
        assertNull(original.copy(patchOnly=false).forFirstViewport(portrait,view,budget).outerColumns)
        assertSame(original,original.forFirstViewport(portrait,view,1L))
        fun checkWindow(r:PixelRect) {
            val plan=chosen.plan(portrait,r,budget){null}!!
            assertEquals(chosen.cellCount(r),plan.size.toLong())
            assertEquals(chosen.centerCell(portrait,r),plan.first().cell)
            assertEquals(plan.size,plan.map{it.cell}.distinct().size)
            assertEquals(r.width*r.height,plan.sumOf{it.output.overlap(r)})
            assertTrue(plan.sumOf{it.output.outputBytes(portrait)}<=budget)
            plan.forEachIndexed { i,p->
                assertEquals(p.cell,chosen.centerCell(portrait,p.cell))
                assertTrue(p.cell.covers(p.output))
                assertTrue((p.cell.width+698L)*(p.cell.height+698L)<=cap)
                for(j in 0 until i)assertFalse(p.cell.intersects(plan[j].cell))
            }
            val adjacent=chosen.neighbours(portrait,r,view)
            assertEquals(adjacent.size,adjacent.distinct().size)
            for(c in adjacent) {
                assertFalse(c.intersects(r))
                assertEquals(c,chosen.centerCell(portrait,c))
                assertTrue((c.width+698L)*(c.height+698L)<=cap)
            }
        }
        val random=Random(1847)
        repeat(240) {
            val width=random.nextInt(1,1810)
            val height=random.nextInt(1,1980)
            val x=random.nextInt(6144-width+1)
            val y=when(it%3) {
                0 -> random.nextInt(8192-height+1)
                1 -> first.top-height/2
                else -> first.bottom-height
            }
            checkWindow(PixelRect(x,y,x+width,y+height))
        }
        for(x in listOf(0,6144-982))for(y in listOf(0,8192-1025))checkWindow(PixelRect(x,y,x+982,y+1025))
        assertNull(chosen.plan(portrait,PixelRect(0,0,6144,8192),Long.MAX_VALUE){null})
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val s=RegionScheduler(fake,budget,worker,original)
        s.update(portrait,view)
        worker.drain()
        assertEquals(first,fake.calls.first())
        assertEquals(20,fake.calls.size)
        val before=s.drawableTiles()
        val pan=PixelRect(view.left+80,view.top-60,view.right+80,view.bottom-60)
        s.update(portrait,pan)
        worker.drain()
        assertTrue(s.ready)
        assertTrue(s.drawableTiles().any{a->before.any{it===a}})
        assertEquals(pan.width*pan.height,s.drawableTiles().sumOf{it.coreRect.overlap(pan)})
        assertTrue(s.cacheBytes<=budget)
        s.close()
    }

    @Test fun firstSettledGridPersistsThroughPanAndReturn() {
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val s=RegionScheduler(fake,budget,worker,wide)
        val view=wideView
        val aligned=wide.forFirstViewport(portrait,view,budget)
        val shifted=PixelRect(view.left+aligned.coreWidth,view.top,view.right+aligned.coreWidth,view.bottom)
        s.setPaused(true)
        s.update(portrait,null)
        s.update(portrait,view)
        assertTrue(worker.tasks.isEmpty())
        s.setPaused(false)
        worker.drain()
        assertEquals(aligned.plan(portrait,view,budget){null}!!.map{it.output},fake.calls)
        s.update(portrait,shifted)
        assertEquals(15,s.drawableTiles().size)
        worker.drain()
        assertEquals(25,fake.calls.size)
        s.update(portrait,view)
        assertTrue(worker.tasks.isEmpty())
        assertTrue(s.ready && s.cacheBytes<=budget)
        val jump=PixelRect(480,5400,1909,7014)
        s.setPaused(true)
        s.update(portrait,jump)
        assertTrue(worker.tasks.isEmpty())
        s.setPaused(false)
        worker.next()
        val center=fake.calls.last()
        assertTrue(center.covers(PixelRect(1194,6207,1198,6211)))
        assertTrue((center.width+698)*(center.height+698)<=1024*1024)
        s.close()
        worker.drain()
    }

    @Test fun halfScreenPanKeepsVisibleColumnsWhileRenderingTheNearestMissingPatches() {
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val s=RegionScheduler(fake,budget,worker,wide)
        val moved=PixelRect(3636,2921,5065,4535)
        s.update(portrait,wideView)
        worker.drain()
        val original=s.drawableTiles().associateBy{it.coreRect}
        assertEquals(20,original.size)
        s.setPaused(true)
        s.update(portrait,moved)
        assertEquals(10,s.drawableTiles().size)
        assertTrue(worker.tasks.isEmpty())
        s.setPaused(false)
        val retained=s.drawableTiles()
        assertEquals(10,retained.size)
        retained.forEach{assertSame(original.getValue(it.coreRect),it)}
        worker.drain()
        val requested=fake.calls.drop(20)
        assertEquals(10,requested.size)
        assertTrue(requested.none{it in original})
        assertTrue(requested.first().covers(PixelRect(4350,3728,4351,3729)))
        val rows=requested.map{it.top}.distinct().sorted()
        val distances=requested.map {
            val dx=if(it.left==requested.first().left)0 else 1
            val dy=rows.indexOf(it.top)-rows.indexOf(requested.first().top)
            dx*dx+dy*dy
        }
        assertEquals(distances.sorted(),distances)
        assertTrue(s.ready && s.cacheBytes<=budget)
        s.update(portrait,wideView)
        val kept=s.drawableTiles().size
        assertTrue(kept>=10)
        worker.drain()
        assertEquals(30+20-kept,fake.calls.size)
        assertEquals(original.keys,s.drawableTiles().map{it.coreRect}.toSet())
        assertTrue(s.ready && s.cacheBytes<=budget)
        s.close()
    }

    @Test fun interruptedFarJumpCanReturnToThePreviousLayoutWithoutDuplicatingItsCache() {
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val s=RegionScheduler(fake,budget,worker,wide)
        s.update(portrait,wideView)
        worker.drain()
        val original=s.drawableTiles()
        s.update(portrait,PixelRect(480,5400,1909,7014))
        worker.next()
        assertEquals(1,s.drawableTiles().size)
        s.update(portrait,wideView)
        assertTrue(s.ready)
        assertEquals(original.toSet(),s.drawableTiles().toSet())
        worker.drain()
        assertEquals(original.toSet(),s.drawableTiles().toSet())
        assertTrue(s.cacheBytes<=budget)
        s.close()
    }

    @Test fun shiftedCellsAndIdleNeighboursAreClippedAtAllFourEdges() {
        val moved=OriginalRegionGrid(412,430,null,DetailRect(215,130,302,350))
        for(x in listOf(0,1,215,216,5400,5517))for(y in listOf(0,129,130,7318,7573)) {
            val view=PixelRect(x,y,x+627,y+619)
            val plan=moved.plan(portrait,view,budget){null}!!
            val nearby=moved.neighbours(portrait,view,null)
            val all=plan.map{it.cell}+nearby
            assertEquals(627*619,plan.sumOf{it.output.overlap(view)})
            assertEquals(all.size,all.distinct().size)
            assertTrue(nearby.none{it.intersects(view)})
            for(cell in all) {
                assertTrue(PixelRect(0,0,6144,8192).covers(cell))
                assertTrue(cell.width>0 && cell.height>0)
                assertEquals(1L,moved.cellCount(cell))
                for(other in all)if(cell!=other)assertFalse(cell.intersects(other))
            }
        }
    }

    @Test fun centerFirstThenOnlyMissingColumnOnPanAndNoWorkOnReturn() {
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val s=RegionScheduler(fake,budget,worker,grid)
        val initial=PixelRect(3496,2532,4696,3612)
        val expected=grid.plan(key,initial,budget){null}!!
        s.update(key,initial)
        assertEquals(1,worker.tasks.size)
        worker.next()
        assertFalse(s.ready)
        val first=s.drawableTiles().single()
        assertEquals(expected.first().cell,first.coreRect)
        assertTrue(first.coreRect.covers(PixelRect(4096,3072,4097,3073)))
        assertEquals(first.coreRect.sampleRect(key),first.sampleRect)
        worker.drain()
        assertTrue(s.ready)
        assertEquals(expected.size,fake.calls.size)
        val firstView=s.drawableTiles().associateBy{it.coreRect}
        val inside=PixelRect(3520,2536,4720,3616)
        s.update(key,inside)
        assertTrue(s.ready)
        assertTrue(worker.tasks.isEmpty())
        val shifted=PixelRect(3916,2602,5116,3682)
        s.setPaused(true)
        s.update(key,shifted)
        assertFalse(s.ready)
        assertTrue(worker.tasks.isEmpty())
        val hits=s.drawableTiles()
        assertEquals(firstView.keys.count{it.intersects(shifted)},hits.size)
        hits.forEach{assertSame(firstView.getValue(it.coreRect),it)}
        s.setPaused(false)
        worker.drain()
        assertTrue(s.ready)
        val more=fake.calls.drop(expected.size)
        assertTrue(more.isNotEmpty())
        assertTrue(more.all{it.intersects(shifted) && !firstView.containsKey(it)})
        s.update(key,initial)
        assertTrue(s.ready)
        assertTrue(worker.tasks.isEmpty())
        assertTrue(s.cacheBytes<=budget)
        s.close()
        assertFalse(first.bitmap.isRecycled)
    }

    @Test fun usefulPanCanFinishButLeavingReturningChangingRecipeAndClosingRetireWork() {
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val s=RegionScheduler(fake,budget,worker,grid)
        val a=PixelRect(3600,2800,4200,3400)
        val b=PixelRect(3604,2800,4204,3400)
        s.update(key,a)
        s.update(key,b)
        worker.next()
        val published=s.drawableTiles().single()
        assertSame(fake.results.first(),published)
        s.update(key,PixelRect(0,0,80,80))
        assertTrue(s.drawableTiles().isEmpty())
        s.update(key,b)
        worker.next()
        assertTrue(fake.results.last().bitmap.isRecycled)
        val fresh=key.copy(parametersRevision="new")
        s.update(fresh,b)
        assertTrue(s.drawableTiles().isEmpty())
        worker.next()
        assertTrue(fake.results.last().bitmap.isRecycled)
        worker.next()
        assertEquals(fresh,s.drawableTiles().single().key)
        s.close()
        worker.drain()
        assertTrue(fake.results.last().bitmap.isRecycled)
        assertFalse(published.bitmap.isRecycled)
        assertEquals(0L,s.cacheBytes)
        assertTrue(s.drawableTiles().isEmpty())
    }

    @Test fun returnToPreviousWindowProtectsTheCenterButNotNeighbouringPredictions() {
        val view=PixelRect(32,32,160,160)
        assertEquals(0,panBackRank(PixelRect(0,0,32,32),view))
        assertEquals(1,panBackRank(PixelRect(0,0,64,64),view))
        assertEquals(1,panBackRank(PixelRect(64,64,96,96),view))
        assertEquals(2,panBackRank(PixelRect(96,96,128,128),view))
    }
    @Test fun nearBudgetMovingWindowNeverEvictsPinnedCellsOrLoops() {
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val cap=4L*134*102
        val s=RegionScheduler(fake,cap,worker,OriginalRegionGrid(64,64))
        for(i in 0..16) {
            val x=101+i*19
            val y=44+i*3
            val demand=PixelRect(x,y,x+128,y+96)
            s.update(key,demand)
            var jobs=0
            while(worker.tasks.isNotEmpty()) {
                assertEquals(1,worker.tasks.size)
                assertTrue(++jobs<=9)
                worker.next()
                assertTrue(s.cacheBytes<=cap)
            }
            assertTrue(s.ready)
            val pieces=s.drawableTiles().map{it.coreRect}
            assertEquals(128*96,pieces.sumOf{it.overlap(demand)})
            for(a in pieces)for(b in pieces)if(a!=b)assertFalse(a.intersects(b))
        }
        s.close()
    }

    @Test fun cornersThinViewsAndLargePlansHaveBoundedExactCoverage() {
        val r=Random(2341)
        var admitted=0
        repeat(1200) {
            val w=r.nextInt(1,3800)
            val h=r.nextInt(1,minOf(4095,(ORIGINAL_DETAIL_PIXELS/(w+2)).toInt()-1))
            val x=r.nextInt(key.virtualFullWidth-w+1)
            val y=r.nextInt(key.virtualFullHeight-h+1)
            val visible=PixelRect(x,y,x+w,y+h)
            val plan=grid.plan(key,visible,budget){null} ?: return@repeat
            admitted++
            assertTrue(plan.size in 1..MAX_VISIBLE_CELLS)
            assertTrue(plan.first().output.covers(PixelRect(x+w/2,y+h/2,x+w/2+1,y+h/2+1)))
            assertEquals(w*h,plan.sumOf{it.output.overlap(visible)})
            assertEquals(plan.size,plan.map{it.cell}.distinct().size)
            assertTrue(plan.all{it.cell.covers(it.output) && it.output.intersects(visible)})
            assertTrue(plan.sumOf{it.output.outputBytes(key)}<=budget)
        }
        assertTrue(admitted>1100)
        val large=PixelRect(17,33,2063,2335)
        assertNull(grid.plan(key,large,budget){null})
        assertNull(OriginalRegionGrid(1,1).plan(key,large,budget){null})
        val right=PixelRect(8100,6100,8192,6144)
        val patch=grid.plan(key,right,budget){null}!!.first()
        assertEquals(8192,patch.output.sampleRect(key).right)
        assertEquals(6144,patch.output.sampleRect(key).bottom)
    }

    @Test fun pathologicalKernelKeepsWholeFrameUntilAUsefulViewportReturns() {
        val worker=ProgressiveTilesTest.Controlled()
        val fake=ProgressiveTilesTest.Fake()
        val wrapper=DetailOutputScheduler(fake,true,true,OriginalRegionGrid(4,4)){}
        wrapper.update(key,PixelRect(0,0,2000,2000))
        assertFalse(wrapper.hasDemand)
        assertEquals(0,wrapper.runningCount)
        wrapper.close()
        val s=RegionScheduler(fake,budget,worker,OriginalRegionGrid(4,4))
        s.update(key,PixelRect(0,0,2000,2000))
        assertTrue(worker.tasks.isEmpty())
        assertFalse(s.hasDemand)
        assertTrue(s.drawableTiles().isEmpty())
        s.update(key,PixelRect(0,0,8,8))
        worker.drain()
        assertEquals(4,fake.calls.size)
        assertTrue(s.ready)
        s.close()
    }

    @Test fun legacyShapeStillWorksAndMalformedNativeGridIsRejected() {
        val proof=JSONObject().put("x",8190).put("y",6000).put("w",2).put("h",144)
        val hint=JSONObject().put("coreWidth",210).put("coreHeight",300).put("proofRect",proof)
        val j=JSONObject()
        fun read()=OriginalRegionGrid.read(j,8192,6144)
        assertNull(read())
        j.put("originalGrid",hint)
        assertEquals(OriginalRegionGrid(210,300),read())
        hint.put("flexiblePatch",true)
        assertThrows(DetailUnavailable::class.java){read()}
        hint.put("halo",348)
        assertEquals(OriginalRegionGrid.Placement(348,DetailRect(8190,6000,2,144)),read()!!.placement)
        hint.put("expandedPixelLimit",1_310_720)
        assertEquals(1_310_720,read()!!.placement!!.expandedPixelLimit)
        for(bad in listOf(0,-1,1_310_721,"1230000",1230000.0)) {
            hint.put("expandedPixelLimit",bad)
            assertThrows(DetailUnavailable::class.java){read()}
        }
        hint.remove("expandedPixelLimit")
        hint.put("flexiblePatch","true")
        assertThrows(DetailUnavailable::class.java){read()}
        hint.put("flexiblePatch",false)
        assertEquals(OriginalRegionGrid(210,300),read())
        for(width in listOf<Any>(-1,0,"210",210.5,2048,Long.MAX_VALUE)) {
            hint.put("coreWidth",width)
            assertThrows(DetailUnavailable::class.java){ read() }
        }
        hint.put("coreWidth",210)
        proof.put("x",8189)
        assertThrows(DetailUnavailable::class.java){ read() }
    }

    private fun PixelRect.overlap(b:PixelRect)=(minOf(right,b.right)-maxOf(left,b.left)).coerceAtLeast(0)*
        (minOf(bottom,b.bottom)-maxOf(top,b.top)).coerceAtLeast(0)

    @Test fun patchOnlyPaysForEdgeGuttersAndNeverFallsBackToAnUnboundedOutput() {
        val patchGrid=grid.copy(patchOnly=true)
        val large=PixelRect(17,33,2063,2335)
        val cap=dev.filmroom.engine.OriginalPatchBudget.DISPLAY_BYTES
        val pieces=checkNotNull(patchGrid.plan(key,large,cap){null})
        assertTrue(pieces.all{maxOf(it.output.width,it.output.height)<=512})
        assertTrue(pieces.sumOf{it.output.outputBytes(key)}<=cap)
        assertEquals(large.width*large.height,pieces.sumOf{it.output.overlap(large)})
        val worker=ProgressiveTilesTest.Controlled()
        val s=RegionScheduler(ProgressiveTilesTest.Fake(),budget,worker,patchGrid)
        s.update(key,large)
        assertNotNull(s.lastFailure)
        assertEquals(0,s.runningCount)
        s.close()
        val j=JSONObject()
        assertThrows(DetailUnavailable::class.java){OriginalRegionGrid.read(j,8192,6144,true)}
        val proof=JSONObject().put("x",0).put("y",0).put("w",513).put("h",512)
        j.put("originalGrid",JSONObject().put("coreWidth",513).put("coreHeight",512).put("proofRect",proof))
        assertNotNull(OriginalRegionGrid.read(j,8192,6144,false))
        assertThrows(DetailUnavailable::class.java){OriginalRegionGrid.read(j,8192,6144,true)}
    }
}
