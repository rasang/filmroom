package dev.filmroom

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.*
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.*
import androidx.core.animation.doOnEnd
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.ui.FilmroomPalette as Colors
import dev.filmroom.ui.PhotoPreviewFrame
import dev.filmroom.ui.haptic
import kotlin.math.roundToInt

internal fun Context.bpDp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

internal fun Context.bpShape(color: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = bpDp(radius).toFloat()
    if (border != null) setStroke(bpDp(2), border)
}

internal fun Context.bpLabel(label: String, color: Int = Colors.ink, sp: Float = 14f) = TextView(this).apply {
    text = label
    gravity = Gravity.CENTER
    textSize = sp
    setTextColor(color)
    setSingleLine(true)
    setAutoSizeTextTypeUniformWithConfiguration(10, sp.toInt(), 1, android.util.TypedValue.COMPLEX_UNIT_SP)
}

internal fun Context.bpThumb(item: BatchPhoto, radius: Int = 7) = ImageView(this).apply {
    scaleType = ImageView.ScaleType.CENTER_CROP
    background = bpShape(Colors.raised, radius)
    clipToOutline = true
    setImageBitmap(item.thumbnail?.takeUnless { it.isRecycled })
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

private class GridGlyph(context: Context) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Colors.ink
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.5f
    }
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        for (x in listOf(-8f, 1.5f)) for (y in listOf(-8f, 1.5f)) {
            val l = width / 2f + d * x
            val t = height / 2f + d * y
            canvas.drawRoundRect(l, t, l + d * 6.5f, t + d * 6.5f, d, d, pen)
        }
    }
}

private class StripChevron(context: Context, expanded: Boolean) : View(context) {
    private val density = resources.displayMetrics.density
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Colors.ink
        style = Paint.Style.STROKE
        strokeWidth = 1.65f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val chevron = Path().apply {
        val tip = (if (expanded) 2.25f else -2.25f) * density
        moveTo(-4.5f * density, -tip)
        lineTo(0f, tip)
        lineTo(4.5f * density, -tip)
    }

    init {
        tag = "batch-fold-chevron"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val saved = canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.drawPath(chevron, pen)
        canvas.restoreToCount(saved)
    }
}

internal class BatchPreviewStrip(
    private val host: MainActivity, private val model: EditorViewModel,
    private val frame: PhotoPreviewFrame, private val info: Button, private val recipe: Button,
    private val live: Button, private val compare: Button, private val cancel: View,
    private val addPhotos: () -> Unit, private val copyParameters: (String) -> Unit
) {
    private fun dp(value: Int) = host.bpDp(value)
    private val heightDp = host.resources.configuration.screenHeightDp
    private val stripHeight = dp(when {
        heightDp < 490 -> 48
        heightDp < 670 -> 54
        else -> 64
    })
    private val thumbSize = dp(if (heightDp < 490) 42 else 50)
    private val topPadding = dp(if (heightDp < 490) 0 else 6)
    private val ease = PathInterpolator(.25f, .1f, .25f, 1f)
    private var stripAnimation: ValueAnimator? = null
    val resizing get() = stripAnimation != null
    var onResizeChanged: (() -> Unit)? = null

    private fun replaceAnimation(next: ValueAnimator?) {
        val old = stripAnimation
        if (old === next) return
        // Publish the replacement before cancel invokes the old end listener.
        stripAnimation = next
        old?.cancel()
        if (old == null || next == null) onResizeChanged?.invoke()
        next?.start()
    }
    private val strip = LinearLayout(host).apply {
        tag = "batch-strip"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    private val list = HorizontalScrollView(host).apply { isHorizontalScrollBarEnabled = false }
    private val frames = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
    private val fold = FrameLayout(host).apply { tag = "batch-fold" }
    private val add = host.bpLabel("+", Colors.ink, 24f).apply {
        tag = "batch-add"
        contentDescription = host.getString(R.string.bp_add)
        background = host.bpShape(Colors.raised, 9)
        setOnClickListener { haptic(); addPhotos() }
    }
    private val manage = GridGlyph(host).apply {
        tag = "batch-manage"
        contentDescription = host.getString(R.string.bp_manage)
        setOnClickListener { haptic(); openManagement() }
    }
    private var lastId = ""
    private var lastItems = emptyList<BatchPhoto>()
    private val thumbViews = linkedMapOf<String, FrameLayout>()
    private val leavingThumbs = linkedMapOf<String, ValueAnimator>()
    private var shown = false
    private var expanded = false
    private var management: Dialog? = null
    private var thumbnailPopup: BatchThumbnailPopup? = null
    private val managementSession by lazy { ViewModelProvider(host)[BatchManagementSession::class.java] }
    private var currentThumb: View? = null

    private fun finishLeavingThumbs() {
        val anims = leavingThumbs.values.toList()
        leavingThumbs.clear()
        for (anim in anims) anim.end()
    }

    private fun createThumbView(item: BatchPhoto): FrameLayout {
        val key = item.id
        return FrameLayout(host).apply {
            contentDescription = item.source.name
            tag = "batch-photo:" + item.id
            val radius = 5
            addView(host.bpThumb(item, radius), FrameLayout.LayoutParams(-1, -1))
            // Paint selection over the crop without moving the photo or its edit dot.
            foreground = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_selected),
                    host.bpShape(Color.TRANSPARENT, radius, Colors.accent))
                addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
            }
            addView(View(host).apply { background = host.bpShape(Colors.accent, 4) },
                FrameLayout.LayoutParams(dp(8), dp(8), Gravity.TOP or Gravity.START).apply {
                    leftMargin = dp(4); topMargin = dp(4)
                })
            setOnClickListener { haptic(); choose(key) }
            setOnLongClickListener { showThumbnailMenu(it, key) }
        }
    }

    private fun isStrictRemoval(previous: List<BatchPhoto>, current: List<BatchPhoto>): Boolean {
        if (current.isEmpty() || current.size >= previous.size) return false
        var pi = 0
        for (item in current) {
            while (pi < previous.size && previous[pi].id != item.id) pi++
            if (pi >= previous.size) return false
            pi++
        }
        return true
    }

    private fun animateThumbRemoval(id: String, view: FrameLayout) {
        view.tag = "batch-photo-leaving:$id"
        view.isEnabled = false
        view.isClickable = false
        view.isLongClickable = false
        view.isSelected = false
        view.setOnClickListener(null)
        view.setOnLongClickListener(null)
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (!ValueAnimator.areAnimatorsEnabled() || !view.isAttachedToWindow || view.width <= 0) {
            frames.removeView(view)
            return
        }
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: run {
            frames.removeView(view)
            return
        }
        val startWidth = view.width
        val startMargin = lp.marginEnd
        view.pivotX = startWidth / 2f
        view.pivotY = view.height / 2f
        var removed = false
        val anim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 220L
            interpolator = ease
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                view.alpha = f
                val s = 0.65f + 0.35f * f
                view.scaleX = s
                view.scaleY = s
                lp.width = (startWidth * f).roundToInt()
                lp.marginEnd = (startMargin * f).roundToInt()
                view.layoutParams = lp
            }
            doOnEnd {
                if (!removed) {
                    removed = true
                    leavingThumbs.remove(id)
                    frames.removeView(view)
                }
            }
        }
        leavingThumbs.remove(id)?.end()
        leavingThumbs[id] = anim
        anim.start()
    }

    init {
        strip.addView(add, LinearLayout.LayoutParams(dp(39), dp(46)).apply { marginEnd = dp(5) })
        list.addView(frames, FrameLayout.LayoutParams(-2, -1))
        strip.addView(list, LinearLayout.LayoutParams(0, -1, 1f))
        strip.addView(manage, LinearLayout.LayoutParams(dp(40), dp(48)))
        frame.addView(strip, FrameLayout.LayoutParams(-1, 0, Gravity.BOTTOM).apply {
            leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(60)
        })
        frame.strip = strip
        fold.visibility = View.GONE
        frame.addView(fold, FrameLayout.LayoutParams(dp(76), dp(48), Gravity.BOTTOM or Gravity.START).apply {
            bottomMargin = dp(8)
        })
        fold.setOnClickListener { it.haptic(); expand(!expanded) }
        list.setOnScrollChangeListener { _, _, _, _, _ -> thumbnailPopup?.dismiss() }
        frame.organizeControls = ::arrange
        list.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) center()
        }
    }

    /** Preserve original single-image positions. Fit controls into the actual preview pane. */
    private fun arrange(width: Int) {
        val twoRows = shown && width < dp(260)
        val gap = if (!shown || width >= dp(370)) dp(8) else 0
        val edge = if (!shown || width >= dp(370)) dp(12) else dp(3)
        val icon = when {
            !shown -> dp(48)
            twoRows -> ((width - 2 * edge) / 4).coerceIn(dp(24), dp(48))
            else -> ((width - 2 * edge - dp(76)) / 4).coerceIn(dp(36), dp(48))
        }
        fun slot(button: Button, margin: Int, left: Boolean) {
            val lp = button.layoutParams as FrameLayout.LayoutParams
            lp.width = icon
            if (left) lp.leftMargin = margin else lp.rightMargin = margin
            val padding = ((icon - dp(24)) / 2).coerceAtLeast(0)
            if (button.paddingLeft != padding) button.setPadding(padding, dp(10), padding, dp(10))
        }
        slot(info, edge, true)
        slot(compare, edge, false)
        slot(live, edge + icon + gap, false)
        slot(recipe, edge + (icon + gap) * 2, false)
        frame.extraBand = if (twoRows) dp(48) else 0
        if (!shown) {
            cancel.translationX = if (width < dp(280)) 0f else -dp(56).toFloat()
            cancel.translationY = if (width < dp(280)) -dp(52).toFloat() else 0f
            return
        }
        val start = if (twoRows) (width - dp(76)) / 2 else edge + icon
        val space = if (twoRows) dp(76) else width - start - edge - icon * 3 - gap * 2
        val fanWidth = space.coerceAtMost(dp(76))
        val y = if (twoRows) dp(56) else dp(8)
        (fold.layoutParams as FrameLayout.LayoutParams).apply {
            leftMargin = start; this.width = fanWidth; bottomMargin = y
        }
        val baseline = y + dp(52)
        (strip.layoutParams as FrameLayout.LayoutParams).bottomMargin = baseline
        cancel.translationX = 0f
        cancel.translationY = -(baseline + strip.layoutParams.height).toFloat()
    }

    private fun center() {
        val target = currentThumb ?: return
        list.post {
            if (target === currentThumb && expanded) list.scrollTo(target.left - (list.width - target.width) / 2, 0)
        }
    }

    fun bind(state: EditorUiState) {
        val items = model.batchPhotos
        val id = model.currentPhotoId
        val many = items.size > 1 && state.photo != null
        val changed = lastId != id || items.size != lastItems.size || items.indices.any { i ->
            val a = lastItems[i]
            val b = items[i]
            a.id != b.id || a.thumbnail !== b.thumbnail || a.edited != b.edited
        }
        val membership = items.size != lastItems.size || items.indices.any { items[it].id != lastItems[it].id }
        val focusChanged = id != lastId
        val wasShown = shown
        val structureChanged = wasShown != many || membership
        if (structureChanged || focusChanged || !model.stripExpanded || !state.editable ||
            state.compositionEditing || state.exporting) thumbnailPopup?.dismiss()
        shown = many
        val inPlaceRemoval = structureChanged && wasShown && many && expanded && model.stripExpanded &&
            isStrictRemoval(lastItems, items) && items.all { it.id in thumbViews }
        if (structureChanged || changed) {
            val previousItems = lastItems
            val removed = previousItems.size - items.size
            if (removed > 0 && items.isNotEmpty()) Toast.makeText(host,
                host.getString(R.string.bp_removed, removed), Toast.LENGTH_SHORT).show()
            lastItems = items.toList()
            lastId = id
            if (membership) management?.dismiss()
            if (structureChanged) {
                if (inPlaceRemoval) {
                    val keptIds = items.mapTo(hashSetOf()) { it.id }
                    val removedIds = previousItems.map { it.id }.filter { it !in keptIds }
                    for (removedId in removedIds) {
                        thumbViews.remove(removedId)?.let { view ->
                            if (currentThumb === view) currentThumb = null
                            animateThumbRemoval(removedId, view)
                        }
                    }
                } else {
                    finishLeavingThumbs()
                    frames.removeAllViews()
                    thumbViews.clear()
                    currentThumb = null
                    if (many) items.forEach { item ->
                        val thumb = createThumbView(item)
                        thumbViews[item.id] = thumb
                        frames.addView(thumb, LinearLayout.LayoutParams(thumbSize, thumbSize).apply { marginEnd = dp(6) })
                    }
                }
            }
            if (many) items.forEach { item ->
                val thumb = thumbViews[item.id] ?: return@forEach
                val selected = item.id == id
                if (selected) currentThumb = thumb
                thumb.isSelected = selected
                (thumb.getChildAt(0) as ImageView).setImageBitmap(item.thumbnail?.takeUnless { it.isRecycled })
                thumb.getChildAt(1).visibility = if (item.edited) View.VISIBLE else View.GONE
            }
            frame.requestLayout()
        }
        val targetExpanded = many && model.stripExpanded
        if (!inPlaceRemoval && (structureChanged || expanded != targetExpanded)) {
            expanded = targetExpanded
            replaceAnimation(null)
            resize(if (expanded) 1f else 0f)
        } else {
            expanded = targetExpanded
        }
        if (changed || structureChanged) buildFold()
        if (focusChanged || (structureChanged && !inPlaceRemoval)) center()
        val enabled = state.editable && !state.compositionEditing && !state.exporting
        fold.visibility = if (many && state.busy == null) View.VISIBLE else View.GONE
        for (v in listOf(add, manage, fold)) {
            v.isEnabled = enabled
            v.alpha = if (enabled) 1f else .38f
        }
        for (thumb in thumbViews.values) thumb.isEnabled = enabled && expanded
        if (management == null && managementSession.active && enabled) openManagement(restore = true)
    }

    private fun buildFold() {
        fold.removeAllViews()
        if (!shown) return
        fold.contentDescription = host.getString(if (expanded) R.string.bp_collapse_hint else R.string.bp_expand)
        // Reserve the same leading slot in both states. A translated label must
        // never move the arrow or squeeze the thumbnail stack.
        val row = LinearLayout(host).apply {
            gravity = Gravity.CENTER
            if (expanded) background = host.bpShape(Colors.raised, 10)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(StripChevron(host, expanded), LinearLayout.LayoutParams(dp(14), dp(16)).apply { marginEnd = dp(3) })
        }
        fold.addView(row, FrameLayout.LayoutParams(-1, dp(40), Gravity.CENTER))
        val content = LinearLayout.LayoutParams(dp(42), -1)
        if (expanded) {
            row.addView(host.bpLabel(host.getString(R.string.bp_collapse)), content)
        } else {
            val stack = FrameLayout(host)
            row.addView(stack, content)
            val i = lastItems.indexOfFirst { it.id == lastId }.coerceAtLeast(0)
            val n = lastItems.size
            for (offset in listOf(-1, 1, 0)) {
                val item = lastItems[(i + n + offset) % n]
                val size = if (offset == 0) 23 else 21
                stack.addView(host.bpThumb(item, 4).apply {
                    rotation = offset * 9f
                    translationX = offset * dp(9).toFloat()
                }, FrameLayout.LayoutParams(dp(size), dp(if (offset == 0) 27 else 21), Gravity.CENTER))
            }
        }
    }

    fun collapse() { if (shown && expanded && fold.isEnabled) expand(false) }

    private fun resize(value: Float, alpha: Float = value, padding: Float = value) {
        val params = strip.layoutParams
        val height = (stripHeight * value).roundToInt()
        if (params.height != height) {
            params.height = height
            strip.layoutParams = params
        }
        strip.visibility = if (value == 0f) View.GONE else View.VISIBLE
        val inset = (topPadding * padding).roundToInt()
        if (strip.paddingTop != inset) strip.setPadding(0, inset, 0, 0)
        strip.alpha = alpha
    }

    private fun expand(open: Boolean) {
        thumbnailPopup?.dismiss()
        if (!open) finishLeavingThumbs()
        expanded = open
        model.stripExpanded = open
        buildFold()
        val end = if (open) 1f else 0f
        for (thumb in thumbViews.values) thumb.isEnabled = open
        if (!ValueAnimator.areAnimatorsEnabled()) {
            replaceAnimation(null)
            resize(end)
        } else {
            val fromHeight = strip.layoutParams.height.toFloat() / stripHeight
            val fromOpacity = strip.alpha
            val fromPadding = strip.paddingTop.toFloat() / topPadding.coerceAtLeast(1)
            val animation = ValueAnimator.ofFloat(0f, 200f).apply {
                duration = 200L
                interpolator = LinearInterpolator()
                addUpdateListener { frame ->
                    val ms = frame.animatedValue as Float
                    fun interpolate(from: Float, duration: Float): Float {
                        if (ms >= duration) return end
                        return from + (end - from) * ease.getInterpolation(ms / duration)
                    }
                    resize(interpolate(fromHeight, 190f), interpolate(fromOpacity, 150f), interpolate(fromPadding, 200f))
                }
                doOnEnd { ended ->
                    if (stripAnimation === ended) {
                        stripAnimation = null
                        onResizeChanged?.invoke()
                    }
                }
            }
            replaceAnimation(animation)
        }
        if (open) center()
    }

    private fun choose(id: String) {
        thumbnailPopup?.dismiss()
        if (model.state.value.editable && !model.state.value.compositionEditing)
            model.selectBatchPhoto(id)
    }

    private fun showThumbnailMenu(anchor: View, id: String): Boolean {
        if (!expanded || !anchor.isEnabled || !anchor.isShown || !model.keepsBatchPhoto(id) ||
            host.isFinishing || host.isDestroyed) return false
        thumbnailPopup?.dismiss()
        model.settleBatchSelection()
        val active = model.currentPhotoId
        fun valid() = expanded && anchor.isShown && anchor.isEnabled && active == model.currentPhotoId &&
            model.keepsBatchPhoto(id) && !host.isFinishing && !host.isDestroyed
        thumbnailPopup = BatchThumbnailPopup(host, frame, anchor,
            onClosed = { thumbnailPopup = null },
            copy = { if (valid()) copyParameters(id) },
            remove = { if (valid()) model.removeBatchPhoto(id) }
        ).also { it.show() }
        return true
    }

    fun step(delta: Int) {
        val photos = model.batchPhotos
        val index = photos.indexOfFirst { it.id == model.navigationPhotoId }
        if (index < 0 || photos.size < 2) return
        val target = photos.getOrNull(index + delta)
        if (target != null) choose(target.id)
        else Toast.makeText(host, if (delta > 0) R.string.bp_last else R.string.bp_first, Toast.LENGTH_SHORT).show()
    }

    private fun openManagement(restore: Boolean = false) {
        thumbnailPopup?.dismiss()
        if (host.isFinishing || host.isDestroyed || management?.isShowing == true || !model.state.value.editable) return
        if (!restore) model.settleBatchSelection()
        val items = model.batchPhotos
        val draft = managementSession.begin(model.currentPhotoId, items.map { it.id }, restore) ?: return
        management = showBatchPreviewManagement(host, items, draft,
            clearDraft = { managementSession.clear(draft); management = null }, remove = model::removeBatchPhotos)
    }

    fun close() {
        thumbnailPopup?.dismiss()
        finishLeavingThumbs()
        replaceAnimation(null)
        management?.dismiss()
        management = null
    }
}
