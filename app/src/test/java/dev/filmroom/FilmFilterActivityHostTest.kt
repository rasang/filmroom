package dev.filmroom

import android.app.Application
import android.graphics.Bitmap
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.filmroom.i18n.L10n
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import dev.filmroom.ui.FilmCatalogFilter
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowPopupMenu
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmFilterActivityHostTest {
    @Before fun prepare() {
        resetAndroidViewModelFactoryForHostTest()
    }

    @Suppress("UNCHECKED_CAST")
    private fun fixture(activity: MainActivity): MutableStateFlow<EditorUiState> {
        val model = MainActivity::class.java.getDeclaredMethod("getModel").apply { isAccessible = true }
            .invoke(activity) as EditorViewModel
        val operation = EditorViewModel::class.java.getDeclaredField("operationJob").apply { isAccessible = true }
        val host = FilmPickerHost(activity)
        host.until { (operation.get(model) as? Job)?.isCompleted == true }
        model.localDetailEnabled = false
        model.renderPreview = { source, _, _, _ -> source.copy(Bitmap.Config.ARGB_8888, false) }
        model.detailPreviewEdge = { 96 }
        val bitmap = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
        val parameters = EditorState(filmStock = "kodak_portra_400", brightness = .35f)
        val source = PhotoSource(File(activity.cacheDir, "roll-picker"), "fixture.jpg", "image/jpeg", 6000, 4000, 0)
        val state = EditorViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
            .get(model) as MutableStateFlow<EditorUiState>
        state.value = EditorUiState(photo = source, original = bitmap, rendered = bitmap,
            parameters = parameters, renderedParameters = parameters)
        host.until { host.entry.isShown }
        return state
    }

    @Test fun onlyPreviewOpensCatalogAndFiltersLeaveEditorUnchangedAcrossLanguages() {
        val app = RuntimeEnvironment.getApplication()
        try {
            for (language in L10n.supported) {
                L10n.choose(app, language)
                app.getSharedPreferences("local-session", 0).edit().clear().commit()
                Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                    val activity = controller.get()
                    val state = fixture(activity)
                    val oldState = state.value.parameters
                    val host = FilmPickerHost(activity)
                    val editor = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                    assertNull(editor.findViewWithTag<View>("filmStock"))
                    assertNull(editor.findViewWithTag<View>("strip:films"))
                    assertEquals("Portra 400", host.entry.findViewWithTag<TextView>("film-picker-model").text)
                    val picker = host.open()
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, editor.importantForAccessibility)
                    fun filter(key: String) = picker.findViewWithTag<Button>("film-picker-filter:$key")
                    assertTrue(host.card(oldState.filmStock).isSelected)
                    filter("COLOR").performClick()
                    assertNull(picker.findViewWithTag<View>("film-picker-stock:fujifilm_provia_100f"))
                    filter("REVERSAL").performClick()
                    assertNotNull(picker.findViewWithTag<View>("film-picker-stock:fujifilm_provia_100f"))
                    filter("BW").performClick()
                    assertNotNull(picker.findViewWithTag<View>("film-picker-stock:kodak_doublex"))
                    assertNull(picker.findViewWithTag<View>("film-picker-stock:kodak_vision3_50d"))
                    filter("ALL").performClick()
                    val brand = picker.findViewWithTag<Button>("film-picker-brand")
                    brand.performClick()
                    val menu = ShadowPopupMenu.getLatestPopupMenu().menu
                    assertEquals(5, menu.size())
                    menu.performIdentifierAction(2, 0)
                    assertTrue(brand.text.contains(FilmCatalogFilter.label("fujifilm", language)))
                    filter("MOVIE").performClick()
                    assertNull(picker.findViewWithTag<View>("film-picker-stock:kodak_vision3_50d"))
                    assertEquals(oldState, state.value.parameters)
                    host.back()
                    assertEquals(oldState, state.value.parameters)
                    assertTrue(editor.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
                }
            }
        } finally { L10n.choose(app, "zh") }
    }

    @Test fun committingAwaitsDismissalAndUpdatingKeepsPreviewControlsVisible() {
        L10n.choose(RuntimeEnvironment.getApplication(), "zh")
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val state = fixture(activity)
            val host = FilmPickerHost(activity)
            val oldState = state.value.parameters
            host.open(started = false)
            host.back()
            assertEquals(oldState, state.value.parameters)

            val picker = host.open()
            val card = host.card("kodak_vision3_50d")
            assertTrue(card.background is StateListDrawable)
            assertFalse(card.isLongClickable)
            assertTrue(card.performClick())
            if (picker.isAttachedToWindow) assertEquals(oldState, state.value.parameters)
            host.waitForDismissal()
            assertEquals("kodak_vision3_50d", state.value.parameters.filmStock)
            assertEquals(oldState.brightness, state.value.parameters.brightness, 0f)
            host.until { host.entry.findViewWithTag<TextView>("film-picker-model").text.toString() == "Vision3 50D" }
            val recipe = activity.findViewById<ViewGroup>(android.R.id.content).findViewWithTag<View>("saved-recipes")
            host.until { state.value.canExport }
            val loading = MainActivity::class.java.getDeclaredField("loading").apply { isAccessible = true }
                .get(activity) as View
            state.value = state.value.copy(updating = true)
            host.until { loading.isShown }
            assertEquals(View.VISIBLE, host.entry.visibility)
            assertEquals(View.VISIBLE, recipe.visibility)
            host.open()
            val selected = host.card("kodak_vision3_50d")
            assertTrue(selected.isSelected)
            val visible = android.graphics.Rect()
            assertTrue(selected.getGlobalVisibleRect(visible))
            assertEquals(selected.height, visible.height())
            host.back()
        }
    }
}
