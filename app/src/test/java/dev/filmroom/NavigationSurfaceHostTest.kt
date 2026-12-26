package dev.filmroom

import android.app.AlertDialog
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.filmroom.i18n.L10n
import dev.filmroom.i18n.LanguagePicker
import dev.filmroom.ui.EditorRoot
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.presentSheet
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
import java.time.Duration

/** Check app pixels and requested window policy separately. System overlays are not in the bitmap. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk=[29,35],application=Application::class,qualifiers="w360dp-h800dp-port-mdpi")
class NavigationSurfaceHostTest {
    @Before fun setup() {
        resetAndroidViewModelFactoryForHostTest()
        val app = RuntimeEnvironment.getApplication()
        L10n.choose(app, "zh")
        app.getSharedPreferences("local-session",0).edit().clear().commit()
    }

    @Suppress("DEPRECATION")
    private fun checkNavigation(w: Window) {
        assertEquals(Color.TRANSPARENT, w.navigationBarColor)
        assertEquals(Color.TRANSPARENT, w.navigationBarDividerColor)
        assertFalse(w.isNavigationBarContrastEnforced)
        assertFalse(WindowCompat.getInsetsController(w,w.decorView).isAppearanceLightNavigationBars)
        assertTrue(w.attributes.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS != 0)
    }

    private fun layout(view: View, bottom: Int, keyboard: Int = 0, width: Int = 360, height: Int = 800, right: Int = 0) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0,0,right,bottom))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0,0,0,keyboard))
            .build()
        @Suppress("DEPRECATION")
        val dispatched = if (Build.VERSION.SDK_INT == 29) {
            // On Android 10 AndroidX distinguishes IME from navigation via the
            // attached window's stable inset. Keep that in sync with the frame.
            val platform = android.view.WindowInsets.Builder(requireNotNull(insets.toWindowInsets()))
                .setStableInsets(android.graphics.Insets.of(0,0,right,bottom))
                .setSystemWindowInsets(android.graphics.Insets.of(0,0,right,maxOf(bottom,keyboard)))
                .build()
            val root = View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible=true }.invoke(view)
            root.javaClass.getDeclaredField("mLastWindowInsets").apply { isAccessible=true }.set(root,platform)
            WindowInsetsCompat.toWindowInsetsCompat(platform,view)
        } else insets
        assertEquals(bottom, dispatched.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom)
        ViewCompat.dispatchApplyWindowInsets(view, dispatched)
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
        view.layout(0,0,width,height)
    }

    private fun pixels(view: View, check: (Bitmap) -> Unit) {
        val image = Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(image))
            check(image)
        } finally { image.recycle() }
    }

    private fun editor(a: MainActivity) =
        (a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup).getChildAt(0) as EditorRoot

    private fun sheetHost(dialog: AlertDialog): ViewGroup {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(48))
        val win = requireNotNull(dialog.window)
        checkNavigation(win)
        if (Build.VERSION.SDK_INT >= 30) assertEquals(0,win.attributes.fitInsetsTypes)
        val host = win.decorView.findViewWithTag<ViewGroup>("film-sheet-host")
        host.getChildAt(0).apply { animate().cancel(); translationY = 0f }
        return host
    }

    private fun bottomIn(parent: ViewGroup, child: View): Int {
        val rect = Rect()
        child.getDrawingRect(rect)
        parent.offsetDescendantRectToMyCoords(child,rect)
        return rect.bottom
    }

    @Test fun editorAndBothFocusedSheetsPaintThroughNavigationWithoutMovingTargetsIntoIt() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val a = controller.get()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
            val root = editor(a)
            fun checkEditor() {
                checkNavigation(a.window)
                layout(root,24)
                assertEquals(24,root.paddingBottom)
                assertEquals(776,bottomIn(root,root.toolColumn))
                pixels(root) {
                    assertEquals(FilmroomPalette.surface,it.getPixel(180,775))
                    assertEquals(FilmroomPalette.surface,it.getPixel(180,799))
                    assertEquals(FilmroomPalette.background,it.getPixel(0,0))
                }
            }
            checkEditor()
            val language = LanguagePicker.show(a,true) {}
            val host = sheetHost(language)
            val next = language.getButton(AlertDialog.BUTTON_POSITIVE)
            for (n in listOf(24,48,48,0,24)) {
                layout(host,n)
                assertEquals(800-16-n,bottomIn(host,next))
                assertEquals(4,language.listView.childCount)
                pixels(host) { assertEquals(FilmroomPalette.surface,it.getPixel(180,799)) }
            }
            language.onBackPressed()
            assertTrue(language.isShowing)
            language.dismiss()
            MainActivity::class.java.getDeclaredMethod("importDialog").apply{isAccessible=true}.invoke(a)
            val chooser = ShadowAlertDialog.getLatestAlertDialog()
            val choices = sheetHost(chooser)
            layout(choices,24)
            val file = choices.findViewWithTag<View>("import-file")
            assertTrue(bottomIn(choices,file) <= 800-24-16)
            pixels(choices) { assertEquals(FilmroomPalette.surface,it.getPixel(180,799)) }
            chooser.cancel()
            assertFalse(chooser.isShowing)
            checkEditor()
        }
    }

    @Test @Config(sdk=[35],qualifiers="w780dp-h360dp-land-mdpi")
    fun twoPaneEditorContinuesOnlyTheToolColumn() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val root = editor(controller.get())
            layout(root,24,width=780,height=360,right=18)
            assertEquals(336,bottomIn(root,root.toolColumn))
            pixels(root) {
                assertEquals(FilmroomPalette.background,it.getPixel(32,359))
                assertEquals(FilmroomPalette.surface,it.getPixel(720,359))
                assertEquals(FilmroomPalette.surface,it.getPixel(779,300))
            }
        }
    }

    @Test
    fun changedSheetReusesSafeAreaAndKeyboardDoesNotDoubleCountNavigation() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val a = controller.get()
            val dialog = AlertDialog.Builder(a).setPositiveButton("OK",null).create()
            fun page() = dialog.presentSheet("Test", View(a).apply { minimumHeight=100 })
            val host = sheetHost(page())
            layout(host,24)
            page()
            val action = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            for (ime in listOf(0,296,296,0)) {
                layout(host,24,ime)
                assertEquals((ime-24).coerceAtLeast(0), host.paddingBottom)
                assertEquals(800-16-maxOf(24,ime),bottomIn(host,action))
            }
            dialog.dismiss()
        }
    }
}
