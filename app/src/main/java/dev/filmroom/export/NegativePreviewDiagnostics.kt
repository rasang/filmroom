package dev.filmroom.export

import dev.filmroom.diagnostics.*
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** No path, token, picture or exception text is serialized. One terminal at most per attempt. */
internal class NegativePreviewTerminalGate {
    private val emitted=AtomicBoolean(false)
    fun claim(value:NegativePreviewOutcome):NegativePreviewOutcome?=if(emitted.compareAndSet(false,true))value else null
    companion object {
        fun resolve(ready:Boolean,statuses:List<String?>,jobTerminal:Boolean,cancelled:Boolean=false):NegativePreviewOutcome? {
            if(ready)return NegativePreviewOutcome.SUCCESS
            if(cancelled)return NegativePreviewOutcome.CANCELLED
            if(!jobTerminal)return null // exact producer may not exist until final density harvest
            val observed=statuses.filterNotNull()
            if(observed.isEmpty() || observed.any{it=="pending" || NegativeProducerStatus.fromFile(it)==null})return null
            if(observed.all{it=="not_applicable"})return NegativePreviewOutcome.NOT_APPLICABLE
            if(observed.any{it=="failed" || it=="ready"})return NegativePreviewOutcome.FAILURE // ready without valid image
            if(observed.any{it.startsWith("skipped_")})return NegativePreviewOutcome.BUDGET_SKIP
            return NegativePreviewOutcome.CANCELLED
        }
    }
}
/** Collect both producer states and readiness while the same attempt owns
 * the directory. No file may be consulted after cleanup has started. */
internal data class NegativeObservation(val ready:Boolean,val statuses:List<String?>) {
    companion object {
        fun capture(dir:File,token:String,
            selected:()->Boolean={NegativePreviewStore.select(dir)!=null}):NegativeObservation? {
            if(ScanPreviewStore.token(dir)!=token)return null
            val statuses=NegativePreviewStore.producerStatuses(dir,token)
            val ready=selected()
            if(ScanPreviewStore.token(dir)!=token)return null
            return NegativeObservation(ready,statuses)
        }
    }
}
internal class NegativePreviewDiagnostics(private val dir:File,private val token:String,
    private val attempt:Long,private val width:Int,private val height:Int) {
    init { synchronized(draws) { draws[token] = Draw(attempt) } }
    private val gate=NegativePreviewTerminalGate()
    private val terminal=AtomicBoolean(false)
    private val done=AtomicBoolean(false)
    private val watcher=scope.launch {
        // Reuse the optional producer's existing grace; never wait on export completion.
        val start=android.os.SystemClock.elapsedRealtime()
        while(isActive && !done.get() && android.os.SystemClock.elapsedRealtime()-start<=NegativePreviewStore.PENDING_GRACE_MS) {
            observe()
            if(ScanPreviewStore.token(dir)!=token)break
            delay(1000)
        }
        // A stalled/pending producer is unknown, not an invented failure.
    }
    private fun observe(cancel:Boolean=false) {
        if(done.get())return
        val snapshot=runCatching{NegativeObservation.capture(dir,token)}.getOrNull()
            ?: if(cancel)NegativeObservation(false,emptyList()) else return
        val value=NegativePreviewTerminalGate.resolve(snapshot.ready,snapshot.statuses,terminal.get(),cancel) ?: return
        val result=gate.claim(value) ?: return
        done.set(true)
        // Claim synchronously before the queue can clear or reuse this job directory.
        // Only the journal write is asynchronous.
        val details=NegativePreviewDetails(NegativeProducerStatus.fromFile(snapshot.statuses.getOrNull(0)),
            NegativeProducerStatus.fromFile(snapshot.statuses.getOrNull(1)))
        scope.launch {
            val id=Diagnostics.begin(Operation.PREVIEW_PRESENTATION,SafeInfo(negativePreviewOutcome=result,
                negativePreviewDetails=details,exportAttempt=attempt,width=width,height=height))
            Diagnostics.end(id,when(result){NegativePreviewOutcome.CANCELLED->Outcome.CANCELLED;NegativePreviewOutcome.FAILURE->Outcome.FAILED;else->Outcome.SUCCESS})
        }
    }
    fun jobTerminal() {
        terminal.set(true)
        observe()
    }
    fun cancel() = observe(cancel=true)
    companion object {
        private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        private class Draw(val attempt:Long,val seen:MutableSet<NegativeFrame> = mutableSetOf())
        private val draws=object:LinkedHashMap<String,Draw>(256,.75f,true) {
            override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Draw>?)=size>256
        }
        /** Positive evidence from onDraw only. File readiness, decoding and
         * the first zero-alpha fade frame do not prove a visible preview. */
        fun drawn(token:String,file:File) {
            val frame=when(file.name){
                "negative-preview-early-$token.png" -> NegativeFrame.EARLY
                "negative-preview-$token.png" -> NegativeFrame.EXACT
                "negative-preview.png" -> NegativeFrame.LEGACY
                else -> return
            }
            val attempt=synchronized(draws) { draws[token]?.takeIf{it.seen.add(frame)}?.attempt } ?: return
            scope.launch {
                val id=Diagnostics.begin(Operation.PREVIEW_PRESENTATION,SafeInfo(
                    exportAttempt=attempt,negativePreviewDetails=NegativePreviewDetails(drawn=frame)))
                Diagnostics.end(id,Outcome.SUCCESS)
            }
        }
    }
}
