package dev.filmroom

import android.app.AlertDialog
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.ImageButton
import android.content.Intent
import dev.filmroom.presets.PresetQrCodec
import dev.filmroom.presets.PresetQrImage
import dev.filmroom.presets.PresetQrActivity
import dev.filmroom.presets.PresetQrViewModel
import dev.filmroom.presets.RecipeImportDialog
import dev.filmroom.presets.RecipeScannerActivity
import dev.filmroom.presets.SavedPresetDialogs
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditHistory
import dev.filmroom.model.EditorState
import dev.filmroom.presets.SavedPresetStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.shadow.api.Shadow
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class,qualifiers="w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SavedPresetsUiHostTest {
    @Before fun reset() {
        // Robolectric gives every test a different private root; AndroidX caches provider paths.
        val providerCache=androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply{isAccessible=true}
        (providerCache.get(null) as MutableMap<*,*>).clear()
        resetAndroidViewModelFactoryForHostTest()
        val app=RuntimeEnvironment.getApplication()
        dev.filmroom.i18n.L10n.choose(app,"zh")
        app.getSharedPreferences("local-session",0).edit().clear().commit()
        app.getSharedPreferences("editor-preferences",0).edit().clear().commit()
        File(app.filesDir,"saved-presets.json").delete()
        File(app.filesDir,"saved-presets.json.bak").delete()
        org.robolectric.shadows.ShadowChoreographer.setPaused(false)
        android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale",Float::class.javaPrimitiveType).apply{isAccessible=true}.invoke(null,0f)
    }
    @org.junit.After fun resetClock() {
        android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale",Float::class.javaPrimitiveType).apply{isAccessible=true}.invoke(null,1f)
        RuntimeEnvironment.setFontScale(1f)
    }
    private fun all(view:View):List<View> = listOf(view)+if(view is ViewGroup)(0 until view.childCount).flatMap{all(view.getChildAt(it))}else emptyList()
    private fun field(activity:MainActivity,name:String) = MainActivity::class.java.getDeclaredField(name).apply{isAccessible=true}.get(activity)
    private fun button(activity:MainActivity,name:String) = field(activity,name) as Button
    private fun latest() = ShadowAlertDialog.getLatestAlertDialog()
    private fun list(dialog:AlertDialog) = all(dialog.window!!.decorView).filterIsInstance<ListView>().single()
    private fun input(dialog:AlertDialog) = all(dialog.window!!.decorView).filterIsInstance<EditText>().single()
    private fun focusWindow(dialog: AlertDialog, focused: Boolean) {
        val decor = dialog.window!!.decorView
        Shadow.extract<ShadowViewRootImpl>(decor.parent).callWindowFocusChanged(focused)
        await { decor.hasWindowFocus() == focused }
    }
    private fun await(condition:()->Boolean) {
        val deadline=System.nanoTime()+10_000_000_000L
        do { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32)); Thread.sleep(5); if(condition())return } while(System.nanoTime()<deadline)
        fail("Timed out")
    }
    @Suppress("UNCHECKED_CAST")
    private fun setup(activity:MainActivity,parameters:EditorState):Pair<EditorViewModel,MutableStateFlow<EditorUiState>> {
        val vm=ViewModelProvider(activity)[EditorViewModel::class.java]
        val flow=EditorViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}.get(vm) as MutableStateFlow<EditorUiState>
        val operation=EditorViewModel::class.java.getDeclaredField("operationJob").apply{isAccessible=true}
        await{vm.state.value.startupReady && (operation.get(vm) as? Job)?.isCompleted==true}
        val source=PhotoSource(File(activity.cacheDir,"named-preset-source.png"),"fixture","image/png",96,64,1)
        val bitmap=Bitmap.createBitmap(96,64,Bitmap.Config.ARGB_8888)
        EditorViewModel::class.java.getDeclaredField("history").apply{isAccessible=true}.set(vm,EditHistory(parameters))
        vm.renderPreview={b,_,_,_->b.copy(Bitmap.Config.ARGB_8888,false)}
        flow.value=EditorUiState(photo=source,original=bitmap,rendered=bitmap,parameters=parameters,renderedParameters=parameters)
        await{button(activity,"recipeButton").isEnabled}
        return vm to flow
    }
    private fun choose(dialog:AlertDialog,index:Int=0) {
        val list=list(dialog);await{(list.adapter?.count ?: 0) > index}
        list.performItemClick(list.adapter.getView(index,null,list),index,index.toLong())
    }
    private fun openSave(activity:MainActivity) {
        button(activity,"recipeButton").performClick()
        val dialog=latest()
        if(all(dialog.window!!.decorView).any{it is ListView}) {
            await{dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled}
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            await{latest().isShowing && all(latest().window!!.decorView).any{it is EditText}}
        }
    }
    private fun action(dialog:AlertDialog,id:Int,index:Int=0) {
        val rows=list(dialog);await{rows.childCount>index}
        assertTrue(rows.onItemLongClickListener!!.onItemLongClick(rows,rows.getChildAt(index),index,index.toLong()))
        val menu=latest()
        assertSame(dialog, menu)
        assertTrue(menu.isShowing)
        await { menu.findViewById<Button>(R.id.recipe_action_share)?.isShown == true }
        assertNotNull(menu.findViewById<Button>(R.id.recipe_action_share))
        assertNotNull(menu.findViewById<Button>(R.id.recipe_action_delete))
        render(menu, "recipe-long-press-menu")
        assertTrue(menu.findViewById<Button>(id).height >= 48)
        assertTrue(menu.findViewById<Button>(id)!!.performClick())
        if (id == R.id.recipe_action_delete)
            await { menu.window!!.decorView.findViewWithTag<View>("recipe-delete-confirm")?.isShown == true }
    }
    private fun render(dialog:AlertDialog,name:String) {
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
        val decor=dialog.window!!.decorView
        val output=File("build/ui-host-renders/$name.png");output.parentFile.mkdirs()
        Bitmap.createBitmap(decor.width,decor.height,Bitmap.Config.ARGB_8888).let{bitmap->decor.draw(Canvas(bitmap));output.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}
    }
    @Test(timeout=30000) fun emptyRecipesAndSaveKeepTheWindowAndButtonsAnchoredOnEveryFrame() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity = host.get()
            setup(activity, EditorState())
            android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(null, 1f)
            assertTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
            button(activity, "recipeButton").performClick()
            val dialog = latest()
            val window = dialog.window!!
            val decor = window.decorView
            val clock = shadowOf(Looper.getMainLooper())
            fun sheet() = decor.findViewWithTag<LinearLayout>("film-sheet")!!
            fun View.screenY() = IntArray(2).also { getLocationOnScreen(it) }[1]
            await { list(dialog).adapter?.count == 0 && all(decor).any { it is dev.filmroom.ui.DuskEmptyState && it.isShown } }
            // Let both initial entry and the asynchronous empty-state layout settle before switching pages.
            clock.idleFor(java.time.Duration.ofMillis(600))
            val panel = sheet()
            val frame = panel.parent as FrameLayout
            val emptyHeight = panel.height
            val windowY = decor.screenY()
            val windowHeight = decor.height
            val baseline = frame.screenY() + frame.height - frame.paddingBottom
            val buttonY = dialog.getButton(AlertDialog.BUTTON_POSITIVE).screenY()
            assertTrue(emptyHeight in 1 until windowHeight)
            var drawCount = 0
            fun checkFrame() {
                val current = sheet()
                val name = "frame $drawCount"
                assertSame(dialog, latest())
                assertTrue(dialog.isShowing)
                assertSame(frame, current.parent)
                assertEquals(name, ViewGroup.LayoutParams.MATCH_PARENT, window.attributes.height)
                assertEquals(name, windowY, decor.screenY())
                assertEquals(name, windowHeight, decor.height)
                assertEquals(name, baseline, current.screenY() + current.height)
                assertEquals(name, 0f, current.translationY, 0.01f)
                val secondary = if (dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isShown)
                    AlertDialog.BUTTON_NEGATIVE else AlertDialog.BUTTON_NEUTRAL
                for (id in listOf(secondary, AlertDialog.BUTTON_POSITIVE)) {
                    val action = dialog.getButton(id)
                    assertTrue(name, action.isShown)
                    assertEquals(name, buttonY, action.screenY())
                }
            }
            checkFrame()
            val observer = ViewTreeObserver.OnPreDrawListener { drawCount++; checkFrame(); true }
            decor.viewTreeObserver.addOnPreDrawListener(observer)
            fun switchPage(action: () -> Unit) {
                val before = drawCount
                action()
                // The recorded drop lasted ~320 ms. Check drawn frames and idle intervals beyond it.
                repeat(28) {
                    clock.idleFor(java.time.Duration.ofMillis(16))
                    checkFrame()
                }
                assertTrue("The replacement page was never drawn", drawCount > before)
            }
            try {
                switchPage { dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick() }
                assertTrue(input(dialog).isShown)
                assertTrue("Only the content should shrink", sheet().height in 1 until emptyHeight)
                switchPage { dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
                assertEquals(emptyHeight, sheet().height)
                assertTrue(all(decor).any { it is dev.filmroom.ui.DuskEmptyState && it.isShown })
            } finally {
                decor.viewTreeObserver.removeOnPreDrawListener(observer)
                dialog.cancel()
            }
        }
    }
    @Test(timeout=30000) fun saveFocusesNameOnceAndBackCancelsPendingKeyboard() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity = host.get()
            setup(activity, EditorState())
            val ime = activity.getSystemService(InputMethodManager::class.java)!!
            val keyboard = shadowOf(ime)
            button(activity, "recipeButton").performClick()
            val sheet = latest()
            await { list(sheet).adapter?.count == 0 }
            focusWindow(sheet, true)
            val save = sheet.getButton(AlertDialog.BUTTON_NEUTRAL)
            assertFalse(keyboard.isSoftInputVisible)
            save.performClick()
            await { input(sheet).isFocused && keyboard.isSoftInputVisible }
            assertSame(sheet, latest())
            val name = input(sheet)
            assertTrue(name.isFocusableInTouchMode)
            assertFalse(name.hint.isNullOrBlank())
            ime.hideSoftInputFromWindow(name.windowToken, 0)
            focusWindow(sheet, false)
            focusWindow(sheet, true)
            assertFalse(keyboard.isSoftInputVisible)
            sheet.onBackPressed()
            save.performClick()
            sheet.onBackPressed()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            assertFalse(keyboard.isSoftInputVisible)
            assertTrue(list(sheet).isShown || list(sheet).adapter?.count == 0)
            save.performClick()
            await { keyboard.isSoftInputVisible }
            sheet.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertFalse(keyboard.isSoftInputVisible)
            assertTrue(SavedPresetStore(activity).list().isEmpty())
            sheet.cancel()
        }
    }
    @Test(timeout=30000) fun saveValidatesNameAndCancelDoesNotWriteOrChangeCompare() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val parameters=EditorState(brightness=1.3f)
            val(vm,flow)=setup(activity,parameters);val store=SavedPresetStore(activity)
            vm.compare();assertTrue(flow.value.compare)
            openSave(activity);val first=latest()
            openSave(activity);assertSame(first,latest())
            first.getButton(AlertDialog.BUTTON_POSITIVE).performClick();assertNotNull(input(first).error)
            input(first).setText("Draft");first.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertTrue(store.list().isEmpty());assertEquals(parameters,flow.value.parameters);assertTrue(flow.value.compare)
            openSave(activity);val saved=latest();input(saved).setText("  夕阳  ")
            saved.getButton(AlertDialog.BUTTON_POSITIVE).performClick();saved.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await{saved.isShowing && all(saved.window!!.decorView).any { it is ListView && it.count == 1 }}
            assertSame(first,saved)
            assertEquals(1,store.list().size);assertEquals("夕阳",store.list().single().name)
            assertEquals(parameters,store.list().single().parameters());assertFalse(flow.value.canUndo);assertTrue(flow.value.compare)
            openSave(activity);val duplicate=latest();input(duplicate).setText("夕阳")
            duplicate.getButton(AlertDialog.BUTTON_POSITIVE).performClick();await{input(duplicate).error!=null};assertTrue(duplicate.isShowing)
            duplicate.cancel();assertEquals(1,store.list().size);vm.cancel()
        }
    }
    @Test(timeout=30000) fun selectionIsDraftApplyIsOneUndoStepAndDeletionDoesNotEditPhoto() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val before=EditorState(brightness=.5f)
            val(vm,flow)=setup(activity,before);val store=SavedPresetStore(activity)
            val after=EditorState(filmStock="kodak_gold_200",brightness=2f,grain=.3f,negativeWhiteHoles=false)
            store.save("Gold",after)
            button(activity,"recipeButton").performClick();val cancelled=latest();choose(cancelled)
            assertEquals(before,flow.value.parameters);cancelled.cancel();shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32));assertEquals(before,flow.value.parameters)
            button(activity,"recipeButton").performClick();val applying=latest();choose(applying)
            applying.getButton(AlertDialog.BUTTON_POSITIVE).performClick();await{!applying.isShowing}
            assertEquals(after,flow.value.parameters);assertTrue(flow.value.canUndo)
            vm.undo();assertEquals(before,flow.value.parameters);assertFalse(flow.value.canUndo)
            vm.redo();assertEquals(after,flow.value.parameters)
            await{button(activity,"recipeButton").visibility==View.VISIBLE}
            button(activity,"recipeButton").performClick();val deleting=latest();choose(deleting)
            val sheet = deleting.window!!.decorView.findViewWithTag<View>("film-sheet")
            await { list(deleting).childCount == 1 && sheet.height > 0 }
            val listHeight = sheet.height
            assertTrue("Even one recipe keeps the list near half screen", listHeight in 390..530)
            action(deleting,R.id.recipe_action_delete);val confirmation=latest()
            assertEquals(listHeight, sheet.height)
            assertSame(deleting,confirmation)
            val root = confirmation.window!!.decorView
            val staleConfirm = root.findViewWithTag<Button>("recipe-delete-confirm")
            assertFalse(confirmation.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
            root.findViewWithTag<Button>("recipe-delete-cancel").performClick()
            await { root.findViewWithTag<Button>("recipe-delete-confirm") == null }
            assertEquals(1,store.list().size);assertTrue(deleting.isShowing)
            staleConfirm.performClick()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32));assertEquals(1,store.list().size)
            root.findViewById<Button>(R.id.recipe_action_delete).performClick()
            await { root.findViewWithTag<Button>("recipe-delete-confirm")?.isShown == true }
            root.findViewWithTag<Button>("recipe-delete-confirm").performClick()
            await{list(deleting).adapter?.count==0};assertEquals(after,flow.value.parameters)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
            assertEquals(listHeight, sheet.height)
            val emptyViews = all(deleting.window!!.decorView)
            assertTrue(emptyViews.filterIsInstance<dev.filmroom.ui.DuskEmptyState>().single().isShown)
            assertFalse(emptyViews.single { it.tag == "recipe-list-instructions" }.isShown)
            assertTrue(deleting.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled)
            assertTrue(emptyViews.single { it.tag == "recipe-qr-scan" }.isEnabled)
            assertFalse(deleting.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled);assertTrue(store.list().isEmpty())
            deleting.cancel();vm.cancel()
        }
    }
    @Test(timeout=30000) fun deletingLastRecipeUnlocksSheetEvenWhenReadFinishesBeforeDispatchReturns() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity = host.get()
            val (_, flow) = setup(activity, EditorState())
            val store = SavedPresetStore(activity)
            store.save("Last", EditorState())
            // Keep the actual disk read on IO, but force the completion-before-suspension path.
            val fastRead = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    val done = CountDownLatch(1)
                    Dispatchers.IO.dispatch(context, Runnable {
                        try { block.run() } finally { done.countDown() }
                    })
                    check(done.await(5, TimeUnit.SECONDS))
                }
            }
            val dialogs = SavedPresetDialogs(activity, { flow.value }, { _, _, _ -> error("Unexpected apply") },
                listReadDispatcher = fastRead)
            dialogs.open()
            val sheet = latest()
            choose(sheet)
            action(sheet, R.id.recipe_action_delete)
            val root = sheet.window!!.decorView
            root.findViewWithTag<Button>("recipe-delete-confirm").performClick()
            await { list(sheet).adapter?.count == 0 }
            assertTrue(store.list().isEmpty())
            assertTrue(sheet.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled)
            assertTrue(root.findViewWithTag<View>("recipe-qr-scan").isEnabled)
            assertTrue(root.findViewWithTag<View>("recipe-close").isEnabled)
            assertFalse(sheet.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
            sheet.onBackPressed()
            assertFalse(sheet.isShowing)
        }
    }
    @Test(timeout=30000) fun recipeReadFailureRetriesInPlaceWithoutWritingOrApplying() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get()
            val original=EditorState(brightness=.2f)
            val (_,flow)=setup(activity,original)
            val store=SavedPresetStore(activity)
            val entry=store.save("Saved",EditorState(brightness=.8f))
            val file=File(activity.filesDir,"saved-presets.json")
            val intact=file.readBytes()
            file.writeText("{")
            button(activity,"recipeButton").performClick()
            val sheet=latest()
            val root=sheet.window!!.decorView
            fun retry(): Button?=root.findViewWithTag("recipe-retry")
            fun helpVisible()=all(root).filterIsInstance<TextView>().any {
                it.text.toString()==dev.filmroom.i18n.L10n.text(R.string.recipe_read_help) && it.isShown
            }
            await{retry()?.isShown==true}
            assertNotNull(root.findViewWithTag<View>("still-life:RECIPES"))
            assertFalse(helpVisible())
            assertFalse(sheet.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
            retry()!!.performClick()
            await{helpVisible() && retry()?.isEnabled==true}
            assertEquals("{",file.readText())
            file.writeBytes(intact)
            retry()!!.performClick()
            await{list(sheet).adapter?.count==1}
            assertSame(sheet,latest())
            assertTrue(sheet.isShowing)
            assertFalse(helpVisible())
            assertEquals(entry,store.list().single())
            assertEquals(original,flow.value.parameters)
            sheet.cancel()
        }
    }
    @Test(timeout=30000) fun staleDialogAndCompositionDraftCannotApply() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val before=EditorState(brightness=.5f)
            val(vm,flow)=setup(activity,before);SavedPresetStore(activity).save("Other",before.copy(brightness=2f))
            button(activity,"recipeButton").performClick();val dialog=latest();choose(dialog)
            flow.value=flow.value.copy(parameters=before.copy(brightness=3f))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();assertTrue(dialog.isShowing);assertEquals(3f,flow.value.parameters.brightness)
            assertFalse(vm.applySavedPreset("other-photo",flow.value.parameters,before))
            dialog.cancel();flow.value=flow.value.copy(compositionEditing=true)
            assertFalse(vm.applySavedPreset(flow.value.photo!!.cacheKey,flow.value.parameters,before))
            await{!button(activity,"recipeButton").isEnabled}
        }
    }
    @Test(timeout=30000) fun saveDraftSurvivesRotationWithoutWriting() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val before=EditorState(brightness=.5f);setup(activity,before)
            openSave(activity);input(latest()).setText("旋转后的名字")
            host.recreate();await{latest().isShowing && all(latest().window!!.decorView).filterIsInstance<EditText>().any{it.text.toString()=="旋转后的名字"}}
            focusWindow(latest(), true)
            val restored = input(latest())
            assertTrue(restored.isFocused)
            assertEquals(restored.length(), restored.selectionStart)
            await { shadowOf(host.get().getSystemService(InputMethodManager::class.java)!!).isSoftInputVisible }
            assertTrue(SavedPresetStore(host.get()).list().isEmpty());latest().cancel()
        }
    }
    @Test(timeout=30000) fun loadSelectionSurvivesRotationAndSamePresetDoesNotAddUndo() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val before=EditorState(brightness=.5f);val(vm,flow)=setup(activity,before)
            SavedPresetStore(activity).save("Same",before)
            vm.compare();button(activity,"recipeButton").performClick();choose(latest())
            host.recreate();await{latest().isShowing && list(latest()).checkedItemPosition==0}
            val applying=latest();applying.getButton(AlertDialog.BUTTON_POSITIVE).performClick();await{!applying.isShowing}
            assertEquals(before,flow.value.parameters);assertFalse(flow.value.compare);assertFalse(flow.value.canUndo)
        }
    }
    @Test(timeout=30000) fun missingStockIsRetainedButCannotBePartiallyApplied() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val before=EditorState(brightness=.5f);val(_,flow)=setup(activity,before)
            val store=SavedPresetStore(activity);store.save("New stock",before.copy(filmStock="future_film"))
            button(activity,"recipeButton").performClick();val dialog=latest();choose(dialog)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await{all(dialog.window!!.decorView).filterIsInstance<android.widget.TextView>().any{it.text.toString().contains("不支持")}}
            assertTrue(dialog.isShowing);assertEquals(before,flow.value.parameters)
            assertEquals("future_film",store.list().single().parameters().filmStock);dialog.cancel()
        }
    }
    @Test(timeout=60000) fun dialogsFitShortLargeFontEnglishAndChineseWindows() {
        for(language in listOf("zh","en")) {
            dev.filmroom.i18n.L10n.choose(RuntimeEnvironment.getApplication(),language)
            RuntimeEnvironment.setQualifiers("w740dp-h320dp-mdpi");RuntimeEnvironment.setFontScale(2f)
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val activity=host.get();setup(activity,EditorState())
                SavedPresetStore(activity).save("Long named preset with complete current settings",EditorState())
                for(mode in listOf("saveCurrentRecipe","recipeButton")) {
                    if(mode=="saveCurrentRecipe") openSave(activity) else button(activity,"recipeButton").performClick()
                    val dialog=latest()
                    if(mode=="recipeButton")choose(dialog)
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
                    val decor=dialog.window!!.decorView
                    assertTrue(decor.width>0 && decor.height>0)
                    if(mode=="recipeButton") {
                        val close=all(decor).single{it.tag=="recipe-close"}
                        val bounds=android.graphics.Rect()
                        assertTrue(close.getGlobalVisibleRect(bounds));assertTrue(bounds.height()>=close.height)
                        val entries=list(dialog);val row=entries.getChildAt(0)
                        assertNotNull(row);assertTrue("A complete preset row must fit in the list",entries.height>=row.height)
                        val label=row.findViewWithTag<TextView>("recipe-title");val visible=android.graphics.Rect()
                        assertTrue(label.getGlobalVisibleRect(visible))
                        assertTrue("Preset name row is clipped by an ancestor",visible.height()>=label.height)
                        assertTrue("Preset name text is clipped within its row",label.height-label.compoundPaddingTop-label.compoundPaddingBottom>=label.layout.height)
                    } else if(mode=="saveCurrentRecipe") {
                        val field=input(dialog);val visible=android.graphics.Rect()
                        assertTrue(field.getGlobalVisibleRect(visible));assertTrue("Name input must be visible without scrolling",visible.height()>=field.height)
                    }
                    val footer = when (mode) {
                        "recipeButton" -> listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEUTRAL)
                        else -> listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE)
                    }
                    for(which in footer) {
                        val action=dialog.getButton(which);val rect=android.graphics.Rect()
                        assertTrue(action.getGlobalVisibleRect(rect));assertTrue("Dialog action is clipped",rect.height()>=action.height)
                    }
                    val output=File("build/ui-host-renders/saved-presets-dialog-$language-$mode.png");output.parentFile.mkdirs()
                    Bitmap.createBitmap(decor.width,decor.height,Bitmap.Config.ARGB_8888).let{bitmap->decor.draw(Canvas(bitmap));output.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}
                    dialog.cancel();shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
                }
            }
            File(RuntimeEnvironment.getApplication().filesDir,"saved-presets.json").delete()
        }
    }
    @Test(timeout=60000) fun maximumWidthNamesWrapAndScrollWithoutInternalTextClipping() {
        RuntimeEnvironment.setQualifiers("w740dp-h320dp-mdpi");RuntimeEnvironment.setFontScale(2f)
        for(name in listOf("预".repeat(60),"W".repeat(60))) {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val activity=host.get();setup(activity,EditorState());SavedPresetStore(activity).save(name,EditorState())
                button(activity,"recipeButton").performClick();val dialog=latest();choose(dialog)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
                val entries=list(dialog);val row=entries.getChildAt(0).findViewWithTag<TextView>("recipe-title")
                assertEquals(name,row.text.toString())
                assertTrue("All name lines must fit within their row",row.height-row.compoundPaddingTop-row.compoundPaddingBottom>=row.layout.height)
                entries.scrollListBy(10000);shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
                val last=entries.getChildAt(entries.childCount-1)
                assertTrue("The end of an oversized name must be scrollable into view",last.bottom<=entries.height-entries.paddingBottom)
                assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).isShown)
                dialog.cancel();shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
            }
            File(RuntimeEnvironment.getApplication().filesDir,"saved-presets.json").delete()
        }
    }
    @Test(timeout=60000) fun buttonsStayLeftOfCompareAndOutsidePhotoAtAllLayouts() {
        for((width,height) in listOf(320 to 640,360 to 780,740 to 320)) for(scale in listOf(1f,2f)) {
            RuntimeEnvironment.setQualifiers("w${width}dp-h${height}dp-mdpi");RuntimeEnvironment.setFontScale(scale)
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val activity=host.get();setup(activity,EditorState())
                val root=activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));root.layout(0,0,width,height)
                val compare=button(activity,"compare");val recipe=button(activity,"recipeButton");val info=button(activity,"infoButton");val photo=field(activity,"photo") as View
                assertTrue(recipe.left>=info.right);assertTrue(recipe.right<compare.left)
                assertEquals(1,all(root).count{it.tag=="saved-recipes"})
                assertFalse(all(root).any{it.tag in listOf("load-saved-preset","save-saved-preset")})
                assertEquals("配方",recipe.contentDescription.toString())
                for(button in listOf(recipe,compare)) { assertEquals(48,button.width);assertEquals(48,button.height);assertTrue(photo.bottom+4<=button.top);assertEquals(View.VISIBLE,button.visibility) }
                val output=File("build/ui-host-renders/saved-presets-${width}x${height}-font${scale.toInt()}.png");output.parentFile.mkdirs()
                Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).let{bitmap->root.draw(Canvas(bitmap));output.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}
            }
        }
    }
    @Test(timeout=60000) fun scanEntryOpensCameraDirectly() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();setup(activity,EditorState())
            button(activity,"recipeButton").performClick()
            val recipes=latest()
            all(recipes.window!!.decorView).single{it.tag=="recipe-qr-scan"}.performClick()
            val intent=shadowOf(activity).nextStartedActivity
            assertEquals(dev.filmroom.presets.RecipeScannerActivity::class.java.name,intent.component!!.className)
            assertFalse(recipes.isShowing)
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }
    @Test(timeout=60000) fun scanReturnsToEditorNameDialogAndSaveReopensListWithoutApplying() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val original=EditorState(brightness=.2f);val(_,flow)=setup(activity,original)
            button(activity,"recipeButton").performClick()
            val recipes=latest()
            all(recipes.window!!.decorView).single{it.tag=="recipe-qr-scan"}.performClick()
            val launch=shadowOf(activity).nextStartedActivityForResult
            assertEquals(dev.filmroom.presets.RecipeScannerActivity::class.java.name,launch.intent.component!!.className)
            // Robolectric tracks for-result and ordinary launch queues separately.
            // Consume the already asserted scanner launch before checking no later screen opens.
            assertEquals(launch.intent.component,shadowOf(activity).nextStartedActivity.component)
            val payload=PresetQrCodec.encode("Scanned",EditorState(brightness=.8f))
            val correlation = dev.filmroom.presets.RecipeCorrelation.next()
            activity.activityResultRegistry.dispatchResult(launch.requestCode,android.app.Activity.RESULT_OK,
                Intent().putExtra(dev.filmroom.presets.RecipeScannerActivity.EXTRA_QR_TEXT,payload)
                    .putExtra(dev.filmroom.presets.RecipeScannerActivity.EXTRA_CORRELATION, correlation))
            await{latest()!==recipes && latest().isShowing}
            val naming=latest();assertEquals("recipe-import-name",input(naming).tag)
            assertTrue(naming.window!!.decorView.findViewWithTag<TextView>("recipe-summary").text.contains("·"))
            render(naming,"recipe-import-zh")
            assertEquals("Scanned",input(naming).text.toString())
            assertTrue(SavedPresetStore(activity).list().isEmpty())
            input(naming).setText("Imported")
            host.pause().stop()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(naming.isShowing)
            host.start().resume()
            await{latest()!==naming && latest().isShowing}
            val resumed=latest()
            assertEquals("Imported",input(resumed).text.toString())
            assertTrue(SavedPresetStore(activity).list().isEmpty())
            resumed.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            resumed.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await{SavedPresetStore(activity).list().size==1 && latest()===resumed && resumed.isShowing &&
                all(resumed.window!!.decorView).any{it.tag=="saved-preset-list"}}
            assertTrue(all(latest().window!!.decorView).any{it.tag=="saved-preset-list"})
            assertEquals("Imported",SavedPresetStore(activity).list().single().name)
            assertEquals(.8f,SavedPresetStore(activity).list().single().parameters().brightness)
            assertEquals(correlation, dev.filmroom.presets.RecipeCorrelation.forApply(SavedPresetStore(activity).list().single().id))
            assertEquals(original,flow.value.parameters)
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }
    @Test(timeout=30000) fun secondScanRebindsSummaryNameAndParametersTogetherAndRejectsStaleControls() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity = host.get()
            val original = EditorState(brightness = .2f)
            val (_, flow) = setup(activity, original)
            val importer = MainActivity::class.java.getDeclaredMethod("getRecipeImport")
                .apply { isAccessible = true }.invoke(activity) as RecipeImportDialog
            val model = ViewModelProvider(activity)[PresetQrViewModel::class.java]
            val store = SavedPresetStore(activity)
            fun scan(name: String, parameters: EditorState) {
                val payload = PresetQrCodec.encode(name, parameters)
                importer.accept(android.app.Activity.RESULT_OK, Intent().putExtra(RecipeScannerActivity.EXTRA_QR_TEXT, payload))
                await { model.state.value.phase == "confirm" && model.state.value.payload == payload }
            }
            scan("First", EditorState(brightness = .8f))
            val sheet = latest()
            val firstField = input(sheet)
            val firstFilm = sheet.window!!.decorView.findViewWithTag<TextView>("recipe-title").text.toString()
            firstField.setText("Edited first")
            button(activity, "recipeButton").performClick()
            assertSame(sheet, latest())
            importer.accept(android.app.Activity.RESULT_OK,
                Intent().putExtra(RecipeScannerActivity.EXTRA_QR_TEXT, "invalid"))
            await { model.state.value.phase == "confirm" && model.state.value.error != null }
            assertEquals("Edited first", input(sheet).text.toString())
            // A result from an already-launched scanner can still arrive over the first confirmation.
            val second = EditorState(filmStock = "kodak_gold_200", brightness = .45f)
            scan("Second", second)
            assertSame(sheet, latest())
            val film = sheet.window!!.decorView.findViewWithTag<TextView>("recipe-title").text.toString()
            assertNotEquals(firstFilm, film)
            assertEquals(model.state.value.summary!!.film, film)
            assertEquals("Second", input(sheet).text.toString())
            input(sheet).setText("Edited second")
            firstField.setText("Stale input")
            host.pause().stop().start().resume()
            await { latest() !== sheet && latest().isShowing }
            val resumed = latest()
            assertEquals("Edited second", input(resumed).text.toString())
            sheet.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals("confirm", model.state.value.phase)
            resumed.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { store.list().size == 1 && model.state.value.phase == "home" }
            val saved = store.list().single()
            assertEquals("Edited second", saved.name)
            assertEquals(second.filmStock, saved.parameters().filmStock)
            assertEquals(second.brightness, saved.parameters().brightness)
            assertEquals(original, flow.value.parameters)
            resumed.cancel()
        }
    }
    @Test(timeout=60000) fun scannedNamingCancelDoesNotSaveOrApply() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val original=EditorState(brightness=.2f);val(_,flow)=setup(activity,original)
            button(activity,"recipeButton").performClick();val recipes=latest()
            all(recipes.window!!.decorView).single{it.tag=="recipe-qr-scan"}.performClick()
            val launch=shadowOf(activity).nextStartedActivityForResult
            activity.activityResultRegistry.dispatchResult(launch.requestCode,android.app.Activity.RESULT_OK,
                Intent().putExtra(dev.filmroom.presets.RecipeScannerActivity.EXTRA_QR_TEXT,PresetQrCodec.encode("Cancel",EditorState())))
            await{latest()!==recipes && latest().isShowing}
            val before=latest()
            input(before).setText("")
            host.pause().stop().start().resume()
            await{latest()!==before && latest().isShowing}
            val resumed=latest()
            assertEquals("",input(resumed).text.toString())
            resumed.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            val qr=ViewModelProvider(activity)[dev.filmroom.presets.PresetQrViewModel::class.java]
            await{!resumed.isShowing && qr.state.value.phase=="home"}
            host.pause().stop().start().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
            assertTrue(SavedPresetStore(activity).list().isEmpty());assertEquals(original,flow.value.parameters)
        }
    }
    @Test(timeout=30000) fun keyboardMenuOpensRowActionsAndDeleteDefaultsToCancel() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get()
            setup(activity,EditorState())
            val store=SavedPresetStore(activity)
            store.save("Gold",EditorState())
            button(activity,"recipeButton").performClick()
            val sheet=latest()
            choose(sheet)
            val rows=list(sheet)
            await { rows.childCount > 0 }
            assertNull(sheet.findViewById<Button>(R.id.recipe_action_share))
            rows.requestFocusFromTouch()
            rows.setSelection(0)
            assertTrue(rows.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU)))
            await { sheet.findViewById<Button>(R.id.recipe_action_share)?.isFocused == true }
            val remove=sheet.findViewById<Button>(R.id.recipe_action_delete)
            assertTrue(remove.isFocusable)
            assertTrue(remove.requestFocus())
            remove.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_ENTER))
            remove.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_ENTER))
            val root=sheet.window!!.decorView
            await { root.findViewWithTag<Button>("recipe-delete-cancel")?.isFocused == true }
            sheet.onBackPressed()
            await { sheet.findViewById<Button>(R.id.recipe_action_share)?.isFocused == true }
            sheet.onBackPressed()
            await { sheet.findViewById<Button>(R.id.recipe_action_share) == null }
            assertSame(sheet,latest())
            assertEquals(1,store.list().size)
            assertEquals(0,rows.checkedItemPosition)
            sheet.cancel()
        }
    }

    @Test(timeout=60000) fun inlineShareOpensOneChooserAndKeepsTheListWhenCancelled() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity=host.get();val parameters=EditorState(brightness=.7f);val(_,flow)=setup(activity,parameters)
            val store=SavedPresetStore(activity);val item=store.save("暖调日光",parameters)
            button(activity,"recipeButton").performClick();val recipes=latest();choose(recipes)
            render(recipes,"recipes-list-zh")
            val scan=all(recipes.window!!.decorView).filterIsInstance<ImageButton>().single{ it.tag == "recipe-qr-scan" }
            assertEquals("recipe-qr-scan",scan.tag);assertNull(scan.background);assertEquals(48,scan.width);assertEquals(48,scan.height)
            val rows=list(recipes);await{rows.childCount>0}
            val row=rows.getChildAt(0)
            assertTrue(row.findViewWithTag<View>("recipe-selected").isShown)
            assertFalse(all(recipes.window!!.decorView).any { it is android.widget.RadioButton || it is android.widget.CheckedTextView })
            val more=row.findViewWithTag<ImageButton>("recipe-more")
            assertTrue(more.width>=48 && more.height>=48)
            assertTrue(more.performClick())
            val actions=latest();assertSame(recipes,actions)
            await { actions.findViewById<Button>(R.id.recipe_action_share)?.isShown == true }
            assertNotNull(actions.findViewById<Button>(R.id.recipe_action_share))
            assertNotNull(actions.findViewById<Button>(R.id.recipe_action_delete))
            actions.onBackPressed()
            await { recipes.findViewById<Button>(R.id.recipe_action_share) == null }
            assertTrue(recipes.isShowing)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
            assertEquals(0,rows.checkedItemPosition)
            assertEquals(parameters,flow.value.parameters)
            val node=rows.getChildAt(0).createAccessibilityNodeInfo()
            assertTrue(node.actionList.any{it.id==R.id.recipe_action_share});assertTrue(node.actionList.any{it.id==R.id.recipe_action_delete})
            action(recipes,R.id.recipe_action_share)
            assertSame(recipes,latest())
            assertSame(rows,list(recipes))
            assertTrue(recipes.isShowing)
            assertNull(recipes.window!!.decorView.findViewWithTag<View>("recipe-share-qr"))
            // A second tap and a TalkBack action while rendering must not enqueue another chooser.
            recipes.findViewById<Button>(R.id.recipe_action_share)!!.performClick()
            rows.getChildAt(0).performAccessibilityAction(R.id.recipe_action_share, null)
            var chooser:Intent?=null;await{chooser=shadowOf(activity).nextStartedActivity;chooser!=null}
            assertEquals(Intent.ACTION_CHOOSER,chooser!!.action)
            val send=chooser!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
            val uri=send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!
            assertEquals("image/png",send.type);assertEquals("${activity.packageName}.presetqr",uri.authority)
            assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0);assertEquals(uri,send.clipData!!.getItemAt(0).uri)
            assertEquals(item.parameters(),PresetQrCodec.decode(PresetQrImage.read(activity,uri)).parameters)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(parameters,flow.value.parameters);assertEquals(listOf(item),store.list())
            host.pause().resume() // Cancelling a translucent chooser returns to the same list.
            assertSame(recipes, latest())
            assertSame(rows, list(recipes))
            assertTrue(recipes.findViewById<Button>(R.id.recipe_action_share)!!.isShown)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(0,list(recipes).checkedItemPosition)
            assertTrue(recipes.isShowing)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
            scan.performClick()
            val intent=shadowOf(activity).nextStartedActivity
            assertEquals(dev.filmroom.presets.RecipeScannerActivity::class.java.name,intent.component!!.className)
            assertFalse(intent.hasExtra(PresetQrActivity.EXTRA_PRESET_ID));assertFalse(recipes.isShowing)
        }
    }
    @Test(timeout=60000) fun sharingRestoresListOnRotationAndDismissedGenerationDoesNotNavigate() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            var activity=host.get();val(_,flow)=setup(activity,EditorState())
            SavedPresetStore(activity).save("旋转测试",EditorState())
            button(activity,"recipeButton").performClick();val recipes=latest();choose(recipes)
            action(recipes,R.id.recipe_action_share)
            host.recreate();activity=host.get()
            await { latest() !== recipes && latest().isShowing &&
                latest().findViewById<Button>(R.id.recipe_action_share)?.isShown == true }
            val restored=latest()
            assertEquals(0,list(restored).checkedItemPosition)
            assertNull(shadowOf(activity).nextStartedActivity);assertFalse(flow.value.canUndo)
            restored.findViewById<Button>(R.id.recipe_action_share)!!.performClick()
            restored.cancel()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
            assertNull(shadowOf(activity).nextStartedActivity);assertEquals(1,SavedPresetStore(activity).list().size)
        }
    }

    @Test(timeout=60000) fun fullScreenChooserReturnsToTheSelectedRecipeWithoutReplayingShare() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val activity = host.get()
            setup(activity, EditorState())
            SavedPresetStore(activity).save("另一份", EditorState(brightness = .6f))
            SavedPresetStore(activity).save("返回测试", EditorState())
            button(activity, "recipeButton").performClick()
            val recipes = latest()
            choose(recipes)
            action(recipes, R.id.recipe_action_share)
            val rows = list(recipes)
            assertFalse(rows.performItemClick(rows.getChildAt(1), 1, 1L))
            assertEquals(0, rows.checkedItemPosition)
            await { shadowOf(activity).nextStartedActivity?.action == Intent.ACTION_CHOOSER }
            host.pause().stop().start().resume()
            await { latest() !== recipes && latest().isShowing &&
                latest().findViewById<Button>(R.id.recipe_action_share)?.isShown == true }
            assertEquals(0, list(latest()).checkedItemPosition)
            assertNull(shadowOf(activity).nextStartedActivity)
            latest().findViewById<Button>(R.id.recipe_action_share)!!.performClick()
            await { shadowOf(activity).nextStartedActivity?.action == Intent.ACTION_CHOOSER }
        }
    }

    @Test(timeout=30000) fun archivedNoFilmRecipeAppliesWithoutBringingItsLegacyBorderBack() {
        for(stage in 0..1) {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val activity=host.get()
                val before=EditorState(brightness=.5f)
                val(vm,flow)=setup(activity,before)
                val archived=before.copy(filmStock="none",paperStock="none",filmBorder=true,filmBorderStage=stage,
                    composition=dev.filmroom.model.CompositionTransform(.55,.45,1.3))
                assertEquals(archived,EditorState.fromJson(archived.json()))
                assertEquals(archived,dev.filmroom.presets.PresetQrCodec.decode(
                    dev.filmroom.presets.PresetQrCodec.encode("No film",archived)).parameters)
                val store=SavedPresetStore(activity)
                val saved=store.save("No film $stage",archived)
                try {
                    val document=dev.filmroom.backup.AppBackupCodec.Document(org.json.JSONObject(),listOf(saved),org.json.JSONArray())
                    val restored=dev.filmroom.backup.AppBackupCodec.read(
                        dev.filmroom.backup.AppBackupCodec.encode(document).inputStream())
                    assertEquals(archived,restored.recipes.single().parameters())
                    assertTrue(vm.applySavedPreset(flow.value.photo!!.cacheKey,before,archived))
                    val live=archived.copy(filmBorder=false)
                    assertEquals(live,flow.value.parameters)
                    assertEquals(live,EditorState.fromJson(activity.getSharedPreferences("local-session",0)
                        .getString("parameters",null)!!))
                    assertEquals(archived,store.list().single { it.id==saved.id }.parameters())
                } finally {
                    vm.cancel()
                    store.delete(saved.id)
                }
            }
        }
    }

    @Test(timeout=30000) fun validNoneAndArchivedFramedStagesApplyWithoutRetiredBorder() {
        for(next in listOf(EditorState(filmStock="none",filmBorder=false),
            EditorState(filmBorder=true,filmBorderStage=0),EditorState(filmBorder=true,filmBorderStage=1))) {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val before=EditorState(brightness=.5f)
                val(vm,flow)=setup(host.get(),before)
                assertTrue(vm.applySavedPreset(flow.value.photo!!.cacheKey,before,next))
                val live=next.copy(filmBorder=false)
                assertEquals(live,flow.value.parameters);assertTrue(flow.value.canUndo)
                assertEquals(live,EditorState.fromJson(host.get().getSharedPreferences("local-session",0)
                    .getString("parameters",null)!!))
                // This test exercises adoption, not the JNI render; stop before scheduled work.
                vm.cancel()
            }
        }
    }
}
