package dev.filmroom.io

import android.app.Application
import android.graphics.Bitmap
import dev.filmroom.engine.NativeWorkUnavailable
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
class RefinedPreviewSourceOwnerTest {
    private fun photo()=PhotoSource(File("unused-${java.util.UUID.randomUUID()}"),"source","image/jpeg",6000,4000,0)
    private fun linear(file:File=File("unused-linear"))=PhotoSource(file,"linear","image/dng",32,24,0,linearFile=file)
    private class Harness {
        var loads=0;var reserved=0L;var reject=false
        val pressure=mutableListOf<()->Unit>()
        val owner=RefinedPreviewSourceOwner({bytes,callback->
            if(reject)throw NativeWorkUnavailable()
            reserved+=bytes;pressure+=callback
            AutoCloseable{reserved-=bytes}
        },{_,_->loads++;RefinedPreviewInput(bitmap=Bitmap.createBitmap(64,48,Bitmap.Config.ARGB_8888))})
    }
    @Test fun onlyAnAdmittedPinChangesTheActivePhotoAndConsumesThePrefetch()=runBlocking {
        val a=linear(File("a.linear"));val b=linear(File("b.linear"))
        val rev=b.previewSourceRevision()
        val bytes=32*24*12
        var leases=0
        val owner=RefinedPreviewSourceOwner({_,_->leases++;AutoCloseable{leases--}}) { _,edge->
            RefinedPreviewInput(linear=LinearPreview(32,24,java.nio.ByteBuffer.allocateDirect(bytes)),allowedEdge=edge)
        }
        try {
            owner.acquire(a,2048).use { first->
                owner.prefetchLinear(b,2048,rev)
                checkNotNull(owner.pinLinear(b,2048,rev,bytes.toLong())).close()
                assertTrue(owner.ready(a,2048,a.previewSourceRevision()))
                checkNotNull(owner.pinLinear(b,2048,rev,bytes.toLong())).use { admitted->
                    assertTrue(admitted.prefetched)
                    assertNotSame(first.input,admitted.input)
                    owner.activatePinned(admitted)
                    assertFalse(owner.ready(a,2048,a.previewSourceRevision()))
                    assertTrue(owner.ready(b,2048,rev))
                    assertEquals(2,leases)
                }
            }
            assertEquals(1,leases)
            checkNotNull(owner.pinLinear(b,2048,rev,bytes.toLong())).use { assertFalse(it.prefetched) }
        } finally { owner.close() }
        assertEquals(0,leases)
    }
    @Test fun onlyAnExactPinnedLinearRevisionCanReduceTheNextZoomReservation()=runBlocking {
        val photo=linear()
        val bytes=32*24*12
        val pressure=mutableListOf<()->Unit>()
        var outstanding=0
        val owner=RefinedPreviewSourceOwner({_,_->error("no duplicate budget")},{_,edge->
            RefinedPreviewInput(linear=LinearPreview(32,24,java.nio.ByteBuffer.allocateDirect(bytes)),allowedEdge=edge)
        })
        val prepaid:(Long,()->Unit)->AutoCloseable={charge,evict->
            assertEquals(bytes+64L*1024,charge)
            outstanding++
            pressure+=evict
            AutoCloseable{outstanding--}
        }
        val rev=photo.previewSourceRevision()
        val cold=owner.acquire(photo,3072,prepaid)
        assertTrue(cold.retained)
        assertFalse(cold.reused)
        cold.close()
        assertNull(owner.pinLinear(linear(),3072,rev,bytes.toLong()))
        assertNull(owner.pinLinear(photo,2048,rev,bytes.toLong()))
        assertNull(owner.pinLinear(photo,3072,"stale",bytes.toLong()))
        assertNull(owner.pinLinear(photo,3072,rev,bytes+1L))
        val pinned=checkNotNull(owner.pinLinear(photo,3072,rev,bytes.toLong()))
        assertTrue(pinned.reused)
        assertSame(cold.input,pinned.input)
        pressure.first().invoke()
        assertFalse(owner.ready(photo,3072,rev))
        assertEquals(1,outstanding)
        owner.acquire(photo,3072,prepaid).close()
        pressure.first().invoke()
        assertTrue(owner.ready(photo,3072,rev))
        pinned.close()
        pinned.close()
        assertEquals(1,outstanding)
        owner.close()
        assertEquals(0,outstanding)
    }
    @Test fun batchNavigationReusesPhotosAndEvictsOnlyTheOldestIdleSource()=runBlocking {
        val h=Harness();val photo=photo()
        val first=h.owner.acquire(photo);val image=first.input.bitmap!!;first.close()
        assertFalse(image.isRecycled);assertTrue(h.reserved>0)
        h.owner.acquire(photo).use{assertSame(image,it.input.bitmap);assertEquals(first.sourceToken,it.sourceToken)}
        assertEquals(1,h.loads)
        val second=h.owner.acquire(photo())
        second.use{assertNotSame(image,it.input.bitmap);assertNotEquals(first.sourceToken,it.sourceToken)}
        h.owner.acquire(photo()).close()
        h.owner.acquire(photo).use{assertSame(image,it.input.bitmap);assertEquals(first.sourceToken,it.sourceToken)}
        assertFalse(image.isRecycled);assertEquals(3,h.loads)
        h.owner.acquire(photo()).close()
        assertTrue(second.input.bitmap!!.isRecycled)
        assertFalse(image.isRecycled)
        h.owner.close();assertTrue(image.isRecycled);assertEquals(0L,h.reserved)
    }
    @Test fun removedBatchSourceIsRetiredWithoutDroppingItsNeighbors()=runBlocking {
        val h=Harness()
        val a=photo()
        val b=photo()
        val held=h.owner.acquire(a)
        h.owner.acquire(b).close()
        h.owner.forget(listOf(a))
        assertFalse(h.owner.ready(a,1536,a.previewSourceRevision()))
        assertTrue(h.owner.ready(b,1536,b.previewSourceRevision()))
        assertFalse(held.input.bitmap!!.isRecycled)
        held.close()
        assertTrue(held.input.bitmap!!.isRecycled)
        h.owner.close()
        assertEquals(0L,h.reserved)
    }
    @Test fun pressurePinsBorrowedPixelsAndOldCallbackCannotRetireNewEntry()=runBlocking {
        val h=Harness();val first=h.owner.acquire(photo());val image=first.input.bitmap!!
        val old=h.pressure.last();old()
        assertFalse(image.isRecycled);assertTrue(h.reserved>0)
        first.close();first.close();assertTrue(image.isRecycled);assertEquals(0L,h.reserved)
        val next=h.owner.acquire(photo());val current=next.input.bitmap!!
        old();next.close();assertFalse(current.isRecycled);assertTrue(h.reserved>0)
        h.owner.close();assertTrue(current.isRecycled);assertEquals(0L,h.reserved)
    }
    @Test fun retiringMaximumInputPinsTheBorrowAndNeverRetiresANewerWarmInput()=runBlocking {
        val h=Harness();val photo=photo()
        val hd=h.owner.acquire(photo,3072);val image=hd.input.bitmap!!
        h.owner.retire(hd.sourceToken)
        assertFalse(image.isRecycled);assertTrue(h.reserved>0)
        val warm=h.owner.acquire(photo,2048);val current=warm.input.bitmap!!
        h.owner.retire(hd.sourceToken)
        hd.close();warm.close()
        assertTrue(image.isRecycled);assertFalse(current.isRecycled)
        h.owner.acquire(photo,2048).use{assertSame(current,it.input.bitmap)}
        assertEquals(2,h.loads)
        h.owner.close();assertTrue(current.isRecycled);assertEquals(0L,h.reserved)
    }
    @Test fun threeTiersStayBoundedAndOnlyAnIdleLeastRecentTierIsEvicted()=runBlocking {
        val h=Harness()
        val photo=linear()
        val rev=photo.previewSourceRevision()
        try {
            val held=h.owner.acquire(photo,1536)
            h.owner.prefetchLinear(photo,2048,rev)
            h.owner.acquire(photo,3072).close()
            h.owner.prefetchLinear(photo,1024,rev)
            assertEquals(3,h.loads)
            h.owner.acquire(photo,1024).close()
            assertFalse(h.owner.ready(photo,2048,rev))
            assertTrue(h.owner.ready(photo,1536,rev))
            assertTrue(h.owner.ready(photo,3072,rev))
            h.owner.retire()
            assertFalse(held.input.bitmap!!.isRecycled)
            held.close()
            assertEquals(0L,h.reserved)
        } finally { h.owner.close() }
    }
    @Test fun maximumFrameDoesNotReplaceWarm2048OrClaimAnEvictedPrefetch()=runBlocking {
        val h=Harness();val photo=linear();val revision=photo.previewSourceRevision()
        h.owner.prefetchLinear(photo,2048,revision)
        assertTrue(h.owner.ready(photo,2048,revision))
        assertFalse(h.owner.ready(photo,2048,"different"))
        val first=h.owner.acquire(photo,2048)
        assertTrue(first.prefetched);first.close()
        val held=h.reserved
        val max=h.owner.acquire(photo,3072)
        assertTrue(h.reserved>held)
        assertNotSame(first.input,max.input)
        assertTrue(h.owner.ready(photo,2048,revision))
        max.close()
        assertFalse(max.input.bitmap!!.isRecycled)
        h.owner.acquire(photo,2048).use{assertSame(first.input,it.input);assertFalse(it.prefetched)}
        assertEquals(2,h.loads)
        h.pressure.first().invoke()
        assertFalse(h.owner.ready(photo,2048,revision))
        assertTrue(h.owner.ready(photo,3072,revision))
        h.pressure.last().invoke()
        assertTrue(max.input.bitmap!!.isRecycled)
        assertEquals(0L,h.reserved)
        h.owner.prefetchLinear(photo,2048,revision)
        assertTrue(h.owner.ready(photo,2048,revision))
        h.pressure.first().invoke()
        assertTrue(h.owner.ready(photo,2048,revision))
        h.owner.close();assertEquals(0L,h.reserved)
    }
    @Test fun cacheDenialKeepsActiveBorrowButRetainsNothingAfterIt()=runBlocking {
        val h=Harness();h.reject=true;val photo=photo()
        val first=h.owner.acquire(photo);val image=first.input.bitmap!!
        assertFalse(image.isRecycled);assertEquals(0L,h.reserved)
        first.close();assertTrue(image.isRecycled)
        h.owner.acquire(photo).use{assertNotEquals(first.sourceToken,it.sourceToken)};assertEquals(2,h.loads);h.owner.close()
    }
    @Test fun closeWaitsForReaderAndPreventsNewAcquisition()=runBlocking {
        val h=Harness();val photo=photo();val first=h.owner.acquire(photo);val image=first.input.bitmap!!
        h.owner.close();assertFalse(image.isRecycled);assertTrue(h.reserved>0)
        try{h.owner.acquire(photo);fail("closed owner admitted input")}catch(_:IllegalStateException){}
        first.close();assertTrue(image.isRecycled);assertEquals(0L,h.reserved)
    }
    @Test fun changedSourceCannotPublishNewCache()=runBlocking {
        val root=kotlin.io.path.createTempDirectory("refined-revision-").toFile()
        try {
            val file=File(root,"source").apply{writeBytes(byteArrayOf(1))}
            val photo=PhotoSource(file,"source","image/jpeg",32,24,1)
            lateinit var image:Bitmap
            var reservations=0
            val owner=RefinedPreviewSourceOwner({_,_->reservations++;AutoCloseable{}},{_,_->
                image=Bitmap.createBitmap(32,24,Bitmap.Config.ARGB_8888)
                file.appendBytes(byteArrayOf(2));RefinedPreviewInput(bitmap=image)
            })
            try{owner.acquire(photo);fail("changed source published")}catch(_:IllegalStateException){}
            assertTrue(image.isRecycled);assertEquals(0,reservations);owner.close()
        }finally{root.deleteRecursively()}
    }
    @Test fun cancelledColdLoadCannotPublishOrLeakPixels()=runTest {
        lateinit var image:Bitmap
        var reservations=0
        val owner=RefinedPreviewSourceOwner({_,_->reservations++;AutoCloseable{}},{_,_->
            image=Bitmap.createBitmap(32,24,Bitmap.Config.ARGB_8888)
            withContext(NonCancellable){delay(100)}
            RefinedPreviewInput(bitmap=image)
        })
        val work=launch{owner.acquire(photo()).close()};runCurrent();work.cancel();advanceUntilIdle()
        assertTrue(image.isRecycled);assertEquals(0,reservations);owner.close()
    }
    @Test fun completeFrameSourceSizeParticipatesInCacheIdentity()=runBlocking {
        val edges=mutableListOf<Int>()
        val owner=RefinedPreviewSourceOwner({_,_->AutoCloseable{}},{_,edge->
            edges+=edge
            RefinedPreviewInput(bitmap=Bitmap.createBitmap(32,24,Bitmap.Config.ARGB_8888))
        })
        val source=photo()
        try {
            owner.acquire(source,1400).close();owner.acquire(source,1400).close()
            owner.acquire(source,1200).close();owner.acquire(source).close()
            assertEquals(listOf(1400,1200,1536),edges)
        }finally{owner.close()}
    }

    @Test fun parkedQuickGridsEvictOldestAndTrimUnderPressure()=runBlocking {
        val file=File.createTempFile("quick-input-",".linear").apply{writeBytes(ByteArray(32*24*12))}
        ParkedPreviewGrids.clear()
        try {
            val sources=List(4){linear(file)}
            val inputs=sources.map{photo->photo.linearPreview(512).also{photo.parkPreview()}}
            assertNotSame(inputs[0],sources[0].linearPreview(512))
            assertSame(inputs[2],sources[2].linearPreview(512))
            ParkedPreviewGrids.clear()
            assertNotSame(inputs[3],sources[3].linearPreview(512))
        }finally{ParkedPreviewGrids.clear();file.delete()}
    }
    @Test fun preparedSpoolIsBorrowedOnceThenBecomesAnOrdinaryHit()=runBlocking {
        val file=File.createTempFile("zoom-input-",".linear").apply{writeBytes(ByteArray(32*24*12))}
        val source=linear(file)
        var bytes=0L
        lateinit var pressure:()->Unit
        val owner=RefinedPreviewSourceOwner({size,evict->bytes+=size;pressure=evict;AutoCloseable{bytes-=size}})
        try {
            owner.prefetchLinear(source,2048,source.previewSourceRevision())
            assertEquals(32*24*12+64L*1024,bytes)
            val first=owner.acquire(source,2048)
            first.use{assertTrue(it.prefetched);assertNotNull(it.input.linear)}
            owner.acquire(source,2048).use {
                assertFalse(it.prefetched);assertSame(first.input,it.input)
                pressure();assertTrue(bytes>0)
            }
            assertEquals(0L,bytes)
            owner.acquire(source,2048).use{assertFalse(it.prefetched);assertNotEquals(first.sourceToken,it.sourceToken)}
        }finally{owner.close();file.delete()}
        assertEquals(0L,bytes)
    }
    @Test fun speculativeSourceNeverReplacesAnExistingTierOrDecodesRasterOrStaleRevision()=runBlocking {
        val h=Harness();val raw=linear();val raster=photo()
        try {
            h.owner.prefetchLinear(raster,2048,raster.previewSourceRevision())
            h.owner.prefetchLinear(raw,2048,"obsolete")
            assertEquals(0,h.loads)
            val large=h.owner.acquire(raw,3072)
            large.close()
            h.owner.prefetchLinear(raw,2048,raw.previewSourceRevision())
            h.owner.acquire(raw,3072).use{assertSame(large.input,it.input);assertFalse(it.prefetched)}
            assertTrue(h.owner.ready(raw,2048,raw.previewSourceRevision()))
            assertEquals(2,h.loads)
            h.owner.retire()
            h.reject=true
            h.owner.prefetchLinear(raw,2048,raw.previewSourceRevision())
            assertEquals(0L,h.reserved)
            h.reject=false
            h.owner.acquire(raw,2048).use{assertFalse(it.prefetched)}
            assertEquals(4,h.loads)
        } finally {h.owner.close()}
    }
    @Test fun settledReadJoinsMatchingWorkAndPreemptionReleasesUnpublishedPixels()=runTest {
        val source=linear()
        val images=mutableListOf<Bitmap>()
        val owner=RefinedPreviewSourceOwner({_,_->AutoCloseable{}},{_,_->
            val image=Bitmap.createBitmap(32,24,Bitmap.Config.ARGB_8888)
            images+=image
            withContext(NonCancellable){delay(100)}
            RefinedPreviewInput(bitmap=image)
        })
        try {
            val preparing=launch{owner.prefetchLinear(source,2048,source.previewSourceRevision())}
            runCurrent()
            val settled=async{owner.acquire(source,2048)}
            runCurrent();assertFalse(settled.isCompleted)
            advanceUntilIdle();preparing.join()
            settled.await().use{assertTrue(it.prefetched);assertSame(images.single(),it.input.bitmap)}
            owner.retire()
            val cancelled=launch{owner.prefetchLinear(source,2048,source.previewSourceRevision())}
            runCurrent();cancelled.cancel();advanceUntilIdle()
            assertEquals(2,images.size);assertTrue(images.all{it.isRecycled})
        }finally{owner.close()}
    }

}
