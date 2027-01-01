package dev.filmroom

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportFinalPreview
import dev.filmroom.export.ScanPreviewStore
import dev.filmroom.border.BorderMemoryAdmission
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.HistoryText
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.roundToInt

private fun ExportJob.batchMediaUri(): Uri? {
    if (batch == null || archivedHistory || state != ExportJobState.COMPLETED) return null
    val uri = mediaUri?.let { Uri.parse(it) } ?: return null
    return uri.takeIf { it.scheme == "content" && !it.authority.isNullOrBlank() }
}

internal fun ExportJob.batchPhotoIntent(): Intent? = batchMediaUri()?.let {
    Intent(Intent.ACTION_VIEW,it).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

private fun View.dip(value: Int) = (resources.displayMetrics.density * value).roundToInt()

/** The number of cells follows the measured content width, including in a split window. */
internal class BatchQueueGrid(context: Context) : ViewGroup(context) {
    private var columns = 1
    private var gap = 0
    private var side = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val wide = width >= dip(568)
        columns = when {
            wide -> (available / dip(75).coerceAtLeast(1)).coerceIn(6, 9)
            childCount >= 9 && width >= dip(316) -> 5
            else -> (available / dip(81).coerceAtLeast(1)).coerceIn(3, 5)
        }
        // Keep touch targets and the status label readable with large system fonts.
        val minWidth = dip((54 * resources.configuration.fontScale).roundToInt().coerceAtLeast(48))
        columns = minOf(columns, ((available + dip(5)) / (minWidth + dip(5)).coerceAtLeast(1)).coerceAtLeast(1))
        gap = dip(if (wide) 7 else 5)
        side = ((available - gap * (columns - 1)) / columns).coerceAtLeast(0)
        val exact = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) getChildAt(i).measure(exact, exact)
        val rows = (childCount + columns - 1) / columns
        setMeasuredDimension(width, paddingTop + paddingBottom + (rows * (side + gap) - gap).coerceAtLeast(0))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val x = paddingLeft + (i % columns) * (side + gap)
            val y = paddingTop + (i / columns) * (side + gap)
            getChildAt(i).layout(x, y, x + side, y + side)
        }
    }
}

/** Read only small app-generated previews, never the source file or a full saved photo. */
internal class BatchQueueTile(
    private val host: ExportQueueActivity,
    private val cover: Boolean,
    private val directory: (String) -> File?,
    private val open: (ExportJob) -> Unit
) : FrameLayout(host) {
    private val image = ImageView(host).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val caption = TextView(host).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 12f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(0, dip(9), 0, dip(5))
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0, 0xcc101010.toInt()))
    }
    private var latest: ExportJob? = null
    private var requested: String? = null
    private var loading: Job? = null

    init {
        background = GradientDrawable().apply {
            setColor(0xff151515.toInt())
            cornerRadius = dip(if (cover) 9 else 7).toFloat()
        }
        clipToOutline = true
        addView(image, LayoutParams(-1, -1))
        if (!cover) {
            addView(caption, LayoutParams(-1, -2, Gravity.BOTTOM))
            setOnClickListener { latest?.let(open) }
        } else importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(job: ExportJob) {
        val old = latest
        latest = job
        if (old?.id == job.id && old.state == job.state && old.inputReady == job.inputReady && old.mediaUri == job.mediaUri) return
        if (old?.id != job.id) release()
        tag = (if (cover) "batch-cover:" else "batch-tile:") + job.id
        if (cover) return
        val complete = job.state == ExportJobState.COMPLETED
        val running = job.state == ExportJobState.RUNNING
        val position = requireNotNull(job.batch).index + 1
        isEnabled = job.batchMediaUri() != null
        isClickable = isEnabled
        isFocusable = isEnabled
        caption.visibility = if (isEnabled) GONE else VISIBLE
        val status = if (complete && !isEnabled) HistoryText.MISSING.text(host)
            else ExportJobPresentation.from(job).status
        caption.text = if (complete && !isEnabled) host.getString(R.string.batch_queue_missing) else status
        caption.setTextColor(if (running) FilmroomPalette.accent else Color.WHITE)
        contentDescription = if (isEnabled) host.getString(R.string.batch_queue_open, position)
            else host.getString(R.string.batch_queue_current, position, status)
        image.alpha = if (complete || running) 1f else .5f
        foreground = if (!running) null else GradientDrawable().apply {
            cornerRadius = dip(7).toFloat()
            setStroke(dip(2), FilmroomPalette.accent)
        }
    }

    fun updateVisibility() {
        val job = latest ?: return
        // Layout and scroll callbacks can run after onPause during the gallery transition.
        // Freeze the current frame until onStop releases it or onResume refreshes it.
        val state = host.lifecycle.currentState
        if (state == Lifecycle.State.STARTED) return
        if (state != Lifecycle.State.RESUMED || !isShown || width <= 0 ||
            !getGlobalVisibleRect(android.graphics.Rect())) {
            release()
            return
        }
        val key = "${job.id}:${job.state}:${job.inputReady}"
        if (key == requested) return
        requested = key
        loading?.cancel()
        loading = host.lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                try {
                    val dir = directory(job.id) ?: return@withContext null
                    val finalFile = File(dir, "final-preview.jpg")
                    val file = if (job.state != ExportJobState.COMPLETED) File(dir, "original-preview.jpg")
                        else finalFile.takeIf { it.isFile && it.length() > 0 } ?: ScanPreviewStore.select(dir)
                    if (file == null || !file.isFile) {
                        // An unedited input must never stand in for a saved photograph.
                        val uri = job.batchMediaUri()?.toString() ?: return@withContext null
                        return@withContext BorderMemoryAdmission.withBudget(4L * 1024 * 1024,
                            { NativeWorkReservations.snapshot(host) }) { ExportFinalPreview.decode(host,uri,240) }
                    }
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, options)
                    var sample = 1
                    while (maxOf(options.outWidth, options.outHeight) / sample > 288) sample *= 2
                    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    })
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { null }
                  catch (_: OutOfMemoryError) { null }
            }
            if (key == requested) {
                if (bitmap != null) image.setImageBitmap(bitmap)
                else image.setImageResource(R.drawable.ic_gallery)
            }
        }
    }

    internal fun currentBitmap(): Bitmap? =
        (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.takeUnless { it.isRecycled }

    internal fun primeBitmap(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            image.setImageBitmap(bitmap)
        }
    }

    fun release() {
        loading?.cancel()
        loading = null
        if (requested != null || image.drawable != null) image.setImageDrawable(null)
        requested = null
    }
}

internal class BatchQueueRail(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fraction = 0f
    private var target = -1f
    private var animator: ValueAnimator? = null
    fun show(value: Float) {
        if (target == value) return
        animator?.cancel()
        if (target < 0 || !isShown || !hasWindowFocus() || !getGlobalVisibleRect(android.graphics.Rect()) ||
            !ValueAnimator.areAnimatorsEnabled()) {
            fraction = value
            invalidate()
        } else {
            animator = ValueAnimator.ofFloat(fraction, value).apply {
                duration = 180L
                interpolator = LinearInterpolator()
                addUpdateListener { fraction = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        target = value
    }

    override fun onDetachedFromWindow() {
        animator?.end()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        paint.color = 0xff3b3b3b.toInt()
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, h / 2, h / 2, paint)
        paint.color = FilmroomPalette.accent
        canvas.drawRoundRect(0f, 0f, width * fraction, h, h / 2, h / 2, paint)
    }
}

internal class BatchQueueChevron(color: Int, private val expanded: Boolean) : android.graphics.drawable.Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    override fun draw(canvas: Canvas) {
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 18f, bounds.height() / 18f)
        val start = if (expanded) 11f else 7f
        val path = android.graphics.Path().apply {
            moveTo(4f,start)
            lineTo(9f,18f-start)
            lineTo(14f,start)
        }
        canvas.drawPath(path,paint)
        canvas.restoreToCount(save)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
