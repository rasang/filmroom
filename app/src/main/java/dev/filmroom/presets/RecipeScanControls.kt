package dev.filmroom.presets

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ImageSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.Insets
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.haptic
import dev.filmroom.ui.sheetSurface

private const val FULL = -1
private const val WRAP = -2

private fun View.surface(fill: Int, radius: Int, outline: Int = Color.TRANSPARENT): RippleDrawable {
    val shape = sheetSurface(context, fill, radius)
    if (outline != Color.TRANSPARENT) shape.setStroke(recipeDp(1), outline)
    return RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape, sheetSurface(context, Color.WHITE, radius))
}

// An inline icon stays next to its label, even when the sheet button fills a wide row.
private fun TextView.iconLabel(label: Int, res: Int, size: Int, color: Int) {
    val caption = L10n.text(label)
    val icon = requireNotNull(context.getDrawable(res)).mutate().apply {
        setBounds(0, 0, recipeDp(size), recipeDp(size))
        setTint(color)
    }
    contentDescription = caption
    text = SpannableString("\uFFFC\u2002$caption").apply {
        setSpan(ImageSpan(icon, ImageSpan.ALIGN_CENTER), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

private fun Context.action(label: Int, viewTag: String, click: () -> Unit) = Button(this).apply {
    tag = viewTag
    isAllCaps = false
    text = L10n.text(label)
    textSize = 15f
    setTextColor(Color.WHITE)
    gravity = Gravity.CENTER
    minWidth = 0
    minimumWidth = 0
    minHeight = recipeDp(48)
    minimumHeight = recipeDp(48)
    setSingleLine(false)
    maxLines = Int.MAX_VALUE
    ellipsize = null
    setOnClickListener { it.haptic(); click() }
}

/** All coordinates (including ZXing's framingRect) are in the full camera viewport.
 * Only the controls are inset. Reserve retry space before scanning to keep the crop stable. */
internal class RecipeScanControls(
    context: Context,
    hasFlash: Boolean,
    close: () -> Unit,
    pick: () -> Unit,
    toggle: () -> Unit,
    rescan: () -> Unit
) : FrameLayout(context) {
    private val overlay = RecipeScanOverlay(context)
    private val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val torch = tool(R.drawable.ic_scan_flash_off, R.string.recipe_scan_light_on, toggle).apply {
        tag = "recipe-camera-torch"
        if (!hasFlash) visibility = INVISIBLE
    }
    private val status = TextView(context).apply {
        tag = "recipe-camera-status"
        gravity = Gravity.CENTER
        textSize = 15f
        setTextColor(Color.WHITE)
        setShadowLayer(recipeDp(4).toFloat(), 0f, recipeDp(1).toFloat(), 0xb3000000.toInt())
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val retry = context.action(R.string.recipe_scan_retry, "recipe-camera-retry", rescan).apply {
        background = surface(0x88151515.toInt(), 26, 0x55ffffff)
        setPadding(recipeDp(20), recipeDp(6), recipeDp(20), recipeDp(6))
        iconLabel(R.string.recipe_scan_retry, R.drawable.ic_scan_retry, 17, Color.WHITE)
        visibility = INVISIBLE
    }
    private val guide = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(status, LinearLayout.LayoutParams(WRAP, WRAP))
        addView(retry, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = recipeDp(12) })
    }
    private val album = context.action(R.string.preset_qr_album, "recipe-camera-album", pick).apply {
        background = surface(0xb32a2927.toInt(), 36, 0x44ffffff)
        textSize = 16f
        minimumHeight = recipeDp(56)
        minimumWidth = recipeDp(172)
        setPadding(recipeDp(28), recipeDp(9), recipeDp(28), recipeDp(9))
        iconLabel(R.string.preset_qr_album, R.drawable.ic_gallery, 23, Color.WHITE)
    }
    private var sideLayout = false
    private var columnLeft = 0
    private var albumTop = 0
    private val actualFrame = Rect()
    private val bounds = Rect()
    private var bars = Insets.NONE

    init {
        val dismiss = tool(R.drawable.ic_close, R.string.review_close, close).apply { tag = "recipe-camera-close" }
        val title = TextView(context).apply {
            text = L10n.text(R.string.recipe_scan_title)
            textSize = 18f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
        }
        header.addView(dismiss, recipeDp(48), recipeDp(48))
        header.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        header.addView(torch, recipeDp(48), recipeDp(48))
        addView(overlay, FULL, FULL)
        addView(header, FULL, WRAP)
        addView(guide, FULL, WRAP)
        addView(album, WRAP, WRAP)
        render(null, false, false)
    }

    private fun tool(icon: Int, label: Int, click: () -> Unit) = ImageButton(context).apply {
        contentDescription = L10n.text(label)
        background = InsetDrawable(surface(0x70141414, 24, 0x26ffffff), recipeDp(2))
        setImageResource(icon)
        setPadding(0, 0, 0, 0)
        scaleType = ImageView.ScaleType.CENTER
        setOnClickListener { it.haptic(); click() }
    }

    fun updateInsets(value: Insets) {
        if (bars == value) return
        bars = value
        requestLayout()
    }

    fun showFrame(value: Rect?) {
        if (value == null) actualFrame.setEmpty() else actualFrame.set(value)
        requestLayout()
    }

    fun setTorch(on: Boolean) {
        torch.setImageResource(if (on) R.drawable.ic_scan_flash_on else R.drawable.ic_scan_flash_off)
        torch.contentDescription = L10n.text(if (on) R.string.recipe_scan_light_off else R.string.recipe_scan_light_on)
        torch.imageTintList = ColorStateList.valueOf(if (on) FilmroomPalette.onAccent else Color.WHITE)
        torch.background = InsetDrawable(
            if (on) surface(FilmroomPalette.accent, 24) else surface(0x70141414, 24, 0x26ffffff), recipeDp(2))
    }

    fun render(error: Int?, working: Boolean, picking: Boolean) {
        val message = if (working) R.string.preset_qr_working else error ?: R.string.recipe_scan_hint
        if (error != null && !working) {
            status.iconLabel(message, R.drawable.ic_info, 20, FilmroomPalette.accent)
        } else {
            status.contentDescription = null
            status.text = L10n.text(message)
        }
        retry.visibility = if (error != null && !working) VISIBLE else INVISIBLE
        retry.isEnabled = !working && !picking
        album.isEnabled = !working && !picking
        album.alpha = if (album.isEnabled) 1f else .55f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        overlay.measure(widthMeasureSpec, heightMeasureSpec)
        val safeWidth = w - bars.left - bars.right
        val safeHeight = h - bars.top - bars.bottom
        val compact = safeHeight < recipeDp(690)
        sideLayout = safeWidth > safeHeight && safeWidth >= recipeDp(480) && safeHeight < recipeDp(480)
        columnLeft = bars.left + if (sideLayout) safeWidth / 2 else 0
        val available = (w - bars.right - columnLeft - recipeDp(32)).coerceAtLeast(1)
        val fixed = MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY)
        val wrap = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        header.measure(fixed, wrap)
        guide.measure(fixed, wrap)
        album.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST), wrap)
        albumTop = h - bars.bottom - recipeDp(if (compact) 12 else 40) - album.measuredHeight
        if (sideLayout) {
            bounds.set(bars.left, bars.top, columnLeft, h - bars.bottom)
        } else {
            val top = bars.top + recipeDp(8) + header.measuredHeight + recipeDp(12)
            val bottom = albumTop - guide.measuredHeight - recipeDp(32)
            // At extreme font/window sizes the error controls may overlay the paused preview.
            bounds.set(bars.left, top, w - bars.right, maxOf(bottom, minOf(albumTop, top + safeHeight / 3)))
        }
    }

    /** Move the decoder crop before shrinking it. Never extend beyond the visible camera image. */
    fun fitFrame(default: Rect, container: Rect, surface: Rect): Rect {
        val area = Rect(container)
        if (!area.intersect(surface) || !area.intersect(bounds)) return default
        val side = minOf(default.width(), default.height(), area.width(), area.height())
        val cx = if (sideLayout) area.centerX() else default.centerX()
        val left = (cx - side / 2).coerceIn(area.left, area.right - side)
        val top = (default.centerY() - side / 2).coerceIn(area.top, area.bottom - side)
        return Rect(left, top, left + side, top + side)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        fun place(view: View, top: Int) {
            val left = (width + columnLeft - bars.right - view.measuredWidth) / 2
            view.layout(left, top, left + view.measuredWidth, top + view.measuredHeight)
        }
        overlay.layout(0, 0, width, height)
        place(header, bars.top + recipeDp(8))
        place(album, albumTop)
        val frame = if (!actualFrame.isEmpty) actualFrame else {
            val side = (minOf(width, height) * .8f).toInt()
            val x = (width - side) / 2
            val y = (height - side) / 2
            val viewport = Rect(0, 0, width, height)
            fitFrame(Rect(x, y, x + side, y + side), viewport, viewport)
        }
        overlay.setFrame(frame)
        val target = if (sideLayout) (header.bottom + album.top - guide.measuredHeight) / 2
            else frame.bottom + recipeDp(24)
        place(guide, minOf(target, album.top - guide.measuredHeight - recipeDp(8)))
    }
}

/** Keep the picker usable when permission is denied or the camera cannot open. */
internal class RecipeCameraSheet(context: Context, close: () -> Unit, pick: () -> Unit) : ScrollView(context) {
    private val status = TextView(context).apply {
        tag = "recipe-camera-status"
        textSize = 19f
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(FilmroomPalette.ink)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val hint = TextView(context).apply {
        setTextColor(FilmroomPalette.muted)
        textSize = 14f
        setPadding(0, recipeDp(3), 0, 0)
    }
    private val album = context.action(R.string.preset_qr_album, "recipe-camera-album", pick).apply {
        background = surface(FilmroomPalette.accent, 13)
        setTextColor(FilmroomPalette.onAccent)
        setPadding(recipeDp(12), recipeDp(9), recipeDp(12), recipeDp(9))
    }
    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        tag = "recipe-camera-sheet"
        background = GradientDrawable().apply {
            setColor(FilmroomPalette.surface)
            val radius = recipeDp(22).toFloat()
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        }
        val badge = ImageView(context).apply {
            background = sheetSurface(context, 0x17e5a35d, 16)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(R.drawable.ic_scan_camera_off)
            imageTintList = ColorStateList.valueOf(FilmroomPalette.accent)
        }
        val lead = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, recipeDp(26), 0, recipeDp(30))
            addView(badge, recipeDp(51), recipeDp(51))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(status)
                addView(hint)
            }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = recipeDp(16) })
        }
        val buttons = LinearLayout(context).apply {
            isBaselineAligned = false
            val cancel = context.action(R.string.saved_preset_cancel, "recipe-camera-close", close).apply {
                background = surface(0xff343434.toInt(), 13)
                setPadding(recipeDp(6), recipeDp(9), recipeDp(6), recipeDp(9))
            }
            addView(cancel, LinearLayout.LayoutParams(0, FULL, 1f))
            addView(album, LinearLayout.LayoutParams(0, FULL, 1.7f).apply { marginStart = recipeDp(10) })
        }
        body.addView(View(context).apply { background = sheetSurface(context, 0xff515151.toInt(), 3) },
            LinearLayout.LayoutParams(recipeDp(32), recipeDp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        body.addView(lead, FULL, WRAP)
        body.addView(buttons, FULL, WRAP)
        addView(body, FULL, WRAP)
    }

    fun updateInsets(bars: Insets) {
        val params = layoutParams as? FrameLayout.LayoutParams
        if (params != null && params.topMargin != bars.top) {
            params.topMargin = bars.top
            layoutParams = params
        }
        body.setPadding(recipeDp(20) + bars.left, recipeDp(9), recipeDp(20) + bars.right, recipeDp(16) + bars.bottom)
    }

    fun render(error: Int?, working: Boolean, picking: Boolean) {
        status.text = L10n.text(if (working) R.string.preset_qr_working else error ?: R.string.recipe_camera_off)
        hint.visibility = if (error == R.string.recipe_scan_incompatible) GONE else VISIBLE
        hint.text = L10n.text(if (error == null || working) R.string.recipe_scan_album_hint else R.string.recipe_scan_bad_image)
        val label = if (error == null) R.string.preset_qr_album else R.string.recipe_scan_choose_again
        album.iconLabel(label, R.drawable.ic_gallery, 20, FilmroomPalette.onAccent)
        album.isEnabled = !working && !picking
    }
}
