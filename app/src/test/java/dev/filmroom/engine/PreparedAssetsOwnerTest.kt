package dev.filmroom.engine

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PreparedAssetsOwnerTest {
    @Test fun delayedPressureReceiptFinishesDetachedCloseExactlyOnce() {
        val order=mutableListOf<String>()
        lateinit var pressure:()->Unit
        var reject=true
        val owner=PreparedAssetsOwner({_,bytes->
            if(bytes==0L) {
                if(reject)error("busy")
                order+="confirmed"
            }
        },{_,p->pressure=p;AutoCloseable{order+="released"}})
        assertTrue(owner.prepare(41))
        try {
            owner.closeAfterRetirement {order+="destroyed"}
            fail("Unconfirmed close")
        } catch(_:IllegalStateException) {}
        assertTrue(order.isEmpty())
        reject=false
        pressure()
        pressure()
        owner.closeAfterRetirement {fail("repeated close")}
        assertEquals(listOf("confirmed","released","destroyed"),order)
    }
    @Test fun failedDisableCannotBeReusedEvenOnTheSameHandle() {
        val calls=mutableListOf<Long>()
        var pending=0
        var reject=true
        val owner=PreparedAssetsOwner({_,bytes->
            calls+=bytes
            if(bytes==0L && reject)error("retirement refused")
        },{_,_->pending++;AutoCloseable{pending--}})
        assertTrue(owner.prepare(41))
        repeat(4) { attempt->
            try {
                if(attempt==0)owner.retire() else owner.prepare(41)
                fail("Unconfirmed cache must not be readmitted")
            } catch(_:IllegalStateException) {}
            assertEquals(1,pending)
            assertEquals(2+attempt,calls.size)
        }
        reject=false
        assertTrue(owner.prepare(41))
        assertEquals(listOf(PreparedAssetsOwner.BYTES,0L,0L,0L,0L,0L,PreparedAssetsOwner.BYTES),calls)
        assertEquals(1,pending)
        owner.close()
        assertEquals(0,pending)
    }
    @Test fun zoomOnlyBorrowsSpareCapacityAfterTheSourceAndFullStageLease()=runBlocking {
        val mib=NativeMemoryPolicy.MIB
        val limiter=NativeWorkLimiter()
        // 512 active + 16 safety + 36 source + 104 stage, no room for spectral reuse yet.
        var headroom=(64+2*(512+16+36+104))*mib
        val memory={NativeMemorySnapshot(headroom,0,false)}
        val reserve={bytes:Long,pressure:()->Unit -> limiter.retain(bytes,memory(),pressure)}
        val stage=PreviewStageCacheOwner({_,_->},reserve)
        val calls=mutableListOf<Long>()
        val owner=PreparedAssetsOwner({_,b->calls+=b},reserve)
        limiter.run(512*mib,memory) {
            val source=limiter.retain(36*mib,memory()){fail("source evicted")}
            assertTrue(stage.prepareRefined(9,"same",1536,2048,2048))
            fun admit()=owner.prepareZoom(9,2048,1536L*2048,stage.reservedFor(9),true)
            assertFalse(admit())
            assertTrue(calls.isEmpty())
            assertEquals(668*mib,limiter.reservedBytes())
            headroom+=2*PreparedAssetsOwner.BYTES
            repeat(4){assertTrue(admit())}
            assertEquals(listOf(PreparedAssetsOwner.BYTES),calls)
            assertEquals(668*mib+PreparedAssetsOwner.BYTES,limiter.reservedBytes())
            owner.retireZoom()
            assertEquals(listOf(PreparedAssetsOwner.BYTES,0L),calls)
            assertEquals(104*mib,stage.reservedFor(9))
            assertEquals(668*mib,limiter.reservedBytes())
            owner.close();stage.close();source.close()
        }
        assertEquals(0L,limiter.reservedBytes())
    }
    @Test fun twoByThreeZoomFitsItsFullTargetBelowTheCeiling() {
        val stage=PreviewStageCacheOwner({_,_->},{_,_->AutoCloseable{}})
        val owner=PreparedAssetsOwner({_,_->},{_,_->AutoCloseable{}})
        assertTrue(stage.prepareRefined(9,"portrait",1365,2048,2048))
        val target=stage.reservedFor(9)
        assertTrue(target in (64L*NativeMemoryPolicy.MIB+1) until PreviewStageCacheOwner.ZOOM_MAX_BYTES)
        assertFalse(owner.prepareZoom(9,2048,1365L*2048,target-1,true))
        assertTrue(owner.prepareZoom(9,2048,1365L*2048,target,true))
        owner.close();stage.close()
    }
    @Test fun zoomTrimCannotRetireOrdinaryOrReplacementPreparedAssets() {
        val full=PreviewStageCacheOwner.ZOOM_MAX_BYTES
        val pixels=1536L*2048
        val callbacks=mutableListOf<()->Unit>()
        val calls=mutableListOf<Long>()
        val owner=PreparedAssetsOwner({_,b->calls+=b},{_,p->callbacks+=p;AutoCloseable{}})
        assertFalse(owner.prepareZoom(9,3072,pixels,full,true))
        assertFalse(owner.prepareZoom(9,2048,pixels,full,false))
        assertFalse(owner.prepareZoom(9,2048,pixels,64L*NativeMemoryPolicy.MIB,true))
        assertTrue(calls.isEmpty())
        assertTrue(owner.prepareZoom(9,2048,pixels,full,true))
        assertFalse(owner.prepareZoom(9,2048,pixels,0L,true))
        assertEquals(listOf(PreparedAssetsOwner.BYTES,0L),calls)
        assertTrue(owner.prepareZoom(9,2048,pixels,full,true))
        callbacks.first()()
        assertTrue(owner.prepare(9))
        owner.retireZoom()
        assertEquals(listOf(PreparedAssetsOwner.BYTES,0L,PreparedAssetsOwner.BYTES),calls)
        owner.close()
        assertEquals(0L,calls.last())
    }
    @Test fun oneLeasePerHandleAcrossAllParameterAndSizeChanges() {
        val calls=mutableListOf<Pair<Long,Long>>();var reserved=0L;var closes=0
        val owner=PreparedAssetsOwner({h,b->calls+=h to b},{b,_->reserved+=b;AutoCloseable{reserved-=b;closes++}})
        repeat(20){assertTrue(owner.prepare(7))}
        assertEquals(PreparedAssetsOwner.BYTES,reserved);assertEquals(listOf(7L to PreparedAssetsOwner.BYTES),calls)
        owner.retire();assertEquals(0L,reserved);assertEquals(1,closes);owner.retire();owner.close();assertEquals(1,closes)
    }
    @Test fun pressureDisablesNativeBeforeReleasingPassiveCharge() {
        val order=mutableListOf<String>();var pressure:(()->Unit)?=null
        val owner=PreparedAssetsOwner({_,b->order+="native:$b"},{_,p->pressure=p;order+="reserve";AutoCloseable{order+="release"}})
        owner.prepare(1);pressure!!.invoke()
        assertEquals(listOf("reserve","native:${PreparedAssetsOwner.BYTES}","native:0","release"),order)
    }
    @Test fun lowMemorySkipsReuseWithoutNativeEnableOrLeakedLease() {
        var calls=0;val owner=PreparedAssetsOwner({_,_->calls++},{_,_->throw NativeWorkUnavailable()})
        assertFalse(owner.prepare(1));owner.close();assertEquals(0,calls)
    }
    @Test fun nativeRetirementFailureKeepsChargeUntilSuccessfulRetry() {
        var failRetirement=true;var closes=0
        val owner=PreparedAssetsOwner({_,b->if(b==0L && failRetirement)error("still leased")},{_,_->AutoCloseable{closes++}})
        owner.prepare(1)
        try{owner.retire();fail("must not release unacknowledged bytes")}catch(_:IllegalStateException){}
        assertEquals(0,closes);failRetirement=false;owner.retire();assertEquals(1,closes)
    }
    @Test fun stalePressureCallbackCannotEvictReplacementHandle() {
        val callbacks=mutableListOf<()->Unit>();val native=mutableListOf<Pair<Long,Long>>();var closes=0
        val owner=PreparedAssetsOwner({h,b->native+=h to b},{_,p->callbacks+=p;AutoCloseable{closes++}})
        owner.prepare(1);owner.prepare(2);callbacks[0]()
        assertEquals(listOf(1L to PreparedAssetsOwner.BYTES,1L to 0L,2L to PreparedAssetsOwner.BYTES),native);assertEquals(1,closes)
        owner.close();assertEquals(2,closes)
    }
    @Test fun pressureWaitKeepsChargeUntilNativePhysicalRetirement() {
        val entered=CountDownLatch(1);val allow=CountDownLatch(1);val released=AtomicInteger();var pressure:(()->Unit)?=null
        val owner=PreparedAssetsOwner({_,b->if(b==0L){entered.countDown();check(allow.await(5,TimeUnit.SECONDS))}},{_,p->pressure=p;AutoCloseable{released.incrementAndGet()}})
        owner.prepare(1);val thread=Thread{pressure!!.invoke()};thread.start();assertTrue(entered.await(5,TimeUnit.SECONDS));assertEquals(0,released.get())
        allow.countDown();thread.join(5000);assertFalse(thread.isAlive);assertEquals(1,released.get())
    }
    @Test fun enableFailureRollsBackNativeBeforeLeaseRelease() {
        val order=mutableListOf<String>()
        val owner=PreparedAssetsOwner({_,b->order+="native:$b";if(b!=0L)error("failed enable")},{_,_->AutoCloseable{order+="release"}})
        try{owner.prepare(1);fail("expected failure")}catch(_:IllegalStateException){}
        assertEquals(listOf("native:${PreparedAssetsOwner.BYTES}","native:0","release"),order)
    }
    @Test fun closeIsIdempotentAndPreventsReadmission() {
        var closes=0;val owner=PreparedAssetsOwner({_,_->},{_,_->AutoCloseable{closes++}})
        owner.prepare(1);owner.close();owner.close();assertEquals(1,closes)
        try{owner.prepare(1);fail("closed owner readmitted")}catch(_:IllegalStateException){}
    }
}
