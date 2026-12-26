package dev.filmroom

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.EditorLayoutPolicy
import dev.filmroom.ui.EditorSystemBars
import dev.filmroom.ui.FilmPickerOverlay
import dev.filmroom.ui.GlyphAlignedSectionTitleView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Host window adaptation only: not physical hinge/posture or phone display verification. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29,31,35],qualifiers="w600dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoldableWindowLayoutHostTest {
    @Before fun setup(){
        resetAndroidViewModelFactoryForHostTest();val app=RuntimeEnvironment.getApplication();L10n.choose(app,"zh")
        app.getSharedPreferences("local-session",0).edit().clear().commit()
        android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale",Float::class.javaPrimitiveType).apply{isAccessible=true}.invoke(null,0f)
    }
    @org.junit.After fun cleanup(){android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale",Float::class.javaPrimitiveType).apply{isAccessible=true}.invoke(null,1f);RuntimeEnvironment.setFontScale(1f)}
    private fun idle(){Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))}
    private fun root(a:MainActivity)=a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    private fun all(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList())
    private fun layout(a:MainActivity,w:Int,h:Int){repeat(2){root(a).measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));root(a).layout(0,0,w,h);idle()}}
    private fun wide(a:MainActivity)=all(root(a)).any{it.tag=="landscape-parameters-scroll"}

    private fun bindPreview(a: MainActivity): EditorViewModel {
        val vm = ViewModelProvider(a)[EditorViewModel::class.java]
        val operation = EditorViewModel::class.java.getDeclaredField("operationJob").apply { isAccessible = true }
        val deadline = System.nanoTime() + 10_000_000_000L
        while ((operation.get(vm) as? kotlinx.coroutines.Job)?.isCompleted != true && System.nanoTime() < deadline) {
            idle()
            Thread.sleep(5)
        }
        assertTrue(vm.state.value.startupReady)
        // Enable the real controls without a JNI render or a picker round trip.
        val preview = checkNotNull(BitmapFactory.decodeResource(a.resources, R.drawable.dusk_coast))
        val source = dev.filmroom.io.PhotoSource(File(a.cacheDir, "fold-preview"), "coast.webp",
            "image/webp", preview.width, preview.height, 0)
        val parameters = vm.state.value.parameters.selectIndependentBorder(
            IndependentBorderSelection.Template(IndependentBorderTemplate.SOLID_SQUARES_135, frame = 29))
        @Suppress("UNCHECKED_CAST")
        val state = EditorViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
            .get(vm) as kotlinx.coroutines.flow.MutableStateFlow<EditorUiState>
        state.value = EditorUiState(photo = source, original = preview, rendered = preview,
            parameters = parameters, renderedParameters = parameters)
        idle()
        return vm
    }

    @Test @Config(sdk=[35], qualifiers="w393dp-h852dp-mdpi")
    fun foldBackFromTwoPanePickerKeepsTheViewedStockAfterStartingOnBorders() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val vm = bindPreview(c.get())
            val before = vm.state.value
            fun changeWindow(w: Int, h: Int) {
                val old = c.get()
                c.configurationChange(Configuration(old.resources.configuration).apply {
                    screenWidthDp = w
                    screenHeightDp = h
                    orientation = Configuration.ORIENTATION_PORTRAIT
                }).visible()
                idle()
                assertNotSame(old, c.get())
                layout(c.get(), w, h)
                assertEquals(w >= 600, wide(c.get()))
                assertSame(vm, ViewModelProvider(c.get())[EditorViewModel::class.java])
                assertSame(before.photo, vm.state.value.photo)
                assertSame(before.original, vm.state.value.original)
                assertEquals(before.parameters, vm.state.value.parameters)
            }
            fun picker() = checkNotNull(root(c.get()).findViewWithTag<FilmPickerOverlay>("film-stock-expanded"))
            fun grid() = picker().findViewWithTag<ScrollView>("film-stock-grid")
            layout(c.get(), 393, 852)
            assertFalse(wide(c.get()))
            assertTrue(root(c.get()).findViewWithTag<View>("independentBorder").performClick())
            assertNotNull(root(c.get()).findViewWithTag<View>("independent-border-panel"))

            changeWindow(840, 900)
            assertFalse(vm.filmPickerExpanded)
            assertTrue(root(c.get()).findViewWithTag<View>("film-stock-expand").performClick())
            layout(c.get(), 840, 900)
            assertTrue(vm.filmPickerExpanded)
            // configurationChange recreates the activity but the host display
            // still reports the phone width on its next automatic traversal.
            root(c.get()).apply {
                measure(View.MeasureSpec.makeMeasureSpec(840, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
                layout(0, 0, 840, 900)
            }
            assertEquals(840, grid().width)
            grid().scrollTo(0, 0)
            val deck = grid().getChildAt(0) as ViewGroup
            assertEquals(6, (0 until deck.childCount).count { deck.getChildAt(it).top == 0 })
            val filters = picker().findViewWithTag<View>("film-filter-scroll")
            assertTrue(filters.width > 700)
            grid().apply { scrollTo(0, (getChildAt(0).height - height) / 2) }
            val stock = checkNotNull(picker().viewportStockId())
            assertTrue(stock.isNotEmpty())

            changeWindow(393, 852)
            assertTrue(picker().isExpanded && grid().isShown)
            assertTrue(vm.filmPickerExpanded)
            val restored = checkNotNull(grid().findViewWithTag<View>(stock))
            val visible = Rect()
            assertTrue(stock, restored.getGlobalVisibleRect(visible))
            assertEquals(stock, restored.height, visible.height())
            picker().dismiss(animated = false)
            assertFalse(vm.filmPickerExpanded)
        }
    }

    @Test @Config(sdk=[35])
    fun twoPaneBorderAndPaperKeepTheirHeadingsAndReachableControls() {
        for ((w, h, font) in listOf(Triple(792, 360, 1f), Triple(600, 800, 1f),
                Triple(600, 800, 1.4f), Triple(1200, 800, 1f))) {
            val window = "${w}x${h}-font$font"
            RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-mdpi")
            RuntimeEnvironment.setFontScale(font)
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val a = controller.get()
                bindPreview(a)
                layout(a, w, h)
                fun tagged(tag: String) = all(root(a)).single { it.tag == tag }
                val scroll = tagged("landscape-parameters-scroll") as ScrollView
                fun bounds(view: View) = Rect(0, 0, view.width, view.height).apply {
                    scroll.offsetDescendantRectToMyCoords(view, this)
                }
                fun visible(view: View) {
                    val area = Rect()
                    val id = "$window ${view.tag ?: (view as? TextView)?.text}"
                    assertTrue(id, view.isShown && view.getGlobalVisibleRect(area))
                    assertEquals(id, view.width, area.width())
                    assertEquals(id, view.height, area.height())
                    if (view is TextView && view.text.isNotEmpty()) {
                        val lines = checkNotNull(view.layout)
                        assertTrue(id, lines.lineCount in 1..view.maxLines)
                        assertEquals(id, view.text.length, lines.getLineEnd(lines.lineCount - 1))
                        for (line in 0 until lines.lineCount) {
                            assertEquals(id, 0, lines.getEllipsisCount(line))
                            assertTrue("$id line $line exceeds ${lines.width}", lines.getLineMax(line) <= lines.width + 1f)
                        }
                    }
                }
                fun heading(section: String, label: Int): Rect {
                    val group = tagged("parameter-section:$section")
                    val title = all(group).filterIsInstance<TextView>().single { it.text.toString() == a.getString(label) }
                    assertTrue(window, title is GlyphAlignedSectionTitleView)
                    assertNotNull(window, title.compoundDrawablesRelative[0])
                    scroll.scrollTo(0, bounds(group).top)
                    visible(title)
                    return bounds(title)
                }
                val title = heading("independentBorder", R.string.border_panel_tool)
                val master = bounds(tagged("border-master-switch"))
                assertTrue("One row for border title and switch $window",
                    title.right <= master.left && title.centerY() in master.top until master.bottom)
                val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                try {
                    root(a).draw(Canvas(image))
                    File("build/fold-window-renders").apply { mkdirs() }.resolve("border-$window.png")
                        .outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                } finally { image.recycle() }
                for (tag in listOf("master-switch", "exposure", "format:135", "format:120",
                        "orientation:0", "orientation:1", "white-holes", "frame-label",
                        "previous-frame", "edit-frame", "next-frame")) {
                    val view = tagged("border-$tag")
                    scroll.scrollTo(0, bounds(view).top)
                    visible(view)
                    assertTrue("$window $tag", view.isEnabled && (tag == "frame-label" || view.isClickable))
                }
                assertTrue(tagged("print").performClick())
                layout(a, w, h)
                heading("paper", R.string.text_813cd5bf9234)
            }
        }
    }
    @Test fun boundaryAndNarrowMultiwindowPolicy(){
        assertFalse(EditorLayoutPolicy.usesTwoPanes(599,800));assertTrue(EditorLayoutPolicy.usesTwoPanes(600,800));assertTrue(EditorLayoutPolicy.usesTwoPanes(601,800))
        assertTrue(EditorLayoutPolicy.usesTwoPanes(840,900));assertFalse(EditorLayoutPolicy.usesTwoPanes(393,852))
        assertTrue(EditorLayoutPolicy.usesTwoPanes(480,320));assertFalse(EditorLayoutPolicy.usesTwoPanes(480,320,true));assertTrue(EditorLayoutPolicy.usesTwoPanes(640,800,true))
    }
    @Test fun unfoldedPortraitUsesRealSectionsAndKeepsStatusBar(){
        for((w,h) in listOf(599 to 800,600 to 800,601 to 800,840 to 900,393 to 852)){
            RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-mdpi")
            Robolectric.buildActivity(MainActivity::class.java).setup().use{c->
                val a=c.get();layout(a,w,h);assertEquals(w>=600,wide(a));assertFalse(EditorSystemBars.hidesStatusBar(a))
                if(w>=600){
                    val section=all(root(a)).single{it.tag=="parameter-section:filmStock"}
                    val photo=MainActivity::class.java.getDeclaredField("photo").apply{isAccessible=true}.get(a) as View
                    val photoXY=IntArray(2);val sectionXY=IntArray(2);photo.getLocationInWindow(photoXY);section.getLocationInWindow(sectionXY)
                    assertTrue("Preview retains usable width",photo.width>=w/2)
                    assertTrue("Controls are beside, not below preview",sectionXY[0]>=photoXY[0]+photo.width)
                    val image=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);root(a).draw(Canvas(image))
                    File("build/fold-window-renders").apply{mkdirs()}.resolve("api${android.os.Build.VERSION.SDK_INT}-${w}x$h.png").outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)};image.recycle()
                }
            }
        }
    }
    @Test fun actualMultiwindowUsesCurrentWindowWidthNotPhysicalDevice(){
        for((w,h) in listOf(640 to 800,480 to 320,393 to 852)){
            RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-mdpi")
            Robolectric.buildActivity(MainActivity::class.java).use{c->
                Shadows.shadowOf(c.get()).setInMultiWindowMode(true);c.setup();layout(c.get(),w,h)
                assertEquals(w>=600,wide(c.get()));assertFalse(EditorSystemBars.hidesStatusBar(c.get()))
            }
        }
    }
    @Test fun foldUnfoldRetainsPhotoParametersAndCompositionDraft(){
        RuntimeEnvironment.setQualifiers("w600dp-h800dp-mdpi")
        Robolectric.buildActivity(MainActivity::class.java).setup().use{c->
            val a=c.get();val vm=ViewModelProvider(a)[EditorViewModel::class.java]
            val deadline=System.nanoTime()+10_000_000_000L;while(!vm.state.value.startupReady && System.nanoTime()<deadline){idle();Thread.sleep(5)};assertTrue(vm.state.value.startupReady)
            @Suppress("UNCHECKED_CAST") val state=EditorViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<EditorUiState>
            val photo=dev.filmroom.io.PhotoSource(File(a.cacheDir,"fold-state-fixture"),"fixture","image/png",64,48,0)
            val parameters=vm.state.value.parameters.copy(brightness=1.5f,crop=dev.filmroom.model.CropSettings(mode=dev.filmroom.model.CropMode.SQUARE))
            state.value=EditorUiState(photo=photo,parameters=parameters,compositionEditing=true,canUndo=true);idle()
            for((w,h) in listOf(393 to 852,840 to 900,600 to 800)){
                c.configurationChange(Configuration(c.get().resources.configuration).apply{screenWidthDp=w;screenHeightDp=h;orientation=Configuration.ORIENTATION_PORTRAIT}).visible();idle();layout(c.get(),w,h)
                assertSame(vm,ViewModelProvider(c.get())[EditorViewModel::class.java]);assertSame(photo,vm.state.value.photo);assertEquals(parameters,vm.state.value.parameters)
                assertTrue(vm.state.value.compositionEditing);assertTrue(vm.state.value.canUndo);assertEquals(w>=600,wide(c.get()));assertFalse(EditorSystemBars.hidesStatusBar(c.get()))
            }
            state.value=state.value.copy(compositionEditing=false);idle()
            val categories=MainActivity::class.java.getDeclaredField("categoryBar").apply{isAccessible=true}.get(c.get()) as View
            all(categories).single{it.tag=="grain"}.performClick();layout(c.get(),600,800)
            val scroll=all(root(c.get())).single{it.tag=="landscape-parameters-scroll"} as ScrollView
            scroll.scrollTo(0,100);val savedY=scroll.scrollY;assertTrue("Actual scroll establishes restoration precondition",savedY>0)
            for((w,h) in listOf(393 to 852,600 to 800)){
                c.configurationChange(Configuration(c.get().resources.configuration).apply{screenWidthDp=w;screenHeightDp=h;orientation=Configuration.ORIENTATION_PORTRAIT}).visible();idle();layout(c.get(),w,h)
            }
            assertEquals(savedY,(all(root(c.get())).single{it.tag=="landscape-parameters-scroll"} as ScrollView).scrollY)
            assertEquals(parameters,vm.state.value.parameters);assertSame(photo,vm.state.value.photo)
        }
    }
}
