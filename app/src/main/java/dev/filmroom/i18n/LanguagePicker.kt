package dev.filmroom.i18n

import android.app.AlertDialog
import android.content.Context
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.widget.TextView
import dev.filmroom.R
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.SheetChoices
import dev.filmroom.ui.presentSheet

/** First launch only. The photograph lives behind the title and takes no space from the list. */
private class LanguageGlow(context: Context) : Drawable() {
    private val resources = context.resources
    private val coast = BitmapFactory.decodeResource(resources, R.drawable.dusk_coast,
        BitmapFactory.Options().apply { inScaled = false; inSampleSize = 8 })
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 64 }
    private val shade = Paint()
    private val crop = RectF()
    private val outlinePath = Path()

    override fun onBoundsChange(bounds: Rect) {
        val w = bounds.width()
        val h = bounds.height()
        val image = coast ?: return
        if (w <= 0 || h <= 0) return
        val density = resources.displayMetrics.density
        val scale = maxOf(w.toFloat() / image.width, h.toFloat() / image.height)
        val left = (w - image.width * scale) / 2f
        // Move the light slightly above the title, fading into the sheet before the first row.
        val top = ((h - image.height * scale) * .41f - 8f * density).coerceAtLeast(h - image.height * scale)
        crop.set(left, top, left + image.width * scale, top + image.height * scale)
        val tint = FilmroomPalette.surface
        shade.shader = LinearGradient(0f,0f,0f,h.toFloat(),
            intArrayOf(tint and 0x00ffffff, tint and 0x44ffffff, tint),
            floatArrayOf(0f,.39f,1f), Shader.TileMode.CLAMP)
        outlinePath.reset()
        val radius = 22f * density
        outlinePath.addRoundRect(0f,0f,w.toFloat(),h.toFloat(),
            floatArrayOf(radius,radius,radius,radius,0f,0f,0f,0f), Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        val image = coast ?: return
        val checkpoint = canvas.save()
        canvas.clipPath(outlinePath)
        canvas.drawBitmap(image, null, crop, photo)
        canvas.drawRect(bounds, shade)
        canvas.restoreToCount(checkpoint)
    }

    override fun getOpacity() = PixelFormat.TRANSLUCENT
    override fun setAlpha(alpha: Int) { photo.alpha = alpha / 4; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { photo.colorFilter = filter; invalidateSelf() }
}

/** Choices use their native names so users can recover from choosing an unfamiliar language. */
object LanguagePicker {
    private fun defaultIndex(context: Context, required: Boolean): Int {
        val tag = if (required && !L10n.hasChosen(context)) {
            // Activity resources already use Filmroom's locale. Only the first system language counts.
            Resources.getSystem().configuration.locales[0]?.language.orEmpty()
        } else {
            L10n.language(context)
        }
        val index = L10n.supported.indexOf(tag)
        return if (index >= 0) index else L10n.supported.indexOf("en")
    }

    fun show(context:Context,required:Boolean,initialSelection:Int?=null,onApplied:()->Unit):AlertDialog {
        var selected = initialSelection?.takeIf { it in L10n.supported.indices }
            ?: defaultIndex(context, required)
        val titles = listOf("选择语言","Choose a language","言語を選択","언어 선택")
        val dialog=AlertDialog.Builder(context)
            .setTitle(titles[selected])
            .setSingleChoiceItems(SheetChoices(context,L10n.nativeNames),selected){d,which->
                selected=which
                (d as AlertDialog).window?.decorView?.findViewWithTag<TextView>("film-sheet-title")?.text=titles[selected]
                d.getButton(AlertDialog.BUTTON_POSITIVE).text=confirmNames[selected]
            }
            .setPositiveButton(confirmNames[selected],null)
            .apply { if(!required)setNegativeButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2cd0f3be8738),null) }
            .create()
        dialog.setCancelable(!required);dialog.setCanceledOnTouchOutside(!required)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                L10n.choose(context,L10n.supported[selected]);dialog.dismiss();onApplied()
            }
        }
        val list=dialog.listView.apply {
            setPadding(0,0,0,0)
            divider=android.graphics.drawable.ColorDrawable(dev.filmroom.ui.FilmroomPalette.divider)
            dividerHeight=1
        }
        val config=context.resources.configuration
        val glow = if (required && config.screenHeightDp >= 480) LanguageGlow(context) else null
        return dialog.presentSheet(titles[selected],list,maxHeight=.70f,headerBackdrop=glow,
            headerAction=if (required) View(context).apply { visibility=View.GONE } else null)
    }
    private val confirmNames=listOf("继续","Continue","続ける","계속")
}
