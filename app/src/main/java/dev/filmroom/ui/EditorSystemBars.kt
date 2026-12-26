package dev.filmroom.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Each window owns its navigation appearance, including a focused sheet dialog. */
@Suppress("DEPRECATION")
internal fun Window.drawBehindDarkNavigation() {
    // Installing the decor applies theme defaults, including the navigation scrim.
    val decor = decorView
    clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
    addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
    WindowCompat.setDecorFitsSystemWindows(this, false)
    navigationBarColor = Color.TRANSPARENT
    navigationBarDividerColor = Color.TRANSPARENT
    isNavigationBarContrastEnforced = false
    WindowCompat.getInsetsController(this, decor).isAppearanceLightNavigationBars = false
}

/** Paint only the continuation of the tools. Keep the safe frame intact for overlays. */
internal class EditorRoot(context: Context) : LinearLayout(context) {
    lateinit var toolColumn: View
    private val bounds = Rect()
    private val paint = Paint().apply { color = FilmroomPalette.surface }

    init {
        orientation = VERTICAL
        setBackgroundColor(FilmroomPalette.background)
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!::toolColumn.isInitialized || toolColumn.visibility != VISIBLE ||
            (paddingBottom == 0 && paddingLeft == 0 && paddingRight == 0)) return
        toolColumn.getDrawingRect(bounds)
        offsetDescendantRectToMyCoords(toolColumn, bounds)
        if (bounds.isEmpty || bounds.bottom != height - paddingBottom) return
        // A wide or foldable layout has a second column. Leave the preview side dark.
        if (bounds.left == paddingLeft) {
            if (paddingLeft > 0) canvas.drawRect(0f, bounds.top.toFloat(), bounds.left.toFloat(), bounds.bottom.toFloat(), paint)
            bounds.left = 0
        }
        if (bounds.right == width - paddingRight) {
            if (paddingRight > 0) canvas.drawRect(bounds.right.toFloat(), bounds.top.toFloat(), width.toFloat(), bounds.bottom.toFloat(), paint)
            bounds.right = width
        }
        bounds.top = bounds.bottom
        bounds.bottom = height
        canvas.drawRect(bounds, paint)
    }
}

/** Main editor only. Never hides navigation, caption controls, or the keyboard. */
object EditorSystemBars {
    fun hidesStatusBar(activity:Activity):Boolean = activity.resources.configuration.let {
        it.screenWidthDp>it.screenHeightDp && !activity.isInMultiWindowMode
    }

    fun apply(activity:Activity){
        val controller=WindowCompat.getInsetsController(activity.window,activity.window.decorView)
        controller.systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if(hidesStatusBar(activity))controller.hide(WindowInsetsCompat.Type.statusBars())
        else controller.show(WindowInsetsCompat.Type.statusBars())
    }

    fun safeInsets(insets:WindowInsetsCompat,hideStatus:Boolean):Insets {
        val always=WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.captionBar() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
        // Typed union uses max per edge: IME and navigation are not added twice.
        return insets.getInsets(always or if(hideStatus)0 else WindowInsetsCompat.Type.statusBars())
    }

    fun attach(activity:Activity,root:View){
        activity.window.drawBehindDarkNavigation()
        ViewCompat.setOnApplyWindowInsetsListener(root){view,insets->
            val safe=safeInsets(insets,hidesStatusBar(activity))
            if(view.paddingLeft!=safe.left || view.paddingTop!=safe.top || view.paddingRight!=safe.right || view.paddingBottom!=safe.bottom)
                view.setPadding(safe.left,safe.top,safe.right,safe.bottom)
            // Do not re-hide here: swipe-revealed transient bars must remain usable.
            insets
        }
        ViewCompat.requestApplyInsets(root)
        apply(activity)
    }
}
