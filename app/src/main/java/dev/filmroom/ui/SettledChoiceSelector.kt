package dev.filmroom.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** A camera-style choice rail. Only a settled user gesture commits; layout/restoration is silent. */
class SettledChoiceSelector(context: Context, private val compact: Boolean = false) : LinearLayout(context) {
    private val ink = FilmroomPalette.ink
    private val accent = FilmroomPalette.accent
    private val rail get() = scroll.items
    private var labels = emptyList<String>()
    private var title = ""
    private var selected = 0
    private var itemWidth = 1
    private var changed: ((Int) -> Unit)? = null
    // Match the adjacent composition buttons while keeping the full rail touch area.
    private val scroll = CenteredChoiceRail(context, verticalInsetDp = if (compact) 4f else 2f)
    private val previous = arrow("‹", dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b88f02974ea0), -1)
    private val next = arrow("›", dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f8baad25a051), 1)
    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        scroll.isHorizontalScrollBarEnabled = false
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        addView(previous, LayoutParams(dp(48), dp(48)))
        addView(scroll, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(next, LayoutParams(dp(48), dp(48)))
        // Large accessibility text keeps the whole label visible; swipe and accessibility
        // actions remain available without reserving two redundant arrow columns.
        if (resources.configuration.fontScale > 1.35f) { previous.visibility = GONE; next.visibility = GONE }
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    fun bind(title: String, options: List<String>, index: Int, onChanged: (Int) -> Unit) {
        require(options.isNotEmpty())
        this.title = title
        labels = options
        selected = index.coerceIn(options.indices)
        changed = onChanged
        tag = title
        rail.removeAllViews()
        val labelSize = if (compact) 13f else 15f
        val sample = TextView(context).apply { textSize = labelSize }
        itemWidth = (options.maxOf { sample.paint.measureText(it) } + dp(if (compact) 22 else 32))
            .roundToInt().coerceAtLeast(dp(if (compact) 60 else 88))
        options.forEachIndexed { i, label ->
            rail.addView(TextView(context).apply {
                text = label; textSize = labelSize; gravity = Gravity.CENTER
                minHeight = dp(48)
                maxLines = 1; setHorizontallyScrolling(false)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                // Tapping is an alternative, never a required confirmation of a swipe.
                setOnClickListener { if (this@SettledChoiceSelector.isEnabled) commit(i) }
            }, LayoutParams(itemWidth, LayoutParams.WRAP_CONTENT))
        }
        scroll.configure(itemWidth, selected) { target ->
            selected = target
            updateAppearance()
            changed?.invoke(target)
        }
        updateAppearance()
        scroll.requestLayout()
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (!compact) return super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        // A responsive heading probes the natural width first. Budget one complete
        // option, then let the real viewport show neighbours and arrows when they fit.
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            setMeasuredDimension(itemWidth + dp(8), dp(48))
            return
        }
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val arrows = if (width >= 2 * itemWidth + dp(96) && resources.configuration.fontScale <= 1.35f) VISIBLE else GONE
        previous.visibility = arrows
        next.visibility = arrows
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }
    private fun arrow(glyph: String, description: String, delta: Int) = TextView(context).apply {
        text = glyph; textSize = 28f; gravity = Gravity.CENTER; setTextColor(ink)
        contentDescription = description; isFocusable = true
        setOnClickListener { if (this@SettledChoiceSelector.isEnabled) commit(selected + delta) }
    }
    internal fun finishPendingSelection() = scroll.finishPendingSelection()
    private fun commit(index: Int) {
        if (isEnabled && labels.isNotEmpty()) scroll.select(index)
    }
    private fun updateAppearance() {
        for (i in labels.indices) (rail.getChildAt(i) as TextView).apply {
            setTextColor(if (i == selected) accent else ink)
            isSelected = i == selected
            // The outline belongs to the stationary viewport, never to a moving label.
            background = null
        }
        contentDescription = "$title，${labels[selected]}，${selected + 1}/${labels.size}"
        previous.isEnabled = isEnabled && selected > 0
        next.isEnabled = isEnabled && selected < labels.lastIndex
        previous.alpha = if (previous.isEnabled) 1f else .3f
        next.alpha = if (next.isEnabled) 1f else .3f
    }
    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        scroll.isEnabled = enabled
        if (labels.isNotEmpty()) updateAppearance()
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isEnabled && labels.isNotEmpty()) when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { commit(selected - 1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { commit(selected + 1); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        if (labels.isNotEmpty()) info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, labels.lastIndex.toFloat(), selected.toFloat())
        if (isEnabled && labels.isNotEmpty()) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        if (isEnabled && selected > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        if (isEnabled && selected < labels.lastIndex) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
    }
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if(action==AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id){
            if(!isEnabled || labels.isEmpty() || arguments==null || !arguments.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE))return false
            val value=arguments.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,Float.NaN)
            if(!value.isFinite())return false
            commit(value.coerceIn(0f,labels.lastIndex.toFloat()).roundToInt());return true
        }
        if (isEnabled && labels.isNotEmpty()) when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { commit(selected + 1); return true }
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { commit(selected - 1); return true }
        }
        return super.performAccessibilityAction(action, arguments)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
