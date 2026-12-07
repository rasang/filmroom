package dev.filmroom.ui

import android.animation.AnimatorSet
import android.animation.Keyframe
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.doOnPreDraw
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.FilmCatalogFilter.Category
import kotlin.math.roundToInt

/** A modal catalogue over the editor. Browsing only changes the displayed stock list. */
internal class FilmRollPicker(
    context: Context,
    private val stocks: List<FilmPickerStock>,
    private val selectedId: String,
    private val anchor: FilmStockChip,
    private val onPick: (String, View) -> Boolean,
    private val onClose: () -> Unit,
) : LinearLayout(context) {
    private data class Card(
        val stock: FilmPickerStock,
        val row: LinearLayout,
        val view: LinearLayout,
        val art: FrameLayout,
        val figure: ImageView,
        val copy: LinearLayout,
        val title: TextView,
        val check: ImageView,
        var entrance: AnimatorSet? = null,
    )

    private val language = L10n.language(context)
    private val ease = PathInterpolator(.2f, .8f, .2f, 1f)
    private val rollEase = PathInterpolator(.2f, .72f, .22f, 1f)
    private val motionEnabled get() = ValueAnimator.areAnimatorsEnabled()
    private val filters = LinearLayout(context)
    private val grid = LinearLayout(context).apply {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(dp(16), dp(14), dp(16), dp(30))
    }
    private val scroll = ScrollView(context).apply {
        tag = "film-picker-scroll"
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(grid, FrameLayout.LayoutParams(-1, -2))
    }
    private val cards = mutableListOf<Card>()
    private var category = Category.ALL
    private var layoutVersion = 0
    private var hasDrawnCards = false
    private var opening = motionEnabled
    private var closing = false
    private var flight: TextView? = null

    init {
        tag = "film-roll-picker"
        orientation = VERTICAL
        setBackgroundColor(FilmroomPalette.background)
        isClickable = true
        isFocusableInTouchMode = true
        accessibilityPaneTitle = context.getString(R.string.film_picker_title)

        val heading = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(16), 0)
        }
        val back = ImageButton(context).apply {
            setImageResource(R.drawable.ic_back)
            setColorFilter(FilmroomPalette.ink)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ripple()
            contentDescription = context.getString(R.string.film_picker_back)
            setOnClickListener { haptic(); dismiss() }
        }
        heading.addView(back, LayoutParams(dp(48), dp(48)))
        heading.addView(text(context.getString(R.string.film_picker_title), 23f, FilmroomPalette.ink).apply {
            typeface = Typeface.DEFAULT_BOLD
            isAccessibilityHeading = true
        }, LayoutParams(-1, -2).apply { marginStart = dp(8) })
        addView(heading, LayoutParams(-1, dp(58)))
        filters.setPadding(dp(12), 0, dp(12), 0)
        addView(filters, LayoutParams(-1, -2))
        addView(divider(), LayoutParams(-1, dp(1)))
        addView(scroll, LayoutParams(-1, 0, 1f))
        drawFilters()
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> updateArt() }
        scroll.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (closing || r <= l || b <= t) return@addOnLayoutChangeListener
            if (layoutVersion == 0 || r - l != oldR - oldL || b - t != oldB - oldT)
                drawCards(animate = !hasDrawnCards, revealSelection = !hasDrawnCards)
        }
        if (opening) {
            alpha = 0f
            animate().alpha(1f).setDuration(235).setInterpolator(ease).withEndAction { opening = false }.start()
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun ripple() = RippleDrawable(ColorStateList.valueOf(0x22ffffff), null, null)
    private fun divider() = View(context).apply { setBackgroundColor(FilmroomPalette.divider) }

    private fun text(value: String, size: Float, color: Int) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        includeFontPadding = false
    }

    private fun filterName(filter: Category) = if (filter == Category.COLOR)
        context.getString(R.string.film_picker_negative) else FilmCatalogFilter.label(filter.name, language)

    private fun drawFilters() {
        filters.removeAllViews()
        for (filter in listOf(Category.ALL, Category.COLOR, Category.REVERSAL, Category.BW)) {
            val active = category == filter
            val tab = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            tab.addView(Button(context).apply {
                tag = "film-picker-filter:${filter.name}"
                text = filterName(filter)
                isSelected = active
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (active) FilmroomPalette.accent else FilmroomPalette.muted)
                background = ripple()
                minimumWidth = 0
                minWidth = 0
                setPadding(dp(2), 0, dp(2), 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setOnClickListener {
                    if (!opening && !closing && category != filter) {
                        haptic()
                        category = filter
                        drawFilters()
                        drawCards(animate = true, revealSelection = false, resetScroll = true)
                    }
                }
            }, LayoutParams(-1, dp(46)))
            tab.addView(View(context).apply {
                if (active) setBackgroundColor(FilmroomPalette.accent)
            }, LayoutParams(dp(28), dp(2)))
            filters.addView(tab, LayoutParams(0, -2, 1f))
        }
    }

    private fun drawCards(animate: Boolean, revealSelection: Boolean, resetScroll: Boolean = false) {
        val width = scroll.width
        if (width <= 0) return
        val version = ++layoutVersion
        val oldScroll = if (resetScroll) 0 else scroll.scrollY
        cancelCardAnimations()
        cards.clear()
        grid.removeAllViews()
        val columns = when {
            width >= dp(865) -> 3
            width >= dp(570) -> 2
            else -> 1
        }
        val gap = dp(16)
        val cardWidth = ((width - grid.paddingLeft - grid.paddingRight - gap * (columns - 1)) / columns).coerceAtLeast(1)
        val artWidth = minOf(dp(132), (cardWidth * .43f).roundToInt().coerceAtLeast(1))
        val artHeight = minOf(dp(128), (scroll.height - dp(28)).coerceAtLeast(dp(20)))
        val shown = stocks.filter {
            FilmCatalogFilter.matches(it.id, it.kind, category, null) &&
                (category != Category.COLOR || it.kind == "negative")
        }
        if (shown.isEmpty()) {
            grid.addView(text(FilmCatalogFilter.label("empty", language), 14f, FilmroomPalette.muted).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(28), 0, dp(28))
            }, LayoutParams(-1, -2))
        }
        for (items in shown.chunked(columns)) {
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            items.forEachIndexed { index, stock ->
                val card = makeCard(stock, row, artWidth, artHeight, animate)
                cards.add(card)
                row.addView(card.view, LayoutParams(cardWidth, -2).apply { if (index > 0) marginStart = gap })
            }
            grid.addView(row, LayoutParams(-1, -2))
            grid.addView(divider(), LayoutParams(-1, dp(1)))
        }
        grid.doOnPreDraw {
            if (closing || version != layoutVersion) return@doOnPreDraw
            hasDrawnCards = true
            val selected = cards.firstOrNull { it.stock.id == selectedId }
            val position = if (revealSelection && selected != null) selected.row.top - dp(130) else oldScroll
            scroll.scrollTo(0, position.coerceAtLeast(0))
            updateArt()
            if (animate && motionEnabled) animateVisibleCards(if (revealSelection) 135 else 0, columns)
        }
    }

    private fun makeCard(stock: FilmPickerStock, row: LinearLayout, artWidth: Int, artHeight: Int, animate: Boolean): Card {
        val subtitle = if (stock.kind == "none") "" else listOfNotNull(
            stock.brand?.let { FilmCatalogFilter.label(it, language) },
            when {
                FilmCatalogFilter.matches(stock.id, stock.kind, Category.BW, null) -> filterName(Category.BW)
                stock.kind == "reversal" -> filterName(Category.REVERSAL)
                else -> filterName(Category.COLOR)
            },
        ).joinToString(" · ")
        val view = object : LinearLayout(context) {
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }.apply {
            tag = "film-picker-stock:${stock.id}"
            contentDescription = listOf(stock.modelName, subtitle).filter { it.isNotEmpty() }.joinToString(" · ")
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            clipChildren = false
            clipToPadding = false
            minimumHeight = artHeight + dp(12)
            setPadding(dp(8), dp(6), dp(6), dp(6))
            background = ripple()
        }
        val title = text(stock.modelName, 21f, FilmroomPalette.ink).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val entering = animate && motionEnabled
        val copy = LinearLayout(context).apply {
            orientation = VERTICAL
            alpha = if (entering) 0f else 1f
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(title, LayoutParams(-1, -2))
            if (subtitle.isNotEmpty()) addView(text(subtitle, 13f, FilmroomPalette.muted),
                LayoutParams(-1, -2).apply { topMargin = dp(5) })
        }
        val figure = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = if (entering) 0f else 1f
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val art = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            alpha = 0f
            addView(figure, FrameLayout.LayoutParams(-1, -1))
        }
        val check = ImageView(context).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(FilmroomPalette.accent)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        view.addView(copy, LayoutParams(0, -2, 1f))
        view.addView(art, LayoutParams(artWidth, artHeight))
        view.addView(check, LayoutParams(dp(20), dp(20)))
        return Card(stock, row, view, art, figure, copy, title, check).also { card ->
            showSelection(card, stock.id == selectedId)
            view.setOnClickListener {
                if (opening || closing) return@setOnClickListener
                if (onPick(stock.id, it)) {
                    cards.forEach { option -> showSelection(option, option === card) }
                    close(card.title)
                } else dismiss()
            }
        }
    }

    private fun showSelection(card: Card, selected: Boolean) {
        card.view.isSelected = selected
        card.title.setTextColor(if (selected) FilmroomPalette.accent else FilmroomPalette.ink)
        card.check.visibility = if (selected) VISIBLE else INVISIBLE
    }

    private fun updateArt() {
        val height = scroll.height
        val fade = dp(12).coerceAtLeast(1)
        val motion = motionEnabled
        for (card in cards) {
            val middle = card.row.top + card.view.top + card.art.top + card.art.height / 2f - scroll.scrollY
            val space = minOf(middle, height - middle) - card.figure.height / 2f - dp(8)
            val limit = (space - fade).coerceIn(0f, dp(12).toFloat())
            val opacity = if (motion) (space / fade).coerceIn(0f, 1f) else if (space > 0) 1f else 0f
            if (opacity > 0f && card.figure.drawable == null)
                card.figure.setImageDrawable(FilmStockArtwork.drawable(context, card.stock.id))
            card.art.alpha = opacity
            val drift = if (motion && height > 0) (middle / height * 2 - 1) * dp(11) else 0f
            card.art.translationY = drift.coerceIn(-limit, limit)
        }
    }

    private fun animateVisibleCards(leadIn: Long, columns: Int) {
        val rollDuration = 340L
        val textDelay = rollDuration - 100
        val stagger = if (columns == 1) 57L else 35L
        var index = 0
        for (card in cards) {
            val top = card.row.top - scroll.scrollY
            if (top + card.row.height <= 0 || top >= scroll.height) {
                card.figure.alpha = 1f
                card.copy.alpha = 1f
                continue
            }
            val delay = leadIn + index++ * stagger
            val maxTravel = card.view.width - card.art.right + dp(8)
            val distance = maxTravel.coerceIn(0, dp(74)).toFloat()
            val rollMotion = ObjectAnimator.ofPropertyValuesHolder(
                card.figure,
                PropertyValuesHolder.ofFloat(View.TRANSLATION_X, distance, 0f),
                PropertyValuesHolder.ofFloat(View.SCALE_X, .92f, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, .92f, 1f),
                PropertyValuesHolder.ofKeyframe("alpha",
                    Keyframe.ofFloat(0f, 0f), Keyframe.ofFloat(.22f, 1f), Keyframe.ofFloat(1f, 1f)),
            ).apply {
                duration = rollDuration
                interpolator = rollEase
            }
            val textMotion = ObjectAnimator.ofFloat(card.copy, View.ALPHA, 0f, 1f).apply {
                duration = 185
                startDelay = textDelay
                interpolator = ease
            }
            card.entrance = AnimatorSet().apply {
                playTogether(rollMotion, textMotion)
                startDelay = delay
                start()
            }
        }
    }

    private fun cancelCardAnimations() {
        cards.forEach { it.entrance?.cancel() }
    }

    fun dismiss() = close(null)

    private fun close(chosenTitle: TextView?) {
        if (closing) return
        closing = true
        if (!motionEnabled) {
            dispose()
            return
        }
        val delay = if (chosenTitle != null) 85L else 0L
        if (chosenTitle != null) flyTitle(chosenTitle, delay)
        animate().cancel()
        animate().alpha(0f).setDuration(325).setStartDelay(delay).setInterpolator(ease)
            .withEndAction { dispose() }.start()
    }

    private fun flyTitle(source: TextView, delay: Long) {
        val host = parent as? FrameLayout ?: return
        val target = anchor.label
        if (!source.isLaidOut || !target.isLaidOut) return
        val start = IntArray(2).also(source::getLocationInWindow)
        val end = IntArray(2).also(target::getLocationInWindow)
        val offset = IntArray(2).also(host::getLocationInWindow)
        val scale = source.textSize / target.textSize
        val title = text(target.text.toString(), 13f, FilmroomPalette.accent).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, target.textSize)
            typeface = target.typeface
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setSingleLine(true)
            pivotX = 0f
            pivotY = 0f
            translationX = (start[0] - end[0]).toFloat()
            translationY = (start[1] - end[1]).toFloat()
            scaleX = scale
            scaleY = scale
        }
        source.visibility = INVISIBLE
        target.alpha = 0f
        flight = title
        host.addView(title, FrameLayout.LayoutParams(-2, -2).apply {
            leftMargin = end[0] - offset[0]
            topMargin = end[1] - offset[1]
        })
        title.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
            .setStartDelay(delay).setDuration(325).setInterpolator(ease).start()
    }

    fun dispose() {
        val host = parent as? ViewGroup ?: return
        closing = true
        animate().cancel()
        cancelCardAnimations()
        flight?.let {
            it.animate().cancel()
            host.removeView(it)
        }
        flight = null
        anchor.label.alpha = 1f
        host.removeView(this)
        onClose()
    }
}
