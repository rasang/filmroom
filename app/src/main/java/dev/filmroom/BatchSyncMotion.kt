package dev.filmroom

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.PathInterpolator
import android.widget.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import kotlin.math.abs
import kotlin.math.roundToInt

/** One window for both levels. Each native scroll view spends its initial scroll range lifting
 * the header. This works for short lists too and hands residual fling velocity to the content. */
internal class BatchSyncMotion(
    private val activity: Activity,
    private val discard: () -> Unit,
) : FrameLayout(activity) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private val dialog = object : Dialog(activity) {
        override fun cancel() {
            when {
                offset < gap / 2 -> lift(false)
                current == 1 -> discard()
                else -> dismiss()
            }
        }
    }
    private val host = FrameLayout(activity)
    private val pages = mutableListOf<Pane>()
    private var current = 0
    private var gap = 1
    private var offset = 1
    private var lifted = false
    private var touching = false
    private var headerStart: Float? = null
    private var topAtDown = 0
    private val slop = ViewConfiguration.get(activity).scaledTouchSlop
    private val ease = PathInterpolator(.22f, .72f, .15f, 1f)
    private val settle = Runnable {
        val y = pages[current].list.scrollY
        if (!touching && y in 1 until gap) {
            val slack = minOf(dp(28), (gap * .36f).roundToInt())
            lift(y > if (lifted) gap - slack else slack)
        }
    }

    private inner class Pane(
        val page: FrameLayout, val heading: View, val handle: View,
        val list: ScrollView, val body: View,
    ) {
        var saved = 0
        init {
            list.setOnScrollChangeListener { _, _, y, _, _ ->
                if (pages[current] === this) {
                    saved = (y - gap).coerceAtLeast(0)
                    place((gap - y).coerceIn(0, gap))
                    if (!touching) schedule()
                }
            }
            list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sizeBody() }
        }

        fun sizeBody() {
            if (body.paddingTop != gap) body.setPadding(0, gap, 0, 0)
            if (body.minimumHeight != list.height + gap) body.minimumHeight = list.height + gap
        }

        fun setVisible(visible: Boolean) {
            page.importantForAccessibility = if (visible) IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            page.isEnabled = visible
        }
    }

    init {
        tag = "batch-sync-sheet"
        setBackgroundColor(0xff242424.toInt())
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, out: Outline) {
                val radius = minOf(offset, dp(21))
                out.setRoundRect(0, offset, width, height + radius, radius.toFloat())
            }
        }
        clipToOutline = true
        ViewCompat.setOnApplyWindowInsetsListener(host) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            host.setPadding(bars.left, bars.top, bars.right, 0)
            setPadding(0, 0, 0, bars.bottom)
            insets
        }
        host.setOnClickListener { dialog.cancel() }
        host.addView(this, LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER_HORIZONTAL))
        isClickable = true
    }

    fun addPage(page: FrameLayout, heading: View, handle: View, list: ScrollView, body: View) {
        val pane = Pane(page, heading, handle, list, body)
        pages.add(pane)
        pane.setVisible(pages.size == 1)
        if (pages.size != 1) page.visibility = INVISIBLE
        handle.setOnClickListener { lift(offset >= gap / 2) }
        addView(page)
    }

    private fun place(top: Int) {
        offset = top
        if (top == 0 || top == gap) lifted = top == 0
        val description = activity.getString(if (top < gap / 2) R.string.batch_sync_collapse else R.string.batch_sync_expand)
        for (p in pages) {
            p.heading.translationY = top.toFloat()
            if (p.handle.contentDescription != description) p.handle.contentDescription = description
        }
        invalidateOutline()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val available = (h - paddingBottom).coerceAtLeast(1)
        val shown = minOf(dp(780).toFloat(), maxOf(available * .8f, minOf(dp(562).toFloat(), available * .89f)))
        gap = (available - shown).roundToInt().coerceAtLeast(1)
        place(if (lifted) 0 else gap)
        pages.forEachIndexed { i, p ->
            p.page.animate().cancel()
            p.page.translationX = ((i-current) * w).toFloat()
            p.page.visibility = if (current == i) VISIBLE else INVISIBLE
            p.sizeBody()
            val restore = if (lifted) gap + p.saved else 0
            p.list.doOnPreDraw { p.list.scrollTo(0, restore) }
        }
    }

    fun switchTo(index: Int) {
        if (index == current) return
        removeCallbacks(settle)
        val to = pages[index]
        current = index
        to.list.scrollTo(0, gap - offset + if (lifted) to.saved else 0)
        pages.forEachIndexed { i, p ->
            p.page.animate().cancel()
            p.page.visibility = VISIBLE
            p.setVisible(index == i)
            p.page.animate().translationX(((i - index) * width).toFloat()).setDuration(210)
                .setInterpolator(ease).withEndAction {
                    if (current != i) p.page.visibility = INVISIBLE
                }.start()
        }
    }

    private fun lift(open: Boolean) {
        removeCallbacks(settle)
        pages[current].list.smoothScrollTo(0, if (open) gap else 0)
    }
    private fun schedule() {
        removeCallbacks(settle)
        if (offset in 1 until gap) postDelayed(settle, 145)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.y < offset) return false
                touching = true
                removeCallbacks(settle)
                val p = pages[current]
                headerStart = event.y.takeIf { it <= offset + p.heading.height }
                topAtDown = p.list.scrollY
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                schedule()
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        val y = headerStart
        if (y != null && event.actionMasked == MotionEvent.ACTION_MOVE && abs(y - event.y) > slop) return true
        return super.onInterceptTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val start = headerStart
        if (start != null && event.actionMasked == MotionEvent.ACTION_MOVE) {
            val dy = (start - event.y).roundToInt()
            val initial = if (dy < 0) minOf(topAtDown, gap) else topAtDown
            pages[current].list.scrollTo(0, initial + dy)
        }
        return true
    }

    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val win = requireNotNull(dialog.window)
        win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        win.setDimAmount(.60f)
        win.setWindowAnimations(0)
        win.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        @Suppress("DEPRECATION")
        win.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR)
        win.attributes = win.attributes.apply {
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            if (Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
        }
        win.decorView.setPadding(0, 0, 0, 0)
        dialog.setContentView(host)
        dialog.setCanceledOnTouchOutside(true)
        val owner = activity.window.decorView
        val teardown = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) = dismiss()
        }
        owner.addOnAttachStateChangeListener(teardown)
        dialog.setOnDismissListener { owner.removeOnAttachStateChangeListener(teardown) }
        dialog.show()
        fun fit() = win.setLayout(if (resources.configuration.screenWidthDp >= 600) dp(560) else MATCH_PARENT, MATCH_PARENT)
        fit()
        host.addOnLayoutChangeListener { _, _, _, right, bottom, _, _, oldRight, oldBottom ->
            if (right != oldRight || bottom != oldBottom) fit()
        }
        doOnPreDraw {
            translationY = (height-offset).toFloat()
            animate().translationY(0f).setInterpolator(PathInterpolator(.2f, .85f, .35f, 1f)).setDuration(170).start()
        }
    }

    fun dismiss() = dialog.dismiss()

    override fun onDetachedFromWindow() {
        removeCallbacks(settle)
        super.onDetachedFromWindow()
    }
}
