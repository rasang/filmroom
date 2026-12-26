package dev.filmroom.ui

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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

/**
 * The window must not follow content height. Some window managers resize a floating
 * window first, then animate its origin, leaving a gap underneath even with enter/exit
 * animations disabled. Only change the upper edge inside this fixed, transparent host.
 */
private class SheetHost(private val dialog: AlertDialog) : FrameLayout(dialog.context) {
    private var bars = Insets.NONE
    init {
        tag = "film-sheet-host"
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val edges = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            // The sheet paints through navigation. Only the extra height of an open
            // keyboard belongs outside it, so the two bottom insets never stack.
            val keyboard = (insets.getInsets(WindowInsetsCompat.Type.ime()).bottom - edges.bottom).coerceAtLeast(0)
            if (edges != bars || paddingBottom != keyboard) {
                resize?.cancel()
                extent = 0
                bars = edges
                setPadding(0, edges.top, 0, keyboard)
                (getChildAt(0) as? SheetColumn)?.applyEdges(edges)
            }
            insets
        }
    }

    fun fitWindow() {
        val width = if (resources.configuration.screenWidthDp > 580) context.px(560) else full
        dialog.window?.setLayout(width, full)
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        fitWindow()
    }

    private var extent = 0
    private var target = 0
    private var resize: ValueAnimator? = null

    fun replace(sheet: SheetColumn) {
        removeAllViews()
        sheet.applyEdges(bars)
        addView(sheet, LayoutParams(full, wrap, Gravity.BOTTOM))
    }

    private fun placeSheet() {
        val edge = height - paddingBottom
        getChildAt(0)?.layout(0, edge - extent, width, edge)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val sheet = getChildAt(0) ?: return
        val natural = sheet.measuredHeight
        // A new viewport (keyboard, rotation, multi-window) owns its own insets/animation.
        if (changed || extent == 0 || !ValueAnimator.areAnimatorsEnabled()) {
            resize?.cancel()
            target = natural
            extent = natural
        } else if (target != natural) {
            resize?.cancel()
            target = natural
            // Measure the real list/preview once. Interpolate its viewport, never the
            // screen position of the buttons. A quick reversal starts at the live edge.
            resize = ValueAnimator.ofInt(extent, target).apply {
                duration = 200
                interpolator = DecelerateInterpolator(1.5f)
                addUpdateListener {
                    extent = it.animatedValue as Int
                    // Never call child.layout() during the animation phase. Doing so can
                    // clear a pending requestLayout from a second tap before traversal.
                    requestLayout()
                }
                start()
            }
        }
        placeSheet()
    }

    override fun onDetachedFromWindow() {
        resize?.cancel()
        super.onDetachedFromWindow()
    }

    // A tap on the transparent part is still an outside touch for Dialog. Dispatch it
    // through the framework so non-cancelable sheets, save locks and onCancel still work.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && event.y < (getChildAt(0)?.y ?: 0f)) {
            val outside = MotionEvent.obtain(event)
            try {
                outside.action = MotionEvent.ACTION_OUTSIDE
                dialog.onTouchEvent(outside)
            } finally { outside.recycle() }
        }
        return true
    }
}

private class SheetColumn(ctx: Context, private val fraction: Float, private val fixed: Boolean) : LinearLayout(ctx) {
    lateinit var viewport: View
    var actions: View? = null
    private val visibleArea = Rect()
    private var navigationHeight = 0

    fun applyEdges(edges: Insets) {
        navigationHeight = edges.bottom
        setPadding(context.px(20) + edges.left, 0, context.px(20) + edges.right, context.px(16) + edges.bottom)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val delta = height - measuredHeight
        actions?.let { it.offsetTopAndBottom(height - paddingBottom - it.bottom) }
        if (delta < 0) {
            visibleArea.set(0, 0, viewport.width, (viewport.height + delta).coerceAtLeast(0))
            viewport.clipBounds = visibleArea
        } else viewport.clipBounds = null
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        // clipBounds affects drawing only. Do not pass taps through footer gaps to a
        // temporarily covered row while growing, or to a clipped part of the list.
        if (event.actionMasked == MotionEvent.ACTION_DOWN && height < measuredHeight &&
            event.y >= viewport.top + visibleArea.bottom) {
            val footer = actions
            if (footer == null || event.y < footer.top || event.y >= footer.bottom) return true
        }
        return super.onInterceptTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val screen = resources.configuration.screenHeightDp.let { if (it > 0) context.px(it) else resources.displayMetrics.heightPixels }
        // Extra background under the gesture indicator must not shrink the list.
        val limit = (screen * fraction).roundToInt() + navigationHeight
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
    val existing = if (isShowing) win.decorView.findViewWithTag<SheetHost>("film-sheet-host") else null
    val first = existing == null
    val host = existing ?: run {
        // Inflate the original buttons before attaching the window, without ever showing
        // the framework alert at its default size.
        create()
        win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        win.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        win.setDimAmount(.60f)
        win.setWindowAnimations(0)
        // A floating AlertDialog normally stops above the navigation area. These
        // sheets own a fixed full-height window and fit their controls themselves.
        @Suppress("DEPRECATION")
        win.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR)
        win.attributes = win.attributes.apply {
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            if (Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
        }
        win.drawBehindDarkNavigation()
        win.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        win.decorView.setPadding(0,0,0,0)
        SheetHost(dialog).also { it.fitWindow(); win.setContentView(it) }
    }
    val root = SheetColumn(c, maxHeight.coerceIn(.1f, 1f), fixedHeight).apply {
        orientation = LinearLayout.VERTICAL
        tag = "film-sheet"
        background = GradientDrawable().apply {
            val r = dp(22).toFloat()
            setColor(FilmroomPalette.surface)
            cornerRadii = floatArrayOf(r,r,r,r,0f,0f,0f,0f)
        }
        clipToOutline = true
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
    root.viewport = body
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
        val footer = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            // Consume gaps between buttons, even when a clipped row is underneath.
            setOnTouchListener { _, _ -> true }
        }
        if (actions.size == 3) footer.addView(style(actions.first()), LinearLayout.LayoutParams(full,wrap))
        val row = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL;isBaselineAligned=false }
        val final = actions.takeLast(2)
        for ((i, b) in final.withIndex()) {
            row.addView(style(b),LinearLayout.LayoutParams(0,full,1f).apply { if (i>0) marginStart=dp(10) })
        }
        footer.addView(row,LinearLayout.LayoutParams(full,wrap))
        root.actions = footer
        root.addView(footer,LinearLayout.LayoutParams(full,wrap).apply { topMargin=dp(12) })
    }
    host.replace(root)
    if (!isShowing) show()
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
