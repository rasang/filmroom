package dev.filmroom.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.FilmCatalogFilter.Category
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Browsing and its transition own no editor state. A chosen roll is returned after detach. */
internal class FilmRollPicker(
    private val activity: Activity,
    private val rolls: List<FilmRoll>,
    private val currentId: String,
    private val onClosed: (String?) -> Unit,
) : FrameLayout(activity) {
    private data class Card(val id: String, val row: View, val art: View, val copy: View)

    private val language = L10n.language(activity)
    private val backgroundLayer = View(activity).apply {
        setBackgroundColor(FilmroomPalette.background)
        alpha = 0f
    }
    private val sheet = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        alpha = 0f
    }
    private val grid = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(8), dp(16), dp(20))
    }
    private val scroll = ScrollView(activity).apply {
        tag = "film-picker-scroll"
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        addView(grid)
    }
    private val filterButtons = linkedMapOf<Category, Button>()
    private val indicators = linkedMapOf<Category, View>()
    private val brandButton = Button(activity).apply {
        tag = "film-picker-brand"
        isAllCaps = false
        textSize = 13f
        background = pressBackground()
        setPadding(dp(10), 0, dp(10), 0)
        setOnClickListener { showBrands() }
    }
    private val cards = mutableListOf<Card>()
    private var category = Category.ALL
    private var brand: String? = null
    private var brandsMenu: PopupMenu? = null
    private var artwork: Map<String, Drawable> = emptyMap()
    private var listWidth = 0
    private var artworkJob: Job? = null
    private var animation: ValueAnimator? = null
    private val ease = PathInterpolator(.35f, 0f, .25f, 1f)
    private val slide = PathInterpolator(.22f, .72f, .26f, 1f)
    private var ready = false
    private var closing = false
    private var closed = false
    private var result: String? = null

    init {
        tag = "film-roll-picker"
        isClickable = true
        isFocusableInTouchMode = true
        accessibilityPaneTitle = activity.getString(R.string.film_picker_title)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        addView(backgroundLayer, LayoutParams(-1, -1))
        addView(sheet, LayoutParams(-1, -1))
        ViewCompat.setOnApplyWindowInsetsListener(sheet) { view, insets ->
            val safe = EditorSystemBars.safeInsets(insets, EditorSystemBars.hidesStatusBar(activity))
            if (view.paddingLeft != safe.left || view.paddingTop != safe.top ||
                view.paddingRight != safe.right || view.paddingBottom != safe.bottom
            ) view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        buildHeading()
        buildFilters()
        sheet.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        scroll.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) post { syncGrid() }
        }
    }

    fun load(scope: CoroutineScope) {
        requestFocus()
        ViewCompat.requestApplyInsets(this)
        artworkJob = scope.launch {
            artwork = withContext(Dispatchers.IO) {
                rolls.associate { it.id to FilmStockArtwork.drawable(activity.applicationContext, it.id) }
            }
            syncGrid()
        }
    }

    private fun buildHeading() {
        val heading = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(14), 0)
        }
        heading.addView(ImageButton(activity).apply {
            setImageResource(R.drawable.ic_back)
            setColorFilter(FilmroomPalette.ink)
            background = pressBackground()
            contentDescription = activity.getString(R.string.film_picker_back)
            setOnClickListener { haptic(); dismiss() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        heading.addView(label(activity.getString(R.string.film_picker_title), 23f, FilmroomPalette.ink).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        heading.addView(brandButton, LinearLayout.LayoutParams(-2, dp(44)))
        sheet.addView(heading, LinearLayout.LayoutParams(-1, -2))
    }

    private fun buildFilters() {
        val tabs = LinearLayout(activity).apply { setPadding(dp(8), 0, dp(8), 0) }
        for (item in listOf(Category.ALL, Category.COLOR, Category.REVERSAL, Category.BW, Category.MOVIE)) {
            val tab = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val button = Button(activity).apply {
                text = categoryName(item)
                tag = "film-picker-filter:${item.name}"
                isAllCaps = false
                minWidth = dp(48)
                minimumWidth = dp(48)
                setSingleLine()
                background = pressBackground()
                textSize = 13f
                setPadding(dp(8), 0, dp(8), 0)
                setOnClickListener {
                    if (category != item) {
                        haptic()
                        category = item
                        applyFilters()
                    }
                }
            }
            filterButtons[item] = button
            tab.addView(button, LinearLayout.LayoutParams(-2, dp(48)))
            val indicator = View(activity).apply { setBackgroundColor(FilmroomPalette.accent) }
            indicators[item] = indicator
            tab.addView(indicator, LinearLayout.LayoutParams(dp(24), dp(2)))
            tabs.addView(tab, LinearLayout.LayoutParams(-2, -2, 1f))
        }
        sheet.addView(HorizontalScrollView(activity).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(tabs)
        }, LinearLayout.LayoutParams(-1, -2))
        sheet.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
        updateFilters()
    }

    private fun showBrands() {
        brandButton.haptic()
        val available = FilmCatalogFilter.brands.filter { brand -> rolls.any { it.brand == brand } }
        brandsMenu = PopupMenu(activity, brandButton).apply {
            val options = listOf(null) + available
            options.forEachIndexed { index, key ->
                menu.add(0, index, index, filterLabel(key ?: "allBrands")).apply {
                    isCheckable = true
                    isChecked = key == brand
                }
            }
            setOnMenuItemClickListener { item ->
                brand = options[item.itemId]
                applyFilters()
                true
            }
            setOnDismissListener { brandsMenu = null }
            show()
        }
    }

    private fun applyFilters() {
        updateFilters()
        scroll.scrollTo(0, 0)
        buildGrid()
    }

    private fun updateFilters() {
        filterButtons.forEach { (item, button) ->
            button.isSelected = item == category
            button.setTextColor(if (item == category) FilmroomPalette.accent else FilmroomPalette.muted)
            indicators.getValue(item).visibility = if (item == category) VISIBLE else INVISIBLE
        }
        brandButton.text = filterLabel(brand ?: "brand") + " ▾"
        brandButton.setTextColor(if (brand == null) FilmroomPalette.muted else FilmroomPalette.accent)
    }

    private fun syncGrid() {
        if (closing || closed || artwork.isEmpty() || scroll.width == 0 || scroll.width == listWidth) return
        val initial = listWidth == 0
        listWidth = scroll.width
        buildGrid()
        if (initial) {
            grid.doOnPreDraw {
                if (closing || closed) return@doOnPreDraw
                val row = cards.firstOrNull { it.id == currentId }?.row
                scroll.scrollTo(0, ((row?.top ?: 0) - grid.paddingTop).coerceAtLeast(0))
                enter()
            }
        } else if (animation != null) {
            stopAnimation()
            finishEntrance()
        }
    }

    private fun buildGrid() {
        grid.removeAllViews()
        cards.clear()
        val available = listWidth - grid.paddingLeft - grid.paddingRight
        val columnWidth = (dp(276) * resources.configuration.fontScale.coerceAtLeast(1f)).roundToInt()
        val columns = (available / columnWidth).coerceIn(1, 3)
        val artWidth = (0.41f * available / columns).roundToInt().coerceIn(dp(72), dp(144))
        val shown = rolls.filter { matches(it, category, brand) }
        if (shown.isEmpty()) {
            grid.addView(label(filterLabel("empty"), 14f, FilmroomPalette.muted).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(28), dp(12), dp(28))
            })
        }
        for (group in shown.chunked(columns)) {
            val row = LinearLayout(activity).apply { isBaselineAligned = false }
            for (roll in group) addCard(row, roll, artWidth)
            repeat(columns - group.size) { row.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f)) }
            grid.addView(row, LinearLayout.LayoutParams(-1, -2))
            grid.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
        }
    }

    private fun addCard(row: LinearLayout, roll: FilmRoll, artWidth: Int) {
        val selected = roll.id == currentId
        val meta = roll.brand?.let { filterLabel(it) + " · " + categoryName(kindOf(roll)) }
        val tile = object : LinearLayout(activity) {
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }.apply {
            tag = "film-picker-stock:${roll.id}"
            gravity = Gravity.CENTER_VERTICAL
            isSelected = selected
            isFocusable = true
            background = pressBackground()
            setPadding(dp(8), dp(4), dp(6), dp(4))
            contentDescription = listOfNotNull(roll.modelName, meta).joinToString(" · ")
            setOnClickListener {
                if (!closing && ready) {
                    haptic()
                    dismiss(roll.id.takeUnless { selected })
                }
            }
        }
        val copy = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(label(roll.modelName, 21f, if (selected) FilmroomPalette.accent else FilmroomPalette.ink).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            if (meta != null) addView(label(meta, 12f, FilmroomPalette.muted).apply {
                setPadding(0, dp(4), 0, 0)
            })
        }
        val art = ImageView(activity).apply {
            tag = "film-picker-art:${roll.id}"
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(artwork.getValue(roll.id))
        }
        tile.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        tile.addView(art, LinearLayout.LayoutParams(artWidth, artWidth))
        tile.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(FilmroomPalette.accent)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = if (selected) VISIBLE else INVISIBLE
        }, LinearLayout.LayoutParams(dp(22), dp(22)))
        row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f))
        cards += Card(roll.id, row, art, copy)
    }

    private fun enter() {
        val visible = cards.filter { it.row.bottom > scroll.scrollY && it.row.top < scroll.scrollY + scroll.height }
        val distance = dp(21).toFloat()
        runAnimation(370, { time ->
            backgroundLayer.alpha = ramp(time, 0, 115, ease)
            sheet.alpha = ramp(time, 45, 151, ease)
            visible.forEachIndexed { index, card ->
                val shift = (index * 20).coerceAtMost(66)
                val motion = ramp(time, 45 + shift, 300 + shift, slide)
                card.art.translationX = distance * (1f - motion)
                card.art.alpha = ramp(time, 43 + shift, 128 + shift, ease)
                card.copy.alpha = ramp(time, 118 + shift, 251 + shift, ease)
            }
        }, ::finishEntrance)
    }

    private fun finishEntrance() {
        backgroundLayer.alpha = 1f
        sheet.alpha = 1f
        cards.forEach {
            it.art.translationX = 0f
            it.art.alpha = 1f
            it.copy.alpha = 1f
        }
        ready = true
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun dismiss(chosen: String? = null) {
        if (closing || closed) return
        closing = true
        result = chosen
        brandsMenu?.dismiss()
        artworkJob?.cancel()
        stopAnimation()
        val contentAlpha = sheet.alpha
        val backdropAlpha = backgroundLayer.alpha
        if (backdropAlpha == 0f) {
            finish()
            return
        }
        val contentEnd = if (contentAlpha == 0f) 0 else 88
        val duration = contentEnd + 120
        runAnimation(duration, { time ->
            sheet.alpha = contentAlpha * (1f - ramp(time, 0, contentEnd, ease))
            backgroundLayer.alpha = backdropAlpha * (1f - ramp(time, contentEnd, duration, ease))
        }, ::finish)
    }

    fun finish(keepChoice: Boolean = true) {
        if (closed) return
        closed = true
        stopAnimation()
        artworkJob?.cancel()
        brandsMenu?.dismiss()
        (parent as? ViewGroup)?.removeView(this)
        onClosed(result.takeIf { keepChoice })
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = !ready || closing || super.onInterceptTouchEvent(event)

    private fun runAnimation(milliseconds: Int, draw: (Float) -> Unit, end: () -> Unit) {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            draw(milliseconds.toFloat())
            end()
            return
        }
        draw(0f)
        val next = ValueAnimator.ofFloat(0f, milliseconds.toFloat()).apply {
            duration = milliseconds.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener { draw(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animator: Animator) {
                    if (animation !== animator) return
                    animation = null
                    end()
                }
            })
        }
        animation = next
        next.start()
    }

    private fun stopAnimation() {
        val running = animation
        animation = null
        running?.cancel()
    }

    private fun matches(roll: FilmRoll, category: Category, brand: String?): Boolean =
        (category != Category.COLOR || roll.kind == "negative") && FilmCatalogFilter.matches(roll.id, roll.kind, category, brand)

    private fun kindOf(roll: FilmRoll) = when {
        matches(roll, Category.BW, null) -> Category.BW
        roll.kind == "reversal" -> Category.REVERSAL
        else -> Category.COLOR
    }

    private fun categoryName(category: Category) =
        if (category == Category.COLOR) activity.getString(R.string.film_picker_negative) else filterLabel(category.name)

    private fun filterLabel(key: String) = FilmCatalogFilter.label(key, language)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun divider() = View(activity).apply { setBackgroundColor(FilmroomPalette.divider) }
    private fun label(value: String, size: Float, color: Int) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
    }
    private fun ramp(time: Float, start: Int, end: Int, curve: PathInterpolator): Float {
        if (time >= end) return 1f
        return curve.getInterpolation(((time - start) / (end - start)).coerceAtLeast(0f))
    }

    private fun pressBackground() = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(0x16ffffff))
        addState(intArrayOf(android.R.attr.state_focused), ColorDrawable(0x16ffffff))
        addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
    }
}
