package dev.filmroom.imprint

import android.app.AlertDialog
import android.app.Application
import android.app.DatePickerDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.RadioGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import dev.filmroom.EditorUiState
import dev.filmroom.EditorViewModel
import dev.filmroom.MainActivity
import dev.filmroom.resetAndroidViewModelFactoryForHostTest
import dev.filmroom.border.BorderCatalog
import dev.filmroom.border.Format135
import dev.filmroom.border.MediumFormat
import dev.filmroom.ui.CenteredChoiceRail
import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.CropMode
import dev.filmroom.model.EditorState
import dev.filmroom.ui.PhotoView
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.time.Duration

/** Real Activity callbacks, retained ViewModel and presentation pipeline. Only science is stubbed.
 * This is host lifecycle coverage, not device/GPU or photographic film-color acceptance. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class,qualifiers="w400dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImprintActivityHostTest {
    @Before fun isolate() {
        resetAndroidViewModelFactoryForHostTest()
        val app=RuntimeEnvironment.getApplication()
        dev.filmroom.i18n.L10n.choose(app,"en")
        app.getSharedPreferences("local-session",0).edit().clear().commit()
        // Match existing real-import Activity fixtures for engine/export disk admission.
        org.robolectric.shadows.ShadowStatFs.registerStats(app.filesDir.path,4096,1_000_000,1_000_000)
    }
    private fun all(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList())
    private fun idleUi()=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
    private fun click(dialog:AlertDialog,which:Int) {
        // Android queues onShow/default button dismissal; exercise installed listeners after dispatch.
        idleUi();dialog.getButton(which).performClick();idleUi()
        if(which==AlertDialog.BUTTON_NEGATIVE)assertFalse(dialog.isShowing)
    }
    private fun await(message:String,diagnostic:()->String={""},done:()->Boolean) {
        repeat(1500) {shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10));if(done())return;Thread.sleep(5)}
        error("Imprint Activity timeout: $message ${diagnostic()}")
    }
    /** Opt-in evidence is drawn from actual mounted Android views, never recreated UI. */
    private fun capture(name:String,view:View,width:Int=0,maxHeight:Int=0) {
        val configured=System.getProperty("filmroom.imprint.evidenceDir")?.takeIf{it.isNotBlank()} ?: return
        val directory=File(configured).canonicalFile
        val repository=generateSequence(File(System.getProperty("user.dir")).canonicalFile){it.parentFile}
            .firstOrNull{File(it,"settings.gradle.kts").isFile}
        require(repository==null || !directory.toPath().startsWith(repository.toPath())){"Evidence must be outside the source tree"}
        check(directory.mkdirs() || directory.isDirectory)
        if(width>0) {
            view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxHeight,View.MeasureSpec.AT_MOST))
            view.layout(0,0,width,view.measuredHeight)
        }
        require(view.width>0 && view.height>0){"Evidence view has not been laid out"}
        val image=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(image))
            File(directory,"$name.png").outputStream().use{check(image.compress(Bitmap.CompressFormat.PNG,100,it))}
        }finally{image.recycle()}
        File(directory,"README.txt").writeText("Actual MainActivity, imprint dialog and native date picker Android views drawn with Robolectric native Canvas. Scientific rendering uses a tiny fixture stub. These are host UI evidence, not device screenshots or film-color acceptance.\n")
    }
    /** Verify the mounted native actions, not merely the existence of their listeners. */
    private fun capturePicker(name:String,dialog:AlertDialog,width:Int,maxHeight:Int) {
        val root=dialog.window!!.decorView as ViewGroup
        fun idName(view:View)=if(view.id==View.NO_ID)"none" else runCatching{view.resources.getResourceEntryName(view.id)}.getOrDefault(view.id.toString())
        fun tree():String=buildString {
            fun appendView(view:View,depth:Int) {
                val visible=android.graphics.Rect();val hasVisible=view.getGlobalVisibleRect(visible)
                val local=android.graphics.Rect();view.getDrawingRect(local)
                if(view!==root)root.offsetDescendantRectToMyCoords(view,local)
                val params=view.layoutParams
                append("  ".repeat(depth));append(view.javaClass.simpleName)
                append(" id=${idName(view)} tag=${view.tag} visibility=${view.visibility} shown=${view.isShown}")
                append(" bounds=$local measured=${view.measuredWidth}x${view.measuredHeight} minimum=${view.minimumWidth}x${view.minimumHeight}")
                append(" globalVisible=$hasVisible:$visible params=${params?.javaClass?.simpleName}:${params?.width}x${params?.height}")
                if(params is LinearLayout.LayoutParams)append(" weight=${params.weight}")
                if(view is ScrollView)append(" scrollY=${view.scrollY} childHeight=${view.getChildAt(0)?.height} canScrollUp=${view.canScrollVertically(-1)} canScrollDown=${view.canScrollVertically(1)}")
                if(view is android.widget.HorizontalScrollView)append(" scrollX=${view.scrollX} childWidth=${view.getChildAt(0)?.width} canScrollLeft=${view.canScrollHorizontally(-1)} canScrollRight=${view.canScrollHorizontally(1)}")
                if(view is TextView)append(" text=${view.text.toString().replace('\n',' ').take(90)}")
                append('\n')
                if(view is ViewGroup)repeat(view.childCount){appendView(view.getChildAt(it),depth+1)}
            }
            appendView(root,0)
        }
        // Validate the framework's original WRAP_CONTENT window before any screenshot remeasure.
        // Forcing screen width first could hide clipping in a narrower real dialog window.
        val before=tree()
        capture("$name-original-window",root)
        System.getProperty("filmroom.imprint.evidenceDir")?.takeIf{it.isNotBlank()}?.let {
            File(it,"$name-original-window-view-bounds.txt").writeText(before)
        }
        fun assertGeometry() {
            val bounds=android.graphics.Rect(0,0,root.width,root.height)
            val visibleRoot=android.graphics.Rect()
            assertTrue("$name decor is visible",root.getGlobalVisibleRect(visibleRoot))
            assertTrue("$name decor fits the requested viewport",root.width<=width && root.height<=maxHeight)
            val touchMinimum=(48*root.resources.displayMetrics.density+.5f).toInt()
            val actions=listOf(AlertDialog.BUTTON_NEGATIVE,AlertDialog.BUTTON_POSITIVE).map { which ->
                val button=dialog.getButton(which)
                assertNotNull("$name action $which",button)
                assertTrue("$name action $which is shown",button.isShown)
                assertTrue("$name action $which is enabled and clickable",button.isEnabled && button.isClickable)
                assertTrue("$name action $which needs a 48dp touch target, got ${button.width}x${button.height}",
                    button.width>=touchMinimum && button.height>=touchMinimum)
                val local=android.graphics.Rect();button.getDrawingRect(local);root.offsetDescendantRectToMyCoords(button,local)
                assertTrue("$name action $which is entirely inside decor: $local vs $bounds",bounds.contains(local))
                val visible=android.graphics.Rect()
                assertTrue("$name action $which has visible pixels",button.getGlobalVisibleRect(visible))
                assertTrue("$name action $which stays inside the global visible decor: $visible vs $visibleRoot",visibleRoot.contains(visible))
                assertEquals("$name action $which width must not be clipped",button.width,visible.width())
                assertEquals("$name action $which height must not be clipped",button.height,visible.height())
                visible
            }
            assertFalse("$name native actions must not overlap",android.graphics.Rect.intersects(actions[0],actions[1]))
            // Material TimePicker embeds its action row inside TimePicker itself. Check its actual clock
            // and header, not the ancestor that intentionally contains the two action buttons.
            val bodies=all(root).filter {
                it.javaClass.simpleName in setOf("RadialTimePickerView","DayPickerView","YearPickerView","NumberPicker") ||
                    idName(it) in setOf("time_header","date_picker_header")
            }
            assertTrue("$name must expose native picker content for the overlap check",bodies.isNotEmpty())
            for(body in bodies) {
                val visible=android.graphics.Rect()
                if(body.isShown && body.getGlobalVisibleRect(visible))for(action in actions)
                    assertFalse("$name native actions overlap ${body.javaClass.simpleName} ${idName(body)}: $action vs $visible",
                        android.graphics.Rect.intersects(action,visible))
            }
            val configuration=root.resources.configuration
            if(configuration.screenWidthDp<360 || configuration.screenHeightDp<480 || configuration.fontScale>1.35f) {
                val columns=all(root).filterIsInstance<android.widget.NumberPicker>().filter{it.isShown}
                assertTrue("$name compact native picker exposes its value columns",columns.size>=2)
                val columnBounds=columns.map { column ->
                    val visible=android.graphics.Rect()
                    assertTrue("$name numeric column ${idName(column)} is visible",column.getGlobalVisibleRect(visible))
                    assertTrue("$name numeric column ${idName(column)} stays within the visible decor",visibleRoot.contains(visible))
                    assertEquals("$name numeric column ${idName(column)} must not be clipped horizontally",column.width,visible.width())
                    assertEquals("$name numeric column ${idName(column)} must not be clipped vertically",column.height,visible.height())
                    visible
                }
                for(i in columnBounds.indices)for(j in i+1 until columnBounds.size)
                    assertFalse("$name numeric columns must not overlap",android.graphics.Rect.intersects(columnBounds[i],columnBounds[j]))
                for(horizontal in all(root).filterIsInstance<android.widget.HorizontalScrollView>().filter{it.isShown})
                    assertFalse("$name must not require horizontal scrolling to reach date/time columns",
                        horizontal.canScrollHorizontally(-1) || horizontal.canScrollHorizontally(1))
            }
        }
        assertGeometry()
        // Also exercise bounded evidence layout, but never use it to replace original-window QA.
        root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight,View.MeasureSpec.AT_MOST))
        root.layout(0,0,width,root.measuredHeight)
        val after=tree()
        capture(name,root)
        System.getProperty("filmroom.imprint.evidenceDir")?.takeIf{it.isNotBlank()}?.let {
            File(it,"$name-view-bounds.txt").writeText("Before bounded evidence layout:\n$before\nAfter ${width}x${maxHeight} layout:\n$after")
        }
        assertGeometry()
    }
    private fun reveal(view:View) {
        val scroll=generateSequence(view.parent){it.parent}.filterIsInstance<ScrollView>().firstOrNull() ?: return
        val bounds=android.graphics.Rect();view.getDrawingRect(bounds)
        scroll.offsetDescendantRectToMyCoords(view,bounds)
        scroll.scrollTo(0,bounds.top)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
    }
    private fun field(a:MainActivity,name:String)=MainActivity::class.java.getDeclaredField(name).apply{isAccessible=true}.get(a)
    private fun model(a:MainActivity)=MainActivity::class.java.getDeclaredMethod("getModel").apply{isAccessible=true}.invoke(a) as EditorViewModel
    private fun photo(a:MainActivity)=field(a,"photo") as PhotoView
    private fun boundPlan(v:PhotoView)=PhotoView::class.java.getDeclaredField("imprintPlan").apply{isAccessible=true}.get(v) as ImprintPlan?
    @Suppress("UNCHECKED_CAST") private fun overlays(v:PhotoView)=PhotoView::class.java.getDeclaredField("imprintOverlays").apply{isAccessible=true}.get(v) as List<Pair<ImprintPlan.Stamp,Bitmap>>
    @Suppress("UNCHECKED_CAST") private fun state(vm:EditorViewModel)=EditorViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}.get(vm) as MutableStateFlow<EditorUiState>
    private fun source(name:String,date:String)=PhotoSource(
        File(RuntimeEnvironment.getApplication().cacheDir,name).apply{writeText("immutable source fixture")},name,"image/jpeg",6000,4000,0,
        photoMetadata=PhotoMetadata.fromAttributes(mapOf("DateTimeOriginal" to date,"PhotographicSensitivity" to "400","MeteringMode" to "5",
            "ExposureTime" to "1/250","FNumber" to "56/10","ExposureBiasValue" to "1/2","FocalLength" to "800/1")))
    private inner class Fixture(val controller:ActivityController<MainActivity>):AutoCloseable {
        val vm=model(controller.get())
        val flow=state(vm)
        val source=source("imprint-activity.jpg","2025:04:28 12:34:56")
        val frozen=source.photoMetadata.toJson()
        val a get()=controller.get()
        val root get()=a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val expanded get()=(field(a,"expandedTools") as? AlertDialog)?.takeIf{it.isShowing}
        val controlsRoot:View get()=expanded?.window?.decorView ?: root
        init {
            val operation=EditorViewModel::class.java.getDeclaredField("operationJob").apply{isAccessible=true}
            await("startup completes"){(operation.get(vm) as? Job)?.isCompleted==true}
            vm.localDetailEnabled=false;photo(a).disableDetail()
            vm.borderMemorySnapshot={NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false)}
            BorderCatalog.initialize(RuntimeEnvironment.getApplication().assets){vm.borderMemorySnapshot()}
            vm.renderPreview={input,params,photo,_->dev.filmroom.toolbarPreview(input,params,photo)}
            vm.detailPreviewEdge={384}
            val original=Bitmap.createBitmap(384,256,Bitmap.Config.ARGB_8888).apply{eraseColor(0xff527682.toInt())}
            val p=EditorState()
            flow.value=EditorUiState(photo=source,original=original,rendered=original.copy(Bitmap.Config.ARGB_8888,false),parameters=p,renderedParameters=p)
            await("film tool binds"){all(field(a,"tools") as View).any{it.tag=="filmStock" || it.tag=="parameter-section:filmStock"}}
            layout()
            if(a.resources.configuration.fontScale>1.35f && a.resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                // Open the real accessibility expansion, never click a detached tool selector.
                all(field(a,"toolHost") as View).filterIsInstance<Button>().single().performClick()
                assertNotNull(expanded);layout()
            }
        }
        fun layout(){
            val w=a.resources.configuration.screenWidthDp;val h=a.resources.configuration.screenHeightDp
            root.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));root.layout(0,0,w,h)
            expanded?.window?.decorView?.let { decor ->
                decor.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.AT_MOST))
                decor.layout(0,0,w,decor.measuredHeight)
            }
        }
        fun selectTool(id:String){all(controlsRoot).singleOrNull{it.tag==id}?.performClick();layout()}
        fun imprintTools() {
            selectTool("independentBorder")
            idleUi()
            layout()
        }
        fun popup(tag: String): AlertDialog {
            val button = tagged(tag)
            assertTrue(tag,button.isEnabled)
            button.performClick()
            idleUi()
            return (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).also { assertTrue(it.isShowing) }
        }
        fun tap(tag: String) {
            val button = tagged(tag)
            assertTrue(tag,button.isEnabled)
            button.performClick()
            idleUi()
            settle()
            layout()
        }
        fun filmTools(){selectTool("filmStock")}
        fun openComposition() {
            tagged("composition").performClick()
            await("composition opened") { flow.value.compositionEditing }
            idleUi(); layout()
        }
        fun formatRail() = all(tagged("composition-frame-format")).filterIsInstance<CenteredChoiceRail>().single()
        fun selectFormat(index: Int) {
            formatRail().select(index)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            await("composition format $index") {
                val s = flow.value
                val active = s.parameters.activeIndependentBorder!!
                (active.mediumFormat?.ordinal ?: active.format135.ordinal) == index &&
                    !s.updating && s.renderedParameters == s.parameters && s.parameters.matchesIndependentSnapshot(s.presentation)
            }
            idleUi(); layout()
            assertEquals(index, formatRail().selectedIndex)
        }
        fun applyFormat(format: MediumFormat) {
            openComposition()
            selectFormat(format.ordinal)
            tap("crop-confirm")
        }
        fun toggleArchivedBorder(stage:Int = 1){
            val p=flow.value.parameters
            vm.parameters(p.selectFilmBorder(!p.filmBorder).copy(filmBorderStage=stage))
            settle()
        }
        fun tagged(tag:String)=all(controlsRoot).single{it.tag==tag}
        // This compatibility path is only reachable with pre-migration saved state.
        // Preserve the original dialog lifecycle coverage independently of the visible editor.
        fun restoreLegacyDraft():AlertDialog {
            idleUi()
            MainActivity::class.java.getDeclaredMethod("openImprintDialog", android.os.Bundle::class.java)
                .apply { isAccessible = true }.invoke(a, android.os.Bundle())
            idleUi()
            val dialog=field(a,"imprintDialog") as AlertDialog
            assertTrue(dialog.isShowing);return dialog
        }
        fun apply(dialog:AlertDialog,expected:ImprintSettings) {
            click(dialog,AlertDialog.BUTTON_POSITIVE)
            await("date settings committed after Apply", diagnostic = {
                "expected=$expected actual=${flow.value.parameters.imprint} dialogShowing=${dialog.isShowing}"
            }){flow.value.parameters.imprint==expected && !dialog.isShowing}
            settle()
        }
        fun settle()=await("settled exact presentation",diagnostic={
            val s=flow.value
            "canExport=${s.canExport} editable=${s.editable} busy=${s.busy} updating=${s.updating} refining=${s.previewRefining} sameParameters=${s.renderedParameters==s.parameters} samePlan=${boundPlan(photo(a))===s.imprintPlan} plan=${s.imprintPlan} bound=${boundPlan(photo(a))} message=${s.message} engine=${s.engineUnavailable} compare=${s.compare} border=${s.parameters.filmBorder} exposure=${s.parameters.imprint.exposure}"
        }){flow.value.canExport && flow.value.renderedParameters==flow.value.parameters && boundPlan(photo(a))===flow.value.imprintPlan}
        fun applyDate() {
            imprintTools()
            val expected=flow.value.parameters.imprint.copy(dateStyle="contax_t2",dateEnabled=true)
            val d=popup("border-date-preview")
            d.window!!.decorView.findViewWithTag<Switch>("imprint-date-switch").isChecked=true
            apply(d,expected)
            assertEquals(expected,flow.value.parameters.imprint)
            assertFalse(checkNotNull(flow.value.imprintPlan).isEmpty)
        }
        override fun close() {
            controller.pause().stop().destroy()
            BorderCatalog.clearCache();BorderCatalog.initialize(RuntimeEnvironment.getApplication().assets)
            RuntimeEnvironment.setQualifiers("w400dp-h800dp-port-mdpi");RuntimeEnvironment.setFontScale(1f)
        }
    }
    private fun chooseStyle(dialog:AlertDialog,index:Int) {
        val group=dialog.window!!.decorView.findViewWithTag<RadioGroup>("imprint-style")
        assertEquals(4,group.childCount);group.check(group.getChildAt(index).id)
    }
    private fun draftDateTime(dialog:AlertDialog)=ImprintDialog.capture(dialog).getString("imprint-datetime")
    private fun openDatePicker(dialog:AlertDialog):DatePickerDialog {
        dialog.window!!.decorView.findViewWithTag<Switch>("imprint-date-switch").isChecked=true
        dialog.window!!.decorView.findViewWithTag<Button>("imprint-date-value").performClick();idleUi()
        return (ShadowAlertDialog.getLatestAlertDialog() as DatePickerDialog).also{assertTrue(it.isShowing)}
    }
    private fun chooseDate(dialog:AlertDialog,year:Int,month:Int,day:Int) {
        val picker=openDatePicker(dialog);picker.updateDate(year,month-1,day)
        click(picker,AlertDialog.BUTTON_POSITIVE);assertFalse(picker.isShowing)
    }
    private fun assertPickerControls(dialog:AlertDialog) {
        val root=dialog.window!!.decorView
        assertTrue("The date editor must not require typed date/time text",all(root).none{it is EditText})
        for(tag in listOf("imprint-date-value")) {
            val value=root.findViewWithTag<Button>(tag)
            assertNotNull(tag,value);assertTrue(value.isEnabled);assertFalse(value.onCheckIsTextEditor())
        }
        assertNull(root.findViewWithTag<View>("imprint-time-value"))
        assertNotNull(root.findViewWithTag<TextView>("imprint-date-error"))
    }
    private fun assertNoOldEntry(f:Fixture) {
        assertTrue(all(f.controlsRoot).none { it.tag=="imprint-settings-button" || it.tag=="border-options-scroll" })
        assertTrue(all(f.controlsRoot).none { it.tag=="imprint" || it.tag=="parameter-section:imprint" })
    }
    private fun captureDialog(name:String,dialog:AlertDialog,width:Int,height:Int) {
        capture(name,dialog.window!!.decorView,width,height)
        // Also record the complete real scroll content, not just the first viewport.
        val content=dialog.window!!.decorView.findViewWithTag<ScrollView>("imprint-scroll").getChildAt(0)
        capture("$name-full-content",content,(width-48).coerceAtLeast(1),10_000)
    }
    @Test fun editorToolMemoryAndRefreshControlsDoNotAlterParameters() {
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            val baseline=f.flow.value
            fun group(tag:String) {
                (field(f.a,"categoryBar") as View).findViewWithTag<View>(tag).performClick()
                idleUi()
                f.layout()
            }
            group("light")
            f.selectTool("diffusionStrength")
            val shortcut=f.controlsRoot.findViewWithTag<Button>("select-diffusion-type")
            assertTrue(shortcut.width>=48 && shortcut.height>=48)
            assertEquals(dev.filmroom.ui.FilmroomPalette.ink,shortcut.currentTextColor)
            val reading=all(shortcut.parent as View).filterIsInstance<TextView>().single { it.text.toString()=="50%" }
            val jumpPosition=IntArray(2)
            val valuePosition=IntArray(2)
            shortcut.getLocationInWindow(jumpPosition)
            reading.getLocationInWindow(valuePosition)
            assertTrue("Leave room between action and reading",valuePosition[0]-jumpPosition[0]-shortcut.width>=14)
            assertEquals(dev.filmroom.ui.FilmroomPalette.accent,reading.currentTextColor)
            f.selectTool("diffusionSize")
            val jump=f.controlsRoot.findViewWithTag<TextView>("select-diffusion-type")
            assertEquals("选类型",jump.text)
            jump.performClick()
            assertEquals("diffusionFilter",field(f.a,"selected"))
            f.selectTool("diffusionSize")
            group("grain")
            f.selectTool("grainSize")
            group("light")
            assertEquals("diffusionSize",field(f.a,"selected"))
            group("grain")
            assertEquals("grainSize",field(f.a,"selected"))
            assertEquals(baseline.parameters,f.flow.value.parameters)
            f.flow.value=baseline.copy(updating=true)
            await("refresh is cancellable") { f.root.findViewWithTag<View>("cancel-preview-update").isShown }
            f.layout()
            listOf("infoButton","recipeButton","homeMotionButton","compare").forEach { key ->
                val control=field(f.a,key) as View
                assertTrue(key,control.isShown)
                assertFalse(key,control.isEnabled)
            }
            capture("35-refresh",f.root)
            f.root.findViewWithTag<View>("cancel-preview-update").performClick()
            assertFalse(f.flow.value.updating)
            val failure=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_3052d04d78c2)
            f.flow.value=baseline.copy(importFailure=failure,messageUi=failure,message=failure.render())
            await("persistent import error") { f.root.findViewWithTag<View>("import-failure")!=null }
            f.layout()
            val panel=f.root.findViewWithTag<View>("import-failure")
            assertTrue(all(panel).filterIsInstance<TextView>().any { it.text=="请改选分辨率较低的副本" })
            assertSame(baseline.photo,f.flow.value.photo)
            capture("34-import-error",f.root)
        }
    }

    @Test fun narrowEditorReviewUsesCurrentPhotoAndKeepsDraftActionsVisible() {
        RuntimeEnvironment.setQualifiers("w320dp-h680dp-port-mdpi")
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            fun mounted(name:String,dialog:AlertDialog): View {
                idleUi()
                val root=dialog.window!!.decorView
                root.measure(View.MeasureSpec.makeMeasureSpec(320,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(680,View.MeasureSpec.AT_MOST))
                root.layout(0,0,320,root.measuredHeight)
                val apply=dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                assertTrue(name,apply.width>0 && apply.height>0 && apply.isShown)
                assertTrue(name,apply.getGlobalVisibleRect(android.graphics.Rect()))
                capture("narrow-$name",root)
                return root
            }
            (field(f.a,"infoButton") as View).performClick()
            val info=ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
            val facts=all(mounted("12-photo-info",info)).filterIsInstance<TextView>().joinToString { it.text }
            assertTrue(facts.contains("6000 × 4000"))
            assertTrue(facts.contains("imprint-activity.jpg"))
            listOf("RAW","双指","手势","元信息","元数据","GPS").forEach { assertFalse(it,facts.contains(it)) }
            click(info,AlertDialog.BUTTON_POSITIVE)
            f.imprintTools()
            f.tap("border-master-switch")
            val before=f.flow.value.parameters
            val styles=f.popup("border-style-preview")
            val styleRoot=mounted("09-style",styles)
            assertNotNull(styleRoot.findViewWithTag<android.widget.ImageView>("border-trial").drawable)
            styleRoot.findViewWithTag<View>("border-format:120").performClick()
            styleRoot.findViewWithTag<View>("border-template:09-both").performClick()
            mounted("09-style-120",styles)
            assertEquals(before,f.flow.value.parameters)
            click(styles,AlertDialog.BUTTON_NEGATIVE)
            val date=f.popup("border-date-preview")
            val dateRoot=mounted("03-corners",date)
            val sample=dateRoot.findViewWithTag<View>("imprint-live-sample")
            val formScroll=dateRoot.findViewWithTag<View>("imprint-scroll")
            assertTrue(sample.isShown)
            assertSame("The preview stays pinned above scrollable controls", formScroll.parent, sample.parent)
            assertTrue(sample.bottom<=formScroll.top)
            assertFalse("Both adjustment tracks should fit at 320 x 680", formScroll.canScrollVertically(1))
            for ((i,id) in ImprintSettings.CORNERS.withIndex()) {
                dateRoot.findViewWithTag<View>("imprint-corner:$id").performClick()
                assertEquals(i,ImprintDialog.capture(date).getInt("imprint-corner"))
            }
            mounted("03-top-left",date)
            click(date,AlertDialog.BUTTON_NEGATIVE)
            val mark=f.popup("border-edit-mark")
            val markRoot=mounted("14-follow",mark)
            markRoot.findViewWithTag<View>("border-custom-mark").performClick()
            markRoot.findViewWithTag<EditText>("border-mark-input").setText("TEST 400")
            mounted("14-custom",mark)
            markRoot.findViewWithTag<View>("border-hide-mark").performClick()
            mounted("14-hidden",mark)
            click(mark,AlertDialog.BUTTON_NEGATIVE)
            assertEquals(before,f.flow.value.parameters)
        }
    }

    @Test fun nativePickerPendingSelectionsSurviveRotationAcrossPresentationModes() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            for(kind in listOf("date")) {
                val parent=f.restoreLegacyDraft()
                val initial=openDatePicker(parent)
                initial.updateDate(2000,1,29)
                for(landscape in listOf(true,false)) {
                    RuntimeEnvironment.setQualifiers(if(landscape)"w800dp-h400dp-land-mdpi" else "w400dp-h800dp-port-mdpi")
                    f.controller.recreate();idleUi()
                    await("$kind picker restored across presentation mode change") {
                        val current=ShadowAlertDialog.getLatestAlertDialog()
                        current?.isShowing==true && current is DatePickerDialog
                    }
                    val restored=ShadowAlertDialog.getLatestAlertDialog()
                    assertTrue(restored is DatePickerDialog)
                    val restoredDate=restored as DatePickerDialog
                    assertEquals(2000,restoredDate.datePicker.year);assertEquals(1,restoredDate.datePicker.month)
                    assertEquals(29,restoredDate.datePicker.dayOfMonth)
                    capturePicker("rotation-$kind-${if(landscape)"landscape" else "portrait"}",restored,
                        if(landscape)800 else 400,if(landscape)360 else 760)
                    val draft=field(f.a,"imprintDialog") as AlertDialog
                    assertEquals("2025-04-28 12:34:56",draftDateTime(draft))
                }
                val restored=ShadowAlertDialog.getLatestAlertDialog()
                click(restored,AlertDialog.BUTTON_POSITIVE)
                val draft=field(f.a,"imprintDialog") as AlertDialog
                assertEquals("2000-02-29 12:34:56",draftDateTime(draft))
                click(draft,AlertDialog.BUTTON_NEGATIVE)
            }
        }
    }
    @Test fun actualActivityNativePickersCancelBackRecreationAndManualApplyArePerPhoto() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.applyDate();val applied=f.flow.value.parameters.imprint
            val cancelled=f.restoreLegacyDraft();assertPickerControls(cancelled)
            assertEquals("2025-04-28 12:34:56",draftDateTime(cancelled))
            captureDialog("portrait-date-style-dialog",cancelled,400,760)
            val datePicker=openDatePicker(cancelled)
            capturePicker("portrait-native-date-picker",datePicker,400,760)
            datePicker.updateDate(2000,0,2);click(datePicker,AlertDialog.BUTTON_POSITIVE)
            assertEquals("2000-01-02 12:34:56",draftDateTime(cancelled));chooseStyle(cancelled,1)
            click(cancelled,AlertDialog.BUTTON_NEGATIVE)
            assertEquals(applied,f.flow.value.parameters.imprint)
            val back=f.restoreLegacyDraft()
            assertEquals("2025-04-28 12:34:56",draftDateTime(back))
            chooseStyle(back,2);back.onBackPressed();idleUi();assertFalse(back.isShowing);assertEquals(applied,f.flow.value.parameters.imprint)
            val pending=f.restoreLegacyDraft();chooseStyle(pending,3);chooseDate(pending,2000,1,2)
            val pendingDate=openDatePicker(pending);pendingDate.updateDate(2000,0,3)
            assertEquals("2000-01-02 12:34:56",draftDateTime(pending))
            assertEquals("date",ImprintDialog.capture(pending).getString("imprint-picker"))
            assertEquals(applied,f.flow.value.parameters.imprint)
            f.controller.recreate()
            assertSame(f.vm,model(f.a));assertSame(f.source,f.flow.value.photo)
            await("saved Activity date draft and child picker reopen"){
                (field(f.a,"imprintDialog") as? AlertDialog)?.isShowing==true &&
                    (ShadowAlertDialog.getLatestAlertDialog() as? DatePickerDialog)?.isShowing==true
            }
            idleUi()
            val restored=field(f.a,"imprintDialog") as AlertDialog
            assertNotSame(pending,restored);assertFalse(pending.isShowing);assertFalse(pendingDate.isShowing)
            assertEquals("2000-01-02 12:34:56",draftDateTime(restored))
            val restoredDate=ShadowAlertDialog.getLatestAlertDialog() as DatePickerDialog
            assertEquals(2000,restoredDate.datePicker.year);assertEquals(0,restoredDate.datePicker.month)
            assertEquals(3,restoredDate.datePicker.dayOfMonth)
            val styles=restored.window!!.decorView.findViewWithTag<RadioGroup>("imprint-style")
            assertEquals(styles.getChildAt(3).id,styles.checkedRadioButtonId)
            assertEquals(applied,f.flow.value.parameters.imprint)
            click(restoredDate,AlertDialog.BUTTON_POSITIVE)
            assertEquals("2000-01-03 12:34:56",draftDateTime(restored));assertPickerControls(restored)
            f.apply(restored,applied.copy(dateStyle="canon_luna",manualDateTime="2000-01-03 12:34:56"))
            assertEquals(applied.copy(dateStyle="canon_luna",manualDateTime="2000-01-03 12:34:56"),f.flow.value.parameters.imprint)
            assertEquals(f.frozen,f.source.photoMetadata.toJson())
            assertEquals("00年1月3日",ImprintContent.from(f.source.photoMetadata,f.flow.value.parameters.imprint).date)
            val reopened=f.restoreLegacyDraft();assertEquals("2000-01-03 12:34:56",draftDateTime(reopened))
            reopened.window!!.decorView.findViewWithTag<View>("imprint-restore-capture").performClick()
            assertEquals("2025-04-28 12:34:56",draftDateTime(reopened))
            f.apply(reopened,f.flow.value.parameters.imprint.copy(manualDateTime=null))
            assertNull(f.flow.value.parameters.imprint.manualDateTime)
            assertFalse("Restoring the source date does not enable a border",f.flow.value.parameters.filmBorder)
            assertEquals("Restoring the source date preserves the edge-data preference",
                applied.exposure,f.flow.value.parameters.imprint.exposure)
            val unavailable=f.restoreLegacyDraft()
            val edge=unavailable.window!!.decorView.findViewWithTag<Switch>("imprint-exposure-switch")
            assertFalse(edge.isEnabled);assertEquals(applied.exposure,edge.isChecked);assertEquals(.38f,edge.alpha,0f)
            click(unavailable,AlertDialog.BUTTON_NEGATIVE)
            assertEquals(f.frozen,f.source.photoMetadata.toJson())
        }
    }
    // Robolectric native-graphics ImageDecoder on SDK35 throws at nativeBinding/createFromFile.
    // SDK29 supports this real repository decode, as in existing import host tests; UI-only tests stay35.
    @Config(sdk=[29])
    @Test fun newPhotoDismissesStaleDraftAndRealImportClearsAppliedManualDate() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.applyDate()
            f.vm.parameters(f.flow.value.parameters.let{it.copy(filmBorder=true,imprint=it.imprint.copy(exposure=true))});f.settle()
            val d=f.restoreLegacyDraft();chooseStyle(d,3);chooseDate(d,2000,1,2)
            val pendingChild=openDatePicker(d);pendingChild.updateDate(2012,1,29)
            val replacement=source("imprint-replacement.jpg","1999:12:31 23:59:59")
            val before=f.flow.value.parameters
            f.flow.value=f.flow.value.copy(photo=replacement)
            await("source replacement dismisses old draft and native picker"){!d.isShowing && !pendingChild.isShowing}
            // A retained old Apply listener must also reject the new source.
            click(d,AlertDialog.BUTTON_POSITIVE)
            assertSame(replacement,f.flow.value.photo);assertEquals(before,f.flow.value.parameters)
            val latest=f.restoreLegacyDraft();assertEquals("1999-12-31 23:59:59",draftDateTime(latest))
            chooseStyle(latest,0);chooseDate(latest,2001,2,3)
            f.apply(latest,f.flow.value.parameters.imprint.copy(dateStyle="contax_t2",manualDateTime="2001-02-03 23:59:59"))
            assertEquals("2001-02-03 23:59:59",f.flow.value.parameters.imprint.manualDateTime)
            val beforeFailedImport=f.flow.value.parameters
            f.vm.importPhoto(android.net.Uri.parse("content://missing-imprint-import-provider/photo"))
            val failedJob=EditorViewModel::class.java.getDeclaredField("operationJob").apply{isAccessible=true}.get(f.vm) as? Job
            assertNotNull(failedJob)
            await("failed import operation completes",{ "job=$failedJob busy=${f.flow.value.busy} message=${f.flow.value.messageDisplay}" }){failedJob!!.isCompleted}
            assertNull(f.flow.value.busy);assertSame(replacement,f.flow.value.photo)
            assertEquals("A failed import cannot clear the current photo override",beforeFailedImport,f.flow.value.parameters)
            assertEquals("2001-02-03 23:59:59",f.flow.value.parameters.imprint.manualDateTime)
            val stale=f.restoreLegacyDraft();chooseDate(stale,2010,11,12)
            val staleChild=openDatePicker(stale);staleChild.updateDate(2010,10,13)
            val incoming=File(RuntimeEnvironment.getApplication().cacheDir,"imprint-real-import.png")
            val bitmap=Bitmap.createBitmap(384,256,Bitmap.Config.ARGB_8888)
            try {incoming.outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}}finally{bitmap.recycle()}
            val uri=android.net.Uri.parse("content://imprint-activity/incoming.png")
            shadowOf(RuntimeEnvironment.getApplication().contentResolver).registerInputStream(uri,incoming.inputStream())
            val preferences=dev.filmroom.model.EditorPreferences(RuntimeEnvironment.getApplication())
            val previousReset=preferences.resetOnImport
            preferences.resetOnImport=true
            try { f.vm.importPhoto(uri) } finally { preferences.resetOnImport=previousReset }
            val importJob=EditorViewModel::class.java.getDeclaredField("operationJob").apply{isAccessible=true}.get(f.vm) as? Job
            assertNotNull("Real import must create an operation",importJob)
            fun importDiagnostic():String {
                val state=f.flow.value
                return "operation=$importJob startup=${state.startupReady} busy=${state.busy} message=${state.message} " +
                    "messageDisplay=${state.messageDisplay} engine=${state.engineUnavailable} photo=${state.photo?.cacheKey} " +
                    "old=${replacement.cacheKey} manual=${state.parameters.imprint.manualDateTime} " +
                    "inputBytes=${incoming.length()} freeBytes=${incoming.parentFile!!.usableSpace}"
            }
            // Finish the real operation before inspecting adoption. A rejected import fails promptly
            // with the application's reason rather than spending the full polling window on a terminal state.
            await("real import operation completes",::importDiagnostic){importJob!!.isCompleted}
            assertNotNull(importDiagnostic(),f.flow.value.photo)
            assertNotSame(importDiagnostic(),replacement,f.flow.value.photo)
            assertNotEquals(importDiagnostic(),replacement.cacheKey,f.flow.value.photo!!.cacheKey)
            assertNull(importDiagnostic(),f.flow.value.busy)
            await("import discards open date draft and child picker"){!stale.isShowing && !staleChild.isShowing}
            // Adoption is real; host native-engine availability is not faked after repository import.
            assertNull(f.flow.value.parameters.imprint.manualDateTime)
            assertFalse("Reset on import starts with no border",f.flow.value.parameters.filmBorder)
            assertTrue("Reset on import retains the edge-data preference",f.flow.value.parameters.imprint.exposure)
            // The restored model retains this disabled preference even if the host engine
            // is unavailable after the real import and the settings entry is disabled.
            val unavailable=ImprintDialog.show(f.a,f.flow.value.parameters,f.flow.value.photo!!.photoMetadata){}
            val edge=unavailable.window!!.decorView.findViewWithTag<Switch>("imprint-exposure-switch")
            assertFalse(edge.isEnabled);assertTrue(edge.isChecked);assertEquals(.38f,edge.alpha,0f)
            unavailable.dismiss()
            assertEquals(f.frozen,f.source.photoMetadata.toJson())
            assertTrue(incoming.exists())
            assertNull(ImprintContent.displayDateTime(f.flow.value.photo!!.photoMetadata,f.flow.value.parameters.imprint))
        }
    }
    @Test fun restoredLegacyDraftAndIndependentSwitchesWorkInPortraitAndLandscape() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.filmTools();f.layout();assertNoOldEntry(f)
            assertTrue(all(f.controlsRoot).filterIsInstance<Button>().none { it.text==f.a.getString(dev.filmroom.R.string.text_61ea0b0d9ed0) })
            val initial=f.flow.value.parameters.imprint
            val off=f.restoreLegacyDraft();val offRoot=off.window!!.decorView
            assertFalse(offRoot.findViewWithTag<Switch>("imprint-date-switch").isChecked)
            assertFalse(offRoot.findViewWithTag<Switch>("imprint-exposure-switch").isChecked)
            assertEquals(View.GONE,offRoot.findViewWithTag<View>("imprint-date-settings").visibility)
            assertEquals(View.GONE,offRoot.findViewWithTag<View>("imprint-exposure-preview").visibility)
            assertTrue("Opening a disabled date must not paint a preview",boundPlan(photo(f.a))?.isEmpty!=false)
            assertEquals(initial,f.flow.value.parameters.imprint)
            click(off,AlertDialog.BUTTON_NEGATIVE)
            f.toggleArchivedBorder()
            val dialog=f.restoreLegacyDraft();val root=dialog.window!!.decorView
            val exposure=root.findViewWithTag<Switch>("imprint-exposure-switch")
            val date=root.findViewWithTag<Switch>("imprint-date-switch")
            assertSame(exposure.parent,date.parent)
            assertTrue((exposure.parent as ViewGroup).indexOfChild(exposure)<(date.parent as ViewGroup).indexOfChild(date))
            exposure.performClick();idleUi()
            assertEquals(View.VISIBLE,root.findViewWithTag<View>("imprint-exposure-preview").visibility)
            assertEquals(View.GONE,root.findViewWithTag<View>("imprint-date-settings").visibility)
            date.performClick();idleUi()
            assertEquals(View.VISIBLE,root.findViewWithTag<View>("imprint-date-settings").visibility)
            assertEquals(initial,f.flow.value.parameters.imprint)
            f.apply(dialog,initial.copy(dateStyle="contax_t2",dateEnabled=true,exposure=true))
            val disable=f.restoreLegacyDraft();disable.window!!.decorView.findViewWithTag<Switch>("imprint-date-switch").performClick()
            f.apply(disable,f.flow.value.parameters.imprint.copy(dateEnabled=false))
            val before=f.flow.value.parameters.imprint
            RuntimeEnvironment.setQualifiers("w800dp-h400dp-land-mdpi");f.controller.recreate();f.layout()
            await("landscape film settings binds"){all(f.root).any{it.tag=="border-date-preview"}}
            f.layout();assertNoOldEntry(f)
            assertEquals(before,f.flow.value.parameters.imprint)
            val landscape=f.restoreLegacyDraft();val landscapeRoot=landscape.window!!.decorView
            assertTrue(landscapeRoot.findViewWithTag<Switch>("imprint-exposure-switch").isChecked)
            assertFalse(landscapeRoot.findViewWithTag<Switch>("imprint-date-switch").isChecked)
            val picker=openDatePicker(landscape)
            capturePicker("landscape-native-date-picker",picker,800,360)
            click(picker,AlertDialog.BUTTON_NEGATIVE)
            chooseStyle(landscape,1)
            landscapeRoot.findViewWithTag<Switch>("imprint-date-switch").isChecked=false
            f.apply(landscape,before.copy(dateStyle="yashica_t4"))
            assertFalse(f.flow.value.parameters.imprint.dateEnabled)
            assertTrue(f.flow.value.parameters.imprint.exposure)
        }
    }
    @Test fun pendingBothMasterSwitchesOffSurviveRealActivityRecreationAndCancel() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            val saved=ImprintSettings("canon_luna","top_left",1.31,.29,true,dateEnabled=true,manualDateTime="2001-02-03 04:05:06")
            f.vm.parameters(f.flow.value.parameters.copy(filmBorder=true,imprint=saved));f.settle()
            val dialog=f.restoreLegacyDraft()
            dialog.window!!.decorView.findViewWithTag<Switch>("imprint-date-switch").performClick()
            dialog.window!!.decorView.findViewWithTag<Switch>("imprint-exposure-switch").performClick();idleUi()
            assertTrue(checkNotNull(boundPlan(photo(f.a))).isEmpty)
            assertEquals(saved,f.flow.value.parameters.imprint)
            RuntimeEnvironment.setQualifiers("w800dp-h400dp-land-mdpi");f.controller.recreate();idleUi()
            await("pending disabled imprint draft restored") { (field(f.a,"imprintDialog") as? AlertDialog)?.isShowing==true }
            val restored=field(f.a,"imprintDialog") as AlertDialog
            assertNotSame(dialog,restored)
            assertFalse(restored.window!!.decorView.findViewWithTag<Switch>("imprint-date-switch").isChecked)
            assertFalse(restored.window!!.decorView.findViewWithTag<Switch>("imprint-exposure-switch").isChecked)
            assertEquals(View.GONE,restored.window!!.decorView.findViewWithTag<View>("imprint-date-settings").visibility)
            assertTrue(checkNotNull(boundPlan(photo(f.a))).isEmpty)
            assertEquals(saved,f.flow.value.parameters.imprint)
            click(restored,AlertDialog.BUTTON_NEGATIVE);f.settle()
            assertEquals(saved,f.flow.value.parameters.imprint)
            assertFalse(checkNotNull(boundPlan(photo(f.a))).isEmpty)
        }
    }
    @Test fun exposureIsDisabledWithoutBorderAndRestoresSelectionAfterRepeatedToggles() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            val blocked=f.restoreLegacyDraft();val disabled=blocked.window!!.decorView.findViewWithTag<Switch>("imprint-exposure-switch")
            assertFalse(disabled.isEnabled);assertEquals(.38f,disabled.alpha,0f)
            assertFalse(disabled.createAccessibilityNodeInfo().isEnabled)
            disabled.isChecked=true;idleUi();assertFalse(disabled.isChecked)
            f.apply(blocked,f.flow.value.parameters.imprint)
            f.toggleArchivedBorder()
            val active=f.restoreLegacyDraft();val enabled=active.window!!.decorView.findViewWithTag<Switch>("imprint-exposure-switch")
            assertTrue(enabled.isEnabled);enabled.performClick()
            f.apply(active,f.flow.value.parameters.imprint.copy(exposure=true))
            val saved=f.flow.value.parameters.imprint
            repeat(2) {
                f.toggleArchivedBorder()
                val hidden=f.restoreLegacyDraft();val off=hidden.window!!.decorView.findViewWithTag<Switch>("imprint-exposure-switch")
                assertFalse(off.isEnabled);assertTrue(off.isChecked)
                assertEquals(saved,f.flow.value.parameters.imprint)
                assertTrue(checkNotNull(boundPlan(photo(f.a))).isEmpty)
                click(hidden,AlertDialog.BUTTON_NEGATIVE)
                f.toggleArchivedBorder()
                val available=f.restoreLegacyDraft();val on=available.window!!.decorView.findViewWithTag<Switch>("imprint-exposure-switch")
                assertTrue(on.isEnabled);assertTrue(on.isChecked)
                assertFalse(checkNotNull(boundPlan(photo(f.a))).isEmpty)
                click(available,AlertDialog.BUTTON_NEGATIVE)
                assertEquals(saved,f.flow.value.parameters.imprint)
            }
        }
    }
    @Test fun narrowLargeFontSettingsAndSwitchesStayAccessibleWithoutOverlap() {
        RuntimeEnvironment.setQualifiers("w320dp-h800dp-port-mdpi");RuntimeEnvironment.setFontScale(1.5f)
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.filmTools();f.layout();assertNoOldEntry(f)
            val dialog=f.restoreLegacyDraft();val root=dialog.window!!.decorView
            val date=root.findViewWithTag<Switch>("imprint-date-switch")
            date.performClick();idleUi()
            captureDialog("narrow-large-font-date-style-dialog",dialog,320,760)
            val exposure=root.findViewWithTag<Switch>("imprint-exposure-switch")
            assertTrue(exposure.height>=48);assertTrue(date.height>=48)
            assertTrue(date.top>=exposure.bottom)
            assertPickerControls(dialog)
            val datePicker=openDatePicker(dialog)
            capturePicker("narrow-large-font-native-date-picker",datePicker,320,760)
            click(datePicker,AlertDialog.BUTTON_NEGATIVE)
            click(dialog,AlertDialog.BUTTON_NEGATIVE)
        }
    }
    @Test fun chineseDateControlsUseNativePickersWithoutTypedEntry() {
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.imprintTools();f.layout();assertNoOldEntry(f)
            capture("chinese-portrait-date-data-panel",f.root)
            val dialog=f.restoreLegacyDraft();assertPickerControls(dialog)
            val root=dialog.window!!.decorView
            assertNull(root.findViewWithTag<View>("imprint-time-note"))
            captureDialog("chinese-portrait-date-style-dialog",dialog,400,760)
            val processLocale=java.util.Locale.getDefault()
            val datePicker=openDatePicker(dialog)
            assertEquals("The app picker must not mutate the process locale",processLocale,java.util.Locale.getDefault())
            val headerId=datePicker.context.resources.getIdentifier("date_picker_header_date","id","android")
            val header=datePicker.window!!.decorView.findViewById<TextView>(headerId)
            assertNotNull("The native calendar exposes its localized date header",header)
            val expectedHeader=android.icu.text.DateFormat.getInstanceForSkeleton("EMMMd",java.util.Locale.SIMPLIFIED_CHINESE)
                .apply{setContext(android.icu.text.DisplayContext.CAPITALIZATION_FOR_BEGINNING_OF_SENTENCE)}
                .format(java.util.GregorianCalendar(2025,3,28).time)
            assertEquals(expectedHeader,header.text.toString())
            capturePicker("chinese-portrait-native-date-picker",datePicker,400,760)
            click(datePicker,AlertDialog.BUTTON_NEGATIVE)
            assertEquals("2025-04-28 12:34:56",draftDateTime(dialog))
            click(dialog,AlertDialog.BUTTON_NEGATIVE)
        }
    }
    @Test fun compareClearsLiveOverlayAndFreeCropFrameTransitionsRetainSettledImprint() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.applyDate();val settings=f.flow.value.parameters.imprint
            f.tagged("composition").performClick();await("crop editor opens"){f.flow.value.compositionEditing}
            f.tagged("crop-mode:FREE").performClick()
            await("free crop presentation settles"){!f.flow.value.updating && f.flow.value.renderedParameters==f.flow.value.parameters}
            assertEquals(CropMode.FREE,f.flow.value.parameters.crop.mode)
            f.tagged("crop-confirm").performClick();f.settle()
            assertEquals(settings,f.flow.value.parameters.imprint);assertNotNull(f.flow.value.cropPresentation)
            // Only a post-composed frame owns an overlay plan. The stage-1 fixture
            // bakes the imprint into its pixels before the scientific pass.
            f.toggleArchivedBorder(stage=0)
            assertTrue(f.flow.value.parameters.filmBorder);assertNotNull(f.flow.value.presentation)
            assertEquals(settings,f.flow.value.parameters.imprint);assertFalse(checkNotNull(f.flow.value.imprintPlan).isEmpty)
            f.tagged("composition").performClick();await("frame editor opens"){f.flow.value.compositionEditing};f.layout()
            val view=photo(f.a)
            view.pinch(1.2,view.width/2.0,view.height/2.0)
            assertTrue("gesture uses the live composition path",view.isLiveComposition)
            val canvasBitmap=Bitmap.createBitmap(400,800,Bitmap.Config.ARGB_8888)
            try {view.draw(Canvas(canvasBitmap))}finally{canvasBitmap.recycle()}
            assertTrue("live frame draw allocates stamp overlays",overlays(view).isNotEmpty())
            val oldOverlays=overlays(view).map{it.second}
            (field(f.a,"compare") as Button).performClick()
            await("compare clears imprint binding"){f.flow.value.compare && boundPlan(view)==null}
            assertTrue(overlays(view).isEmpty());assertTrue(oldOverlays.all{it.isRecycled})
            assertSame(f.flow.value.original,view.bitmap)
            (field(f.a,"compare") as Button).performClick()
            await("comparison exit rebinds imprint"){!f.flow.value.compare && boundPlan(view)===f.flow.value.imprintPlan}
            f.tagged("crop-confirm").performClick();f.settle()
            f.toggleArchivedBorder()
            assertFalse(f.flow.value.parameters.filmBorder);assertNotNull(f.flow.value.cropPresentation)
            assertEquals(CropMode.FREE,f.flow.value.parameters.crop.mode)
            assertEquals(settings,f.flow.value.parameters.imprint)
            val plan=checkNotNull(f.flow.value.imprintPlan);assertFalse(plan.isEmpty)
            assertEquals(f.flow.value.rendered!!.width,plan.width);assertEquals(f.flow.value.rendered!!.height,plan.height)
            assertEquals(f.frozen,f.source.photoMetadata.toJson());assertSame(f.source,f.flow.value.photo)
        }
    }
    private fun assertExportMatchesPreview(state: EditorUiState) {
        val preview = checkNotNull(state.imprintPlan)
        val source = checkNotNull(state.photo)
        val original = checkNotNull(state.original)
        val frozen = dev.filmroom.export.ExportGeometry.freeze(state.parameters,
            original.width, original.height, source.originalWidth, source.originalHeight)
        val exported = ImprintPlan.create(state.parameters.imprint, source.photoMetadata,
            frozen.outputWidth, frozen.outputHeight, frozen.border)
        assertEquals(preview.width, exported.width)
        assertEquals(preview.height, exported.height)
        assertEquals(preview.omittedFieldCount, exported.omittedFieldCount)
        assertEquals(preview.stamps.size, exported.stamps.size)
        for ((a, b) in preview.stamps.zip(exported.stamps)) {
            assertEquals(listOf(a.left,a.top,a.right,a.bottom),listOf(b.left,b.top,b.right,b.bottom))
            val live = IntArray(a.raster.width)
            val output = IntArray(b.raster.width)
            repeat(a.raster.height) { y ->
                a.raster.writeArgbRow(y,live)
                b.raster.writeArgbRow(y,output)
                assertArrayEquals(live,output)
            }
        }
    }

    @Test fun dateSampleAlwaysFitsTheEditedImageAndPreservesOriginalComparison() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.applyDate()
            val main = photo(f.a)
            (field(f.a, "compare") as View).performClick()
            await("original comparison") { f.flow.value.compare && main.bitmap === f.flow.value.original }
            main.pinch(2.0, main.width / 2.0, main.height / 2.0)
            val zoom = main.transform()
            assertTrue(zoom[0] > 1f)
            val dialog = f.popup("border-date-preview")
            val root = dialog.window!!.decorView
            val sample = root.findViewWithTag<PhotoView>("imprint-live-sample")
            assertSame(f.flow.value.rendered, sample.bitmap)
            assertEquals(1f, sample.transform()[0], .001f)
            assertFalse(checkNotNull(boundPlan(sample)).isEmpty)
            fun render(): Bitmap {
                sample.layout(0, 0, 360, 240)
                return Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888).also { sample.draw(Canvas(it)) }
            }
            val enabled = render()
            val toggle = root.findViewWithTag<Switch>("imprint-date-switch")
            toggle.performClick()
            assertTrue(checkNotNull(boundPlan(sample)).isEmpty)
            val disabled = render()
            assertFalse("The stamp must visibly change even in comparison mode", enabled.sameAs(disabled))
            enabled.recycle()
            disabled.recycle()
            toggle.performClick()
            assertFalse(checkNotNull(boundPlan(sample)).isEmpty)
            assertNull(boundPlan(main))
            click(dialog, AlertDialog.BUTTON_NEGATIVE)
            assertTrue(f.flow.value.compare)
            assertSame(f.flow.value.original, main.bitmap)
            assertArrayEquals(zoom, main.transform(), .001f)
            assertNull(sample.bitmap)
            assertFalse(checkNotNull(f.flow.value.rendered).isRecycled)
        }
    }

    @Test fun dateDialogUsesTheSelectedGlyphsAndCommitsOneUndoStepWithoutABorder() {
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.filmTools()
            assertNoOldEntry(f)
            f.applyDate()
            val before = f.flow.value.parameters
            val d = f.popup("border-date-preview")
            val root = d.window!!.decorView
            assertTrue(all(root).none { it is EditText })
            assertNull(root.findViewWithTag<View>("imprint-exposure-switch"))
            assertNull(root.findViewWithTag<View>("imprint-exposure-preview"))
            val group = root.findViewWithTag<RadioGroup>("imprint-style")
            assertEquals(4, group.childCount)
            ImprintSettings.DATE_STYLES.drop(1).forEachIndexed { i, style ->
                val radio = group.getChildAt(i) as android.widget.RadioButton
                val sample = radio.compoundDrawables[1] as android.graphics.drawable.BitmapDrawable
                assertTrue(sample.bitmap.width > 40 && sample.bitmap.height > 10)
                radio.performClick()
                assertEquals(i,ImprintDialog.capture(d).getInt("imprint-style"))
                assertEquals(style, ImprintSettings.DATE_STYLES[i + 1])
                assertEquals(before, f.flow.value.parameters)
            }
            assertEquals(View.GONE, root.findViewWithTag<View>("imprint-placement").visibility)
            val cancelled=openDatePicker(d)
            cancelled.updateDate(2000,1,29)
            click(cancelled,AlertDialog.BUTTON_NEGATIVE)
            assertEquals("2025-04-28 12:34:56",draftDateTime(d))
            chooseDate(d,2000,2,29)
            root.findViewWithTag<View>("imprint-corner:top_left").performClick()
            root.findViewWithTag<android.widget.SeekBar>("imprint-size").progress=70
            root.findViewWithTag<android.widget.SeekBar>("imprint-glow").progress=34
            captureDialog("date-135",d,400,760)
            val expected = before.imprint.copy(dateStyle="canon_luna", manualDateTime="2000-02-29 12:34:56",
                size=1.3,glow=.34,corner=ImprintSettings.CORNERS[3])
            f.apply(d, expected)
            assertEquals(f.frozen, f.source.photoMetadata.toJson())
            val preview = f.tagged("border-date-glyph") as ImprintDatePreviewButton
            assertEquals(expected.selectedDateStyle,preview.dateStyle)
            assertEquals(ImprintContent.formatDate(java.time.LocalDate.of(2000,2,29),"canon_luna"),preview.displayedDate)
            assertExportMatchesPreview(f.flow.value)
            val undo = f.popup("border-date-preview")
            undo.window!!.decorView.findViewWithTag<View>("imprint-restore-capture").performClick()
            assertEquals("2025-04-28 12:34:56",draftDateTime(undo))
            click(undo,AlertDialog.BUTTON_NEGATIVE)
            f.settle()
            assertEquals(expected,f.flow.value.parameters.imprint)
            f.vm.undo()
            f.settle()
            assertEquals(before,f.flow.value.parameters)
            f.vm.redo()
            f.settle()
            assertEquals(expected,f.flow.value.parameters.imprint)
        }
    }

    @Test fun nativeCalendarSurvivesRotationAndRejectsAChangedPhoto() {
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.applyDate()
            val first=openDatePicker(f.popup("border-date-preview"))
            first.updateDate(2024, 1, 29)
            RuntimeEnvironment.setQualifiers("w800dp-h400dp-land-mdpi")
            f.controller.recreate()
            idleUi()
            await("calendar restored for the same photo") {
                val picker = ShadowAlertDialog.getLatestAlertDialog()
                picker is DatePickerDialog && picker !== first && picker.isShowing
            }
            val restored=ShadowAlertDialog.getLatestAlertDialog() as DatePickerDialog
            assertFalse(first.isShowing)
            assertEquals(29,restored.datePicker.dayOfMonth)
            assertNull(f.flow.value.parameters.imprint.manualDateTime)
            click(restored, AlertDialog.BUTTON_POSITIVE)
            val parent = field(f.a,"imprintDialog") as AlertDialog
            assertNull(parent.window!!.decorView.findViewWithTag<View>("imprint-exposure-switch"))
            click(parent, AlertDialog.BUTTON_POSITIVE)
            f.settle()
            assertEquals("2024-02-29 12:34:56",f.flow.value.parameters.imprint.manualDateTime)
            val staleDialog = f.popup("border-date-preview")
            val stale=openDatePicker(staleDialog)
            stale.updateDate(2011,9,3)
            val next=source(f.source.cacheKey,"2003:12:31 23:59:59")
            val before=f.flow.value.parameters
            f.flow.value=f.flow.value.copy(photo=next)
            await("changing photos dismisses both dialogs"){!stale.isShowing && !staleDialog.isShowing}
            click(staleDialog, AlertDialog.BUTTON_POSITIVE)
            assertEquals(before,f.flow.value.parameters)
            val current=f.popup("border-date-preview")
            current.window!!.decorView.findViewWithTag<View>("imprint-restore-capture").performClick()
            assertTrue(current.window!!.decorView.findViewWithTag<Button>("imprint-date-value").text.contains("2003-12-31"))
            click(current, AlertDialog.BUTTON_POSITIVE)
            assertNull(f.flow.value.parameters.imprint.manualDateTime)
        }
    }

    @Test fun compositionAndFilmFormatKeepTheSameViewportWithIndependentBorders() {
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            fun tap(tag: String) {
                f.tagged(tag).performClick()
                idleUi()
                f.layout()
            }
            fun dimensions(): List<Int> {
                f.layout()
                val host = field(f.a,"toolHost") as View
                val location = IntArray(2)
                f.tagged("composition").getLocationInWindow(location)
                return listOf(host.height, location[1], photo(f.a).height)
            }
            f.selectTool("independentBorder")
            tap("border-master-switch")
            f.settle()
            for (medium in listOf(false,true)) {
                if (medium) {
                    tap("independentBorder")
                    tap("border-format:120")
                } else {
                    val picker=f.popup("border-style-preview")
                    picker.window!!.decorView.findViewWithTag<View>("border-template:02-line").performClick()
                    click(picker,AlertDialog.BUTTON_POSITIVE)
                }
                f.settle()
                val template = checkNotNull(f.flow.value.parameters.activeIndependentBorder)
                val description = dev.filmroom.ui.IndependentBorderUi.title(f.a,template.style)
                tap("filmFormatMm")
                f.settle()
                val format = dimensions()
                if (!medium) capture("format-panel", f.root)
                tap("composition")
                await("composition opened") { f.flow.value.compositionEditing }
                val composition = dimensions()
                if (!medium) capture("composition-panel", f.root)
                assertEquals("host height, tab position and photo height for ${template.style}",format,composition)
                val rail = f.formatRail()
                val at = IntArray(2)
                rail.getLocationInWindow(at)
                assertTrue(at[1] - composition[1] - f.tagged("composition").height >= 4)
                assertTrue(rail.height >= 48)
                assertFalse(all(f.root).filterIsInstance<TextView>().any { it.text.toString()==description })
                assertTrue(f.tagged("composition-straighten-dial").height>=48)
                assertTrue(f.tagged("crop-confirm").isShown && f.tagged("crop-cancel").isShown)
                tap("filmFormatMm")
                f.settle()
                assertEquals(format,dimensions())
                assertEquals(template,f.flow.value.parameters.activeIndependentBorder)
            }
        }
    }

    @Test fun compositionFormatsPreviewCancelAndCommitOnceWithoutChangingTheFilmScale() {
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.imprintTools()
            f.tap("border-master-switch")
            f.tap("border-next-frame")
            f.tap("border-exposure")
            val initial = f.flow.value.parameters
            val frame = initial.activeIndependentBorder!!
            assertEquals(30,frame.frame)
            f.openComposition()
            assertEquals(3, f.formatRail().items.childCount)
            val height = photo(f.a).height
            for (format in Format135.entries) {
                f.selectFormat(format.ordinal)
                assertEquals(frame.copy(format135 = format), f.flow.value.parameters.activeIndependentBorder)
                assertEquals(height, photo(f.a).height)
                assertEquals(initial.filmFormatMm, f.flow.value.parameters.filmFormatMm)
                assertEquals(5, f.flow.value.imprintPlan!!.stamps.size)
                capture("format-${format.name}", f.root)
            }
            f.tap("crop-cancel")
            assertEquals(initial, f.flow.value.parameters)
            f.openComposition()
            f.selectFormat(Format135.HALF.ordinal)
            // Do not idle here. Confirmation must accept an in-flight snap.
            f.formatRail().select(Format135.XPAN.ordinal)
            f.tap("crop-confirm")
            val panorama = f.flow.value.parameters
            assertEquals(Format135.XPAN, panorama.activeIndependentBorder!!.format135)
            f.vm.undo(); f.settle(); f.layout()
            assertEquals(initial, f.flow.value.parameters)
            f.vm.redo(); f.settle(); f.layout()
            assertEquals(panorama, f.flow.value.parameters)
            f.tap("border-format:120")
            assertFalse(f.tagged("border-white-holes").isEnabled)
            assertEquals(.38f, f.tagged("border-white-holes").alpha, 0f)
            val medium = f.flow.value.parameters
            f.openComposition()
            assertEquals(5, f.formatRail().items.childCount)
            for (format in MediumFormat.entries) {
                f.selectFormat(format.ordinal)
                assertEquals(format, f.flow.value.parameters.activeIndependentBorder!!.mediumFormat)
                assertEquals(height, photo(f.a).height)
            }
            capture("format-120", f.root)
            f.formatRail().select(MediumFormat.MF66.ordinal)
            f.tap("crop-cancel")
            assertEquals(medium, f.flow.value.parameters)
            f.tap("border-format:135")
            assertEquals(panorama, f.flow.value.parameters)
            assertTrue((f.tagged("border-white-holes") as Switch).isChecked)
        }
    }

    @Test fun compositionNarrowSwipeSnapsToHalfAndCancelRestoresTheWholeDraft() {
        RuntimeEnvironment.setQualifiers("w320dp-h720dp-port-mdpi")
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.imprintTools()
            f.tap("border-master-switch")
            f.tap("border-orientation:1")
            f.tap("border-exposure")
            val initial = f.flow.value.parameters
            f.openComposition()
            val rail = f.formatRail()
            assertTrue(rail.width >= rail.itemWidth)
            val start = android.os.SystemClock.uptimeMillis()
            fun touch(action: Int, delta: Float) {
                val x = rail.width / 2f + delta * rail.itemWidth
                MotionEvent.obtain(start,android.os.SystemClock.uptimeMillis(),action,x,rail.height / 2f,0).also {
                    rail.dispatchTouchEvent(it)
                    it.recycle()
                }
                idleUi()
            }
            // A deliberate single-step drag, followed by a stationary finger.
            // VelocityTracker needs MOVE samples to distinguish this from a fling.
            touch(MotionEvent.ACTION_DOWN,.64f)
            repeat(12) { touch(MotionEvent.ACTION_MOVE,.64f - .105f * (it + 1)) }
            repeat(6) { touch(MotionEvent.ACTION_MOVE,-.62f) }
            assertTrue(rail.scrollX > 0)
            assertEquals(initial,f.flow.value.parameters)
            val drag = rail.scrollX
            assertTrue(drag in rail.itemWidth / 2 until rail.itemWidth * 3 / 2)
            touch(MotionEvent.ACTION_UP,-.62f)
            await("half frame after swipe", { "drag=$drag width=${rail.width}, selected=${rail.selectedIndex}, active=${f.flow.value.parameters.activeIndependentBorder}" }) {
                val s = f.flow.value
                s.parameters.activeIndependentBorder?.format135 == Format135.HALF &&
                    !s.updating && s.renderedParameters == s.parameters
            }
            idleUi(); f.layout()
            assertEquals(rail.itemWidth, f.formatRail().scrollX)
            assertEquals(5, f.flow.value.imprintPlan!!.stamps.size)
            capture("format-half-upright",f.root)
            f.tap("crop-cancel")
            assertEquals(initial,f.flow.value.parameters)
            f.tap("border-format:120")
            f.tap("border-format:135")
            val frame = initial.activeIndependentBorder!!
            assertEquals(frame.copy(frame = frame.displayedFrame),f.flow.value.parameters.activeIndependentBorder)
        }
    }

    @Test fun compositionLandscapeKeepsOnlyConfirmedFormatsAcrossFilmChanges() {
        RuntimeEnvironment.setQualifiers("w800dp-h400dp-land-mdpi")
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.tap("border-master-switch")
            fun edit(index: Int) {
                f.tagged("crop-adjust").performClick()
                await("landscape composition") { f.flow.value.compositionEditing }
                idleUi(); f.layout()
                f.selectFormat(index)
            }
            edit(Format135.HALF.ordinal)
            f.tap("crop-confirm")
            edit(Format135.XPAN.ordinal)
            val scroll = f.root.findViewWithTag<ScrollView>("landscape-parameters-scroll")
            scroll.scrollTo(0,f.tagged("parameter-section:composition").top)
            idleUi()
            assertTrue(f.formatRail().width >= f.formatRail().itemWidth)
            capture("format-landscape",f.root)
            f.tap("crop-cancel")
            f.tap("border-format:120")
            f.tap("border-format:135")
            assertEquals(Format135.HALF, f.flow.value.parameters.activeIndependentBorder!!.format135)
            f.tagged("crop-adjust").performClick()
            await("second landscape edit") { f.flow.value.compositionEditing }
            idleUi(); f.layout()
            f.formatRail().select(Format135.XPAN.ordinal)
            f.tap("border-white-holes")
            val changed = f.flow.value.parameters.activeIndependentBorder!!
            assertEquals(Format135.XPAN,changed.format135)
            assertFalse(changed.whiteHoles)
        }
    }

    @Test fun fourRowsOpenOnlyTheSelectedStyleAndRememberBothFormatsAcrossUndo() {
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.selectTool("independentBorder")
            f.tap("border-master-switch")
            val initial = f.flow.value.parameters
            val panel = f.tagged("independent-border-panel")
            assertTrue(all(panel).none { it.tag?.toString().orEmpty().startsWith("border-inline-tool") ||
                it.tag?.toString().orEmpty().startsWith("border-template:") })
            assertEquals(4,all(panel).count { it.tag in listOf("border-switches","border-format-orientation","border-previews","border-letters") })
            for (key in listOf("border-format-switch","border-orientation-switch")) {
                val group=f.tagged(key) as RadioGroup
                assertEquals(2,group.childCount)
                assertTrue(kotlin.math.abs(group.getChildAt(0).width-group.getChildAt(1).width)<=1)
            }
            val direction = f.tagged("border-orientation-switch")
            val holes = f.tagged("border-white-holes")
            assertTrue(holes.left - direction.right >= 8)
            assertTrue(direction.height >= 48 && holes.height >= 48)
            val left=f.tagged("border-style-preview")
            val right=f.tagged("border-date-preview")
            assertTrue(all(left).filterIsInstance<TextView>().all { it.text.toString()=="›" })
            assertTrue(all(right).any { it is ImprintDatePreviewButton && it.displayedDate != null })
            assertTrue(kotlin.math.abs(left.width-right.width)<=1)
            capture("panel-135",f.root)
            val first=f.popup("border-style-preview")
            val grid=first.window!!.decorView
            assertEquals(6,all(grid).count { it.tag?.toString().orEmpty().startsWith("border-template:") })
            capture("styles-135",grid,390,760)
            grid.findViewWithTag<View>("border-format:120").performClick()
            assertEquals(4,all(grid).count { it.tag?.toString().orEmpty().startsWith("border-template:") })
            assertNull(grid.findViewWithTag<View>("border-size:MF617"))
            click(first,AlertDialog.BUTTON_NEGATIVE)
            assertEquals(initial,f.flow.value.parameters)
            fun select(key:String,medium:Boolean) {
                val picker=f.popup("border-style-preview")
                val view=picker.window!!.decorView
                view.findViewWithTag<View>(if(medium)"border-format:120" else "border-format:135").performClick()
                if (medium) {
                    idleUi()
                    assertTrue(view.findViewWithTag<View>("border-format:120").isSelected)
                    capture("styles-120",view,390,760)
                }
                val before=f.flow.value.parameters
                view.findViewWithTag<View>("border-template:$key").performClick()
                assertTrue(picker.isShowing)
                assertEquals(before,f.flow.value.parameters)
                click(picker,AlertDialog.BUTTON_POSITIVE)
                f.settle();f.layout()
                assertFalse(picker.isShowing)
                assertEquals(key,f.flow.value.parameters.activeIndependentBorder!!.style.assetKey)
            }
            fun selected(key:String) {
                val d=f.popup("border-style-preview")
                val root=d.window!!.decorView
                assertTrue(root.findViewWithTag<View>("border-template:$key").isSelected)
                assertEquals(1,all(root).count { it.tag?.toString().orEmpty().startsWith("border-template:") && it.isSelected })
                click(d,AlertDialog.BUTTON_NEGATIVE)
            }
            select("06-plate",false)
            selected("06-plate")
            select("05-arrow",false)
            select("10-mplate",true)
            f.applyFormat(MediumFormat.MF617)
            assertEquals(dev.filmroom.border.MediumFormat.MF617,f.flow.value.parameters.activeIndependentBorder!!.mediumFormat)
            selected("10-mplate")
            f.tap("border-orientation:1")
            val portrait617 = f.flow.value.parameters
            f.tap("border-format:135")
            assertTrue(f.flow.value.parameters.activeIndependentBorder!!.portrait)
            assertTrue(f.tagged("border-orientation:1").isSelected)
            selected("05-arrow")
            f.tap("border-orientation:0")
            f.tap("border-format:120")
            selected("10-mplate")
            assertFalse(f.flow.value.parameters.activeIndependentBorder!!.portrait)
            f.vm.undo(); f.settle(); f.layout()
            assertFalse(f.flow.value.parameters.activeIndependentBorder!!.style.isMedium)
            f.vm.undo(); f.settle(); f.layout()
            assertTrue(f.flow.value.parameters.activeIndependentBorder!!.portrait)
            f.vm.undo(); f.settle(); f.layout()
            assertEquals(portrait617, f.flow.value.parameters)
            f.vm.redo(); f.settle(); f.layout()
            assertTrue(f.flow.value.parameters.activeIndependentBorder!!.portrait)
            f.tap("border-format:120")
            assertEquals(portrait617, f.flow.value.parameters)
            f.tap("border-master-switch")
            f.tap("border-master-switch")
            f.vm.undo(); f.settle()
            assertNull(f.flow.value.parameters.activeIndependentBorder)
            f.vm.redo(); f.settle(); f.layout()
            selected("10-mplate")
        }
    }

    @Test fun independentFormatsRespectEdgeSupportAndCarryDateAndExposurePreferences() {
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.selectTool("independentBorder")
            f.tap("border-master-switch")
            f.tap("border-exposure")
            f.applyDate()
            f.layout()
            capture("panel-active",f.root)
            f.tap("border-format:120")
            f.applyFormat(MediumFormat.MF66)
            capture("panel-120",f.root)
            val d=f.popup("border-date-preview")
            val root=d.window!!.decorView
            root.findViewWithTag<View>("imprint-placement:edge").performClick()
            idleUi()
            val placement = root.findViewWithTag<RadioGroup>("imprint-placement")
            assertEquals(root.findViewWithTag<View>("imprint-placement:edge").id, placement.checkedRadioButtonId)
            placement.jumpDrawablesToCurrentState()
            assertFalse(root.findViewWithTag<View>("imprint-corner").isEnabled)
            assertFalse(root.findViewWithTag<View>("imprint-size").isEnabled)
            assertTrue(root.findViewWithTag<View>("imprint-glow").isEnabled)
            assertNull(root.findViewWithTag<View>("imprint-exposure-switch"))
            captureDialog("date-120",d,400,760)
            click(d,AlertDialog.BUTTON_POSITIVE)
            f.settle()
            val edge=f.flow.value
            assertEquals("edge",edge.parameters.imprint.datePlacement)
            assertTrue(edge.parameters.imprint.exposure)
            assertExportMatchesPreview(edge)
            val border=checkNotNull(edge.presentation)
            assertEquals(6,edge.imprintPlan!!.stamps.size)
            assertTrue(edge.imprintPlan!!.stamps.all { (it.top+it.bottom)/2 >= border.top + border.photoHeight })
            f.tap("border-format:135")
            val regular=f.popup("border-date-preview")
            val form=regular.window!!.decorView
            assertEquals(View.GONE,form.findViewWithTag<View>("imprint-placement").visibility)
            assertTrue(form.findViewWithTag<View>("imprint-corner").isEnabled)
            assertTrue(form.findViewWithTag<View>("imprint-size").isEnabled)
            click(regular,AlertDialog.BUTTON_NEGATIVE)
            f.settle()
            assertExportMatchesPreview(f.flow.value)
            val framed=checkNotNull(f.flow.value.presentation)
            val stamps=checkNotNull(f.flow.value.imprintPlan).stamps
            assertEquals(6,stamps.size)
            assertEquals(1,stamps.count { it.top>=framed.top && it.bottom<=framed.top+framed.photoHeight })
            f.tap("border-master-switch")
            assertFalse(f.tagged("border-style-preview").isEnabled)
            assertFalse(f.tagged("border-exposure").isEnabled)
            assertTrue(f.tagged("border-date-preview").isEnabled)
            assertEquals(1,f.flow.value.imprintPlan!!.stamps.size)
            f.tap("border-master-switch")
            f.tap("border-format:120")
            assertEquals(edge.parameters,f.flow.value.parameters)
            f.applyFormat(MediumFormat.MF617)
            val panorama = f.flow.value
            val full = checkNotNull(panorama.presentation)
            val bottom = checkNotNull(panorama.imprintPlan).stamps
            assertEquals(6,bottom.size)
            assertTrue(bottom.all { (it.top+it.bottom)/2 >= full.top + full.photoHeight })
            assertExportMatchesPreview(panorama)
            capture("panel-617", f.root)
        }
    }

    @Test fun narrowPortraitImeAndInvalidLetteringLeaveTheEditorIntact() {
        RuntimeEnvironment.setQualifiers("w320dp-h720dp-port-mdpi")
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.selectTool("independentBorder")
            f.tap("border-master-switch")
            val fullHeight=(field(f.a,"categoryBar") as View).height
            val label = all(f.tagged("border-letters")).filterIsInstance<TextView>().single { it.text.toString()=="序号" }
            assertEquals(0, label.layout.getEllipsisCount(0))
            capture("panel-320",f.root)
            val popup=f.popup("border-edit-mark")
            val root=popup.window!!.decorView
            val input=root.findViewWithTag<EditText>("border-mark-input")
            val restore=root.findViewWithTag<View>("border-restore-original-mark")
            val custom=root.findViewWithTag<View>("border-custom-mark")
            val hide=root.findViewWithTag<View>("border-hide-mark")
            assertSame(restore.parent,custom.parent)
            assertSame(restore.parent,hide.parent)
            assertTrue(restore.isSelected)
            custom.performClick()
            val info=root.findViewWithTag<View>("border-mark-info")
            root.measure(View.MeasureSpec.makeMeasureSpec(320,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(375,View.MeasureSpec.AT_MOST))
            root.layout(0,0,320,root.measuredHeight)
            assertSame(input.parent,info.parent)
            assertTrue(info.left>=input.right && info.width>=48 && info.height>=48)
            assertTrue(root.findViewWithTag<View>("border-custom-mark").isSelected)
            assertTrue(all(root).filterIsInstance<TextView>().none { it.text.toString()=="恢复原生" })
            assertTrue(all(root).none { it is Switch })
            val stockLabel=checkNotNull(f.flow.value.parameters.resolvedIndependentBorder?.modelMark)
            assertEquals(stockLabel,input.text.toString())
            capture("mark-restore",root)
            input.requestFocus()
            input.setText("不支持")
            input.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
            idleUi()
            assertTrue(popup.isShowing)
            assertTrue(root.findViewWithTag<TextView>("border-inline-error").isShown)
            assertNull(input.error)
            assertNull(f.flow.value.parameters.activeIndependentBorder?.modelMark)
            capture("mark-320",root,320,375)
            root.findViewWithTag<View>("border-restore-original-mark").performClick()
            assertEquals(stockLabel,input.text.toString())
            assertFalse(root.findViewWithTag<TextView>("border-inline-error").isShown)
            assertTrue(popup.isShowing)
            root.findViewWithTag<View>("border-custom-mark").performClick()
            input.setText("TRI-X 400")
            input.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
            f.settle(); f.layout()
            assertFalse(popup.isShowing)
            assertEquals("TRI-X 400",f.flow.value.parameters.activeIndependentBorder?.modelMark)
            assertEquals(fullHeight,(field(f.a,"categoryBar") as View).height)
            fun detail() = all(f.tagged("border-style-preview")).filterIsInstance<android.widget.ImageView>().single()
                .let { it.drawable as android.graphics.drawable.LayerDrawable }
                .let { it.getDrawable(1) as android.graphics.drawable.BitmapDrawable }.bitmap
            val previous = detail()
            f.tap("border-next-frame")
            assertEquals(30,f.flow.value.parameters.activeIndependentBorder?.frame)
            assertFalse(previous.sameAs(detail()))
            capture("panel-320-custom",f.root)
            f.selectTool("filmFormatMm")
            assertTrue(all(f.root).none { it.tag=="border-tools-scroll" })
        }
    }

    @Test fun landscapeUndoAndRedoRebindTheDatePreviewWithoutLosingThePhoto() {
        RuntimeEnvironment.setQualifiers("w800dp-h400dp-land-mdpi")
        dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),"zh")
        Fixture(Robolectric.buildActivity(MainActivity::class.java).setup()).use { f ->
            f.applyDate()
            fun enabled() = (f.tagged("border-date-glyph") as ImprintDatePreviewButton).alpha == 1f
            assertTrue(enabled())
            f.vm.undo(); f.settle()
            assertFalse(f.flow.value.parameters.imprint.dateEnabled)
            assertFalse(enabled())
            f.vm.redo(); f.settle()
            assertTrue(f.flow.value.parameters.imprint.dateEnabled)
            assertTrue(enabled())
            assertSame(f.source, f.flow.value.photo)
            f.tap("border-master-switch")
            val scroll = f.root.findViewWithTag<ScrollView>("landscape-parameters-scroll")
            val section = f.tagged("parameter-section:independentBorder")
            scroll.scrollTo(0,section.top)
            idleUi()
            assertTrue(f.tagged("border-date-preview").getGlobalVisibleRect(android.graphics.Rect()))
            capture("panel-landscape",f.root)
        }
    }
}
