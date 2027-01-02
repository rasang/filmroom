package dev.filmroom.exportui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import dev.filmroom.BatchQueueRail
import dev.filmroom.ExportPreviewSelection
import dev.filmroom.R
import dev.filmroom.border.BorderMemoryAdmission
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.export.BackupMediaLink
import dev.filmroom.export.ExportFinalPreview
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.NegativePreviewDiagnostics
import dev.filmroom.export.NegativePreviewStore
import dev.filmroom.export.ScanPreviewStore
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.ExportContourCache
import dev.filmroom.ui.ExportPreviewSequence
import dev.filmroom.ui.ExportPreviewView
import dev.filmroom.ui.ExportStageRail
import dev.filmroom.ui.ExportV3Icon
import dev.filmroom.ui.ExportV3Text
import dev.filmroom.ui.FilmroomPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** Callbacks from recycled ViewHolders back to ExportQueueActivity (never mutates store directly). */
internal interface ExportQueueItemCallbacks {
    fun onSingleCardTap(jobId: String)
    fun onSinglePreviewClick(jobId: String)
    fun onSingleLiveClick(jobId: String)
    fun onSingleTitleClick(jobId: String)
    fun onSingleMoreClick(jobId: String)
    fun onSingleRetryClick(jobId: String)
    fun onSingleCancelClick(jobId: String)

    fun onBatchCardTap(rowKey: String)
    fun onBatchCoverTap(rowKey: String)
    fun onBatchTitleClick(rowKey: String)
    fun onBatchToggleExpand(rowKey: String)
    fun onBatchLiveClick(rowKey: String)
    fun onBatchMoreClick(rowKey: String)
    fun onBatchRetryClick(rowKey: String)
    fun onBatchCancelClick(rowKey: String)
    fun onBatchCellPreviewClick(rowKey: String, jobId: String)
    fun onBatchCellLiveClick(rowKey: String, jobId: String)
    fun onBatchCellNonReadyClick(rowKey: String, jobId: String)

    // Single-card presentation sequence hooks (preserved from legacy JobCard for exact dwell/preview parity).
    fun previewSequenceFor(jobId: String): ExportPreviewSequence
    fun isPreviewSequenceEnabled(): Boolean
    fun previewClock(): Long
    fun previewWallClock(): Long
    fun foregroundSince(): Long
    fun isHostResumed(): Boolean
    fun jobDirectory(jobId: String): File?
    fun seenIntro(jobId: String): Boolean
    fun markSeenIntro(jobId: String)
    fun pendingPresentation(jobId: String): Boolean
    fun rememberPresentation(jobId: String, active: Boolean)
    suspend fun decodeThumbnailFile(file: File): Bitmap?
    suspend fun decodeSavedThumbnail(uri: String): Bitmap?
    fun onSinglePresentationChanged(jobId: String, presentingCompletion: Boolean, seqActive: Boolean, stage: Int, percent: Int?, progressText: String)
    fun onArchivedAvailabilityChanged(jobId: String, unavailable: Boolean)
}

internal class ExportQueueAdapter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val imageLoader: ExportListImageLoader,
    private val callbacks: ExportQueueItemCallbacks,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    var currentList: List<ExportQueueItem> = emptyList()
        private set
    private var diffVersion = 0L
    private var diffJob: Job? = null

    fun submitList(newItems: List<ExportQueueItem>, onCommitted: (() -> Unit)? = null) {
        val oldItems = currentList
        val version = ++diffVersion
        diffJob?.cancel()
        if (oldItems.isEmpty() && newItems.isEmpty()) {
            onCommitted?.invoke()
            return
        }
        val syncDiff = oldItems.size <= 150 && newItems.size <= 150
        if (syncDiff) {
            val result = DiffUtil.calculateDiff(itemDiffCallback(oldItems, newItems), true)
            currentList = newItems
            result.dispatchUpdatesTo(this)
            onCommitted?.invoke()
        } else {
            diffJob = scope.launch {
                val result = withContext(Dispatchers.Default) {
                    DiffUtil.calculateDiff(itemDiffCallback(oldItems, newItems), true)
                }
                if (version == diffVersion) {
                    currentList = newItems
                    result.dispatchUpdatesTo(this@ExportQueueAdapter)
                    onCommitted?.invoke()
                }
            }
        }
    }

    override fun getItemCount(): Int = currentList.size
    fun getItem(position: Int): ExportQueueItem = currentList[position]

    private fun itemDiffCallback(
        oldList: List<ExportQueueItem>,
        newList: List<ExportQueueItem>,
    ) = object : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldList.size
        override fun getNewListSize(): Int = newList.size
        override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
            DIFF.areItemsTheSame(oldList[oldItemPosition], newList[newItemPosition])
        override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
            DIFF.areContentsTheSame(oldList[oldItemPosition], newList[newItemPosition])
        override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? =
            DIFF.getChangePayload(oldList[oldItemPosition], newList[newItemPosition])
    }

    private var _responsive: ExportResponsiveSpec = ExportResponsiveSpec.compute(
        availableWidthDp = context.resources.configuration.screenWidthDp.coerceAtLeast(320),
        availableHeightDp = context.resources.configuration.screenHeightDp.coerceAtLeast(480),
        fontScale = context.resources.configuration.fontScale,
        density = context.resources.displayMetrics.density,
    )

    var responsive: ExportResponsiveSpec
        get() = _responsive
        set(value) {
            updateResponsive(value, dispatchPayload = true)
        }

    fun updateResponsive(value: ExportResponsiveSpec, dispatchPayload: Boolean = true): Boolean {
        val prev = _responsive
        val changed = prev.split != value.split ||
            prev.tightPhone != value.tightPhone ||
            prev.narrowSplit != value.narrowSplit ||
            prev.cardGapDp != value.cardGapDp ||
            prev.coverWidthDp != value.coverWidthDp
        if (prev == value) return false
        _responsive = value
        if (changed && dispatchPayload && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_LAYOUT)
        }
        return changed
    }

    // Track active attached holders so pause/resume/visibility checks operate strictly on O(viewport) holders.
    private val attachedHolders = LinkedHashSet<RecyclerView.ViewHolder>()

    companion object {
        const val PAYLOAD_PROGRESS = 1 shl 0
        const val PAYLOAD_SELECTION = 1 shl 1
        const val PAYLOAD_EXPANDED = 1 shl 2
        const val PAYLOAD_ACTIONS = 1 shl 3
        const val PAYLOAD_COVERS = 1 shl 4
        const val PAYLOAD_LAYOUT = 1 shl 5

        private val DIFF = object : DiffUtil.ItemCallback<ExportQueueItem>() {
            override fun areItemsTheSame(oldItem: ExportQueueItem, newItem: ExportQueueItem): Boolean =
                oldItem.stableKey == newItem.stableKey

            override fun areContentsTheSame(oldItem: ExportQueueItem, newItem: ExportQueueItem): Boolean = when {
                oldItem is ExportQueueItem.SingleCardItem && newItem is ExportQueueItem.SingleCardItem ->
                    oldItem.selected == newItem.selected &&
                        oldItem.working == newItem.working &&
                        oldItem.historyRemovable == newItem.historyRemovable &&
                        oldItem.historyReserved == newItem.historyReserved &&
                        oldItem.historyBusy == newItem.historyBusy &&
                        oldItem.presentingCompletion == newItem.presentingCompletion &&
                        oldItem.archivedUnavailable == newItem.archivedUnavailable &&
                        oldItem.canOpen == newItem.canOpen &&
                        oldItem.canRetry == newItem.canRetry &&
                        oldItem.canCancel == newItem.canCancel &&
                        oldItem.statusText == newItem.statusText &&
                        oldItem.progressText == newItem.progressText &&
                        oldItem.detailLine == newItem.detailLine &&
                        oldItem.warningText == newItem.warningText &&
                        oldItem.progressStage == newItem.progressStage &&
                        oldItem.progressPercent == newItem.progressPercent &&
                        oldItem.showProgressBar == newItem.showProgressBar &&
                        oldItem.progressComplete == newItem.progressComplete &&
                        oldItem.progressActive == newItem.progressActive &&
                        oldItem.coverRevisionKey == newItem.coverRevisionKey &&
                        oldItem.stockName == newItem.stockName &&
                        oldItem.serialNumber == newItem.serialNumber &&
                        oldItem.job.state == newItem.job.state &&
                        oldItem.job.progress == newItem.job.progress

                oldItem is ExportQueueItem.BatchCardItem && newItem is ExportQueueItem.BatchCardItem ->
                    oldItem.selected == newItem.selected &&
                        oldItem.expanded == newItem.expanded &&
                        oldItem.receivingMore == newItem.receivingMore &&
                        oldItem.working == newItem.working &&
                        oldItem.historyBusy == newItem.historyBusy &&
                        oldItem.canDelete == newItem.canDelete &&
                        oldItem.canCancel == newItem.canCancel &&
                        oldItem.canRetry == newItem.canRetry &&
                        oldItem.hasPreviewable == newItem.hasPreviewable &&
                        oldItem.savedCount == newItem.savedCount &&
                        oldItem.totalCount == newItem.totalCount &&
                        oldItem.memberCount == newItem.memberCount &&
                        oldItem.ongoing == newItem.ongoing &&
                        oldItem.percentInt == newItem.percentInt &&
                        oldItem.statusText == newItem.statusText &&
                        oldItem.metaText == newItem.metaText &&
                        oldItem.coverMembers == newItem.coverMembers &&
                        oldItem.stockName == newItem.stockName

                else -> oldItem == newItem
            }

            override fun getChangePayload(oldItem: ExportQueueItem, newItem: ExportQueueItem): Any? {
                if (oldItem is ExportQueueItem.SingleCardItem && newItem is ExportQueueItem.SingleCardItem) {
                    var mask = 0
                    if (oldItem.selected != newItem.selected) mask = mask or PAYLOAD_SELECTION
                    if (oldItem.statusText != newItem.statusText ||
                        oldItem.progressText != newItem.progressText ||
                        oldItem.detailLine != newItem.detailLine ||
                        oldItem.warningText != newItem.warningText ||
                        oldItem.progressStage != newItem.progressStage ||
                        oldItem.progressPercent != newItem.progressPercent ||
                        oldItem.showProgressBar != newItem.showProgressBar ||
                        oldItem.progressComplete != newItem.progressComplete ||
                        oldItem.progressActive != newItem.progressActive ||
                        oldItem.job.state != newItem.job.state ||
                        oldItem.job.progress != newItem.job.progress
                    ) mask = mask or PAYLOAD_PROGRESS
                    if (oldItem.working != newItem.working ||
                        oldItem.canOpen != newItem.canOpen ||
                        oldItem.canRetry != newItem.canRetry ||
                        oldItem.canCancel != newItem.canCancel ||
                        oldItem.historyRemovable != newItem.historyRemovable ||
                        oldItem.historyReserved != newItem.historyReserved ||
                        oldItem.historyBusy != newItem.historyBusy ||
                        oldItem.presentingCompletion != newItem.presentingCompletion ||
                        oldItem.serialNumber != newItem.serialNumber
                    ) mask = mask or PAYLOAD_ACTIONS
                    if (oldItem.coverRevisionKey != newItem.coverRevisionKey) mask = mask or PAYLOAD_COVERS
                    return if (mask != 0 && oldItem.stockName == newItem.stockName) mask else null
                }
                if (oldItem is ExportQueueItem.BatchCardItem && newItem is ExportQueueItem.BatchCardItem) {
                    var mask = 0
                    if (oldItem.selected != newItem.selected) mask = mask or PAYLOAD_SELECTION
                    if (oldItem.expanded != newItem.expanded) mask = mask or PAYLOAD_EXPANDED
                    if (oldItem.statusText != newItem.statusText ||
                        oldItem.metaText != newItem.metaText ||
                        oldItem.ongoing != newItem.ongoing ||
                        oldItem.percentInt != newItem.percentInt ||
                        oldItem.savedCount != newItem.savedCount
                    ) mask = mask or PAYLOAD_PROGRESS
                    if (oldItem.working != newItem.working ||
                        oldItem.canCancel != newItem.canCancel ||
                        oldItem.canRetry != newItem.canRetry ||
                        oldItem.hasPreviewable != newItem.hasPreviewable ||
                        oldItem.canDelete != newItem.canDelete
                    ) mask = mask or PAYLOAD_ACTIONS
                    if (oldItem.coverMembers != newItem.coverMembers) mask = mask or PAYLOAD_COVERS
                    return if (mask != 0 && oldItem.stockName == newItem.stockName && oldItem.totalCount == newItem.totalCount) mask else null
                }
                if (oldItem is ExportQueueItem.BatchGridRowItem && newItem is ExportQueueItem.BatchGridRowItem) {
                    if (oldItem.cells.size == newItem.cells.size &&
                        oldItem.cells.indices.all { i ->
                            oldItem.cells[i].jobId == newItem.cells[i].jobId &&
                                oldItem.cells[i].revisionKey == newItem.cells[i].revisionKey &&
                                oldItem.cells[i].previewable == newItem.cells[i].previewable &&
                                oldItem.cells[i].statusLabel == newItem.cells[i].statusLabel
                        } && oldItem.isLastRow == newItem.isLastRow && oldItem.hasFooter == newItem.hasFooter
                    ) {
                        return PAYLOAD_SELECTION
                    }
                }
                return null
            }
        }
    }

    override fun getItemViewType(position: Int): Int = getItem(position).viewType

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        imageLoader.metrics.createdHolders.incrementAndGet()
        return when (viewType) {
            ExportQueueItem.TYPE_SINGLE -> SingleCardViewHolder(parent.context)
            ExportQueueItem.TYPE_BATCH -> BatchCardViewHolder(parent.context)
            ExportQueueItem.TYPE_BATCH_HEADER -> BatchGridHeaderViewHolder(parent.context)
            ExportQueueItem.TYPE_BATCH_GRID_ROW -> BatchGridRowViewHolder(parent.context)
            ExportQueueItem.TYPE_BATCH_FOOTER -> BatchGridFooterViewHolder(parent.context)
            else -> error("Unknown ExportQueueItem viewType $viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        imageLoader.metrics.fullBinds.incrementAndGet()
        val item = getItem(position)
        when (holder) {
            is SingleCardViewHolder -> holder.bindFull(item as ExportQueueItem.SingleCardItem)
            is BatchCardViewHolder -> holder.bindFull(item as ExportQueueItem.BatchCardItem)
            is BatchGridHeaderViewHolder -> holder.bind(item as ExportQueueItem.BatchGridHeaderItem)
            is BatchGridRowViewHolder -> holder.bindFull(item as ExportQueueItem.BatchGridRowItem)
            is BatchGridFooterViewHolder -> holder.bind(item as ExportQueueItem.BatchGridFooterItem)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        var mask = 0
        for (p in payloads) {
            if (p is Int) mask = mask or p
        }
        if (mask == 0) {
            onBindViewHolder(holder, position)
            return
        }
        imageLoader.metrics.payloadBinds.incrementAndGet()
        val item = getItem(position)
        when (holder) {
            is SingleCardViewHolder -> holder.bindPayload(item as ExportQueueItem.SingleCardItem, mask)
            is BatchCardViewHolder -> holder.bindPayload(item as ExportQueueItem.BatchCardItem, mask)
            is BatchGridRowViewHolder -> holder.bindPayload(item as ExportQueueItem.BatchGridRowItem, mask)
            else -> onBindViewHolder(holder, position)
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        attachedHolders.add(holder)
        when (holder) {
            is SingleCardViewHolder -> holder.onAttached()
            is BatchCardViewHolder -> holder.onAttached()
            is BatchGridRowViewHolder -> holder.onAttached()
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        attachedHolders.remove(holder)
        when (holder) {
            is SingleCardViewHolder -> holder.onDetached()
            is BatchCardViewHolder -> holder.onDetached()
            is BatchGridRowViewHolder -> holder.onDetached()
        }
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        attachedHolders.remove(holder)
        when (holder) {
            is SingleCardViewHolder -> holder.recycle()
            is BatchCardViewHolder -> holder.recycle()
            is BatchGridRowViewHolder -> holder.recycle()
        }
        super.onViewRecycled(holder)
    }

    /** Collect genuinely visible unacknowledged completions strictly from attached O(viewport) holders. */
    fun collectVisibleCompletions(viewport: Rect, minVisibleHeightPx: Int): List<ExportJob> {
        val out = ArrayList<ExportJob>()
        for (holder in attachedHolders) {
            when (holder) {
                is SingleCardViewHolder -> holder.visibleCompletion(viewport, minVisibleHeightPx)?.let { out.add(it) }
                is BatchCardViewHolder -> out.addAll(holder.visibleCompletions(viewport, minVisibleHeightPx))
            }
        }
        return out
    }

    fun findSingleHistoryPreview(jobId: String): Bitmap? {
        for (holder in attachedHolders) {
            if (holder is SingleCardViewHolder && holder.boundJobId == jobId) {
                return holder.historyPreview()
            }
        }
        return null
    }

    internal fun findAttachedSingleHolder(jobId: String): SingleCardViewHolder? =
        attachedHolders.filterIsInstance<SingleCardViewHolder>().firstOrNull { it.boundJobId == jobId }

    fun reconcileResumeCompleted(jobs: List<ExportJob>) {
        if (jobs.isEmpty()) return
        val byId = jobs.associateBy { it.id }
        for (holder in attachedHolders) {
            if (holder is SingleCardViewHolder) {
                val id = holder.boundJobId ?: continue
                val latest = byId[id] ?: continue
                if (latest.state == ExportJobState.COMPLETED) {
                    holder.resumeCompleted(latest)
                }
            }
        }
    }

    fun pauseAllVisuals() {
        for (holder in attachedHolders) {
            when (holder) {
                is SingleCardViewHolder -> holder.pauseVisuals()
                is BatchCardViewHolder -> holder.cancelLoads()
                is BatchGridRowViewHolder -> holder.cancelLoads()
            }
        }
    }

    fun resumeVisibleVisuals() {
        for (holder in attachedHolders) {
            when (holder) {
                is SingleCardViewHolder -> holder.refreshThumbnail(force = false)
                is BatchCardViewHolder -> holder.refreshCovers()
                is BatchGridRowViewHolder -> holder.refreshCells()
            }
        }
    }

    fun nudgeAttachedThumbnails() {
        for (holder in attachedHolders) {
            if (holder is SingleCardViewHolder) {
                holder.refreshThumbnail(force = false)
            }
        }
    }

    fun refreshArchivedVisuals() {
        for (holder in attachedHolders) {
            if (holder is SingleCardViewHolder) {
                holder.pauseVisuals()
                holder.refreshThumbnail(force = true)
            }
        }
    }

    /**
     * Sync read-only `completionViewed` updates into currentList and attached holders in place
     * without triggering DiffUtil, view rebinds, or image reloads.
     */
    fun applyReadStatus(byId: Map<String, ExportJob>) {
        if (byId.isEmpty() || currentList.isEmpty()) return
        currentList = currentList.map { item ->
            when (item) {
                is ExportQueueItem.SingleCardItem ->
                    byId[item.jobId]?.let { item.copy(job = it) } ?: item
                is ExportQueueItem.BatchCardItem -> {
                    val updatedMembers = item.row.jobs.map { byId[it.id] ?: it }
                    item.copy(row = dev.filmroom.export.BatchQueueRow(updatedMembers))
                }
                else -> item
            }
        }
        for (holder in attachedHolders) {
            when (holder) {
                is SingleCardViewHolder -> holder.applyReadStatus(byId)
                is BatchCardViewHolder -> holder.applyReadStatus(byId)
            }
        }
    }

    fun releaseOnStop() {
        for (holder in attachedHolders) {
            when (holder) {
                is SingleCardViewHolder -> holder.pauseVisuals()
                is BatchCardViewHolder -> holder.releaseCovers()
                is BatchGridRowViewHolder -> holder.releaseCells()
            }
        }
    }

    private fun dp(n: Int): Int = (n * context.resources.displayMetrics.density).roundToInt()

    private fun applyListItemMargins(
        lp: RecyclerView.LayoutParams,
        startPx: Int,
        endPx: Int,
        bottomPx: Int,
    ) {
        lp.topMargin = 0
        lp.bottomMargin = bottomPx
        lp.marginStart = startPx
        lp.marginEnd = endPx
    }

    private fun roundedSurface(fill: Int, radiusDp: Int, strokeDp: Float = 0f, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = (radiusDp * context.resources.displayMetrics.density)
            if (strokeDp > 0f && strokeColor != 0) {
                setStroke((strokeDp * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1), strokeColor)
            }
        }

    private fun compactPillButton(
        ctx: Context,
        fill: Int,
        textColor: Int,
        radiusDp: Int = 10,
        rippleColor: Int = 0x26ffffff,
    ): Button = Button(ctx).apply {
        isAllCaps = false
        textSize = 13.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(textColor)
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        minWidth = dp(48)
        minimumWidth = dp(48)
        // Visual pill is ~36dp tall inside a 48dp touch target using 6dp vertical inset.
        minHeight = dp(48)
        minimumHeight = dp(48)
        stateListAnimator = null
        elevation = 0f
        backgroundTintList = null
        val shape = roundedSurface(fill, radiusDp)
        background = InsetDrawable(RippleDrawable(ColorStateList.valueOf(rippleColor), shape, null), 0, dp(6), 0, dp(6))
        setPadding(dp(10), dp(6), dp(10), dp(6))
        compoundDrawablePadding = dp(5)
    }

    private fun stylePill(button: Button, fill: Int, textColor: Int, icon: ExportV3Icon.Kind?, iconDp: Int = 16) {
        button.setTextColor(textColor)
        val shape = roundedSurface(fill, 10)
        button.background = InsetDrawable(RippleDrawable(ColorStateList.valueOf(0x26ffffff), shape, null), 0, dp(6), 0, dp(6))
        if (icon != null) {
            val d = ExportV3Icon(icon, textColor).apply { setBounds(0, 0, dp(iconDp), dp(iconDp)) }
            button.setCompoundDrawablesRelative(d, null, null, null)
        } else {
            button.setCompoundDrawablesRelative(null, null, null, null)
        }
    }

    // ==================== 1. SINGLE CARD VIEW HOLDER ====================
    internal inner class SingleCardViewHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val outer = itemView as FrameLayout
        private val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        private val coverFrame = FrameLayout(ctx).apply {
            background = roundedSurface(FilmroomPalette.inset, 10)
            clipToOutline = true
        }
        private val previewView = ExportPreviewView(ctx)
        private val placeholder = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_gallery)
            imageTintList = ColorStateList.valueOf(FilmroomPalette.muted)
            val pad = dp(24)
            setPadding(pad, pad, pad, pad)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        private val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val titleBtn = TextView(ctx).apply {
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(0xfff4f3f1.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(32)
        }
        private val moreBtn = ImageButton(ctx).apply {
            val icon = ExportV3Icon(ExportV3Icon.Kind.MORE, 0xffc1c1c1.toInt())
            setImageDrawable(icon)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(13), dp(13), dp(13), dp(13))
            background = RippleDrawable(ColorStateList.valueOf(0x22ffffff), null, roundedSurface(Color.WHITE, 24))
        }
        private val statusLine = TextView(ctx).apply {
            textSize = 13f
            setTextColor(0xffafafaf.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        private val warningLine = TextView(ctx).apply {
            textSize = 12f
            setTextColor(FilmroomPalette.accent)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            visibility = View.GONE
        }
        private val stageRail = ExportStageRail(ctx).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        private val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val primaryLeft = compactPillButton(ctx, 0xff343434.toInt(), 0xffededeb.toInt())
        private val liveBtn = compactPillButton(ctx, 0xffe8a662.toInt(), 0xff211a12.toInt())
        private val secondaryRight = compactPillButton(ctx, 0xff343434.toInt(), 0xffededeb.toInt())

        var boundJobId: String? = null
            private set
        private var boundItem: ExportQueueItem.SingleCardItem? = null
        private var previewKey: String? = null
        private var previewVersion: String? = null
        private var previewCheckedAt = -10_000L
        private var previewTask: Job? = null
        private var previewGeneration = 0L
        private var sequenceTask: Job? = null
        private var introPending = false
        private var archivedUnavailable = false

        init {
            outer.layoutParams = RecyclerView.LayoutParams(-1, -2)
            coverFrame.addView(previewView, FrameLayout.LayoutParams(-1, -1))
            coverFrame.addView(placeholder, FrameLayout.LayoutParams(-1, -1))

            titleRow.addView(titleBtn, LinearLayout.LayoutParams(0, -2, 1f))
            titleRow.addView(moreBtn, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = -dp(8) })

            body.addView(titleRow, LinearLayout.LayoutParams(-1, -2))
            body.addView(statusLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            body.addView(warningLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            body.addView(stageRail, LinearLayout.LayoutParams(-1, dp(4)).apply {
                topMargin = dp(6)
                bottomMargin = dp(2)
            })
            actionRow.addView(primaryLeft, LinearLayout.LayoutParams(0, dp(48), 1f))
            actionRow.addView(liveBtn, LinearLayout.LayoutParams(0, dp(48), 0.92f).apply { marginStart = dp(8) })
            actionRow.addView(secondaryRight, LinearLayout.LayoutParams(0, dp(48), 0.92f).apply { marginStart = dp(8) })
            body.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

            card.addView(coverFrame, LinearLayout.LayoutParams(dp(92), dp(100)))
            card.addView(body, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
            outer.addView(card, FrameLayout.LayoutParams(-1, -2))

            card.setOnClickListener {
                val id = boundJobId ?: return@setOnClickListener
                if (responsive.split) callbacks.onSingleCardTap(id)
                else callbacks.onSingleTitleClick(id)
            }
            coverFrame.setOnClickListener {
                val id = boundJobId ?: return@setOnClickListener
                callbacks.onSinglePreviewClick(id)
            }
            titleBtn.setOnClickListener {
                val id = boundJobId ?: return@setOnClickListener
                if (responsive.split) callbacks.onSingleCardTap(id)
                else callbacks.onSingleTitleClick(id)
            }
            moreBtn.setOnClickListener {
                val id = boundJobId ?: return@setOnClickListener
                callbacks.onSingleMoreClick(id)
            }
        }

        fun applyReadStatus(byId: Map<String, ExportJob>) {
            val current = boundItem ?: return
            val fresh = byId[current.jobId] ?: return
            if (fresh !== current.job) {
                boundItem = current.copy(job = fresh)
                if (lastBoundJobForSeq?.id == fresh.id) {
                    lastBoundJobForSeq = fresh
                }
            }
        }

        fun historyPreview(): Bitmap? =
            previewView.currentFrame?.takeIf { !archivedUnavailable && placeholder.visibility != View.VISIBLE }

        fun visibleCompletion(viewport: Rect, minHeightPx: Int): ExportJob? {
            val item = boundItem ?: return null
            val job = item.job
            val seq = callbacks.previewSequenceFor(job.id)
            val presenting = callbacks.isPreviewSequenceEnabled() && seq.active && job.state == ExportJobState.COMPLETED
            if (job.state != ExportJobState.COMPLETED || presenting || job.completionViewed || !statusLine.isShown) return null
            val visible = Rect()
            if (!statusLine.getGlobalVisibleRect(visible)) return null
            return job.takeIf {
                visible.intersect(viewport) && visible.width() > 0 && visible.height() >= minOf(statusLine.height, minHeightPx)
            }
        }

        fun bindFull(item: ExportQueueItem.SingleCardItem) {
            val changedJob = boundJobId != item.jobId
            if (changedJob) {
                cancelAsync()
                previewView.bindJob(item.jobId)
                previewVersion = null
                previewKey = null
                previewCheckedAt = -10_000L
                introPending = false
                archivedUnavailable = item.archivedUnavailable
                placeholder.visibility = View.VISIBLE
            }
            boundJobId = item.jobId
            boundItem = item
            outer.tag = "export-job:${item.jobId}"
            previewView.tag = "job-thumbnail:${item.jobId}"
            titleBtn.tag = "card-title:${item.jobId}"
            moreBtn.tag = "card-more:${item.jobId}"
            statusLine.tag = "card-status:${item.jobId}"
            liveBtn.tag = "history-effects:${item.jobId}"

            applyMetrics()
            titleBtn.text = item.stockName
            moreBtn.contentDescription = "${item.stockName} ${ExportV3Text.MORE_ACTIONS.text(context)}"
            bindSelection(item)
            bindProgress(item)
            bindActions(item)
            syncSequenceAndThumbnail(item)
        }

        fun bindPayload(item: ExportQueueItem.SingleCardItem, mask: Int) {
            if (boundJobId != item.jobId) {
                bindFull(item)
                return
            }
            boundItem = item
            if ((mask and PAYLOAD_LAYOUT) != 0) {
                applyMetrics()
                bindSelection(item)
            }
            if ((mask and PAYLOAD_SELECTION) != 0) bindSelection(item)
            if ((mask and PAYLOAD_PROGRESS) != 0) bindProgress(item)
            if ((mask and PAYLOAD_ACTIONS) != 0) bindActions(item)
            if ((mask and PAYLOAD_COVERS) != 0 || (mask and PAYLOAD_PROGRESS) != 0) {
                syncSequenceAndThumbnail(item)
            }
        }

        private fun applyMetrics() {
            val r = responsive
            val lp = outer.layoutParams as RecyclerView.LayoutParams
            applyListItemMargins(lp, dp(r.listPaddingStartDp), dp(r.listPaddingEndDp), dp(r.cardGapDp))
            outer.layoutParams = lp

            val padV = dp(if (r.tightPhone) 10 else 12)
            val padS = dp(if (r.tightPhone) 10 else 12)
            val padE = dp(if (r.tightPhone) 12 else 14)
            card.setPaddingRelative(padS, padV, padE, padV)

            val coverLp = coverFrame.layoutParams as LinearLayout.LayoutParams
            val cw = dp(r.coverWidthDp)
            val ch = dp(r.coverHeightDp)
            if (coverLp.width != cw || coverLp.height != ch) {
                coverLp.width = cw
                coverLp.height = ch
                coverFrame.layoutParams = coverLp
            }
            val bodyLp = body.layoutParams as LinearLayout.LayoutParams
            val gap = dp(if (r.tightPhone) 11 else if (r.narrowSplit) 12 else 15)
            if (bodyLp.marginStart != gap) {
                bodyLp.marginStart = gap
                body.layoutParams = bodyLp
            }
            titleBtn.textSize = if (r.tightPhone || r.narrowSplit) 15f else 16f
            statusLine.textSize = if (r.tightPhone || r.narrowSplit) 12.5f else 13f
            val btnSize = if (r.tightPhone) 13f else 13.5f
            primaryLeft.textSize = btnSize
            liveBtn.textSize = btnSize
            secondaryRight.textSize = btnSize
        }

        private fun bindSelection(item: ExportQueueItem.SingleCardItem) {
            val highlight = responsive.split && item.selected
            card.background = if (highlight) {
                roundedSurface(0xff2d2924.toInt(), 16, 1.5f, FilmroomPalette.accent)
            } else {
                roundedSurface(0xff232323.toInt(), 16)
            }
            card.isSelected = highlight
            if (item.canOpen) {
                val leftBg = if (highlight) 0xff443b33.toInt() else 0xff343434.toInt()
                val leftInk = if (highlight) 0xfffff0df.toInt() else 0xffededeb.toInt()
                stylePill(primaryLeft, leftBg, leftInk, ExportV3Icon.Kind.EYE, 17)
            }
        }

        private fun bindProgress(item: ExportQueueItem.SingleCardItem) {
            val job = item.job
            val statusColor = when {
                item.presentingCompletion || job.state == ExportJobState.RUNNING || job.state == ExportJobState.PAUSED ->
                    FilmroomPalette.accent
                job.state == ExportJobState.FAILED -> 0xfff59884.toInt()
                else -> 0xffafafaf.toInt()
            }
            val text = if (item.detailLine.isNotBlank() && item.detailLine != item.statusText) {
                "${item.statusText} · ${item.detailLine}"
            } else {
                item.statusText
            }
            if (statusLine.text.toString() != text) statusLine.text = text
            statusLine.setTextColor(statusColor)

            if (!item.warningText.isNullOrBlank()) {
                warningLine.visibility = View.VISIBLE
                if (warningLine.text.toString() != item.warningText) warningLine.text = item.warningText
                warningLine.setTextColor(if (job.state == ExportJobState.FAILED) 0xfff59884.toInt() else FilmroomPalette.accent)
            } else {
                warningLine.visibility = View.GONE
            }

            stageRail.visibility = if (item.showProgressBar) View.VISIBLE else View.GONE
            if (item.showProgressBar) {
                stageRail.bind(item.progressStage, item.progressPercent, item.progressComplete, item.progressActive)
            }
        }

        private fun bindActions(item: ExportQueueItem.SingleCardItem) {
            val job = item.job
            val highlight = responsive.split && item.selected
            val busyDisabled = item.working || item.historyReserved

            if (item.canOpen) {
                primaryLeft.visibility = View.VISIBLE
                primaryLeft.tag = "card-preview:${item.jobId}"
                primaryLeft.text = ExportV3Text.PREVIEW.text(context)
                primaryLeft.contentDescription = "${item.stockName} ${ExportV3Text.PREVIEW.text(context)}"
                primaryLeft.isEnabled = true
                primaryLeft.alpha = 1f
                val leftBg = if (highlight) 0xff443b33.toInt() else 0xff343434.toInt()
                val leftInk = if (highlight) 0xfffff0df.toInt() else 0xffededeb.toInt()
                stylePill(primaryLeft, leftBg, leftInk, ExportV3Icon.Kind.EYE, 17)
                primaryLeft.setOnClickListener { callbacks.onSinglePreviewClick(item.jobId) }

                liveBtn.visibility = View.VISIBLE
                liveBtn.text = ExportV3Text.LIVE.text(context)
                liveBtn.contentDescription = "${item.stockName} ${ExportV3Text.PLAY_LIVE.text(context)}"
                liveBtn.isEnabled = true
                liveBtn.alpha = 1f
                stylePill(liveBtn, 0xffe8a662.toInt(), 0xff211a12.toInt(), ExportV3Icon.Kind.LIVE, 17)
                liveBtn.setOnClickListener { callbacks.onSingleLiveClick(item.jobId) }

                secondaryRight.visibility = View.GONE
                secondaryRight.setOnClickListener(null)
            } else if (item.canRetry) {
                primaryLeft.visibility = View.VISIBLE
                primaryLeft.tag = "card-retry:${item.jobId}"
                val isPaused = job.state == ExportJobState.PAUSED
                primaryLeft.text = L10n.text(if (isPaused) R.string.text_7c9691192f1b else R.string.text_b8784c8dd563)
                primaryLeft.contentDescription = L10n.text(R.string.text_183e988f1288, item.serialNumber, primaryLeft.text)
                primaryLeft.isEnabled = !busyDisabled
                primaryLeft.alpha = if (busyDisabled) 0.45f else 1f
                stylePill(
                    primaryLeft,
                    0xff473629.toInt(),
                    0xffffbd78.toInt(),
                    if (isPaused) ExportV3Icon.Kind.PLAY else ExportV3Icon.Kind.RESET,
                    15,
                )
                primaryLeft.setOnClickListener { callbacks.onSingleRetryClick(item.jobId) }

                liveBtn.visibility = View.GONE
                liveBtn.setOnClickListener(null)

                if (item.canCancel) {
                    secondaryRight.visibility = View.VISIBLE
                    secondaryRight.tag = "card-cancel:${item.jobId}"
                    secondaryRight.text = L10n.text(R.string.text_2cd0f3be8738)
                    secondaryRight.contentDescription = L10n.text(R.string.text_38952e7e372e, item.serialNumber)
                    secondaryRight.isEnabled = !busyDisabled
                    secondaryRight.alpha = if (busyDisabled) 0.45f else 1f
                    stylePill(secondaryRight, 0xff343434.toInt(), 0xffededeb.toInt(), null)
                    secondaryRight.setOnClickListener { callbacks.onSingleCancelClick(item.jobId) }
                } else {
                    secondaryRight.visibility = View.VISIBLE
                    secondaryRight.tag = "card-detail:${item.jobId}"
                    secondaryRight.text = L10n.text(R.string.text_979a332955c8)
                    secondaryRight.contentDescription = L10n.text(R.string.text_a9e8a732c910, item.serialNumber)
                    secondaryRight.isEnabled = true
                    secondaryRight.alpha = 1f
                    stylePill(secondaryRight, 0xff343434.toInt(), 0xffededeb.toInt(), ExportV3Icon.Kind.INFO, 16)
                    secondaryRight.setOnClickListener { callbacks.onSingleTitleClick(item.jobId) }
                }
            } else {
                primaryLeft.visibility = View.VISIBLE
                primaryLeft.tag = "card-detail:${item.jobId}"
                primaryLeft.text = L10n.text(R.string.text_979a332955c8)
                primaryLeft.contentDescription = L10n.text(R.string.text_a9e8a732c910, item.serialNumber)
                primaryLeft.isEnabled = true
                primaryLeft.alpha = 1f
                stylePill(primaryLeft, 0xff343434.toInt(), 0xffededeb.toInt(), ExportV3Icon.Kind.INFO, 16)
                primaryLeft.setOnClickListener { callbacks.onSingleTitleClick(item.jobId) }

                liveBtn.visibility = View.GONE
                liveBtn.setOnClickListener(null)

                if (item.canCancel) {
                    secondaryRight.visibility = View.VISIBLE
                    secondaryRight.tag = "card-cancel:${item.jobId}"
                    secondaryRight.text = L10n.text(R.string.text_2cd0f3be8738)
                    secondaryRight.contentDescription = L10n.text(R.string.text_38952e7e372e, item.serialNumber)
                    secondaryRight.isEnabled = !busyDisabled
                    secondaryRight.alpha = if (busyDisabled) 0.45f else 1f
                    stylePill(secondaryRight, 0xff343434.toInt(), 0xffededeb.toInt(), null)
                    secondaryRight.setOnClickListener { callbacks.onSingleCancelClick(item.jobId) }
                } else {
                    secondaryRight.visibility = View.GONE
                    secondaryRight.setOnClickListener(null)
                }
            }
        }

        private var lastBoundJobForSeq: ExportJob? = null

        private fun syncSequenceAndThumbnail(item: ExportQueueItem.SingleCardItem) {
            val previous = lastBoundJobForSeq?.takeIf { it.id == item.jobId }
            val job = item.job
            lastBoundJobForSeq = job
            val seq = callbacks.previewSequenceFor(job.id)
            if (previous == null && seq.active && !callbacks.pendingPresentation(job.id)) seq.reset()
            if (job.state in setOf(ExportJobState.PENDING, ExportJobState.RETRY) ||
                (previous != null && job.progress.stage < previous.progress.stage)
            ) seq.reset()
            if (!job.archivedHistory && callbacks.isPreviewSequenceEnabled() && !seq.started &&
                job.state in setOf(ExportJobState.RUNNING, ExportJobState.COMPLETED)
            ) {
                val startedAt = callbacks.jobDirectory(job.id)?.let(ScanPreviewStore::startedAtMillis)
                if (job.state == ExportJobState.RUNNING || (!job.completionViewed && startedAt != null)) {
                    seq.start()
                    if (job.state == ExportJobState.RUNNING && callbacks.isHostResumed() &&
                        (startedAt == null || startedAt >= callbacks.foregroundSince())
                    ) {
                        seq.visibility(true, callbacks.previewClock())
                    }
                }
            }
            refreshSequenceTimeline(job, seq)
            seq.finish(callbacks.previewClock())
            if (!callbacks.isPreviewSequenceEnabled() || job.state in setOf(ExportJobState.FAILED, ExportJobState.CANCELLED, ExportJobState.PAUSED)) {
                seq.stop()
                sequenceTask?.cancel()
                sequenceTask = null
                if (job.state in setOf(ExportJobState.FAILED, ExportJobState.CANCELLED, ExportJobState.PAUSED)) {
                    previewGeneration++
                    previewTask?.cancel()
                    previewKey = null
                }
            }
            if (job.state == ExportJobState.RUNNING && job.progress.displayStage == 1 && !callbacks.seenIntro(job.id)) {
                introPending = true
                callbacks.markSeenIntro(job.id)
            }
            if (job.progress.displayStage > 1) introPending = false
            notifySequenceState(job, seq)
            refreshThumbnail(force = false)
        }

        private fun notifySequenceState(job: ExportJob, seq: ExportPreviewSequence) {
            callbacks.rememberPresentation(job.id, seq.active)
            val finishing = callbacks.isPreviewSequenceEnabled() && seq.active && job.state == ExportJobState.COMPLETED
            val (stage, pct) = seq.constrainProgress(job.progress.displayStage, job.progress.displayPercent, job.progress.measured)
            val progressText = if (seq.active && (job.state == ExportJobState.RUNNING || finishing)) {
                if (stage == 7) {
                    dev.filmroom.engine.ExportDisplayProgress(7, (pct ?: 0).toLong(), if (pct == null) 0 else 100, measured = pct != null).compactText
                } else {
                    dev.filmroom.engine.ExportDisplayProgress(stage, visual = dev.filmroom.engine.ExportVisualProgress(stage, pct)).compactText
                }
            } else {
                dev.filmroom.ExportJobPresentation.from(job).progress
            }
            val currentItem = boundItem
            if (currentItem != null && currentItem.jobId == job.id) {
                val canOpenNow = job.isSinglePreviewable(finishing)
                val showBarNow = !job.archivedHistory && (finishing || job.state in setOf(ExportJobState.RUNNING, ExportJobState.PAUSED, ExportJobState.FAILED))
                val resolvedWarning = if (finishing) null else when {
                    job.archivedHistory && archivedUnavailable -> context.getString(R.string.backup_history_no_photos)
                    job.state == ExportJobState.COMPLETED && !job.archivedHistory && !job.metadataWarning.isNullOrBlank() ->
                        context.getString(R.string.flow_metadata)
                    job.state == ExportJobState.COMPLETED && !job.archivedHistory ->
                        job.messageUi?.render()?.takeUnless {
                            it == context.getString(R.string.text_1bd91a7d0c53) ||
                                it == context.getString(R.string.text_e0cc395f6b84)
                        }
                    else -> currentItem.warningText
                }
                val updated = currentItem.copy(
                    presentingCompletion = finishing,
                    canOpen = canOpenNow,
                    statusText = if (finishing) L10n.text(R.string.text_9aaf67962338) else dev.filmroom.ExportJobPresentation.from(job).status,
                    progressText = progressText,
                    detailLine = if (finishing || job.state == ExportJobState.RUNNING) progressText.replace('\n', ' ') else currentItem.detailLine,
                    warningText = resolvedWarning?.takeIf { it.isNotBlank() },
                    progressStage = stage,
                    progressPercent = pct,
                    showProgressBar = showBarNow,
                    progressComplete = !finishing && job.state == ExportJobState.COMPLETED && job.progress.stage == 8 && job.progress.percent == 100,
                    progressActive = job.state == ExportJobState.RUNNING || finishing,
                )
                boundItem = updated
                bindProgress(updated)
                bindActions(updated)
            }
            callbacks.onSinglePresentationChanged(job.id, finishing, callbacks.isPreviewSequenceEnabled() && seq.active, stage, pct, progressText)
        }

        private fun refreshSequenceTimeline(job: ExportJob, seq: ExportPreviewSequence) {
            if (!seq.needsTimeline) return
            val dir = callbacks.jobDirectory(job.id) ?: return
            val start = ScanPreviewStore.startedAtMillis(dir)
            val now = callbacks.previewClock()
            val wall = callbacks.previewWallClock()
            fun clock(time: Long?) = time?.takeIf { it > 0 }?.let { now - (wall - it).coerceAtLeast(0) }
            val originalAt = start?.let { began ->
                File(dir, "original-preview.jpg").takeIf { it.isFile && it.length() > 0 }?.let { maxOf(began, it.lastModified()) }
            }
            val negativeAt = NegativePreviewStore.readyAtMillis(dir)
            val scan = ScanPreviewStore.select(dir)
            val final = File(dir, "final-preview.jpg").takeIf { job.state == ExportJobState.COMPLETED && it.isFile && it.length() > 0 }
            val positiveAt = listOfNotNull(scan, final).map { it.lastModified() }.filter { start == null || it >= start }.minOrNull()
            seq.timeline(
                clock(originalAt),
                clock(negativeAt),
                clock(positiveAt),
                !NegativePreviewStore.pending(dir) && (job.state == ExportJobState.COMPLETED || job.progress.displayStage >= 6),
            )
        }

        private fun scheduleSequence(job: ExportJob, seq: ExportPreviewSequence, visible: Boolean) {
            sequenceTask?.cancel()
            sequenceTask = null
            if (!visible || !seq.active) return
            val remaining = seq.remaining(callbacks.previewClock())
            val id = job.id
            sequenceTask = scope.launch {
                delay(if (remaining > 0) remaining else 300L)
                sequenceTask = null
                if (boundJobId != id) return@launch
                seq.finish(callbacks.previewClock())
                previewKey = null
                boundItem?.job?.let { current ->
                    notifySequenceState(current, seq)
                    refreshThumbnail(force = true)
                }
            }
        }

        internal val statusView: TextView get() = statusLine
        internal val warningView: TextView get() = warningLine
        internal val previewActionView: Button get() = primaryLeft
        internal val liveActionView: Button get() = liveBtn
        internal val placeholderView: ImageView get() = placeholder
        internal val previewViewRef: ExportPreviewView get() = previewView
        internal val previewSequence: ExportPreviewSequence? get() = boundJobId?.let(callbacks::previewSequenceFor)
        internal val currentPreviewTask: Job? get() = previewTask
        internal val isArchivedUnavailable: Boolean get() = archivedUnavailable

        fun resumeCompleted(job: ExportJob) {
            val old = boundItem?.job ?: return
            if (old.state != ExportJobState.RUNNING || old.createdAt != job.createdAt) return
            pauseVisuals()
            val item = boundItem?.copy(job = job) ?: return
            boundItem = item
            syncSequenceAndThumbnail(item)
        }

        fun onAttached() {
            refreshThumbnail(force = false)
        }

        fun onDetached() {
            pauseVisuals()
            // Release offscreen bitmaps immediately when scrolled out of viewport while active.
            if (callbacks.isHostResumed()) {
                previewView.release()
                previewVersion = null
                placeholder.visibility = View.VISIBLE
            }
        }

        fun pauseVisuals() {
            boundJobId?.let { id ->
                callbacks.previewSequenceFor(id).visibility(false, callbacks.previewClock())
            }
            sequenceTask?.cancel()
            sequenceTask = null
            stageRail.pause()
            previewView.setForeground(false)
            previewGeneration++
            previewTask?.cancel()
            previewTask = null
            previewKey = null
        }

        private fun cancelAsync() {
            previewGeneration++
            if (previewTask?.isActive == true) imageLoader.metrics.cancelledRequests.incrementAndGet()
            previewTask?.cancel()
            previewTask = null
            sequenceTask?.cancel()
            sequenceTask = null
        }

        fun recycle() {
            cancelAsync()
            stageRail.pause()
            stageRail.visibility = View.GONE
            previewView.release()
            previewView.contentDescription = null
            placeholder.visibility = View.VISIBLE
            boundJobId = null
            boundItem = null
            lastBoundJobForSeq = null
            previewKey = null
            previewVersion = null
        }

        fun refreshThumbnail(force: Boolean) {
            val item = boundItem ?: return
            val job = item.job
            val id = job.id
            if (job.archivedHistory) {
                loadArchivedThumbnail(job, force)
                return
            }
            // Wait for onViewAttachedToWindow() during initial RecyclerView bind so we never
            // launch a phantom decode with visible=false that cancels the dwell timer.
            if (!outer.isAttachedToWindow) return
            val visible = callbacks.isHostResumed()
            stageRail.setViewportVisible(visible)
            previewView.setForeground(visible)
            val seq = callbacks.previewSequenceFor(id)
            refreshSequenceTimeline(job, seq)
            seq.visibility(visible, callbacks.previewClock())
            seq.finish(callbacks.previewClock())
            scheduleSequence(job, seq, visible)
            if (job.state == ExportJobState.COMPLETED && !seq.active && previewVersion?.contains("negative-preview") == true) {
                previewView.release()
                previewVersion = null
                placeholder.visibility = View.VISIBLE
            }
            val visibleStage = seq.constrain(job.progress.displayStage, job.progress.displayPercent).first
            previewView.setBreathing(
                (job.state == ExportJobState.RUNNING || seq.active) && visibleStage in 2..4 && previewVersion?.contains("negative-preview") != true,
                visibleStage == 3,
            )
            if (!visible) return
            if (!force && job.state in setOf(ExportJobState.CANCELLED, ExportJobState.FAILED) && previewVersion != null) return

            val dir = callbacks.jobDirectory(id) ?: return
            val stageFourComplete = job.progress.displayStage == 4 && job.progress.displayPercent == 100
            val sequenceActive = seq.active
            val sequencePhase = seq.phase
            val negativeName = seq.negativeName
            val sequenceHolding = seq.remaining(callbacks.previewClock()) > 0
            val previewAttempt = ScanPreviewStore.token(dir)
            val finalFile = File(dir, "final-preview.jpg")
            val finalRevision = "${finalFile.lastModified()}:${finalFile.length()}"
            val key = "${job.state}:${job.progress.displayStage}:$stageFourComplete:$sequenceActive:$sequencePhase:$sequenceHolding:$previewAttempt:$finalRevision"
            val now = callbacks.previewClock()
            if (!force && previewKey == key && now - previewCheckedAt < 1000L) return

            previewKey = key
            previewCheckedAt = now
            if (previewTask?.isActive == true) imageLoader.metrics.cancelledRequests.incrementAndGet()
            previewTask?.cancel()
            val generation = ++previewGeneration
            val knownVersion = previewVersion
            previewTask = scope.launch {
                var ownedBitmap: Bitmap? = null
                try {
                    val (loadedPreview, positiveUnavailable, negativeAvailable) = imageLoader.withThumbPermit {
                        withContext(Dispatchers.IO) {
                            val diskSelection = ExportPreviewSelection.select(dir, job.state, job.progress.displayStage, stageFourComplete, negativeName)
                            fun positive(file: File?) = file?.name == "final-preview.jpg" || file?.name?.startsWith("scan-preview-") == true
                            val newest = if (job.state == ExportJobState.COMPLETED && job.mediaUri != null && !positive(diskSelection.file)) {
                                ExportPreviewSelection(finalFile, L10n.text(R.string.text_1a418b9270f7))
                            } else diskSelection
                            var posUnavailable = !positive(newest.file)
                            val original = ExportPreviewSelection.select(dir, ExportJobState.RUNNING, 1)
                            val negative = ExportPreviewSelection.select(dir, ExportJobState.RUNNING, 5, negativeName = negativeName)
                            var negAvailable = NegativePreviewStore.isNegative(negative.file)
                            val pendingNegative = !NegativePreviewStore.isNegative(negative.file) && (NegativePreviewStore.pending(dir) || job.state == ExportJobState.RUNNING)
                            val selected = when {
                                sequenceActive && sequencePhase <= 1 && pendingNegative && original.file?.name == "original-preview.jpg" -> original
                                sequenceActive && sequencePhase <= 1 && (sequencePhase == 0 || sequenceHolding) && original.file?.name == "original-preview.jpg" -> original
                                sequenceActive && sequencePhase <= 2 && NegativePreviewStore.isNegative(negative.file) &&
                                    ((sequencePhase == 2 && (sequenceHolding || !positive(newest.file))) || (sequencePhase < 2 && positive(newest.file))) -> negative
                                else -> newest
                            }
                            suspend fun loadCandidate(sel: ExportPreviewSelection): Triple<ExportPreviewSelection, String, Bitmap?> {
                                val contour = sel.file?.name == "original-preview.jpg" && job.progress.displayStage >= 1 &&
                                    (sequenceActive || job.state !in setOf(ExportJobState.PENDING, ExportJobState.RETRY, ExportJobState.COMPLETED))
                                val version = sel.file?.let {
                                    "${it.name}:${it.lastModified()}:${it.length()}:${if (contour) "v${ExportContourCache.VERSION}:contour" else "photo"}"
                                } ?: "absent"
                                currentCoroutineContext().ensureActive()
                                val cachedContour = if (contour && version != knownVersion) ExportContourCache.find("$id:$version") else null
                                val bmp = if (version != knownVersion) cachedContour ?: sel.file?.let { file ->
                                    try {
                                        (
                                            (
                                                try {
                                                    if (file.isFile && file.length() > 0) callbacks.decodeThumbnailFile(file) else null
                                                } catch (c: CancellationException) {
                                                    throw c
                                                } catch (_: Exception) {
                                                    null
                                                } catch (_: OutOfMemoryError) {
                                                    null
                                                }
                                                ) ?: if (positive(file) && job.state == ExportJobState.COMPLETED && job.mediaUri != null) {
                                                try {
                                                    callbacks.decodeSavedThumbnail(job.mediaUri)
                                                } catch (c: CancellationException) {
                                                    throw c
                                                } catch (_: Exception) {
                                                    null
                                                } catch (_: OutOfMemoryError) {
                                                    null
                                                }
                                            } else null
                                            )?.let { decoded ->
                                            val source = if (file.name == "final-preview.jpg" && job.state == ExportJobState.COMPLETED &&
                                                job.mediaUri != null && maxOf(decoded.width, decoded.height) < ExportFinalPreview.MAX_EDGE
                                            ) {
                                                val upgraded = try {
                                                    callbacks.decodeSavedThumbnail(job.mediaUri)
                                                } catch (c: CancellationException) {
                                                    decoded.recycle()
                                                    throw c
                                                } catch (_: Exception) {
                                                    null
                                                } catch (_: OutOfMemoryError) {
                                                    null
                                                }
                                                if (upgraded != null && maxOf(upgraded.width, upgraded.height) > maxOf(decoded.width, decoded.height)) {
                                                    decoded.recycle()
                                                    upgraded
                                                } else {
                                                    upgraded?.takeUnless { it === decoded }?.recycle()
                                                    decoded
                                                }
                                            } else decoded
                                            if (contour) {
                                                try {
                                                    val cacheKey = "$id:$version"
                                                    val ctx = currentCoroutineContext()
                                                    ctx.ensureActive()
                                                    ExportContourCache.find(cacheKey) ?: BorderMemoryAdmission.withBudget(
                                                        ExportContourCache.WORKING_BYTES,
                                                        { NativeWorkReservations.snapshot(context) },
                                                    ) { ExportContourCache.get(cacheKey, source) { ctx.ensureActive() } }
                                                } finally {
                                                    source.recycle()
                                                }
                                            } else {
                                                source.also { ownedBitmap = it }
                                            }
                                        }
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (_: OutOfMemoryError) {
                                        null
                                    } catch (_: Exception) {
                                        null
                                    }
                                } else null
                                if (positive(sel.file) && version != knownVersion) posUnavailable = bmp == null
                                if (NegativePreviewStore.isNegative(sel.file)) negAvailable = bmp != null || version == knownVersion
                                return Triple(sel, version, bmp)
                            }

                            val alternatives = if (sequenceActive && sequencePhase <= 2) {
                                NegativePreviewStore.alternatives(dir, negativeName).map { ExportPreviewSelection(it, negative.label) }
                            } else emptyList()
                            val candidates = (
                                listOf(selected) + alternatives + listOfNotNull(
                                    newest.takeUnless { sequenceActive && sequencePhase <= 1 && (pendingNegative || NegativePreviewStore.pending(dir)) },
                                )
                                ).distinctBy { it.file }
                            var loaded = loadCandidate(candidates.first())
                            for (candidate in candidates.drop(1)) {
                                if (loaded.third != null || loaded.second == knownVersion) break
                                loaded = loadCandidate(candidate)
                            }
                            Triple(loaded, posUnavailable, negAvailable)
                        }
                    }

                    val (selection, version, bitmap) = loadedPreview
                    val scanStillCurrent = ScanPreviewStore.token(dir) == previewAttempt && (
                        selection.file?.let { file ->
                            when {
                                NegativePreviewStore.isNegative(file) -> NegativePreviewStore.current(dir, file)
                                file.name.startsWith("scan-preview-") -> ScanPreviewStore.select(dir)?.name == file.name
                                else -> true
                            }
                        } ?: true
                        )
                    val selectedPhase = when {
                        version.endsWith(":contour") -> 1
                        NegativePreviewStore.isNegative(selection.file) -> 2
                        else -> 3
                    }
                    if (boundJobId != id || previewGeneration != generation || previewKey != key) {
                        imageLoader.metrics.staleDrops.incrementAndGet()
                        return@launch
                    }
                    val stillVisible = outer.isAttachedToWindow && callbacks.isHostResumed()
                    if (scanStillCurrent && version != previewVersion && bitmap != null && (!seq.active || selectedPhase >= seq.phase)) {
                        val intro = (introPending || (seq.active && seq.phase == 0)) && version.endsWith(":contour")
                        introPending = false
                        previewVersion = version
                        if (selectedPhase == 2) selection.file?.name?.let { seq.rememberNegative(it) }
                        seq.shown(selectedPhase, callbacks.previewClock())
                        val negativeFile = selection.file
                        val onDraw: (() -> Unit)? = if (selectedPhase == 2 && previewAttempt != null && negativeFile != null) {
                            { NegativePreviewDiagnostics.drawn(previewAttempt, negativeFile) }
                        } else null
                        previewView.show(
                            bitmap,
                            version,
                            intro,
                            if (seq.active) seq.remaining(callbacks.previewClock()) else ExportPreviewView.FADE_DURATION_MS,
                            onDraw,
                        )
                        ownedBitmap = null
                        val currentJob = boundItem?.job ?: job
                        notifySequenceState(currentJob, seq)
                        scheduleSequence(currentJob, seq, stillVisible)
                        val shownStage = seq.constrain(currentJob.progress.displayStage, currentJob.progress.displayPercent).first
                        previewView.setBreathing(
                            (currentJob.state == ExportJobState.RUNNING || seq.active) && shownStage in 2..4 && !NegativePreviewStore.isNegative(selection.file),
                            shownStage == 3,
                        )
                        placeholder.visibility = View.GONE
                        previewView.contentDescription = if (version.endsWith(":contour")) {
                            L10n.text(R.string.export_progress_preview)
                        } else selection.label
                    }
                    val noPositive = job.state == ExportJobState.COMPLETED && seq.phase >= 1 &&
                        seq.remaining(callbacks.previewClock()) == 0L && positiveUnavailable &&
                        (seq.phase >= 2 || !negativeAvailable)
                    if (scanStillCurrent && (noPositive || (bitmap == null && version != previewVersion)) &&
                        job.state == ExportJobState.COMPLETED && !NegativePreviewStore.pending(dir)
                    ) {
                        seq.stop()
                        sequenceTask?.cancel()
                        sequenceTask = null
                        notifySequenceState(boundItem?.job ?: job, seq)
                        if (previewVersion?.contains("negative-preview") == true) {
                            previewView.release()
                            previewVersion = null
                            placeholder.visibility = View.VISIBLE
                        }
                    }
                } finally {
                    ownedBitmap?.recycle()
                }
            }
        }

        private fun loadArchivedThumbnail(job: ExportJob, force: Boolean) {
            if (!outer.isAttachedToWindow) return
            if (!callbacks.isHostResumed()) {
                cancelAsync()
                previewKey = null
                previewView.release()
                placeholder.visibility = View.VISIBLE
                return
            }
            val key = "archive:${job.mediaUri}"
            if (!force && previewKey == key) return
            previewKey = key
            previewTask?.cancel()
            val generation = ++previewGeneration
            val id = job.id
            previewTask = scope.launch {
                var owned: Bitmap? = null
                try {
                    imageLoader.withThumbPermit {
                        withContext(Dispatchers.IO) {
                            owned = if (BackupMediaLink.readable(context, job)) {
                                try {
                                    callbacks.decodeSavedThumbnail(job.mediaUri!!)
                                } catch (_: OutOfMemoryError) {
                                    null
                                }
                            } else null
                        }
                    }
                    if (boundJobId != id || generation != previewGeneration || boundItem?.job?.mediaUri != job.mediaUri) {
                        imageLoader.metrics.staleDrops.incrementAndGet()
                        return@launch
                    }
                    val bitmap = owned
                    archivedUnavailable = bitmap == null
                    syncArchivedUnavailableUi(id, archivedUnavailable)
                    callbacks.onArchivedAvailabilityChanged(id, archivedUnavailable)
                    if (bitmap != null) {
                        previewView.show(bitmap, key, false, 0L)
                        owned = null
                        previewView.setForeground(true)
                        placeholder.visibility = View.GONE
                    } else {
                        previewView.release()
                        placeholder.visibility = View.VISIBLE
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    if (boundJobId == id && generation == previewGeneration) {
                        archivedUnavailable = true
                        syncArchivedUnavailableUi(id, true)
                        callbacks.onArchivedAvailabilityChanged(id, true)
                    }
                } finally {
                    owned?.recycle()
                }
            }
        }

        private fun syncArchivedUnavailableUi(jobId: String, unavailable: Boolean) {
            val currentItem = boundItem ?: return
            if (currentItem.jobId != jobId || !currentItem.job.archivedHistory) return
            val warning = if (unavailable) context.getString(R.string.backup_history_no_photos) else null
            val detail = if (unavailable) context.getString(R.string.backup_history_no_photos) else ExportQueueProjector.shortTime(context, currentItem.job.exportMillis ?: currentItem.job.createdAt)
            val updated = currentItem.copy(
                archivedUnavailable = unavailable,
                detailLine = detail,
                warningText = warning,
            )
            boundItem = updated
            bindProgress(updated)
        }
    }

    // ==================== 2. BATCH CARD VIEW HOLDER ====================
    private inner class BatchCardViewHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val outer = itemView as FrameLayout
        private val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        private val coverStack = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
        }
        private val leafFrames = List(3) { index ->
            FrameLayout(ctx).apply {
                background = roundedSurface(0xff333333.toInt(), 9, 1.6f, 0xff232323.toInt())
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }
        private val leafImages = List(3) { index ->
            ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                val brightness = when (index) {
                    0 -> 1f // Front-most photo (clear)
                    1 -> 0.86f // Middle photo (slightly dimmed)
                    else -> 0.68f // Back photo (dimmed)
                }
                if (brightness < 1f) {
                    colorFilter = ColorMatrixColorFilter(
                        ColorMatrix().apply { setScale(brightness, brightness, brightness, 1f) },
                    )
                }
            }
        }
        private val leafTasks = arrayOfNulls<Job>(3)
        private val leafGens = LongArray(3)
        private val leafKeys = arrayOfNulls<String>(3)

        private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        private val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val titleContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val titleText = TextView(ctx).apply {
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(0xfff4f3f1.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        private val countBadge = TextView(ctx).apply {
            textSize = 13.5f
            setTextColor(0xffc1c1c1.toInt())
            maxLines = 1
            includeFontPadding = false
        }
        private val moreBtn = ImageButton(ctx).apply {
            setImageDrawable(ExportV3Icon(ExportV3Icon.Kind.MORE, 0xffc1c1c1.toInt()))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(13), dp(13), dp(13), dp(13))
            background = RippleDrawable(ColorStateList.valueOf(0x22ffffff), null, roundedSurface(Color.WHITE, 24))
        }
        private val statusRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val statusText = TextView(ctx).apply {
            textSize = 13f
            setTextColor(0xffafafaf.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        private val percentText = TextView(ctx).apply {
            textSize = 12f
            setTextColor(FilmroomPalette.accent)
            includeFontPadding = false
            visibility = View.GONE
        }
        private val rail = BatchQueueRail(ctx).apply { visibility = View.GONE }
        private val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val primaryLeft = compactPillButton(ctx, 0xff343434.toInt(), 0xffededeb.toInt())
        private val liveBtn = compactPillButton(ctx, 0xffe8a662.toInt(), 0xff211a12.toInt())
        private val cancelBtn = compactPillButton(ctx, 0xff343434.toInt(), 0xffededeb.toInt())

        private var boundItem: ExportQueueItem.BatchCardItem? = null

        init {
            outer.layoutParams = RecyclerView.LayoutParams(-1, -2)
            // Add back-to-front so index 0 sits cleanly in front at bottom-start.
            for (i in 2 downTo 0) {
                leafFrames[i].addView(leafImages[i], FrameLayout.LayoutParams(-1, -1))
                coverStack.addView(leafFrames[i], FrameLayout.LayoutParams(dp(82), dp(90)).apply {
                    marginStart = dp(i * 5)
                    topMargin = dp((2 - i) * 5)
                })
            }

            titleContainer.addView(titleText, LinearLayout.LayoutParams(0, -2, 1f))
            titleContainer.addView(countBadge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            titleRow.addView(titleContainer, LinearLayout.LayoutParams(0, -2, 1f))
            titleRow.addView(moreBtn, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = -dp(8) })

            statusRow.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))
            statusRow.addView(percentText, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })

            body.addView(titleRow, LinearLayout.LayoutParams(-1, -2))
            body.addView(statusRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            body.addView(rail, LinearLayout.LayoutParams(-1, dp(4)).apply {
                topMargin = dp(6)
                bottomMargin = dp(2)
            })
            actionRow.addView(primaryLeft, LinearLayout.LayoutParams(0, dp(48), 1f))
            actionRow.addView(liveBtn, LinearLayout.LayoutParams(0, dp(48), 0.92f).apply { marginStart = dp(8) })
            actionRow.addView(cancelBtn, LinearLayout.LayoutParams(0, dp(48), 0.92f).apply { marginStart = dp(8) })
            body.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

            card.addView(coverStack, LinearLayout.LayoutParams(dp(92), dp(100)))
            card.addView(body, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
            outer.addView(card, FrameLayout.LayoutParams(-1, -2))

            card.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                if (responsive.split) callbacks.onBatchCardTap(item.rowKey)
                else callbacks.onBatchTitleClick(item.rowKey)
            }
            coverStack.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                callbacks.onBatchCoverTap(item.rowKey)
            }
            moreBtn.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                callbacks.onBatchMoreClick(item.rowKey)
            }
        }

        fun applyReadStatus(byId: Map<String, ExportJob>) {
            val current = boundItem ?: return
            var changed = false
            val updatedMembers = current.row.jobs.map { member ->
                val fresh = byId[member.id]
                if (fresh != null && fresh !== member) {
                    changed = true
                    fresh
                } else member
            }
            if (changed) {
                boundItem = current.copy(row = dev.filmroom.export.BatchQueueRow(updatedMembers))
            }
        }

        fun visibleCompletions(viewport: Rect, minHeightPx: Int): List<ExportJob> {
            val item = boundItem ?: return emptyList()
            if (item.savedCount == 0 || !statusText.isShown) return emptyList()
            val visible = Rect()
            if (!statusText.getGlobalVisibleRect(visible) || !visible.intersect(viewport) ||
                visible.height() < minOf(statusText.height, minHeightPx)
            ) return emptyList()
            return item.row.jobs.filter { it.state == ExportJobState.COMPLETED && !it.completionViewed }
        }

        fun bindFull(item: ExportQueueItem.BatchCardItem) {
            val changedBatch = boundItem?.batchId != item.batchId
            if (changedBatch) {
                releaseCovers()
            }
            boundItem = item
            outer.tag = "export-${item.rowKey}"
            coverStack.tag = "batch-cover-stack:${item.rowKey}"
            moreBtn.tag = "card-more:${item.rowKey}"
            statusText.tag = "card-status:${item.rowKey}"
            liveBtn.tag = "history-effects:${item.rowKey}"

            applyMetrics(item)
            titleText.text = item.stockName
            countBadge.text = ExportV3Text.BATCH_COUNT.text(context, item.totalCount)
            moreBtn.contentDescription = "${item.stockName} ${ExportV3Text.MORE_ACTIONS.text(context)}"
            bindSelectionAndExpanded(item)
            bindProgress(item)
            bindActions(item)
            bindCovers(item)
        }

        fun bindPayload(item: ExportQueueItem.BatchCardItem, mask: Int) {
            if (boundItem?.batchId != item.batchId) {
                bindFull(item)
                return
            }
            boundItem = item
            if ((mask and PAYLOAD_LAYOUT) != 0) {
                applyMetrics(item)
                bindSelectionAndExpanded(item)
                bindActions(item)
            }
            if ((mask and PAYLOAD_SELECTION) != 0 || (mask and PAYLOAD_EXPANDED) != 0) {
                bindSelectionAndExpanded(item)
                bindActions(item)
            }
            if ((mask and PAYLOAD_PROGRESS) != 0) bindProgress(item)
            if ((mask and PAYLOAD_ACTIONS) != 0) bindActions(item)
            if ((mask and PAYLOAD_COVERS) != 0) bindCovers(item)
        }

        private fun applyMetrics(item: ExportQueueItem.BatchCardItem) {
            val r = responsive
            val lp = outer.layoutParams as RecyclerView.LayoutParams
            val bottomGap = if (item.expanded) dp(4) else dp(r.cardGapDp)
            applyListItemMargins(lp, dp(r.listPaddingStartDp), dp(r.listPaddingEndDp), bottomGap)
            outer.layoutParams = lp

            val padV = dp(if (r.tightPhone) 10 else 12)
            val padS = dp(if (r.tightPhone) 10 else 12)
            val padE = dp(if (r.tightPhone) 12 else 14)
            card.setPaddingRelative(padS, padV, padE, padV)

            val cw = dp(r.coverWidthDp)
            val ch = dp(r.coverHeightDp)
            val stackLp = coverStack.layoutParams as LinearLayout.LayoutParams
            if (stackLp.width != cw || stackLp.height != ch) {
                stackLp.width = cw
                stackLp.height = ch
                coverStack.layoutParams = stackLp
                val leafW = cw - dp(10)
                val leafH = ch - dp(10)
                for (i in 0..2) {
                    val flp = leafFrames[i].layoutParams as FrameLayout.LayoutParams
                    flp.width = leafW
                    flp.height = leafH
                    leafFrames[i].layoutParams = flp
                }
            }
            titleText.textSize = if (r.tightPhone || r.narrowSplit) 15f else 16f
            statusText.textSize = if (r.tightPhone || r.narrowSplit) 12.5f else 13f
        }

        private fun bindSelectionAndExpanded(item: ExportQueueItem.BatchCardItem) {
            val highlight = responsive.split && item.selected
            val marked = !responsive.split && item.expanded
            val surfaceColor = if (highlight) 0xff2d2924.toInt() else 0xff232323.toInt()
            card.background = when {
                highlight -> roundedSurface(surfaceColor, 16, 1.5f, FilmroomPalette.accent)
                marked -> roundedSurface(surfaceColor, 16, 1f, 0x99e5a35d.toInt())
                else -> roundedSurface(surfaceColor, 16)
            }
            card.isSelected = highlight
            for (frame in leafFrames) {
                frame.background = roundedSurface(0xff333333.toInt(), 9, 1.6f, surfaceColor)
            }
            // Adjust bottom spacing when expanded so the expanded grid feels visually connected.
            val lp = outer.layoutParams as RecyclerView.LayoutParams
            val targetBottom = if (item.expanded) dp(4) else dp(responsive.cardGapDp)
            if (lp.bottomMargin != targetBottom) {
                lp.bottomMargin = targetBottom
                outer.layoutParams = lp
            }
        }

        private fun bindProgress(item: ExportQueueItem.BatchCardItem) {
            val statusColor = when {
                item.ongoing -> FilmroomPalette.accent
                item.row.failed > 0 && item.savedCount == 0 -> 0xfff59884.toInt()
                else -> 0xffafafaf.toInt()
            }
            val combined = if (item.metaText.isNotBlank()) "${item.statusText} · ${item.metaText}" else item.statusText
            if (statusText.text.toString() != combined) statusText.text = combined
            statusText.setTextColor(statusColor)

            if (item.ongoing) {
                percentText.visibility = View.VISIBLE
                percentText.text = "${item.percentInt}%"
                rail.visibility = View.VISIBLE
                rail.show(item.fraction)
            } else {
                percentText.visibility = View.GONE
                rail.visibility = View.GONE
            }
        }

        private fun bindActions(item: ExportQueueItem.BatchCardItem) {
            val highlight = responsive.split && item.selected
            if (item.canRetry && !item.expanded) {
                primaryLeft.visibility = View.VISIBLE
                primaryLeft.tag = "batch-retry:${item.batchId}"
                val isPaused = item.row.paused > 0 && item.row.failed == 0
                primaryLeft.text = if (isPaused) context.getString(R.string.batch_queue_resume) else L10n.text(R.string.text_b8784c8dd563)
                primaryLeft.isEnabled = !item.working
                primaryLeft.alpha = if (item.working) 0.45f else 1f
                stylePill(
                    primaryLeft,
                    0xff473629.toInt(),
                    0xffffbd78.toInt(),
                    if (isPaused) ExportV3Icon.Kind.PLAY else ExportV3Icon.Kind.RESET,
                    15,
                )
                primaryLeft.setOnClickListener { callbacks.onBatchRetryClick(item.rowKey) }
            } else {
                primaryLeft.visibility = View.VISIBLE
                primaryLeft.tag = "batch-expand:${item.batchId}"
                primaryLeft.text = if (item.expanded) ExportV3Text.COLLAPSE.text(context) else ExportV3Text.EXPAND.text(context)
                primaryLeft.contentDescription = if (item.expanded) {
                    ExportV3Text.COLLAPSE_PHOTOS.text(context)
                } else {
                    context.getString(R.string.batch_queue_expand, item.memberCount)
                }
                primaryLeft.isEnabled = true
                primaryLeft.alpha = 1f
                val bg = if (highlight) 0xff443b33.toInt() else 0xff343434.toInt()
                val ink = when {
                    item.expanded -> FilmroomPalette.accent
                    highlight -> 0xfffff0df.toInt()
                    else -> 0xffededeb.toInt()
                }
                stylePill(primaryLeft, bg, ink, if (item.expanded) ExportV3Icon.Kind.UP else ExportV3Icon.Kind.GRID, 16)
                primaryLeft.setOnClickListener { callbacks.onBatchToggleExpand(item.rowKey) }
            }

            if (item.hasPreviewable) {
                liveBtn.visibility = View.VISIBLE
                liveBtn.text = ExportV3Text.LIVE.text(context)
                liveBtn.contentDescription = ExportV3Text.PLAY_BATCH_CURRENT_LIVE.text(context)
                liveBtn.isEnabled = true
                liveBtn.alpha = 1f
                stylePill(liveBtn, 0xffe8a662.toInt(), 0xff211a12.toInt(), ExportV3Icon.Kind.LIVE, 17)
                liveBtn.setOnClickListener { callbacks.onBatchLiveClick(item.rowKey) }
            } else {
                liveBtn.visibility = View.GONE
                liveBtn.setOnClickListener(null)
            }

            if (!item.hasPreviewable && item.canCancel) {
                cancelBtn.visibility = View.VISIBLE
                cancelBtn.tag = "batch-cancel:${item.batchId}"
                cancelBtn.text = L10n.text(R.string.text_2cd0f3be8738)
                cancelBtn.isEnabled = !item.working
                cancelBtn.alpha = if (item.working) 0.45f else 1f
                stylePill(cancelBtn, 0xff343434.toInt(), 0xffededeb.toInt(), null)
                cancelBtn.setOnClickListener { callbacks.onBatchCancelClick(item.rowKey) }
            } else {
                cancelBtn.visibility = View.GONE
                cancelBtn.setOnClickListener(null)
            }
        }

        private fun bindCovers(item: ExportQueueItem.BatchCardItem) {
            for (i in 0..2) {
                val slot = item.coverMembers.getOrNull(i)
                val frame = leafFrames[i]
                val image = leafImages[i]
                if (slot == null) {
                    frame.visibility = View.GONE
                    cancelLeaf(i)
                    image.setImageDrawable(null)
                    leafKeys[i] = null
                    continue
                }
                frame.visibility = View.VISIBLE
                frame.tag = "batch-cover:${slot.jobId}"
                if (leafKeys[i] == slot.revisionKey && image.drawable != null) continue
                val memberJob = item.row.jobs.firstOrNull { it.id == slot.jobId } ?: continue
                cancelLeaf(i)
                leafKeys[i] = slot.revisionKey
                val gen = imageLoader.nextGeneration()
                leafGens[i] = gen
                leafTasks[i] = imageLoader.loadThumbnail(
                    job = memberJob,
                    isCurrent = { leafGens[i] == gen && boundItem?.batchId == item.batchId },
                ) { bmp ->
                    if (bmp != null && !bmp.isRecycled) image.setImageBitmap(bmp)
                    else image.setImageResource(R.drawable.ic_gallery)
                }
            }
        }

        fun onAttached() { refreshCovers() }
        fun onDetached() { cancelLoads() }

        fun refreshCovers() {
            val item = boundItem ?: return
            bindCovers(item)
        }

        fun cancelLoads() {
            for (i in 0..2) cancelLeaf(i)
        }

        fun releaseCovers() {
            for (i in 0..2) {
                cancelLeaf(i)
                leafImages[i].setImageDrawable(null)
                leafKeys[i] = null
            }
        }

        private fun cancelLeaf(i: Int) {
            leafGens[i] = 0L
            if (leafTasks[i]?.isActive == true) {
                imageLoader.metrics.cancelledRequests.incrementAndGet()
                leafKeys[i] = null
            }
            leafTasks[i]?.cancel()
            leafTasks[i] = null
        }

        fun recycle() {
            releaseCovers()
            boundItem = null
        }
    }

    // ==================== 3. EXPANDED BATCH HEADER ====================
    private inner class BatchGridHeaderViewHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val outer = itemView as FrameLayout
        private val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(14), dp(8), dp(10), dp(6))
        }
        private val ratio = TextView(ctx).apply {
            textSize = 13f
            setTextColor(0xffc1c1c1.toInt())
            includeFontPadding = false
        }
        private val collapseBtn = Button(ctx).apply {
            isAllCaps = false
            textSize = 13.5f
            setTextColor(FilmroomPalette.accent)
            minWidth = dp(48)
            minHeight = dp(48)
            minimumHeight = dp(48)
            background = RippleDrawable(ColorStateList.valueOf(0x22ffffff), null, roundedSurface(Color.WHITE, 10))
            setPaddingRelative(dp(10), dp(6), dp(8), dp(6))
            compoundDrawablePadding = dp(4)
            stateListAnimator = null
            backgroundTintList = null
            val icon = ExportV3Icon(ExportV3Icon.Kind.UP, FilmroomPalette.accent).apply {
                setBounds(0, 0, dp(16), dp(16))
            }
            setCompoundDrawablesRelative(null, null, icon, null)
        }
        private var boundRowKey: String? = null

        init {
            outer.layoutParams = RecyclerView.LayoutParams(-1, -2)
            row.addView(ratio, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(collapseBtn, LinearLayout.LayoutParams(-2, dp(48)))
            outer.addView(row, FrameLayout.LayoutParams(-1, -2))
            collapseBtn.setOnClickListener {
                boundRowKey?.let { callbacks.onBatchToggleExpand(it) }
            }
        }

        fun bind(item: ExportQueueItem.BatchGridHeaderItem) {
            boundRowKey = item.rowKey
            val r = responsive
            val lp = outer.layoutParams as RecyclerView.LayoutParams
            applyListItemMargins(lp, dp(r.listPaddingStartDp), dp(r.listPaddingEndDp), 0)
            outer.layoutParams = lp
            val rad = dp(15).toFloat()
            row.background = GradientDrawable().apply {
                setColor(0xff232323.toInt())
                cornerRadii = floatArrayOf(rad, rad, rad, rad, 0f, 0f, 0f, 0f)
            }
            ratio.text = ExportV3Text.BATCH_SAVED_RATIO.text(context, item.savedCount, item.totalCount)
            collapseBtn.text = ExportV3Text.COLLAPSE.text(context)
            collapseBtn.contentDescription = ExportV3Text.COLLAPSE_PHOTOS.text(context)
            outer.tag = "batch-grid-header:${item.batchId}"
        }
    }

    // ==================== 4. EXPANDED 3-CELL GRID ROW (VIRTUALIZED) ====================
    private inner class SquareCellContainer(ctx: Context) : FrameLayout(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // Square aspect ratio 1:1 driven by width.
            super.onMeasure(widthMeasureSpec, widthMeasureSpec)
        }
    }

    private inner class BatchGridRowViewHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val outer = itemView as FrameLayout
        private val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        private val cells = List(3) { CellSlot(ctx) }
        private var boundItem: ExportQueueItem.BatchGridRowItem? = null

        private inner class CellSlot(ctx: Context) {
            val root = SquareCellContainer(ctx).apply {
                background = roundedSurface(0xff161616.toInt(), 8)
                clipToOutline = true
            }
            val image = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val statusOverlay = TextView(ctx).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(4), dp(4), dp(4), dp(4))
                visibility = View.GONE
            }
            val livePill = ImageButton(ctx).apply {
                val icon = ExportV3Icon(ExportV3Icon.Kind.LIVE, 0xffffc078.toInt())
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(6), dp(6), dp(6), dp(6))
                background = RippleDrawable(
                    ColorStateList.valueOf(0x30ffffff),
                    roundedSurface(0xab121211.toInt(), 16),
                    null,
                )
                visibility = View.GONE
            }
            var jobId: String? = null
            var revKey: String? = null
            var task: Job? = null
            var gen: Long = 0L

            init {
                root.addView(image, FrameLayout.LayoutParams(-1, -1))
                root.addView(statusOverlay, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                root.addView(
                    livePill,
                    FrameLayout.LayoutParams(dp(31), dp(31), Gravity.BOTTOM or Gravity.END).apply {
                        marginEnd = dp(5)
                        bottomMargin = dp(5)
                    },
                )
                // Expand corner Live pill touch hit target to 48dp inside the cell without overlapping sibling cells.
                root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    if (livePill.visibility == View.VISIBLE && livePill.width > 0) {
                        val hit = Rect()
                        livePill.getHitRect(hit)
                        val pad = dp(9)
                        hit.inset(-pad, -pad)
                        root.touchDelegate = TouchDelegate(hit, livePill)
                    } else {
                        root.touchDelegate = null
                    }
                }
            }

            fun cancel() {
                gen = 0L
                if (task?.isActive == true) {
                    imageLoader.metrics.cancelledRequests.incrementAndGet()
                    revKey = null
                }
                task?.cancel()
                task = null
            }

            fun clearEmpty() {
                cancel()
                jobId = null
                revKey = null
                root.visibility = View.INVISIBLE
                root.tag = null
                root.foreground = null
                root.setOnClickListener(null)
                root.isClickable = false
                root.isFocusable = false
                root.isEnabled = false
                root.contentDescription = null
                root.touchDelegate = null
                image.setImageDrawable(null)
                statusOverlay.visibility = View.GONE
                livePill.visibility = View.GONE
                livePill.setOnClickListener(null)
            }
        }

        init {
            outer.layoutParams = RecyclerView.LayoutParams(-1, -2)
            for (i in 0..2) {
                row.addView(
                    cells[i].root,
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (i > 0) marginStart = dp(7)
                    },
                )
            }
            outer.addView(row, FrameLayout.LayoutParams(-1, -2))
        }

        fun bindFull(item: ExportQueueItem.BatchGridRowItem) {
            boundItem = item
            outer.tag = "batch-grid-row:${item.batchId}:${item.rowIndex}"
            applyRowChrome(item)
            for (i in 0..2) {
                val cellModel = item.cells.getOrNull(i)
                val slot = cells[i]
                if (cellModel == null) {
                    slot.clearEmpty()
                    continue
                }
                bindCell(item.rowKey, slot, cellModel, selectionOnly = false)
            }
        }

        fun bindPayload(item: ExportQueueItem.BatchGridRowItem, mask: Int) {
            if (boundItem?.stableKey != item.stableKey) {
                bindFull(item)
                return
            }
            boundItem = item
            if ((mask and PAYLOAD_LAYOUT) != 0) applyRowChrome(item)
            val selOnly = mask == PAYLOAD_SELECTION
            for (i in 0..2) {
                val cellModel = item.cells.getOrNull(i)
                val slot = cells[i]
                if (cellModel == null) {
                    slot.clearEmpty()
                    continue
                }
                bindCell(item.rowKey, slot, cellModel, selectionOnly = selOnly)
            }
        }

        private fun applyRowChrome(item: ExportQueueItem.BatchGridRowItem) {
            val r = responsive
            val lp = outer.layoutParams as RecyclerView.LayoutParams
            val bottomMargin = if (item.isLastRow && !item.hasFooter) dp(r.cardGapDp) else 0
            applyListItemMargins(lp, dp(r.listPaddingStartDp), dp(r.listPaddingEndDp), bottomMargin)
            outer.layoutParams = lp

            val sidePad = dp(if (r.split) 10 else 12)
            val topPad = if (item.rowIndex == 0) 0 else dp(7)
            val bottomPad = if (item.isLastRow && !item.hasFooter) dp(12) else 0
            row.setPaddingRelative(sidePad, topPad, sidePad, bottomPad)

            val rad = dp(15).toFloat()
            row.background = GradientDrawable().apply {
                setColor(0xff232323.toInt())
                if (item.isLastRow && !item.hasFooter) {
                    cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, rad, rad, rad, rad)
                }
            }
        }

        private fun bindCell(rowKey: String, slot: CellSlot, cell: BatchCellModel, selectionOnly: Boolean) {
            val changedJob = slot.jobId != cell.jobId
            slot.root.visibility = View.VISIBLE
            slot.root.tag = "batch-tile:${cell.jobId}"
            slot.root.isSelected = cell.selected
            slot.root.foreground = when {
                cell.selected -> roundedSurface(Color.TRANSPARENT, 8, 2.2f, FilmroomPalette.accent)
                cell.isRunning -> roundedSurface(Color.TRANSPARENT, 8, 1.5f, FilmroomPalette.accent)
                else -> null
            }
            if (selectionOnly && !changedJob) return

            slot.jobId = cell.jobId
            slot.root.isEnabled = true
            slot.root.isClickable = true
            slot.root.isFocusable = true

            if (cell.previewable) {
                slot.image.alpha = 1f
                slot.statusOverlay.visibility = View.GONE
                slot.livePill.visibility = View.VISIBLE
                slot.livePill.tag = "batch-cell-live:${cell.jobId}"
                slot.livePill.contentDescription = ExportV3Text.PLAY_INDEX_LIVE.text(context, cell.displayIndex)
                slot.root.contentDescription = ExportV3Text.VIEW_INDEX_PHOTO.text(context, cell.displayIndex)
                slot.root.setOnClickListener { callbacks.onBatchCellPreviewClick(rowKey, cell.jobId) }
                slot.livePill.setOnClickListener { callbacks.onBatchCellLiveClick(rowKey, cell.jobId) }
            } else {
                slot.image.alpha = 0.32f
                slot.statusOverlay.visibility = View.VISIBLE
                slot.statusOverlay.text = cell.statusLabel
                slot.statusOverlay.setTextColor(if (cell.isRunning) FilmroomPalette.accent else Color.WHITE)
                slot.livePill.visibility = View.GONE
                slot.livePill.setOnClickListener(null)
                slot.root.touchDelegate = null
                slot.root.contentDescription = context.getString(R.string.batch_queue_current, cell.displayIndex, cell.statusLabel)
                slot.root.setOnClickListener { callbacks.onBatchCellNonReadyClick(rowKey, cell.jobId) }
            }

            if (slot.revKey != cell.revisionKey || slot.image.drawable == null) {
                slot.cancel()
                slot.revKey = cell.revisionKey
                if (changedJob) slot.image.setImageDrawable(null)
                val gen = imageLoader.nextGeneration()
                slot.gen = gen
                slot.task = imageLoader.loadThumbnail(
                    job = cell.job,
                    isCurrent = { slot.gen == gen && slot.jobId == cell.jobId },
                ) { bmp ->
                    if (bmp != null && !bmp.isRecycled) slot.image.setImageBitmap(bmp)
                    else slot.image.setImageResource(R.drawable.ic_gallery)
                }
            }
        }

        fun onAttached() { refreshCells() }
        fun onDetached() { cancelLoads() }

        fun refreshCells() {
            val item = boundItem ?: return
            for (i in 0..2) {
                val cell = item.cells.getOrNull(i) ?: continue
                if (cells[i].image.drawable == null || cells[i].revKey != cell.revisionKey) {
                    bindCell(item.rowKey, cells[i], cell, selectionOnly = false)
                }
            }
        }

        fun cancelLoads() {
            for (slot in cells) slot.cancel()
        }

        fun releaseCells() {
            for (slot in cells) {
                slot.cancel()
                slot.image.setImageDrawable(null)
                slot.revKey = null
            }
        }

        fun recycle() {
            for (slot in cells) slot.clearEmpty()
            boundItem = null
        }
    }

    // ==================== 5. EXPANDED BATCH FOOTER ====================
    private inner class BatchGridFooterViewHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val outer = itemView as FrameLayout
        private val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(14), dp(8), dp(10), dp(10))
        }
        private val detail = TextView(ctx).apply {
            textSize = 13f
            setTextColor(0xffcbcbcb.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        private val action = Button(ctx).apply {
            isAllCaps = false
            textSize = 13.5f
            setTextColor(0xffefb47a.toInt())
            minWidth = dp(48)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPaddingRelative(dp(10), dp(6), dp(8), dp(6))
            background = RippleDrawable(ColorStateList.valueOf(0x22ffffff), null, roundedSurface(Color.WHITE, 10))
            stateListAnimator = null
            backgroundTintList = null
        }
        private var boundItem: ExportQueueItem.BatchGridFooterItem? = null

        init {
            outer.layoutParams = RecyclerView.LayoutParams(-1, -2)
            row.addView(detail, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(action, LinearLayout.LayoutParams(-2, dp(48)))
            outer.addView(row, FrameLayout.LayoutParams(-1, -2))
        }

        fun bind(item: ExportQueueItem.BatchGridFooterItem) {
            boundItem = item
            outer.tag = "batch-grid-footer:${item.batchId}"
            val r = responsive
            val lp = outer.layoutParams as RecyclerView.LayoutParams
            applyListItemMargins(lp, dp(r.listPaddingStartDp), dp(r.listPaddingEndDp), dp(r.cardGapDp))
            outer.layoutParams = lp
            val rad = dp(15).toFloat()
            row.background = GradientDrawable().apply {
                setColor(0xff232323.toInt())
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, rad, rad, rad, rad)
            }
            detail.text = item.detailText
            when {
                item.canCancel -> {
                    action.visibility = View.VISIBLE
                    action.text = ExportV3Text.CANCEL_REMAINING.text(context)
                    action.isEnabled = !item.working
                    action.alpha = if (item.working) 0.45f else 1f
                    action.setOnClickListener { callbacks.onBatchCancelClick(item.rowKey) }
                }
                item.canRetry -> {
                    action.visibility = View.VISIBLE
                    action.text = context.getString(R.string.batch_queue_resume)
                    action.isEnabled = !item.working
                    action.alpha = if (item.working) 0.45f else 1f
                    action.setOnClickListener { callbacks.onBatchRetryClick(item.rowKey) }
                }
                else -> {
                    action.visibility = View.GONE
                    action.setOnClickListener(null)
                }
            }
        }
    }
}

/**
 * Independent horizontal RecyclerView adapter for the active batch's previewable photos filmstrip.
 * Uses overlay foreground selection border so switching photos never shifts item size or position.
 */
internal class ExportFilmstripAdapter(
    private val context: Context,
    private val imageLoader: ExportListImageLoader,
    private val onPick: (ExportJob) -> Unit,
) : ListAdapter<ExportFilmstripAdapter.StripItem, ExportFilmstripAdapter.ThumbHolder>(STRIP_DIFF) {

    data class StripItem(
        val jobId: String,
        val displayIndex: Int,
        val selected: Boolean,
        val revisionKey: String,
        val job: ExportJob,
    )

    var thumbWidthDp: Int = 54
    var thumbHeightDp: Int = 54

    fun updateThumbSize(widthDp: Int, heightDp: Int) {
        if (thumbWidthDp == widthDp && thumbHeightDp == heightDp) return
        thumbWidthDp = widthDp
        thumbHeightDp = heightDp
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount, PAYLOAD_SIZE)
    }

    companion object {
        private const val PAYLOAD_SELECTED = 1
        private const val PAYLOAD_SIZE = 2

        private val STRIP_DIFF = object : DiffUtil.ItemCallback<StripItem>() {
            override fun areItemsTheSame(oldItem: StripItem, newItem: StripItem): Boolean =
                oldItem.jobId == newItem.jobId

            override fun areContentsTheSame(oldItem: StripItem, newItem: StripItem): Boolean =
                oldItem.selected == newItem.selected &&
                    oldItem.displayIndex == newItem.displayIndex &&
                    oldItem.revisionKey == newItem.revisionKey

            override fun getChangePayload(oldItem: StripItem, newItem: StripItem): Any? =
                if (oldItem.revisionKey == newItem.revisionKey && oldItem.displayIndex == newItem.displayIndex) {
                    PAYLOAD_SELECTED
                } else null
        }
    }

    private fun dp(n: Int): Int = (n * context.resources.displayMetrics.density).roundToInt()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThumbHolder = ThumbHolder(parent.context)

    override fun onBindViewHolder(holder: ThumbHolder, position: Int) {
        holder.bind(getItem(position), selectedOnly = false)
    }

    override fun onBindViewHolder(holder: ThumbHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SELECTED) && !payloads.contains(PAYLOAD_SIZE)) {
            holder.bind(getItem(position), selectedOnly = true)
        } else {
            holder.bind(getItem(position), selectedOnly = false)
        }
    }

    override fun onViewRecycled(holder: ThumbHolder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    inner class ThumbHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val frame = itemView as FrameLayout
        private val image = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        private var boundId: String? = null
        private var revKey: String? = null
        private var task: Job? = null
        private var gen = 0L

        init {
            frame.layoutParams = RecyclerView.LayoutParams(dp(thumbWidthDp), dp(thumbHeightDp)).apply {
                marginEnd = dp(8)
            }
            frame.background = GradientDrawable().apply {
                setColor(0xff161616.toInt())
                cornerRadius = dp(7).toFloat()
            }
            frame.clipToOutline = true
            frame.addView(image, FrameLayout.LayoutParams(-1, -1))
        }

        fun bind(item: StripItem, selectedOnly: Boolean) {
            val changedJob = boundId != item.jobId
            val lp = frame.layoutParams as RecyclerView.LayoutParams
            val w = dp(thumbWidthDp)
            val h = dp(thumbHeightDp)
            if (lp.width != w || lp.height != h) {
                lp.width = w
                lp.height = h
                frame.layoutParams = lp
            }
            frame.tag = "filmstrip-thumb:${item.jobId}"
            frame.isSelected = item.selected
            frame.alpha = if (item.selected) 1f else 0.68f
            frame.foreground = if (item.selected) {
                GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = dp(7).toFloat()
                    setStroke(dp(2), FilmroomPalette.accent)
                }
            } else null

            if (selectedOnly && !changedJob) return

            boundId = item.jobId
            frame.contentDescription = ExportV3Text.BATCH_PHOTO_INDEX.text(context, item.displayIndex)
            frame.setOnClickListener { onPick(item.job) }

            if (revKey != item.revisionKey || image.drawable == null) {
                cancel()
                revKey = item.revisionKey
                if (changedJob) image.setImageDrawable(null)
                val g = imageLoader.nextGeneration()
                gen = g
                task = imageLoader.loadThumbnail(
                    job = item.job,
                    isCurrent = { gen == g && boundId == item.jobId },
                ) { bmp ->
                    if (bmp != null && !bmp.isRecycled) image.setImageBitmap(bmp)
                    else image.setImageResource(R.drawable.ic_gallery)
                }
            }
        }

        private fun cancel() {
            gen = 0L
            if (task?.isActive == true) {
                imageLoader.metrics.cancelledRequests.incrementAndGet()
                revKey = null
            }
            task?.cancel()
            task = null
        }

        fun recycle() {
            cancel()
            image.setImageDrawable(null)
            boundId = null
            revKey = null
        }
    }
}
