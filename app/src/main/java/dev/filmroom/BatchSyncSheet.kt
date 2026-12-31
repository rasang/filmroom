package dev.filmroom

import android.app.Activity
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.model.EditorState
import dev.filmroom.ui.FilmroomPalette
import kotlin.math.roundToInt

/** Only plain identifiers and selection values live across the Activity boundary.
 * No Bitmap, PhotoSource, Activity, dialog, callback or View is held here. */
internal data class BatchSyncScope(val sourceId: String, val ids: List<String>, val revision: Long)

private class BatchSyncDraft(val scope: BatchSyncScope) {
    val picks = scope.ids.filterTo(linkedSetOf()) { it != scope.sourceId }
    var confirmed = BatchSync.fields.keys.toSet()
    val fields = confirmed.toMutableSet()
    val expanded = mutableSetOf<Int>()
    val position = BatchSyncPosition()
}

internal class BatchSyncSession : ViewModel() {
    private var pending: BatchSyncDraft? = null
    private var generation = 0L
    val active: Boolean get() = pending != null
    val sourceId: String? get() = pending?.scope?.sourceId

    fun abandon() {
        generation++
        pending = null
    }

    fun open(
        activity: Activity, photos: List<BatchPhoto>, scope: BatchSyncScope, restore: Boolean,
        apply: (Map<String, EditorState>) -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val current = photos.firstOrNull { it.id == scope.sourceId }
        if (current == null || photos.size < 2 || photos.map { it.id } != scope.ids) {
            abandon()
            return
        }
        if (pending?.scope != scope) {
            abandon()
            if (restore) return
        }
        if (!restore && pending != null) return
        val draft = pending ?: BatchSyncDraft(scope)
        pending = draft
        val owner = ++generation
        BatchSyncSheet(activity, photos, current, apply, draft, restore) {
            // An old window may finish detaching after the replacement is already visible.
            if (generation == owner) abandon()
        }.show()
    }
}

internal fun openEditorSync(activity: MainActivity, model: EditorViewModel, restore: Boolean = false,
                            sourceId: String = model.currentPhotoId) {
    if (activity.isFinishing || activity.isDestroyed) return
    val session = ViewModelProvider(activity)[BatchSyncSession::class.java]
    val from = if (restore) session.sourceId ?: return else sourceId
    if (!restore) model.settleBatchSelection()
    val state = model.state.value
    if (!state.editable || state.compositionEditing) {
        if (restore) session.abandon()
        return
    }
    val photos = model.batchPhotos
    val activeId = model.currentPhotoId
    val scope = BatchSyncScope(from, photos.map { it.id }, state.batchRevision)
    session.open(activity, photos, scope, restore) { changes ->
        if (model.currentPhotoId == activeId && model.state.value.batchRevision == scope.revision &&
            model.batchPhotos.map { it.id } == scope.ids) model.applyBatchSync(changes, scope.sourceId)
    }
}

internal fun showBatchSync(
    activity: Activity, photos: List<BatchPhoto>, currentId: String,
    onApply: (Map<String, EditorState>) -> Unit,
) {
    val current = photos.firstOrNull { it.id == currentId } ?: return
    if (activity.isFinishing || activity.isDestroyed || photos.size < 2) return
    BatchSyncSheet(activity, photos, current, onApply).show()
}

private val syncAccent = FilmroomPalette.accent
private val syncInk = FilmroomPalette.ink
private val syncMuted = FilmroomPalette.muted
private val syncPanel = Color.rgb(36,36,36)
private val syncCard = Color.rgb(48,48,48)

private class BatchSyncSheet(
    private val activity: Activity,
    private val photos: List<BatchPhoto>,
    private val source: BatchPhoto,
    private val onApply: (Map<String, EditorState>) -> Unit,
    private val selection: BatchSyncDraft = BatchSyncDraft(BatchSyncScope(source.id, photos.map { it.id }, 0L)),
    private val restoring: Boolean = false,
    onDismiss: () -> Unit = {},
) {
    private val motion: BatchSyncMotion = BatchSyncMotion(activity, selection.position, onDismiss) { back() }
    private val targets = photos.filterNot { it.id == source.id }
    private val picks = selection.picks
    private var saved: Set<String>
        get() = selection.confirmed
        set(value) { selection.confirmed = value }
    private val draft = selection.fields
    private val values = BatchSyncValues(activity, source.parameters)
    private val rows = mutableListOf<() -> Unit>()
    private val targetsUi = mutableListOf<() -> Unit>()
    private val compact get() = activity.resources.configuration.screenHeightDp < 490
    private val roomy get() = activity.resources.configuration.screenWidthDp >= 600
    private val summary = label("", 14, syncAccent)
    private val note = label("", 13, syncMuted)
    private val count = label("", 14)
    private val toggle = label("", 14, syncAccent)
    private val applyButton = footerButton(true)
    private val fieldCount = label("", 14, syncMuted)
    private val done = footerButton(true)

    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).roundToInt()
    private fun str(id: Int, vararg args: Any) = activity.getString(id, *args)
    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun label(value: String, size: Int = 15, color: Int = syncInk) = TextView(activity).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = false
    }
    private fun View.onTap(action: () -> Unit) {
        isFocusable = true
        setOnClickListener { action() }
    }
    private fun lp(w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight)
    private fun fill() = lp(0, WRAP_CONTENT, 1f)
    private fun footerButton(primary: Boolean) = label("", 15, if (primary) syncPanel else syncInk).apply {
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = shape(if (primary) syncAccent else Color.rgb(56,56,56),12)
        minimumHeight = dp(48)
    }
    private fun TextView.allow(enabled: Boolean) {
        isEnabled = enabled
        alpha = if (enabled) 1f else .42f
    }
    private fun image(photo: BatchPhoto) = ImageView(activity).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(syncCard,8)
        clipToOutline = true
        val bitmap = photo.thumbnail
        if (bitmap != null && !bitmap.isRecycled) setImageBitmap(bitmap)
        else {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageResource(R.drawable.ic_gallery)
            setColorFilter(syncMuted)
        }
    }
    private fun arrow(angle: Float, size: Int = 17) = ImageView(activity).apply {
        val icon = object : android.graphics.drawable.Drawable() {
            private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = dp(2).toFloat()
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = syncMuted
            }
            private val path = Path()
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                path.reset()
                path.moveTo(w*.24f,h*.38f)
                path.lineTo(w*.5f,h*.64f)
                path.lineTo(w*.76f,h*.38f)
                canvas.drawPath(path,line)
            }
            override fun setAlpha(alpha: Int) { line.alpha = alpha }
            override fun setColorFilter(filter: ColorFilter?) { line.colorFilter = filter }
            @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        setImageDrawable(icon)
        this.rotation = angle
        layoutParams = lp(dp(size), dp(size))
    }

    fun show() {
        addPage(false)
        addPage(true)
        updateTargets()
        updateSummary()
        refresh()
        motion.show(restoring)
    }

    private fun addPage(fields: Boolean) {
        val page = FrameLayout(activity).apply { tag = if (fields) "batch-sync-details" else "batch-sync-photos" }
        val heading = column().apply {
            setBackgroundColor(syncPanel)
            isClickable = true
        }
        val handle = FrameLayout(activity).apply {
            tag = if (fields) "batch-sync-detail-handle" else "batch-sync-handle"
            addView(View(activity).apply { background = shape(Color.rgb(116,116,116), 3) },
                FrameLayout.LayoutParams(dp(37), dp(4), Gravity.CENTER))
        }
        heading.addView(handle, lp(h = dp(if (compact) 18 else 23)))
        val title = row().apply { setPadding(dp(6), 0, dp(6), 0) }
        if (fields) title.addView(arrow(90f, 24).apply {
            tag = "batch-sync-back"
            contentDescription = str(R.string.batch_sync_back)
            setPadding(dp(6),dp(6),dp(6),dp(6))
            onTap { back() }
        }, lp(dp(40), dp(40)))
        title.addView(label(str(if (fields) R.string.batch_sync_pick else R.string.batch_sync_title),18).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(if (fields) 0 else dp(11),0,0,0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, fill())
        if (!fields) title.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(syncInk)
            setPadding(dp(10),dp(10),dp(10),dp(10))
            tag = "batch-sync-close"
            contentDescription = str(R.string.batch_sync_close)
            onTap { motion.dismiss() }
        }, lp(dp(44), dp(44)))
        val titleHeight = dp(if (compact) 42 else 48)
        heading.addView(title, lp(h = titleHeight))
        if (fields) {
            val controls = row().apply { setPadding(dp(19),0,dp(19),0) }
            controls.addView(fieldCount, fill())
            fun action(resId: Int, click: () -> Unit) = label(str(resId),14,syncAccent).apply {
                gravity = Gravity.CENTER
                minimumWidth = dp(44)
                tag = if (resId == R.string.batch_sync_clear) "batch-sync-clear" else "batch-sync-select"
                onTap(click)
            }
            controls.addView(action(R.string.batch_sync_select) { draft.addAll(BatchSync.fields.keys); refresh() }, lp(WRAP_CONTENT, MATCH_PARENT))
            controls.addView(View(activity).apply { setBackgroundColor(Color.DKGRAY) },
                lp(dp(1),dp(12)).apply { setMargins(dp(5),0,dp(5),0) })
            controls.addView(action(R.string.batch_sync_clear) { draft.clear(); refresh() }, lp(WRAP_CONTENT, MATCH_PARENT))
            heading.addView(controls, lp(h = dp(if (compact) 34 else 41)))
        }
        val body = column()
        if (fields) buildFields(body) else buildTargets(body)
        val list = ScrollView(activity).apply {
            tag = if (fields) "batch-sync-fields" else "batch-sync-targets"
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val actions = row().apply { setPadding(0,dp(10),0,dp(if (compact) 8 else 14)) }
        if (fields) {
            done.tag = "batch-sync-done"
            done.onTap {
                if (draft.isNotEmpty()) {
                    saved = draft.toSet()
                    updateSummary()
                    back()
                }
            }
            actions.addView(done, fill())
        } else {
            actions.addView(footerButton(false).apply {
                tag = "batch-sync-cancel"
                text = str(R.string.text_2cd0f3be8738)
                onTap { motion.dismiss() }
            }, fill().apply { rightMargin = dp(9) })
            applyButton.tag = "batch-sync-apply"
            applyButton.onTap { commit() }
            actions.addView(applyButton, lp(0,WRAP_CONTENT,1.48f))
        }
        val under = column().apply {
            setPadding(dp(17),0,dp(17),0)
            addView(list, lp(MATCH_PARENT, 0, 1f))
            addView(actions, lp())
        }
        page.addView(under, FrameLayout.LayoutParams(MATCH_PARENT,MATCH_PARENT).apply {
            topMargin = (0 until heading.childCount).sumOf { heading.getChildAt(it).layoutParams.height }
        })
        page.addView(heading, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        motion.addPage(page, heading, handle, list, body)
    }

    private fun buildTargets(body: LinearLayout) {
        val from = row()
        from.addView(image(source),lp(dp(46),dp(55)).apply { rightMargin = dp(12) })
        from.addView(column().apply {
            addView(label(values.film()).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            addView(label(str(R.string.batch_sync_source, photos.indexOf(source)+1,source.source.name),13,syncMuted).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },lp().apply { topMargin = dp(4) })
        },fill())
        body.addView(from,lp().apply { topMargin = dp(3) })
        body.addView(row().apply {
            tag = "batch-sync-choose"
            minimumHeight = dp(52)
            background = shape(syncCard,12)
            setPadding(dp(14),dp(5),dp(12),dp(5))
            addView(label(str(R.string.batch_sync_settings)), fill())
            summary.maxWidth = dp(if (roomy) 280 else 145)
            addView(summary, lp(WRAP_CONTENT).apply { rightMargin = dp(5) })
            addView(arrow(-90f))
            onTap {
                draft.clear()
                draft.addAll(saved)
                refresh()
                motion.switchTo(1)
            }
        },lp().apply { topMargin = dp(10) })
        note.setPadding(dp(2), dp(8), dp(2), dp(7))
        body.addView(note, lp())
        body.addView(row().apply {
            addView(count,fill())
            toggle.tag = "batch-sync-toggle-targets"
            toggle.onTap {
                if (picks.size == targets.size) picks.clear() else targets.mapTo(picks) { it.id }
                updateTargets()
            }
            addView(toggle,lp(WRAP_CONTENT,dp(43)))
        },lp())
        val grid = column()
        var lastColumns = 0
        val cells = targets.map { tile(it) }
        fun reflow(columns: Int) {
            if (lastColumns == columns) return
            lastColumns = columns
            grid.removeAllViews()
            cells.chunked(columns).forEachIndexed { index, chunk ->
                val line = row()
                repeat(columns) { i ->
                    val cell = chunk.getOrNull(i) ?: View(activity)
                    (cell.parent as? LinearLayout)?.removeView(cell)
                    line.addView(cell, fill().apply { if (i > 0) leftMargin = dp(6) })
                }
                grid.addView(line,lp().apply { if (index > 0) topMargin = dp(6) })
            }
        }
        reflow(if (roomy) 5 else 4)
        grid.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reflow(if (roomy) 5 else 4) }
        body.addView(grid,lp().apply { topMargin = dp(8) })
    }

    private fun tile(photo: BatchPhoto): View {
        val thumbnail = image(photo)
        val check = SyncTick(activity, true)
        val tile = object : FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val ratio = when {
                    compact -> 1.3f
                    roomy || resources.configuration.screenHeightDp < 670 -> 1.05f
                    else -> .84f
                }
                val h = (MeasureSpec.getSize(widthMeasureSpec) / ratio).roundToInt()
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            }
        }
        tile.tag = "batch-sync-target:" + photo.id
        tile.contentDescription = photo.source.name
        tile.addView(thumbnail, FrameLayout.LayoutParams(MATCH_PARENT,MATCH_PARENT))
        tile.addView(check,FrameLayout.LayoutParams(dp(22), dp(22), Gravity.END or Gravity.TOP).apply {
            topMargin = dp(8)
            rightMargin = dp(8)
        })
        tile.onTap {
            if (!picks.add(photo.id)) picks.remove(photo.id)
            updateTargets()
        }
        targetsUi.add {
            val selected = photo.id in picks
            check.state = if (selected) 1 else 0
            thumbnail.alpha = if (selected) 1f else .48f
            tile.isSelected = selected
        }
        return tile
    }

    private fun updateTargets() {
        count.text = str(R.string.batch_sync_targets, picks.size, targets.size)
        toggle.text = str(if (picks.size == targets.size) R.string.batch_sync_deselect else R.string.batch_sync_select)
        applyButton.text = str(R.string.batch_sync_apply, picks.size)
        applyButton.allow(picks.isNotEmpty() && saved.isNotEmpty())
        targetsUi.forEach { it() }
    }

    private fun updateSummary() {
        val rest = BatchSync.fields.keys - saved
        fun names(keys: Set<String>) = keys.joinToString(if (activity.resources.configuration.locales[0].language in listOf("zh","ja")) "、" else ", ") {
            str(BatchSync.fields.getValue(it).label)
        }
        summary.text = when {
            rest.isEmpty() -> str(R.string.batch_sync_all)
            saved.size == 1 -> names(saved)
            else -> str(R.string.batch_sync_custom, saved.size)
        }
        note.text = when {
            rest.isEmpty() -> str(R.string.batch_sync_allnote)
            rest.size <= 3 -> str(R.string.batch_sync_keep,names(rest))
            saved.size <= 3 -> str(R.string.batch_sync_only,names(saved))
            else -> str(R.string.batch_sync_somenote)
        }
    }

    private fun back(): Unit { motion.switchTo(0) }

    private fun commit() {
        if (picks.isEmpty() || saved.isEmpty() || !applyButton.isEnabled) return
        applyButton.isEnabled = false
        val changed = linkedMapOf<String, EditorState>()
        for (photo in targets) {
            if (photo.id !in picks) continue
            val next = BatchSync.merge(source.parameters, photo.parameters, saved,
                photo.source.originalWidth, photo.source.originalHeight, photo.borderDrafts)
            if (next != photo.parameters) changed[photo.id] = next
        }
        motion.dismiss()
        onApply(changed)
    }

    private fun refresh() {
        fieldCount.text = str(R.string.batch_sync_count, draft.size, BatchSync.fields.size)
        done.text = if (draft.isEmpty()) str(R.string.batch_sync_empty) else str(R.string.batch_sync_done, draft.size)
        done.allow(draft.isNotEmpty())
        rows.forEach { it() }
    }

    private fun buildFields(body: LinearLayout) {
        BatchSync.groups.forEachIndexed { index, group ->
            val container = column().apply { background = shape(syncCard,13) }
            val keys = group.fields.map { it.key }
            val heading = row()
            val mark = SyncTick(activity)
            val select = FrameLayout(activity).apply {
                tag = "batch-sync-group:$index"
                contentDescription = str(R.string.batch_sync_group, str(group.title))
                addView(mark, FrameLayout.LayoutParams(dp(19),dp(19),Gravity.CENTER))
                onTap {
                    if (keys.all { it in draft }) draft.removeAll(keys.toSet()) else draft.addAll(keys)
                    refresh()
                }
            }
            heading.addView(select,lp(dp(47),MATCH_PARENT))
            val tally = label("",13,syncMuted)
            val caret = arrow(0f)
            val items = column().apply {
                visibility = View.GONE
                setPadding(dp(12),0,dp(12),dp(6))
            }
            val open = row().apply {
                tag = "batch-sync-expand:$index"
                minimumHeight = dp(52)
                setPadding(0,0,dp(14),0)
                addView(ImageView(activity).apply {
                    setImageResource(group.icon)
                    setColorFilter(syncMuted)
                },lp(dp(19),dp(19)).apply { rightMargin = dp(8) })
                addView(label(str(group.title)),fill())
                addView(tally,lp(WRAP_CONTENT).apply { rightMargin = dp(8) })
                addView(caret)
                fun setOpen(expand: Boolean, animate: Boolean) {
                    if (expand && items.childCount == 0) {
                        items.addView(View(activity).apply { setBackgroundColor(Color.rgb(66,66,66)) },
                            lp(h = dp(1)).apply { leftMargin = dp(25); bottomMargin = dp(2) })
                        for (field in group.fields) addField(field, items)
                        if (animate) refresh()
                    }
                    items.visibility = if (expand) View.VISIBLE else View.GONE
                    val angle = if (expand) 180f else 0f
                    if (animate) caret.animate().rotation(angle).setDuration(140).start()
                    else caret.rotation = angle
                    isSelected = expand
                }
                if (index in selection.expanded) setOpen(true, false)
                onTap {
                    val expand = items.visibility != View.VISIBLE
                    if (expand) selection.expanded.add(index) else selection.expanded.remove(index)
                    setOpen(expand, true)
                }
            }
            heading.addView(open,fill())
            container.addView(heading,lp())
            container.addView(items,lp())
            body.addView(container,lp().apply { bottomMargin = dp(7) })
            rows.add {
                val n = keys.count { it in draft }
                mark.state = when (n) { 0 -> 0; keys.size -> 1; else -> 2 }
                select.isSelected = n == keys.size
                tally.text = "$n / ${keys.size}"
            }
        }
        body.addView(label(str(R.string.batch_sync_foot),13,syncMuted).apply {
            setPadding(dp(2),dp(5),dp(2),dp(5))
            setLineSpacing(0f,1.2f)
        },lp())
    }

    private fun addField(field: BatchSyncField, items: LinearLayout) {
        val mark = SyncTick(activity)
        val name = label(str(field.label),14)
        val value = label(values.display(field),13,if (values.changed(field)) syncAccent else syncMuted).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxWidth = dp(if (roomy) 210 else 120)
        }
        val item = row().apply {
            tag = "batch-sync-field:" + field.key
            minimumHeight = dp(if (roomy) 48 else 44)
            setPadding(dp(26),dp(7),dp(1),dp(7))
            addView(mark,lp(dp(17),dp(17)).apply { rightMargin = dp(10) })
            addView(name,fill())
            addView(value,lp(WRAP_CONTENT).apply { leftMargin = dp(8) })
            onTap {
                if (!draft.add(field.key)) draft.remove(field.key)
                refresh()
            }
        }
        items.addView(item,lp())
        rows.add {
            val checked = field.key in draft
            mark.state = if (checked) 1 else 0
            item.isSelected = checked
            name.setTextColor(if (checked) syncInk else Color.rgb(170,170,170))
        }
    }
}

/** 0 off, 1 checked, 2 partial. Update the existing tick, never rebuild the list on a tap. */
private class SyncTick(context: Context, private val circular: Boolean = false) : View(context) {
    var state = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        val radius = size * if (circular) .5f else .28f
        val edge = size * .04f
        brush.style = Paint.Style.FILL
        brush.color = when {
            state != 0 -> syncAccent
            circular -> 0x75171717
            else -> Color.TRANSPARENT
        }
        canvas.drawRoundRect(0f,0f,size,size,radius,radius,brush)
        brush.style = Paint.Style.STROKE
        if (state == 0) {
            brush.strokeWidth = edge*2
            brush.color = if (circular) Color.WHITE else Color.rgb(135,135,135)
            canvas.drawRoundRect(edge,edge,size-edge,size-edge,radius,radius,brush)
            return
        }
        brush.color = Color.rgb(34,25,14)
        brush.strokeWidth = size*.105f
        if (state == 2) {
            canvas.drawLine(size*.24f,size*.5f,size*.76f,size*.5f,brush)
        } else {
            path.reset()
            path.moveTo(size*.26f,size*.51f)
            path.lineTo(size*.43f,size*.68f)
            path.lineTo(size*.75f,size*.32f)
            canvas.drawPath(path,brush)
        }
    }
}
