package dev.filmroom.exportui

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import dev.filmroom.ExportJobPresentation
import dev.filmroom.R
import dev.filmroom.effects.EffectKind
import dev.filmroom.effects.EffectPhotoNavigation
import dev.filmroom.effects.EffectStageMode
import dev.filmroom.export.BatchQueueRow
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.batchCancellable
import dev.filmroom.export.batchRetryable
import dev.filmroom.export.queueRowId
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.ui.ExportV3Text
import dev.filmroom.ui.HistoryText
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Responsive layout metrics computed from actual available window area after insets & fold hinge.
 * Never hardcoded to device models.
 */
internal data class ExportResponsiveSpec(
    val availableWidthDp: Int,
    val availableHeightDp: Int,
    val fontScale: Float,
    val split: Boolean,
    val narrowSplit: Boolean,
    val tightPhone: Boolean,
    val shortWindow: Boolean,
    val leftPaneWidthDp: Int,
    val hingeGapDp: Int,
    val listPaddingStartDp: Int,
    val listPaddingEndDp: Int,
    val cardGapDp: Int,
    val coverWidthDp: Int,
    val coverHeightDp: Int,
    val rightPanePaddingDp: Int,
    val headerHeightDp: Int,
) {
    companion object {
        private const val SPLIT_MIN_WIDTH_DP = 644
        private const val SPLIT_NARROW_MAX_DP = 879
        private const val TIGHT_PHONE_MAX_DP = 361
        private const val SHORT_WINDOW_MAX_DP = 558
        private const val MIN_PANE_DP = 312

        fun compute(
            availableWidthDp: Int,
            availableHeightDp: Int,
            fontScale: Float,
            verticalHingeBoundsPx: Rect? = null,
            containerLeftPx: Int = 0,
            density: Float = 1f,
        ): ExportResponsiveSpec {
            val safeDensity = density.coerceAtLeast(0.5f)
            val tightPhone = availableWidthDp <= TIGHT_PHONE_MAX_DP
            val shortWindow = availableHeightDp <= SHORT_WINDOW_MAX_DP

            var hingeLeftDp = -1
            var hingeGapDp = 0
            if (verticalHingeBoundsPx != null && verticalHingeBoundsPx.width() >= 0 && verticalHingeBoundsPx.height() > 0) {
                val leftPanePx = verticalHingeBoundsPx.left - containerLeftPx
                val rightStartPx = verticalHingeBoundsPx.right - containerLeftPx
                val candidateLeftDp = (leftPanePx / safeDensity).roundToInt()
                val candidateGapDp = ((rightStartPx - leftPanePx).coerceAtLeast(0) / safeDensity).roundToInt()
                val candidateRightDp = availableWidthDp - candidateLeftDp - candidateGapDp
                if (candidateLeftDp >= MIN_PANE_DP && candidateRightDp >= MIN_PANE_DP) {
                    hingeLeftDp = candidateLeftDp
                    hingeGapDp = candidateGapDp
                }
            }

            val canSplitBase = availableWidthDp >= SPLIT_MIN_WIDTH_DP && availableWidthDp - MIN_PANE_DP >= MIN_PANE_DP
            val split = canSplitBase && (verticalHingeBoundsPx == null || hingeLeftDp >= MIN_PANE_DP)
            val narrowSplit = split && availableWidthDp <= SPLIT_NARROW_MAX_DP

            val leftPaneWidthDp = when {
                !split -> availableWidthDp
                hingeLeftDp >= MIN_PANE_DP -> hingeLeftDp
                narrowSplit -> minOf(354, availableWidthDp - MIN_PANE_DP).coerceAtLeast(MIN_PANE_DP)
                else -> (availableWidthDp * 0.468f).roundToInt().coerceIn(358, 414)
                    .coerceAtMost(availableWidthDp - MIN_PANE_DP)
            }

            val listStartDp = when {
                split && !narrowSplit -> 18
                split -> 12
                tightPhone -> 12
                else -> 16
            }
            val listEndDp = when {
                split && !narrowSplit -> 16
                split -> 12
                tightPhone -> 12
                else -> 16
            }
            val cardGapDp = when {
                split && !narrowSplit -> 11
                split -> 10
                tightPhone -> 10
                else -> 12
            }
            val coverW = if (!split && tightPhone) 82 else 92
            val coverH = if (!split && tightPhone) 94 else 100
            val rightPad = if (narrowSplit) 14 else 20
            val headerH = when {
                shortWindow -> 55
                split -> 76
                else -> 68
            }

            return ExportResponsiveSpec(
                availableWidthDp = availableWidthDp,
                availableHeightDp = availableHeightDp,
                fontScale = fontScale,
                split = split,
                narrowSplit = narrowSplit,
                tightPhone = tightPhone,
                shortWindow = shortWindow,
                leftPaneWidthDp = leftPaneWidthDp,
                hingeGapDp = if (split) hingeGapDp else 0,
                listPaddingStartDp = listStartDp,
                listPaddingEndDp = listEndDp,
                cardGapDp = cardGapDp,
                coverWidthDp = coverW,
                coverHeightDp = coverH,
                rightPanePaddingDp = rightPad,
                headerHeightDp = headerH,
            )
        }
    }
}

/**
 * Presentation-only state for the Export History & Preview screen.
 * Never persisted into ExportJob or ExportJobStore; only lightweight keys cross configuration / process save.
 */
internal data class ExportUiState(
    val selectedRowKey: String? = null,
    val selectedJobId: String? = null,
    val expandedBatchKey: String? = null,
    val lastPhotoByBatchId: Map<String, String> = emptyMap(),
    val mode: EffectStageMode = EffectStageMode.STATIC,
    val lastEffect: EffectKind = EffectKind.LIGHT_TABLE,
    val fullscreen: Boolean = false,
    val anchorKey: String? = null,
    val anchorOffsetPx: Int = 0,
) {
    fun writeTo(out: Bundle) {
        out.putString(KEY_SELECTED_ROW, selectedRowKey)
        out.putString(KEY_SELECTED_JOB, selectedJobId)
        out.putString(KEY_EXPANDED_BATCH, expandedBatchKey)
        out.putString(KEY_MODE, mode.name)
        out.putString(KEY_LAST_EFFECT, lastEffect.name)
        out.putBoolean(KEY_FULLSCREEN, fullscreen)
        out.putString(KEY_ANCHOR_KEY, anchorKey)
        out.putInt(KEY_ANCHOR_OFFSET, anchorOffsetPx)
        val trimmed = lastPhotoByBatchId.entries.toList().takeLast(MAX_REMEMBERED_BATCHES)
        out.putStringArrayList(KEY_BATCH_MEM_KEYS, ArrayList(trimmed.map { it.key }))
        out.putStringArrayList(KEY_BATCH_MEM_VALS, ArrayList(trimmed.map { it.value }))
    }

    companion object {
        private const val MAX_REMEMBERED_BATCHES = 64
        private const val KEY_SELECTED_ROW = "v3_selected_row"
        private const val KEY_SELECTED_JOB = "v3_selected_job"
        private const val KEY_EXPANDED_BATCH = "v3_expanded_batch"
        private const val KEY_MODE = "v3_mode"
        private const val KEY_LAST_EFFECT = "v3_last_effect"
        private const val KEY_FULLSCREEN = "v3_fullscreen"
        private const val KEY_ANCHOR_KEY = "v3_anchor_key"
        private const val KEY_ANCHOR_OFFSET = "v3_anchor_offset"
        private const val KEY_BATCH_MEM_KEYS = "v3_batch_mem_keys"
        private const val KEY_BATCH_MEM_VALS = "v3_batch_mem_vals"

        fun restore(saved: Bundle?): ExportUiState {
            if (saved == null) return ExportUiState()
            val keys = saved.getStringArrayList(KEY_BATCH_MEM_KEYS).orEmpty()
            val vals = saved.getStringArrayList(KEY_BATCH_MEM_VALS).orEmpty()
            val mem = LinkedHashMap<String, String>(minOf(keys.size, vals.size))
            for (i in 0 until minOf(keys.size, vals.size)) {
                mem[keys[i]] = vals[i]
            }
            val mode = runCatching { EffectStageMode.valueOf(saved.getString(KEY_MODE).orEmpty()) }
                .getOrDefault(EffectStageMode.STATIC)
            val lastEffect = runCatching { EffectKind.valueOf(saved.getString(KEY_LAST_EFFECT).orEmpty()) }
                .getOrDefault(EffectKind.LIGHT_TABLE)
            return ExportUiState(
                selectedRowKey = saved.getString(KEY_SELECTED_ROW),
                selectedJobId = saved.getString(KEY_SELECTED_JOB),
                expandedBatchKey = saved.getString(KEY_EXPANDED_BATCH),
                lastPhotoByBatchId = mem,
                mode = mode,
                lastEffect = lastEffect,
                fullscreen = saved.getBoolean(KEY_FULLSCREEN, false),
                anchorKey = saved.getString(KEY_ANCHOR_KEY),
                anchorOffsetPx = saved.getInt(KEY_ANCHOR_OFFSET, 0),
            )
        }
    }
}

internal fun ExportJob.isSinglePreviewable(presentingCompletion: Boolean = false): Boolean =
    batch == null && state == ExportJobState.COMPLETED && (mediaUri != null || archivedHistory) && !presentingCompletion

internal fun ExportJob.isBatchMemberPreviewable(): Boolean =
    batch != null && !archivedHistory && state == ExportJobState.COMPLETED &&
        EffectPhotoNavigation.hasValidContentUri(mediaUri)

/** Lightweight immutable slot for up to 3 stacked covers on a batch card. */
internal data class BatchCoverSlot(
    val jobId: String,
    val state: ExportJobState,
    val inputReady: Boolean,
    val mediaUri: String?,
    val archivedHistory: Boolean,
    val revisionKey: String,
)

/** Lightweight immutable cell model inside an expanded 3-column batch grid row. */
internal data class BatchCellModel(
    val jobId: String,
    val batchId: String,
    val displayIndex: Int,
    val state: ExportJobState,
    val inputReady: Boolean,
    val mediaUri: String?,
    val archivedHistory: Boolean,
    val previewable: Boolean,
    val selected: Boolean,
    val isRunning: Boolean,
    val statusLabel: String,
    val revisionKey: String,
    val job: ExportJob,
)

/** Flattened RecyclerView row hierarchy for O(viewport) binding of both main cards and huge batches. */
internal sealed interface ExportQueueItem {
    val stableKey: String
    val rowKey: String
    val viewType: Int

    companion object {
        const val TYPE_SINGLE = 1
        const val TYPE_BATCH = 2
        const val TYPE_BATCH_HEADER = 3
        const val TYPE_BATCH_GRID_ROW = 4
        const val TYPE_BATCH_FOOTER = 5
    }

    data class SingleCardItem(
        override val stableKey: String,
        override val rowKey: String,
        val jobId: String,
        val serialNumber: Int,
        val job: ExportJob,
        val stockName: String,
        val selected: Boolean,
        val working: Boolean,
        val historyRemovable: Boolean,
        val historyReserved: Boolean,
        val historyBusy: Boolean,
        val presentingCompletion: Boolean,
        val archivedUnavailable: Boolean,
        val canOpen: Boolean,
        val canRetry: Boolean,
        val canCancel: Boolean,
        val statusText: String,
        val progressText: String,
        val detailLine: String,
        val warningText: String?,
        val progressStage: Int,
        val progressPercent: Int?,
        val showProgressBar: Boolean,
        val progressComplete: Boolean,
        val progressActive: Boolean,
        val coverRevisionKey: String,
    ) : ExportQueueItem {
        override val viewType: Int get() = TYPE_SINGLE
    }

    data class BatchCardItem(
        override val stableKey: String,
        override val rowKey: String,
        val batchId: String,
        val serialNumber: Int,
        val row: BatchQueueRow,
        val stockName: String,
        val selected: Boolean,
        val expanded: Boolean,
        val receivingMore: Boolean,
        val working: Boolean,
        val historyBusy: Boolean,
        val canDelete: Boolean,
        val canCancel: Boolean,
        val canRetry: Boolean,
        val hasPreviewable: Boolean,
        val savedCount: Int,
        val totalCount: Int,
        val memberCount: Int,
        val ongoing: Boolean,
        val fraction: Float,
        val percentInt: Int,
        val statusText: String,
        val metaText: String,
        val coverMembers: List<BatchCoverSlot>,
    ) : ExportQueueItem {
        override val viewType: Int get() = TYPE_BATCH
    }

    data class BatchGridHeaderItem(
        override val stableKey: String,
        override val rowKey: String,
        val batchId: String,
        val savedCount: Int,
        val totalCount: Int,
        val memberCount: Int,
    ) : ExportQueueItem {
        override val viewType: Int get() = TYPE_BATCH_HEADER
    }

    data class BatchGridRowItem(
        override val stableKey: String,
        override val rowKey: String,
        val batchId: String,
        val rowIndex: Int,
        val cells: List<BatchCellModel>,
        val isLastRow: Boolean,
        val hasFooter: Boolean,
    ) : ExportQueueItem {
        override val viewType: Int get() = TYPE_BATCH_GRID_ROW
    }

    data class BatchGridFooterItem(
        override val stableKey: String,
        override val rowKey: String,
        val batchId: String,
        val detailText: String,
        val canCancel: Boolean,
        val canRetry: Boolean,
        val working: Boolean,
    ) : ExportQueueItem {
        override val viewType: Int get() = TYPE_BATCH_FOOTER
    }
}

/** Single-source-of-truth preview target derived alongside the flattened list. */
internal data class ExportPreviewTarget(
    val rowKey: String,
    val isBatch: Boolean,
    val batchId: String?,
    val stockName: String,
    val rowJob: ExportJob,
    val activeJob: ExportJob?,
    val batchRow: BatchQueueRow?,
    val previewableMembers: List<ExportJob>,
    val activeOriginalIndex: Int,
    val totalBatchCount: Int,
    val formatLabel: String,
    val colorSpaceLabel: String,
    val statusText: String,
    val detailText: String,
    val canRetry: Boolean,
    val canCancel: Boolean,
) {
    val isReady: Boolean get() = activeJob != null
}

/** Complete immutable projection emitted from a background pass and applied on the main thread. */
internal data class ExportProjection(
    val version: Long,
    val state: ExportUiState,
    val items: List<ExportQueueItem>,
    val previewTarget: ExportPreviewTarget?,
    val protectedBatches: Set<String>,
    val removableCount: Int,
    val rowCount: Int,
    val processingCount: Int,
    val waitingCount: Int,
    val pausedCount: Int,
    val rowKeyToPosition: Map<String, Int>,
    val jobIdToRowKey: Map<String, String>,
    val jobIdToPosition: Map<String, Int>,
    val jobsById: Map<String, ExportJob>,
    val batchesByKey: Map<String, BatchQueueRow>,
    val focusPosition: Int?,
)

internal data class ExportRuntimeFlags(
    val receivingBatchIds: Set<String> = emptySet(),
    val busySingleIds: Set<String> = emptySet(),
    val busyBatchKeys: Set<String> = emptySet(),
    val historyBusy: Boolean = false,
    val historyReservedIds: Set<String> = emptySet(),
    val presentingCompletionIds: Set<String> = emptySet(),
    val archivedUnavailableIds: Set<String> = emptySet(),
    val singleProgressOverrides: Map<String, Triple<Int, Int?, String>> = emptyMap(),
)

/**
 * Pure, deterministic state reconciler and list projector.
 * Safe to invoke on a background dispatcher for large histories (300..1000+ rows / 300+ batch items).
 */
internal object ExportQueueProjector {

    fun formatLabel(context: Context, job: ExportJob): String = when {
        job.liveEffect != null -> "Live Photo"
        job.format == ExportFormat.ULTRA_HDR -> context.getString(R.string.export_ultra_hdr)
        job.format == ExportFormat.TIFF16 -> "TIFF"
        else -> job.format.name
    }

    fun shortTime(context: Context, millis: Long): String {
        val locale = Locale.forLanguageTag(L10n.language(context))
        return DateFormat.getTimeInstance(DateFormat.SHORT, locale).format(Date(millis))
    }

    fun fullTime(context: Context, millis: Long): String {
        val locale = Locale.forLanguageTag(L10n.language(context))
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(millis))
    }

    fun reconcileSelection(
        ui: ExportUiState,
        orderedGroups: List<Pair<String, List<ExportJob>>>,
        jobsById: Map<String, ExportJob>,
        presentingCompletionIds: Set<String>,
        focusJobId: String?,
        split: Boolean,
    ): ExportUiState {
        if (orderedGroups.isEmpty()) {
            return ui.copy(
                selectedRowKey = null,
                selectedJobId = null,
                expandedBatchKey = null,
                lastPhotoByBatchId = emptyMap(),
                mode = EffectStageMode.STATIC,
                fullscreen = false,
            )
        }

        val groupMap = LinkedHashMap<String, List<ExportJob>>(orderedGroups.size)
        val batchRows = LinkedHashMap<String, BatchQueueRow>()
        val previewableByBatchId = LinkedHashMap<String, List<ExportJob>>()
        for ((rowKey, members) in orderedGroups) {
            groupMap[rowKey] = members
            val first = members.first()
            if (first.batch != null) {
                val batchRow = BatchQueueRow(members)
                batchRows[rowKey] = batchRow
                previewableByBatchId[batchRow.tag.id] = batchRow.jobs.filter { it.isBatchMemberPreviewable() }
            }
        }

        // Prune stale per-batch remembered photos whose batch or member disappeared or ceased to be previewable.
        val cleanedMemory = LinkedHashMap<String, String>()
        for ((batchId, memJobId) in ui.lastPhotoByBatchId) {
            val previewable = previewableByBatchId[batchId] ?: continue
            if (previewable.any { it.id == memJobId }) {
                cleanedMemory[batchId] = memJobId
            }
        }

        // Notification EXTRA_JOB_ID takes highest priority when present.
        val focusJob = focusJobId?.let { jobsById[it] }
        val focusRowKey = focusJob?.queueRowId?.takeIf { it in groupMap }

        val expandedBatchKey = when {
            focusRowKey != null && focusJob.batch != null -> focusRowKey
            ui.expandedBatchKey != null && ui.expandedBatchKey in batchRows -> ui.expandedBatchKey
            else -> null
        }

        val selectedRowKey = when {
            focusRowKey != null -> focusRowKey
            ui.selectedRowKey != null && ui.selectedRowKey in groupMap -> ui.selectedRowKey
            split -> orderedGroups.first().first
            else -> null
        }

        val rowChanged = selectedRowKey != ui.selectedRowKey
        var selectedJobId: String? = null
        var mode = ui.mode
        var fullscreen = ui.fullscreen

        if (selectedRowKey != null) {
            val members = groupMap[selectedRowKey].orEmpty()
            val first = members.firstOrNull()
            if (first != null && first.batch == null) {
                val previewable = first.isSinglePreviewable(first.id in presentingCompletionIds)
                selectedJobId = if (previewable) first.id else null
                if (!previewable) {
                    mode = EffectStageMode.STATIC
                    if (!split) fullscreen = false
                }
            } else if (first != null) {
                val batchId = first.batch!!.id
                val previewable = previewableByBatchId[batchId].orEmpty()
                val preferred = when {
                    focusJob != null && focusJob.batch?.id == batchId && focusJob.isBatchMemberPreviewable() -> focusJob.id
                    !rowChanged && ui.selectedJobId != null && previewable.any { it.id == ui.selectedJobId } -> ui.selectedJobId
                    cleanedMemory[batchId] != null -> cleanedMemory[batchId]
                    else -> previewable.firstOrNull()?.id
                }
                selectedJobId = preferred
                if (preferred != null) {
                    cleanedMemory[batchId] = preferred
                } else {
                    mode = EffectStageMode.STATIC
                    if (!split) fullscreen = false
                }
            }
        } else {
            mode = EffectStageMode.STATIC
            fullscreen = false
        }

        if (rowChanged && focusRowKey == null) {
            // Fell back because the previous row was deleted: reset to STATIC and avoid stale fullscreen.
            mode = EffectStageMode.STATIC
            if (!split || selectedJobId == null) fullscreen = false
        }

        return ui.copy(
            selectedRowKey = selectedRowKey,
            selectedJobId = selectedJobId,
            expandedBatchKey = expandedBatchKey,
            lastPhotoByBatchId = cleanedMemory,
            mode = mode,
            fullscreen = fullscreen,
        )
    }

    fun project(
        context: Context,
        version: Long,
        jobs: List<ExportJob>,
        uiInput: ExportUiState,
        runtime: ExportRuntimeFlags,
        stockNames: Map<String, String>,
        split: Boolean,
        focusJobId: String? = null,
    ): ExportProjection {
        val protectedBatches = runtime.receivingBatchIds + jobs.mapNotNull { job ->
            job.batch?.id?.takeIf { job.batchCancellable || job.batchRetryable }
        }.toSet()

        val jobsById = HashMap<String, ExportJob>(jobs.size * 2)
        val grouped = LinkedHashMap<String, MutableList<ExportJob>>()
        var processingCount = 0
        var waitingCount = 0
        var pausedCount = 0
        var removableCount = 0

        for (job in jobs) {
            jobsById[job.id] = job
            grouped.getOrPut(job.queueRowId) { ArrayList() }.add(job)
            when (job.state) {
                ExportJobState.RUNNING -> processingCount++
                ExportJobState.PENDING, ExportJobState.RETRY -> waitingCount++
                ExportJobState.PAUSED -> pausedCount++
                else -> Unit
            }
            if (isHistoryRemovable(job, protectedBatches, runtime.busyBatchKeys)) {
                removableCount++
            }
        }

        // Preserve exact display order: first accepted member's createdAt descending, tie-breaking stably.
        val orderedGroups = grouped.entries
            .map { it.key to (it.value as List<ExportJob>) }
            .sortedByDescending { (_, members) -> members.first().createdAt }

        val ui = reconcileSelection(
            ui = uiInput,
            orderedGroups = orderedGroups,
            jobsById = jobsById,
            presentingCompletionIds = runtime.presentingCompletionIds,
            focusJobId = focusJobId,
            split = split,
        )

        val items = ArrayList<ExportQueueItem>(orderedGroups.size + 16)
        val rowKeyToPosition = HashMap<String, Int>(orderedGroups.size * 2)
        val jobIdToRowKey = HashMap<String, String>(jobs.size * 2)
        val jobIdToPosition = HashMap<String, Int>(jobs.size * 2)
        val batchesByKey = HashMap<String, BatchQueueRow>()
        val fallbackStock = L10n.text(R.string.text_a97cb6107f92)

        orderedGroups.forEachIndexed { rowIndex, (rowKey, members) ->
            val serial = rowIndex + 1
            val first = members.first()
            val isRowSelected = ui.selectedRowKey == rowKey
            rowKeyToPosition[rowKey] = items.size

            if (first.batch == null) {
                val job = first
                jobIdToRowKey[job.id] = rowKey
                jobIdToPosition[job.id] = items.size
                items.add(
                    buildSingleItem(
                        context = context,
                        job = job,
                        serial = serial,
                        stockName = stockNames[job.parameters.filmStock] ?: fallbackStock,
                        selected = isRowSelected,
                        protectedBatches = protectedBatches,
                        runtime = runtime,
                    )
                )
            } else {
                val batchRow = BatchQueueRow(members)
                batchesByKey[rowKey] = batchRow
                val batchId = batchRow.tag.id
                val expanded = ui.expandedBatchKey == rowKey
                val batchPos = items.size
                for (member in batchRow.jobs) {
                    jobIdToRowKey[member.id] = rowKey
                    jobIdToPosition[member.id] = batchPos
                }
                val stock = stockNames[batchRow.first.parameters.filmStock] ?: fallbackStock
                items.add(
                    buildBatchCardItem(
                        context = context,
                        rowKey = rowKey,
                        row = batchRow,
                        serial = serial,
                        stockName = stock,
                        selected = isRowSelected,
                        expanded = expanded,
                        runtime = runtime,
                    )
                )
                if (expanded) {
                    items.add(
                        ExportQueueItem.BatchGridHeaderItem(
                            stableKey = "batch-hdr:$batchId",
                            rowKey = rowKey,
                            batchId = batchId,
                            savedCount = batchRow.saved,
                            totalCount = batchRow.tag.total,
                            memberCount = batchRow.jobs.size,
                        )
                    )
                    val receivingMore = batchId in runtime.receivingBatchIds
                    val ongoing = batchRow.running != null || batchRow.waiting || batchRow.capturing || receivingMore
                    val showFooter = ongoing && !batchRow.complete || batchRow.canCancel || (batchRow.canRetry && !ongoing)
                    val chunked = batchRow.jobs.chunked(3)
                    chunked.forEachIndexed { gridRowIdx, chunk ->
                        val gridItemPos = items.size
                        val cells = chunk.map { member ->
                            jobIdToPosition[member.id] = gridItemPos
                            val previewable = member.isBatchMemberPreviewable()
                            val cellStatus = when {
                                member.state == ExportJobState.COMPLETED && !previewable ->
                                    context.getString(R.string.batch_queue_missing)
                                member.state == ExportJobState.RUNNING -> member.progress.label
                                member.state == ExportJobState.PENDING || member.state == ExportJobState.RETRY ->
                                    ExportV3Text.WAITING.text(context)
                                else -> ExportJobPresentation.from(member).status
                            }
                            BatchCellModel(
                                jobId = member.id,
                                batchId = batchId,
                                displayIndex = requireNotNull(member.batch).index + 1,
                                state = member.state,
                                inputReady = member.inputReady,
                                mediaUri = member.mediaUri,
                                archivedHistory = member.archivedHistory,
                                previewable = previewable,
                                selected = isRowSelected && ui.selectedJobId == member.id && previewable,
                                isRunning = member.state == ExportJobState.RUNNING,
                                statusLabel = cellStatus,
                                revisionKey = "${member.id}:${member.state}:${member.inputReady}:${member.mediaUri}",
                                job = member,
                            )
                        }
                        items.add(
                            ExportQueueItem.BatchGridRowItem(
                                stableKey = "batch-row:$batchId:${cells.first().jobId}",
                                rowKey = rowKey,
                                batchId = batchId,
                                rowIndex = gridRowIdx,
                                cells = cells,
                                isLastRow = gridRowIdx == chunked.lastIndex,
                                hasFooter = showFooter,
                            )
                        )
                    }
                    if (showFooter) {
                        val active = batchRow.running
                        val footDetail = when {
                            active != null -> context.getString(
                                R.string.batch_queue_current,
                                requireNotNull(active.batch).index + 1,
                                active.progress.label,
                            )
                            batchRow.capturing || (receivingMore && !batchRow.complete) ->
                                L10n.text(R.string.text_544c342feaf0)
                            batchRow.paused > 0 -> context.getString(R.string.batch_queue_paused, batchRow.paused)
                            batchRow.failed > 0 -> context.getString(R.string.batch_queue_failed, batchRow.failed)
                            else -> ""
                        }
                        val working = rowKey in runtime.busyBatchKeys || runtime.historyBusy
                        items.add(
                            ExportQueueItem.BatchGridFooterItem(
                                stableKey = "batch-ftr:$batchId",
                                rowKey = rowKey,
                                batchId = batchId,
                                detailText = footDetail,
                                canCancel = batchRow.canCancel || (receivingMore && !batchRow.complete),
                                canRetry = batchRow.canRetry && !ongoing,
                                working = working,
                            )
                        )
                    }
                }
            }
        }

        val previewTarget = buildPreviewTarget(
            context = context,
            ui = ui,
            jobsById = jobsById,
            batchesByKey = batchesByKey,
            stockNames = stockNames,
            runtime = runtime,
        )

        val focusPosition = focusJobId?.let { jobIdToPosition[it] }

        return ExportProjection(
            version = version,
            state = ui,
            items = items,
            previewTarget = previewTarget,
            protectedBatches = protectedBatches,
            removableCount = removableCount,
            rowCount = orderedGroups.size,
            processingCount = processingCount,
            waitingCount = waitingCount,
            pausedCount = pausedCount,
            rowKeyToPosition = rowKeyToPosition,
            jobIdToRowKey = jobIdToRowKey,
            jobIdToPosition = jobIdToPosition,
            jobsById = jobsById,
            batchesByKey = batchesByKey,
            focusPosition = focusPosition,
        )
    }

    internal fun isHistoryRemovable(
        job: ExportJob,
        protectedBatches: Set<String>,
        busyBatchKeys: Set<String>,
    ): Boolean = job.batch?.let { it.id in protectedBatches || job.queueRowId in busyBatchKeys } != true &&
        job.state in setOf(ExportJobState.COMPLETED, ExportJobState.FAILED, ExportJobState.CANCELLED)

    private fun buildSingleItem(
        context: Context,
        job: ExportJob,
        serial: Int,
        stockName: String,
        selected: Boolean,
        protectedBatches: Set<String>,
        runtime: ExportRuntimeFlags,
    ): ExportQueueItem.SingleCardItem {
        val presentation = ExportJobPresentation.from(job)
        val presentingCompletion = job.id in runtime.presentingCompletionIds && job.state == ExportJobState.COMPLETED
        val archivedUnavailable = job.id in runtime.archivedUnavailableIds
        val canOpen = job.isSinglePreviewable(presentingCompletion)
        val override = runtime.singleProgressOverrides[job.id]
        val stage = override?.first ?: job.progress.displayStage
        val percent = override?.second ?: job.progress.displayPercent
        val progressText = override?.third ?: presentation.progress
        val completed = job.state == ExportJobState.COMPLETED && !job.archivedHistory
        val hasWarning = completed && !job.metadataWarning.isNullOrBlank()
        val time = shortTime(context, job.exportMillis ?: job.createdAt)
        val detailLine = when {
            presentingCompletion -> progressText.replace('\n', ' ')
            job.archivedHistory && archivedUnavailable -> context.getString(R.string.backup_history_no_photos)
            job.state == ExportJobState.RUNNING -> progressText.replace('\n', ' ')
            job.state == ExportJobState.FAILED -> job.localizedMessage?.lineSequence()?.firstOrNull().orEmpty().ifBlank { presentation.progress }
            job.state == ExportJobState.PAUSED -> job.localizedMessage?.lineSequence()?.firstOrNull().orEmpty().ifBlank { presentation.status }
            completed -> "${formatLabel(context, job)} · $time"
            else -> time
        }
        val warningText = when {
            job.archivedHistory && archivedUnavailable -> context.getString(R.string.backup_history_no_photos)
            hasWarning -> context.getString(R.string.flow_metadata)
            completed -> job.messageUi?.render()?.takeUnless {
                it == context.getString(R.string.text_1bd91a7d0c53) ||
                    it == context.getString(R.string.text_e0cc395f6b84)
            }
            else -> null
        }
        val showBar = !job.archivedHistory && (presentingCompletion || job.state in setOf(ExportJobState.RUNNING, ExportJobState.PAUSED, ExportJobState.FAILED))
        val removable = isHistoryRemovable(job, protectedBatches, runtime.busyBatchKeys)
        val coverRev = "${job.id}:${job.state}:${job.progress.displayStage}:${job.progress.displayStage == 4 && job.progress.displayPercent == 100}:${job.mediaUri}:${job.archivedHistory}:$presentingCompletion"

        return ExportQueueItem.SingleCardItem(
            stableKey = "single:${job.id}",
            rowKey = job.id,
            jobId = job.id,
            serialNumber = serial,
            job = job,
            stockName = stockName,
            selected = selected,
            working = job.id in runtime.busySingleIds,
            historyRemovable = removable,
            historyReserved = job.id in runtime.historyReservedIds,
            historyBusy = runtime.historyBusy,
            presentingCompletion = presentingCompletion,
            archivedUnavailable = archivedUnavailable,
            canOpen = canOpen,
            canRetry = presentation.canRetry,
            canCancel = presentation.canCancel && !removable,
            statusText = if (presentingCompletion) L10n.text(R.string.text_9aaf67962338) else presentation.status,
            progressText = progressText,
            detailLine = detailLine,
            warningText = warningText?.takeIf { it.isNotBlank() && !presentingCompletion },
            progressStage = stage,
            progressPercent = percent,
            showProgressBar = showBar,
            progressComplete = !presentingCompletion && job.state == ExportJobState.COMPLETED && job.progress.stage == 8 && job.progress.percent == 100,
            progressActive = job.state == ExportJobState.RUNNING || presentingCompletion,
            coverRevisionKey = coverRev,
        )
    }

    private fun buildBatchCardItem(
        context: Context,
        rowKey: String,
        row: BatchQueueRow,
        serial: Int,
        stockName: String,
        selected: Boolean,
        expanded: Boolean,
        runtime: ExportRuntimeFlags,
    ): ExportQueueItem.BatchCardItem {
        val batchId = row.tag.id
        val receivingMore = batchId in runtime.receivingBatchIds
        val working = rowKey in runtime.busyBatchKeys || runtime.historyBusy
        val active = row.running
        val ongoing = active != null || row.waiting || row.capturing || receivingMore
        val statusText = when {
            row.complete -> context.getString(R.string.batch_queue_done)
            row.saved == 0 && active == null && row.waiting -> context.getString(R.string.text_8fb3a3261b43)
            row.saved == 0 && row.cancelled == row.jobs.size -> context.getString(R.string.batch_queue_cancelled, row.cancelled)
            else -> context.getString(R.string.batch_queue_saved, row.saved, row.tag.total)
        }
        val first = row.first
        val format = formatLabel(context, first)
        val size = when (row.edge) {
            null -> context.getString(R.string.batch_queue_original)
            2560 -> context.getString(R.string.text_6bea77acefb3)
            4096 -> context.getString(R.string.flow_larger)
            else -> "${row.edge} px"
        }
        val details = buildList {
            if (active != null) add(context.getString(R.string.batch_queue_current, requireNotNull(active.batch).index + 1, active.progress.label))
            else if (row.capturing || (receivingMore && !row.complete)) add(context.getString(R.string.text_544c342feaf0))
            if (row.paused > 0) add(context.getString(R.string.batch_queue_paused, row.paused))
            if (row.failed > 0) add(context.getString(R.string.batch_queue_failed, row.failed))
            if (row.failed + row.paused > 0) {
                val reasons = mutableSetOf<String>()
                for (item in row.jobs) {
                    if (item.state != ExportJobState.FAILED &&
                        !(item.state == ExportJobState.PAUSED && item.inputReady)
                    ) continue
                    val reason = item.localizedMessage?.takeIf { it.isNotBlank() } ?: continue
                    if (!reasons.add(reason)) continue
                    add(context.getString(R.string.batch_queue_current, requireNotNull(item.batch).index + 1, reason))
                    if (!expanded) break
                }
            }
            if (row.cancelled > 0 && row.cancelled != row.jobs.size) add(context.getString(R.string.batch_queue_cancelled, row.cancelled))
            if (!receivingMore && row.jobs.size < row.tag.total) add(context.getString(R.string.batch_queue_partial, row.tag.total - row.jobs.size))
            if (isEmpty()) add("$format · $size · ${first.parameters.outputColorSpace}")
        }.joinToString(" · ")

        val hasPreviewable = row.jobs.any { it.isBatchMemberPreviewable() }
        val covers = row.jobs.take(3).map { member ->
            BatchCoverSlot(
                jobId = member.id,
                state = member.state,
                inputReady = member.inputReady,
                mediaUri = member.mediaUri,
                archivedHistory = member.archivedHistory,
                revisionKey = "${member.id}:${member.state}:${member.inputReady}:${member.mediaUri}",
            )
        }
        val pct = (row.fraction * 100f).roundToInt().coerceIn(0, 100)

        return ExportQueueItem.BatchCardItem(
            stableKey = "batch:$batchId",
            rowKey = rowKey,
            batchId = batchId,
            serialNumber = serial,
            row = row,
            stockName = stockName,
            selected = selected,
            expanded = expanded,
            receivingMore = receivingMore,
            working = working,
            historyBusy = runtime.historyBusy,
            canDelete = !working && !receivingMore && !row.canCancel,
            canCancel = row.canCancel || (receivingMore && !row.complete),
            canRetry = row.canRetry && !ongoing,
            hasPreviewable = hasPreviewable,
            savedCount = row.saved,
            totalCount = row.tag.total,
            memberCount = row.jobs.size,
            ongoing = ongoing && !row.complete,
            fraction = row.fraction,
            percentInt = pct,
            statusText = statusText,
            metaText = details,
            coverMembers = covers,
        )
    }

    private fun buildPreviewTarget(
        context: Context,
        ui: ExportUiState,
        jobsById: Map<String, ExportJob>,
        batchesByKey: Map<String, BatchQueueRow>,
        stockNames: Map<String, String>,
        runtime: ExportRuntimeFlags,
    ): ExportPreviewTarget? {
        val rowKey = ui.selectedRowKey ?: return null
        val fallbackStock = L10n.text(R.string.text_a97cb6107f92)
        val batchRow = batchesByKey[rowKey]
        if (batchRow != null) {
            val previewable = batchRow.jobs.filter { it.isBatchMemberPreviewable() }
            val active = ui.selectedJobId?.let { id -> previewable.firstOrNull { it.id == id } }
            val rep = active ?: batchRow.first
            val stock = stockNames[rep.parameters.filmStock] ?: fallbackStock
            val receivingMore = batchRow.tag.id in runtime.receivingBatchIds
            val ongoing = batchRow.running != null || batchRow.waiting || batchRow.capturing || receivingMore
            val statusText = when {
                batchRow.complete -> context.getString(R.string.batch_queue_done)
                batchRow.saved == 0 && batchRow.running == null && batchRow.waiting -> context.getString(R.string.text_8fb3a3261b43)
                batchRow.saved == 0 && batchRow.cancelled == batchRow.jobs.size -> context.getString(R.string.batch_queue_cancelled, batchRow.cancelled)
                else -> context.getString(R.string.batch_queue_saved, batchRow.saved, batchRow.tag.total)
            }
            val detailText = when {
                batchRow.running != null -> context.getString(
                    R.string.batch_queue_current,
                    requireNotNull(batchRow.running.batch).index + 1,
                    batchRow.running.progress.label,
                )
                batchRow.failed > 0 -> batchRow.jobs.firstOrNull { it.state == ExportJobState.FAILED }?.localizedMessage
                    ?: context.getString(R.string.batch_queue_failed, batchRow.failed)
                batchRow.paused > 0 -> context.getString(R.string.batch_queue_paused, batchRow.paused)
                else -> ExportV3Text.NO_SAVED_PHOTO.text(context)
            }
            return ExportPreviewTarget(
                rowKey = rowKey,
                isBatch = true,
                batchId = batchRow.tag.id,
                stockName = stock,
                rowJob = rep,
                activeJob = active,
                batchRow = batchRow,
                previewableMembers = previewable,
                activeOriginalIndex = active?.batch?.index?.plus(1) ?: 0,
                totalBatchCount = batchRow.tag.total,
                formatLabel = formatLabel(context, rep),
                colorSpaceLabel = rep.parameters.outputColorSpace,
                statusText = statusText,
                detailText = detailText,
                canRetry = batchRow.canRetry && !ongoing,
                canCancel = batchRow.canCancel || (receivingMore && !batchRow.complete),
            )
        }

        val single = jobsById[rowKey] ?: return null
        val presentation = ExportJobPresentation.from(single)
        val presentingCompletion = single.id in runtime.presentingCompletionIds && single.state == ExportJobState.COMPLETED
        val active = single.takeIf { it.isSinglePreviewable(presentingCompletion) }
        val stock = stockNames[single.parameters.filmStock] ?: fallbackStock
        val detail = when {
            single.state == ExportJobState.RUNNING -> single.progress.compactText.replace('\n', ' ')
            single.state == ExportJobState.FAILED -> single.localizedMessage ?: presentation.progress
            single.state == ExportJobState.PAUSED -> single.localizedMessage ?: presentation.status
            else -> ExportV3Text.NO_SAVED_PHOTO.text(context)
        }
        return ExportPreviewTarget(
            rowKey = rowKey,
            isBatch = false,
            batchId = null,
            stockName = stock,
            rowJob = single,
            activeJob = active,
            batchRow = null,
            previewableMembers = emptyList(),
            activeOriginalIndex = 1,
            totalBatchCount = 1,
            formatLabel = formatLabel(context, single),
            colorSpaceLabel = single.parameters.outputColorSpace,
            statusText = presentation.status,
            detailText = detail,
            canRetry = presentation.canRetry,
            canCancel = presentation.canCancel,
        )
    }
}
