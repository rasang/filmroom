package dev.filmroom

import dev.filmroom.lifecycle.StartupRecoveryGate
import dev.filmroom.engine.ExportDisplayProgress
import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.filmroom.engine.FilmEngine
import dev.filmroom.engine.EngineException
import dev.filmroom.io.*
import dev.filmroom.model.*
import dev.filmroom.diagnostics.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import java.io.File

data class EditorUiState(
    val startupReady:Boolean=true, val recoveryFailed:Boolean=false, val restoreRetryAvailable:Boolean=false,
    val photo: PhotoSource?=null, val original: Bitmap?=null, val rendered: Bitmap?=null,
    val parameters: EditorState=EditorState(), val renderedParameters: EditorState?=null,
    val renderedDiagnosticContext:PreviewDiagnosticContext?=null,
    val compositionEditing:Boolean=false, val presentation:dev.filmroom.border.BorderSnapshot?=null,
    val compositionSource:Bitmap?=null, val interactiveBorder:Bitmap?=null,
    val cropPresentation:dev.filmroom.crop.CropSnapshot?=null,
    val imprintPlan:dev.filmroom.imprint.ImprintPlan?=null,
    val busy: String?=null, val busyUi:dev.filmroom.i18n.UiMessage?=null, val updating: Boolean=false, val previewRefining:Boolean=false, val message: String?=null, val messageUi:dev.filmroom.i18n.UiMessage?=null, val messageIsDiagnostic:Boolean=false,
    val messageAttempt:Long=0,
    val legacyBorderRetiredNotice:Boolean=false,
    val engineUnavailable: String?=null, val compare: Boolean=false,
    val importFailure:dev.filmroom.i18n.UiMessage?=null,
    val importAttempt:Long=0,
    val canUndo: Boolean=false, val canRedo: Boolean=false,
    val exporting:Boolean=false, val cancelling:Boolean=false, val exportSpaceNote:String?=null,
    val exportProgress:ExportDisplayProgress?=null,
    internal val borderDrafts: BorderDrafts = BorderDrafts(),
    internal val batchRevision: Long = 0,
    internal val thumbnailRevision: Long = 0,
    internal val batchIntake: Boolean = false,
    internal val batchThumbnail: Bitmap? = null,
) {
    internal val disabledBorder get() = borderDrafts.disabled
    internal fun draftsFor(next: EditorState) =
        borderDrafts.transition(parameters.activeIndependentBorder, next.independentBorder)

    val engineUnavailableDisplay:String? get()=engineUnavailable?.let{dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0a9765e80ef5)}
    val messageDisplay:String? get()=if(message==null)null else messageUi?.render() ?: if(messageIsDiagnostic)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.queue_original_details)+"\n"+message else message
    val busyDisplay:String? get()=if(busy==null)null else busyUi?.render() ?: busy
    val editable get()=startupReady && photo!=null && engineUnavailable==null && busy==null
    // A plain editor frame already has the crop. Decorations must be stripped by
    // using the uncropped composition source, then applying the picker's crop once.
    internal val pickerFrameCropped get() = !parameters.filmBorder &&
        parameters.activeIndependentBorder == null && !parameters.imprint.dateEnabled
    val canExport get()=!compositionEditing && editable && !updating && rendered!=null && renderedParameters==parameters &&
        (photo?.rawProfileCorrections==null || photo.rawProfileCorrections==parameters.profileCorrections)
}

class EditorViewModel(application: Application): AndroidViewModel(application) {
    companion object {
        const val ENGINE_EDGE=dev.filmroom.engine.NativeMemoryPolicy.DETAIL_PREVIEW_EDGE
        internal const val SCIENCE_DEBOUNCE_MS=64L
        // Only an overlapping MOVE in this gesture can pay for the next
        // deadline. Its latest value still owns the diagnostic input time.
        internal fun moveDelay(firstMoveAt:Long,now:Long)=
            SCIENCE_DEBOUNCE_MS-(now-firstMoveAt).coerceIn(0L,SCIENCE_DEBOUNCE_MS)
        internal const val REFINEMENT_SETTLE_MS=50L
        private const val STOCK_LEAD_MS=24L
        private const val SLIDER_LEAD_MS=16L
    }
    // Enabled only in this isolated integration candidate; not merged or published.
    internal var localDetailEnabled=true
    internal var detailInvalidator:(()->Unit)?=null
    internal var detailProviderFactory:()->dev.filmroom.roi.EditorDetailProvider = {
        dev.filmroom.roi.RealEditorDetailProvider(dev.filmroom.engine.OwnedDetailProvider(application))
    }
    internal var borderMemorySnapshot:()->dev.filmroom.engine.NativeMemorySnapshot={dev.filmroom.engine.NativeWorkReservations.snapshot(application)}
    private val repository=PhotoRepository(application).also {
        dev.filmroom.border.BorderCatalog.initialize(application.assets){dev.filmroom.engine.NativeWorkReservations.snapshot(application)}
    }
    val availableExportFormats get()=repository.availableExportFormats
    private val engine=FilmEngine(application)
    internal fun createZoomEngine()=engine.zoomPeer()
    private val preferences=application.getSharedPreferences("local-session",0)
    private val sessionWriter=BatchSessionStore.Writer()
    private var reopeningGroup = false
    internal val filmGuide = FilmGuide(application)
    private var history=EditHistory()
    private val recoveryGate=(application as? FilmroomApplication)?.recoveryGate
    private val mutable=MutableStateFlow(EditorUiState(engineUnavailable=engine.unavailable,startupReady=recoveryGate==null,busyUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_3d05fc7cf7e4),busy=if(recoveryGate!=null)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3d05fc7cf7e4)else null))
    val state=mutable.asStateFlow()
    private val mutableBatchNotice = MutableSharedFlow<String>(extraBufferCapacity = 2)
    internal val batchNotice = mutableBatchNotice.asSharedFlow()
    private val mutableExportQueued = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    internal val exportQueued = mutableExportQueued.asSharedFlow()
    private var renderJob: Job?=null
    private var operationJob: Job?=null
    private var generation=0L
    private data class RefinementTarget(
        val photo:PhotoSource?,val science:String,val sliderReleasedAt:Long?=null,val filmQuickStartedAt:Long?=null,val slider:SliderGesture?=null
    )
    private var pendingRefinement:RefinementTarget?=null
    // Only successive uncommitted slider edits share this identity. A detached
    // control may never receive UP, so a new DOWN also ends the prior gesture.
    internal class ParameterDrag internal constructor(internal var edited:Boolean) {
        internal val slider=SliderGesture()
    }
    private var parameterDrag:ParameterDrag?=null
    // Carry only the need to commit an interrupted edit, never its sample identity.
    internal fun beginParameterDrag()=ParameterDrag(parameterDrag?.edited==true).also{stopSwitch();parameterDrag=it}
    internal fun moveParameterDrag(drag:ParameterDrag,next:EditorState) {
        if(parameterDrag===drag)parameters(next,commit=false)
    }
    internal fun finishParameterDrag(drag:ParameterDrag,touchUp:Boolean) {
        if(parameterDrag!==drag)return
        if(!drag.edited){parameterDrag=null;return}
        // A parent can intercept the gesture. Commit its last edit with the
        // ordinary deadlines, without attributing a release-to-draw sample.
        if(!touchUp){parameters(mutable.value.parameters,commit=true);return}
        // SeekBar already sent the final value. A tap must not quantize the
        // selected recipe to the nearest slider tick.
        val releasedAt=android.os.SystemClock.elapsedRealtime()
        val state=mutable.value
        if(!state.editable){parameterDrag=null;return}
        val waiting=previewDelay
        pendingRefinement=RefinementTarget(state.photo,previewScience(state.parameters),releasedAt,slider=drag.slider)
        if(state.renderedParameters==state.parameters && state.rendered?.isRecycled==false)
            state.renderedDiagnosticContext?.timing?.releaseBound(releasedAt,drag.slider)
        parameters(state.parameters,commit=true)
        // Wake the previous deadline only after committing the latest value.
        // Work already inside the engine still drains in the usual order.
        waiting?.complete(Unit)
    }
    private val exportRenderingActive get()=dev.filmroom.engine.ExportWorkAdmissions.active.value
    internal var cancelPreviewEngine:()->Unit = { engine.cancel() }
    internal fun trimRefinedCache()=engine.trimRefinedCache()
    private val idlePrewarmer=dev.filmroom.engine.IdlePreviewPrewarmer(application,viewModelScope,
        prepare={parameters,allowed->
            // Reuse an installation already needed by this import. The waiter
            // owns no mutex or lease and is cancelled at foreground handoff.
            preparingAssets?.join()
            engine.prewarmFront(parameters,allowed)
        },cancelNative=engine::cancelPrewarm,
        interactiveIdle={renderJob?.isActive!=true && !mutable.value.exporting && !mutable.value.updating && !mutable.value.previewRefining})
    private var previewForeground=true
    private var preparingAssets:Job?=null
    private fun beginImportPreparation(parameters:EditorState) {
        idlePrewarmer.begin(parameters)
        if(preparingAssets?.isActive==true || !previewForeground)return
        // The first render needs the same verified snapshot. Do not cancel
        // the shared installation at decode completion and start it over.
        preparingAssets=viewModelScope.launch(Dispatchers.IO) {
            val app=getApplication<Application>()
            if(!dev.filmroom.engine.backgroundPreviewAllowed(app) ||
                dev.filmroom.engine.ExportWorkAdmissions.prewarmBlocked)return@launch
            try {
                dev.filmroom.engine.NativeWorkReservations.retainWithHeadroom(
                    32L*1024*1024,dev.filmroom.engine.NativeWorkReservations.snapshot(app),
                    dev.filmroom.engine.NativeWorkReservations.quickAdmissionBytes()).use {
                    engine.prepareHandleIfIdle(dev.filmroom.engine.VersionedEngineAssets.prepare(app))
                }
            } catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){ /* Normal rendering verifies again and reports a persistent failure. */ }
            catch(_:OutOfMemoryError){ /* Optional prewarm has released its reservation. */ }
            catch(_:LinkageError){ /* Native assets might be unavailable on this device. */ }
        }
    }
    internal fun pickerCandidate(parameters:EditorState?) {
        idlePrewarmer.candidate(parameters?.takeIf{previewForeground && filmPickerExpanded &&
            mutable.value.editable && mutable.value.photo!=null && !mutable.value.exporting &&
            it.filmStock!="none" && it.filmStock!=mutable.value.parameters.filmStock})
    }
    // Activity visibility and Live ownership change independently of the sheet.
    // Neither is allowed to restart REFINED while the picker covers the editor.
    internal var filmPickerExpanded = false
        set(value) {
            if (field == value) return
            field = value
            if(!value)idlePrewarmer.candidate(null)
            updateRefinementVisibility()
        }
    private val canRefinePreview get() = previewForeground && !filmPickerExpanded
    // A picker click commits the stock before the fold animation starts.
    // Its QUICK may run under the fold. REFINED still requires canRefinePreview.
    private fun canLeadQuick(stockChange:Boolean)=previewForeground && (stockChange || !filmPickerExpanded) &&
        !mutable.value.exporting && !exportRenderingActive
    /** Speculative idle work is separate from the visible preview's refinement. */
    fun setPrewarmForeground(foreground:Boolean) { idlePrewarmer.setForeground(foreground) }
    /** Both the ordinary photo and the Live cover consume whole-photo REFINED frames. */
    fun setPreviewForeground(foreground:Boolean) {
        if (previewForeground == foreground) return
        previewForeground=foreground
        updateRefinementVisibility()
    }
    private fun updateRefinementVisibility() {
        if(!canRefinePreview && activeRefinementRequest!=null && renderJob?.isActive==true){
            // Optional whole-photo refinement yields when invisible. QUICK may
            // finish, and durable export/detail own separate handles/lifecycles.
            cancelPreviewEngine();renderJob?.cancel()
        } else if(canRefinePreview)resumeDeferredRefinement()
    }
    private var diagnosticPhoto:java.lang.ref.WeakReference<PhotoSource>?=null
    private var diagnosticSourceToken=0L
    private var processedDiagnosticContext:PreviewDiagnosticContext?=null
    internal var previewAdoptionSink:(PreviewAdoptionRecord)->Unit = { PreviewAdoptionDiagnostics.record(it) }
    /** Called only after PhotoView.bitmap has actually been assigned; not proof of display scanout. */
    internal fun previewBound(context:PreviewDiagnosticContext){
        runCatching{previewAdoptionSink(PreviewAdoptionRecord(context,PreviewDisposition.BOUND,false))}
    }
    private var intakeCancellation:PendingExportCancellation?=null
    private val entries = linkedMapOf<String, BatchEntry>()
    internal var exportDraft: dev.filmroom.ui.BatchExportDraft? = null
    private val timeline = BatchTimeline()
    internal var stripExpanded = false
    internal var toolsCollapsed = false
    private val sessionApplication get() = getApplication<Application>() as? FilmroomApplication

    private fun checkProtectionAfterSave(startGeneration: Long?) {
        val app = sessionApplication ?: return
        if (app.protectionGeneration != startGeneration) app.reconcileSessionProtection()
    }

    private suspend fun restoreSession() {
        val protectionGeneration = sessionApplication?.protectionGeneration
        val application=getApplication<Application>()
        // Use one snapshot: reopening can suspend while another editor saves a photo.
        val enabled = EditorPreferences(application).restoreLastPhoto
        val session = if (enabled) preferences.all else emptyMap<String,Any>()
        val trace = SessionRecoveryTrace(enabled, preferences.contains("source"))
        val key = session["source"] as? String
        operationJob=currentCoroutineContext()[Job]
        mutable.value=mutable.value.copy(startupReady=true,restoreRetryAvailable=false,busyUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_b3622bcacaaf),busy=if(key!=null)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b3622bcacaaf)else null)
        if (key == null) {
            trace.result = if (enabled) SessionRecoveryInfo.Result.EMPTY else SessionRecoveryInfo.Result.DISABLED
            try { trace.begin() } finally { trace.end() }
        } else {
            val restoreLabel=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b3622bcacaaf)
            mutable.value=mutable.value.copy(busyUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_b3622bcacaaf),busy=restoreLabel)
            val before = mutable.value
            var allUnavailable = false
            var opening: BatchSessionStore.Snapshot? = null
            val verified = mutableMapOf<String, String>()
            val regenerated = mutableListOf<PhotoSource>()
            fun pending(item: BatchSessionStore.Photo): BatchSessionStore.Photo {
                val sha = verified[item.source.id] ?: return item
                return item.copy(source = item.source.copy(sha = sha))
            }
            try {
                trace.begin()
                currentCoroutineContext().ensureActive()
                val defaultName = dev.filmroom.i18n.L10n.text(R.string.text_7b50017ae47e)
                val snapshot = withContext(Dispatchers.Default) {
                    BatchSessionStore.Snapshot(session, key, defaultName)
                }
                opening = snapshot
                val photos = snapshot.photos
                val ordered = photos.sortedBy { it.source.id != key }
                val restored = linkedMapOf<String,BatchEntry>()
                var firstError: Exception? = null
                var retryable: Exception? = null
                val deferred = mutableListOf<BatchSessionStore.Photo>()
                reopeningGroup = true
                for (item in ordered) {
                    currentCoroutineContext().ensureActive()
                    val selected = restored.isEmpty()
                    if(selected)beginImportPreparation(item.parameters)
                    val source = item.source
                    val loaded = try {
                        // Only the selected image needs a display-sized decode. Other
                        // inputs are opened one at a time with the import thumbnail limit.
                        idlePrewarmer.selectedDecode {
                            repository.reopenSession(snapshot, item, if (selected) ENGINE_EDGE else 152,
                                verified = { verified[source.id] = it }, observe = trace::observe)
                        }
                    } catch (c: CancellationException) { throw c }
                    catch (failure: Exception) {
                        trace.failure(failure)
                        if (firstError == null) firstError = failure
                        if (snapshot.authorizes(item)) {
                            retryable = failure
                            deferred.add(pending(item))
                        }
                        continue
                    }
                    if (loaded.source.rawCacheKey != source.raw) regenerated += loaded.source
                    val edits = EditHistory(item.parameters,item.drafts)
                    val thumb = if (!selected) loaded.preview else if (photos.size > 1) batchThumbnail(loaded.preview) else null
                    restored[source.id] = BatchEntry(loaded.source, edits, thumb, item.baseline)
                    if (selected) {
                        idlePrewarmer.end()
                        history=edits
                        mutable.value=mutable.value.copy(photo=loaded.source,original=loaded.preview,
                            parameters=edits.current,borderDrafts=item.drafts,messageUi=null,
                            messageIsDiagnostic=false,message=null,legacyBorderRetiredNotice=item.retired)
                        // Render the active photo immediately. Keep mutations blocked until
                        // the full ordered list is available, so exports never see half a group.
                        renderLoadedPhoto()
                    }
                }
                currentCoroutineContext().ensureActive()
                if (preferences.all != session) {
                    throw CancellationException("Newer editor session")
                }
                sessionWriter.defer(deferred, photos)
                if (restored.isEmpty()) {
                    allUnavailable = true
                    throw (retryable ?: firstError ?: IllegalStateException())
                }
                for (item in photos) restored[item.source.id]?.let { entries[it.id] = it }
                reopeningGroup = false
                filmGuide.startOnce()
                mutable.value=mutable.value.copy(busyUi=null,busy=null,batchRevision=mutable.value.batchRevision+1)
                scheduleThumbnail()
                // Persist replacement spools with the same row's edits. A failed sibling
                // remains in the manifest, including when it used to be the active row.
                saveSession()
                checkProtectionAfterSave(protectionGeneration)
                trace.retryable = deferred.isNotEmpty()
                trace.result = if (trace.retryable) SessionRecoveryInfo.Result.PARTIAL else SessionRecoveryInfo.Result.RESTORED
                if (restored.size < photos.size) mutableBatchNotice.tryEmit(
                    dev.filmroom.i18n.L10n.text(R.string.batch_restore_result,restored.size,photos.size))
            } catch(c: CancellationException) {
                trace.result = SessionRecoveryInfo.Result.CANCELLED
                // Cancelling before the first row (or halfway through the group)
                // cannot let the next unrelated import replace the original manifest.
                if (!previewSchedulerClosed && entries.isEmpty() && preferences.all == session) {
                    val snapshot = opening ?: withContext(NonCancellable + Dispatchers.Default) {
                        BatchSessionStore.Snapshot(session, key, "")
                    }
                    if (!previewSchedulerClosed && preferences.all == session) {
                        val rows = snapshot.photos.filter(snapshot::authorizes).map(::pending)
                        sessionWriter.defer(rows, rows)
                        trace.retryable = rows.isNotEmpty()
                    }
                }
                if (reopeningGroup && !previewSchedulerClosed) {
                    generation++
                    renderJob?.cancel()
                    pendingScientificRender=null
                    pendingRefinement=null
                    clearProcessedCache()
                }
                // No preference references a fresh spool from an uncommitted
                // restore. A borrowed old spool and the original remain untouched.
                if (reopeningGroup && regenerated.isNotEmpty()) withContext(NonCancellable) {
                    renderJob?.join()
                    withContext(Dispatchers.IO) {
                        for (photo in regenerated) runCatching { photo.discardVariantSpoolWhenUnused() }
                    }
                }
                if (reopeningGroup && !previewSchedulerClosed) mutable.value=before.copy(busyUi=null,busy=null,updating=false)
                throw c
            }
            catch(e: Exception) {
                if (entries.isNotEmpty()) return
                if (mutable.value.photo !== before.photo) {
                    generation++
                    renderJob?.cancel()
                    pendingScientificRender=null
                    pendingRefinement=null
                    clearProcessedCache()
                    mutable.value=before.copy(updating=false)
                }
                if (preferences.all != session) return
                val retryable = allUnavailable && sessionWriter.hasDeferred
                trace.retryable = retryable
                if (allUnavailable && !retryable) RawRestoreSession.retainAfterFailure(preferences, e)
                val message=if(retryable)dev.filmroom.R.string.raw_restore_retry_message else dev.filmroom.R.string.text_063189730acc
                mutable.value=mutable.value.copy(restoreRetryAvailable=retryable,busyUi=null,busy=null,
                    importFailure=if(retryable)null else dev.filmroom.i18n.UiMessage.of(message),
                    messageUi=dev.filmroom.i18n.UiMessage.of(message),message=dev.filmroom.i18n.L10n.text(message))
            }
            finally {
                reopeningGroup = false
                idlePrewarmer.end()
                if (mutable.value.busy == restoreLabel) mutable.value = mutable.value.copy(busyUi = null, busy = null)
                if (trace.result == SessionRecoveryInfo.Result.CANCELLED ||
                    trace.result == SessionRecoveryInfo.Result.FAILED) checkProtectionAfterSave(protectionGeneration)
                trace.end()
            }
        }
    }
    fun retryRestore() {
        if(!mutable.value.restoreRetryAvailable || mutable.value.busy!=null)return
        mutable.value=mutable.value.copy(restoreRetryAvailable=false)
        operationJob=viewModelScope.launch { restoreSession() }
    }
    fun postponeRestore() {
        if(!mutable.value.restoreRetryAvailable)return
        mutable.value=mutable.value.copy(restoreRetryAvailable=false,messageUi=null,message=null)
    }
    fun retryRecovery(){if(mutable.value.recoveryFailed)recoveryGate?.retry()}
    fun dismissImportFailure(){mutable.value=mutable.value.copy(importFailure=null)}
    internal fun keepsBatchPhoto(key: String?) = key != null && entries.size > 1 && key in entries
    internal val currentPhotoId: String get() = mutable.value.photo?.cacheKey.orEmpty()
    internal val batchPhotos: List<BatchPhoto> get() {
        if (entries.isEmpty()) return emptyList()
        return entries.values.map { it.snapshot() }
    }
    private fun entryHistory(id: String) = entries[id]?.history
    private fun changedBatch() {
        val state = mutable.value
        mutable.value = state.copy(batchRevision = state.batchRevision + 1,
            canUndo = timeline.canUndo, canRedo = timeline.canRedo)
        saveSession()
    }

    internal fun applyBatchSync(changes: Map<String, EditorState>, sourceId: String = currentPhotoId) {
        if (sourceId !in entries) return
        val state = mutable.value
        if (!state.editable || state.compositionEditing || trialActive) return
        stopSwitch()
        val ids = mutableSetOf<String>()
        for ((id, params) in changes) {
            if (id == sourceId) continue
            val target = entries[id]?.history ?: continue
            if (params == target.current) continue
            target.update(params)
            ids += id
        }
        if (ids.isEmpty()) {
            mutableBatchNotice.tryEmit(dev.filmroom.i18n.L10n.text(R.string.batch_already_same))
            return
        }
        mutableBatchNotice.tryEmit(dev.filmroom.i18n.L10n.text(R.string.batch_synced, ids.size))
        timeline.commit(ids, ::entryHistory)
        if (currentPhotoId in ids) applyHistory() else changedBatch()
    }

    private fun moveBatchHistory(forward: Boolean) {
        stopSwitch()
        if (!mutable.value.editable) return
        if (mutable.value.compositionEditing) { cancelComposition(); return }
        if (entries.isEmpty()) {
            if (forward) history.redo() else history.undo()
            applyHistory()
            return
        }
        val changed = timeline.move(forward, ::entryHistory)
        if (currentPhotoId in changed) applyHistory() else if (changed.isNotEmpty()) changedBatch()
    }

    private fun forgetEntries(ids: Set<String>): List<PhotoSource> {
        if (ids.isEmpty()) return emptyList()
        timeline.forget(ids)
        val removed = ids.mapNotNull { entries.remove(it)?.source }
        if (entries.size <= 1) stripExpanded = false
        return removed
    }

    private fun releaseRemoved(removed: List<PhotoSource>) {
        if (removed.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            engine.forgetRefinedInputs(removed)
            // Wait for the pending session preference write before unlinking the previous
            // source. An interrupted removal may leave an orphan but never a broken restore.
            if (preferences.edit().commit()) {
                for (source in removed) runCatching { repository.discard(source) }
            }
        }
    }

    internal fun removeBatchPhoto(id: String) = removeBatchPhotos(setOf(id))

    internal fun removeBatchPhotos(ids: Set<String>) {
        if (!mutable.value.editable || mutable.value.compositionEditing || trialActive) return
        val selected = entries.keys.intersect(ids)
        if (selected.isEmpty() || selected.size >= entries.size) return
        if (currentPhotoId in selected) {
            // Do not unlink the current input until its replacement has decoded.
            switchPhoto(entries.keys.first { it !in selected }, selected)
        } else {
            stopSwitch()
            val removed = forgetEntries(selected)
            changedBatch()
            releaseRemoved(removed)
        }
    }

    private var switchJob: Job? = null
    private var selectionEpoch = 0L
    private var pendingPhotoId: String? = null
    // Navigation uses the most recent request; menus and edits always use the visible photo.
    internal val navigationPhotoId get() = pendingPhotoId ?: currentPhotoId
    internal fun settleBatchSelection() {
        stopSwitch()
        parameterDrag?.let { finishParameterDrag(it, false) }
    }
    private fun stopSwitch() {
        selectionEpoch++
        pendingPhotoId = null
        switchJob?.cancel()
        switchJob = null
    }

    internal fun selectBatchPhoto(id: String) = switchPhoto(id, emptySet())

    private fun switchPhoto(id: String, removing: Set<String>) {
        val state = mutable.value
        if (!state.editable || state.compositionEditing || trialActive) return
        val target = entries[id] ?: return
        settleBatchSelection()
        if (id == currentPhotoId) return
        val epoch = selectionEpoch
        pendingPhotoId = id
        switchJob = viewModelScope.launch {
            var next: Bitmap? = null
            var interrupted = false
            try {
                val source = target.source
                next = source.retainDetailSource().use { repository.decode(source, ENGINE_EDGE) }
                ensureActive()
                if (epoch != selectionEpoch || entries[id] !== target || !mutable.value.editable ||
                    mutable.value.compositionEditing || trialActive) return@launch
                detailInvalidator?.invoke()
                generation++
                pendingScientificRender = null
                pendingRefinement = null
                interrupted = true
                cancelPreviewEngine()
                renderJob?.cancelAndJoin()
                ensureActive()
                if (epoch != selectionEpoch || !mutable.value.editable || mutable.value.compositionEditing ||
                    trialActive) return@launch
                parkCurrent()
                clearProcessedCache()
                // Keep bounded whole-photo source leases across A → B → A.
                engine.trimRefinedStagesForExport()
                parameterDrag = null
                compositionGestureActive = false
                compositionBaseline = null
                history = target.history
                val removed = forgetEntries(removing)
                mutable.value = EditorUiState(photo = source, original = next, parameters = history.current,
                    borderDrafts = history.borderDrafts, canUndo = timeline.canUndo,
                    canRedo = timeline.canRedo, engineUnavailable = mutable.value.engineUnavailable,
                    messageAttempt = mutable.value.messageAttempt, batchRevision = mutable.value.batchRevision + 1)
                next = null
                interrupted = false
                saveSession()
                releaseRemoved(removed)
                renderLoadedPhoto()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch == selectionEpoch) {
                    val reason = (e as? PhotoException)?.uiMessage
                        ?: dev.filmroom.i18n.UiMessage.of(R.string.text_c976e3b99689)
                    mutable.value = mutable.value.copy(messageUi = reason, message = reason.render(),
                        messageAttempt = mutable.value.messageAttempt + 1)
                }
            } finally {
                if (selectionEpoch == epoch) pendingPhotoId = null
                next?.recycle()
                if (interrupted && !previewSchedulerClosed && mutable.value.editable &&
                    mutable.value.photo === state.photo && renderJob?.isActive != true) renderLoadedPhoto()
            }
        }
    }

    private var thumbnailJob: Job? = null
    private fun scheduleThumbnail() {
        if (entries.size < 2 || trialActive || parameterDrag != null) return
        val state = mutable.value
        val frame = state.rendered ?: return
        if (!state.canExport || history.current != state.parameters) return
        val entry = entries[currentPhotoId] ?: return
        thumbnailJob?.cancel()
        thumbnailJob = viewModelScope.launch {
            // Do not block first draw, spin up additional science work, or retain a
            // full frame per photo. Coalesce QUICK and refinement when close together.
            delay(48)
            val small = withContext(Dispatchers.Default) { batchThumbnail(frame) } ?: return@launch
            val current = mutable.value
            if (entries[entry.id] === entry && entry.source === state.photo &&
                current.photo === state.photo && current.rendered === frame &&
                entry.history.current == state.parameters && current.parameters == state.parameters) {
                entry.rendered(small, state.parameters)
                mutable.value = current.copy(thumbnailRevision = current.thumbnailRevision + 1)
            } else small.recycle()
        }
    }

    private fun parkCurrent() {
        val photo = mutable.value.photo ?: return
        val current = entries[photo.cacheKey] ?: return
        thumbnailJob?.cancel()
        current.source = photo
        val frame = mutable.value
        if (frame.renderedParameters == current.history.current && current.snapshot().thumbnail === current.thumbnail) {
            batchThumbnail(frame.rendered)?.let { current.rendered(it, current.history.current) }
        }
        if (current.thumbnail == null) current.thumbnail = batchThumbnail(mutable.value.original)
        runCatching { photo.parkPreview() }
    }
    fun importPhoto(uri: Uri, origin: ImportOrigin = ImportOrigin.UNKNOWN) =
        importPhotos(listOf(uri), origin)

    internal fun importPhotos(uris: List<Uri>, origin: ImportOrigin) {
        if (uris.isEmpty() || !mutable.value.startupReady || mutable.value.busy != null || trialActive) return
        stopSwitch()
        compositionGestureActive = false
        mutable.value = mutable.value.copy(restoreRetryAvailable = false)
        detailInvalidator?.invoke()
        val priorPhoto = mutable.value.photo
        val previousParameters = compositionBaseline ?: mutable.value.parameters
        val protectionGeneration = sessionApplication?.protectionGeneration
        val reset = EditorPreferences(getApplication()).resetOnImport
        val drafts = if (reset) BorderDrafts() else mutable.value.borderDrafts
        val startingParameters = if (reset) processingPreset(previousParameters).selectFilmBorder(false) else previousParameters
        val importParameters = startingParameters.forLiveSessionRestore().copy(
            imprint = startingParameters.imprint.forNewPhoto(), composition = CompositionTransform(), crop = CropSettings()
        )
        operationJob = viewModelScope.launch {
            val importing = dev.filmroom.i18n.UiMessage.of(R.string.text_1663134e88db)
            mutable.value = mutable.value.copy(importFailure = null, importAttempt = mutable.value.importAttempt+1,
                busyUi = importing, busy = importing.render(), messageUi = null, messageIsDiagnostic = false,
                message = null, compare = false, messageAttempt = mutable.value.messageAttempt + 1)
            val staged = mutableListOf<BatchEntry>()
            val pendingEdits = sessionWriter.matches().toMutableMap()
            val replacements = linkedMapOf<String,String>()
            var restoredRetiredBorder = false
            // Hold temporary picker access only. A cancelled staging pass must never
            // acquire permanent grants for inputs the editor did not adopt.
            val retainOnAdoption = mutableListOf<() -> Unit>()
            var firstPreview: Bitmap? = null
            var adopted = false
            var failure: Exception? = null
            beginImportPreparation(importParameters)
            try {
                for ((index, uri) in uris.withIndex()) {
                    ensureActive()
                    if (uris.size > 1) mutable.value = mutable.value.copy(busyUi = null,
                        busy = importing.render() + "  " + (index + 1) + " / " + uris.size)
                    var pending: LoadedPhoto? = null
                    try {
                        OperationTrace.run(Operation.IMPORT, SafeInfo(importDiagnostic = ImportDiagnosticInfo(origin))) { trace ->
                            val loaded = idlePrewarmer.selectedDecode {
                                repository.importEditor(uri, if (staged.isEmpty()) ENGINE_EDGE else 152,
                                    origin, importParameters.profileCorrections, pendingEdits) { info ->
                                    trace.mark(Stage.IMPORT_INPUT, SafeInfo(importDiagnostic = info))
                                }
                            }
                            pending = loaded
                            val source = loaded.source
                            val matched = source.sessionSha?.let(pendingEdits::get)
                            val protection = when {
                                matched != null -> SessionRecoveryInfo.Result.RESELECTED
                                source.sessionPin != null -> SessionRecoveryInfo.Result.PROTECTED
                                EditorPreferences(getApplication()).restoreLastPhoto -> SessionRecoveryInfo.Result.CACHE_ONLY
                                else -> null
                            }
                            trace.mark(Stage.DECODE_HEADER, SafeInfo(width = source.originalWidth, height = source.originalHeight,
                                sessionRecovery = protection?.let { SessionRecoveryInfo(result = it) },
                                metadataIssues = source.photoMetadata.issues, metadataPhase = MetadataIssuePhase.READ_VALIDATION,
                                captureTimeBasis = source.photoMetadata.diagnosticDateBasis))
                            val first = staged.isEmpty()
                            if (first) idlePrewarmer.end()
                            val thumb = if (!first) loaded.preview else if (entries.isEmpty() && uris.size == 1) null
                                else batchThumbnail(loaded.preview)
                            val entry = if (matched == null) BatchEntry(source, EditHistory(importParameters, drafts), thumb)
                                else BatchEntry(source, EditHistory(matched.parameters, matched.drafts), thumb, matched.baseline)
                            if (first) firstPreview = loaded.preview
                            staged.add(entry)
                            if (matched != null) {
                                pendingEdits.remove(source.sessionSha)
                                replacements[matched.source.id] = entry.id
                                if (first) restoredRetiredBorder = matched.retired
                            }
                            pending = null
                            trace.commitState()
                            retainOnAdoption.add { OriginalPhotoAccess.retainAdopted(getApplication(), uri, origin) }
                        }
                    } catch (c: CancellationException) { throw c }
                    catch (e: Exception) { failure = e }
                    finally { pending?.let { it.preview.recycle(); repository.discard(it.source) } }
                }
                ensureActive()
                val first = staged.firstOrNull() ?: throw (failure ?: IllegalStateException())
                pendingScientificRender = null
                pendingRefinement = null
                parameterDrag = null
                cancelPreviewEngine()
                renderJob?.cancelAndJoin()
                ensureActive()
                clearProcessedCache()
                engine.trimRefinedStagesForExport()
                parkCurrent()
                generation++
                compositionBaseline = null
                staged.forEach { entries[it.id] = it }
                sessionWriter.adopt(replacements)
                if (replacements.isNotEmpty()) sessionWriter.restoreOrder(entries)
                stripExpanded = false
                history = first.history
                val partial = if (staged.size == uris.size) null else
                    dev.filmroom.i18n.L10n.text(R.string.batch_import_result, staged.size, uris.size)
                mutable.value = EditorUiState(photo = first.source, original = firstPreview, parameters = history.current,
                    borderDrafts = history.borderDrafts, engineUnavailable = engine.unavailable,
                    legacyBorderRetiredNotice = restoredRetiredBorder,
                    canUndo = timeline.canUndo, canRedo = timeline.canRedo,
                    batchRevision = mutable.value.batchRevision + 1, messageAttempt = mutable.value.messageAttempt)
                adopted = true
                saveSession()
                checkProtectionAfterSave(protectionGeneration)
                filmGuide.startOnce()
                renderLoadedPhoto()
                if (partial != null) mutableBatchNotice.tryEmit(partial)
                // The input files are now private and usable. Keep later access to
                // the exact original URIs without delaying first-frame rendering.
                withContext(NonCancellable + Dispatchers.IO) {
                    // Drain the critical membership change off Main before the grant
                    // callbacks or process shutdown. Slider commits remain asynchronous.
                    preferences.edit().commit()
                    retainOnAdoption.forEach { it() }
                }
            } catch (c: CancellationException) {
                val reason = dev.filmroom.i18n.UiMessage.of(if (adopted) R.string.text_2416623f6d39 else R.string.text_d630bd89f6dd)
                mutable.value = mutable.value.copy(busyUi = null, busy = null, messageUi = reason, message = reason.render())
                throw c
            } catch (e: OutOfMemoryError) {
                val reason = dev.filmroom.i18n.UiMessage.of(R.string.text_3052d04d78c2)
                mutable.value = mutable.value.copy(busyUi = null, busy = null, importFailure = if (adopted) null else reason,
                    messageUi = reason, message = reason.render())
            } catch (e: Exception) {
                val fallback = dev.filmroom.i18n.UiMessage.of(R.string.text_c976e3b99689)
                val reason = (e as? PhotoException)?.uiMessage ?: fallback
                mutable.value = mutable.value.copy(busyUi = null, busy = null, importFailure = if (adopted) null else reason,
                    messageUi = reason, messageIsDiagnostic = false, message = (e as? PhotoException)?.message ?: fallback.render())
            } finally {
                idlePrewarmer.end()
                if (!adopted) {
                    firstPreview?.recycle()
                    for (entry in staged) { entry.thumbnail?.recycle(); repository.discard(entry.source) }
                    // Cancelling the picker also stops any unfinished first frame. Keep the
                    // previous photo editable and render its last committed parameters.
                    val prior = mutable.value
                    if (priorPhoto != null && prior.photo === priorPhoto && prior.editable &&
                        !previewSchedulerClosed && !prior.compositionEditing && renderJob?.isActive != true &&
                        (prior.rendered == null || prior.renderedParameters != prior.parameters)) {
                        renderLoadedPhoto()
                    }
                }
                resumeDeferredRefinement()
            }
        }
    }
    private var compositionBaseline:EditorState?=null
    fun beginComposition() {
        stopSwitch()
        val s=mutable.value
        if(!s.editable || s.compositionEditing)return
        // A retained old frame can still be on screen while ON/OFF presentation catches up.
        // Never route an unframed crop's arbitrary aspect into the new fixed-135 transform.
        if(s.renderedParameters?.filmBorder!=s.parameters.filmBorder ||
            s.renderedParameters?.filmBorderStage!=s.parameters.filmBorderStage ||
            s.renderedParameters?.effectiveMediumFormat!=s.parameters.effectiveMediumFormat ||
            s.renderedParameters?.effectiveMediumPortrait!=s.parameters.effectiveMediumPortrait ||
            s.renderedParameters?.independentBorder!=s.parameters.independentBorder)return
        if(if(s.parameters.filmBorder || s.parameters.activeIndependentBorder!=null)s.presentation==null else s.cropPresentation==null)return
        compositionBaseline=s.parameters
        mutable.value=s.copy(compositionEditing=true,compare=false)
    }
    fun confirmComposition() {
        if(!mutable.value.compositionEditing)return
        compositionGestureActive=false
        compositionBaseline=null
        mutable.value=mutable.value.copy(compositionEditing=false)
        parameters(mutable.value.parameters,true)
    }
    fun cancelComposition() {
        val before=compositionBaseline ?: return
        compositionGestureActive=false;compositionBaseline=null
        mutable.value=mutable.value.copy(parameters=before,compositionEditing=false,compare=false)
        schedulePresentationRender()
    }
    fun setCompositionEditing(editing:Boolean) { if(editing)beginComposition() else confirmComposition() }
    fun chooseCompositionMode(mode:CropMode) {
        val s=mutable.value;val p=s.photo ?: return
        if(!s.compositionEditing)return
        val next=if(s.parameters.filmBorder){
            val portrait=when(mode){CropMode.RATIO_3_2->false;CropMode.RATIO_2_3->true;else->return}
            val aspect=dev.filmroom.border.BorderCatalog.frameAspect(s.parameters.frameStock,portrait,s.parameters.effectiveMediumFormat)
            s.parameters.copy(mediumPortrait=s.parameters.effectiveMediumFormat!=null && portrait,composition=s.parameters.composition.copy(targetAspect=aspect).clamped(p.originalWidth,p.originalHeight))
        }else s.parameters.copy(crop=if(mode==CropMode.ORIGINAL)CropSettings() else s.parameters.crop.copy(mode=mode))
        compositionGestureActive=false
        mutable.value=s.copy(parameters=next,compare=false)
        schedulePresentationRender()
    }
    /** Format selection belongs to the same cancellable draft as crop and orientation. */
    fun chooseCompositionFormat(format:dev.filmroom.border.MediumFormat?) {
        val s=mutable.value;val photo=s.photo ?: return
        if(!s.editable || !s.compositionEditing || !s.parameters.filmBorder ||
            !dev.filmroom.border.MediumFormatStocks.available(s.parameters.frameStock))return
        val parameters=s.parameters
        if(parameters.effectiveMediumFormat==format)return
        val portrait=if(parameters.effectiveMediumFormat!=null)parameters.effectiveMediumPortrait
            else parameters.composition.targetAspect?.let{it<1.0} ?: (photo.originalHeight>photo.originalWidth)
        val selected=parameters.selectMediumFormat(format,portrait)
        val next=selected.copy(composition=selected.composition.clamped(photo.originalWidth,photo.originalHeight))
        compositionGestureActive=false
        mutable.value=s.copy(parameters=next,compare=false)
        schedulePresentationRender()
    }
    /** Keep the new gate in the composition draft until confirmation. */
    fun chooseIndependentFormat(format135: dev.filmroom.border.Format135? = null,
                                medium: dev.filmroom.border.MediumFormat? = null) {
        val s = mutable.value
        val frame = s.parameters.activeIndependentBorder ?: return
        if (!s.editable || !s.compositionEditing) return
        val next = if (frame.style.isMedium) {
            if (medium == null || medium == frame.mediumFormat) return
            frame.copy(mediumFormat = medium)
        } else {
            if (format135 == null || format135 == frame.format135) return
            frame.withCurrentRenderGeometry().copy(format135 = format135)
        }
        compositionGestureActive = false
        mutable.value = s.copy(parameters = s.parameters.selectIndependentBorder(next), compare = false)
        schedulePresentationRender()
    }
    private var compositionGestureActive=false
    fun composition(transform:CompositionTransform,commit:Boolean=true) {
        val s=mutable.value; val photo=s.photo ?: return
        if(!s.editable)return
        val adjusted=transform.clamped(photo.originalWidth,photo.originalHeight)
        val next=if(s.parameters.filmBorder)s.parameters.copy(composition=adjusted)
            else s.parameters.copy(crop=s.parameters.crop.copy(transform=adjusted))
        if(commit){
            compositionGestureActive=false
            if(s.compositionEditing){mutable.value=s.copy(parameters=next,compare=false);schedulePresentationRender()}
            else parameters(next,true)
            return
        }
        if(!s.editable)return
        var cancelledPresentationWork=false
        // Pointer events only publish cheap edit coordinates. PhotoView draws the processed
        // source immediately under its immutable overlay; no full-frame allocation/composition.
        if(!compositionGestureActive){
            compositionGestureActive=true
            if(processedPhoto===photo && processedBitmap===s.compositionSource &&
                processedScience==previewScience(s.parameters) && !sameScienceAwaitingResult()){
                renderJob?.cancel();activePresentationRequest=null;generation++;cancelledPresentationWork=true
            }
        }
        mutable.value=s.copy(parameters=next,compare=false,messageUi=null,messageIsDiagnostic=false,message=null,
            previewRefining=if(cancelledPresentationWork)false else s.previewRefining,
            updating=if(cancelledPresentationWork)false else s.updating)

    }
    // These controls publish a committed selection. Unlike a continuous
    // slider, they have already settled before parameters() is called.
    private fun EditorState.choiceChanged(next:EditorState)=
        diffusionFilter!=next.diffusionFilter || printDiffusionFilter!=next.printDiffusionFilter ||
        paperStock!=next.paperStock || filmFormatMm!=next.filmFormatMm ||
        outputRoute!=next.outputRoute || autoExposure!=next.autoExposure
    private fun EditorState.firstQuickCandidate(next:EditorState):Boolean {
        if(diffusionFilter=="black_pro_mist" && diffusionFilter==next.diffusionFilter &&
            diffusionStrength!=next.diffusionStrength)return true
        if(brightness==next.brightness && printExposureEv==next.printExposureEv)return false
        return copy(brightness=next.brightness,printExposureEv=next.printExposureEv)==next
    }
    fun parameters(next: EditorState, commit: Boolean=true) {
        if (switchJob?.isActive == true) stopSwitch()
        val inputStarted=android.os.SystemClock.elapsedRealtime()
        val drag=parameterDrag
        if(commit)parameterDrag=null
        if(!mutable.value.editable) return
        compositionGestureActive=false
        val before=mutable.value
        val scienceChanged=previewScience(before.parameters)!=previewScience(next)
        // First-only lead on an already displayed photo. Brightness and
        // print EV can reuse the scientific front. The debounce below still
        // coalesces rapid moves and intercepted gestures before dispatch.
        val earlyStart=(
            (commit && before.parameters.filmStock!=next.filmStock) ||
            (!commit && drag?.edited==false && before.parameters.firstQuickCandidate(next))
        ) && before.canExport && !before.compare && canLeadQuick(stockChange=commit) &&
            before.photo===processedPhoto && before.compositionSource===processedBitmap && processedBitmap?.isRecycled==false &&
            before.rendered?.isRecycled==false && before.parameters.profileCorrections==next.profileCorrections
        val choice=commit && drag==null && scienceChanged && before.rendered?.isRecycled==false &&
            !before.compare && before.parameters.profileCorrections==next.profileCorrections &&
            before.parameters.choiceChanged(next)
        val refineOnCommit=commit && (scienceChanged || (drag?.edited==true && mutable.value.parameters==next))
        if(scienceChanged && !commit){
            if(drag==null)parameterDrag=ParameterDrag(true) else drag.edited=true
            parameterDrag?.slider?.moved()
        }
        if(scienceChanged)detailInvalidator?.invoke()
        val drafts = mutable.value.draftsFor(next)
        if (commit && !trialActive && !mutable.value.compositionEditing &&
            (next != history.current || drafts != history.borderDrafts)) {
            history.update(next, drafts)
            if (entries.isNotEmpty()) timeline.commit(setOf(currentPhotoId), ::entryHistory)
        }
        mutable.value=mutable.value.copy(parameters=next,borderDrafts=drafts,compare=false,
            canUndo=if (entries.isEmpty()) history.canUndo else timeline.canUndo,canRedo=if (entries.isEmpty()) history.canRedo else timeline.canRedo,messageUi=null,messageIsDiagnostic=false,message=null)
        if(commit) saveSession()
        // Confirming an already exact draft changes history, not pixels or scientific work.
        if(!scienceChanged && !refineOnCommit && mutable.value.renderedParameters==next && mutable.value.rendered!=null &&
            processedBitmap!=null && processedBitmap===mutable.value.compositionSource &&
            !mutable.value.updating && !mutable.value.previewRefining && renderJob?.isActive!=true)return
        // A crop commit during an in-flight scientific render must not restart that render.
        // Its publication adopts the latest crop and catches up from the resulting photo cache.
        if(!scienceChanged && sameScienceAwaitingResult()){
            if(refineOnCommit && pendingRefinement==null)pendingRefinement=RefinementTarget(mutable.value.photo,previewScience(next))
            pendingPresentationSettled=true;return
        }
        // Exact final presentation is scheduled only for committed crop edits.
        if(scienceChanged || commit) scheduleRender(settled=commit,requestRefinement=refineOnCommit,inputStarted=inputStarted,drag=parameterDrag,earlyStart=earlyStart,choice=choice)
        else if(processedPhoto===mutable.value.photo && processedScience==previewScience(next))scheduleRender(settled=false,presentationOnly=true,requestRefinement=false,inputStarted=inputStarted)
    }
    fun undo() = moveBatchHistory(false)
    fun redo() = moveBatchHistory(true)
    private fun applyHistory() {
        parameterDrag=null
        compositionGestureActive=false
        val scienceChanged=previewScience(mutable.value.parameters)!=previewScience(history.current)
        if (scienceChanged) detailInvalidator?.invoke()
        mutable.value=mutable.value.copy(parameters=history.current,borderDrafts=history.borderDrafts,
            batchRevision=mutable.value.batchRevision + 1,
            compositionEditing=false,canUndo=if (entries.isEmpty()) history.canUndo else timeline.canUndo,canRedo=if (entries.isEmpty()) history.canRedo else timeline.canRedo,compare=false)
        saveSession()
        scheduleRender(requestRefinement=scienceChanged)
    }
    /** Confirmation is bound to the exact photo and parameter state that the user reviewed. */
    fun restorePreset(expectedPhotoKey:String,expectedParameters:EditorState):Boolean {
        val current=mutable.value
        if(!current.editable || current.compositionEditing || current.photo?.cacheKey!=expectedPhotoKey || current.parameters!=expectedParameters)return false
        val next=processingPreset(expectedParameters)
        if(next==current.parameters)return false
        parameters(next)
        return true
    }
    /** Named user presets replace every editing parameter in one undo step, never photo data. */
    fun applySavedPreset(expectedPhotoKey:String,expectedParameters:EditorState,next:EditorState):Boolean {
        val current=mutable.value
        if(!current.editable || current.compositionEditing || current.photo?.cacheKey!=expectedPhotoKey || current.parameters!=expectedParameters)return false
        // Archives are read verbatim; drop the retired linked edge before applying old recipes.
        val live=next.forLiveSessionRestore()
        if (!live.activeFrameSupported)
            throw dev.filmroom.presets.SavedPresetStore.Failure(dev.filmroom.presets.SavedPresetStore.Problem.INCOMPATIBLE)
        parameters(live,true)
        return true
    }
    private fun processingPreset(parameters:EditorState):EditorState {
        if(!parameters.hasFilm) return parameters.processingDefaults(parameters.paperStock,parameters.outputRoute)
        val profiles=org.json.JSONObject(getApplication<Application>().assets.open("engine-data/profile_catalog.json").bufferedReader().use{it.readText()}).getJSONArray("profiles")
        val profile=(0 until profiles.length()).map{profiles.getJSONObject(it)}.firstOrNull{it.getString("id")==parameters.filmStock}
            ?: return parameters.processingDefaults(EditorState().paperStock,EditorState().outputRoute)
        return parameters.processingDefaults(profile.getString("defaultPaper"),profile.getString("defaultRoute"))
    }
    fun reset() { val s=mutable.value;s.photo?.let{restorePreset(it.cacheKey,s.parameters)} }

    fun compare() { if(mutable.value.rendered!=null) mutable.value=mutable.value.copy(compare=!mutable.value.compare) }
    fun consumeLegacyBorderRetiredNotice(): Boolean {
        val current = mutable.value
        if (!current.legacyBorderRetiredNotice) return false
        mutable.value = current.copy(legacyBorderRetiredNotice = false)
        return true
    }
    fun clearMessage() { if(mutable.value.recoveryFailed)return; mutable.value=mutable.value.copy(messageUi=null,messageIsDiagnostic=false,message=null) }
    fun cancel() {
        stopSwitch()
        idlePrewarmer.end(SpectralPrewarmResult.CANCELLED)
        compositionGestureActive=false
        detailInvalidator?.invoke()
        intakeCancellation?.cancel()
        if(mutable.value.exporting)mutable.value=mutable.value.copy(cancelling=true,busyUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_c12aefec4f8a),busy=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c12aefec4f8a))
        pendingScientificRender=null;pendingRefinement=null;parameterDrag=null
        cancelPreviewEngine();renderJob?.cancel();operationJob?.cancel()
        // A queued edit has already advanced generation, so the old job's finally may be stale.
        val stopped=mutable.value.copy(updating=false,previewRefining=false)
        mutable.value=if(stopped.busy!=null)stopped else stopped.copy(messageUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_6f25582e0d79),message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6f25582e0d79))
    }
    // Leaving the editor must never cancel durable queue work (or an in-flight capture).
    fun processingScreenLeft() {setPrewarmForeground(false);setPreviewForeground(false)}
    fun cancelExportForSharing() = Unit
    // Do not retain the pre-test bitmaps. Restore through the editor so the
    // regular render generation guard invalidates all outstanding work.
    private var trialActive=false
    internal fun beginPreviewTrial():()->Unit {
        val s=mutable.value
        check(PreviewExperiment.running && !trialActive && s.canExport && !s.previewRefining &&
            !s.compare && !filmPickerExpanded && !exportRenderingActive && parameterDrag==null &&
            switchJob?.isActive!=true)
        val previous=s.parameters
        val drafts=s.borderDrafts
        val photo=s.photo
        trialActive=true
        thumbnailJob?.cancel()
        idlePrewarmer.stop()
        return {
            try {
                parameterDrag=null
                if(mutable.value.photo===photo) {
                    parameters(previous)
                    mutable.value=mutable.value.copy(borderDrafts=drafts)
                }
            } finally { trialActive=false }
        }
    }
    internal suspend fun drainPreviewTrial() {
        check(trialActive)
        // Completion may install another request from the single-slot mailbox.
        // Wait past main-thread handoff as well as native cache retirement.
        while(!previewSchedulerClosed) {
            val rendering=renderJob
            rendering?.join()
            yield()
            if(renderJob!=null || pendingScientificRender!=null)continue
            engine.retireRefinedCaches()
            if(renderJob!=null || pendingScientificRender!=null)continue
            clearProcessedCache()
            break
        }
    }
    private fun saveSession() {
        if(trialActive || reopeningGroup)return
        val s=mutable.value;val p=s.photo ?: return
        val activeJson=(compositionBaseline ?: s.parameters).json()
        val edit=preferences.edit().putString("source",p.cacheKey).putString("rawSource",p.rawCacheKey).putString("originalUri",p.originalUri).putString("name",p.name)
            .putString("sourceSha256", p.sessionSha).putString("sourceStamp", p.sessionStamp)
            .putString("imprintTime", p.imprintTime).putString("spoolStamp", p.sessionSpoolStamp)
            .putString("parameters",activeJson)
            .putString("disabledBorder",s.disabledBorder?.json()?.toString())
            .putString("inactive135",s.borderDrafts.inactive135?.name)
            .putString("inactive120",s.borderDrafts.inactive120?.name)
        sessionWriter.write(preferences,edit,p.cacheKey,entries,activeJson)
        edit.apply()
    }
    // The main-thread scheduler checks the same immutable snapshot at edit,
    // dispatch and adoption. Serialize only once, including pre-imaging artwork.
    private var lastScience:Pair<EditorState,String>?=null
    private fun previewScience(parameters:EditorState):String {
        lastScience?.let { if(it.first===parameters)return it.second }
        val key="${parameters.json(includePresentation=parameters.preImagingBorder)}|profileCorrections=${parameters.profileCorrections}"
        lastScience=parameters to key
        return key
    }
    private fun clearProcessedCache(){
        // Published bitmaps are never recycled or pooled here: PhotoView / a pending StateFlow
        // delivery can still own them. Dropping our bounded cache reference lets Android reclaim
        // them only after every view is done. Never put originals in a scratch-buffer pool.
        processedPhoto=null;processedScience=null;processedBitmap=null;processedDetailed=false;processedBorder=null
        processedDiagnosticContext=null;interactiveBorderKey=null;interactiveBorderCache=null
    }
    /** During RAW redevelopment the UI can still display the previous source's
     * render. A matching file name or recipe does not give that frame ownership. */
    internal fun filmPickerFrame(state: EditorUiState): Bitmap? {
        val photo = state.photo ?: return null
        val params = state.parameters
        if (processedPhoto !== photo || state.compositionSource !== processedBitmap ||
            processedBitmap?.isRecycled != false || state.renderedParameters != params ||
            params.preImagingBorder || (photo.rawProfileCorrections != null &&
                photo.rawProfileCorrections != params.profileCorrections)) return null
        val result = if (state.pickerFrameCropped) state.rendered else state.compositionSource
        return result?.takeUnless { it.isRecycled }
    }
    // The compositor publishes its rendered bitmap and provenance together.
    // Preserve an exact QUICK (and its pending draw observation) on release.
    private fun stillShowingQuick(frame:Bitmap,params:EditorState,request:Long):Boolean {
        val state=mutable.value
        val shown=state.renderedDiagnosticContext ?: return false
        return state.canExport && !state.compare && !compositionGestureActive &&
            state.photo===processedPhoto && state.parameters==params && state.compositionSource===frame &&
            state.rendered?.isRecycled==false && state.interactiveBorder?.isRecycled!=true &&
            shown===processedDiagnosticContext && shown.kind==PreviewFrameKind.QUICK && shown.generation==request-1
    }
    private fun resumeDeferredRefinement(){
        val pending=pendingRefinement ?: return
        val current=mutable.value
        if(current.photo!==pending.photo || previewScience(current.parameters)!=pending.science){pendingRefinement=null;return}
        if(!canRefinePreview || exportRenderingActive || compositionGestureActive || current.busy!=null || renderJob?.isCompleted==false)return
        scheduleRender(settled=true,presentationOnly=true,requestRefinement=false)
    }
    internal var renderPreview:suspend (Bitmap,EditorState,PhotoSource?,Boolean)->Bitmap = { source,params,photo,settled -> engine.render(source,params,"preview",photo,settled) }
    internal var borderProvider:dev.filmroom.border.BorderProvider=dev.filmroom.border.BorderCatalog
    internal var detailPreviewEdge:(Bitmap)->Int = { engine.settledPreviewEdge(it) }
    private var processedPhoto:PhotoSource?=null
    private var processedScience:String?=null
    private var processedBitmap:Bitmap?=null
    private var processedDetailed=false
    private var processedBorder:dev.filmroom.border.BorderSnapshot?=null
    private var interactiveBorderKey:String?=null
    private var interactiveBorderCache:Bitmap?=null
    internal var exactBorderCompositionCalls=0; private set
    internal var interactiveBorderBuildCalls=0; private set
    private var renderingScience:String?=null
    private var renderingPhoto:PhotoSource?=null
    private var scientificRequest:Long?=null
    // Main-thread marker for the optional native refinement, not composition,
    // zoom-detail or queue export. A new scientific edit can preempt only this.
    private var activeRefinementRequest:Long?=null
    private var activeRedevelopRequest:Long?=null
    private fun sameScienceAwaitingResult():Boolean {
        val s=mutable.value
        return renderJob?.isActive==true && renderingPhoto===s.photo &&
            renderingScience==previewScience(s.parameters) &&
            (scientificRequest==generation || processedPhoto!==s.photo || processedScience!=renderingScience)
    }
    private fun schedulePresentationRender(){
        if(sameScienceAwaitingResult()){pendingPresentationSettled=true;return}
        scheduleRender(settled=true,requestRefinement=false)
    }
    private data class PendingScientificRender(val firstMoveAt:Long,val photo:PhotoSource?,val settled:Boolean,val presentationOnly:Boolean,val requestRefinement:Boolean,val inputStarted:Long,val cachedPresentation:Boolean,val drag:ParameterDrag?,val choice:Boolean,val stockLead:Boolean)
    // Main-thread, single-slot mailbox. It never owns a bitmap or a native handle.
    private var pendingScientificRender:PendingScientificRender?=null
    private var previewSchedulerClosed=false
    private var activePresentationRequest:Long?=null
    private var pendingPresentationSettled=false
    // Only one preview owns a deadline. UP may shorten a debounce or the
    // previous settle delay, but never cancels a running QUICK or compositor.
    private var previewDelay:CompletableDeferred<Unit>?=null
    // True only when the normal deadline elapsed. An early UP cannot pay
    // for the next slider's debounce if its first MOVE has already arrived.
    private suspend fun waitForPreviewDeadline(ms:Long,photo:PhotoSource?):Boolean {
        if(pendingRefinement?.let{it.sliderReleasedAt!=null && it.photo===photo}==true) {
            yield() // let Main publish the QUICK and service cancellation
            return false
        }
        if(ms==0L)return true
        val wake=CompletableDeferred<Unit>()
        previewDelay=wake
        try { return withTimeoutOrNull(ms){wake.await()}==null }
        finally { if(previewDelay===wake)previewDelay=null }
    }
    // Import and restore have already selected a new source. There is no
    // stream of slider values to debounce while the first bitmap is missing.
    internal fun renderLoadedPhoto()=scheduleRender(initialSource=true)
    private fun scheduleRender(settled:Boolean=true,presentationOnly:Boolean=false,requestRefinement:Boolean=settled,inputStarted:Long=android.os.SystemClock.elapsedRealtime(),skipScienceDebounce:Boolean=false,drag:ParameterDrag?=null,earlyStart:Boolean=false,initialSource:Boolean=false,queuedMoveAt:Long?=null,choice:Boolean=false,drained:Boolean=false) {
        idlePrewarmer.stop()
        if(previewSchedulerClosed || !mutable.value.startupReady)return
        val s=mutable.value;var source=s.original ?: return
        if(s.engineUnavailable!=null)return
        var params=s.parameters
        var activePhoto=s.photo
        val needsRawRedevelop=activePhoto?.rawProfileCorrections!=null && activePhoto.rawProfileCorrections!=params.profileCorrections
        val effectivePresentationOnly=presentationOnly && !needsRawRedevelop
        val scienceKey=previewScience(params)
        val cachedPresentation=!needsRawRedevelop && processedBitmap?.isRecycled==false && processedPhoto===activePhoto && processedScience==scienceKey
        if(pendingRefinement?.let{it.photo!==activePhoto || it.science!=scienceKey}==true)pendingRefinement=null
        // Whole-frame refinement preserves the pre-imaging canvas; only legacy ROI remains disabled.
        if(settled && pendingRefinement==null && (requestRefinement || !cachedPresentation))pendingRefinement=RefinementTarget(activePhoto,scienceKey)
        // Do not restart the initial deadline or cancel useful native work on every slider
        // event. Invalidate final publication immediately, retaining only the latest request.
        // The running coroutine drains this slot after its current stage has released ownership.
        if(renderJob?.isCompleted==false && renderingPhoto===activePhoto && activePresentationRequest==null){
            val firstMoveAt=pendingScientificRender?.takeIf {
                drag!=null && it.drag===drag && it.photo===activePhoto && !it.settled && !settled
            }?.firstMoveAt ?: inputStarted
            pendingScientificRender=PendingScientificRender(firstMoveAt,activePhoto,settled,effectivePresentationOnly,requestRefinement,inputStarted,cachedPresentation,drag,choice,settled && earlyStart)
            generation++
            mutable.value=s.copy(updating=true,previewRefining=true)
            if((activeRefinementRequest!=null || activeRedevelopRequest!=null) && renderingScience!=scienceKey && renderJob?.isActive==true){
                // Keep the last512 frame and the existing single-slot mailbox.
                // Its completion callback starts the latest QUICK only after
                // cancelled refinement has actually drained/released ownership.
                cancelPreviewEngine();renderJob?.cancel()
            }
            return
        }
        pendingScientificRender=null
        // A bounded compositor must not be cancelled by every pointer event: on slower devices
        // that would starve all live frames. Keep one in-flight frame and coalesce to latest state.
        if(cachedPresentation && activePresentationRequest==generation && renderJob?.isActive==true){
            pendingPresentationSettled=pendingPresentationSettled || settled
            return
        }
        // Pure presentation never retires a science session. The existing full-photo result is
        // sufficient even while an export owns native resources.
        if(!cachedPresentation)cancelPreviewEngine()
        renderJob?.cancel()
        val requestStarted=inputStarted
        val requestTiming=PreviewTiming(requestStarted).also{
            it.mark(PreviewTimingPoint.SCHEDULED)
            drag?.slider?.let(it::sliderMoved)
        }
        val request=++generation
        // Resume only the exact QUICK that was adopted before the picker closed.
        // A replacement photo, generation, or presentation must use the normal path.
        val resumedFilmStart=if(settled && effectivePresentationOnly && cachedPresentation && !processedDetailed &&
            canRefinePreview && !exportRenderingActive)
            pendingRefinement?.filmQuickStartedAt?.takeIf{stillShowingQuick(checkNotNull(processedBitmap),params,request)}
        else null
        if(diagnosticSourceToken==0L || diagnosticPhoto?.get()!==activePhoto){diagnosticPhoto=activePhoto?.let{java.lang.ref.WeakReference(it)};diagnosticSourceToken=PreviewDiagnosticContext.nextSourceToken()}
        val diagnosticToken=diagnosticSourceToken
        val diagnosticFingerprint=PreviewDiagnosticContext.fingerprint(params)
        renderingScience=scienceKey;renderingPhoto=activePhoto
        activePresentationRequest=if(cachedPresentation)request else null
        pendingPresentationSettled=false
        // A new operation attempt is a new message event, even if it fails with the same text.
        mutable.value=s.copy(updating=!cachedPresentation,previewRefining=!cachedPresentation,messageUi=null,messageIsDiagnostic=false,message=null,messageAttempt=s.messageAttempt+1)
        var enteredScience=false
        var debounceElapsed=false
        // A cancelled prior-photo job may still be draining. Its marker must
        // never classify this replacement QUICK as optional refinement.
        activeRefinementRequest=null
        activeRedevelopRequest=null
        val startImmediately=initialSource && !needsRawRedevelop && !cachedPresentation && s.rendered==null
        renderJob=viewModelScope.launch {
            try {
                val committedChoice=choice && settled && !needsRawRedevelop && !effectivePresentationOnly &&
                    !cachedPresentation && canLeadQuick(stockChange=false)
                val debounceMs=when {
                    cachedPresentation || effectivePresentationOnly -> 16L
                    skipScienceDebounce -> 0L
                    committedChoice -> (SLIDER_LEAD_MS-(android.os.SystemClock.elapsedRealtime()-requestStarted)
                        .coerceAtLeast(0L)).coerceAtLeast(0L)
                    drained && settled && !earlyStart && !needsRawRedevelop && !effectivePresentationOnly ->
                        moveDelay(requestStarted,android.os.SystemClock.elapsedRealtime())
                    queuedMoveAt!=null && !settled && drag!=null && drag===parameterDrag &&
                        !needsRawRedevelop && PreviewExperiment.currentSchedule() ->
                        moveDelay(queuedMoveAt,android.os.SystemClock.elapsedRealtime())
                    else -> SCIENCE_DEBOUNCE_MS
                }
                if(queuedMoveAt!=null && debounceMs==0L)yield()
                var overlapFilmSettle=startImmediately
                if(overlapFilmSettle) {
                    yield() // allow the job owner to attach before launching QUICK
                } else if(committedChoice) {
                    // Overlap the stability window with QUICK only for this exact
                    // generation. A later choice still supersedes the entire request.
                    if(debounceMs==0L)yield() else waitForPreviewDeadline(debounceMs,activePhoto)
                    overlapFilmSettle=request==generation && canLeadQuick(stockChange=false)
                } else if(earlyStart && debounceMs==SCIENCE_DEBOUNCE_MS && !needsRawRedevelop) {
                    // A fresh MOVE, another gesture or an interception during this
                    // short window keeps the original deadline. Only a full deadline
                    // may be carried through the mailbox. UP can wake either wait.
                    val started=android.os.SystemClock.elapsedRealtime()
                    // Cancellation drain is part of the deadline, even for a stock switch.
                    val origin=if(settled && !drained)started else requestStarted
                    val lead=if(settled)STOCK_LEAD_MS else SLIDER_LEAD_MS
                    if(waitForPreviewDeadline((lead-(started-origin)).coerceAtLeast(0L),activePhoto)){
                        if(request==generation && (settled || parameterDrag===drag) && canLeadQuick(stockChange=settled)) {
                            overlapFilmSettle=settled
                        } else {
                            // Main may have been busy beyond the first timeout.
                            val spent=maxOf(lead,android.os.SystemClock.elapsedRealtime()-origin)
                            debounceElapsed=waitForPreviewDeadline((SCIENCE_DEBOUNCE_MS-spent).coerceAtLeast(0L),activePhoto)
                        }
                    }
                } else if(resumedFilmStart==null)debounceElapsed=waitForPreviewDeadline(debounceMs,activePhoto)
                requestTiming.mark(PreviewTimingPoint.DEBOUNCE_END)
                if(request!=generation || mutable.value.photo!==activePhoto)return@launch
                if(activePhoto?.rawProfileCorrections!=null && activePhoto!!.rawProfileCorrections!=params.profileCorrections){
                    val oldPhoto=checkNotNull(activePhoto)
                    enteredScience=true
                    activeRedevelopRequest=request
                    val redeveloped=try { repository.redevelopRaw(oldPhoto,params.profileCorrections,ENGINE_EDGE) }
                    finally { if(activeRedevelopRequest==request)activeRedevelopRequest=null }
                    var adoptedRedevelop=false
                    try {
                        ensureActive()
                        if(request!=generation || mutable.value.photo!==oldPhoto)return@launch
                        detailInvalidator?.invoke()
                        clearProcessedCache()
                        trimRefinedCache()
                        activePhoto=redeveloped.source
                        source=redeveloped.preview
                        renderingPhoto=activePhoto
                        if(pendingRefinement?.photo===oldPhoto)pendingRefinement=pendingRefinement?.copy(photo=activePhoto)
                        if(pendingScientificRender?.photo===oldPhoto)pendingScientificRender=pendingScientificRender?.copy(photo=activePhoto)
                        diagnosticPhoto=java.lang.ref.WeakReference(activePhoto)
                        mutable.value=mutable.value.copy(photo=activePhoto,original=source)
                        entries[oldPhoto.cacheKey]?.source = redeveloped.source
                        adoptedRedevelop=true
                        saveSession()
                        if (!reopeningGroup && !trialActive) viewModelScope.launch(Dispatchers.IO) {
                            if (preferences.edit().commit()) oldPhoto.discardVariantSpoolWhenUnused()
                        }
                    } finally {
                        if(!adoptedRedevelop){
                            redeveloped.preview.recycle()
                            redeveloped.source.discardVariantSpoolWhenUnused()
                        }
                    }
                }
                var responsivePhotoEdge=0
                val science=scienceKey
                val cached=processedBitmap?.takeIf { !it.isRecycled && processedPhoto===activePhoto && processedScience==science }
                if(effectivePresentationOnly && cached==null)return@launch
                val cachedDetailed=cached!=null && processedDetailed
                suspend fun publish(detail:Boolean,existing:Bitmap?=null) {
                    // Only an already running QUICK may show the sampled value while
                    // the same slider is moving. Composition can suspend, so recheck
                    // at publication. Never relabel its pixels with the pending value.
                    fun canShowDragSample():Boolean {
                        if(drag==null || parameterDrag!==drag || needsRawRedevelop || detail || existing!=null)return false
                        val pending=pendingScientificRender ?: return false
                        val current=mutable.value
                        // A reversal can land on the precise frame already shown or cached.
                        if(pending.cachedPresentation || (current.rendered!=null && current.renderedParameters==current.parameters))return false
                        return pending.drag===drag && pending.photo===activePhoto && !pending.settled && !pending.presentationOnly &&
                            current.photo===activePhoto && current.editable && !current.compare &&
                            !current.compositionEditing && !compositionGestureActive && canRefinePreview
                    }
                    val diagnostic=PreviewDiagnosticContext(diagnosticToken,request,diagnosticFingerprint,
                        if(existing!=null)PreviewFrameKind.CACHED else if(detail)PreviewFrameKind.REFINED else PreviewFrameKind.QUICK,
                        if(existing!=null)processedDiagnosticContext?.originGeneration ?: request else request,
                        if(existing!=null)processedDiagnosticContext?.originKind ?: PreviewFrameKind.CACHED else if(detail)PreviewFrameKind.REFINED else PreviewFrameKind.QUICK)
                    diagnostic.timing=if(!detail && existing==null)requestTiming else PreviewTiming(requestStarted).also{it.mark(PreviewTimingPoint.DEBOUNCE_END)}
                    if(existing!=null)drag?.slider?.let{diagnostic.timing?.sliderMoved(it)}
                    fun attachRelease() {
                        if(request!=generation)return
                        val exact=pendingRefinement?.takeIf{it.photo===activePhoto && it.science==science} ?: return
                        exact.sliderReleasedAt?.let { diagnostic.timing?.sliderReleased(it,exact.slider) }
                    }
                    attachRelease()
                    if(existing!=null)diagnostic.timing?.cached()
                    var disposition=PreviewDisposition.FAILED
                    var nativeCompleted=false
                    var failureStage=PreviewFailureStage.RENDER_REQUEST
                    var failureInfo:SafeInfo?=null
                    try {
                    val existingDetailed=existing!=null && existing===processedBitmap && processedDetailed
                    val presentationContext=dev.filmroom.engine.PreviewPresentationContext()
                    val filmResult=existing ?: run {
                        enteredScience=true
                        scientificRequest=request
                        var returned:Bitmap?=null
                        if(detail)activeRefinementRequest=request
                        try {withContext(diagnostic+presentationContext){renderPreview(source,params,activePhoto,detail).also{returned=it;nativeCompleted=true}}}
                        catch(t:Throwable){returned?.takeUnless{it.isRecycled}?.recycle();if(scientificRequest==request)scientificRequest=null;throw t}
                        finally {if(activeRefinementRequest==request)activeRefinementRequest=null}
                    }
                    diagnostic.timing?.mark(PreviewTimingPoint.COMPOSITION_START)
                    failureStage=PreviewFailureStage.COMPOSITION
                    if(!detail)responsivePhotoEdge=maxOf(filmResult.width,filmResult.height)
                    var adopted=false
                    var rendered:Bitmap?=null
                    var newInteractive:Bitmap?=null
                    var layer:Bitmap?=null
                    var layerKey:String?=null
                    var imprintPlan:dev.filmroom.imprint.ImprintPlan?=null
                    try {
                        ensureActive()
                        if(mutable.value.photo!==activePhoto || (request!=generation && !canShowDragSample())){
                            disposition=if(mutable.value.photo!==activePhoto)PreviewDisposition.STALE_SOURCE else PreviewDisposition.STALE_GENERATION
                            return
                        }
                        val newest=mutable.value.parameters
                        if(mutable.value.photo===activePhoto && previewScience(newest)==science)params=newest
                        val photo=checkNotNull(activePhoto)
                        val preImaging=params.filmBorder && params.filmBorderStage==1
                        val independent = params.independentSnapshot(filmResult.width,filmResult.height,photo.originalWidth,photo.originalHeight)
                        val border=if(preImaging)checkNotNull(if(existing!=null)processedBorder else presentationContext.border){"Missing pre-imaging presentation metadata"}
                        else if(independent!=null)independent.also{borderProvider.verifySnapshot(it)}
                        else if(params.filmBorder)borderProvider.snapshot(dev.filmroom.border.BorderCatalog.frameStock(params.filmStock,params.paperStock,params.outputRoute),filmResult.width,filmResult.height,
                            photo.originalWidth,photo.originalHeight,params.composition,params.negativeWhiteHoles,params.outputRoute,params.effectiveMediumFormat,params.effectiveMediumPortrait) else null
                        if(preImaging)check(filmResult.width==border!!.outputWidth && filmResult.height==border.outputHeight){"Invalid pre-imaging frame dimensions"}
                        val crop=if(border==null)dev.filmroom.crop.CropSnapshot.create(filmResult.width,filmResult.height,photo.originalWidth,photo.originalHeight,params.crop)else null
                        val coroutine=currentCoroutineContext()
                        rendered=if(preImaging)filmResult else if(border!=null)dev.filmroom.border.BorderPreview.owned {
                            val raster=borderProvider.resolve(border){coroutine.ensureActive()}
                            layerKey=dev.filmroom.border.InteractiveBorderPreview.key(border)+"/imprint-layout-"+if(params.imprint.enabled)params.imprint.layoutVersion else 0
                            layer=interactiveBorderCache?.takeIf{interactiveBorderKey==layerKey && !it.isRecycled}
                            val bytes=(if(params.imprint.enabled)dev.filmroom.imprint.ImprintPlan.MAX_WORKING_BYTES else 0L)+dev.filmroom.border.BorderCompositor.workingBytes(border,raster)+border.outputWidth.toLong()*border.outputHeight*(if(layer==null)8L else 4L)
                            dev.filmroom.border.BorderMemoryAdmission.withBudget(bytes,borderMemorySnapshot) {
                                if(layer==null){
                                    // The exact pass fills this overlay too, avoiding a second full
                                    // atlas traversal on white-hole/stock/geometry changes.
                                    newInteractive=Bitmap.createBitmap(border.outputWidth,border.outputHeight,Bitmap.Config.ARGB_8888)
                                    layer=newInteractive;interactiveBorderBuildCalls++
                                }
                                imprintPlan=dev.filmroom.imprint.ImprintPlan.create(params.imprint,photo.photoMetadata,border.outputWidth,border.outputHeight,border)
                                exactBorderCompositionCalls++
                                if(newInteractive!=null)dev.filmroom.border.BorderPreview.composeWithOverlay(filmResult,border,raster,imprintPlan,checkNotNull(newInteractive)){coroutine.ensureActive()}
                                else dev.filmroom.border.BorderPreview.compose(filmResult,border,raster,imprintPlan){coroutine.ensureActive()}
                            }
                        } else if(crop!=null && crop.needsComposition(params.imprint))dev.filmroom.border.BorderPreview.owned {
                            val bytes=(if(params.imprint.dateEnabled)dev.filmroom.imprint.ImprintPlan.MAX_WORKING_BYTES else 0L)+dev.filmroom.crop.CropCompositor.workingBytes(crop)+crop.outputWidth.toLong()*crop.outputHeight*4L
                            dev.filmroom.border.BorderMemoryAdmission.withBudget(bytes,borderMemorySnapshot){
                                imprintPlan=dev.filmroom.imprint.ImprintPlan.create(params.imprint,photo.photoMetadata,crop.outputWidth,crop.outputHeight,monochromeFilm=params.isMonochromeFilm)
                                dev.filmroom.crop.CropPreview.compose(filmResult,crop,imprintPlan){coroutine.ensureActive()}
                            }
                        } else filmResult
                        ensureActive()
                        failureStage=PreviewFailureStage.ADOPTION
                        val sample=request!=generation && canShowDragSample()
                        if((request==generation || sample) && mutable.value.photo===activePhoto) {
                            processedBitmap=filmResult;processedPhoto=activePhoto;processedScience=science;processedBorder=if(preImaging)border else null
                            if(existing==null)processedDiagnosticContext=diagnostic
                            processedDetailed=if(existing!=null)existingDetailed else detail
                            disposition=PreviewDisposition.CACHE_ONLY
                            adopted=true // Keep scientifically valid cache even if this presentation became obsolete.
                            if((sample || mutable.value.parameters==params) && !compositionGestureActive){
                                if(sample)diagnostic.timing?.sliderSampled() else attachRelease()
                                interactiveBorderKey=layerKey;interactiveBorderCache=layer
                                mutable.value=mutable.value.copy(rendered=rendered,renderedParameters=params,renderedDiagnosticContext=diagnostic,
                                    compositionSource=filmResult,presentation=border,cropPresentation=crop,imprintPlan=imprintPlan,interactiveBorder=layer,updating=sample)
                                if (!sample) scheduleThumbnail()
                                disposition=PreviewDisposition.ADOPTED
                                diagnostic.timing?.adopted(diagnostic)
                            }else{
                                // The live view owns the gesture until UP. Never replace it with a late
                                // source/ratio/crop, and never rerun science merely to discard an old frame.
                                if(rendered!==filmResult)rendered?.recycle()
                                newInteractive?.takeUnless{it.isRecycled}?.recycle()
                            }
                        } else disposition=if(mutable.value.photo!==activePhoto)PreviewDisposition.STALE_SOURCE else PreviewDisposition.STALE_GENERATION
                    } finally {
                        // Ownership spans post-engine composition until the completed science result
                        // is retained in the processed cache, not merely until native render returns.
                        if(existing==null && scientificRequest==request)scientificRequest=null
                        if(!adopted){newInteractive?.takeUnless{it.isRecycled}?.recycle();if(rendered!==filmResult)rendered?.recycle();if(existing==null)filmResult.recycle()}
                    }
                    } catch(c:CancellationException){disposition=PreviewDisposition.CANCELLED;throw c}
                    catch(t:Throwable){failureInfo=OperationTrace.failureInfo(t,0,failureStage).copy(durationMs=null);throw t}
                    finally {
                        // A diagnostic failure must never change ownership, rendering or cancellation.
                        runCatching{previewAdoptionSink(PreviewAdoptionRecord(diagnostic,disposition,nativeCompleted,failureInfo=failureInfo))}
                        if(disposition!=PreviewDisposition.ADOPTED)diagnostic.timing?.finish(diagnostic,
                            when(disposition){PreviewDisposition.CANCELLED->PreviewTimingTerminal.CANCELLED;PreviewDisposition.STALE_SOURCE->PreviewTimingTerminal.STALE_SOURCE;PreviewDisposition.STALE_GENERATION->PreviewTimingTerminal.STALE_GENERATION;PreviewDisposition.CACHE_ONLY->PreviewTimingTerminal.CACHE_ONLY;else->PreviewTimingTerminal.FAILED},disposition)
                    }
                }
                val targetRequest=pendingRefinement?.takeIf{it.photo===activePhoto && it.science==science}
                val filmQuickStart=if(overlapFilmSettle && cached==null && targetRequest!=null) {
                    val now=android.os.SystemClock.elapsedRealtime()
                    pendingRefinement=targetRequest.copy(filmQuickStartedAt=now)
                    now
                } else resumedFilmStart
                var refineRequested=targetRequest!=null
                val releasedQuick=requestRefinement && !effectivePresentationOnly && targetRequest?.sliderReleasedAt!=null
                if(cached!=null && !cachedDetailed && settled && (releasedQuick || resumedFilmStart!=null) &&
                    refineRequested && canRefinePreview &&
                    !exportRenderingActive && stillShowingQuick(cached,params,request)) {
                    responsivePhotoEdge=maxOf(cached.width,cached.height)
                }else if(cached!=null){
                    while(true){
                        ensureActive()
                        val latest=mutable.value.parameters
                        if(mutable.value.photo!==activePhoto || previewScience(latest)!=science)return@launch
                        params=latest
                        publish(false,cached)
                        refineRequested=refineRequested || pendingRefinement?.let{it.photo===activePhoto && it.science==science}==true
                        pendingPresentationSettled=false
                        if(compositionGestureActive || mutable.value.parameters==params)break
                    }
                }else {
                    publish(false)
                    if(request!=generation || mutable.value.photo!==activePhoto)return@launch
                    while(!compositionGestureActive && mutable.value.parameters!=params){
                        ensureActive();val latest=mutable.value.parameters
                        if(mutable.value.photo!==activePhoto || previewScience(latest)!=science)break
                        params=latest;publish(false,checkNotNull(processedBitmap))
                    }
                }
                refineRequested=refineRequested || pendingRefinement?.let{it.photo===activePhoto && it.science==science}==true
                pendingPresentationSettled=false
                if(activePresentationRequest==request)activePresentationRequest=null
                // Keep the responsive frame/export available while refining. Never enlarge
                // a rendered bitmap: render again from the bounded source / linear RAW spool.
                if(refineRequested && !cachedDetailed && !compositionGestureActive) {
                    // A scientific request keeps one pending final refinement. Presentation edits
                    // do not create new requests. During export QUICK stays usable and edits remain
                    // light; completion/cancel/failure resumes only the latest photo+science.
                    if(!canRefinePreview || exportRenderingActive)return@launch
                    // A new source or committed stock has already been settling while QUICK rendered.
                    // Still let Main publish it and process a new choice before refinement.
                    val elapsed=filmQuickStart?.let{android.os.SystemClock.elapsedRealtime()-it} ?: 0L
                    if(elapsed>=REFINEMENT_SETTLE_MS)yield()
                    else waitForPreviewDeadline(REFINEMENT_SETTLE_MS-elapsed,activePhoto)
                    if(!canRefinePreview || exportRenderingActive || compositionGestureActive || request!=generation || mutable.value.photo!==activePhoto)return@launch
                    try {
                        val target=minOf(detailPreviewEdge(source),maxOf(source.width,source.height))
                        if(target>responsivePhotoEdge)publish(true)
                        if(pendingRefinement?.let{it.photo===activePhoto && it.science==science}==true)pendingRefinement=null
                    } catch(c:CancellationException) {throw c}
                    catch(_:OutOfMemoryError) { if(pendingRefinement?.let{it.photo===activePhoto && it.science==science}==true)pendingRefinement=null; /* Keep the valid quick frame; explicit retry can refine. */ }
                    catch(_:Exception) { if(pendingRefinement?.let{it.photo===activePhoto && it.science==science}==true)pendingRefinement=null; /* Do not turn unrelated presentation edits into repeated failing science. */ }
                }
                if(cachedDetailed && pendingRefinement?.let{it.photo===activePhoto && it.science==science}==true)pendingRefinement=null
                // A crop may change while the final scientific refinement was in flight.
                // Catch up from that completed cache, not by re-entering the scientific engine.
                while(!compositionGestureActive && mutable.value.parameters!=params){
                    ensureActive();val latest=mutable.value.parameters
                    if(mutable.value.photo!==activePhoto || previewScience(latest)!=science)break
                    params=latest;publish(false,checkNotNull(processedBitmap))
                }
            } catch(c: CancellationException) { throw c }
            catch(e: OutOfMemoryError) { if(request==generation)pendingRefinement=null;if(request==generation) mutable.value=mutable.value.copy(updating=false,messageUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_acd49b3daba5),message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_acd49b3daba5)) }
            catch(e: Exception) { if(request==generation)pendingRefinement=null;if(request==generation) mutable.value=mutable.value.copy(updating=false,messageUi=(e as? EngineException)?.uiMessage ?: (e as? PhotoException)?.uiMessage ?: if(e !is EngineException && e !is PhotoException)dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_bc37a5375a5d)else null,messageIsDiagnostic=e is PhotoException && e.uiMessage==null,message=(e as? EngineException)?.message ?: (e as? PhotoException)?.message ?: dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bc37a5375a5d)) }
            finally {
                // Captures cancellation before publish/native START, otherwise finish is idempotent.
                if(!currentCoroutineContext().isActive){
                    val cancelledContext=PreviewDiagnosticContext(diagnosticToken,request,diagnosticFingerprint,PreviewFrameKind.QUICK)
                    requestTiming.finish(cancelledContext,PreviewTimingTerminal.CANCELLED,PreviewDisposition.CANCELLED)
                }
                if(request!=generation && currentCoroutineContext().isActive)requestTiming.finish(
                    PreviewDiagnosticContext(diagnosticToken,request,diagnosticFingerprint,PreviewFrameKind.QUICK),
                    if(mutable.value.photo!==activePhoto)PreviewTimingTerminal.STALE_SOURCE else PreviewTimingTerminal.STALE_GENERATION,
                    if(mutable.value.photo!==activePhoto)PreviewDisposition.STALE_SOURCE else PreviewDisposition.STALE_GENERATION)
                if(activePresentationRequest==request)activePresentationRequest=null
                if(request==generation) mutable.value=mutable.value.copy(previewRefining=false,updating=if(!currentCoroutineContext().isActive)false else mutable.value.updating)
            }
        }
        val completedJob=renderJob
        completedJob?.invokeOnCompletion { cause ->
            if(cause is CancellationException)requestTiming.finish(
                PreviewDiagnosticContext(diagnosticToken,request,diagnosticFingerprint,PreviewFrameKind.QUICK),
                PreviewTimingTerminal.CANCELLED,PreviewDisposition.CANCELLED)
            // Completion can run on a worker during cancellation. Drain on Main, and never
            // let an old job steal a replacement job's mailbox or resurrect a cancelled editor.
            viewModelScope.launch {
                if(renderJob!==completedJob || previewSchedulerClosed)return@launch
                renderJob=null
                val pending=pendingScientificRender
                if(pending==null){resumeDeferredRefinement();return@launch}
                pendingScientificRender=null
                if(mutable.value.photo!==pending.photo)return@launch
                // A second slider can start while the first slider's last edit is waiting.
                scheduleRender(pending.settled,pending.presentationOnly,pending.requestRefinement,pending.inputStarted,
                    skipScienceDebounce=debounceElapsed && !enteredScience,drag=pending.drag,
                    earlyStart=pending.stockLead,choice=pending.choice,drained=true,
                    queuedMoveAt=if(enteredScience && !settled && drag!=null && drag===pending.drag &&
                        !needsRawRedevelop && !effectivePresentationOnly)pending.firstMoveAt else null)
            }
        }
    }
    fun retry() { if(mutable.value.busy==null)scheduleRender() }
    fun export(format:ExportFormat,maxEdge:Int?=null,quality:Int=95,outputColorSpace:String="sRGB")=startExport(format,maxEdge,quality,outputColorSpace)
    fun exportOriginal(format:ExportFormat,quality:Int=95,outputColorSpace:String="sRGB")=startExport(format,null,quality,outputColorSpace)
    fun exportLive(kind:dev.filmroom.effects.EffectKind,quality:dev.filmroom.effects.EffectExportQuality)=
        startExport(ExportFormat.PNG,null,100,"sRGB",kind,quality)
    fun exportOriginalPng()=exportOriginal(ExportFormat.PNG)
    // Capturing is the only editor-owned part. A queued job never belongs to this ViewModel.
    internal var beginExportIntake:()->java.io.Closeable = {dev.filmroom.export.ExportQueue.beginIntake(getApplication<Application>())}
    internal var submitExport: suspend (PhotoSource,EditorState,ExportFormat,Int?,Int,Bitmap?,((()->Unit)->Unit),()->Unit)->Unit = { source,params,format,edge,quality,thumbnail,onAccepted,onDurable ->
        val queue=withContext(Dispatchers.IO){dev.filmroom.export.ExportQueue.get(getApplication<Application>())}
        queue.enqueue(source,params,format,edge,quality,thumbnail,
            onAccepted={job->onAccepted{queue.requestCancel(job.id)}},onEnqueued={onDurable()})
    }
    /** Freeze the ordered selection while still in the foreground. One service lease
     * covers the whole intake; each child has its own durable input and render state. */
    internal fun exportSelection(ids: Set<String>, format: ExportFormat, edge: Int?, quality: Int, space: String) {
        val state = mutable.value
        if (!state.canExport || ids.isEmpty() || format !in availableExportFormats ||
            quality !in 1..100 || space !in setOf("sRGB", "Display P3", "Adobe RGB (1998)")) return
        val selection = batchPhotos.filter { it.id in ids }
        if (selection.size != ids.size) return
        if (selection.size == 1 && selection.first().id == currentPhotoId) {
            startExport(format, selection.first().edgeFor(edge), quality, space)
            return
        }
        val clickNanos = System.nanoTime()
        stopSwitch()
        detailInvalidator?.invoke()
        val preparing = dev.filmroom.i18n.UiMessage.of(R.string.text_be0d9af082d8)
        mutable.value = state.copy(exporting = true, cancelling = false, busyUi = preparing, batchIntake = true, batchThumbnail = selection.first().thumbnail,
            busy = preparing.render(), exportProgress = ExportDisplayProgress(1),
            messageUi = null, message = null, messageIsDiagnostic = false, messageAttempt = state.messageAttempt + 1)
        val cancellation = PendingExportCancellation().also { intakeCancellation = it }
        val batchId = if (selection.size > 1) java.util.UUID.randomUUID().toString() else null
        operationJob = viewModelScope.launch {
            var intake: java.io.Closeable? = null
            var queue: dev.filmroom.export.ExportQueue? = null
            var accepted = 0
            var stopped = false
            var failure: Exception? = null
            try {
                intake = beginExportIntake()
                val token = (intake as? dev.filmroom.export.ExportQueue.IntakeLease)?.generation
                    ?: dev.filmroom.export.ExportQueue.currentGeneration()
                val q = withContext(Dispatchers.IO) { dev.filmroom.export.ExportQueue.get(getApplication<Application>()) }
                queue = q
                withContext(dev.filmroom.export.ExportIntakeGeneration(token, clickNanos)) {
                    for ((i, photo) in selection.withIndex()) {
                        ensureActive()
                        if (cancellation.requested || (batchId != null && q.isBatchCancelled(batchId))) {
                            stopped = true
                            break
                        }
                        mutable.value = mutable.value.copy(busyUi = null, batchThumbnail = photo.thumbnail,
                            busy = preparing.render() + "  " + (i + 1) + " / " + selection.size)
                        val params = photo.parameters.copy(outputColorSpace = space,
                            outputGamut = photo.parameters.outputGamut && space == "sRGB")
                        val tag = batchId?.let { dev.filmroom.export.BatchTag(it, i, selection.size) }
                        try {
                            // A background photo may have received RAW corrections through sync
                            // without ever being opened. Capture the corrected spool, not stale RGB.
                            val original = photo.source
                            val developed = if (original.rawProfileCorrections != null &&
                                original.rawProfileCorrections != params.profileCorrections)
                                repository.redevelopRaw(original, params.profileCorrections, 152) else null
                            try {
                                val source = developed?.source ?: original
                                val thumbnail = developed?.preview ?: photo.originalThumbnail
                                q.enqueue(source, params, format, photo.edgeFor(edge), quality, thumbnail,
                                    onAccepted = { job -> cancellation.accepted { q.requestCancel(job.id) } },
                                    batch = tag)
                                accepted++
                            } finally {
                                developed?.let {
                                    it.preview.recycle()
                                    it.source.discardVariantSpoolWhenUnused()
                                }
                            }
                        } catch (c: CancellationException) { throw c }
                        catch (e: Exception) { failure = e }
                    }
                }
            } catch (c: CancellationException) {
                stopped = true
                throw c
            } catch (e: Exception) {
                failure = e
            } catch (_: OutOfMemoryError) {
                failure = PhotoException(PhotoException.Reason.TOO_LARGE,
                    dev.filmroom.i18n.UiMessage.of(R.string.text_aeb3f82f0b35))
            } finally {
                val q = queue
                if (batchId != null && q != null) {
                    stopped = stopped || q.isBatchCancelled(batchId)
                    try {
                        if (cancellation.requested) runCatching { q.cancelBatch(batchId) }
                    } finally { q.finishBatchIntake(batchId) }
                }
                intake?.close()
                if (intakeCancellation === cancellation) intakeCancellation = null
                val reason = (failure as? PhotoException)?.uiMessage ?: (failure as? EngineException)?.uiMessage
                val result = when {
                    stopped || cancellation.requested -> dev.filmroom.i18n.L10n.text(R.string.text_afb4ebeb2c42)
                    accepted == 0 && reason != null -> reason.render()
                    accepted == 0 -> dev.filmroom.i18n.L10n.text(R.string.text_11ee5fdc4a0b)
                    else -> dev.filmroom.i18n.L10n.text(R.string.batch_queued_result, accepted, selection.size)
                }
                if (accepted > 0 && !stopped && !cancellation.requested) mutableExportQueued.tryEmit(Unit)
                if (result != null) mutableBatchNotice.tryEmit(result)
                mutable.value = mutable.value.copy(busy = null, busyUi = null, exporting = false,
                    cancelling = false, exportProgress = null, message = null, messageUi = null, batchIntake = false, batchThumbnail = null)
                resumeDeferredRefinement()
            }
        }
    }
    private fun startExport(format:ExportFormat,maxEdge:Int?,quality:Int,outputColorSpace:String,liveEffect:dev.filmroom.effects.EffectKind?=null,
                            liveExportQuality:dev.filmroom.effects.EffectExportQuality=dev.filmroom.effects.EffectExportQuality.ORIGINAL) {
        val snapshot=mutable.value
        if(!snapshot.canExport || format !in availableExportFormats)return
        if(outputColorSpace !in setOf("sRGB","Display P3","Adobe RGB (1998)"))return
        val clickNanos = System.nanoTime()
        stopSwitch()
        val exportParameters=snapshot.parameters.copy(outputColorSpace=outputColorSpace,
            outputGamut=snapshot.parameters.outputGamut&&outputColorSpace=="sRGB")
        detailInvalidator?.invoke()
        // Lock source lifetime synchronously, including repeated taps before launch dispatch.
        mutable.value=snapshot.copy(busyUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_be0d9af082d8),busy=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_be0d9af082d8),messageUi=null,messageIsDiagnostic=false,message=null,exporting=true,cancelling=false,
            exportProgress=ExportDisplayProgress(1),messageAttempt=snapshot.messageAttempt+1)
        val cancellation=PendingExportCancellation().also{intakeCancellation=it}
        operationJob=viewModelScope.launch {
            var result:String?=null
            var resultUi:dev.filmroom.i18n.UiMessage?=null
            var resultDiagnostic=false
            var intake:java.io.Closeable?=null
            val durable=java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                // Start the service during the foreground user action, before slow IO or decoding.
                intake=beginExportIntake()
                val generation=(intake as? dev.filmroom.export.ExportQueue.IntakeLease)?.generation ?: dev.filmroom.export.ExportQueue.currentGeneration()
                withContext(dev.filmroom.export.ExportIntakeGeneration(generation, clickNanos)){
                    if(liveEffect==null)submitExport(checkNotNull(snapshot.photo),exportParameters,format,maxEdge,quality,snapshot.original,cancellation::accepted){durable.set(true)}
                    else {
                        val queue=withContext(Dispatchers.IO){dev.filmroom.export.ExportQueue.get(getApplication<Application>())}
                        queue.enqueue(checkNotNull(snapshot.photo),exportParameters,format,null,quality,snapshot.original,
                            onAccepted={job->cancellation.accepted{queue.requestCancel(job.id)}},onEnqueued={durable.set(true)},liveEffect=liveEffect,
                            liveExportQuality=liveExportQuality)
                    }
                }
                resultUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_bb8990972dce);result=resultUi.render()
                if (durable.get() && !cancellation.requested) mutableExportQueued.tryEmit(Unit)
            } catch(c:CancellationException) {
                resultUi=dev.filmroom.i18n.UiMessage.of(when{cancellation.requested->dev.filmroom.R.string.text_afb4ebeb2c42;cancellation.wasAccepted||durable.get()->dev.filmroom.R.string.text_f9957f03a610;else->dev.filmroom.R.string.text_9f9e68d602d6})
                result=resultUi.render();throw c
            }
            catch(e:OutOfMemoryError){resultUi=dev.filmroom.i18n.UiMessage.of(if(durable.get())dev.filmroom.R.string.text_834295cc897b else dev.filmroom.R.string.text_aeb3f82f0b35);result=resultUi.render()}
            catch(e:Exception){
                resultUi=if(durable.get())dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_420e35e0302a) else (e as? EngineException)?.uiMessage ?: (e as? PhotoException)?.uiMessage ?: if(e !is PhotoException)dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_11ee5fdc4a0b)else null
                resultDiagnostic=resultUi==null && e is PhotoException
                result=resultUi?.render() ?: (e as? PhotoException)?.message
            }
            finally {intake?.close();if(intakeCancellation===cancellation)intakeCancellation=null;mutable.value=mutable.value.copy(busyUi=null,busy=null,messageUi=resultUi,messageIsDiagnostic=resultDiagnostic,message=result,exporting=false,cancelling=false,exportProgress=null);resumeDeferredRefinement()}
        }
    }
    init {
        // Keep init after all property initializers so immediate coroutines never observe uninitialized fields.
        // This observation belongs to the ViewModel, not the process-wide export queue.
        // Queue work continues after the editor is destroyed; its collector does not.
        viewModelScope.launch {
            dev.filmroom.engine.ExportWorkAdmissions.active.collect { active ->
                if(active){idlePrewarmer.stop(SpectralPrewarmResult.EXPORT);engine.trimRefinedStagesForExport()}else resumeDeferredRefinement()
            }
        }
        viewModelScope.launch {
            recoveryGate?.state?.first { recovery ->
                when(recovery){
                    StartupRecoveryGate.State.Running->mutable.value=mutable.value.copy(startupReady=false,recoveryFailed=false,busyUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_3d05fc7cf7e4),busy=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3d05fc7cf7e4),messageUi=null,messageIsDiagnostic=false,message=null)
                    is StartupRecoveryGate.State.Failed->mutable.value=mutable.value.copy(startupReady=false,recoveryFailed=true,busyUi=null,busy=null,messageUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_5ec95121dc94, recovery.report.failed),message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5ec95121dc94, recovery.report.failed))
                    is StartupRecoveryGate.State.Ready->mutable.value=mutable.value.copy(startupReady=false,recoveryFailed=false,busyUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_b3622bcacaaf),busy=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b3622bcacaaf),messageUi=null,messageIsDiagnostic=false,message=null)
                }
                recovery is StartupRecoveryGate.State.Ready
            }
            val report=repository.cleanupPendingExports()
            if(report.unresolved>0)mutable.value=mutable.value.copy(messageUi=dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_cd6fac59a752),message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_cd6fac59a752))
            restoreSession()
        }
    }
    override fun onCleared() {
        stopSwitch()
        // A closed editor releases decoded caches, not the private inputs still
        // referenced by its restart manifest. Explicit removal owns file deletion.
        for ((id, item) in entries) if (id != currentPhotoId) item.source.clearLinearPreview()
        entries.clear()
        idlePrewarmer.close();previewSchedulerClosed=true;parameterDrag=null;pendingScientificRender=null;pendingRefinement=null;generation++;renderJob?.cancel();engine.close();clearProcessedCache();mutable.value.photo?.clearLinearPreview();super.onCleared() }
}

/** Count only actual cleanup targets; absence is successful, failed deletion never advances done. */
internal suspend fun cleanupOwnedExportFiles(input:File,borrowed:Boolean,output:File?,onProgress:(Long,Long)->Unit):Boolean = withContext(NonCancellable) {
    val owned=buildList { if(!borrowed)add(input);output?.let(::add) }.distinct()
    val total=owned.size.toLong()
    var done=0L
    onProgress(done,total)
    for(file in owned){
        val removed=withContext(Dispatchers.IO){runCatching { !file.exists() || file.delete() || !file.exists() }.getOrDefault(false)}
        if(removed)done++
        onProgress(done,total)
    }
    done==total
}

/** Explicit cancel is different from leaving/destroying the Activity while acceptance finishes. */
internal class PendingExportCancellation {
    private val cancelRequested=java.util.concurrent.atomic.AtomicBoolean(false)
    private val acceptedFlag=java.util.concurrent.atomic.AtomicBoolean(false)
    private val action=java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
    val requested get()=cancelRequested.get()
    val wasAccepted get()=acceptedFlag.get()
    fun accepted(cancel:()->Unit){acceptedFlag.set(true);action.set(cancel);if(cancelRequested.get())action.getAndSet(null)?.invoke()}
    fun cancel(){cancelRequested.set(true);action.getAndSet(null)?.invoke()}
}
