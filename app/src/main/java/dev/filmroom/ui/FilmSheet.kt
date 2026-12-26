package dev.filmroom.ui

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.core.view.doOnPreDraw
import dev.filmroom.R
import kotlin.math.min
import kotlin.math.roundToInt

private const val full = ViewGroup.LayoutParams.MATCH_PARENT
private const val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
private fun Context.px(n: Int) = (resources.displayMetrics.density * n).roundToInt()
private fun View.detachSheetView() { (parent as? ViewGroup)?.removeView(this) }
internal fun sheetSurface(context: Context, color: Int, radius: Int = 13) =
    GradientDrawable().apply { setColor(color); cornerRadius = context.px(radius).toFloat() }

private class SheetColumn(ctx: Context, private val fraction: Float, private val fixed: Boolean) : LinearLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val screen = resources.configuration.screenHeightDp.let { if (it > 0) context.px(it) else resources.displayMetrics.heightPixels }
        val limit = (screen * fraction).roundToInt()
        val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
            else min(limit, MeasureSpec.getSize(heightMeasureSpec))
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available,
            if (fixed) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST))
    }
}

/** Keep the framework buttons and callbacks. Only the chrome and scrolling are shared. */
internal fun AlertDialog.presentSheet(
    title: CharSequence?, content: View, maxHeight: Float = .93f,
    headerAction: View? = null, fixedHeight: Boolean = false, headerBackdrop: android.graphics.drawable.Drawable? = null,
    leadingAction: View? = null, riseFromBottom: Boolean = false
): AlertDialog {
    val dialog = this
    val c = context
    fun dp(i: Int) = c.px(i)
    val win = requireNotNull(window)
    val first = !isShowing
    win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    win.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
    win.setDimAmount(.60f)
    // The system dialog animation and a bottom-sheet translation must not both run.
    if (first && riseFromBottom) win.setWindowAnimations(0)
    if (first) show()
    win.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
    win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    val root = SheetColumn(c, maxHeight.coerceIn(.1f, 1f), fixedHeight).apply {
        orientation = LinearLayout.VERTICAL
        tag = "film-sheet"
        background = GradientDrawable().apply {
            val r = dp(22).toFloat()
            setColor(FilmroomPalette.surface)
            cornerRadii = floatArrayOf(r,r,r,r,0f,0f,0f,0f)
        }
        clipToOutline = true
        setPadding(dp(20), 0, dp(20), dp(16))
    }
    val grip = FrameLayout(c).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(View(c).apply { background = sheetSurface(c, Color.rgb(81,81,81), 3) },
            FrameLayout.LayoutParams(dp(32), dp(4), Gravity.CENTER))
    }
    val header = if (headerBackdrop == null) root else {
        root.clipToPadding = false
        LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            tag = "film-sheet-header"
            background = headerBackdrop
            setPadding(dp(20), 0, dp(20), 0)
            root.addView(this, LinearLayout.LayoutParams(full,wrap).apply {
                leftMargin = -dp(20); rightMargin = -dp(20)
            })
        }
    }
    header.addView(grip, LinearLayout.LayoutParams(full,dp(22)))
    if (title != null) {
        val bar = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(48) }
        if (headerBackdrop != null) bar.setPadding(0, dp(14), 0, 0)
        if (leadingAction != null) {
            leadingAction.detachSheetView()
            bar.addView(leadingAction, LinearLayout.LayoutParams(dp(48),dp(48)).apply { marginStart = -dp(12) })
        }
        bar.addView(TextView(c).apply {
            text = title; textSize = 19f; setTextColor(FilmroomPalette.ink)
            typeface = Typeface.create(Typeface.DEFAULT, 650, false)
            isAccessibilityHeading = true
            tag = "film-sheet-title"
        }, LinearLayout.LayoutParams(0, wrap, 1f))
        val end = headerAction ?: ImageButton(c).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(FilmroomPalette.muted)
            contentDescription = c.getString(R.string.review_close)
            background = RippleDrawable(ColorStateList.valueOf(0x20FFFFFF), null, sheetSurface(c,Color.WHITE,24))
            setOnClickListener { haptic(); dialog.onBackPressed() }
        }
        end.detachSheetView()
        bar.addView(end, LinearLayout.LayoutParams(if (end is LinearLayout) wrap else dp(48),dp(48)))
        header.addView(bar,LinearLayout.LayoutParams(full, wrap).apply { bottomMargin=dp(8);marginEnd=-dp(8) })
    }
    content.detachSheetView()
    val scrolls = content is ScrollView || content is AbsListView || content.tag == "no-sheet-scroll"
    val body = if (scrolls) content else ScrollView(c).apply {
        isFillViewport = fixedHeight
        isVerticalScrollBarEnabled = false
        addView(content, FrameLayout.LayoutParams(full,wrap))
    }
    root.addView(body, LinearLayout.LayoutParams(full, wrap, 1f))
    val positive = getButton(AlertDialog.BUTTON_POSITIVE)
    val actions = listOfNotNull(getButton(AlertDialog.BUTTON_NEUTRAL), getButton(AlertDialog.BUTTON_NEGATIVE), positive)
        .filter { it.visibility == View.VISIBLE }
    fun style(b: Button) = b.apply {
        detachSheetView()
        val primary = this === positive
        val fill = if (primary) FilmroomPalette.accent else Color.rgb(52,52,52)
        isAllCaps = false
        textSize = 15f
        setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        minWidth = 0; minimumWidth = 0; minimumHeight = dp(48); minHeight = dp(48)
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(0x66ffffff, if(primary) FilmroomPalette.onAccent else FilmroomPalette.ink)))
        typeface = if(primary) Typeface.create(Typeface.DEFAULT, 600, false) else Typeface.DEFAULT
        backgroundTintList = null; stateListAnimator = null; elevation = 0f
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_enabled), RippleDrawable(
                ColorStateList.valueOf(0x22FFFFFF), sheetSurface(c, fill), sheetSurface(c, Color.WHITE)
            ))
            addState(intArrayOf(), sheetSurface(c, FilmroomPalette.raised))
        }
        gravity = Gravity.CENTER
        setPadding(dp(8),dp(8),dp(8),dp(8))
    }
    if (actions.isNotEmpty()) {
        val footer = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        if (actions.size == 3) footer.addView(style(actions.first()), LinearLayout.LayoutParams(full,wrap))
        val row = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL;isBaselineAligned=false }
        val final = actions.takeLast(2)
        for ((i, b) in final.withIndex()) {
            row.addView(style(b),LinearLayout.LayoutParams(0,full,1f).apply { if (i>0) marginStart=dp(10) })
        }
        footer.addView(row,LinearLayout.LayoutParams(full,wrap))
        root.addView(footer,LinearLayout.LayoutParams(full,wrap).apply { topMargin=dp(12) })
    }
    win.setContentView(root)
    win.decorView.setPadding(0,0,0,0)
    val width = if (c.resources.configuration.screenWidthDp > 580) dp(560) else full
    win.setLayout(width, wrap)
    var origin = 0f
    grip.setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { root.animate().cancel(); origin = event.rawY }
            MotionEvent.ACTION_MOVE -> root.translationY = (event.rawY-origin).coerceAtLeast(0f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.actionMasked == MotionEvent.ACTION_UP && root.translationY > min(dp(82),root.height/4)) dialog.onBackPressed()
                if (dialog.isShowing) root.animate().translationY(0f).setDuration(165).start()
            }
        }
        true
    }
    if (first && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        if (riseFromBottom) {
            root.doOnPreDraw {
                root.translationY = root.height.toFloat()
                root.animate().translationY(0f).setDuration(300).setInterpolator(DecelerateInterpolator(1.5f)).start()
            }
        } else {
            root.translationY = dp(42).toFloat()
            root.animate().translationY(0f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
        }
    }
    return this
}
