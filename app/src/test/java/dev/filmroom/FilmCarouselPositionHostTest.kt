package dev.filmroom

import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],qualifiers="w360dp-h780dp-mdpi")
class FilmCarouselPositionHostTest {
    @org.junit.Before fun chosenLanguageForLegacyFixture(){resetAndroidViewModelFactoryForHostTest();dev.filmroom.i18n.L10n.choose(org.robolectric.RuntimeEnvironment.getApplication(),"zh")} 
    private fun all(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList())
    private fun root(a:MainActivity)=a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    private fun layout(a:MainActivity,w:Int=360,h:Int=780){val root=root(a);root.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));root.layout(0,0,w,h);shadowOf(android.os.Looper.getMainLooper()).idle()}
    private fun strip(a:MainActivity,key:String)=all(root(a)).filterIsInstance<HorizontalScrollView>().single{it.tag=="strip:$key"}
    private fun model(a:MainActivity)=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
    @Suppress("UNCHECKED_CAST") private fun fixture(a:MainActivity,parameters:EditorState=EditorState()){
        val flow=EditorViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}.get(model(a)) as MutableStateFlow<EditorUiState>
        val bitmap=Bitmap.createBitmap(8,8,Bitmap.Config.ARGB_8888)
        flow.value=EditorUiState(photo=PhotoSource(File(a.cacheDir,"carousel-fixture"),"fixture.jpg","image/jpeg",8,8,100),original=bitmap,parameters=parameters)
        shadowOf(android.os.Looper.getMainLooper()).idle();layout(a)
    }
    @Test fun filmClicksPreserveExplicitRouteAndCorrectionControlsExplainTemporaryDisable(){
        Robolectric.buildActivity(MainActivity::class.java).setup().use{c->
            val a=c.get();val original=EditorState(brightness=.6f,grain=.2f,scanWhiteCorrection=true,scanBlackCorrection=true).selectOutputRoute("direct")
            fixture(a,original)
            fun clickFilm(id:String){FilmPickerHost(a).apply{open();choose(id)};layout(a)}
            clickFilm("kodak_ektachrome_100")
            assertEquals("direct",model(a).state.value.parameters.outputRoute)
            assertEquals("direct",model(a).state.value.parameters.preferredOutputRoute)
            clickFilm("kodak_gold_200")
            val current=model(a).state.value.parameters
            assertEquals("direct",current.outputRoute);assertEquals("direct",current.preferredOutputRoute)
            assertEquals(.6f,current.brightness,0f);assertEquals(.2f,current.grain,0f)
            assertTrue(current.scanWhiteCorrection);assertTrue(current.scanBlackCorrection)
            MainActivity::class.java.getDeclaredField("group").apply{isAccessible=true}.set(a,"scan")
            MainActivity::class.java.getDeclaredField("selected").apply{isAccessible=true}.set(a,"scanWhiteCorrection")
            MainActivity::class.java.getDeclaredMethod("buildTools").apply{isAccessible=true}.invoke(a);layout(a)
            val control=all(root(a)).filterIsInstance<dev.filmroom.ui.SettledChoiceSelector>().single()
            assertFalse("Unsupported control must be visibly disabled",control.isEnabled)
            assertTrue("It shows effective OFF, not a misleading enabled choice",control.contentDescription.toString().contains("关闭"))
            assertTrue(all(root(a)).filterIsInstance<android.widget.TextView>().any{it.text.toString()==a.getString(R.string.route_correction_preference_retained)})
            assertTrue("Stored user preference was not erased",model(a).state.value.parameters.scanWhiteCorrection)
        }
    }
    @Test fun parameterToolStripDoesNotRecenterWhenItsValueChanges(){
        Robolectric.buildActivity(MainActivity::class.java).setup().use{c->
            val a=c.get();fixture(a);layout(a,320,640)
            all(root(a)).filterIsInstance<Button>().first{it.text.toString()=="调整"}.performClick();layout(a,320,640)
            val tools=strip(a,"tools:adjust");tools.fullScroll(View.FOCUS_RIGHT);layout(a,320,640)
            // Film exposure now leads the adjustment row. Select the actual last tool
            // instead, retaining the original nonzero-scroll/no-jump regression purpose.
            all(tools).filterIsInstance<Button>().single{it.tag=="saturation"}.performClick();layout(a,320,640)
            val scrolled=strip(a,"tools:adjust");val x=scrolled.scrollX;assertTrue("strip=${scrolled.width}, content=${scrolled.getChildAt(0).width}",x>0)
            val before=model(a).state.value.parameters
            model(a).parameters(before.copy(saturation=1.2f));layout(a,320,640)
            assertEquals(1.2f,model(a).state.value.parameters.saturation,0f)
            assertEquals(before.filmExposure,model(a).state.value.parameters.filmExposure,0f)
            assertEquals("saturation",all(strip(a,"tools:adjust")).filterIsInstance<Button>().single{it.isSelected}.tag)
            assertEquals(x,strip(a,"tools:adjust").scrollX)
        }
    }

}
