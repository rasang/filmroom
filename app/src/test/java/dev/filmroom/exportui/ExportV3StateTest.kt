package dev.filmroom.exportui

import android.app.Application
import android.graphics.Rect
import android.os.Bundle
import dev.filmroom.effects.EffectKind
import dev.filmroom.effects.EffectNavigationScope
import dev.filmroom.effects.EffectPhotoNavigation
import dev.filmroom.effects.EffectStageMode
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.export.BatchTag
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportJobStore
import dev.filmroom.export.queueRowId
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pure state, responsive layout, non-contiguous batch projection, and circular scoped navigation tests
 * for Filmroom Export History & Finished-Photo Preview A+B V3.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class ExportV3StateTest {

    private lateinit var app: Application

    @Before
    fun setup() {
        app = RuntimeEnvironment.getApplication()
        L10n.choose(app, "zh")
    }

    private fun singleJob(
        id: String = ExportJobStore.newId(),
        createdAt: Long = 100L,
        state: ExportJobState = ExportJobState.COMPLETED,
        mediaUri: String? = if (state == ExportJobState.COMPLETED) "content://media/external/images/media/$createdAt" else null,
    ) = ExportJob(
        id = id,
        createdAt = createdAt,
        parameters = EditorState(),
        width = 4000,
        height = 3000,
        format = ExportFormat.JPEG,
        quality = 95,
        state = state,
        progress = ExportDisplayProgress(if (state == ExportJobState.COMPLETED) 8 else 4, 50, 100),
        mediaUri = mediaUri,
        originalUri = "content://media/external/images/media/orig_$createdAt",
    )

    private fun batchJob(
        batchId: String,
        index: Int,
        total: Int,
        state: ExportJobState,
        createdAt: Long = 1000L + index,
        mediaUri: String? = if (state == ExportJobState.COMPLETED) "content://media/external/images/media/${batchId.hashCode()}_$index" else null,
    ) = ExportJob(
        id = ExportJobStore.newId(),
        createdAt = createdAt,
        parameters = EditorState(),
        width = 4000,
        height = 3000,
        format = ExportFormat.JPEG,
        quality = 95,
        state = state,
        progress = ExportDisplayProgress(if (state == ExportJobState.COMPLETED) 8 else 3, 40, 100),
        mediaUri = mediaUri,
        originalUri = "content://media/external/images/media/orig_$index",
        batch = BatchTag(batchId, index, total),
    )

    @Test
    fun responsiveBreakpointsMatchV3SpecAndRespectFoldHinge() {
        // 320dp & 360dp tight phone
        val p320 = ExportResponsiveSpec.compute(320, 640, 1f)
        assertFalse(p320.split)
        assertTrue(p320.tightPhone)
        assertEquals(82, p320.coverWidthDp)
        assertEquals(94, p320.coverHeightDp)

        val p360 = ExportResponsiveSpec.compute(360, 780, 1f)
        assertFalse(p360.split)
        assertTrue(p360.tightPhone)

        // 412dp & 643dp regular phone (below 644dp split threshold)
        val p412 = ExportResponsiveSpec.compute(412, 915, 1f)
        assertFalse(p412.split)
        assertFalse(p412.tightPhone)
        assertEquals(92, p412.coverWidthDp)

        val p643 = ExportResponsiveSpec.compute(643, 800, 1f)
        assertFalse(p643.split)

        // 644dp & 768dp unfolded foldable (narrow split < 880dp)
        val f644 = ExportResponsiveSpec.compute(644, 800, 1f)
        assertTrue(f644.split)
        assertTrue(f644.narrowSplit)
        assertTrue(f644.leftPaneWidthDp in 312..354)

        val f768 = ExportResponsiveSpec.compute(768, 920, 1f)
        assertTrue(f768.split)
        assertTrue(f768.narrowSplit)
        assertEquals(354, f768.leftPaneWidthDp)

        // 1180dp Pad (wide split >= 880dp, left clamped 358..414)
        val pad = ExportResponsiveSpec.compute(1180, 820, 1f)
        assertTrue(pad.split)
        assertFalse(pad.narrowSplit)
        assertEquals(414, pad.leftPaneWidthDp)
        assertEquals(20, pad.rightPanePaddingDp)

        // Vertical fold hinge overrides default left width when both panes >= 312dp
        val hinged = ExportResponsiveSpec.compute(
            availableWidthDp = 820,
            availableHeightDp = 900,
            fontScale = 1f,
            verticalHingeBoundsPx = Rect(400, 0, 420, 900),
            containerLeftPx = 0,
            density = 1f,
        )
        assertTrue(hinged.split)
        assertEquals(400, hinged.leftPaneWidthDp)
        assertEquals(20, hinged.hingeGapDp)

        // Off-center hinge leaving < 312dp on one side falls back cleanly to single-pane
        val narrowHinged = ExportResponsiveSpec.compute(
            availableWidthDp = 680,
            availableHeightDp = 900,
            fontScale = 1f,
            verticalHingeBoundsPx = Rect(200, 0, 220, 900),
            containerLeftPx = 0,
            density = 1f,
        )
        assertFalse(narrowHinged.split)

        // Short window (<= 558dp height)
        val shortLand = ExportResponsiveSpec.compute(740, 480, 1f)
        assertTrue(shortLand.shortWindow)
        assertEquals(55, shortLand.headerHeightDp)
    }

    @Test
    fun nonContiguousBatchKeepsAll8OrderAndOnly147Previewable() {
        val batchId = ExportJobStore.newId()
        val states = listOf(
            ExportJobState.COMPLETED, // 1 (index 0)
            ExportJobState.FAILED, // 2 (index 1)
            ExportJobState.PAUSED, // 3 (index 2)
            ExportJobState.COMPLETED, // 4 (index 3)
            ExportJobState.CANCELLED, // 5 (index 4)
            ExportJobState.PENDING, // 6 (index 5)
            ExportJobState.COMPLETED, // 7 (index 6)
            ExportJobState.RUNNING, // 8 (index 7)
        )
        val members = states.mapIndexed { idx, st -> batchJob(batchId, idx, 8, st) }
        val rowKey = members.first().queueRowId

        val projection = ExportQueueProjector.project(
            context = app,
            version = 1L,
            jobs = members,
            uiInput = ExportUiState(
                selectedRowKey = rowKey,
                selectedJobId = members[6].id, // original photo #7
                expandedBatchKey = rowKey,
            ),
            runtime = ExportRuntimeFlags(),
            stockNames = emptyMap(),
            split = true,
        )

        // Target points to exact original #7 (index 6), never assumed index < saved!
        val target = requireNotNull(projection.previewTarget)
        assertTrue(target.isBatch)
        assertEquals(members[6].id, target.activeJob?.id)
        assertEquals(7, target.activeOriginalIndex)
        assertEquals(8, target.totalBatchCount)
        assertEquals(listOf(members[0].id, members[3].id, members[6].id), target.previewableMembers.map { it.id })

        // Flattened grid preserves all 8 members in order across 3 rows (3 + 3 + 2).
        val gridRows = projection.items.filterIsInstance<ExportQueueItem.BatchGridRowItem>()
        assertEquals(3, gridRows.size)
        val allCells = gridRows.flatMap { it.cells }
        assertEquals(8, allCells.size)
        assertEquals((1..8).toList(), allCells.map { it.displayIndex })
        assertEquals(listOf(1, 4, 7), allCells.filter { it.previewable }.map { it.displayIndex })
        assertEquals(listOf(7), allCells.filter { it.selected }.map { it.displayIndex })

        // Scoped circular navigation over [1, 4, 7] wraps cleanly without leaking out of batch.
        val scope = EffectNavigationScope.Batch(batchId, wrap = true)
        assertEquals(members[0].id, EffectPhotoNavigation.neighborInScope(members, members[6].id, +1, scope)?.id)
        assertEquals(members[3].id, EffectPhotoNavigation.neighborInScope(members, members[6].id, -1, scope)?.id)
        assertEquals(members[6].id, EffectPhotoNavigation.neighborInScope(members, members[0].id, -1, scope)?.id)
    }

    @Test
    fun batchCircularNavigationHandlesZeroOneTwoAndManyWithoutDuplicateNeighbors() {
        val batchId = ExportJobStore.newId()
        val scope = EffectNavigationScope.Batch(batchId, wrap = true)

        // 0 completed
        val zero = listOf(batchJob(batchId, 0, 2, ExportJobState.RUNNING), batchJob(batchId, 1, 2, ExportJobState.PENDING))
        assertTrue(EffectPhotoNavigation.scopedPhotos(zero, scope).isEmpty())
        assertNull(EffectPhotoNavigation.neighborInScope(zero, zero[0].id, +1, scope))

        // 1 completed
        val one = listOf(batchJob(batchId, 0, 2, ExportJobState.COMPLETED), batchJob(batchId, 1, 2, ExportJobState.FAILED))
        assertEquals(1, EffectPhotoNavigation.scopedPhotos(one, scope).size)
        assertNull(EffectPhotoNavigation.neighborInScope(one, one[0].id, +1, scope))
        assertTrue(EffectPhotoNavigation.uniqueNeighbors(one, one[0].id, scope).isEmpty())

        // 2 completed -> both +1 and -1 return the other photo, deduplicated by uniqueNeighbors!
        val two = listOf(batchJob(batchId, 0, 2, ExportJobState.COMPLETED), batchJob(batchId, 1, 2, ExportJobState.COMPLETED))
        assertEquals(two[1].id, EffectPhotoNavigation.neighborInScope(two, two[0].id, +1, scope)?.id)
        assertEquals(two[1].id, EffectPhotoNavigation.neighborInScope(two, two[0].id, -1, scope)?.id)
        val uniq = EffectPhotoNavigation.uniqueNeighbors(two, two[0].id, scope)
        assertEquals(1, uniq.size)
        assertEquals(two[1].id, uniq.single().id)

        // Single photo scope always has zero neighbors
        val single = singleJob()
        assertNull(EffectPhotoNavigation.neighborInScope(listOf(single), single.id, +1, EffectNavigationScope.Single(single.id)))
        assertTrue(EffectPhotoNavigation.uniqueNeighbors(listOf(single), single.id, EffectNavigationScope.Single(single.id)).isEmpty())
    }

    @Test
    fun perBatchMemorySurvivesCollapseAndInvalidatesCleanlyOnDelete() {
        val batchA = ExportJobStore.newId()
        val batchB = ExportJobStore.newId()
        val aJobs = List(4) { batchJob(batchA, it, 4, ExportJobState.COMPLETED, createdAt = 200L + it) }
        val bJobs = List(2) { batchJob(batchB, it, 2, ExportJobState.COMPLETED, createdAt = 100L + it) }
        val all = aJobs + bJobs

        // Pick photo #4 (index 3) in batch A, collapse A, switch to B, then switch back to A
        val stateOnB = ExportUiState(
            selectedRowKey = bJobs.first().queueRowId,
            selectedJobId = bJobs[0].id,
            expandedBatchKey = null,
            lastPhotoByBatchId = mapOf(batchA to aJobs[3].id, batchB to bJobs[0].id),
            mode = EffectStageMode.LIGHT_TABLE,
        )
        val backToA = ExportQueueProjector.project(
            context = app,
            version = 2L,
            jobs = all,
            uiInput = stateOnB.copy(selectedRowKey = aJobs.first().queueRowId, selectedJobId = null),
            runtime = ExportRuntimeFlags(),
            stockNames = emptyMap(),
            split = true,
        )
        assertEquals(aJobs[3].id, backToA.previewTarget?.activeJob?.id)
        assertEquals(4, backToA.previewTarget?.activeOriginalIndex)

        // Delete photo #4 from batch A -> falls back safely to first remaining previewable photo (#1)
        val afterDelete = ExportQueueProjector.project(
            context = app,
            version = 3L,
            jobs = aJobs.take(3) + bJobs,
            uiInput = backToA.state,
            runtime = ExportRuntimeFlags(),
            stockNames = emptyMap(),
            split = true,
        )
        assertEquals(aJobs[0].id, afterDelete.previewTarget?.activeJob?.id)
        assertEquals(aJobs[0].id, afterDelete.state.lastPhotoByBatchId[batchA])
    }

    @Test
    fun uiStateBundleSaveAndRestoreBoundsBatchMemoryTo64() {
        val mem = LinkedHashMap<String, String>()
        repeat(80) { i -> mem["batch-$i"] = "job-$i" }
        val original = ExportUiState(
            selectedRowKey = "batch:abc",
            selectedJobId = "job-79",
            expandedBatchKey = "batch:abc",
            lastPhotoByBatchId = mem,
            mode = EffectStageMode.OPTICAL_LEAK,
            lastEffect = EffectKind.OPTICAL_LEAK,
            fullscreen = true,
            anchorKey = "single:xyz",
            anchorOffsetPx = -42,
        )
        val bundle = Bundle()
        original.writeTo(bundle)
        val restored = ExportUiState.restore(bundle)
        assertEquals(original.selectedRowKey, restored.selectedRowKey)
        assertEquals(original.selectedJobId, restored.selectedJobId)
        assertEquals(original.expandedBatchKey, restored.expandedBatchKey)
        assertEquals(original.mode, restored.mode)
        assertEquals(original.lastEffect, restored.lastEffect)
        assertEquals(original.fullscreen, restored.fullscreen)
        assertEquals(original.anchorKey, restored.anchorKey)
        assertEquals(original.anchorOffsetPx, restored.anchorOffsetPx)
        assertEquals(64, restored.lastPhotoByBatchId.size)
        assertEquals("job-79", restored.lastPhotoByBatchId["batch-79"])
        assertNull(restored.lastPhotoByBatchId["batch-0"])
    }

    @Test
    fun hasValidContentUriRejectsMalformedContentSchemes() {
        assertFalse(EffectPhotoNavigation.hasValidContentUri(null))
        assertFalse(EffectPhotoNavigation.hasValidContentUri(""))
        assertFalse(EffectPhotoNavigation.hasValidContentUri("content://"))
        assertFalse(EffectPhotoNavigation.hasValidContentUri("content:///only/path"))
        assertFalse(EffectPhotoNavigation.hasValidContentUri("file:///sdcard/photo.jpg"))
        assertTrue(EffectPhotoNavigation.hasValidContentUri("content://media/external/images/media/42"))
    }
}
