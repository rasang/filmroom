package dev.filmroom
import android.app.*
import android.view.*
import android.graphics.*
import android.os.*
import dev.filmroom.model.*
import dev.filmroom.io.*
import dev.filmroom.export.*
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class,qualifiers="zh-rCN-w390dp-h850dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ToolbarVisualHostTest {
    private fun pause(ms:Long=490) = Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun capture(v: View, name:String, w:Int=390, h:Int=850) {
        fun exact(n:Int)=View.MeasureSpec.makeMeasureSpec(n,View.MeasureSpec.EXACTLY)
        v.measure(exact(w),exact(h))
        v.layout(0,0,w,h)
        val image=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val c=Canvas(image)
        c.drawColor(0xff151515.toInt())
        v.draw(c)
        val dir=File(System.getenv("RUNNER_TEMP"),"filmroom-ui")
        dir.mkdirs()
        val fold = v.findViewWithTag<View>("batch-fold")
        val sync = v.findViewWithTag<View>("batch-sync")
        val bounds=Rect(0,0,fold.width,fold.height)
        (v as ViewGroup).offsetDescendantRectToMyCoords(fold,bounds)
        val arrow = v.findViewWithTag<View>("batch-fold-chevron")
        val pos=Rect(0,0,arrow.width,arrow.height)
        (v as ViewGroup).offsetDescendantRectToMyCoords(arrow,pos)
        println("TOOLBAR $name $bounds $pos")
        val band = Bitmap.createBitmap(w * 2, (bounds.height()+12)*2, Bitmap.Config.ARGB_8888)
        val bandCanvas = Canvas(band)
        bandCanvas.drawColor(0xff181818.toInt())
        bandCanvas.scale(2f,2f)
        bandCanvas.translate(0f,6f-bounds.top)
        v.draw(bandCanvas)
        File(dir,"$name-band.png").outputStream().use { band.compress(Bitmap.CompressFormat.PNG,100,it) }
        File(dir,"$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
    }
    @Before fun setup() {
        resetAndroidViewModelFactoryForHostTest()
        L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        RuntimeEnvironment.getApplication().getSharedPreferences("local-session",0).edit().clear().commit()
    }
    private fun field(x:Any,k:String)=x.javaClass.getDeclaredField(k).apply{isAccessible=true}.get(x)
    @Test fun phone() = editor(390,850,"phone")
    @Test @Config(qualifiers="zh-rCN-w690dp-h800dp-port-mdpi") fun fold()=editor(690,800,"fold")
    @Test @Config(qualifiers="zh-rCN-w1024dp-h720dp-land-mdpi") fun tablet()=editor(1024,720,"tablet")
    @Suppress("UNCHECKED_CAST")
    private fun editor(w:Int,h:Int,name:String) {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val a=controller.get()
            val vm=androidx.lifecycle.ViewModelProvider(a)[EditorViewModel::class.java]
            repeat(28) { pause(10);Thread.sleep(5) }
            vm.localDetailEnabled=false
            val root=field(a,"root") as View
            val entries=field(vm,"entries") as MutableMap<String,BatchEntry>
            val state=field(vm,"mutable") as MutableStateFlow<EditorUiState>
            val params=EditorState()
            val colors=listOf(0xffbea05b,0xff587d90,0xffba6346,0xff676953,0xff9b626d,0xff935629,0xff4d8068,0xff68686a,0xff427695)
            val bitmap=Bitmap.createBitmap(240,300,Bitmap.Config.ARGB_8888)
            colors.forEachIndexed { i,col ->
                val image=if(i==2) bitmap else Bitmap.createBitmap(120,150,Bitmap.Config.ARGB_8888)
                image.eraseColor(col.toInt())
                val src=PhotoSource(File(a.cacheDir,"photo$i"),"IMG_130$i.jpg","image/jpeg",3000,3750,20)
                entries[src.cacheKey]=BatchEntry(src,EditHistory(params),image)
            }
            val src=entries.values.toList()[2].source
            state.value=EditorUiState(photo=src,original=bitmap,rendered=bitmap,parameters=params,renderedParameters=params)
            pause()
            capture(root,name+"-stack",w,h)
            root.findViewWithTag<View>("batch-fold").performClick()
            pause()
            capture(root,name+"-strip",w,h)
        }
    }
}
