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
class BatchVisualHostTest {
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
            vm.toolsCollapsed=true
            (field(a,"batchPanel") as BatchPreviewPanel).cancelDrag(true)
            pause()
            capture(root,name+"-hidden",w,h)
            if (name=="phone") {
                showBatchSync(a,vm.batchPhotos,src.cacheKey){}
                pause()
                val dlg=checkNotNull(ShadowDialog.getLatestDialog())
                val content=dlg.window!!.decorView
                capture(content,"sync")
                content.findViewWithTag<View>("batch-sync-choose").performClick()
                pause()
                content.findViewWithTag<View>("batch-sync-expand:1").performClick()
                pause()
                capture(content,"fields")
                dlg.dismiss()
                val picker=BatchExportPicker(a,vm.batchPhotos,ExportPanelViews(a))
                val export=runBatchPhotoPanel(a,src,params,ExportFormat.entries,null,picker,{}){_,_,_,_->}
                pause()
                capture(export.window!!.decorView,"export")
                export.dismiss()
            }
        }
    }
    @Test fun queue() {
        val id=ExportJobStore.newId()
        val jobs=(0..8).map{i->ExportJob(ExportJobStore.newId(),100L+i,EditorState(),2000,1500,ExportFormat.JPEG,95,
            state=when { i<3->ExportJobState.COMPLETED;i==3->ExportJobState.RUNNING;else->ExportJobState.PENDING },
            mediaUri=if (i<3) "content://media/external/images/media/${i+1}" else null,
            batch=BatchTag(id,i,9))}
        val queue=kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { ExportQueue.get(RuntimeEnvironment.getApplication()) }
        val colors=listOf(0xffbea05b,0xff587d90,0xffba6346,0xff676953,0xff9b626d,0xff935629,0xff4d8068,0xff68686a,0xff427695)
        jobs.forEachIndexed { i, job ->
            queue.store.update(job)
            val dir=queue.store.directory(job.id)
            val tile=Bitmap.createBitmap(120,150,Bitmap.Config.ARGB_8888)
            tile.eraseColor(colors[i].toInt())
            File(dir,if(i<3) "final-preview.jpg" else "original-preview.jpg").outputStream().use { tile.compress(Bitmap.CompressFormat.JPEG,95,it) }
            tile.recycle()
        }
        val intent=android.content.Intent(RuntimeEnvironment.getApplication(),ExportQueueActivity::class.java).putExtra(ExportQueueActivity.EXTRA_JOB_ID,jobs[3].id)
        Robolectric.buildActivity(ExportQueueActivity::class.java,intent).setup().use{controller->
            val a=controller.get()
            pause()
            ExportQueueActivity::class.java.getDeclaredMethod("render",List::class.java).apply{isAccessible=true}.invoke(a,jobs)
            capture(a.window.decorView,"queue")
            repeat(32) { pause(20);Thread.sleep(10) }
            capture(a.window.decorView,"queue")
        }
    }
}
