package dev.filmroom.roi

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import dev.filmroom.engine.DetailUnavailable
import dev.filmroom.engine.OriginalRegionGrid
import dev.filmroom.engine.originalSampleFits
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import dev.filmroom.ui.PhotoView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
class OriginalWarmupTest {
    private val source=PhotoSource(File("raw"),"50mp","image/x-adobe-dng",6144,8192,0,linearFile=File("linear"))
    private val params=EditorState()
    private val view=Viewport().apply{size(900,1200);sourceAspect(.75);pinch(2.0,450.0,600.0)}
    private val fake=EditorDetailControllerTest.FakeProvider().apply { regionGrid=OriginalRegionGrid(400,400) }
    private val hints=mutableListOf<PixelRect>()
    private var gate:CompletableDeferred<Unit>?=null
    private var rejectOnce:Throwable?=null
    private var idle=true
    private val provider=object:EditorDetailProvider by fake {
        override suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession {
            hints+=initialRegion
            val wait=gate
            if(wait!=null)withContext(NonCancellable){wait.await()}
            rejectOnce?.let{rejectOnce=null;throw it}
            return fake.openOriginal(source,parameters,initialRegion)
        }
    }
    private fun owner()=EditorDetailController(provider,view,{},retryIdle={idle},warmUnderlay={true})
    private fun advance(ms:Long)=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun await(check:()->Boolean) {
        repeat(500) {advance(5);if(check())return;Thread.sleep(2)}
        error("Timed out")
    }
    @Test fun wideViewportOnlyBuildsOnceAndDoesNotDrawUntilActualDemand() {
        val c=owner()
        c.bind(source,params,true,originalGrid=true)
        advance(179)
        assertTrue(hints.isEmpty())
        advance(1)
        val active=fake.sessions.single()
        val r=hints.single().sampleRect(active.key)
        assertTrue(originalSampleFits(r.width,r.height))
        assertTrue(active.calls.isEmpty())
        assertFalse(c.displayingOriginalGrid)
        assertNull(c.key)
        assertEquals(DetailPhase.ZoomRequired,c.status.phase)
        view.pinch(1.5,450.0,600.0) // 3x still exceeds the original sample budget.
        c.demand(false)
        advance(300)
        assertNull(c.key)
        assertTrue(active.calls.isEmpty())
        view.pinch(2.0,450.0,600.0)
        c.demand(true)
        advance(50)
        assertTrue(active.calls.isEmpty())
        c.demand(false)
        assertTrue(c.displayingOriginalGrid)
        await{c.cacheBytes>0}
        assertEquals(1,hints.size)
        view.pinch(.4,450.0,600.0)
        c.demand(false)
        assertNull(c.key)
        c.forEachDrawable{fail("hidden output")}
        view.pinch(2.5,450.0,600.0)
        c.demand(false)
        assertSame(active.key,c.key)
        assertEquals(1,hints.size)
        c.close()
        await{active.closed}
    }

    @Test fun promoteInFlightUsesLatestCenterAndDrainsStaleBuildOnEdit() {
        for(edit in listOf(false,true)) {
            view.restore(2.0,0.0,0.0)
            val c=owner()
            gate=CompletableDeferred()
            val before=hints.size
            c.bind(source,params,true,originalGrid=true)
            advance(200)
            assertEquals(before+1,hints.size)
            view.pinch(3.0,12.0,17.0)
            c.demand(false)
            if(edit)c.bind(source,params.copy(brightness=.5f),false,originalGrid=true)
            gate!!.complete(Unit)
            advance(10)
            val session=fake.sessions.last()
            if(edit) {
                await{session.closed}
                assertTrue(session.calls.isEmpty())
                assertNull(c.key)
            } else {
                await{session.calls.isNotEmpty()}
                val r=checkNotNull(view.visibleRect(session.key))
                assertEquals((r.left+r.width/2)/400*400 to (r.top+r.height/2)/400*400,session.calls.first())
                assertTrue(c.displayingOriginalGrid)
            }
            assertEquals(before+1,hints.size)
            c.close()
            await{session.closed}
        }
    }

    @Test fun speculativeRejectionDoesNotDisableOrLoopVisibleWork() {
        for(during in listOf(false,true)) {
            view.restore(2.0,0.0,0.0)
            val c=owner()
            val n=hints.size
            rejectOnce=DetailUnavailable("BUDGET_EXCEEDED")
            if(during)gate=CompletableDeferred()
            c.bind(source,params,true,originalGrid=true)
            advance(200)
            repeat(12){c.demand(false)}
            advance(200)
            assertEquals(n+1,hints.size)
            view.pinch(3.0,450.0,600.0)
            c.demand(false)
            gate?.complete(Unit)
            await{c.cacheBytes>0}
            assertEquals(n+2,hints.size)
            assertEquals(view.visibleRect(c.key!!),hints.last())
            c.close()
        }
    }

    @Test fun expiryAndGestureNeverLetPendingVisibleOpenDrawBelowThreshold() {
        val c=owner()
        c.bind(source,params,true,originalGrid=true)
        advance(200)
        val active=fake.sessions.single()
        advance(6100)
        await{active.closed}
        repeat(10){c.bind(source,params,true,originalGrid=true)}
        advance(500)
        assertEquals(1,hints.size)
        view.pinch(3.0,450.0,600.0)
        c.demand(false)
        view.pinch(.4,450.0,600.0)
        c.demand(false)
        advance(500)
        assertEquals(1,hints.size)
        assertNull(c.key)
        c.close()
    }

    @Test fun requiresHdUnderlayLinearSourceIdleAndCorrectLifecycle() {
        val photo=PhotoView(RuntimeEnvironment.getApplication())
        val base=Bitmap.createBitmap(1152,1536,Bitmap.Config.ARGB_8888)
        val mid=Bitmap.createBitmap(1536,2048,Bitmap.Config.ARGB_8888)
        val hd=Bitmap.createBitmap(2304,3072,Bitmap.Config.ARGB_8888)
        try {
            photo.configureDetail(provider)
            photo.layout(0,0,900,1200)
            photo.bitmap=base
            photo.bindDetail(source,params,true)
            photo.pinch(2.1,450.0,600.0)
            photo.zoomFrame=mid
            photo.setWholeFrameDetailActive(true,true)
            advance(500)
            assertTrue(hints.isEmpty())
            photo.zoomFrame=hd
            photo.setWholeFrameDetailActive(true,true)
            advance(500)
            val session=fake.sessions.single()
            assertNull(photo.detailKey)
            photo.setForeground(false)
            await{session.closed}
        } finally {photo.close();hd.recycle();mid.recycle();base.recycle()}
        val c=owner()
        idle=false
        c.bind(source,params,true,originalGrid=true)
        advance(500)
        idle=true
        c.bind(PhotoSource(File("jpg"),"jpg","image/jpeg",6144,8192,0),params,true,originalGrid=true)
        advance(500)
        assertEquals(1,hints.size)
        c.close()
    }

    @Test fun explicitMemoryFallbackWarmsOnlyTheAuthorized2048Underlay() {
        val photo=PhotoView(RuntimeEnvironment.getApplication())
        val base=Bitmap.createBitmap(1152,1536,Bitmap.Config.ARGB_8888)
        val mid=Bitmap.createBitmap(1536,2048,Bitmap.Config.ARGB_8888)
        val replacement=Bitmap.createBitmap(1536,2048,Bitmap.Config.ARGB_8888)
        try {
            photo.configureDetail(provider)
            photo.layout(0,0,900,1200)
            photo.bitmap=base
            photo.bindDetail(source,params,true)
            photo.pinch(2.1,450.0,600.0)
            photo.zoomFrame=mid
            photo.setWholeFrameDetailActive(true,true)
            advance(500)
            assertTrue(hints.isEmpty())
            photo.setWholeFrameDetailActive(true,true,allowFallbackWarmup=true)
            advance(179)
            assertTrue(hints.isEmpty())
            advance(1)
            val session=fake.sessions.single()
            assertTrue(session.calls.isEmpty());assertNull(photo.detailKey)
            photo.pinch(3.0,450.0,600.0)
            await{photo.detailCacheBytes>0}
            assertSame(session.key,photo.detailKey);assertEquals(1,hints.size)
            photo.zoomFrame=replacement
            await{session.closed}
            photo.pinch(.4,450.0,600.0)
            photo.setWholeFrameDetailActive(true,true)
            advance(500)
            assertEquals(1,hints.size);assertNull(photo.detailKey)
            assertFalse(mid.isRecycled);assertFalse(replacement.isRecycled)
        } finally {photo.close();replacement.recycle();mid.recycle();base.recycle()}
    }

    @Test fun hiddenPressureReleaseNeverResurrectsStaleStateOrDisablesRealDemand() {
        val c=owner()
        c.bind(source,params,true,originalGrid=true)
        advance(200)
        val old=fake.sessions.single()
        old.retire!!.invoke()
        await{old.closed}
        assertNull(c.key)
        view.pinch(3.0,450.0,600.0)
        c.demand(false)
        await{c.cacheBytes>0}
        assertEquals(2,hints.size)
        c.close()
    }

    @Test fun replacingWholeFrameCannotRearmPrewarmButNewScienceAndRevisionCan() {
        val c=owner()
        val file=File.createTempFile("preview",".linear",RuntimeEnvironment.getApplication().cacheDir)
        val photo=PhotoSource(File("raw"),"photo","image/dng",6144,8192,0,linearFile=file)
        try {
            c.bind(photo,params,true,originalGrid=true)
            advance(200)
            val first=fake.sessions.single()
            c.bind(photo,params,false,originalGrid=false)
            await{first.closed}
            repeat(3){c.bind(photo,params,true,originalGrid=true);advance(250)}
            assertEquals(1,hints.size)
            val changed=params.copy(brightness=.5f)
            c.bind(photo,changed,true,originalGrid=true)
            await{fake.sessions.size==2}
            val second=fake.sessions.last()
            file.appendBytes(byteArrayOf(1))
            c.bind(photo,changed,true,originalGrid=true)
            await{second.closed && fake.sessions.size==3}
            assertEquals(3,hints.size)
            assertTrue(fake.sessions.all{it.calls.isEmpty()})
        }finally{c.close();file.delete()}
    }

    @Test fun demotedVisibleBuildDoesNotReopenAfterPressureOrExpiry() {
        for(pressure in listOf(true,false)) {
            view.restore(6.0,0.0,0.0)
            val c=owner()
            val n=hints.size
            c.bind(source,params,true,originalGrid=true)
            await{c.cacheBytes>0}
            val original=fake.sessions.last()
            view.restore(2.0,0.0,0.0)
            c.demand(false)
            assertNull(c.key)
            if(pressure)original.retire!!.invoke() else advance(6100)
            await{original.closed}
            repeat(4){c.bind(source,params,true,originalGrid=true);advance(250)}
            assertEquals(n+1,hints.size)
            view.restore(6.0,0.0,0.0)
            c.demand(false)
            await{c.cacheBytes>0}
            assertEquals(n+2,hints.size)
            c.close()
        }
    }

    @Test fun aWarmGridThatCannotCoverTheNewViewReplansOnceWithoutRelaxingTheCap() {
        for(mode in listOf("ready","opening","reversedPinch")) {
            view.restore(if(mode=="reversedPinch")4.0 else 2.0,0.0,0.0)
            val n=hints.size
            val visible=PixelRect(2255,2982,4129,5480)
            gate=if(mode!="ready")CompletableDeferred() else null
            val adaptive=object:EditorDetailProvider by provider {
                override suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession {
                    fake.regionGrid=if(hints.size==n)OriginalRegionGrid(212,215) else OriginalRegionGrid(243,185)
                    return provider.openOriginal(source,parameters,initialRegion)
                }
            }
            val c=EditorDetailController(adaptive,view,{},visibleRegion={visible},retryIdle={true},warmUnderlay={true})
            c.bind(source,params,true,originalGrid=true)
            advance(200)
            if(mode=="reversedPinch") {
                view.restore(2.5,0.0,0.0)
                c.demand(true)
            }
            view.restore(3.28,0.0,0.0)
            c.demand(false)
            gate?.complete(Unit)
            await{c.cacheBytes>0}
            assertEquals(2,hints.size-n)
            assertTrue(fake.sessions[fake.sessions.lastIndex-1].closed)
            assertTrue(fake.sessions[fake.sessions.lastIndex-1].calls.isEmpty())
            assertEquals(visible,hints.last())
            assertEquals(112L,fake.sessions.last().regionGrid!!.cellCount(visible))
            c.close()
        }
    }

    @Test fun uncertainGpuCompletionDuringPrewarmCannotRetryOrPublish() {
        for(inFlight in listOf(false,true)) {
            view.restore(2.0,0.0,0.0)
            val n=hints.size
            gate=if(inFlight)CompletableDeferred() else null
            rejectOnce=DetailUnavailable("GPU_COMPLETION_UNCERTAIN")
            val c=owner()
            c.bind(source,params,true,originalGrid=true)
            advance(220)
            view.restore(6.0,0.0,0.0)
            c.demand(false)
            gate?.complete(Unit)
            repeat(5){advance(500);c.demand(false)}
            assertEquals(1,hints.size-n)
            assertEquals(DetailFailure.GpuCompletionUncertain,c.status.failure)
            assertEquals(DetailPhase.Fallback,c.status.phase)
            assertNull(c.key)
            c.close()
        }
    }

    @Test fun focusPredictionBoundsCenterErrorAcrossBothEndsOfTheGesture() {
        // At a fixed focus the displacement range for 2x -> [3x, 6x]
        // is [400,800] in X. The old 3x-only guess missed by 400 at 6x.
        val current=PixelRect(0,0,3000,2000)
        val focus=2700.0 to 400.0
        val hint=current.warmHint(2.0,focus)
        val x=hint.left+hint.width/2
        val y=hint.top+hint.height/2
        assertTrue(current.covers(hint))
        for(zoom in listOf(3.0,4.0,5.0,6.0)) {
            assertTrue(kotlin.math.abs(x-(1500+1200*(1.0-2.0/zoom)))<=201.0)
            assertTrue(kotlin.math.abs(y-(1000-600*(1.0-2.0/zoom)))<=101.0)
        }
    }

    @Test fun warmHintAlwaysFitsIncludingPanoramaAndOddEdges() {
        for(w in listOf(1,2,13,513,4095,8192,30000))for(h in listOf(1,3,511,4096,12001)) {
            val r=PixelRect(3,7,w+3,h+7)
            for(z in listOf(2.0,2.9,3.0,6.0)) {
                val hint=r.warmHint(z)
                assertTrue(hint.width>0 && hint.height>0 && r.covers(hint))
                assertEquals(r.left+r.width/2,hint.left+hint.width/2)
                assertEquals(r.top+r.height/2,hint.top+hint.height/2)
                assertTrue(originalSampleFits(hint.width+2,hint.height+2))
            }
        }
    }
}
