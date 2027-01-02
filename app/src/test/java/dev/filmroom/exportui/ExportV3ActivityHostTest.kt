package dev.filmroom.exportui

import android.app.AlertDialog
import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import dev.filmroom.ExportQueueActivity
import dev.filmroom.R
import dev.filmroom.effects.EffectExportOption
import dev.filmroom.effects.EffectExportQuality
import dev.filmroom.effects.EffectExportSize
import dev.filmroom.effects.EffectKind
import dev.filmroom.effects.EffectStageMode
import dev.filmroom.effects.chooseEffectExport
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.export.BatchTag
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportJobStore
import dev.filmroom.export.ExportQueue
import dev.filmroom.i18n.L10n
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import dev.filmroom.resetAndroidViewModelFactoryForHostTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.time.Duration

/**
 * End-to-end host tests covering V3 functional matrix (F01-F18):
 * - Phone in-app static preview & zero external ACTION_VIEW on default preview taps
 * - Strict STATIC mode dual-lock (UI disabled + click/direct-call guard + late callback safety)
 * - Single/batch Live routing, same-card Preview returning to STATIC
 * - Non-contiguous batch [1,4,7] of 8 grid, filmstrip, header index, and batch memory
 * - Explicit "系统相册 ↗" external intent with FLAG_GRANT_READ_URI_PERMISSION
 * - Effect switching inside export sheet with epoch invalidation & draft discard on dismiss
 * - Read-acknowledgment suppression while fullscreen preview covers the list
 * - Persistent ExportPreviewPane surviving configuration/split resize without detaching
 * - Multi-width (320/360/412/644/768/1180dp) + 4-locale rendering
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class, qualifiers = "w412dp-h915dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExportV3ActivityHostTest {

    @Before
    fun setup() {
        resetAndroidViewModelFactoryForHostTest()
        val singleton = ExportQueue::class.java.getDeclaredField("instance").apply { isAccessible = true }
        singleton.set(null, null)
        L10n.choose(RuntimeEnvironment.getApplication(), "zh")
        RuntimeEnvironment.setQualifiers("w412dp-h915dp-port-mdpi")
        RuntimeEnvironment.setFontScale(1f)
    }

    private fun render(a: ExportQueueActivity, jobs: List<ExportJob>) {
        a.previewSequenceEnabled = false
        ExportQueueActivity::class.java.getDeclaredMethod("render", List::class.java)
            .apply { isAccessible = true }
            .invoke(a, jobs)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun layout(a: ExportQueueActivity, w: Int, h: Int): ViewGroup {
        val root = a.findViewById<ViewGroup>(android.R.id.content)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
        shadowOf(Looper.getMainLooper()).idle()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
        return root
    }

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun singleCompleted(createdAt: Long = 100L, uri: String = "content://media/external/images/media/$createdAt") =
        ExportJob(
            id = ExportJobStore.newId(),
            createdAt = createdAt,
            parameters = EditorState(),
            width = 4000,
            height = 3000,
            format = ExportFormat.JPEG,
            quality = 95,
            state = ExportJobState.COMPLETED,
            progress = ExportDisplayProgress(8, 100, 100),
            mediaUri = uri,
            originalUri = "content://media/external/images/media/orig_$createdAt",
        )

    private fun batchMember(batchId: String, index: Int, total: Int, state: ExportJobState) = ExportJob(
        id = ExportJobStore.newId(),
        createdAt = 500L + index,
        parameters = EditorState(),
        width = 4000,
        height = 3000,
        format = ExportFormat.JPEG,
        quality = 95,
        state = state,
        progress = ExportDisplayProgress(if (state == ExportJobState.COMPLETED) 8 else 4, 50, 100),
        mediaUri = if (state == ExportJobState.COMPLETED) "content://media/external/images/media/${index + 1}" else null,
        originalUri = "content://media/external/images/media/orig_${index + 1}",
        batch = BatchTag(batchId, index, total),
    )

    @Test
    fun f01_f03_phoneSinglePreviewOpensInAppStaticWithDualLockedControlsAndZeroSystemIntents() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            val job = singleCompleted(100L)
            render(a, listOf(job))
            val root = layout(a, 412, 915)

            // Tap "预览" button on single card
            val previewBtn = requireNotNull(root.findViewWithTag<Button>("card-preview:${job.id}"))
            assertTrue(previewBtn.performClick())
            layout(a, 412, 915)

            // Stays inside Filmroom fullscreen preview (NO ACTION_VIEW intent!)
            assertNull("Internal preview must never fire ACTION_VIEW", shadowOf(a).nextStartedActivity)
            assertTrue(a.uiState.fullscreen)
            assertEquals(EffectStageMode.STATIC, a.uiState.mode)
            assertEquals(job.id, a.uiState.selectedJobId)
            assertEquals(View.VISIBLE, a.previewPane.visibility)

            // Dual-lock check: Replay / Export Video / Export Live Photo visible, disabled, non-clickable, zero accent
            val replay = a.previewPane.replayButton
            val video = a.previewPane.exportVideoButton
            val live = a.previewPane.exportLiveButton
            for (btn in listOf(replay, video, live)) {
                assertEquals(View.VISIBLE, btn.visibility)
                assertFalse("Must be disabled in STATIC: ${btn.tag}", btn.isEnabled)
                assertFalse("Must be non-clickable in STATIC: ${btn.tag}", btn.isClickable)
                assertEquals(1f, btn.alpha, 0.001f)
            }
            assertEquals(0xff8f8f8f.toInt(), video.currentTextColor)
            assertEquals(0xff8f8f8f.toInt(), live.currentTextColor)

            // Direct programmatic calls in STATIC must be blocked with zero preflight / dialog / Activity launches
            a.previewPane.stageController.replay()
            a.previewPane.stageController.chooseExport(live = false)
            a.previewPane.stageController.chooseExport(live = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, a.previewPane.stageController.replayAttemptsBlockedInStatic)
            assertEquals(2, a.previewPane.stageController.exportAttemptsBlockedInStatic)
            assertEquals(0, a.previewPane.stageController.exportPreflightCalls)
            assertEquals(0, a.previewPane.stageController.exportDialogCalls)
            assertNull(shadowOf(a).nextStartedActivity)

            // F09: Explicit "系统相册 ↗" opens exact saved URI ONCE with read grant
            val galleryBtn = requireNotNull(root.findViewWithTag<Button>("preview-system-gallery"))
            assertTrue(galleryBtn.isShown)
            assertTrue(galleryBtn.performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val launched = shadowOf(a).nextStartedActivity
            assertNotNull("Explicit System Gallery tap must open saved URI", launched)
            assertEquals(Intent.ACTION_VIEW, launched.action)
            assertEquals(job.mediaUri, launched.dataString)
            assertTrue((launched.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
            assertNull(shadowOf(a).nextStartedActivity)

            // Close fullscreen returns to list
            val closeBtn = requireNotNull(root.findViewWithTag<View>("preview-close"))
            assertTrue(closeBtn.performClick())
            layout(a, 412, 915)
            assertFalse(a.uiState.fullscreen)
            assertEquals(View.GONE, a.previewPane.visibility)
        }
    }

    @Test
    fun f02_f04_singleLiveEntersMotionAndSameCardPreviewReturnsToStatic() {
        RuntimeEnvironment.setQualifiers("w768dp-h920dp-mdpi")
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            val job = singleCompleted(200L)
            render(a, listOf(job))
            val root = layout(a, 768, 920)

            // Split pane shows both queue & right preview pane simultaneously
            assertEquals(View.VISIBLE, a.previewPane.visibility)
            assertFalse(a.uiState.fullscreen)
            assertEquals(EffectStageMode.STATIC, a.uiState.mode)

            // Tap Live on single card -> enters motion in right pane (no old AlertDialog, no PhotoEffectActivity!)
            val liveBtn = requireNotNull(root.findViewWithTag<Button>("history-effects:${job.id}"))
            assertTrue(liveBtn.performClick())
            layout(a, 768, 920)
            assertNull("V3 Live button must not launch legacy PhotoEffectActivity", shadowOf(a).nextStartedActivity)
            assertNull("V3 Live button must not show legacy 2-item chooser dialog", ShadowAlertDialog.getLatestAlertDialog())
            assertEquals(EffectStageMode.LIGHT_TABLE, a.uiState.mode)
            assertFalse(a.uiState.fullscreen)

            // Switch to Viewfinder mode via segmented dock
            val finderBtn = requireNotNull(root.findViewWithTag<Button>("preview-mode-finder"))
            assertTrue(finderBtn.performClick())
            layout(a, 768, 920)
            assertEquals(EffectStageMode.OPTICAL_LEAK, a.uiState.mode)

            // Tap same single card's "预览" -> returns cleanly to STATIC & disables export buttons
            val previewBtn = requireNotNull(root.findViewWithTag<Button>("card-preview:${job.id}"))
            assertTrue(previewBtn.performClick())
            layout(a, 768, 920)
            assertEquals(EffectStageMode.STATIC, a.uiState.mode)
            assertFalse(a.previewPane.replayButton.isEnabled)
            assertFalse(a.previewPane.exportVideoButton.isEnabled)
            assertFalse(a.previewPane.exportLiveButton.isEnabled)
        }
    }

    @Test
    fun f06_f07_nonContiguousBatchShowsOnly147InFilmstripAndPreservesSelectionOnCollapse() {
        RuntimeEnvironment.setQualifiers("w1180dp-h820dp-land-mdpi")
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            val batchId = ExportJobStore.newId()
            val states = listOf(
                ExportJobState.COMPLETED, // 1
                ExportJobState.FAILED, // 2
                ExportJobState.PAUSED, // 3
                ExportJobState.COMPLETED, // 4
                ExportJobState.CANCELLED, // 5
                ExportJobState.PENDING, // 6
                ExportJobState.COMPLETED, // 7
                ExportJobState.RUNNING, // 8
            )
            val members = states.mapIndexed { idx, st -> batchMember(batchId, idx, 8, st) }
            render(a, members)
            val root = layout(a, 1180, 820)

            // Expand batch
            val expandBtn = requireNotNull(root.findViewWithTag<Button>("batch-expand:$batchId"))
            assertTrue(expandBtn.performClick())
            layout(a, 1180, 820)

            // Only 1, 4, 7 have corner Live buttons; 2, 3, 5, 6, 8 do not
            for (idx in listOf(0, 3, 6)) {
                val pill = root.findViewWithTag<View>("batch-cell-live:${members[idx].id}")
                assertNotNull("Completed photo #${idx + 1} must have corner Live pill", pill)
                assertEquals(View.VISIBLE, pill.visibility)
            }
            for (idx in listOf(1, 2, 4, 5, 7)) {
                val pill = root.findViewWithTag<View>("batch-cell-live:${members[idx].id}")
                assertTrue("Non-ready photo #${idx + 1} must hide Live pill", pill == null || pill.visibility != View.VISIBLE)
            }

            // Filmstrip shows strictly the 3 previewable items [1, 4, 7]
            val filmstrip = requireNotNull(root.findViewWithTag<RecyclerView>("preview-filmstrip"))
            assertEquals(View.VISIBLE, filmstrip.visibility)
            assertEquals(3, filmstrip.adapter!!.itemCount)

            // Click cell #7 -> right pane selects #7 (7 / 8), NOT #3!
            val cell7 = requireNotNull(root.findViewWithTag<View>("batch-tile:${members[6].id}"))
            assertTrue(cell7.performClick())
            layout(a, 1180, 820)
            assertEquals(members[6].id, a.uiState.selectedJobId)
            val subtitle = requireNotNull(root.findViewWithTag<TextView>("preview-subtitle")).text.toString()
            assertTrue("Subtitle must show original index 7 / 8, got: $subtitle", subtitle.contains("7 / 8"))

            // Collapse batch -> active preview MUST stay on #7 (never jump back to #1!)
            val collapseBtn = requireNotNull(root.findViewWithTag<Button>("batch-expand:$batchId"))
            assertTrue(collapseBtn.performClick())
            layout(a, 1180, 820)
            assertNull(a.uiState.expandedBatchKey)
            assertEquals(members[6].id, a.uiState.selectedJobId)
            assertEquals(members[6].id, a.uiState.lastPhotoByBatchId[batchId])
        }
    }

    @Test
    fun f14_fullscreenPreviewSuppressesBackgroundListReadAcknowledgementUntilClosed() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            controller.windowFocusChanged(true)
            val a = controller.get()
            val qField = ExportQueueActivity::class.java.getDeclaredField("queue").apply { isAccessible = true }
            repeat(300) {
                shadowOf(Looper.getMainLooper()).idle()
                if (qField.get(a) != null) return@repeat
                Thread.sleep(5)
            }
            val q = requireNotNull(qField.get(a) as? ExportQueue)
            val done = singleCompleted(300L)
            q.store.update(done)
            render(a, listOf(done))
            val root = layout(a, 412, 915)

            // Enter fullscreen BEFORE any draw acknowledgement
            val previewBtn = requireNotNull(root.findViewWithTag<Button>("card-preview:${done.id}"))
            assertTrue(previewBtn.performClick())
            layout(a, 412, 915)
            assertTrue(a.uiState.fullscreen)

            // Dispatch onDraw while fullscreen covers list -> MUST NOT mark read!
            val rv = a.findViewById<RecyclerView>(R.id.export_queue_scroll)
            rv.viewTreeObserver.dispatchOnDraw()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertFalse("List behind fullscreen must not acknowledge read", q.store.get(done.id)!!.completionViewed)

            // Exit fullscreen and draw list -> now marks read!
            requireNotNull(root.findViewWithTag<View>("preview-close")).performClick()
            layout(a, 412, 915)
            rv.viewTreeObserver.dispatchOnDraw()
            repeat(200) {
                shadowOf(Looper.getMainLooper()).idle()
                if (q.store.get(done.id)!!.completionViewed) return@repeat
                Thread.sleep(5)
            }
            assertTrue("Visible list after closing fullscreen must mark read", q.store.get(done.id)!!.completionViewed)
        }
    }

    @Test
    fun f15_resizeAndConfigChangePreservesSamePreviewPaneInstanceAndSelection() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            a.previewSequenceEnabled = false
            val q = ExportQueue.get(a)
            val job = singleCompleted(400L)
            q.store.update(job)
            repeat(200) {
                shadowOf(Looper.getMainLooper()).idle()
                if (a.queueAdapter.itemCount > 0) return@repeat
                Thread.sleep(5)
            }
            render(a, listOf(job))
            layout(a, 412, 915)

            val initialPane = a.previewPane
            val initialParent = initialPane.parent
            assertNotNull(initialParent)

            // Enter fullscreen on phone
            requireNotNull(a.window.decorView.findViewWithTag<Button>("card-preview:${job.id}")).performClick()
            layout(a, 412, 915)
            assertSame("Preview pane must never detach on fullscreen toggle", initialPane, a.previewPane)
            assertSame(initialParent, a.previewPane.parent)

            // Unfold to 1180dp landscape tablet via configuration change
            controller.configurationChange(
                Configuration(a.resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                    screenWidthDp = 1180
                    screenHeightDp = 820
                },
            )
            layout(a, 1180, 820)
            assertSame("Preview pane must survive config change in same parent", initialPane, a.previewPane)
            assertSame(initialParent, a.previewPane.parent)
            assertEquals(job.id, a.uiState.selectedJobId)
        }
    }

    @Test
    fun f11_exportDialogEffectSwitchInvalidatesStaleEstimatesAndDiscardsDraftOnCancel() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
                val a = controller.get()
                val firstEstimate = CompletableDeferred<List<EffectExportOption>>()
                val secondEstimate = CompletableDeferred<List<EffectExportOption>>()
                val calls = mutableListOf<EffectKind>()

                val deferred = async {
                    a.chooseEffectExport(
                        live = false,
                        initialKind = EffectKind.LIGHT_TABLE,
                        targetTitle = "Kodak Portra 400",
                        targetSubtitle = "第 7 张 · 仅导出当前照片",
                        preview = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) },
                        allowEffectSwitch = true,
                        onPrepareKind = { true },
                        estimate = { kind ->
                            calls += kind
                            if (kind == EffectKind.LIGHT_TABLE) firstEstimate.await() else secondEstimate.await()
                        },
                    )
                }
                testScheduler.runCurrent()
                shadowOf(Looper.getMainLooper()).idle()

                val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
                val start = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                assertFalse("Start must be disabled while estimating", start.isEnabled)

                val body = requireNotNull(dialog.window).decorView
                assertEquals("第 7 张 · 仅导出当前照片", body.findViewWithTag<TextView>("export-sheet-target-subtitle").text.toString())

                // Switch from LIGHT_TABLE to OPTICAL_LEAK BEFORE firstEstimate completes
                body.findViewWithTag<Button>("export-sheet-effect-finder").performClick()
                testScheduler.runCurrent()
                shadowOf(Looper.getMainLooper()).idle()

                // Late completion of firstEstimate MUST NOT re-enable Start or populate stale sizes!
                firstEstimate.complete(listOf(EffectExportOption(EffectExportQuality.ORIGINAL, EffectExportSize(1000, 1000))))
                testScheduler.runCurrent()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse("Stale LIGHT_TABLE estimate must not enable Start after switching to OPTICAL_LEAK", start.isEnabled)

                // Complete secondEstimate -> enables Start for OPTICAL_LEAK
                secondEstimate.complete(listOf(EffectExportOption(EffectExportQuality.P1920, EffectExportSize(1920, 1440))))
                repeat(200) {
                    testScheduler.runCurrent()
                    shadowOf(Looper.getMainLooper()).idle()
                    if (start.isEnabled) return@repeat
                    Thread.sleep(5)
                }
                assertTrue("Fresh OPTICAL_LEAK estimate must enable Start", start.isEnabled)

                // Cancel -> returns null (draft never committed!)
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                testScheduler.runCurrent()
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(deferred.await())
                assertEquals(listOf(EffectKind.LIGHT_TABLE, EffectKind.OPTICAL_LEAK), calls)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun f16_multiWidthsAndFourLocalesRenderWithoutForbiddenCopyOrZeroTouchTargets() {
        val widths = listOf(320 to 640, 360 to 780, 412 to 915, 644 to 800, 768 to 920, 1180 to 820, 740 to 480)
        val forbidden = setOf("原图参考", "负片示意", "导出成片", "暂无预览", "恢复示例")
        for (lang in listOf("zh", "en", "ja", "ko")) {
            L10n.choose(RuntimeEnvironment.getApplication(), lang)
            for ((w, h) in widths) {
                RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-mdpi")
                Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
                    val a = controller.get()
                    val jobs = listOf(singleCompleted(100L), singleCompleted(200L))
                    render(a, jobs)
                    val root = layout(a, w, h)
                    val allViews = views(root)
                    assertFalse(
                        "Forbidden legacy/demo copy found in $lang ${w}x$h",
                        allViews.filterIsInstance<TextView>().any { it.text.toString() in forbidden },
                    )
                    for (btn in allViews.filterIsInstance<Button>().filter { it.isShown && it.width > 0 && it.height > 0 }) {
                        assertTrue(
                            "Button ${btn.tag}/${btn.text} too small in $lang ${w}x$h: ${btn.width}x${btn.height}",
                            btn.width >= 48 && btn.height >= 48,
                        )
                    }
                    for (ib in allViews.filterIsInstance<android.widget.ImageButton>().filter {
                        it.isShown && it.width > 0 && it.height > 0 && !(it.tag?.toString()?.startsWith("batch-cell-live:") ?: false)
                    }) {
                        assertTrue(
                            "ImageButton ${ib.tag} too small in $lang ${w}x$h: ${ib.width}x${ib.height}",
                            ib.width >= 48 && ib.height >= 48,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun reviewRegression_readOnlyAckUpdatesAttachedHoldersWithoutReload() {
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            a.previewSequenceEnabled = false
            val done = singleCompleted(500L)
            render(a, listOf(done))
            layout(a, 412, 915)
            val rv = a.findViewById<RecyclerView>(R.id.export_queue_scroll)
            val viewport = android.graphics.Rect(0, 0, 2000, 2000)

            assertEquals(1, a.queueAdapter.collectVisibleCompletions(viewport, 1).size)
            val fullBindsBefore = a.metrics.fullBinds.get()

            // Simulate read-only completionViewed flip from store
            render(a, listOf(done.copy(completionViewed = true)))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(
                "Attached holders must reflect completionViewed=true so completionDrawObserver stops re-marking",
                a.queueAdapter.collectVisibleCompletions(viewport, 1).isEmpty(),
            )
            assertEquals("Read-only ack must not trigger full rebinds", fullBindsBefore, a.metrics.fullBinds.get())
        }
    }

    @Test
    fun reviewRegression_staticDecodeIsIdempotentAcrossProgressTicks() {
        RuntimeEnvironment.setQualifiers("w1180dp-h820dp-mdpi")
        Robolectric.buildActivity(ExportQueueActivity::class.java).setup().use { controller ->
            val a = controller.get()
            a.previewSequenceEnabled = false
            val dir = java.io.File(a.filesDir, "static-idempotency-test").apply { mkdirs() }
            val imgFile = java.io.File(dir, "final-preview.jpg")
            Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.DKGRAY)
                imgFile.outputStream().use { compress(Bitmap.CompressFormat.JPEG, 90, it) }
                recycle()
            }
            val done = singleCompleted(600L)
            var running = ExportJob(
                id = ExportJobStore.newId(),
                createdAt = 650L,
                parameters = EditorState(),
                width = 4000,
                height = 3000,
                format = ExportFormat.JPEG,
                quality = 95,
                state = ExportJobState.RUNNING,
                progress = dev.filmroom.engine.ExportDisplayProgress(3, 10, 100),
            )
            val decodeCount = java.util.concurrent.atomic.AtomicInteger(0)
            a.savedThumbnailDecoder = {
                decodeCount.incrementAndGet()
                Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) }
            }

            render(a, listOf(done, running))
            layout(a, 1180, 820)
            // Explicitly select the completed photo in right pane
            val root = a.window.decorView
            requireNotNull(root.findViewWithTag<Button>("card-preview:${done.id}")).performClick()
            layout(a, 1180, 820)
            repeat(100) {
                shadowOf(Looper.getMainLooper()).idle()
                if (decodeCount.get() >= 1) return@repeat
                Thread.sleep(5)
            }
            val decodesAfterFirst = decodeCount.get()
            assertTrue("Expected initial static decode", decodesAfterFirst >= 1)

            // Simulate 8 rapid progress ticks on the other running job
            for (pct in 20..90 step 10) {
                running = running.copy(progress = dev.filmroom.engine.ExportDisplayProgress(3, pct.toLong(), 100))
                render(a, listOf(done, running))
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(
                "Progress ticks on another job must never cancel/restart STATIC decode for unchanged selected photo",
                decodesAfterFirst,
                decodeCount.get(),
            )
        }
    }

    @Test
    fun reviewRegression_quickFinishedThumbNeverReturnsRunningOriginal() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val dir = java.io.File(app.cacheDir, "quick-thumb-test-${System.nanoTime()}").apply { mkdirs() }
        val orig = java.io.File(dir, "original-preview.jpg")
        Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
            orig.outputStream().use { compress(Bitmap.CompressFormat.JPEG, 90, it) }
            recycle()
        }
        val running = ExportJob(
            id = ExportJobStore.newId(),
            createdAt = 700L,
            parameters = EditorState(),
            width = 1000,
            height = 1000,
            format = ExportFormat.JPEG,
            quality = 90,
            state = ExportJobState.RUNNING,
            progress = dev.filmroom.engine.ExportDisplayProgress(2, 30, 100),
        )
        val loader = ExportListImageLoader(
            context = app,
            scope = this,
            directoryForJob = { dir },
            fileDecoder = { Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) } },
            savedDecoder = { Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) } },
            metrics = ExportV3Metrics(),
        )
        val loadedRunning = CompletableDeferred<Bitmap?>()
        loader.loadThumbnail(running, isCurrent = { true }) { loadedRunning.complete(it) }
        assertNotNull("Running job thumbnail should decode and cache", loadedRunning.await())

        val completed = running.copy(
            state = ExportJobState.COMPLETED,
            mediaUri = "content://media/external/images/media/700",
        )
        assertNull(
            "findQuickFinishedThumb must never return a RUNNING original-preview bitmap for a COMPLETED job",
            loader.findQuickFinishedThumb(completed),
        )
        loader.clearAll()
        dir.deleteRecursively()
    }
}
