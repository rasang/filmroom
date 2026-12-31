package dev.filmroom

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.haptic

/** A transparent editor overlay keeps the thumbnail and its menu in the same window coordinates. */
internal class BatchThumbnailPopup(
    private val host: MainActivity,
    private val pane: View,
    private val anchor: View,
    private val onClosed: () -> Unit,
    copy: () -> Unit,
    remove: () -> Unit,
) : FrameLayout(host) {
    private fun dp(value: Int) = host.bpDp(value)
    private val surface = Color.rgb(52, 52, 52)
    private val tint = Color.rgb(255, 165, 149)
    private val arrow = View(host).apply {
        background = host.bpShape(surface, 2)
        rotation = 45f
    }
    private val back = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = dismiss()
    }
    private fun action(delete: Boolean, click: () -> Unit) = TextView(host).apply {
        tag = if (delete) "batch-thumbnail-delete" else "batch-thumbnail-copy"
        val label = host.getString(if (delete) R.string.bp_group_only else R.string.batch_copy_to)
        text = label
        contentDescription = "$label · ${anchor.contentDescription}"
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val color = if (delete) tint else FilmroomPalette.ink
        setTextColor(color)
        val icon = if (delete) HistoryActionIcon(color, false)
            else checkNotNull(host.getDrawable(R.drawable.ic_batch_sync)).mutate().apply { setTint(color) }
        icon.setBounds(0, 0, dp(18), dp(18))
        setCompoundDrawablesRelative(icon, null, null, null)
        compoundDrawablePadding = dp(6)
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        includeFontPadding = false
        isFocusable = true
        background = RippleDrawable(ColorStateList.valueOf(0x22ffffff), null, host.bpShape(Color.WHITE, 12))
        setOnClickListener {
            if (this@BatchThumbnailPopup.parent == null) return@setOnClickListener
            haptic()
            dismiss()
            click()
        }
    }

    private val copyAction = action(false, copy)
    private val deleteAction = action(true, remove)
    private val divider = View(host).apply { setBackgroundColor(0x33ffffff) }
    private val button = LinearLayout(host).apply {
        gravity = Gravity.CENTER
        background = host.bpShape(surface, 13)
        addView(copyAction, LinearLayout.LayoutParams(-2, -2))
        addView(divider, LinearLayout.LayoutParams(dp(1), dp(18)))
        addView(deleteAction, LinearLayout.LayoutParams(-2, -2))
    }

    init {
        tag = "batch-thumbnail-popup"
        setOnClickListener { dismiss() }
        addView(arrow, LayoutParams(dp(12), dp(12)))
        addView(button, LayoutParams(-2, -2))
    }

    fun show() {
        host.addContentView(this, LayoutParams(-1, -1))
        host.onBackPressedDispatcher.addCallback(back)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Use the preview column even when the editor has a separate parameter pane.
        val limit = (minOf(pane.width, MeasureSpec.getSize(widthMeasureSpec)) - dp(16)).coerceAtLeast(1)
        fun naturalWidth(label: TextView) = android.text.Layout.getDesiredWidth(label.text, label.paint) +
            label.compoundPaddingLeft + label.compoundPaddingRight
        val stacked = naturalWidth(copyAction) + dp(2) + naturalWidth(deleteAction) > limit
        val axis = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (button.orientation != axis) {
            button.orientation = axis
            (divider.layoutParams as LinearLayout.LayoutParams).apply {
                width = if (stacked) -1 else dp(1)
                height = if (stacked) dp(1) else dp(18)
                leftMargin = if (stacked) dp(12) else 0
                rightMargin = leftMargin
            }
            for (action in listOf(copyAction, deleteAction)) {
                action.layoutParams.width = if (stacked) -1 else -2
                action.gravity = if (stacked) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (button.measuredWidth > limit) button.measure(MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.AT_MOST))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val target = Rect()
        val area = Rect()
        if (!anchor.getGlobalVisibleRect(target) || !pane.getGlobalVisibleRect(area)) {
            post { dismiss() }
            return
        }
        val origin = IntArray(2)
        getLocationInWindow(origin)
        area.offset(-origin[0], -origin[1])
        target.offset(-origin[0], -origin[1])
        val w = button.measuredWidth
        val h = button.measuredHeight
        val start = area.left + dp(8)
        val x = (target.centerX() - w / 2).coerceIn(start, maxOf(start, area.right - dp(8) - w))
        val above = target.top - dp(12) - h
        val below = above < area.top && target.bottom + dp(12) + h <= area.bottom
        val y = if (below) target.bottom + dp(12) else maxOf(0, above)
        button.layout(x, y, x + w, y + h)
        val inset = minOf(w / 2, dp(16))
        val tip = target.centerX().coerceIn(x + inset, x + w - inset)
        val ax = tip - arrow.measuredWidth / 2
        val ay = (if (below) y else y + h) - arrow.measuredHeight / 2
        arrow.layout(ax, ay, ax + arrow.measuredWidth, ay + arrow.measuredHeight)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) dismiss()
    }

    fun dismiss() {
        val container = parent as? ViewGroup ?: return
        back.remove()
        onClosed()
        container.removeView(this)
    }
}
