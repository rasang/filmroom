package dev.filmroom.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import dev.filmroom.crop.CropPreview
import dev.filmroom.crop.CropSnapshot
import dev.filmroom.imprint.ImprintPlan
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ZoomFrameDrawingHostTest {
    @Test fun opaqueZoomFramePreservesBakedDateInsideFullyCoveredViewport() {
        val source=PhotoSource(java.io.File("dated"),"dated","image/jpeg",6144,8192,0)
        val params=EditorState(filmBorder=false,useGpu=true,
            imprint=ImprintSettings(dateStyle="contax_t2",manualDateTime="2026-12-31 15:10:00"))
        val photo=Bitmap.createBitmap(768,1024,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.BLACK)}
        val crop=CropSnapshot.create(photo.width,photo.height,source.originalWidth,source.originalHeight,params.crop)
        val plan=ImprintPlan.create(params.imprint,source.photoMetadata,photo.width,photo.height)
        val stamp=plan.stamps.single()
        val base=CropPreview.compose(photo,crop,plan)
        val high=Bitmap.createBitmap(1536,2048,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.GREEN);setHasAlpha(false)}
        val output=Bitmap.createBitmap(384,512,Bitmap.Config.ARGB_8888)
        val view=PhotoView(ApplicationProvider.getApplicationContext())
        try {
            view.layout(0,0,output.width,output.height)
            view.bitmap=base
            view.bindDetail(source,params,true,presentedBorder=true)
            view.bindCrop(crop,photo,params.crop,false){_,_->}
            view.bindImprint(plan)
            // An integral 1:1 mapping keeps the date pixel-exact while all four edges lie offscreen.
            view.restoreViewerState(floatArrayOf(2f,.7421875f,.7421875f))
            val v=view.viewport
            assertTrue(v.left < -1 && v.top < -1 && v.left+v.imageWidth>output.width+1 && v.top+v.imageHeight>output.height+1)
            view.zoomFrame=high
            view.draw(Canvas(output))
            assertEquals(Color.GREEN,output.getPixel(5,5))
            var litPixels=0
            for(y in stamp.top until stamp.bottom)for(x in stamp.left until stamp.right) {
                val expected=base.getPixel(x,y)
                if(Color.red(expected)>64) {
                    assertEquals(expected,output.getPixel(x+v.left.toInt(),y+v.top.toInt()))
                    litPixels++
                }
            }
            assertTrue("Baked date must contain visible glyphs",litPixels>0)
        } finally {view.close();photo.recycle();base.recycle();high.recycle();output.recycle()}
    }

    @Test fun wholeFrameOwnershipSuspendsRoiAndFailureRestoresIt(){
        val base=Bitmap.createBitmap(300,200,Bitmap.Config.ARGB_8888)
        val high=Bitmap.createBitmap(1800,1200,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.GREEN)}
        val output=Bitmap.createBitmap(300,200,Bitmap.Config.ARGB_8888)
        val view=PhotoView(ApplicationProvider.getApplicationContext())
        fun await(check:()->Boolean){repeat(1000){
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
            if(check())return
            Thread.sleep(2)
        };error("Timed out")}
        try {
            view.configureDetail(dev.filmroom.roi.EditorDetailControllerTest.FakeProvider())
            view.layout(0,0,300,200);view.bitmap=base
            val source=dev.filmroom.io.PhotoSource(java.io.File("zoom-fallback"),"zoom-fallback","image/jpeg",3000,2000,0)
            view.bindDetail(source,dev.filmroom.model.EditorState(),true)
            view.pinch(2.0,150.0,100.0);await{view.detailCacheBytes>0}
            view.setWholeFrameDetailActive(true);assertNull(view.detailKey)
            view.zoomFrame=high;view.draw(Canvas(output))
            assertEquals(Color.GREEN,output.getPixel(150,100))
            view.zoomFrame=null;view.setWholeFrameDetailActive(false)
            await{view.detailKey!=null && view.detailCacheBytes>0}
        }finally{view.close();base.recycle();high.recycle();output.recycle()}
    }
    @Test fun zoomFrameUsesFullFrameBoundsForPlainAndPreImagedPhotos() {
        val base=Bitmap.createBitmap(300,200,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.BLUE)}
        val high=Bitmap.createBitmap(1800,1200,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.GREEN)}
        val view=PhotoView(ApplicationProvider.getApplicationContext())
        val output=Bitmap.createBitmap(300,200,Bitmap.Config.ARGB_8888)
        try {
            view.layout(0,0,300,200);view.bitmap=base;view.zoomFrame=high
            view.preImagingCompositionPreview=true;view.draw(Canvas(output))
            assertEquals(Color.GREEN,output.getPixel(150,100));assertEquals(Color.GREEN,output.getPixel(2,2))
            view.preImagingCompositionPreview=false;view.draw(Canvas(output))
            assertEquals(Color.GREEN,output.getPixel(150,100))
            view.preImagingCompositionPreview=true;view.zoomFrame=null;view.draw(Canvas(output))
            assertEquals(Color.BLUE,output.getPixel(150,100))
        } finally {view.close();base.recycle();high.recycle();output.recycle()}
    }
}
