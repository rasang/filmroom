package dev.filmroom.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/** Printed half of the insert. Show the picker asset until the full label is ready. */
internal class FilmStorySleeve(context: Context) : View(context) {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG)
    private val heavy = Typeface.create("sans-serif-black", Typeface.NORMAL)
    private val mono = Typeface.create("monospace", Typeface.BOLD)
    private var story: FilmStory? = null
    private var roll: Drawable? = null
    private var load: Job? = null
    private var colors = intArrayOf()

    fun bind(s: FilmStory) {
        load?.cancel()
        story = s
        contentDescription = s.name + ", " + s.kind
        isAccessibilityHeading = true
        roll = if (s.isPrint) PrintMediumArtwork.drawable(context, s.id)
            else FilmStockArtwork.drawable(context, s.id)
        colors = inks(s.ink)
        if (isAttachedToWindow) loadDetail(s)
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        story?.let { loadDetail(it) }
    }

    override fun onDetachedFromWindow() {
        load?.cancel()
        load = null
        super.onDetachedFromWindow()
    }

    private fun loadDetail(s: FilmStory) {
        if (s.isNone) return // Both empty slots have vector artwork.
        // A sustained hold already decoded the chosen roll. Put it in the first
        // display list rather than replacing the thumbnail during the flip.
        if (!s.isPrint) FilmStockArtwork.cachedDetail(s.id)?.let {
            roll = it
            invalidate()
            return
        }
        val assets = context.assets
        load = CoroutineScope(Dispatchers.Main.immediate).launch {
            val hd = withContext(Dispatchers.IO) {
                if (s.isPrint) PrintMediumArtwork.detailDrawable(assets, s.id)
                else FilmStockArtwork.detailDrawable(assets, s.id)
            } ?: return@launch
            if (story === s && isAttachedToWindow) {
                roll = hd
                invalidate()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val s = story ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        val portrait = h > w
        // Use sleeve width as the design unit in both landscape and portrait editions.
        if (w <= 0f || h <= 0f) return
        val unit = w / 100f
        val bottom = h / unit
        canvas.save()
        canvas.scale(unit, unit)
        canvas.drawColor(colors[0])
        val inset = 6f
        fun box(x: Float, y: Float, r: Float, b: Float, color: Int) {
            brush.color = color
            canvas.drawRect(x, y, r, b, brush)
        }
        fun print(label: String, x: Float, baseline: Float, size: Float, color: Int, space: Float, small: Boolean = false) {
            brush.color = color
            brush.typeface = if (small) mono else heavy
            brush.letterSpacing = if (small) .045f else -.045f
            brush.textSize = size
            brush.textScaleX = 1f
            val factor = min(1f, space / brush.measureText(label))
            brush.textSize = size * factor.coerceAtLeast(.83f)
            brush.textScaleX = factor / factor.coerceAtLeast(.83f)
            canvas.drawText(label, x, baseline, brush)
        }
        val paper = colors[0]
        val ink = colors[1]
        val band = colors[4]
        val bandY = bottom - 10f
        box(inset, 3.8f, 9.8f, 7f, ink)
        box(6.8f, 4.3f, 9f, 6.5f, paper)
        print("FILMROOM", 11.6f, 6.7f, 2.9f, ink, 30f, small = true)
        print(s.serial, 70.5f, 6.7f, 2.9f, ink, 24f, small = true)
        box(inset, 10.3f, 94f, 10.55f, (ink and 0xffffff) or 0x49000000)
        box(0f, bandY - 1.85f, 100f, bandY - .7f, band)
        box(0f, bandY, 100f, bottom, band)
        print(s.kind, inset, bandY + 6.2f, 2.9f, colors[5], 56f, small = true)
        for (i in 0..3) {
            val x = 82f + i * 3.2f
            box(x, bandY + 4f, x + 2.25f, bandY + 6.25f,
                (colors[5] and 0xffffff) or ((238 - i * 60) shl 24))
        }
        val brand = when (s.brand) {
            "Fujifilm", "Ilford" -> s.brand.uppercase(Locale.ROOT)
            else -> s.brand
        }
        // Lift the maker and name together for Latin descenders (Original, Superia).
        // Keep the second line anchored to the stripe across the deck.
        val lift = if (s.line1.any { it in "gjpqy" }) 2.2f else 0f
        if (portrait) {
            print(brand, inset, 23f - lift, 7.1f, colors[2], 88f)
            print(s.line1, 5.6f, 39f - lift, 16f, ink, 88f)
            print(s.line2, 5.6f, 54f, 16f, colors[3], 88f)
        } else {
            // On short windows the sleeve loses height before it loses width. Keep the
            // descenders above the stripe even when the story text needs to scroll.
            val scale = ((bandY - 12.4f) / 38.5f).coerceIn(.1f, 1f)
            print(brand, inset, 10.5f + (10f - lift) * scale, 5.8f * scale, colors[2], 45f)
            print(s.line1, 5.6f, 10.5f + (22.7f - lift) * scale, 12.4f * scale, ink, 45f)
            print(s.line2, 5.6f, 10.5f + 35f * scale, 13.5f * scale, colors[3], 45f)
        }
        canvas.restore()

        val cx = if (portrait) w * .55f else w * .759f
        val cy: Float
        val edge: Int
        if (s.isPrint) {
            // Allow for the corners of a tilted carton between the header and stripe.
            val top = if (portrait) 60f else 10.55f
            val room = (bandY - 1.85f - top).coerceAtLeast(0f) * unit
            cy = top * unit + room / 2
            val half = min(w * (if (portrait) .41f else .21f), room * .445f)
            edge = (half / PrintMediumArtwork.CONTENT_FRACTION).roundToInt()
        } else {
            cy = if (portrait) h * .685f else if (s.isNone) h * .492f else h * .515f
            val half = if (portrait) min(w * .465f, h * .289f) else min(w * .224f, h * .37f)
            edge = (half * (if (s.isNone) .84f else 1f) / .75f).roundToInt()
        }
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(if (s.isPrint) 5f else 8f)
        roll?.let {
            it.setBounds(-edge, -edge, edge, edge)
            it.draw(canvas)
        }
        canvas.restore()
    }

    private fun inks(key: String): IntArray {
        // Paper, ink, maker, speed, stripe and reversed lettering.
        fun set(vararg rgb: Int) = IntArray(rgb.size) { rgb[it] or Color.BLACK }
        fun silver(accent: Int) = set(0xdfdfd8, 0x1a1a19, accent, 0x161615, accent, 0xffffff)
        return when (key) {
            "original" -> set(0x252d33, 0xf4f3ee, 0xced7dc, 0x9dbbd1, 0xc2d4df, 0x23333f)
            "blank" -> set(0x323832, 0xf8f6ee, 0xe2e3ce, 0xbec8ad, 0xdde1cc, 0x343d31)
            "pearl" -> set(0x262731, 0xf8f4eb, 0xe7acbf, 0xe7acbf, 0xe7acbf, 0x332131)
            "portra" -> set(0x352431, 0xfff3e2, 0xffc65e, 0xe5a199, 0xe5a199, 0x302029)
            "supra" -> set(0x153744, 0xfff6e7, 0xfbc348, 0x9bd5d0, 0x9bd5d0, 0x173539)
            "edge" -> set(0x593721, 0xfff4df, 0xffc158, 0xffc158, 0xffdc9d, 0x44230f)
            "night" -> set(0x191b22, 0xfff5dd, 0xff583b, 0xfa4a31, 0xcd2e22, 0xfff4e6)
            "silver" -> silver(0xad2926)
            "grey" -> silver(0x186349)
            "violet" -> silver(0x652d62)
            "navy" -> silver(0x244971)
            "velvia" -> set(0x007655, 0xfffde8, 0xfffde8, 0xf8db89, 0x892153, 0xffffff)
            "eterna" -> set(0x11493d, 0xfaf5e9, 0xe7ce8b, 0xf4d993, 0x812b3c, 0xfff3dc)
            "fuji" -> set(0x087750, 0xf5f2e3, 0xf5f2e3, 0xfff5b2, 0xe8edd4, 0x154237)
            "chrome" -> set(0xef492a, 0xfff0cd, 0xfff5d6, 0xffdf80, 0xffd139, 0x452d16)
            "ektachrome" -> set(0x172f52, 0xfaf5ed, 0xffbe2e, 0xebc87c, 0xecad28, 0x281f18)
            "vision" -> set(0x252422, 0xffbd43, 0xffc43a, 0xfff3d8, 0xfbb838, 0x211e1b)
            "ektar" -> set(0xbc3029, 0xfff6db, 0xffcb4f, 0xffca50, 0xffbe35, 0x341e15)
            "gold" -> set(0xffcc36, 0x261c12, 0xa52132, 0xb12721, 0xb1281f, 0xfff6db)
            "ultra" -> set(0xffcc36, 0x261c12, 0xa52132, 0x163d77, 0x153874, 0xfff6db)
            else -> set(0xffbd27, 0x261c12, 0xa52132, 0x9c1c38, 0x822337, 0xfff6db)
        }
    }
}
