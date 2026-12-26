package dev.filmroom.imprint

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.model.EditorState
import dev.filmroom.ui.Haptic
import dev.filmroom.ui.presentSheet
import dev.filmroom.ui.HapticDetents
import dev.filmroom.ui.HapticRadioButton
import dev.filmroom.ui.haptic
import dev.filmroom.ui.useFilmroomStyle
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.GregorianCalendar
import java.util.Locale
import kotlin.math.roundToInt

/** Date-only editor for the border panel. Old saved dialogs keep their combined controls. */
internal object ImprintDialog {
    private val styles = listOf("contax_t2", "yashica_t4", "canon_data_back", "canon_luna")
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    val sampleDate = LocalDate.of(2000, 1, 1)

    private data class DateDraft(var date: LocalDate?, var time: LocalTime?, var manual: Boolean) {
        fun dateTime(): LocalDateTime? = date?.let { LocalDateTime.of(it, time ?: LocalTime.MIDNIGHT) }
    }

    private class Form(context: Context, val dateDraft: DateDraft) : LinearLayout(context) {
        var interrupted: (() -> Unit)? = null
        var picker: AlertDialog? = null
        var pickerKind: String? = null
        fun dismissPicker() {
            val previous = picker
            picker = null
            pickerKind = null
            previous?.dismiss()
        }
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!hasWindowFocus) interrupted?.invoke()
        }
        override fun onDetachedFromWindow() {
            interrupted?.invoke()
            // Closing the editor (including a source change) also closes its pending native picker.
            dismissPicker()
            super.onDetachedFromWindow()
        }
    }

    private fun parseTime(value: String?): LocalTime? = value?.let {
        // Reuse the strict presentation contract, including mandatory seconds and valid ranges.
        ImprintSettings.parseDateTime("2000-01-01 $it")?.toLocalTime()
    }

    private fun restoreDateDraft(draft: Bundle?, initial: LocalDateTime?, manual: Boolean): DateDraft {
        if (draft?.containsKey("imprint-date") == true || draft?.containsKey("imprint-time") == true) {
            return DateDraft(
                draft.getString("imprint-date")?.let(ImprintSettings::parseDate),
                parseTime(draft.getString("imprint-time")),
                draft.getBoolean("imprint-manual", manual)
            )
        }
        if (draft?.containsKey("imprint-datetime") == true) {
            val raw = draft.getString("imprint-datetime").orEmpty().take(64)
            val parsed = ImprintSettings.parseDateTime(raw)
            if (parsed != null) return DateDraft(parsed.toLocalDate(), parsed.toLocalTime(), draft.getBoolean("imprint-manual", manual))
            // Migrate an older typed draft without replacing an invalid/missing part with source time.
            // Any intact, strictly valid part survives; Apply still requires both manual parts.
            val date = ImprintSettings.parseDate(raw.substringBefore(' '))
            val time = parseTime(if (' ' in raw) raw.substringAfter(' ') else raw)
            return DateDraft(date, time, draft.getBoolean("imprint-manual", manual) || raw.isNotEmpty())
        }
        return DateDraft(initial?.toLocalDate(), initial?.toLocalTime(), manual)
    }

    fun capture(dialog: AlertDialog): Bundle = Bundle().apply {
        val root = checkNotNull(dialog.window).decorView
        putBoolean("imprint-date-enabled", root.findViewWithTag<Switch>("imprint-date-switch").isChecked)
        val exposure = root.findViewWithTag<Switch>("imprint-exposure-switch")
        putBoolean("imprint-date-only", exposure == null)
        if (exposure != null) putBoolean("imprint-exposure-enabled", exposure.isChecked)
        val group = root.findViewWithTag<RadioGroup>("imprint-style")
        putInt("imprint-style", (0 until group.childCount).firstOrNull { group.getChildAt(it).id == group.checkedRadioButtonId } ?: 0)
        val placement = root.findViewWithTag<View>("imprint-placement")
        val onEdge = if (placement is RadioGroup) placement.checkedRadioButtonId == placement.getChildAt(1).id
            else (placement as Switch).isChecked
        putInt("imprint-placement", if (onEdge) 1 else 0)
        putInt("imprint-corner", root.findViewWithTag<ImprintCorners>("imprint-corner").selectedItemPosition)
        for (tag in listOf("imprint-size", "imprint-glow")) putInt(tag, root.findViewWithTag<SeekBar>(tag).progress)
        val form = root.findViewWithTag<Form>("imprint-form")
        val values = form.dateDraft
        putString("imprint-date", values.date?.toString())
        putString("imprint-time", values.time?.format(timeFormat))
        // Compatibility for older saved-state consumers; a partial selection is never a full value.
        putString("imprint-datetime", values.dateTime()?.let(ImprintSettings::formatDateTime).orEmpty())
        putBoolean("imprint-manual", values.manual)
        putInt("imprint-scroll", root.findViewWithTag<ScrollView>("imprint-scroll").scrollY)
        putBoolean("imprint-date-error", root.findViewWithTag<TextView>("imprint-date-error").visibility == View.VISIBLE)
        form.picker?.takeIf { it.isShowing }?.let {
            putString("imprint-picker", form.pickerKind)
            putBundle("imprint-picker-state", it.onSaveInstanceState())
        }
    }

    fun show(context: Context, state: EditorState, metadata: PhotoMetadata, draft: Bundle? = null, onPreview: (ImprintSettings?) -> Unit = {}, previewSource: View? = null, onApply: (ImprintSettings) -> Unit): AlertDialog {
        val scroll = ScrollView(context).apply { tag = "imprint-scroll" }
        val title = if (draft?.getBoolean("imprint-date-only") == true) ImprintText.DATE_DIALOG else ImprintText.SETTINGS
        val dialog = AlertDialog.Builder(context).setTitle(title.text(context))
            .setNegativeButton(ImprintText.CANCEL.text(context), null)
            .setPositiveButton(ImprintText.APPLY.text(context), null).create()
        val sample = previewSource?.takeIf { draft?.getBoolean("imprint-date-only") == true }?.apply {
            tag = "imprint-live-sample"
            setBackgroundColor(dev.filmroom.ui.FilmroomPalette.inset)
        }
        val form = build(context, state, metadata, draft, dialog, onPreview, onApply)
        scroll.addView(form)
        if (sample == null) {
            dialog.presentSheet(title.text(context), scroll, .7f)
        } else {
            val config = context.resources.configuration
            val density = context.resources.displayMetrics.density
            fun dp(n: Int) = (n * density).roundToInt()
            val compact = config.screenHeightDp < 500
            val sideBySide = compact && config.screenWidthDp >= 560
            val toggle = form.findViewWithTag<Switch>("imprint-date-switch")
            form.removeView(toggle)
            // Keep the label inside the native switch, so tapping either
            // the text or the thumb toggles the same draft setting.
            toggle.text = ImprintText.SHOW_DATE.text(context)
            toggle.contentDescription = toggle.text
            toggle.switchPadding = dp(8)
            toggle.setTextColor(dev.filmroom.ui.FilmroomPalette.ink)
            toggle.setHorizontallyScrolling(false)
            toggle.maxLines = Int.MAX_VALUE
            val dateRow = form.findViewWithTag<LinearLayout>("imprint-dialog-date-row")
            val switchParams = if (config.fontScale > 1.1f) LinearLayout.LayoutParams(0, -2, 1.3f)
                else LinearLayout.LayoutParams(-2, -2)
            dateRow.addView(toggle, 0, switchParams.apply { marginEnd = dp(12) })
            dateRow.findViewWithTag<Button>("imprint-date-value").gravity = Gravity.END or Gravity.CENTER_VERTICAL
            val heading = TextView(context).apply {
                text = title.text(context)
                gravity = Gravity.CENTER_VERTICAL
                textSize = 19f
                minimumHeight = dp(48)
                isAccessibilityHeading = true
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 650, false)
                setTextColor(dev.filmroom.ui.FilmroomPalette.ink)
            }
            // Reserve the measured controls before sizing the preview. Keep the
            // preview pinned even if large text makes the controls scroll.
            val body = object : LinearLayout(context) {
                override fun onMeasure(w: Int, h: Int) {
                    if (!sideBySide && MeasureSpec.getMode(h) != MeasureSpec.UNSPECIFIED) {
                        val available = MeasureSpec.getSize(h)
                        form.measure(w, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                        val minimum = minOf(dp(96), available * 2 / 5)
                        sample.layoutParams.height = (available - form.measuredHeight).coerceIn(minimum, dp(320))
                    }
                    super.onMeasure(w, h)
                }
            }.apply {
                orientation = if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                if (sideBySide) {
                    addView(sample, LinearLayout.LayoutParams(0, -1, .8f).apply { marginEnd = dp(14) })
                    addView(scroll, LinearLayout.LayoutParams(0, -1, 1f))
                } else {
                    addView(sample, LinearLayout.LayoutParams(-1, dp(96)))
                    addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
                }
            }
            val sheet = LinearLayout(context).apply {
                tag = "no-sheet-scroll"
                orientation = LinearLayout.VERTICAL
                addView(heading, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
            }
            // Use the same anchored cancel/apply row as the recipe sheet.
            // Leave both adjustment rows in view on short phones, while
            // retaining the usual seven-tenths sheet on taller screens.
            val fraction = (560f / config.screenHeightDp.coerceAtLeast(1)).coerceIn(.70f, .86f)
            dialog.presentSheet(null, sheet, fraction, fixedHeight = true)
        }
        return dialog
    }

    /** A radio group keeps accessibility, mutual exclusion and state restoration intact. */
    private class StyleGrid(context: Context) : RadioGroup(context) {
        private var columns = 2
        private var cellHeight = 0
        private val gap = (6 * resources.displayMetrics.density).roundToInt()
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val width = MeasureSpec.getSize(widthSpec)
            columns = if (width >= 276*resources.displayMetrics.density && resources.configuration.fontScale <= 1.15f) 4 else 2
            val cellWidth = ((width - (columns-1)*gap) / columns).coerceAtLeast(1)
            val cell = MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY)
            cellHeight = 0
            for (i in 0 until childCount) {
                val v = getChildAt(i) as RadioButton
                // A split sheet or an inset window can be much narrower than the screen.
                val glyph = v.compoundDrawables[1] as? android.graphics.drawable.BitmapDrawable
                if (glyph != null) {
                    val limit = (cellWidth - v.paddingLeft - v.paddingRight).coerceAtLeast(1)
                    val bitmap = glyph.bitmap
                    val fit = minOf(limit, (minOf(104, bitmap.width) * resources.displayMetrics.density).roundToInt())
                    if (glyph.bounds.width() != fit) {
                        glyph.setBounds(0, 0, fit, (fit.toDouble() * bitmap.height / bitmap.width).roundToInt())
                        v.setCompoundDrawables(null, glyph, null, null)
                    }
                }
                v.measure(cell, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                cellHeight = maxOf(cellHeight, v.measuredHeight)
            }
            setMeasuredDimension(width, if (columns == 4) cellHeight else 2 * cellHeight + gap)
        }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            for (i in 0 until childCount) {
                val v = getChildAt(i)
                val x = (i % columns) * (v.measuredWidth + gap)
                val y = (i / columns) * (cellHeight + gap)
                v.layout(x, y, x + v.measuredWidth, y + cellHeight)
            }
        }
    }

    private fun build(
        context: Context, state: EditorState, metadata: PhotoMetadata, draft: Bundle?, dialog: AlertDialog,
        onPreview: (ImprintSettings?) -> Unit, onApply: (ImprintSettings) -> Unit,
    ): Form {
        val dateOnly = draft?.getBoolean("imprint-date-only") == true
        val old = state.imprint
        // The dialog and renderer must agree on the exact current layout. This is a
        // metadata-only snapshot: no atlas decoding or disk I/O occurs on Main.
        val border=if(state.activeIndependentBorder!=null)runCatching{
            state.independentSnapshot(1280,960,1280,960)
        }.getOrNull() else if (state.filmBorder) runCatching {
            dev.filmroom.border.BorderCatalog.snapshot(state.frameStock, 1280, 960, 1280, 960,
                state.composition, state.negativeWhiteHoles, state.outputRoute,
                state.effectiveMediumFormat, state.effectiveMediumPortrait)
        }.getOrNull() else null
        val exposureSupported = ImprintPlan.exposureSupported(border)
        val edgeDateSupported = ImprintPlan.edgeDateSupported(border)
        // Keep the framework hierarchy intact: clock-mode actions live inside TimePicker, and
        // wrapping it in scroll views can mismeasure/clip those actions. Use native spinners when
        // a calendar/clock would not fit comfortably instead of making users pan the picker.
        val configuration = context.resources.configuration
        val compactPicker = configuration.screenWidthDp < 360 || configuration.screenHeightDp < 480 || configuration.fontScale > 1.35f
        val pickerTheme = if (compactPicker) dev.filmroom.R.style.ImprintCompactPickerTheme else 0
        fun t(key: ImprintText) = key.text(context)
        fun dp(n: Int) = (context.resources.displayMetrics.density * n + .5f).toInt()
        val original = metadata.imprintDateTime()
        val values = restoreDateDraft(draft, ImprintContent.displayDateTime(metadata, old), old.manualDateTime != null)
        val form = Form(context, values).apply {
            tag = "imprint-form"
            orientation = LinearLayout.VERTICAL
            val side = 0
            setPadding(side, if (dateOnly) 0 else dp(8), side, if (dateOnly) 0 else dp(12))
        }
        fun mounted() = dialog.isShowing
        val exposure = if (dateOnly) null else Switch(context).apply {
            useFilmroomStyle()
            tag = "imprint-exposure-switch"; text = t(ImprintText.EXPOSURE)
            textSize = 14f; minimumHeight = dp(48)
            isChecked = draft?.getBoolean("imprint-exposure-enabled", old.exposure) ?: old.exposure
            // Keep the saved preference without offering unavailable film-edge edits.
            isEnabled = exposureSupported; alpha = if (isEnabled) 1f else .38f
        }.also { form.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        val exposureSettings = if (dateOnly) null else TextView(context).apply {
            tag = "imprint-exposure-preview"; textSize = 14f
            setTextColor(dev.filmroom.ui.FilmroomPalette.muted)
            setPadding(0, dp(4), 0, dp(12))
            val supported = exposureSupported
            text = if (!supported) t(ImprintText.INACTIVE) else
                ImprintContent.from(metadata, old.copy(exposure = true)).fields.joinToString("   ") { it.text }
                    .ifEmpty { t(ImprintText.NO_EXPOSURE) }
        }.also { form.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        val dateEnabled = Switch(context).apply {
            useFilmroomStyle()
            tag = "imprint-date-switch"; text = t(ImprintText.DATE)
            textSize = 14f; minimumHeight = dp(48)
            isChecked = draft?.getBoolean("imprint-date-enabled", old.dateEnabled) ?: old.dateEnabled
        }.also { form.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        // Keep hidden drafts intact so toggling off/on never resets a style, date or 120 placement.
        val column = LinearLayout(context).apply {
            tag = "imprint-date-settings"; orientation = LinearLayout.VERTICAL
        }.also { form.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        fun label(text: String) = TextView(context).apply {
            this.text = text; textSize = 14f
            setTextColor(dev.filmroom.ui.FilmroomPalette.muted)
            setPadding(0, dp(10), 0, dp(3))
        }.also { column.addView(it) }
        fun action(tagName: String) = Button(context).apply {
            tag = tagName; isAllCaps = false; textSize = 14f
            minHeight = dp(48); minimumHeight = dp(48)
            maxLines = Int.MAX_VALUE; ellipsize = null; setHorizontallyScrolling(false)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }.also { column.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }) }

        if (!dateOnly) label(t(ImprintText.DATE_STYLE))
        val sampleNote = label("").apply { tag = "imprint-style-sample" }
        // Radio choices are always visible; thumbnails use the same bounded glyph renderer as export.
        val group = if (dateOnly) StyleGrid(context) else RadioGroup(context)
        group.tag = "imprint-style"
        column.addView(group, LinearLayout.LayoutParams(-1,-2))
        val names = listOf(ImprintText.SEGMENT, ImprintText.DOT, ImprintText.STROKE, ImprintText.KANJI)
        val buttons = names.map { key -> HapticRadioButton(context).apply {
            id = View.generateViewId(); text = t(key); textSize = 14f; minHeight = dp(48)
            maxLines = Int.MAX_VALUE; ellipsize = null; setHorizontallyScrolling(false)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            compoundDrawablePadding = dp(8)
            if (dateOnly) {
                textSize = 11f
                contentDescription = t(key)
                text = t(key).substringAfter(" · ")
                gravity = Gravity.CENTER
                setPadding(dp(3), dp(6), dp(3), dp(6))
                compoundDrawablePadding = dp(3)
                buttonDrawable = null
                fun tile(selected: Boolean) = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(dev.filmroom.ui.FilmroomPalette.inset)
                    setStroke(dp(1),if (selected) dev.filmroom.ui.FilmroomPalette.accent else dev.filmroom.ui.FilmroomPalette.divider)
                }
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_checked), tile(true))
                    addState(intArrayOf(), tile(false))
                }
            }
            group.addView(this, RadioGroup.LayoutParams(-1, -2).apply { bottomMargin = dp(if (dateOnly) 0 else 10) })
        } }
        val initialStyle = (draft?.getInt("imprint-style", styles.indexOf(old.selectedDateStyle)) ?: styles.indexOf(old.selectedDateStyle)).coerceIn(styles.indices)
        group.check(buttons[initialStyle].id)
        if (!dateOnly) label(t(ImprintText.DATE))
        val dateRow = LinearLayout(context).apply {
            tag = "imprint-dialog-date-row"
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        column.addView(dateRow, if (dateOnly) 0 else -1, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        val dateValue = action("imprint-date-value").apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            // The adjacent icon keeps a full touch target; the date wraps on narrow screens.
            minWidth = 0; minimumWidth = 0
            if (dateOnly) {
                setPadding(0,0,0,0)
                background = null
                textSize = 14f
            }
        }
        column.removeView(dateValue)
        dateRow.addView(dateValue, LinearLayout.LayoutParams(0, -2, 1f))
        val restore = ImageButton(context).apply {
            tag = "imprint-restore-capture"
            setImageResource(dev.filmroom.R.drawable.ic_restore_capture_date)
            // Keep the adjacent secondary action visually light, without a second filled box.
            // The framework ripple still supplies pressed/focused feedback across the 48dp target.
            val ripple = android.util.TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)) {
                setBackgroundResource(ripple.resourceId)
            }
            imageTintList = android.content.res.ColorStateList.valueOf(dev.filmroom.ui.FilmroomPalette.muted)
            contentDescription = t(ImprintText.RESTORE_CAPTURE)
            tooltipText = contentDescription
            minimumWidth = dp(48); minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        dateRow.addView(restore, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
        val error = label(t(ImprintText.INVALID_DATE_TIME)).apply {
            tag = "imprint-date-error"; visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var showDateError = draft?.getBoolean("imprint-date-error", false) ?: false

        // Placement is a 120-only option, separate from the date imprint master switch.
        // Retain the saved preference while hidden so changing format does not erase it.
        var onEdge = (draft?.getInt("imprint-placement", ImprintSettings.PLACEMENTS.indexOf(old.datePlacement))
            ?: ImprintSettings.PLACEMENTS.indexOf(old.datePlacement)) == 1
        val placement = if (dateOnly) RadioGroup(context).apply {
            orientation = LinearLayout.HORIZONTAL
            contentDescription = t(ImprintText.PLACEMENT)
            val labels = listOf(dev.filmroom.R.string.border_panel_date_photo, dev.filmroom.R.string.border_panel_date_edge)
            labels.forEachIndexed { index, labelId ->
                addView(HapticRadioButton(context).apply {
                    id = View.generateViewId()
                    tag = "imprint-placement:" + ImprintSettings.PLACEMENTS[index]
                    text = context.getString(labelId)
                    textSize = 12f
                    buttonDrawable = null
                    gravity = Gravity.CENTER
                    setPadding(0,0,0,0)
                    val active = intArrayOf(android.R.attr.state_checked)
                    setTextColor(android.content.res.ColorStateList(arrayOf(active, intArrayOf()),
                        intArrayOf(dev.filmroom.ui.FilmroomPalette.accent,dev.filmroom.ui.FilmroomPalette.muted)))
                    background = android.graphics.drawable.StateListDrawable().apply {
                        addState(active,android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(16).toFloat()
                            setColor(dev.filmroom.ui.FilmroomPalette.raised)
                        })
                    }
                    minimumHeight = dp(42)
                }, RadioGroup.LayoutParams(0, -2, 1f))
            }
            check(getChildAt(if (onEdge) 1 else 0).id)
        } else Switch(context).apply {
            useFilmroomStyle()
            text = t(ImprintText.ON_EDGE)
            contentDescription = t(ImprintText.PLACEMENT) + " · " + t(ImprintText.ON_EDGE)
            textSize = 14f; minimumHeight = dp(48)
            setPadding(0, dp(10), 0, dp(3))
            isChecked = onEdge
        }
        placement.tag = "imprint-placement"
        placement.visibility = if (edgeDateSupported) View.VISIBLE else View.GONE
        // The first row now includes the date switch. Keep the optional 120
        // placement controls below it on phones and beside-preview layouts.
        if (dateOnly && configuration.screenWidthDp >= 520 && configuration.screenHeightDp >= 500 &&
            configuration.fontScale <= 1.15f) {
            dateRow.addView(placement, LinearLayout.LayoutParams(0, -2, 1.1f))
        } else column.addView(placement, if (dateOnly) 1 else -1, LinearLayout.LayoutParams(-1,-2))
        val corner = ImprintCorners(context, listOf(ImprintText.BR, ImprintText.BL, ImprintText.TR, ImprintText.TL).map(::t),
            draft?.getInt("imprint-corner", ImprintSettings.CORNERS.indexOf(old.corner)) ?: ImprintSettings.CORNERS.indexOf(old.corner))
        column.addView(corner, -1, -2)
        fun slider(key: ImprintText, start: Int, tagName: String): SeekBar {
            val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false }
            column.addView(row,-1,-2)
            row.addView(TextView(context).apply {
                tag = "$tagName-label"
                text = t(key)
                setTextColor(dev.filmroom.ui.FilmroomPalette.muted)
                textSize = 14f
            }, LinearLayout.LayoutParams(0, -2, 1.6f))
            val seek = SeekBar(context).apply {
                tag = tagName; contentDescription = t(key); max = 100
                progress = (draft?.getInt(tagName, start) ?: start).coerceIn(0, 100)
            }
            // AbsSeekBar can measure to just the thumb height under WRAP_CONTENT.
            // Give the actual interactive view a full row, not just its parent.
            row.addView(seek, LinearLayout.LayoutParams(0, dp(48), 4f))
            val number = TextView(context).apply {
                tag = "$tagName-number"
                textSize = 14f
                gravity = Gravity.END
                setTextColor(dev.filmroom.ui.FilmroomPalette.accent)
            }
            val valueWidth = maxOf(dp(46), number.paint.measureText("888%").roundToInt() + dp(4))
            row.addView(number, valueWidth, -2)
            return seek
        }
        val size = slider(ImprintText.SIZE, ((old.size - .6) * 100).roundToInt(), "imprint-size")
        val sizeTip = label(t(ImprintText.EDGE_SIZE_FIXED)).apply {
            tag = "imprint-size-tip"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val glow = slider(ImprintText.GLOW, (old.glow * 100).roundToInt(), "imprint-glow")
        fun settings(): ImprintSettings = old.copy(
            dateStyle = styles[buttons.indexOfFirst { it.isChecked }.coerceAtLeast(0)].let {
                if (!dateEnabled.isChecked && old.dateStyle == "off" && it == old.selectedDateStyle) "off" else it
            },
            dateEnabled = dateEnabled.isChecked,
            exposure = if (exposureSupported && exposure != null) exposure.isChecked else old.exposure,
            corner = ImprintSettings.CORNERS[corner.selectedItemPosition],
            size = if (size.progress == ((old.size - .6) * 100).roundToInt()) old.size else (60 + size.progress) / 100.0,
            glow = if (glow.progress == (old.glow * 100).roundToInt()) old.glow else glow.progress / 100.0,
            datePlacement = if (onEdge) "edge" else "photo",
            manualDateTime = if (values.manual) values.dateTime()?.let(ImprintSettings::formatDateTime) ?: old.manualDateTime else null
        )
        var adjusting = false
        var lastPreviewKey: String? = null
        fun refresh() {
            exposureSettings?.visibility = if (exposure?.isChecked == true) View.VISIBLE else View.GONE
            column.visibility = if (dateOnly || dateEnabled.isChecked) View.VISIBLE else View.GONE
            // Edge dates have a fixed 120 placement. Keep the user's photo corner intact.
            val photoPositionEnabled = !edgeDateSupported || !onEdge
            if (!adjusting) {
                size.isEnabled = photoPositionEnabled
                size.alpha = if (photoPositionEnabled) 1f else .4f
                size.tooltipText = if (photoPositionEnabled) null else t(ImprintText.EDGE_SIZE_FIXED)
                column.findViewWithTag<TextView>("imprint-size-label").apply {
                    isEnabled = photoPositionEnabled
                    alpha = if (photoPositionEnabled) 1f else .4f
                }
                if (dateOnly) {
                    corner.visibility = if (photoPositionEnabled) View.VISIBLE else View.GONE
                    (size.parent as View).visibility = corner.visibility
                }
                sizeTip.visibility = if (photoPositionEnabled || dateOnly) View.GONE else View.VISIBLE
                corner.isEnabled = photoPositionEnabled
                corner.alpha = if (photoPositionEnabled) 1f else .4f
                column.findViewWithTag<TextView>("imprint-corner-label").apply {
                    isEnabled = photoPositionEnabled
                    alpha = if (photoPositionEnabled) 1f else .4f
                }
            }
            column.findViewWithTag<TextView>("imprint-size-number").text = "${size.progress + 60}%"
            column.findViewWithTag<TextView>("imprint-glow-number").text = "${glow.progress}%"
            val dateTime = values.dateTime()
            dateValue.text = (if (dateOnly) "" else t(ImprintText.DATE) + " · ") + (values.date?.toString() ?: t(ImprintText.CHOOSE_DATE))
            dateValue.contentDescription = dateValue.text
            error.visibility = if (showDateError && values.manual && dateTime == null) View.VISIBLE else View.GONE
            // Preview and output share the same date-only lettering.
            val sample = values.date ?: sampleDate
            sampleNote.text = if (dateTime == null) t(ImprintText.STYLE_SAMPLE) + " · " + sample else ""
            sampleNote.visibility = if (dateTime == null) View.VISIBLE else View.GONE
            // Opening the editor must honor both master switches. An invalid manual date
            // suppresses only the date, never falls back to the previously committed date.
            onPreview(settings().let { if (values.manual && dateTime == null) it.copy(dateEnabled = false) else it })
            if (dateOnly && adjusting) return
            val key = "$sample|${glow.progress}"
            if (lastPreviewKey == key) return
            lastPreviewKey = key
            buttons.forEachIndexed { i, button ->
                val text = ImprintContent.formatDate(sample, styles[i])
                val drawable = text?.let {
                    // Fixed 20px lettering bounds all four previews independently of photo dimensions.
                    val raster = ImprintRaster.create(it, styles[i], 20.0, glow.progress / 100.0, ImprintTone.forFilm(state.isMonochromeFilm))
                    val bitmap = Bitmap.createBitmap(raster.width, raster.height, Bitmap.Config.ARGB_8888)
                    val row = IntArray(raster.width)
                    for (y in 0 until raster.height) {
                        raster.writeArgbRow(y, row)
                        bitmap.setPixels(row, 0, raster.width, 0, y, raster.width, 1)
                    }
                    android.graphics.drawable.BitmapDrawable(context.resources, bitmap).apply {
                        val maxDp = if (dateOnly) 104 else (configuration.screenWidthDp - 100).coerceIn(80, 210)
                        val width = dp(minOf(maxDp, raster.width))
                        setBounds(0, 0, width, (width.toDouble() * raster.height / raster.width).roundToInt())
                    }
                }
                if (dateOnly) button.setCompoundDrawables(null, drawable, null, null)
                else button.setCompoundDrawables(null, null, null, drawable)
                button.contentDescription = t(names[i]) + ": " + (text ?: t(ImprintText.MISSING))
            }
        }
        fun openPicker(kind: String, savedState: Bundle? = null) {
            if (!mounted() || (!dateOnly && !dateEnabled.isChecked) || form.picker?.isShowing == true) return
            val picker: AlertDialog = if (kind == "date") {
                // These fixed seeds position an unselected picker, never replace missing metadata.
                val seed = values.date ?: sampleDate
                DatePickerDialog(context, pickerTheme, { _, year, month, day ->
                    if (mounted() && form.picker?.isShowing == true) {
                        val chosen = runCatching { LocalDate.of(year, month + 1, day) }.getOrNull()
                        if (chosen != null && chosen.year in 1..9999) {
                            values.date = chosen; values.time = values.time ?: LocalTime.MIDNIGHT; values.manual = true; dateEnabled.isChecked = true; refresh()
                        }
                    }
                }, seed.year, seed.monthValue - 1, seed.dayOfMonth).apply {
                    // The presentation model accepts 0001–9999, not the default 1900–2100 picker range.
                    datePicker.minDate = GregorianCalendar().apply { clear(); set(1, 0, 1) }.timeInMillis
                    datePicker.maxDate = GregorianCalendar().apply { clear(); set(9999, 11, 31) }.timeInMillis
                    datePicker.updateDate(seed.year, seed.monthValue - 1, seed.dayOfMonth)
                    // DatePicker's native header starts from the process locale, unlike its
                    // context-localized month grid. Synchronize only this widget to the app locale.
                    datePicker.dispatchConfigurationChanged(android.content.res.Configuration(context.resources.configuration))
                    setTitle(t(ImprintText.CHOOSE_DATE))
                    setButton(AlertDialog.BUTTON_POSITIVE, t(ImprintText.SELECT), this)
                    setButton(AlertDialog.BUTTON_NEGATIVE, t(ImprintText.CANCEL), this)
                }
            } else return
            form.picker = picker
            form.pickerKind = kind
            picker.setOnDismissListener {
                if (form.picker === picker) { form.picker = null; form.pickerKind = null }
            }
            savedState?.let(picker::onRestoreInstanceState)
            picker.show()
        }
        dateValue.setOnClickListener {
            if (mounted() && dateEnabled.isChecked && form.picker?.isShowing != true) it.haptic()
            openPicker("date")
        }
        restore.setOnClickListener {
            if (values.manual || showDateError) it.haptic(Haptic.DETENT)
            values.date = original?.toLocalDate(); values.time = original?.toLocalTime()
            values.manual = false; showDateError = false; refresh()
        }
        exposure?.setOnCheckedChangeListener { button, checked ->
            if (!button.isEnabled) {
                if (checked != old.exposure) button.isChecked = old.exposure
                return@setOnCheckedChangeListener
            }
            button.haptic()
            refresh()
        }
        dateEnabled.setOnCheckedChangeListener { button, checked ->
            button.haptic()
            if (!checked) { form.dismissPicker(); showDateError = false }
            refresh()
        }
        group.setOnCheckedChangeListener { _, _ ->
            if (dateOnly) dateEnabled.isChecked = true
            refresh()
        }
        when (placement) {
            is RadioGroup -> placement.setOnCheckedChangeListener { group, checked ->
                onEdge = group.getChildAt(1).id == checked
                dateEnabled.isChecked = true
                refresh()
            }
            is Switch -> placement.setOnCheckedChangeListener { button, checked ->
                button.haptic()
                onEdge = checked
                refresh()
            }
        }
        form.interrupted = { adjusting = false }
        fun bindSlider(bar: SeekBar, neutral: Int) {
            val detents = HapticDetents(0, bar.max, 5, neutral)
            var previous = bar.progress
            bar.setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (dateOnly && fromUser) dateEnabled.isChecked = true
                    if (fromUser) detents.move(bar, previous, value, discrete = !adjusting)
                    previous = value
                    refresh()
                }
                override fun onStartTrackingTouch(bar: SeekBar) { adjusting = true }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    adjusting = false
                    if (dateOnly) refresh()
                }
            })
        }
        bindSlider(size, 40)
        bindSlider(glow, 100)
        corner.onChange = {
            if (dateOnly) dateEnabled.isChecked = true
            refresh()
        }
        refresh()
        dialog.setOnDismissListener { form.dismissPicker(); onPreview(null) }
        dialog.setOnShowListener {
            val scroll = form.parent as ScrollView
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val dateTime = values.dateTime()
                // Missing source date is valid; a manual override must contain a selected date.
                if (dateEnabled.isChecked && values.manual && dateTime == null) {
                    showDateError = true; refresh()
                    val missingControl = dateValue
                    missingControl.requestFocus()
                    val bounds = android.graphics.Rect()
                    dateValue.getDrawingRect(bounds)
                    scroll.offsetDescendantRectToMyCoords(dateValue, bounds)
                    scroll.smoothScrollTo(0, bounds.top)
                    error.announceForAccessibility(error.text)
                    return@setOnClickListener
                }
                it.haptic(Haptic.CONFIRM)
                onApply(settings())
                dialog.dismiss()
            }
            scroll.post {
                if (dialog.isShowing) {
                    scroll.scrollTo(0, draft?.getInt("imprint-scroll", 0) ?: 0)
                    draft?.getString("imprint-picker")?.takeIf { it == "date" }?.let {
                        openPicker(it, draft.getBundle("imprint-picker-state"))
                    }
                }
            }
        }
        return form
    }
}
