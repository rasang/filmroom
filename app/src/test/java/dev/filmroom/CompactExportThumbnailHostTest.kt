package dev.filmroom

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.export.*
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import dev.filmroom.ui.ExportPreviewView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompactExportThumbnailHostTest {
 private fun views(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{views(v.getChildAt(it))}else emptyList())
 private fun job(state:ExportJobState)=ExportJob(UUID.randomUUID().toString(),1,EditorState(),4000,3000,ExportFormat.JPEG,95,state,ExportDisplayProgress(8,1,1),mediaUri=if(state==ExportJobState.COMPLETED)"content://media/external/images/media/42" else null)
 private fun render(a:ExportQueueActivity,j:ExportJob){
  // These are terminal-layout fixtures, not a live three-image presentation.
  a.previewSequenceEnabled=false
  ExportQueueActivity::class.java.getDeclaredMethod("render",List::class.java).apply{isAccessible=true}.invoke(a,listOf(j))}
 private fun layout(a:ExportQueueActivity,w:Int,h:Int):View {
  val v=a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
  v.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));v.layout(0,0,w,h);return v
 }
 private fun setup(w:Int,h:Int,font:Float){resetAndroidViewModelFactoryForHostTest();RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-${if(w>h)"land" else "port"}-mdpi");RuntimeEnvironment.setFontScale(font);dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")}
 private fun capture(root:View,name:String){
  val photo=javaClass.getResourceAsStream("/queue/public-source.jpg").use{BitmapFactory.decodeStream(it)}
  views(root).filterIsInstance<ExportPreviewView>().forEach{it.show(photo,"public-layout-fixture");(it.parent as ViewGroup).let{p->(0 until p.childCount).map(p::getChildAt).filterIsInstance<ImageView>().forEach{v->v.visibility=View.GONE}}}
  // Keep screenshots local to this run rather than overwriting historical evidence.
  val out=File(System.getenv("FILMROOM_COMPACT_THUMBNAIL_EVIDENCE_DIR")
   ?: File(RuntimeEnvironment.getApplication().cacheDir,"compact-export-thumbnail-evidence").path).apply{mkdirs()}
  val b=Bitmap.createBitmap(root.width,root.height,Bitmap.Config.ARGB_8888);root.draw(Canvas(b));File(out,"$name.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()
 }
 @Test fun capturePortraitCompleted(){setup(360,780,1f);try{Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->render(c.get(),job(ExportJobState.COMPLETED).copy(metadataWarning="fixture",message="已保存\n部分照片元信息未能完整保留，详情见原始诊断。"));capture(layout(c.get(),360,780),"portrait")}}finally{RuntimeEnvironment.setFontScale(1f)}}
 @Test fun completedCardKeepsEffectsBesideDeleteWhenDetailsToggle(){
  try {
   for(language in listOf("zh","en","ja","ko")) for((width,scale) in listOf(360 to 1f,320 to 1f,280 to 2f)){
    setup(width,780,scale)
    dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),language)
    Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{host->
     val activity=host.get()
     val job=job(ExportJobState.COMPLETED)
     render(activity,job)
     val root=layout(activity,width,780)
     val preview=root.findViewWithTag<Button>("card-preview:${job.id}")
     val effect=root.findViewWithTag<Button>("history-effects:${job.id}")
     val more=root.findViewWithTag<View>("card-more:${job.id}")
     val bar=effect.parent as ViewGroup
     val actions=(0 until bar.childCount).map(bar::getChildAt).filterIsInstance<Button>().filter{it.isShown}
     assertEquals(2,actions.size)
     assertSame(preview,actions[0])
     assertSame(effect,actions[1])
     val label="$language ${width}dp ×$scale"
     assertEquals(label,preview.top,effect.top)
     assertTrue(label,preview.right<=effect.left)
     for(button in actions){
      assertTrue(label,button.width>=48 && button.height>=48)
      assertTrue(label,button.left>=bar.paddingLeft && button.right<=bar.width-bar.paddingRight)
      assertTrue(label,button.bottom<=bar.height)
      assertFalse(label,button.contentDescription.isNullOrBlank())
      if(width>=360 && scale==1f){
       assertTrue(label,button.lineCount<=1)
       for(line in 0 until button.lineCount)assertEquals(label,0,button.layout.getEllipsisCount(line))
      }
     }
     assertFalse(label,more.contentDescription.isNullOrBlank())
     assertTrue(label,more.performClick())
     val menu=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
     assertNotNull(label,menu)
     val menuViews=views(menu.window!!.decorView)
     val detail=menuViews.filterIsInstance<Button>().single{it.tag=="menu-details"}
     val delete=menuViews.filterIsInstance<Button>().single{it.tag=="history-delete:${job.id}"}
     assertTrue(label,(detail.parent as ViewGroup).indexOfChild(detail)<(delete.parent as ViewGroup).indexOfChild(delete))
     menu.dismiss()
    }
   }
  } finally {setup(360,780,1f)}
 }
 @Test fun compactStatesHaveInsetAndRetainTextWidthAcrossWindowsAndFonts(){
  try{for((w,h) in listOf(320 to 720,360 to 780,740 to 360)){for(font in listOf(1f,1.8f)){setup(w,h,font)
   for(state in listOf(ExportJobState.COMPLETED,ExportJobState.PENDING,ExportJobState.RETRY,ExportJobState.CANCELLED)){
    Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
     val j=job(state);render(c.get(),j);val root=layout(c.get(),w,h)
     val card=views(root).single{it.tag=="export-job:${j.id}"} as ViewGroup
     val inner=card.getChildAt(0) as ViewGroup
     val image=views(card).filterIsInstance<ExportPreviewView>().single();val frame=image.parent as FrameLayout
     assertTrue(frame.clipToOutline)
     assertTrue("Leading inset inside card padding",frame.left>=10)
     assertTrue("Top inset inside card padding",frame.top>=10)
     val expectedW=if(w<=361)82 else 92
     val expectedH=if(w<=361)94 else 100
     assertEquals(expectedW,frame.width);assertEquals(expectedH,frame.height)
     assertTrue("Bottom clearance",inner.height-frame.bottom>=10)
     val info=(frame.parent as ViewGroup).getChildAt(1)
     assertTrue("Body width preserved (${info.width})",info.width>=140)
     views(info).filterIsInstance<Button>().filter{it.isShown}.forEach{assertTrue(it.width>0);assertTrue(it.left>=0);assertTrue(it.right<=(it.parent as View).width)}
     if(state==ExportJobState.COMPLETED)capture(root,"${w}x$h-font$font")
    }
   }
  }}}finally{RuntimeEnvironment.setFontScale(1f);RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")}
 }
 @Test fun savedMetadataWarningRemainsVisibleWhileDiagnosticsAreFolded(){
  val raw="Metadata fixture: GPSVersionID omitted; original capture fields retained"
  try{for(font in listOf(1f,1.8f)){setup(320,720,font)
   Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
    val a=c.get();val j=job(ExportJobState.COMPLETED).copy(metadataWarning=raw,message="Saved fixture")
    render(a,j);val root=layout(a,320,720)
    val card=views(root).single{it.tag=="export-job:${j.id}"} as ViewGroup
    fun texts()=views(card).filterIsInstance<TextView>()
    val shortWarning=dev.filmroom.i18n.L10n.text(R.string.flow_metadata)
    fun warning()=texts().single{it.text.toString()==shortWarning}
    assertEquals(View.VISIBLE,warning().visibility)
    assertFalse("Raw metadata diagnostics remain folded off-card",texts().any{it.text.toString().contains(raw)})
    assertTrue(texts().any{it.text.toString().contains(dev.filmroom.i18n.L10n.text(R.string.text_1bd91a7d0c53)) && it.visibility==View.VISIBLE})
    val frame=views(card).filterIsInstance<ExportPreviewView>().single().parent as View
    assertTrue((card.getChildAt(0).height)-frame.bottom>=10)
    render(a,j.copy(completionViewed=true));layout(a,320,720);assertEquals(View.VISIBLE,warning().visibility);assertEquals(shortWarning,warning().text)
    // Open V3 Export Detail Sheet via title tap to inspect folded diagnostics.
    views(card).single{it.tag=="card-title:${j.id}"}.performClick()
    val sheet=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
    assertNotNull(sheet)
    val dialogViews=views(sheet.window!!.decorView)
    val diagnostic=dialogViews.filterIsInstance<TextView>().single{it.tag=="history-raw:${j.id}"}
    assertEquals(View.GONE,diagnostic.visibility)
    dialogViews.single{it.tag=="history-diagnostics:${j.id}"}.performClick()
    assertEquals(View.VISIBLE,diagnostic.visibility);assertTrue(diagnostic.text.toString().endsWith(raw))
    sheet.dismiss()
    assertEquals(View.VISIBLE,warning().visibility);assertEquals(shortWarning,warning().text)
    render(a,j.copy(state=ExportJobState.FAILED,message="codec failure fixture"));layout(a,320,720)
    val status=views(card).filterIsInstance<TextView>().single{it.tag=="card-status:${j.id}"}
    assertEquals(View.VISIBLE,status.visibility)
    assertTrue(status.text.contains(dev.filmroom.i18n.L10n.text(R.string.text_6e4445df6957)))
    assertEquals(raw,j.metadataWarning) // Presentation never mutates retained metadata diagnostics.
   }
  }}finally{RuntimeEnvironment.setFontScale(1f)}
 }
 @Test fun runningAndExpandedLayoutsResetCompactInsets(){setup(360,780,1f)
  Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use{c->
   val j=job(ExportJobState.COMPLETED);render(c.get(),j);layout(c.get(),360,780)
   val card=views(c.get().window.decorView).single{it.tag=="export-job:${j.id}"} as ViewGroup
   val inner=card.getChildAt(0) as ViewGroup
   val frame=views(card).filterIsInstance<ExportPreviewView>().single().parent as FrameLayout
   assertEquals(10,frame.left);assertEquals(94,frame.height)
   // V3 keeps compact cover bounds stable across RUNNING and COMPLETED without 176dp height jumps.
   render(c.get(),j.copy(state=ExportJobState.RUNNING,progress=ExportDisplayProgress(3,1,10)));layout(c.get(),360,780)
   assertEquals(10,frame.left);assertEquals(94,frame.height)
   render(c.get(),j);layout(c.get(),360,780);assertEquals(10,frame.left);assertEquals(94,frame.height)
   inner.layoutDirection=View.LAYOUT_DIRECTION_RTL;layout(c.get(),360,780)
   assertEquals("Relative inset follows RTL leading edge",10,inner.width-frame.right)
  }
 }
}
