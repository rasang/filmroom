package dev.filmroom

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.filmroom.ui.FilmStockArtwork
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],qualifiers="w360dp-h780dp-440dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmStockArtworkHostTest {
    @org.junit.Before fun chosenLanguageForLegacyFixture(){resetAndroidViewModelFactoryForHostTest();dev.filmroom.i18n.L10n.choose(org.robolectric.RuntimeEnvironment.getApplication(),"zh")} 
    private fun all(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList())
    @Test fun filmExposureLeadsAndPrintExposureFollowsPaper() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val a=controller.get()
            val group=MainActivity::class.java.getDeclaredField("group").apply{isAccessible=true}
            val selected=MainActivity::class.java.getDeclaredField("selected").apply{isAccessible=true}
            val build=MainActivity::class.java.getDeclaredMethod("buildTools").apply{isAccessible=true}
            group.set(a,"adjust");selected.set(a,"");build.invoke(a)
            val exposure=all(a.window.decorView).filterIsInstance<Button>().single{it.tag=="filmExposure"}
            val row=exposure.parent as ViewGroup
            assertSame(exposure,row.getChildAt(0));assertEquals("brightness",row.getChildAt(1).tag)
            group.set(a,"print");selected.set(a,"");build.invoke(a)
            val print=all(a.window.decorView).filterIsInstance<Button>().single{it.tag=="printExposureEv"}
            val printRow=print.parent as ViewGroup
            assertEquals("paper",printRow.getChildAt(0).tag)
            assertSame(print,printRow.getChildAt(1))
        }
    }
    @Suppress("UNCHECKED_CAST")
    @Test fun print2302UsesPrintMediumArtworkAndKeepsProfileAcrossSessionRoundTrip() {
        try { for((w,h) in listOf(360 to 780,740 to 320)) {
            RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-mdpi")
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val a=controller.get()
                val model=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
                val flow=EditorViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}.get(model) as MutableStateFlow<EditorUiState>
                val state=dev.filmroom.model.EditorState(filmStock="kodak_doublex",paperStock="kodak_2302",outputRoute="print")
                val restored=dev.filmroom.model.EditorState.fromJson(state.json())
                assertEquals(state,restored);assertEquals("kodak_2302",restored.paperStock)
                assertEquals("kodak_doublex",restored.frameStock)
                flow.value=EditorUiState(parameters=restored)
                MainActivity::class.java.getDeclaredField("group").apply{isAccessible=true}.set(a,"print")
                MainActivity::class.java.getDeclaredField("selected").apply{isAccessible=true}.set(a,"paper")
                MainActivity::class.java.getDeclaredMethod("buildTools").apply{isAccessible=true}.invoke(a)
                val paper=all(a.window.decorView).filterIsInstance<Button>().single{it.text.contains("2302")}
                assertNotNull(paper.compoundDrawables[1])
                assertTrue(paper.contentDescription.toString().contains("2302"))
            }
        }} finally { RuntimeEnvironment.setQualifiers("w360dp-h780dp-440dpi") }
    }
    @Test fun cameraProfilesHaveCorrectArtworkOrNeutralFallbackAndPrintMediaHaveNone() {
        val context=RuntimeEnvironment.getApplication()
        val profiles=JSONObject(context.assets.open("engine-data/profile_catalog.json").bufferedReader().use{it.readText()}).getJSONArray("profiles")
        val ids=(0 until profiles.length()).map{profiles.getJSONObject(it)}.filter{it.getString("kind") in listOf("negative","reversal")}.map{it.getString("id")}.toSet()
        assertEquals(27,ids.size);assertEquals(ids,FilmStockArtwork.physicalStockByProfile.keys)
        assertEquals(25,FilmStockArtwork.physicalStockByProfile.values.toSet().size)
        for(id in ids){
            val bitmap=context.assets.open(FilmStockArtwork.assetPath(id)!!).use{BitmapFactory.decodeStream(it)}
            assertNotNull(id,bitmap);assertEquals(240,bitmap.width);assertEquals(240,bitmap.height);assertTrue(bitmap.hasAlpha())
            assertFalse(id,FilmStockArtwork.drawable(context,id) is android.graphics.drawable.VectorDrawable)
        }
        assertEquals(FilmStockArtwork.assetPath("kodak_portra_800"),FilmStockArtwork.assetPath("kodak_portra_800_push1"))
        assertEquals(FilmStockArtwork.assetPath("kodak_portra_800"),FilmStockArtwork.assetPath("kodak_portra_800_push2"))
        assertNotEquals(FilmStockArtwork.cardLabel("kodak_portra_800_push1",""),FilmStockArtwork.cardLabel("kodak_portra_800_push2",""))
        assertNull(FilmStockArtwork.assetPath("kodak_2302"))
        assertFalse(context.assets.list("film-rolls")!!.contains("kodak_2302.webp"))
        assertNull(FilmStockArtwork.assetPath("unknown_stock"))
        assertTrue(FilmStockArtwork.drawable(context,"unknown_stock") is android.graphics.drawable.VectorDrawable)
    }
}
