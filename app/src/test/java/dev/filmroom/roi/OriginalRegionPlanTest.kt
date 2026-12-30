package dev.filmroom.roi

import dev.filmroom.engine.DetailUnavailable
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
}
