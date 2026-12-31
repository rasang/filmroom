package dev.filmroom

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.filmroom.ui.drawBehindDarkNavigation
import kotlin.math.abs
import kotlin.math.roundToInt

/** Lift is a fraction of the available travel; the two content offsets are independent dp. */
internal class BatchSyncPosition {
    var page = 0
    var lift = 0f
    val scrollDp = FloatArray(2)
}

/** One window for both levels. Each native scroll view spends its initial scroll range lifting
 * the header. This works for short lists too and hands residual fling velocity to the content. */
internal class BatchSyncMotion(
    private val activity: Activity,
    private val position: BatchSyncPosition,
    private val closeSession: () -> Unit,
    private val discard: () -> Unit,
) : FrameLayout(activity) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private var closingForResize = false
    private var disposed = false
    private val dialog = object : Dialog(activity) {
        override fun dismiss() {
            if (!disposed) {
                disposed = true
                if (!closingForResize) closeSession()
            }
            super.dismiss()
        }
        override fun cancel() {
            when {
                offset < gap / 2 -> lift(false)
                current == 1 -> discard()
                else -> dismiss()
            }
        }
    }
    private val host = FrameLayout(activity)
    private var transitioning = false
    private val pages = mutableListOf<Pane>()
    private var current = position.page
    private var gap = 1
    private var offset = 1
    private var pageWidth = 0
    private var pageHeight = 0
    // In the resting sheet the round top starts below the status bar. As it lifts,
    // extend just the background behind that bar, keeping the header in the safe area.
    private val sheetTop get() = offset + (paddingTop * (offset.toFloat() / gap)).roundToInt()
    private var lifted = position.lift >= .5f
    private var touching = false
    private var headerStart: Float? = null
    private var topAtDown = 0
    private val slop = ViewConfiguration.get(activity).scaledTouchSlop
    private val ease = PathInterpolator(.22f, .72f, .15f, 1f)
    private var liftAnimator: ValueAnimator? = null
    private val settle = Runnable {
        val y = pages[current].list.scrollY
        if (!touching && y in 1 until gap) {
            val slack = minOf(dp(28), (gap * .36f).roundToInt())
            lift(y > if (lifted) gap - slack else slack)
        }
    }

    private inner class Pane(
        val index: Int, val page: FrameLayout, val heading: View, val handle: View,
        val list: ScrollView, val body: View,
    ) {
        var saved = (position.scrollDp[index] * resources.displayMetrics.density).roundToInt()
        private var restoringLayout = false
        private var layoutRevision = 0

        fun restoreScroll(target: Int) {
            restoringLayout = true
            val revision = ++layoutRevision
            fun finish() {
                if (disposed || layoutRevision != revision) return
                restoringLayout = false
                list.scrollTo(0, target)
                if (index == current) {
                    saved = (list.scrollY - gap).coerceAtLeast(0)
                    position.scrollDp[index] = saved / resources.displayMetrics.density
                    place((gap - list.scrollY).coerceIn(0, gap))
                    schedule()
                }
            }
            list.doOnPreDraw {
                if (body.height < list.height + gap) {
                    // The first layout supplies the viewport height for short lists. Ask for
                    // another measure outside that pass so the full travel is scrollable.
                    body.doOnNextLayout { finish() }
                    body.requestLayout()
                } else finish()
            }
        }
        init {
            list.setOnScrollChangeListener { _, _, y, _, _ ->
                if (!disposed && !restoringLayout && current == index) {
                    saved = (y - gap).coerceAtLeast(0)
                    position.scrollDp[index] = saved / resources.displayMetrics.density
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
                val top = sheetTop
                val radius = minOf(top, dp(21))
                out.setRoundRect(0, top, width, height + radius, radius.toFloat())
            }
        }
        clipToOutline = true
        ViewCompat.setOnApplyWindowInsetsListener(host) { _, insets ->
            // Inset the content, not the painted sheet. A docked IME and the navigation
            // area overlap; use the maximum inset on each edge rather than adding them.
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            setPadding(bars.left, bars.top, bars.right, bars.bottom)
            invalidateOutline()
            insets
        }
        host.setOnClickListener { dialog.cancel() }
        host.addView(this, LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER_HORIZONTAL))
        isClickable = true
    }

    fun addPage(page: FrameLayout, heading: View, handle: View, list: ScrollView, body: View) {
        val index = pages.size
        val pane = Pane(index, page, heading, handle, list, body)
        pages.add(pane)
        pane.setVisible(index == current)
        if (index != current) page.visibility = INVISIBLE
        handle.setOnClickListener { lift(offset >= gap / 2) }
        addView(page)
    }

    private fun place(top: Int) {
        offset = top
        position.lift = 1f - top.toFloat() / gap
        if (top == 0 || top == gap) lifted = top == 0
        val description = activity.getString(if (top < gap / 2) R.string.batch_sync_collapse else R.string.batch_sync_expand)
        for (p in pages) {
            p.heading.translationY = top.toFloat()
            if (p.handle.contentDescription != description) p.handle.contentDescription = description
        }
        invalidateOutline()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        // Navigation mode or taskbar changes can resize the content without resizing the window.
        val w = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val h = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        if (w != pageWidth || h != pageHeight) {
            pageWidth = w
            pageHeight = h
            resizePages(w, h)
        }
        super.onLayout(changed, l, t, r, b)
    }

    private fun resizePages(w: Int, available: Int) {
        stopLift()
        transitioning = false
        val shown = minOf(dp(780).toFloat(), maxOf(available * .8f, minOf(dp(562).toFloat(), available * .89f)))
        gap = (available - shown).roundToInt().coerceAtLeast(1)
        place(((1f - position.lift) * gap).roundToInt().coerceIn(0, gap))
        pages.forEachIndexed { i, p ->
            p.page.animate().cancel()
            p.page.translationX = ((i-current) * w).toFloat()
            p.page.visibility = if (current == i) VISIBLE else INVISIBLE
            p.sizeBody()
            p.restoreScroll(gap - offset + if (offset == 0) p.saved else 0)
        }
    }

    fun switchTo(index: Int) {
        if (index == current) return
        stopLift()
        val to = pages[index]
        transitioning = true
        current = index
        position.page = index
        to.list.scrollTo(0, gap - offset + if (lifted) to.saved else 0)
        pages.forEachIndexed { i, p ->
            p.page.animate().cancel()
            p.page.visibility = VISIBLE
            p.setVisible(index == i)
            p.page.animate().translationX(((i - index) * pageWidth).toFloat()).setDuration(210)
                .setInterpolator(ease).withEndAction {
                    if (current != i) p.page.visibility = INVISIBLE else transitioning = false
                }.start()
        }
    }

    private fun stopLift() {
        removeCallbacks(settle)
        val previous = liftAnimator
        liftAnimator = null
        previous?.cancel()
    }

    private fun lift(open: Boolean) {
        stopLift()
        val list = pages[current].list
        val target = if (open) gap else 0
        if (list.scrollY == target || !ValueAnimator.areAnimatorsEnabled()) {
            list.scrollTo(0, target)
            return
        }
        // Drive the actual scroll position on each frame. ScrollView.smoothScrollTo
        // otherwise relies on draw-time computeScroll, which may never run.
        val animator = ValueAnimator.ofInt(list.scrollY, target)
        liftAnimator = animator
        animator.duration = 210L
        animator.interpolator = ease
        animator.addUpdateListener { list.scrollTo(0, it.animatedValue as Int) }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (liftAnimator !== animation) return
                list.scrollTo(0, target)
                liftAnimator = null
            }
        })
        animator.start()
    }
    private fun schedule() {
        removeCallbacks(settle)
        if (liftAnimator == null && offset in 1 until gap) postDelayed(settle, 145)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (transitioning && event.actionMasked == MotionEvent.ACTION_DOWN) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.y < sheetTop) return false
                touching = true
                stopLift()
                val p = pages[current]
                headerStart = event.y.takeIf { it <= paddingTop + offset + p.heading.height }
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

    @Suppress("DEPRECATION")
    fun show(restoring: Boolean) {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val win = requireNotNull(dialog.window)
        win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        win.setDimAmount(.60f)
        win.setWindowAnimations(0)
        win.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        win.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR)
        win.attributes = win.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            if (Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
        }
        // This full-height dialog owns its own bar appearance, independent of the editor.
        win.drawBehindDarkNavigation()
        win.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
        win.statusBarColor = Color.TRANSPARENT
        win.isStatusBarContrastEnforced = false
        WindowCompat.getInsetsController(win, win.decorView).isAppearanceLightStatusBars = false
        win.decorView.setPadding(0, 0, 0, 0)
        dialog.setContentView(host)
        dialog.setCanceledOnTouchOutside(true)
        val owner = activity.window.decorView
        fun detachOwner() {
            closingForResize = activity.isChangingConfigurations
            dismiss()
        }
        val teardown = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) = detachOwner()
        }
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = detachOwner()
        }
        lifecycle?.addObserver(observer)
        owner.addOnAttachStateChangeListener(teardown)
        dialog.setOnDismissListener {
            lifecycle?.removeObserver(observer)
            owner.removeOnAttachStateChangeListener(teardown)
        }
        fun fit() = win.setLayout(if (resources.configuration.screenWidthDp >= 600) dp(560) else MATCH_PARENT, MATCH_PARENT)
        fit()
        dialog.show()
        ViewCompat.requestApplyInsets(host)
        host.addOnLayoutChangeListener { _, _, _, right, bottom, _, _, oldRight, oldBottom ->
            if (right != oldRight || bottom != oldBottom) fit()
        }
        if (!restoring) doOnPreDraw {
            translationY = dp(24).toFloat()
            alpha = .6f
            animate().translationY(0f).alpha(1f).setInterpolator(PathInterpolator(.2f, .85f, .35f, 1f))
                .setDuration(170).start()
        }
    }

    fun dismiss() = dialog.dismiss()

    override fun onDetachedFromWindow() {
        stopLift()
        super.onDetachedFromWindow()
    }
}
