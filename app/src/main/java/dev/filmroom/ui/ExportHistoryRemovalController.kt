package dev.filmroom.ui

import dev.filmroom.R
import dev.filmroom.i18n.L10n
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import dev.filmroom.export.*
import dev.filmroom.model.*
import kotlinx.coroutines.*

/** UI-owned serial operation; exact durable snapshots survive a pending system confirmation. */
internal class ExportHistoryRemovalController(private val activity:ComponentActivity,private val changed:()->Unit) {
    private var queue:ExportQueue?=null
    private var operation:ExportHistoryOperation?=null
    private var restoredId:String?=null
    private var consentResult:Pair<String,Boolean>?=null
    private var launcher:androidx.activity.result.ActivityResultLauncher<IntentSenderRequest>?=null
    private var launcherId:String?=null
    private var task:Job?=null
    private var chooser:AlertDialog?=null
    private var failures=false
    var singleRemovalId:String?=null;private set
    fun consumedRemovalAnimation(id:String){if(singleRemovalId==id)singleRemovalId=null}
    var busy=false;private set
    private val preferences by lazy{ExportHistoryPreferences(activity)}
    private val media by lazy{ExportMediaDeletionCoordinator(activity.applicationContext)}
    private fun registerConsent(id:String){
        if(launcherId==id)return
        launcher?.unregister();launcherId=id
        launcher=activity.activityResultRegistry.register("export-history-consent-$id",ActivityResultContracts.StartIntentSenderForResult()){result->
            if((operation?.id ?: restoredId)==id){
                consentResult=id to (result.resultCode==Activity.RESULT_OK)
                if(queue!=null)activity.lifecycleScope.launch{task?.join();resumeConsent()}
            }
        }
    }
    private fun toast(key:HistoryText,vararg args:Any){Toast.makeText(activity,key.text(activity,*args),Toast.LENGTH_LONG).show()}
    fun restore(state:Bundle?){restoredId=state?.getString("history-operation");restoredId?.let(::registerConsent);busy=false}
    fun save(state:Bundle){(operation?.takeIf{it.status=="awaiting-consent"}?.id ?: restoredId)?.let{state.putString("history-operation",it)}}
    fun attach(value:ExportQueue){queue=value;if(consentResult!=null)resumeConsent()else{busy=false;changed()}}
    fun close(changingConfiguration:Boolean){
        chooser?.dismiss();chooser=null
        launcher?.unregister();launcher=null;launcherId=null
        // A real system result is needed to resume. Never replay a photo delete on startup.
        if(!changingConfiguration || operation?.status!="awaiting-consent"){
            task?.cancel()
            operation?.let{queue?.store?.releaseHistory(it)}
        }
    }
    fun request(action:ExportHistoryAction,snapshots:List<ExportHistorySnapshot>,preview:Bitmap?=null,
                batch:BatchQueueRow?=null){
        if(busy || chooser?.isShowing==true)return
        restoredId?.let{abandoned->
            // A lost OS callback is not approval and must not lock out a fresh explicit action.
            restoredId=null;consentResult=null;launcher?.unregister();launcher=null;launcherId=null;busy=true;changed()
            task=activity.lifecycleScope.launch{
                try{withContext(NonCancellable+Dispatchers.IO){queue?.store?.readHistoryOperation(abandoned)?.let{old->queue?.store?.releaseHistory(old);queue?.store?.updateHistoryOperation(old.copy(status="abandoned"))}}}
                catch(_:Exception){toast(HistoryText.INTERRUPTED)}
                finally{busy=false;changed()}
                request(action,snapshots,preview,batch)
            };return
        }
        if(snapshots.isEmpty()){toast(HistoryText.PROTECTED);return}
        // An entirely cancelled/failed batch has no saved photos to offer for deletion.
        val saved=if(batch?.saved==0) ExportHistoryMode.RECORDS_ONLY else preferences.get(action)
        val warnRetry=batch?.canRetry ?: snapshots.any{it.state==ExportJobState.FAILED}
        // A remembered mode is only a default, never consent for this deletion.
        chooser=showHistoryPrompt(activity,action,warnRetry,snapshots.size,saved,
            snapshots.singleOrNull(),preview,batch){mode,remember->
            if(remember){try{preferences.set(action,mode)}catch(_:Exception){toast(HistoryText.SAVE_FAILED);return@showHistoryPrompt}}
            start(action,snapshots,mode==ExportHistoryMode.RECORDS_AND_PHOTOS,batch?.tag?.id)
        }.also{dialog->dialog.setOnDismissListener{if(chooser===dialog)chooser=null}}
    }
    private fun start(action:ExportHistoryAction,snapshots:List<ExportHistorySnapshot>,deletePhotos:Boolean,batchId:String?){
        singleRemovalId=if(action==ExportHistoryAction.SINGLE && batchId==null)snapshots.singleOrNull()?.id else null
        val q=queue ?: return;busy=true;failures=false;changed()
        task=activity.lifecycleScope.launch {
            try{
                withContext(NonCancellable){operation=q.beginHistoryRemoval(snapshots,deletePhotos)}
                currentCoroutineContext().ensureActive()
                val incomplete = operation!!.targets.size != snapshots.size
                // A changed group must be confirmed again in its entirety. Never start a
                // partial group deletion because one member became busy during the prompt.
                if (batchId != null && (incomplete || batchId in q.batchIntakes.value ||
                        q.jobs.value.count { it.batch?.id == batchId } != snapshots.size)) {
                    failures=true
                    toast(HistoryText.PROTECTED)
                    return@launch
                }
                if(incomplete){failures=true;toast(HistoryText.PROTECTED)}
                process()
            }catch(c:CancellationException){throw c}
            catch(_:Exception){failures=true;toast(HistoryText.FAILED);finish()}
            finally{if(operation?.status!="awaiting-consent" && busy)finish()}
        }
    }
    private suspend fun write(value:ExportHistoryOperation){withContext(Dispatchers.IO){queue!!.store.updateHistoryOperation(value)};operation=value}
    private suspend fun outcome(snapshot:ExportHistorySnapshot,value:String){val op=operation!!;write(op.copy(outcomes=op.outcomes+(snapshot.id to value),status="running",consentUri=null,consentKind=null))}
    private suspend fun process(){
        val q=queue ?: return
        while(true){
            val op=operation ?: return;val snapshot=op.remaining.firstOrNull() ?: break
            if(!q.store.historyMatches(snapshot)){failures=true;toast(HistoryText.PROTECTED);outcome(snapshot,"changed");continue}
            val job=q.store.get(snapshot.id)
            if(!op.deletePhotos || job?.archivedHistory==true){
                if(q.removeHistoryRecord(op,snapshot))outcome(snapshot,"record-removed")else{failures=true;toast(HistoryText.PROTECTED);outcome(snapshot,"changed")}
                continue
            }
            // A cancelled or failed batch item can still have a staging URI. It is
            // not a published photo, even if the provider still recognizes the URI.
            if (job?.batch != null && snapshot.state != ExportJobState.COMPLETED) {
                removeRecordOnly(snapshot, unverified=false)
                continue
            }
            val uris=snapshot.outputUris
            if(snapshot.livePublishedUris.isNotEmpty() && !snapshot.validLiveAssets()) {
                removeRecordOnly(snapshot);continue
            }
            val uri=uris.firstOrNull{it !in op.deletedUris}
            if(uri==null && uris.isNotEmpty()) {
                completeDeletedRecord(snapshot);continue
            }
            if(uri==null){
                removeRecordOnly(snapshot);continue
            }
            val result=media.delete(uri,snapshot.exportMillis,snapshot.outputNameFor(uri),snapshot.livePublishedUris.isNotEmpty())
            if(!handle(snapshot,uri,result))return
        }
        finish()
    }
    private suspend fun handle(snapshot:ExportHistorySnapshot,uri:String,result:ExportMediaDeletionResult):Boolean {
        if(queue==null)return false;val op=operation ?: return false
        when(result){
            ExportMediaDeletionResult.Deleted->{
                // Persist each member before continuing; a pair is complete only after both assets.
                write(op.copy(deletedUris=(op.deletedUris+uri).distinct(),status="running",consentUri=null,consentKind=null))
                if(snapshot.outputUris.all{it in operation!!.deletedUris})completeDeletedRecord(snapshot)
            }
            ExportMediaDeletionResult.Missing->{
                // An empty provider result proves this exact asset absent. This is safe for
                // ordinary outputs too; never search by name for a moved/replacement photo.
                write(op.copy(deletedUris=(op.deletedUris+uri).distinct(),status="running",consentUri=null,consentKind=null))
                if(snapshot.outputUris.all{it in operation!!.deletedUris})completeDeletedRecord(snapshot)
            }
            is ExportMediaDeletionResult.Failed->{
                if(result.reason in setOf(ExportMediaDeletionFailure.INVALID_URI,ExportMediaDeletionFailure.UNVERIFIED_IDENTITY,ExportMediaDeletionFailure.INACCESSIBLE)) {
                    // User confirmed removing the record. Inability to verify/access media is
                    // NOT evidence of deletion: stop touching assets and remove only private data.
                    removeRecordOnly(snapshot)
                    return true
                }
                failures=true
                toast(when(result.reason){ExportMediaDeletionFailure.CANCELLED->HistoryText.DENIED;ExportMediaDeletionFailure.INVALID_URI,ExportMediaDeletionFailure.UNVERIFIED_IDENTITY->HistoryText.MISSING;else->HistoryText.FAILED})
                outcome(snapshot,result.reason.name)
                if(result.reason==ExportMediaDeletionFailure.CANCELLED){finish();return false}
            }
            is ExportMediaDeletionResult.NeedsConsent->{
                write(op.copy(status="awaiting-consent",consentUri=uri,consentKind=result.kind.name))
                registerConsent(op.id);launcher!!.launch(IntentSenderRequest.Builder(result.sender).build());return false
            }
        }
        return true
    }
    private suspend fun removeRecordOnly(snapshot:ExportHistorySnapshot, unverified:Boolean=true) {
        val q=queue ?: return
        write(operation!!.copy(status="record-only:${snapshot.id}",consentUri=null,consentKind=null))
        if(q.removeHistoryRecord(operation!!,snapshot))outcome(snapshot,if(unverified)"record-only-unverified" else "record-removed")
        else{failures=true;toast(HistoryText.PROTECTED);outcome(snapshot,"changed")}
    }
    private suspend fun completeDeletedRecord(snapshot:ExportHistorySnapshot) {
        val q=queue ?: return
        write(operation!!.copy(status="photo-deleted:${snapshot.id}",consentUri=null,consentKind=null))
        if(q.removeHistoryRecord(operation!!,snapshot))outcome(snapshot,"photo-and-record-removed")
        else{failures=true;toast(HistoryText.PROTECTED);outcome(snapshot,"changed")}
    }
    private fun resumeConsent(){
        if(task?.isActive==true)return
        val received=consentResult ?: return;val q=queue ?: return;consentResult=null
        if(received.first!=(operation?.id ?: restoredId))return
        val granted=received.second;busy=true;changed()
        task=activity.lifecycleScope.launch {
            try{
                val op=operation ?: restoredId?.let{withContext(Dispatchers.IO){q.store.readHistoryOperation(it)}}
                restoredId=null
                operation=op
                val reserved=op!=null && withContext(NonCancellable){q.restoreHistoryReservation(op)}
                currentCoroutineContext().ensureActive()
                if(!reserved){toast(HistoryText.INTERRUPTED);finish();return@launch}
                checkNotNull(op)
                val snapshot=op.remaining.firstOrNull{op.consentUri in it.outputUris} ?: error("No matching consent snapshot")
                val kind=ExportMediaDeletionConsentKind.valueOf(checkNotNull(op.consentKind))
                val uri=checkNotNull(op.consentUri)
                if(handle(snapshot,uri,media.resume(uri,snapshot.exportMillis,snapshot.outputNameFor(uri),kind,granted,snapshot.livePublishedUris.isNotEmpty())))process()
            }catch(c:CancellationException){throw c}
            catch(_:Exception){failures=true;toast(HistoryText.FAILED);finish()}
            finally{if(operation?.status!="awaiting-consent" && busy)finish()}
        }
    }
    private suspend fun finish(){
        val op=operation
        if(op!=null){
            try{withContext(NonCancellable+Dispatchers.IO){queue?.store?.updateHistoryOperation(op.copy(status="finished",consentUri=null,consentKind=null))}}
            catch(_:Exception){failures=true}
            finally{queue?.store?.releaseHistory(op)}
            val removed=op.outcomes.values.count{it=="record-removed" || it=="photo-and-record-removed" || it=="record-only-unverified"}
            if(!failures && removed>0)toast(if("record-only-unverified" in op.outcomes.values)HistoryText.DONE_RECORD_ONLY_FALLBACK else HistoryText.DONE,removed)
        }
        operation=null;restoredId=null;launcher?.unregister();launcher=null;launcherId=null;busy=false;changed()
    }
}

private fun historyTitle(action:ExportHistoryAction,count:Int) = when {
    action==ExportHistoryAction.SINGLE -> HistoryText.SINGLE_TITLE
    count==1 -> HistoryText.CLEAR_ONE_TITLE
    else -> HistoryText.CLEAR_TITLE
}

private fun removalLabel(action: ExportHistoryAction, photos: Boolean) = L10n.text(when {
    action==ExportHistoryAction.CLEAR && photos -> R.string.flow_clear_photos
    action==ExportHistoryAction.CLEAR -> R.string.flow_clear_records
    photos -> R.string.flow_photos
    else -> R.string.flow_records
})

private fun AlertDialog.showRemovalSheet(title: String, body: View): AlertDialog {
    presentSheet(title,body)
    getButton(AlertDialog.BUTTON_POSITIVE).apply {
        background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x25ffffff),
            sheetSurface(context,0xff512d27.toInt()),null)
        setTextColor(0xffffb6a1.toInt())
    }
    return this
}

private fun removalSubject(activity: ComponentActivity, ui: ExportPanelViews, body: LinearLayout,
                           action: ExportHistoryAction, count: Int, record: ExportHistorySnapshot?, preview: Bitmap?,
                           batch: BatchQueueRow?) {
    if (batch != null) {
        body.addView(ui.label(activity.getString(R.string.batch_queue_records, count, batch.saved),16f))
        return
    }
    if (action==ExportHistoryAction.CLEAR) {
        body.addView(ui.label(L10n.text(R.string.flow_records_count,count),16f))
        body.addView(ui.hint(L10n.text(R.string.flow_active_safe)))
        return
    }
    if (record==null) return
    val lead=ui.lead()
    val label=L10n.text(R.string.flow_history)
    lead.title.text=record.outputName?.takeIf { it.isNotBlank() } ?: label
    lead.description.text=listOfNotNull(
        label.takeUnless { it==lead.title.text.toString() },
        record.exportMillis?.let { java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM,
            java.util.Locale.forLanguageTag(L10n.language(activity))).format(java.util.Date(it)) }
    ).joinToString(" · ")
    if (lead.description.text.isEmpty()) lead.description.visibility=View.GONE
    body.addView(lead.root)
    // Do not reopen a MediaStore URI here. Archive identity and access checks belong to the queue.
    lead.show(preview)
}

/** Remembering a scope does not bypass the next confirmation. */
internal fun showHistoryPrompt(activity:ComponentActivity,action:ExportHistoryAction,hasFailures:Boolean,count:Int,
        mode:ExportHistoryMode,record:ExportHistorySnapshot?=null,preview:Bitmap?=null,
        batch:BatchQueueRow?=null,onConfirm:(ExportHistoryMode,Boolean)->Unit):AlertDialog {
    if (mode==ExportHistoryMode.ASK) return showHistoryChoice(activity,action,hasFailures,count,record=record,preview=preview,batch=batch,onConfirm=onConfirm)
    val ui=ExportPanelViews(activity)
    val title=if(batch!=null) activity.getString(R.string.batch_queue_delete) else historyTitle(action,count).text(activity)
    val photos=mode==ExportHistoryMode.RECORDS_AND_PHOTOS
    val scope=if(photos) HistoryText.CONFIRM_PHOTOS else HistoryText.CONFIRM_RECORDS
    val body=ui.column()
    removalSubject(activity,ui,body,action,count,record,preview,batch)
    body.addView(ui.label(scope.text(activity,count),15f))
    if (hasFailures) body.addView(ui.hint(if(batch!=null) activity.getString(R.string.batch_queue_retry_warning) else HistoryText.RETRY_WARNING.text(activity)))
    return AlertDialog.Builder(activity).setTitle(title)
        .setNegativeButton(HistoryText.CANCEL.text(activity),null)
        .setPositiveButton(removalLabel(action,photos)) { dialog,_ ->
            (dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).haptic(Haptic.CONFIRM)
            onConfirm(mode,false)
        }.create().showRemovalSheet(title,body)
}

internal fun showHistoryChoice(activity:ComponentActivity,action:ExportHistoryAction,hasFailures:Boolean,count:Int=1,
        initialMode:ExportHistoryMode=ExportHistoryMode.ASK,record:ExportHistorySnapshot?=null,preview:Bitmap?=null,
        batch:BatchQueueRow?=null,onConfirm:(ExportHistoryMode,Boolean)->Unit):AlertDialog {
    val ui=ExportPanelViews(activity)
    val title=if(batch!=null) activity.getString(R.string.batch_queue_delete) else historyTitle(action,count).text(activity)
    val body=ui.column()
    removalSubject(activity,ui,body,action,count,record,preview,batch)
    val only=ui.choice(removalLabel(action,false))
    val both=ui.choice(L10n.text(R.string.flow_also_delete))
    val group=RadioGroup(activity).apply {
        addView(only)
        addView(ui.line())
        addView(both)
        check(if (initialMode==ExportHistoryMode.RECORDS_AND_PHOTOS) both.id else only.id)
    }
    body.addView(group)
    val note=ui.hint("")
    body.addView(note)
    if (hasFailures) body.addView(ui.hint(if(batch!=null) activity.getString(R.string.batch_queue_retry_warning) else HistoryText.RETRY_WARNING.text(activity)))
    val remember=CheckBox(activity).apply {
        text=HistoryText.REMEMBER.text(activity)
        textSize=14f;minHeight=ui.dp(48);setTextColor(ui.ink)
        buttonTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(ui.accent,ui.muted))
        tag="history-remember"
    }
    val hint=ui.hint(L10n.text(R.string.flow_remember)).apply {
        visibility=View.GONE; tag="history-remember-hint"
    }
    remember.setOnCheckedChangeListener { _,checked -> hint.visibility=if (checked) View.VISIBLE else View.GONE }
    body.addView(remember)
    body.addView(hint)
    val dialog=AlertDialog.Builder(activity).setTitle(title)
        .setNegativeButton(HistoryText.CANCEL.text(activity),null)
        .setPositiveButton(removalLabel(action,both.isChecked)) { current,_ ->
            (current as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).haptic(Haptic.CONFIRM)
            onConfirm(if(both.isChecked) ExportHistoryMode.RECORDS_AND_PHOTOS else ExportHistoryMode.RECORDS_ONLY,remember.isChecked)
        }.create().showRemovalSheet(title,body)
    fun refresh(photos:Boolean) {
        note.text=L10n.text(if(photos) R.string.flow_safe else R.string.flow_keep)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).text=removalLabel(action,photos)
    }
    group.setOnCheckedChangeListener { _,id -> refresh(id==both.id) }
    refresh(both.isChecked)
    return dialog
}
