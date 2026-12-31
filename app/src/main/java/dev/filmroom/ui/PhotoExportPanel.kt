package dev.filmroom.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.view.Gravity
import android.view.View
import android.widget.*
import dev.filmroom.R
import dev.filmroom.border.BorderExportPolicy
import dev.filmroom.export.ExportGeometry
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.io.PhotoException
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState

/** Offers distinct source sizes only. The visible dimensions, however, include crop and border. */
internal data class ExportSizeChoice(val label: String, val edge: Int?, val dimensions: String, val available: Boolean)

internal fun exportSizeChoices(photo: PhotoSource, parameters: EditorState, format: ExportFormat): List<ExportSizeChoice> {
    val largest = maxOf(photo.originalWidth,photo.originalHeight)
    val options = buildList<Pair<Int?,Int>> {
        if (largest > 2560) add(2560 to R.string.text_6bea77acefb3)
        if (largest > 4096) add(4096 to R.string.flow_larger)
        add(null to R.string.text_f60066ec4bbf)
    }
    return options.map { (edge, label) ->
        val size = edge?.let { photo.outputSize(it) }
        val width = size?.width ?: photo.originalWidth
        val height = size?.height ?: photo.originalHeight
        val name = L10n.text(label)
        val geometry = try {
            ExportGeometry.freeze(parameters,width,height,photo.originalWidth,photo.originalHeight)
        } catch (_: IllegalArgumentException) { null }
        catch (_: PhotoException) { null }
        catch (_: IllegalStateException) { null }
        if (geometry == null) {
            ExportSizeChoice(name,edge,"—",false)
        } else {
            val allowed = try {
                geometry.border?.let { BorderExportPolicy.validate(it,format) }
                true
            } catch (_: PhotoException) { false }
            ExportSizeChoice(name,edge,"${geometry.outputWidth} × ${geometry.outputHeight}",allowed)
        }
    }
}

internal fun Activity.showPhotoExportPanel(
    photo: PhotoSource,
    parameters: EditorState,
    rendered: Bitmap?,
    formats: List<ExportFormat>,
    notificationRow: View?,
    onDismiss: () -> Unit,
    onExport: (ExportFormat, Int?, Int, String) -> Unit,
): AlertDialog = renderPhotoPanel(photo, parameters, rendered, formats, notificationRow, null, onDismiss, onExport)

internal fun runBatchPhotoPanel(
    host: Activity, photo: PhotoSource, parameters: EditorState, formats: List<ExportFormat>,
    notificationRow: View?, picker: BatchExportPicker, onDismiss: () -> Unit,
    onExport: (ExportFormat, Int?, Int, String) -> Unit
) = host.renderPhotoPanel(photo, parameters, null, formats, notificationRow, picker, onDismiss, onExport)

private fun Activity.renderPhotoPanel(
    photo: PhotoSource, parameters: EditorState, rendered: Bitmap?, formats: List<ExportFormat>,
    notificationRow: View?, picker: BatchExportPicker?, onDismiss: () -> Unit,
    onExport: (ExportFormat, Int?, Int, String) -> Unit
): AlertDialog {
    val host = this
    val ui = ExportPanelViews(host)
    fun dp(n: Int) = ui.dp(n)
    fun copy(id: Int) = L10n.text(id)
    fun formatName(f: ExportFormat) = when (f) {
        ExportFormat.JPEG -> "JPEG"
        ExportFormat.PNG -> "PNG"
        ExportFormat.TIFF16 -> "TIFF"
        ExportFormat.ULTRA_HDR -> "Ultra HDR"
    }
    val draft = picker?.draft
    var format = draft?.format?.takeIf { it in formats } ?: formats.first()
    var quality = draft?.quality ?: 95
    val spaces = listOf("sRGB","Display P3","Adobe RGB (1998)")
    var space = (draft?.space ?: parameters.outputColorSpace).takeIf { it in spaces } ?: spaces.first()
    val body = ui.column()
    val lead = ui.lead()
    // An independent small copy avoids retaining or recycling the editor-owned preview.
    rendered?.takeUnless { it.isRecycled }?.let { source ->
        val factor = minOf(1.0, dp(96).toDouble()/maxOf(source.width,source.height))
        val small = try {
            Bitmap.createScaledBitmap(source,maxOf(1,(factor*source.width).toInt()),maxOf(1,(factor*source.height).toInt()),true)
        } catch (_: OutOfMemoryError) { null }
        lead.show(small)
    }
    lead.title.tag = "export-summary"
    if (picker == null) body.addView(lead.root) else picker.attach(body)
    body.addView(ui.label(copy(R.string.text_42a85b8d8038),13f,ui.muted).apply { setPadding(0,dp(6),0,dp(8)) })
    val segments = object : RadioGroup(host) {
        private var cellWidth = 0
        private var cellHeight = 0
        override fun onMeasure(w: Int, h: Int) {
            val available = MeasureSpec.getSize(w) - paddingLeft - paddingRight
            val totalWeight = (0 until childCount).sumOf { (getChildAt(it).layoutParams as RadioGroup.LayoutParams).weight.toDouble() }
            val useGrid = childCount > 2 && available > 0 && (0 until childCount).any { index ->
                val choice = getChildAt(index) as RadioButton
                val portion = (choice.layoutParams as RadioGroup.LayoutParams).weight / totalWeight
                choice.paint.measureText(choice.text.toString()) + dp(6) > portion * available
            }
            if (!useGrid) {
                cellWidth = 0
                return super.onMeasure(w,h)
            }
            // Keep a single accessibility radio group when four labels need two rows.
            cellWidth = (available / 2).coerceAtLeast(1)
            cellHeight = 0
            for (i in 0 until childCount) {
                val choice = getChildAt(i)
                choice.measure(MeasureSpec.makeMeasureSpec(cellWidth,MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED))
                cellHeight = maxOf(cellHeight, choice.measuredHeight)
            }
            setMeasuredDimension(MeasureSpec.getSize(w),paddingTop+((childCount+1)/2)*cellHeight+paddingBottom)
        }
        override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
            if (cellWidth == 0) return super.onLayout(changed,l,t,r,b)
            for (i in 0 until childCount) {
                val x = paddingLeft + (i%2)*cellWidth
                val y = paddingTop + (i/2)*cellHeight
                getChildAt(i).layout(x,y,x+cellWidth,y+cellHeight)
            }
        }
    }.apply {
        orientation = RadioGroup.HORIZONTAL
        background = ui.shape(0xff161616.toInt(),12)
        setPadding(dp(4),dp(4),dp(4),dp(4))
    }
    // Give the long Ultra HDR label more room where a single row fits.
    val formatButtons = formats.map { value ->
        HapticRadioButton(host).apply {
            id = View.generateViewId()
            text = formatName(value)
            textSize = 13f
            setButtonDrawable(null)
            setSingleLine(false)
            gravity = Gravity.CENTER
            setPadding(dp(2),dp(6),dp(2),dp(6))
            minHeight = dp(42)
            setOnCheckedChangeListener { button, selected ->
                button.background = if (selected) ui.shape(0xff3d352c.toInt(),9) else null
                button.setTextColor(if (selected) ui.accent else ui.muted)
            }
            setTextColor(ui.muted)
        }.also {
            segments.addView(it,RadioGroup.LayoutParams(0,-1,if(value==ExportFormat.ULTRA_HDR)1.55f else 1f))
        }
    }
    segments.check(formatButtons[formats.indexOf(format)].id)
    body.addView(segments, LinearLayout.LayoutParams(-1,-2))
    val formatNote = ui.hint("")
    body.addView(formatNote)
    val qualityValue = ui.label(quality.toString(),14f,ui.accent)
    val qualityBox = ui.column().apply {
        setPadding(0,dp(15),0,dp(5))
        addView(LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.label(copy(R.string.flow_quality)),LinearLayout.LayoutParams(0,-2,1f))
            addView(qualityValue)
        })
    }
    val detents = HapticDetents(1,100,5,quality)
    val seek = SeekBar(host).apply {
        max = 99
        progress = quality - 1
        minimumHeight = dp(48)
        contentDescription = copy(R.string.text_8cfce0f46112)
        progressTintList = ColorStateList.valueOf(ui.accent)
        thumbTintList = ColorStateList.valueOf(ui.accent)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var touching = false
            override fun onStartTrackingTouch(seek: SeekBar) { touching = true }
            override fun onStopTrackingTouch(seek: SeekBar) { touching = false }
            override fun onProgressChanged(seek: SeekBar, value: Int, user: Boolean) {
                val next = value + 1
                if (user) detents.move(seek,quality,next,discrete = !touching)
                quality = next
                draft?.quality = next
                qualityValue.text = next.toString()
                seek.contentDescription = L10n.text(R.string.text_59df7ac272da,next)
            }
        })
    }
    qualityBox.addView(seek)
    body.addView(qualityBox)
    val colorHeader = ui.disclosure(copy(R.string.flow_space))
    val sizeHeader = ui.disclosure(copy(R.string.text_4a7b0d4654d7))
    colorHeader.root.tag = "export-space-toggle"
    sizeHeader.root.tag = "export-size-toggle"
    val colors = RadioGroup(host).apply { visibility = View.GONE }
    val sizes = RadioGroup(host).apply { visibility = View.GONE }
    val colorButtons = spaces.map { value -> ui.choice(value).also { colors.addView(it) } }
    colors.check(colorButtons[spaces.indexOf(space)].id)
    val card = ui.card().apply {
        addView(colorHeader.root)
        addView(colors)
        addView(ui.line())
        addView(sizeHeader.root)
        addView(sizes)
    }
    body.addView(card, LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(7);bottomMargin=dp(4) })
    val sizeNote = ui.hint("")
    body.addView(sizeNote)
    val about = ui.Disclosure(copy(R.string.flow_about),isHelp=true)
    about.title.apply {
        textSize = 13f
        setTextColor(ui.muted)
    }
    val help = ui.hint("").apply { visibility=View.GONE }
    about.root.setOnClickListener {
        it.haptic()
        help.visibility = if (help.visibility==View.VISIBLE) View.GONE else View.VISIBLE
        about.expand(help.visibility==View.VISIBLE)
    }
    body.addView(about.root)
    body.addView(help)
    notificationRow?.let { body.addView(ui.line());body.addView(it) }

    fun expand(target: RadioGroup?) {
        colors.visibility = if (target===colors) View.VISIBLE else View.GONE
        sizes.visibility = if (target===sizes) View.VISIBLE else View.GONE
        sizeHeader.expand(target===sizes)
        colorHeader.expand(target===colors)
    }
    fun toggle(target: RadioGroup) {
        (if (target===sizes) sizeHeader.root else colorHeader.root).haptic()
        expand(if (target.visibility==View.VISIBLE) null else target)
    }
    sizeHeader.root.setOnClickListener { toggle(sizes) }
    colorHeader.root.setOnClickListener { toggle(colors) }

    fun availableSizes() = picker?.choices(format) ?: exportSizeChoices(photo,parameters,format)
    var choices = availableSizes()
    val sizeButtons = mutableListOf<RadioButton>()
    var selected: Int? = choices.indexOfLast { it.edge == null && it.available }.takeIf { it >= 0 }
    var requestedEdge: Int? = draft?.edge
    if (requestedEdge != null) selected = choices.indexOfFirst { it.edge == requestedEdge && it.available }
        .takeIf { it >= 0 } ?: selected
    val title = copy(if (picker == null) R.string.text_cef4e28b1774 else R.string.batch_save_title)
    val dialog = AlertDialog.Builder(host).setTitle(title)
        .setNegativeButton(copy(R.string.text_2cd0f3be8738),null)
        .setPositiveButton(copy(R.string.text_d14f6e1f0a6f),null)
        .setOnDismissListener { onDismiss() }
        .create()
    fun refresh() {
        val current = selected?.let { choices.getOrNull(it) }?.takeIf { it.available }
        val pending = copy(R.string.flow_wait_size)
        lead.title.text = formatName(format)+"  ·  "+(current?.dimensions ?: pending)
        lead.description.text = space+"  /  "+copy(if (format==ExportFormat.TIFF16) R.string.flow_download else R.string.flow_new_file)
        colorHeader.value.text = space
        sizeHeader.value.text = current?.label ?: pending
        sizeHeader.value.setTextColor(if (current==null) ui.accent else ui.muted)
        val note = when (format) {
            ExportFormat.JPEG -> null
            ExportFormat.PNG -> R.string.flow_png
            ExportFormat.TIFF16 -> R.string.flow_tiff
            ExportFormat.ULTRA_HDR -> R.string.flow_hdr
        }
        formatNote.visibility = if (note==null) View.GONE else View.VISIBLE
        formatNote.text = note?.let { copy(it) }
        qualityBox.visibility = if (format.usesJpegQuality) View.VISIBLE else View.GONE
        sizeNote.visibility = if (current?.edge == null) View.VISIBLE else View.GONE
        sizeNote.text = copy(if (current==null) R.string.flow_blocked else R.string.flow_original)
        sizeNote.setTextColor(if (current==null) ui.accent else ui.muted)
        help.text = listOfNotNull(
            if (picker != null) copy(R.string.batch_save_about) else null,
            when (format) {
                ExportFormat.TIFF16 -> copy(R.string.text_6e539699fdb0)
                ExportFormat.ULTRA_HDR -> copy(R.string.export_ultra_hdr_help)
                else -> null
            },copy(R.string.text_df0877ff9634),copy(R.string.flow_size_help)
        ).joinToString("\n\n")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            if (picker != null) text = L10n.text(R.string.batch_save_go, picker.size)
            isEnabled = current != null && picker?.size != 0
            alpha = if (isEnabled) 1f else .4f
        }
    }
    fun bindSizes() {
        sizes.setOnCheckedChangeListener(null)
        while (sizeButtons.size > choices.size) sizes.removeView(sizeButtons.removeAt(sizeButtons.lastIndex))
        while (sizeButtons.size < choices.size) {
            sizeButtons.add(ui.choice(choices[sizeButtons.size].label).also { sizes.addView(it) })
        }
        choices.forEachIndexed { index, option ->
            sizeButtons[index].apply {
                text = if (option.dimensions.isBlank()) option.label else option.label+" · "+option.dimensions
                isEnabled = option.available
                alpha = if (option.available) 1f else .4f
                setOnClickListener { requestedEdge = option.edge; draft?.edge = requestedEdge; expand(null) }
            }
        }
        selected = selected?.takeIf { choices[it].available }
        sizes.check(selected?.let { sizeButtons[it].id } ?: -1)
        if (selected==null) expand(sizes)
        sizes.setOnCheckedChangeListener { _, checked ->
            selected = sizeButtons.indexOfFirst { it.id==checked && it.isEnabled }.takeIf { it>=0 }
            requestedEdge = selected?.let { choices[it].edge }
            draft?.edge = requestedEdge
            refresh()
        }
    }
    bindSizes()
    picker?.onChange = {
        val edge = requestedEdge
        choices = availableSizes()
        selected = choices.indexOfFirst { it.edge == edge }.takeIf { it >= 0 }
            ?: choices.indexOfFirst { it.edge == null }.takeIf { it >= 0 }
        bindSizes()
        refresh()
    }
    colors.setOnCheckedChangeListener { _, checked ->
        colorButtons.indexOfFirst { it.id==checked }.takeIf { it>=0 }?.let { space = spaces[it]; draft?.space = space }
        refresh()
    }
    colorButtons.forEach { it.setOnClickListener { expand(null) } }
    segments.setOnCheckedChangeListener { _, checked ->
        val index = formatButtons.indexOfFirst { it.id==checked }
        if (index>=0) {
            format = formats[index]
            draft?.format = format
            choices = availableSizes()
            bindSizes()
            refresh()
        }
    }
    dialog.presentSheet(title,body,riseFromBottom = picker != null)
    refresh()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { view ->
        val chosen = selected?.let { choices.getOrNull(it) }?.takeIf { it.available } ?: return@setOnClickListener
        if (!dialog.isShowing || !view.isEnabled) return@setOnClickListener
        view.haptic(Haptic.CONFIRM)
        view.isEnabled = false
        onExport(format,chosen.edge,quality,space)
        dialog.dismiss()
    }
    return dialog
}
