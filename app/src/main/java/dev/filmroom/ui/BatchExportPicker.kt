package dev.filmroom.ui

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.filmroom.BatchPhoto
import dev.filmroom.R
import dev.filmroom.edgeFor
import dev.filmroom.io.ExportFormat
import dev.filmroom.i18n.L10n

internal class BatchExportDraft(val sourceId: String, val revision: Long) {
    var ids: Set<String>? = null
    var format: ExportFormat? = null
    var quality: Int = 95
    var space: String? = null
    var edge: Int? = null
}

/** Only selections and the export controls are shared. Every geometry uses its own source. */
internal class BatchExportPicker(
    private val host: Activity,
    private val photos: List<BatchPhoto>,
    private val ui: ExportPanelViews,
    val draft: BatchExportDraft? = null
) {
    private val picked = photos.mapTo(linkedSetOf()) { it.id }.also { allIds ->
        draft?.ids?.let { allIds.retainAll(it) }
    }
    private val count = ui.label("")
    private val all = ui.action("")
    private val tiles = mutableListOf<Tile>()
    private val cache = mutableMapOf<Pair<String, ExportFormat>, List<ExportSizeChoice>>()
    private val gap = ui.dp(6)
    private val config = host.resources.configuration
    private val columns = if (config.screenWidthDp >= 600) 6 else 5
    private val compact = config.screenHeightDp < 490
    val size get() = picked.size
    var onChange: () -> Unit = {}
    fun snapshot() = picked.toSet()

    fun choices(format: ExportFormat): List<ExportSizeChoice> {
        val targets = if (picked.isEmpty()) photos else photos.filter { it.id in picked }
        fun options(p: BatchPhoto) = cache.getOrPut(p.id to format) {
            exportSizeChoices(p.source, p.parameters, format)
        }
        val largest = targets.maxBy { maxOf(it.source.originalWidth, it.source.originalHeight) }
        return options(largest).map { option ->
            val enabled = targets.all { p ->
                val edge = p.edgeFor(option.edge)
                options(p).any { it.edge == edge && it.available }
            }
            val detail = if (targets.size == 1) option.dimensions else option.edge?.let {
                L10n.text(R.string.batch_save_limit, it)
            }.orEmpty()
            option.copy(dimensions = detail, available = enabled)
        }
    }

    private inner class Tick : View(host) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tick = Path()
        override fun onDraw(c: Canvas) {
            val u = width / 20f
            pen.style = Paint.Style.FILL
            pen.color = if (isSelected) ui.accent else 0x66303030
            c.drawCircle(10*u,10*u,9*u,pen)
            pen.style = Paint.Style.STROKE
            if (isSelected) {
                pen.color = 0xff191919.toInt()
                pen.strokeWidth = 1.8f*u
                pen.strokeCap = Paint.Cap.ROUND
                tick.rewind()
                tick.moveTo(5*u,10*u); tick.lineTo(9*u,14*u); tick.lineTo(15*u,7*u)
                c.drawPath(tick,pen)
            } else {
                pen.color = 0xeeffffff.toInt()
                pen.strokeWidth = 1.2f*u
                c.drawCircle(10*u,10*u,9*u,pen)
            }
        }
    }

    private inner class Tile(val item: BatchPhoto) : FrameLayout(host) {
        private val image = ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageBitmap(item.thumbnail)
        }
        private val indicator = Tick()
        init {
            tag = "batch-pick-" + item.id
            contentDescription = item.source.name
            background = ui.shape(0xff131313.toInt(), 8)
            clipToOutline = true
            addView(image, LayoutParams(-1,-1))
            addView(indicator, LayoutParams(ui.dp(20),ui.dp(20),Gravity.END or Gravity.TOP).apply {
                marginEnd = ui.dp(4); topMargin = ui.dp(4)
            })
            setOnClickListener {
                haptic()
                if (!picked.add(item.id)) picked.remove(item.id)
                update()
                refresh()
            }
        }
        fun update() {
            isSelected = item.id in picked
            image.alpha = if (isSelected) 1f else .48f
            indicator.isSelected = isSelected
            indicator.invalidate()
        }
    }

    private fun refresh() {
        draft?.ids = snapshot()
        count.text = L10n.text(R.string.batch_save_count, size, photos.size)
        all.text = L10n.text(if (size == photos.size) R.string.batch_save_clear else R.string.batch_save_select)
        onChange()
    }

    fun attach(body: LinearLayout) {
        body.addView(LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(count, LinearLayout.LayoutParams(0,-2,1f))
            addView(all)
        })
        all.setOnClickListener {
            it.haptic()
            if (size == photos.size) picked.clear() else photos.mapTo(picked) { p -> p.id }
            tiles.forEach { t -> t.update() }
            refresh()
        }
        for (p in photos) tiles.add(Tile(p).apply { update() })
        val grid = object : ViewGroup(host) {
            private var cell = 0
            private val span = if (compact) photos.size else columns
            init { tiles.forEach { addView(it) } }
            override fun onMeasure(w: Int, h: Int) {
                cell = if (compact) ui.dp(72) else ((MeasureSpec.getSize(w) - (span-1)*gap)/span).coerceAtLeast(1)
                val spec = MeasureSpec.makeMeasureSpec(cell, MeasureSpec.EXACTLY)
                tiles.forEach { it.measure(spec, spec) }
                setMeasuredDimension(if (compact) span*(cell+gap)-gap else MeasureSpec.getSize(w),
                    ((photos.size + span - 1)/span)*(cell+gap)-gap)
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                tiles.forEachIndexed { i, tile ->
                    val x = (i%span)*(cell+gap)
                    val y = (i/span)*(cell+gap)
                    tile.layout(x,y,x+cell,y+cell)
                }
            }
        }
        val scroller = if (compact) HorizontalScrollView(host).apply {
            isHorizontalScrollBarEnabled = false
            addView(grid)
        } else object : ScrollView(host) {
            private var last = 0f
            override fun dispatchTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> parent.requestDisallowInterceptTouchEvent(canScrollVertically(1) || canScrollVertically(-1))
                    MotionEvent.ACTION_MOVE -> if (!canScrollVertically(if (last > e.y) 1 else -1))
                        parent.requestDisallowInterceptTouchEvent(false)
                }
                last = e.y
                return super.dispatchTouchEvent(e)
            }
            override fun onMeasure(w: Int, h: Int) {
                val max = if (config.screenHeightDp < 670) ui.dp(160) else ui.dp((config.screenHeightDp*.235).toInt())
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(grid)
        }
        body.addView(scroller, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = ui.dp(8) })
        refresh()
    }
}
