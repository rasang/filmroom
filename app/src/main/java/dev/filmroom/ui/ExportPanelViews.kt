package dev.filmroom.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.*
import dev.filmroom.R

/** Shared visual vocabulary for export settings, record removal and archive relinking. */
internal class ExportPanelViews(private val context: Context) {
    val accent = FilmroomPalette.accent
    val ink = FilmroomPalette.ink
    val muted = FilmroomPalette.muted
    fun dp(value: Int) = (context.resources.displayMetrics.density * value + .5f).toInt()
    fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun card() = column().apply {
        setPadding(dp(14), 0, dp(14), 0)
        background = shape(0xff292929.toInt(), 16)
    }
    fun line() = View(context).apply {
        setBackgroundColor(0x12ffffff)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    fun label(value: CharSequence, size: Float = 14f, color: Int = ink) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
    }
    fun hint(value: CharSequence) = label(value, 13f, muted).apply {
        setPadding(0, dp(10), 0, dp(10))
    }
    fun action(value: CharSequence, color: Int = accent) = Button(context).apply {
        setAllCaps(false)
        setSingleLine(false)
        setMinHeight(dp(48))
        minimumHeight = dp(48)
        minWidth = 0
        minimumWidth = 0
        backgroundTintList = null
        background = RippleDrawable(ColorStateList.valueOf(0x20ffffff), null, shape(Color.WHITE, 9))
        setPadding(0,dp(7),0,dp(7))
        textSize = 14f
        setTextColor(color)
        text = value
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }
    fun choice(value: String) = HapticRadioButton(context).apply {
        id = View.generateViewId()
        text = value
        textSize = 14f
        setButtonDrawable(null)
        minHeight = dp(53)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        background = RippleDrawable(ColorStateList.valueOf(0x20ffffff),null,shape(Color.WHITE,8))
        setPadding(0,dp(9),0,dp(9))
        compoundDrawablePadding = dp(8)
        setSingleLine(false)
        setOnCheckedChangeListener { button, selected ->
            val check = if (selected) context.getDrawable(R.drawable.ic_check)?.mutate()?.apply {
                setTint(accent)
                setBounds(0,0,dp(19),dp(19))
            } else null
            button.setCompoundDrawablesRelative(null,null,check,null)
            button.setTextColor(if (selected) accent else ink)
        }
        setTextColor(ink)
        layoutParams = RadioGroup.LayoutParams(-1,-2)
    }
    inner class Lead {
        val thumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = shape(FilmroomPalette.inset,7)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        val title = label("", 16f).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        val description = label("",13f,muted).apply { setPadding(0,dp(4),0,0) }
        val root = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0,dp(8),0,dp(14))
            addView(thumb,LinearLayout.LayoutParams(dp(62),dp(76)).apply { marginEnd=dp(14) })
            addView(column().apply { addView(title); addView(description) },LinearLayout.LayoutParams(0,-2,1f))
        }
        fun show(bitmap: Bitmap?) {
            if (bitmap == null || bitmap.isRecycled) return
            val ratio = bitmap.width.toFloat()/bitmap.height
            // Show the complete crop, including the outer edges of any film border.
            val width = (76f * ratio).coerceIn(42f,90f)
            val height = (width / ratio).coerceIn(40f,82f)
            thumb.layoutParams = (thumb.layoutParams as LinearLayout.LayoutParams).apply {
                this.width = dp(width.toInt())
                this.height = dp(height.toInt())
            }
            thumb.setImageBitmap(bitmap)
            thumb.visibility = View.VISIBLE
        }
    }
    fun lead() = Lead()
    inner class Disclosure(caption: CharSequence, private val isHelp: Boolean = false) {
        val title = label(caption)
        val value = label("",14f,muted).apply { gravity = Gravity.END }
        private val arrow = object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = muted; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
                strokeWidth = resources.displayMetrics.density * 1.6f
            }
            override fun onDraw(canvas: Canvas) {
                if (isHelp) {
                    paint.style = Paint.Style.FILL
                    canvas.drawPath(Path().apply {
                        moveTo(0f,height*.24f)
                        lineTo(width*.72f,height*.5f)
                        lineTo(0f,height*.76f)
                        close()
                    },paint)
                    return
                }
                canvas.drawLine(width*.35f,height*.21f,width*.65f,height*.5f,paint)
                canvas.drawLine(width*.65f,height*.5f,width*.35f,height*.79f,paint)
            }
        }
        val root = LinearLayout(context).apply {
            minimumHeight = dp(53)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0,dp(9),0,dp(9))
            if (isHelp) {
                addView(arrow,LinearLayout.LayoutParams(dp(10),dp(16)).apply { marginEnd=dp(3) })
                addView(title,LinearLayout.LayoutParams(0,-2,1f))
            } else {
                addView(title,LinearLayout.LayoutParams(0,-2,1f).apply { marginEnd=dp(6) })
                addView(value,LinearLayout.LayoutParams(0,-2,1f))
                addView(arrow,LinearLayout.LayoutParams(dp(16),dp(16)).apply { marginStart=dp(4) })
            }
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(0x20ffffff),null,shape(Color.WHITE,8))
        }
        fun expand(active: Boolean) {
            arrow.rotation = if (active) 90f else 0f
            if (android.os.Build.VERSION.SDK_INT >= 30) root.stateDescription = if (active) "−" else "+"
        }
    }
    fun disclosure(title: CharSequence) = Disclosure(title)
}
