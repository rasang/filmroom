package dev.filmroom.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.*
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import androidx.core.view.ViewCompat
import dev.filmroom.R
import kotlin.math.abs
import kotlin.math.roundToInt

private const val STORY_CARD_SCALE = .92f
private const val STORY_DIM_ALPHA = 0x8c

/** Browsing can reveal another tile, but only an explicit choice changes the selected stock. */
internal class FilmStoryOverlay(
    private val source: FilmStockCard,
    private val underneath: View,
    private val editor: View,
    stories: Map<String, FilmStory>,
    private val select: (FilmStockCard) -> Boolean,
    private val finished: () -> Unit
) : FrameLayout(source.context) {
    private val density = resources.displayMetrics.density
    private fun dp(n: Int) = (density * n).roundToInt()
    private val originalVisibility = source.visibility
    private var applyingId: String? = null
    private var landing: FilmStockCard? = null
    val isApplying get() = applyingId != null
    private val priorAccess = underneath.importantForAccessibility
    private var editorAccess: Int? = null
    private val returnFocus = underneath.findFocus()
    private val fallback = FilmPickerFallback(context)
    private val blur = FilmPickerBackdrop(underneath, fallback, uniform = true)
    private val dim = View(context).apply { setBackgroundColor((STORY_DIM_ALPHA shl 24) or 0x090907) }
    private val front = object : ImageView(context) {
        override fun onDraw(canvas: Canvas) {
            if (drawable != null) return super.onDraw(canvas)
            // Use the destination's actual button. This also covers an unavailable opening snapshot.
            val tile = landing ?: source
            if (tile.width <= 0 || tile.height <= 0) return
            val save = canvas.save()
            canvas.scale(width.toFloat() / tile.width, height.toFloat() / tile.height)
            tile.drawStoryFront(canvas)
            canvas.restoreToCount(save)
        }
    }.apply {
        scaleType = ImageView.ScaleType.FIT_XY
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    // Walk actual attached children so the archive follows brand filters and visual group order.
    private val pages = (source.parent as ViewGroup).let { deck ->
        (0 until deck.childCount).mapNotNull { i ->
            val view = deck.getChildAt(i) as? FilmStockCard ?: return@mapNotNull null
            stories[view.stockId]?.let { view to it }
        }
    }
    private var index = pages.indexOfFirst { it.first === source }
    private val printDeck = pages[index].second.isPrint
    private val motion = FilmStoryMotion(density)
    private val cards = List(if (pages.size > 1) 3 else 1) {
        FilmStoryCard(context) { choose(pages[index].first) }
    }
    private var slot = 0
    private val card get() = cards[slot]
    private fun neighbor(step: Int) = cards[(slot + step + cards.size) % cards.size]
    private fun pageIndex(step: Int) = (index + step + pages.size) % pages.size
    private val bounds = Rect()
    private val sourcePos = IntArray(2)
    private val hostPos = IntArray(2)
    val visibleCard: View get() = card
    val canPage get() = pages.size > 1
    var onOpened: (() -> Unit)? = null
    var onPageChanged: (() -> Unit)? = null
    private var started = false
    private var closing = false
    private var released = false
    private var progress = 0f
    private var pressHandoff: PressHandoff? = null
    private var anim: ValueAnimator? = null
    private val slide = PathInterpolator(.26f, .06f, .26f, 1f)
    private var offset = 0f
    private var previewing = false
    private var previewEntry: ValueAnimator? = null
    private var previewExit: ValueAnimator? = null
    private var exitAfterPage = false
    private var paging = false
    private var closeAfterPage = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downOffset = 0f
    private var fromCard = false
    private var dragging = false

    init {
        tag = "film-story-overlay"
        isFocusable = true
        isFocusableInTouchMode = true
        dim.tag = "film-story-backdrop"
        dim.contentDescription = context.getString(R.string.film_story_close)
        dim.setOnClickListener { dismiss() }
        addView(fallback, LayoutParams(-1, -1))
        addView(dim, LayoutParams(-1, -1))
        addView(front)
        val previous = if (printDeck) R.string.print_story_prev else R.string.film_story_prev
        val next = if (printDeck) R.string.print_story_next else R.string.film_story_next
        for (item in cards) {
            item.visibility = INVISIBLE
            if (pages.size > 1) {
                ViewCompat.addAccessibilityAction(item.headingView, context.getString(previous)) { _, _ ->
                    page(-1); true
                }
                ViewCompat.addAccessibilityAction(item.headingView, context.getString(next)) { _, _ ->
                    page(1); true
                }
            }
            addView(item)
        }
        bind(0)
        if (pages.size > 1) {
            bind(-1)
            bind(1)
        }
        accessibilityPaneTitle = pages[index].second.name
    }

    private fun bind(step: Int) {
        val (view, entry) = pages[pageIndex(step)]
        neighbor(step).apply {
            bind(entry, view.isSelected, source.readOnlyStory)
            importantForAccessibility = if (step == 0) IMPORTANT_FOR_ACCESSIBILITY_NO
                else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }

    /** Layout the detached card subtrees while the finger is stationary. The overlay
     * itself must not run onLayout (animation) or onAttachedToWindow (snapshot) yet. */
    fun prepare(width: Int, height: Int) {
        check(!isAttachedToWindow && !started)
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        for (item in cards) item.layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    fun preparedFor(tile: FilmStockCard, picker: View?) =
        source === tile && underneath === picker && !started && !released

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        underneath.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        requestFocus()
        // Keep only a card-sized front. Never make a second full-resolution copy of the photograph.
        source.isPressed = false
        try {
            val image = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            source.drawStoryFront(Canvas(image))
            image.prepareToDraw()
            front.setImageBitmap(image)
        } catch (_: OutOfMemoryError) {
            front.setImageDrawable(null)
        }
        source.visibility = INVISIBLE
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), MeasureSpec.getSize(h))
        fallback.measure(w, h)
        dim.measure(w, h)
        val availableW = (measuredWidth - editor.paddingLeft - editor.paddingRight).coerceAtLeast(1)
        val availableH = (measuredHeight - editor.paddingTop - editor.paddingBottom).coerceAtLeast(1)
        val wide = availableH < dp(560) && availableW >= dp(500) && availableW > availableH
        val fittedW: Int
        val fittedH: Int
        if (wide) {
            fittedW = minOf(dp(620), availableW - dp(32), ((availableH - dp(20)) * 1.5f).toInt()).coerceAtLeast(1)
            fittedH = (fittedW / 1.5f).roundToInt()
        } else {
            fittedW = minOf(dp(390), (availableW * .91f).roundToInt()).coerceAtLeast(1)
            fittedH = minOf((fittedW * 1.57f).roundToInt(), availableH - dp(48)).coerceAtLeast(1)
        }
        // Measure the smaller card so captions, controls and swipe hit areas match the visible edges.
        val cardW = (fittedW * STORY_CARD_SCALE).roundToInt().coerceAtLeast(1)
        val cardH = (fittedH * STORY_CARD_SCALE).roundToInt().coerceAtLeast(1)
        val x = editor.paddingLeft + (availableW - cardW) / 2
        val y = editor.paddingTop + (availableH - cardH) / 2
        bounds.set(x, y, x + cardW, y + cardH)
        val cw = MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY)
        val ch = MeasureSpec.makeMeasureSpec(cardH, MeasureSpec.EXACTLY)
        for (item in cards) item.measure(cw, ch)
        front.measure(cw, ch)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        fallback.layout(0, 0, width, height)
        dim.layout(0, 0, width, height)
        for (item in cards) item.layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
        front.layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
        if (!started) {
            started = true
            // Layout alone doesn't record a display list for an invisible child.
            // Include only the landing face in the first hardware traversal.
            // Let HWUI populate its layer with the frame instead of synchronously
            // asking buildLayer() for a texture that can be discarded as unused.
            if (isAttachedToWindow && isHardwareAccelerated && ValueAnimator.areAnimatorsEnabled()) {
                card.visibility = VISIBLE
                card.setLayerType(LAYER_TYPE_HARDWARE, null)
            }
            animateValue(0f, 1f, FilmStoryMotion.OPEN_MS, ::frame) {
                card.setLayerType(LAYER_TYPE_NONE, null)
                pressHandoff?.finish()
                if (onOpened != null) post { if (!closing && !released) onOpened?.invoke() }
            }
        } else if (isApplying && !released) {
            // The editor is laid out before this sibling, including any restored strip scroll.
            if (!resolveLanding()) {
                detach()
            } else if (anim == null) {
                animateValue(1f, 0f, FilmStoryMotion.PICK_MS, ::frame, ::detach)
            } else {
                frame(progress)
            }
        } else if (previewing || offset != 0f) {
            positionCards(offset)
        } else if (progress < 1f) {
            frame(progress)
        }
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        if ((child !== card && child !== front) || motion.matrix.isIdentity || (child === card && !motion.back)) {
            return super.drawChild(canvas, child, drawingTime)
        }
        val saved = canvas.save()
        canvas.concat(motion.matrix)
        val drawn = super.drawChild(canvas, child, drawingTime)
        canvas.restoreToCount(saved)
        return drawn
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        // Draw after the elevated face, outside its layer: moving the reflection
        // should never invalidate the label, text, paper grain or artwork.
        if (!motion.back || motion.sheen <= 0f || motion.sheen >= 1f) return
        val saved = canvas.save()
        canvas.concat(motion.matrix)
        canvas.translate(card.left.toFloat(), card.top.toFloat())
        card.drawSheen(canvas, motion.sheen)
        canvas.restoreToCount(saved)
    }

    /** Only the long-press lesson supplies this layer. Ordinary stories use the original flip. */
    fun continueFromPress(scale: Float, guide: View) {
        pressHandoff = PressHandoff(scale, guide)
    }

    private inner class PressHandoff(val scale: Float, val guide: View) {
        private var shrink = 1f - scale

        fun frame(p: Float, previous: Float) {
            if (closing) {
                // Back may reverse the opening before either layer has settled.
                val remaining = if (previous > 0f) p / previous else 0f
                shrink *= remaining
                guide.alpha *= remaining
            } else {
                val remaining = (1f - p / .25f).coerceAtLeast(0f)
                shrink = (1f - scale) * remaining * remaining
                // Composite the two scrims on the same clock. Account for the part of the
                // old scrim already occluded by the incoming, partially transparent dim.
                guide.alpha = (1f - motion.fog) / (1f - motion.fog * STORY_DIM_ALPHA / 255f)
            }
            if (shrink != 0f) motion.matrix.preScale(1f - shrink, 1f - shrink,
                bounds.exactCenterX(), bounds.exactCenterY())
            // The retired guide is inert. Removing it at zero alpha would request
            // another layout halfway through the turn. Detach at rest or on exit.
        }

        fun finish() {
            pressHandoff = null
            guide.alpha = 0f
            val host = guide.parent as? ViewGroup ?: return
            if (!guide.isAttachedToWindow) return
            if (released || host.isInLayout) host.post { if (guide.parent === host) host.removeView(guide) }
            else host.removeView(guide)
        }
    }

    private fun frame(p: Float) {
        val previous = progress
        progress = p
        if ((isApplying || landing != null) && landing?.isAttachedToWindow != true && !resolveLanding()) {
            detach()
            return
        }
        val tile = landing ?: source
        tile.getLocationInWindow(sourcePos)
        getLocationInWindow(hostPos)
        val dx = sourcePos[0] - hostPos[0] + tile.width * .5f - bounds.exactCenterX()
        val dy = sourcePos[1] - hostPos[1] + tile.height * .5f - bounds.exactCenterY()
        if (landing == null) motion.sample(p, bounds, dx, dy, tile.width, tile.height)
        else {
            motion.land(p, bounds, dx, dy, tile.width, tile.height)
            // A grid thumbnail can finish loading during the flip.
            if (underneath is FilmPickerOverlay && !isApplying && !motion.back) front.invalidate()
            // Hand the last pixels to the real button before removing the overlay.
            tile.visibility = if (motion.atTile) VISIBLE else INVISIBLE
        }
        pressHandoff?.frame(p, previous)
        if (card.layerType == LAYER_TYPE_HARDWARE) {
            // Keep the layer in the render tree, clear of the clipped viewport.
            // Alpha zero would let HWUI discard it before we reach 90 degrees.
            card.translationX = if (motion.back) 0f else width + dp(64).toFloat()
            card.importantForAccessibility = if (motion.back) IMPORTANT_FOR_ACCESSIBILITY_NO
                else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else {
            card.visibility = if (motion.back) VISIBLE else INVISIBLE
        }
        front.visibility = if (motion.back || motion.atTile) INVISIBLE else VISIBLE
        dim.alpha = motion.fog
        blur.setProgress(motion.fog, dp(23).toFloat(), height.toFloat())
        invalidate()
    }

    private fun animateValue(from: Float, to: Float, millis: Long, update: (Float) -> Unit, end: () -> Unit = {}) {
        anim?.cancel()
        if (from == to || !ValueAnimator.areAnimatorsEnabled()) {
            update(to)
            end()
            return
        }
        val a = ValueAnimator.ofFloat(from, to)
        anim = a
        a.duration = millis
        a.interpolator = LinearInterpolator()
        a.addUpdateListener { update(it.animatedValue as Float) }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) { if (anim === animation) anim = null }
            override fun onAnimationEnd(animation: Animator) {
                if (anim !== animation) return
                anim = null
                end()
            }
        })
        a.start()
    }

    // Use the existing adjacent pages for the guide. Outside the guide both start off screen.
    private val outside get() = maxOf(bounds.right, width - bounds.left, 1).toFloat()
    private val travel: Float get() {
        // Avoid covering the side caption in landscape or showing an entire extra card on tablets.
        return if (previewing) maxOf(bounds.width() + 14f * density, outside - 16f * density) else outside
    }

    /** Keep the preview under the finger until a real drag takes over. Null removes the guide. */
    fun previewPaging(offsetPx: Float?) {
        if (offsetPx == null) {
            if (paging) exitAfterPage = previewing else finishPreview()
        } else if (canPage && !released && !closing && progress == 1f && anim == null &&
            previewExit == null && !paging && !dragging) {
            if (!previewing) {
                previewing = true
                // One entrance per lesson, independent of the repeating hand and the
                // paging animator. A real swipe can take over from the very first frame.
                if (ValueAnimator.areAnimatorsEnabled()) {
                    previewEntry = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = 300L
                        interpolator = android.view.animation.DecelerateInterpolator()
                        addUpdateListener { positionCards(offset) }
                    }
                    previewEntry?.start()
                }
            }
            positionCards(offsetPx / travel)
        }
    }

    // Keep the fade independent of the flip/page animator: the user can immediately swipe again.
    private fun finishPreview(animate: Boolean = true) {
        if (!animate) previewExit?.end()
        if (!previewing) return
        previewEntry?.cancel()
        previewEntry = null
        previewing = false
        dragging = false
        fromCard = false
        exitAfterPage = false
        offset = 0f
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            positionCards(0f)
            return
        }
        val shift = card.translationX
        val fade = ValueAnimator.ofFloat(1f, 0f)
        previewExit = fade
        fade.duration = 180L
        for (item in cards) {
            val x = item.translationX - shift
            val alpha = item.alpha
            val target = if (item === card) 1f else 0f
            fade.addUpdateListener {
                val remaining = it.animatedValue as Float
                item.translationX = x + shift * remaining
                item.alpha = target + (alpha - target) * remaining
            }
        }
        fade.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                previewExit = null
                positionCards(0f)
            }
        })
        fade.start()
    }

    private fun takeOverFade() {
        val fade = previewExit ?: return
        val shift = card.translationX
        fade.end()
        positionCards(shift / travel)
    }

    private fun positionCards(fraction: Float) {
        offset = fraction
        val distance = travel
        // Only the neighbours move in. Taper the extra gap to zero for a swipe
        // that reaches the next page before the entrance has finished.
        val reveal = previewEntry?.animatedFraction ?: 1f
        val extra = (outside - distance) * (1f - reveal) * (1f - abs(fraction)).coerceAtLeast(0f)
        for (step in -1..1) {
            val item = neighbor(step)
            val page = fraction + step
            item.translationX = page * distance + step * extra
            val alpha = if (previewing) 1f - .32f * ((abs(page) - .25f) * 2f).coerceIn(0f, 1f) else 1f
            // Soften only the first sliver of shadow, never a page pulled into view.
            item.alpha = if (step == 0 || reveal >= .5f) alpha else
                alpha * maxOf(2f * reveal, abs(fraction) * distance / (16f * density)).coerceAtMost(1f)
            item.visibility = if (previewing || step == 0 || fraction * step < 0f) VISIBLE else INVISIBLE
        }
    }

    private fun page(step: Int) {
        if (anim != null || closing || dragging || pages.size < 2) return
        takeOverFade()
        val start = offset
        val duration = if (step == 0) 210L else (360 * (1f - abs(start))).toLong().coerceAtLeast(140)
        paging = true
        animateValue(0f, 1f, duration, { p ->
            positionCards(FilmPickerMotion.lerp(start, -step.toFloat(), slide.getInterpolation(p)))
        }) {
            if (step != 0) {
                val old = card
                old.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                index = pageIndex(step)
                slot = (slot + step + cards.size) % cards.size
                card.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                accessibilityPaneTitle = pages[index].second.name
                // Rotate the three views. The incoming card, including text layout, stays intact.
                positionCards(0f)
                old.resetStory()
                bind(step)
                // The recycled far page was off screen. Do not flash its new edge during the fade.
                neighbor(step).visibility = INVISIBLE
                finishPreview()
                // Keep the visible controls first in the view hierarchy for tag lookup and focus.
                neighbor(-1).bringToFront()
                neighbor(1).bringToFront()
                onPageChanged?.invoke()
            }
            paging = false
            if (exitAfterPage) finishPreview()
            if (closeAfterPage) dismiss()
        }
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (closing || anim != null) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                fromCard = e.x >= card.x && e.x < card.x + card.width &&
                    e.y >= card.y && e.y < card.y + card.height
                dragging = false
                // The fading edges are decorative and must not receive clicks on their own buttons.
                if (previewExit != null && !fromCard && cards.any {
                    it.isShown && e.x >= it.x && e.x < it.x + it.width && e.y >= it.y && e.y < it.y + it.height
                }) return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> fromCard = false
            MotionEvent.ACTION_MOVE -> if (fromCard && pages.size > 1) {
                val dx = e.x - downX
                if (abs(dx) > slop && abs(dx) > abs(e.y - downY) * 1.25f) {
                    takeOverFade()
                    downOffset = offset
                    dragging = true
                    followFinger(dx)
                    return true
                }
            }
        }
        return false
    }

    private fun followFinger(dx: Float) {
        // Only the distance the user moved counts towards the page threshold.
        positionCards((downOffset + dx / travel).coerceIn(-1f, 1f))
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (closing || anim != null || !dragging) return true
        val dx = e.x - downX
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> followFinger(dx)
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_DOWN -> {
                dragging = false
                val commit = e.actionMasked == MotionEvent.ACTION_UP && abs(dx) >= dp(42) &&
                    abs(dx) > abs(e.y - downY) * 1.25f
                page(if (!commit) 0 else if (dx < 0) 1 else -1)
            }
        }
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_ESCAPE -> { dismiss(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { page(-1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { page(1); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun choose(tile: FilmStockCard) {
        if (closing || released || anim != null || dragging) return
        if ((tile === source && tile.isSelected) || !tile.isEnabled || !tile.isAttachedToWindow) {
            dismiss()
            return
        }
        // Resolve the final compact layout under full blur. In grid mode the picker
        // hands its real views back now, so it cannot start a second flight later.
        finishPreview(animate = false)
        closing = true
        applyingId = tile.stockId
        source.visibility = originalVisibility
        front.setImageDrawable(null)
        if (underneath !== editor) blur.freeze(dp(23).toFloat())
        if (!select(tile) || released) {
            detach()
            return
        }
        if (underneath !== editor) {
            editorAccess = editor.importantForAccessibility
            editor.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        requestLayout()
    }

    private fun resolveLanding(): Boolean {
        val id = applyingId ?: return false
        // Selection may have rebuilt the controls. Scope the lookup because both decks have "none".
        val tile = if (printDeck) {
            editor.findViewWithTag<HorizontalScrollView>("strip:papers")?.findViewWithTag<View>(id)
        } else {
            editor.findViewWithTag<FilmPickerDragLayout>("film-selector")?.compactSource?.cards?.get(id)
        } as? FilmStockCard ?: return false
        if (!tile.isAttachedToWindow || tile.width <= 0 || tile.height <= 0) return false
        if (landing !== tile) {
            val row = tile.parent as? View ?: return false
            val scroller = row.parent as? HorizontalScrollView ?: return false
            if (tile.left < scroller.scrollX || tile.right > scroller.scrollX + scroller.width) {
                scroller.scrollTo(FilmPickerMotion.compactSelectionScroll(scroller.width, row.width,
                    tile.left, tile.width), 0)
            }
            useLanding(tile)
        }
        return true
    }

    private fun useLanding(tile: FilmStockCard) {
        landing?.visibility = VISIBLE
        landing = tile
        front.setImageDrawable(null)
        front.invalidate()
        tile.isPressed = false
        tile.visibility = INVISIBLE
        tile.jumpDrawablesToCurrentState()
    }

    // Back and scrim taps keep both the selection and the current picker mode.
    // Read the settled page, including when Back arrived halfway through a swipe.
    private fun returnToPage(tile: FilmStockCard) {
        if (!tile.isAttachedToWindow || tile.width <= 0 || tile.height <= 0) {
            detach()
            return
        }
        source.visibility = originalVisibility
        if (underneath is FilmPickerOverlay) {
            underneath.revealStoryCard(tile)
        } else {
            val scroller = tile.parent?.parent as? HorizontalScrollView
            if (scroller != null) {
                val x = maxOf(scroller.scrollX, tile.right - scroller.width).coerceAtMost(tile.left)
                scroller.scrollTo(x, 0)
            }
        }
        useLanding(tile)
        animateValue(progress, 0f, FilmStoryMotion.PICK_MS, ::frame, ::detach)
    }

    private fun detach() {
        if (released) return
        // Remove the older sibling before ViewGroup starts detaching this one by index.
        pressHandoff?.finish()
        (parent as? ViewGroup)?.removeView(this)
        release()
        finished()
    }

    fun dismiss(animated: Boolean = true) {
        if (released || closing && animated) return
        if (animated && (paging || dragging)) {
            closeAfterPage = true
            if (dragging) {
                dragging = false
                page(0)
            }
            return
        }
        finishPreview(animate = false)
        closing = true
        if (!animated || progress <= 0f) {
            detach()
            return
        }
        val current = pages[index].first
        if (current !== source) returnToPage(current)
        else animateValue(progress, 0f, (FilmStoryMotion.CLOSE_MS * progress).toLong(), ::frame, ::detach)
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    private fun release() {
        if (released) return
        released = true
        anim?.cancel()
        card.setLayerType(LAYER_TYPE_NONE, null)
        pressHandoff?.finish()
        finishPreview(animate = false)
        blur.clear()
        front.setImageDrawable(null)
        landing?.visibility = VISIBLE
        source.visibility = originalVisibility
        underneath.importantForAccessibility = priorAccess
        editorAccess?.let { editor.importantForAccessibility = it }
        if (!editor.isInTouchMode) (landing ?: returnFocus)?.requestFocus()
    }
}
