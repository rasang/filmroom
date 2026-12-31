package dev.filmroom

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.*
import android.widget.*
import androidx.lifecycle.ViewModel
import dev.filmroom.ui.FilmroomPalette as Colors
import dev.filmroom.ui.haptic

/** Only IDs survive window recreation. The dialog and its bitmaps stay with the Activity. */
internal class BatchManagementSession : ViewModel() {
    class Draft(val source: String, val ids: List<String>) {
        val selected = linkedSetOf<String>()
        var firstVisible = 0
    }
    private var pending: Draft? = null
    val active get() = pending != null

    fun begin(source: String, ids: List<String>, restore: Boolean): Draft? {
        val previous = pending
        pending = when {
            ids.size < 2 || source !in ids -> null
            !restore -> Draft(source, ids)
            previous != null && previous.source == source && previous.ids == ids -> previous
            else -> null
        }
        return pending
    }

    fun clear(draft: Draft) {
        if (pending === draft) pending = null
    }
}

/** A local selection only. Removing from the session never touches the original media. */
internal fun showBatchPreviewManagement(
    host: MainActivity, items: List<BatchPhoto>, draft: BatchManagementSession.Draft,
    clearDraft: () -> Unit, remove: (Set<String>) -> Unit
): Dialog = with(host) {
    val dialog = object : Dialog(host) {
        override fun dismiss() {
            if (!host.isChangingConfigurations) clearDraft()
            super.dismiss()
        }
    }
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val selected = draft.selected
    val root = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(bpDp(16), bpDp(12), bpDp(16), bpDp(14))
        background = bpShape(Colors.surface, 20)
        tag = "batch-manage-sheet"
    }
    fun row() = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
    val header = row()
    header.addView(bpLabel(getString(R.string.bp_manage), Colors.ink, 18f).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTypeface(typeface, Typeface.BOLD)
        isAccessibilityHeading = true
    }, LinearLayout.LayoutParams(0, bpDp(48), 1f))
    header.addView(ImageButton(host).apply {
        background = null
        setImageResource(R.drawable.ic_close)
        setColorFilter(Colors.ink)
        contentDescription = getString(android.R.string.cancel)
        setOnClickListener { dialog.dismiss() }
    }, LinearLayout.LayoutParams(bpDp(48), bpDp(48)))
    root.addView(header)
    val chooser = row()
    val countLabel = bpLabel("", Colors.muted).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
    chooser.addView(countLabel, LinearLayout.LayoutParams(0, bpDp(44), 1f))
    val toggle = bpLabel("", Colors.accent)
    chooser.addView(toggle, LinearLayout.LayoutParams(bpDp(110), bpDp(44)))
    root.addView(chooser)
    val widthDp = minOf(resources.configuration.screenWidthDp - 12, 560).coerceAtLeast(160)
    val columns = ((widthDp - 32) / 82).coerceIn(3, 6)
    val tileSize = bpDp((widthDp - 32 - (columns - 1) * 6) / columns)
    val grid = GridView(host).apply {
        numColumns = columns
        horizontalSpacing = bpDp(6)
        verticalSpacing = bpDp(6)
        stretchMode = GridView.STRETCH_COLUMN_WIDTH
        isVerticalScrollBarEnabled = false
        tag = "batch-manage-grid"
    }
    root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
    root.addView(TextView(host).apply {
        text = getString(R.string.bp_remove_note)
        setTextColor(Colors.muted)
        textSize = 13f
        setPadding(0, bpDp(10), 0, bpDp(12))
    })
    val footer = row()
    footer.addView(bpLabel(getString(android.R.string.cancel)).apply {
        background = bpShape(Colors.raised, 12)
        setOnClickListener { dialog.dismiss() }
    }, LinearLayout.LayoutParams(0, bpDp(48), 1f).apply { marginEnd = bpDp(10) })
    val applyButton = bpLabel("", Colors.onAccent).apply {
        tag = "batch-remove"
        background = bpShape(Colors.accent, 12)
        setOnClickListener {
            if (selected.isEmpty() || selected.size == items.size) return@setOnClickListener
            haptic()
            dialog.dismiss()
            remove(selected.toSet())
        }
    }
    footer.addView(applyButton, LinearLayout.LayoutParams(0, bpDp(48), 1.6f))
    root.addView(footer)
    val photoAdapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = items[position]
            val checked = item.id in selected
            val cell = convertView as? FrameLayout ?: FrameLayout(host).apply {
                layoutParams = AbsListView.LayoutParams(-1, tileSize)
                addView(bpThumb(item), FrameLayout.LayoutParams(-1, -1))
                addView(bpLabel("✓", Colors.onAccent), FrameLayout.LayoutParams(bpDp(22), bpDp(22), Gravity.TOP or Gravity.END).apply {
                    rightMargin = bpDp(5); topMargin = bpDp(5)
                })
            }
            cell.tag = "batch-remove:" + item.id
            cell.contentDescription = getString(if (checked) R.string.bp_unpick else R.string.bp_pick, item.source.name)
            (cell.getChildAt(0) as ImageView).apply {
                setImageBitmap(item.thumbnail?.takeUnless { it.isRecycled })
                alpha = if (checked) 1f else .67f
            }
            (cell.getChildAt(1) as TextView).apply {
                text = if (checked) "✓" else ""
                background = if (checked) bpShape(Colors.accent, 16)
                    else bpShape(0x40000000, 16, Colors.ink)
            }
            return cell
        }
    }
    fun refresh() {
        countLabel.text = getString(R.string.bp_count, selected.size, items.size)
        toggle.text = getString(if (selected.size == items.size) R.string.bp_clear else R.string.bp_all)
        applyButton.text = getString(R.string.bp_remove, selected.size)
        applyButton.isEnabled = selected.isNotEmpty() && selected.size < items.size
        applyButton.alpha = if (applyButton.isEnabled) 1f else .4f
        photoAdapter.notifyDataSetChanged()
    }
    grid.adapter = photoAdapter
    if (draft.firstVisible > 0) grid.setSelection(draft.firstVisible)
    val initialPosition = draft.firstVisible
    grid.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            draft.firstVisible = if (grid.childCount > 0) grid.firstVisiblePosition else initialPosition
        }
    })
    grid.setOnItemClickListener { _, view, position, _ ->
        val id = items[position].id
        if (!selected.add(id)) selected.remove(id)
        view.haptic()
        refresh()
    }
    toggle.setOnClickListener {
        if (selected.size == items.size) selected.clear() else items.mapTo(selected) { it.id }
        refresh()
    }
    refresh()
    val scroll = ScrollView(host).apply {
        isFillViewport = true
        addView(root, FrameLayout.LayoutParams(-1, -2))
    }
    // On a short landscape phone the outer content may need scrolling as well.
    grid.minimumHeight = tileSize
    val heightDp = resources.configuration.screenHeightDp
    val maxHeight = bpDp((heightDp * .89f).toInt())
    val rows = (items.size + columns - 1) / columns
    val gridHeight = (rows * (tileSize + bpDp(6))).coerceAtMost((maxHeight - bpDp(215)).coerceAtLeast(tileSize))
    grid.layoutParams = LinearLayout.LayoutParams(-1, gridHeight)
    grid.setOnTouchListener { _, event ->
        if (event.actionMasked == MotionEvent.ACTION_DOWN) scroll.requestDisallowInterceptTouchEvent(true)
        false
    }
    dialog.setContentView(scroll)
    dialog.setCanceledOnTouchOutside(true)
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setGravity(if (resources.configuration.screenWidthDp >= 600) Gravity.CENTER else Gravity.BOTTOM)
    }
    dialog.show()
    root.measure(View.MeasureSpec.makeMeasureSpec(bpDp(widthDp), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
    dialog.window?.setLayout(bpDp(widthDp), minOf(root.measuredHeight, maxHeight))
    dialog
}
