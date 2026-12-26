package dev.filmroom.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.filmroom.R
import kotlin.math.roundToInt
import kotlin.random.Random

/** Real text and controls remain readable to TalkBack. Only the printed sleeve is custom drawn. */
internal class FilmStoryCard(context: Context, applyFilm: () -> Unit) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(n: Int) = (density * n).roundToInt()
    private val ink = 0xff221f1a.toInt()
    private val muted = 0xff625d54.toInt()
    private val cream = 0xfff7f2e7.toInt()
    private fun pill(color: Int, radius: Int = 30) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }
    private fun label(sp: Int, color: Int = ink, bold: Boolean = false) = TextView(context).apply {
        setTextColor(color)
        textSize = sp.toFloat()
        includeFontPadding = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun fitted(sp: Int, color: Int = ink, bold: Boolean = false) = label(sp, color, bold).apply {
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(9, sp, 1, TypedValue.COMPLEX_UNIT_SP)
        gravity = Gravity.CENTER
    }

    private val sleeve = FilmStorySleeve(context)
    val headingView: View get() = sleeve
    private val barcode: View
    private val paper = LinearLayout(context).apply { orientation = VERTICAL }
    private val facts = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val divider = View(context).apply { setBackgroundColor(0x30302417) }
    private val captions = List(3) { fitted(12, muted) }
    private val values = List(3) { fitted(14, bold = true) }
    private val scroll = ScrollView(context).apply { tag = "film-story-scroll"; overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS }
    private val content = LinearLayout(context)
    private val heading = label(18, bold = true).apply { isAccessibilityHeading = true; tag = "film-story-title" }
    private val storyText = label(14, 0xff494338.toInt()).apply {
        tag = "film-story-text"
    }
    private val link = label(14, 0xff784221.toInt(), true).apply {
        tag = "film-story-link"
        minHeight = dp(48)
        gravity = Gravity.CENTER_VERTICAL
        text = context.getString(R.string.film_story_source) + "  ↗"
    }
    private val info = fitted(14, muted).apply { tag = "film-story-info" }
    private val use = fitted(14, bold = true).apply { tag = "film-story-apply" }
    private lateinit var story: FilmStory
    private var readingInfo = false
    private val dotted = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x49342112
        style = Paint.Style.STROKE
        strokeWidth = density
        pathEffect = DashPathEffect(floatArrayOf(dp(4).toFloat(), dp(4).toFloat()), 0f)
    }
    private companion object {
        // The paper grain has a fixed seed. All three cards can share this immutable bitmap.
        val grain by lazy {
            val random = Random(18)
            val pixels = IntArray(96 * 96) { Color.argb(random.nextInt(14), 30, 17, 3) }
            Bitmap.createBitmap(pixels, 96, 96, Bitmap.Config.ARGB_8888).apply { prepareToDraw() }
        }
    }
    private val texture = Paint().apply {
        shader = BitmapShader(grain, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }
    private val foil = Paint()
    private val softwareClip = Path()
    var sheen = 0f
        set(value) {
            if (field != value) { field = value; invalidate() }
        }

    init {
        tag = "film-story-card"
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        background = pill(cream, 17)
        clipToOutline = true
        elevation = dp(18).toFloat()
        addView(sleeve)
        addView(paper)

        for (i in captions.indices) {
            if (i != 0) facts.addView(View(context).apply { setBackgroundColor(0x2b302417) },
                LayoutParams(dp(1), dp(30)))
            val cell = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(3), 0, dp(3), 0)
                addView(captions[i], LayoutParams(-1, dp(17)))
                addView(values[i], LayoutParams(-1, dp(21)).apply { topMargin = dp(2) })
            }
            facts.addView(cell, LayoutParams(0, -1, 1f))
        }
        paper.addView(facts, LayoutParams(-1, dp(59)).apply { marginStart = dp(8); marginEnd = dp(8) })
        paper.addView(divider, LayoutParams(-1, dp(1)).apply { marginStart = dp(20); marginEnd = dp(20) })

        content.apply {
            orientation = VERTICAL
            addView(heading, LayoutParams(-1, -2))
            addView(storyText, LayoutParams(-1, -2).apply { topMargin = dp(7) })
            addView(link, LayoutParams(-1, -2))
        }
        scroll.addView(content)
        paper.addView(scroll, LayoutParams(-1, 0, 1f))

        val footer = object : LinearLayout(context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                canvas.drawLine(dp(14).toFloat(), density, width - dp(14).toFloat(), density, dotted)
            }
        }.apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), 0, dp(18), 0)
        }
        barcode = object : View(context) {
            val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xdb27241f.toInt() }
            override fun onDraw(canvas: Canvas) {
                var bits = story.serial.hashCode()
                val unit = width / 64f
                var x = 0f
                while (x < width - unit) {
                    val end = x + unit * (1 + (bits and 3))
                    canvas.drawRect(x, 0f, end, height.toFloat(), brush)
                    x = end + unit * 1.75f
                    bits = Integer.rotateRight(bits, 2)
                }
            }
        }
        // The gap stays with the barcode when the empty chamber hides the reference action.
        footer.addView(barcode, LayoutParams(0, dp(23), 1f).apply { marginEnd = dp(10) })
        info.setCompoundDrawablesWithIntrinsicBounds(context.getDrawable(R.drawable.ic_info)?.mutate()?.apply {
            setTint(muted)
        }, null, null, null)
        info.compoundDrawablePadding = dp(2)
        info.setOnClickListener {
            it.haptic()
            showText(!readingInfo)
            heading.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
        }
        footer.addView(info, LayoutParams(0, dp(48), 1.14f).apply { marginEnd = dp(12) })
        use.setPadding(dp(7), 0, dp(7), 0)
        use.setOnClickListener { applyFilm() }
        footer.addView(use, LayoutParams(0, dp(46), 1.75f))
        paper.addView(footer, LayoutParams(-1, dp(62)))
        link.setOnClickListener {
            val uri = Uri.parse(story.url)
            if (uri.scheme == "https") {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, R.string.film_story_source_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun bind(s: FilmStory, current: Boolean, readOnly: Boolean = false) {
        // Fit a sixth line of print copy at the normal portrait size. Keep
        // the same type size and the scrollable area for larger text.
        if (!::story.isInitialized || story.isPrint != s.isPrint) {
            val inset = dp(if (s.isPrint) 8 else 13)
            content.setPadding(dp(20), inset, dp(20), inset)
            if (s.isPrint) storyText.setLineSpacing(0f, 1.03f)
            else storyText.setLineSpacing(dp(1).toFloat(), 1.12f)
        }
        story = s
        sleeve.bind(s)
        val fields = s.facts(context)
        facts.visibility = if (fields.isEmpty()) GONE else VISIBLE
        divider.visibility = facts.visibility
        fields.forEachIndexed { i, (caption, value) ->
            captions[i].setText(caption)
            values[i].text = value
        }
        val action = when {
            s.isPrint && s.isNone -> if (current) R.string.print_story_none_active else R.string.print_story_none_select
            s.isNone -> if (current) R.string.film_story_no_film_active else R.string.film_story_no_film_select
            current -> R.string.film_story_active
            s.isPrint -> R.string.print_story_select
            else -> R.string.film_story_select
        }
        info.visibility = if (s.isNone) GONE else VISIBLE
        use.text = if (current) "✓  " + context.getString(action) else context.getString(action) + "  →"
        use.background = pill(if (current) 0xffe5dfd4.toInt() else ink)
        use.setTextColor(if (current) muted else cream)
        use.isEnabled = !readOnly
        if (readOnly) {
            use.setText(R.string.ed_read_only)
            use.setTextColor(muted)
            use.background = pill(0xffe5dfd4.toInt())
        }
        showText(false)
        barcode.invalidate()
    }

    fun resetStory() {
        if (readingInfo) showText(false) else scroll.scrollTo(0, 0)
    }

    private fun showText(details: Boolean) {
        readingInfo = details
        heading.text = if (details) context.getString(R.string.film_story_reference) else story.title
        storyText.text = if (details) story.reference(context) else story.body
        // Reused cards can have equal text heights at the current width but
        // different line counts after a resize. Invalidate those measurements.
        heading.requestLayout()
        storyText.requestLayout()
        link.visibility = if (details && story.url.isNotEmpty()) VISIBLE else GONE
        info.setText(if (details) R.string.film_story_story else R.string.film_story_info)
        scroll.scrollTo(0, 0)
    }

    override fun onMeasure(w: Int, h: Int) {
        val wide = MeasureSpec.getSize(w) > MeasureSpec.getSize(h)
        val axis = if (wide) HORIZONTAL else VERTICAL
        if (orientation != axis || (sleeve.layoutParams as LayoutParams).weight == 0f) {
            orientation = axis
            fun part(weight: Float) = if (wide) LayoutParams(0, -1, weight) else LayoutParams(-1, 0, weight)
            sleeve.layoutParams = part(if (wide) .43f else .39f)
            paper.layoutParams = part(if (wide) .57f else .61f)
        }
        super.onMeasure(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) foil.shader = LinearGradient(0f, 0f, w * .7f, w * .24f,
            intArrayOf(0x00ffffff, 0x4affffff, 0x00ffffff), null, Shader.TileMode.CLAMP)
    }

    override fun dispatchDraw(canvas: Canvas) {
        // clipToOutline only clips child drawing on accelerated canvases.
        val checkpoint = canvas.save()
        if (!canvas.isHardwareAccelerated) {
            softwareClip.rewind()
            val radius = dp(17).toFloat()
            softwareClip.addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, Path.Direction.CW)
            canvas.clipPath(softwareClip)
        }
        super.dispatchDraw(canvas)
        canvas.drawPaint(texture)
        if (sheen > 0f && sheen < 1f) {
            val dx = width * (2.6f * sheen - 1.1f)
            canvas.save()
            canvas.translate(dx, 0f)
            canvas.drawRect(-dx, 0f, width - dx, height.toFloat(), foil)
            canvas.restore()
        }
        canvas.restoreToCount(checkpoint)
    }
}
