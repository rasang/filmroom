package dev.filmroom.ui

import android.app.Application
import android.graphics.*
import dev.filmroom.border.BorderSnapshot
import dev.filmroom.crop.CropSnapshot
import dev.filmroom.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PendingCompositionGeometryHostTest {
 private fun bitmap(w:Int,h:Int,color:Int)=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888).apply{eraseColor(color)}
 private fun assertPendingBlue(view: PhotoView) {
  val out = bitmap(view.width, view.height, Color.BLACK)
  try {
   view.draw(Canvas(out))
   val aperture = checkNotNull(view.compositionAperture())
   // The four-by-four alignment grid draws translucent white over the exact center.
   // Verify the settled blue pixels in all 16 cells and the blue under the grid.
   for (row in 0..3) for (col in 0..3) {
    val x = (aperture.left + (col + .5f) * aperture.width() / 4).toInt()
    val y = (aperture.top + (row + .5f) * aperture.height() / 4).toInt()
    assertEquals("Pending cell $col,$row", Color.BLUE, out.getPixel(x, y))
   }
   val center = out.getPixel(aperture.centerX().toInt(), aperture.centerY().toInt())
   assertEquals(255, Color.blue(center))
   assertEquals(Color.red(center), Color.green(center))
   assertTrue(Color.red(center) in 1..254)
  } finally { out.recycle() }
 }
 @Test fun pending135DirectionBlocksOldOverlayAndGesturesUntilMatchingFrame(){
  val source=bitmap(300,200,Color.RED);var desired=CompositionTransform(zoom=2.0,targetAspect=1.5)
  val old=BorderSnapshot.fixed135("fixture","pending",300,200,composition=desired)
  val exact=bitmap(old.outputWidth,old.outputHeight,Color.BLUE)
  val overlay=bitmap(old.outputWidth,old.outputHeight,Color.TRANSPARENT)
  val view=PhotoView(RuntimeEnvironment.getApplication()).apply{layout(0,0,400,400);bitmap=exact}
  var events=0
  fun bind(s:BorderSnapshot,o:Bitmap){view.bindComposition(s,source,desired,true,o){t,_->desired=t;events++}}
  try{
   bind(old,overlay);view.pan(15.0,0.0);view.finishCompositionGesture();assertTrue(view.isLiveComposition)
   desired=desired.copy(targetAspect=2.0/3);bind(old,overlay)
   assertTrue(view.isCompositionEditing);assertFalse(view.compositionGeometryReady);assertFalse(view.isLiveComposition)
   assertPendingBlue(view);val count=events
   view.pan(40.0,30.0);view.pinch(2.0,200.0,200.0);view.finishCompositionGesture();assertEquals(count,events)
   // Rapid back-and-forth requests cannot revive a mismatched overlay.
   desired=desired.copy(targetAspect=1.5);bind(old,overlay);assertTrue(view.compositionGeometryReady)
   desired=desired.copy(targetAspect=2.0/3);bind(old,overlay);assertFalse(view.compositionGeometryReady)
   val next=BorderSnapshot.fixed135("fixture","pending",300,200,composition=desired)
   val nextExact=bitmap(next.outputWidth,next.outputHeight,Color.GREEN);val nextOverlay=bitmap(next.outputWidth,next.outputHeight,Color.TRANSPARENT)
   try{view.bitmap=nextExact;bind(next,nextOverlay);assertTrue(view.compositionGeometryReady);view.pan(10.0,0.0);assertTrue(view.isLiveComposition);assertTrue(events>count)}finally{view.close();nextExact.recycle();nextOverlay.recycle()}
  }finally{view.close();source.recycle();exact.recycle();overlay.recycle()}
 }
 @Test fun pendingPlainPresetKeepsDisplayedAspectAndIgnoresMovesButFreeAspectIsImmediate(){
  val source=bitmap(300,200,Color.RED);var settings=CropSettings(CropMode.SQUARE,CompositionTransform(zoom=2.0))
  val old=CropSnapshot.create(300,200,settings=settings);val exact=bitmap(old.outputWidth,old.outputHeight,Color.BLUE)
  val view=PhotoView(RuntimeEnvironment.getApplication()).apply{layout(0,0,400,400);bitmap=exact};var events=0
  fun bind(s:CropSnapshot){view.bindCrop(s,source,settings,true){t,_->settings=settings.copy(transform=t);events++}}
  try{
   bind(old);view.pan(10.0,0.0);view.finishCompositionGesture();assertTrue(view.isLiveComposition)
   settings=settings.copy(mode=CropMode.RATIO_2_3);bind(old)
   assertFalse(view.compositionGeometryReady);assertFalse(view.isLiveComposition);assertTrue(view.isCompositionEditing)
   assertEquals(1.0,view.viewport.imageWidth/view.viewport.imageHeight,1e-9);assertPendingBlue(view)
   val count=events;view.pan(10.0,0.0);view.pinch(1.1,200.0,200.0);view.finishCompositionGesture();assertEquals(count,events)
   val next=CropSnapshot.create(300,200,settings=settings);bind(next);assertTrue(view.compositionGeometryReady)
   view.pan(10.0,0.0);assertTrue(view.isLiveComposition);assertTrue(events>count)
   settings=CropSettings(CropMode.FREE,settings.effectiveTransform(300,200).copy(targetAspect=1.8));bind(next)
   assertTrue("FREE uses source-space selection, not the old fixed aperture",view.compositionGeometryReady)
   val before=events;view.pan(5.0,0.0);assertTrue(events>before);assertTrue(view.isLiveComposition)
  }finally{view.close();source.recycle();exact.recycle()}
 }
}
