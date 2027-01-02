package dev.filmroom.engine

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Identity exists only during the selected import/restore. Neither a different
 * decode, a film-card press nor a preview inherits this overlap permission. */
internal class ImportPrewarmWindow : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ImportPrewarmWindow>
}

/** Admission estimates, not allocator caps or a guarantee against Android killing the process. */
data class NativeMemorySnapshot(val availableBytes:Long,val thresholdBytes:Long,val lowMemory:Boolean,
    val totalBytes:Long=0L,val lowRamDevice:Boolean=false)
class NativeWorkUnavailable:Exception("Native working-memory admission unavailable")
/** Full peak + safety are prepaid; a run borrows only one worker slot. */
interface RetainedNativeWork:AutoCloseable {
    suspend fun <T> run(memory:()->NativeMemorySnapshot,work:suspend ()->T):T
}

/** Shared by engine and codec callers. Only heavyweight JNI work holds a lease; planning never does. */
object NativeWorkReservations {
    internal const val SAFETY_BYTES=16L*NativeMemoryPolicy.MIB
    internal const val MAX_ESTIMATE_BYTES = 2L * 1024 * NativeMemoryPolicy.MIB
    private val limiter = NativeWorkLimiter { !ExportWorkAdmissions.prewarmBlocked }
    internal val idleChanges get() = limiter.idleChanges
    internal fun notifyPicker() {
        if (!ExportWorkAdmissions.prewarmBlocked) idleChanges.changed()
    }
    /** Read-only retry gate; does not raise capacity or alter reservation accounting. */
    fun detailRetryIdle():Boolean=limiter.activeCount()==0
    fun preemptIdle()=limiter.preemptIdle()
    internal suspend fun awaitIdle(timeoutMs:Long)=limiter.awaitIdle(timeoutMs)
    internal suspend fun awaitIdle()=limiter.awaitIdle()
    internal fun originalPatchBudget(memory:NativeMemorySnapshot)=limiter.originalPatchBudget(memory)
    internal fun canKeepInputsForDetail(memory:NativeMemorySnapshot)=limiter.canKeepInputsForDetail(memory)
    internal fun stagedZoomBudgetMiB(memory:NativeMemorySnapshot,requested:Int,compact:Boolean=false,pinnedBytes:Long=0L)=limiter.stagedZoomBudgetMiB(memory,requested,compact,pinnedBytes)
    internal fun zoomSample(memory:NativeMemorySnapshot,budget:Int)=limiter.zoomSample(memory,budget)
    internal fun originalPatchBudgetForOpen(memory:NativeMemorySnapshot,owner:OriginalReuseOwner)=
        limiter.originalPatchBudgetForOpen(memory,owner)
    suspend fun <T:Any> tryRunIdle(estimatedBytes:Long,memory:()->NativeMemorySnapshot,onPreempt:()->Unit,
        minimumSpareBytes:Long=0L,busyAsFailure:Boolean=false,work:suspend ()->T):T? =
        limiter.tryRunIdle(estimatedBytes,memory(),onPreempt,minimumSpareBytes,busyAsFailure,work=work)
    internal suspend fun <T:Any> tryRunZoom(bytes:Long,memory:NativeMemorySnapshot,onPreempt:()->Unit,
        spare:Long,input:ZoomInputHandoff?,work:suspend ()->T):T?=
        limiter.tryRunIdle(bytes,memory,onPreempt,spare,busyAsFailure=true,input=input,work=work)
    val unavailableMemory=NativeMemorySnapshot(0,0,true)
    fun snapshot(context:Context):NativeMemorySnapshot {
        val manager=context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info=ActivityManager.MemoryInfo();manager.getMemoryInfo(info)
        return NativeMemorySnapshot(info.availMem,info.threshold,info.lowMemory,info.totalMem,manager.isLowRamDevice)
    }
    suspend fun <T> run(estimatedBytes:Long,memory:()->NativeMemorySnapshot,work:suspend ()->T):T = limiter.run(estimatedBytes,memory,work)
    internal fun <T : Any> tryRunOptional(estimatedBytes: Long, memory: NativeMemorySnapshot, work: () -> T): T? =
        limiter.tryRunOptional(estimatedBytes, memory, work)
    /** Passive contexts consume bytes, never worker slots. Admission fails instead of waiting on itself. */
    fun retainForDetail(estimatedBytes:Long,memory:()->NativeMemorySnapshot,onPressure:(()->Unit)?=null):RetainedNativeWork = limiter.retainForWork(estimatedBytes,memory(),onPressure)
    fun retain(estimatedBytes:Long,memory:()->NativeMemorySnapshot,onPressure:(()->Unit)?=null):AutoCloseable = limiter.retain(estimatedBytes,memory(),onPressure)
    internal fun retainWithHeadroom(bytes:Long,memory:NativeMemorySnapshot,minimumSpareBytes:Long,
        onPressure:(()->Unit)?=null):AutoCloseable = limiter.retainWithHeadroom(bytes,memory,minimumSpareBytes,onPressure)
    internal fun retainInput(bytes:Long,memory:NativeMemorySnapshot,minimumSpareBytes:Long,
        onPressure:()->Unit):AutoCloseable = limiter.retainWithHeadroom(bytes,memory,minimumSpareBytes,onPressure,disposable=true)
    internal fun retainOriginalCache(bytes:Long,memory:NativeMemorySnapshot,minimumSpareBytes:Long,
        onPressure:()->Unit):AutoCloseable = limiter.retainOriginalCache(bytes,memory,minimumSpareBytes,onPressure)
    fun previewEstimate(width:Int,height:Int):Long {
        require(width in 1..NativeMemoryPolicy.DETAIL_PREVIEW_EDGE && height in 1..NativeMemoryPolicy.DETAIL_PREVIEW_EDGE)
        // Matches native MEMORY_FIXED_ESTIMATE_BYTES + MEMORY_ESTIMATE_BYTES_PER_PIXEL.
        // Include direct float input/output and displayed result, although allocated
        // before JNI. The limiter adds another per-operation safety allowance.
        return 96L*NativeMemoryPolicy.MIB+width.toLong()*height*(512L+24L+4L)
    }
    /** Same maximum active charge as the editor, including a new stage candidate. */
    internal fun quickAdmissionBytes():Long {
        val edge=NativeMemoryPolicy.QUICK_PREVIEW_EDGE
        return previewEstimate(edge,edge)+PreviewStageCacheOwner.candidateBytes(edge,edge)+SAFETY_BYTES
    }
}

/** Only a 2K/3K linear, unframed source can transfer its exact pre-paid
 * external buffer out of an active zoom plan. This ticket never authorizes
 * another frame, a speculative read, a composite or a larger allocation. */
internal class ZoomInputHandoff(val pixelBytes:Long) {
    internal var reserve:((Long,NativeMemorySnapshot,()->Unit)->AutoCloseable)?=null
    internal fun retain(bytes:Long,memory:NativeMemorySnapshot,evict:()->Unit):AutoCloseable =
        reserve?.invoke(bytes,memory,evict) ?: throw NativeWorkUnavailable()
}

/** Tiny process-local ledger. A fresh OS snapshot is checked on every cancellable retry. */
internal class NativeWorkLimiter(private val idleAllowed:()->Boolean = {true}) {
    val idleChanges = PickerRetrySignal()
    // Full-idle notifications deliberately exclude foreground waiters.
    // A task waiting for capacity also needs partial releases.
    private val capacityChanges=PickerRetrySignal()
    private val lock=Any()
    private var foregroundWaiters=0
    private var idlePreempt:(()->Unit)?=null
    private var idleWindow:ImportPrewarmWindow?=null
    private var idleSpare=0L
    private var decoding:ImportPrewarmWindow?=null
    private var count=0
    private var reserved=0L
    private enum class EvictionOrder { DECODED_INPUT, ORIGINAL_CACHE, OTHER }
    private class Passive(val bytes:Long,val order:EvictionOrder,val release:()->Unit)
    private val passive=mutableMapOf<Long,Passive>()
    private var passiveSerial=0L
    private val evicting=mutableSetOf<Long>()
    // Keep Android's threshold and 64 MiB untouched, then use at most half
    // the remaining available RAM. Never add process RSS back into the pool.
    private fun capacity(memory:NativeMemorySnapshot):Long {
        if(memory.thresholdBytes<0 || memory.availableBytes<=memory.thresholdBytes)return 0L
        return (memory.availableBytes-memory.thresholdBytes-64L*NativeMemoryPolicy.MIB).coerceAtLeast(0)/2
    }
    /** Sizing hint only. retainWithHeadroom and tryRunIdle recheck live charges. */
    internal fun canKeepInputsForDetail(memory:NativeMemorySnapshot)=synchronized(lock) {
        idle() && OriginalPatchBudget.canKeepInputs(memory,capacity(memory),reserved)
    }
    internal fun originalPatchBudget(memory:NativeMemorySnapshot)=synchronized(lock) {
        OriginalPatchBudget.sample(memory,capacity(memory),reserved)
    }
    internal fun zoomSample(memory:NativeMemorySnapshot,budget:Int)=synchronized(lock) {
        val unit=NativeMemoryPolicy.MIB
        dev.filmroom.diagnostics.DetailMemorySample((capacity(memory)/unit).coerceAtMost(131072).toInt(),
            (reserved/unit).toInt(),budget,(memory.availableBytes/unit).toInt(),
            (memory.thresholdBytes/unit).toInt(),count,memory.lowMemory)
    }
    /** Read-only hint for a negotiated 3072 plan. Preserve a legacy tier:
     * a smaller grid can pass the frame floor but fail the halo probe even
     * where the old envelope fits after retiring an optional cache. Only
     * intermediate tiers shrink around live charges. tryRunIdle admits
     * atomically, including QUICK, before and after any actual retirement. */
    internal fun stagedZoomBudgetMiB(memory:NativeMemorySnapshot,requested:Int,compact:Boolean=false,pinnedBytes:Long=0L):Int?=synchronized(lock) {
        val current=NativeMemoryPolicy.chooseZoomBudgetMiB(memory,staged=true,compact=compact) ?: return@synchronized null
        val ceiling=minOf(requested,current)
        if(ceiling==768 || ceiling==NativeMemoryPolicy.MAX_ZOOM_BUDGET_MIB)return@synchronized ceiling
        // The active plan includes exactly these external input bytes.
        // The reader pins the corresponding passive lease until JNI drains.
        // Do not discount metadata, other frames or pending evictions.
        require(pinnedBytes in 0..reserved)
        val free=capacity(memory)-(reserved-pinnedBytes)-NativeWorkReservations.SAFETY_BYTES-NativeWorkReservations.quickAdmissionBytes()
        NativeMemoryPolicy.stagedZoomBudgetAtMost(minOf(ceiling.toLong(),free/NativeMemoryPolicy.MIB),compact)
    }
    /** Optional reuse from the prior edit must not shrink the next optical
     * plan. Test for a real change first. Never spend projected savings. */
    internal fun originalPatchBudgetForOpen(memory:NativeMemorySnapshot,owner:OriginalReuseOwner):dev.filmroom.diagnostics.DetailMemorySample {
        owner.retireIf { bytes->
            synchronized(lock) {
                val capacity=capacity(memory)
                val actual=OriginalPatchBudget.sample(memory,capacity,reserved)
                val without=OriginalPatchBudget.sample(memory,capacity,reserved-bytes)
                without.budgetMiB>actual.budgetMiB
            }
        }
        return originalPatchBudget(memory)
    }
    internal fun activeCount():Int=synchronized(lock){count}
    private fun idle()=count==0 && foregroundWaiters==0 && idlePreempt==null && evicting.isEmpty() && idleAllowed()
    internal suspend fun awaitIdle(timeoutMs:Long):Boolean=withTimeoutOrNull(timeoutMs) {
        awaitIdle()
        true
    } ?: false

    /** Cancellable, lease-free wait. True means a real busy period ended.
     * A wake is only a hint, not permission to skip the final admission. */
    internal suspend fun awaitIdle():Boolean {
        var waited=false
        while(true) {
            // Register before observing the ledger to avoid losing a release.
            val ticket=idleChanges.ticket()
            if(synchronized(lock){idle()})return waited
            waited=true
            ticket.awaitChange()
        }
    }
    internal fun reservedBytes():Long=synchronized(lock){reserved}
    /** Publish after changing the ledger. A waiter never holds a slot or wakes
     * from polling activeCount, which ignores passive reservations and waiters. */
    private inline fun release(update: () -> Unit) {
        val idle = synchronized(lock) {
            update()
            count == 0 && foregroundWaiters == 0 && evicting.isEmpty()
        }
        capacityChanges.changed()
        if (idle && idleAllowed()) idleChanges.changed()
    }
    private sealed class Attempt {
        class Ready(val lease:Lease):Attempt()
        object Wait:Attempt()
        object Reject:Attempt()
        class Evict(val callbacks:List<Pair<Long,()->Unit>>):Attempt()
    }
    private class Lease(private val release:()->Unit):AutoCloseable {
        private var closed=false
        override fun close() {synchronized(this){if(!closed){closed=true;release()}}}
    }
    /** Never queues, evicts a passive cache, or borrows capacity from another
     * owner. A real admission first invalidates this work outside the ledger lock.
     * Bytes and slot remain charged until the synchronous native call returns. */
    fun preemptIdle(){val callback=synchronized(lock){idlePreempt};runCatching{callback?.invoke()}}
    suspend fun <T:Any> tryRunIdle(estimate:Long,memory:NativeMemorySnapshot,onPreempt:()->Unit,
        minimumSpareBytes:Long=0L,busyAsFailure:Boolean=false,input:ZoomInputHandoff?=null,work:suspend ()->T):T? {
        val window=currentCoroutineContext()[ImportPrewarmWindow]
        val lease=synchronized(lock) {
            require(estimate in 1..NativeWorkReservations.MAX_ESTIMATE_BYTES)
            require(minimumSpareBytes>=0L)
            // Read only atomics/StateFlow here. Queue activity is published before
            // preemptIdle takes this same lock, closing check/register races.
            val charge=Math.addExact(estimate,NativeWorkReservations.SAFETY_BYTES)
            val capacity=capacity(memory)
            if(memory.lowMemory || charge>capacity || minimumSpareBytes>capacity-charge)return null
            // A long RAW decode is the very window in which this front is
            // useful. Charge both slots and budgets, preserving QUICK headroom.
            val paired=window!=null && window===decoding && count==1 && foregroundWaiters==0 &&
                idlePreempt==null && evicting.isEmpty() && idleAllowed()
            if(!paired && !idle()) {
                if(busyAsFailure)throw DetailUnavailable("WORKER_BUSY")
                return null
            }
            if(reserved>capacity-charge)return null
            // Check free room only. Foreground work must be able to use these
            // bytes while a cancelled, synchronous GPU call is still draining.
            if(minimumSpareBytes>capacity-charge-reserved)return null
            // The pixel bytes are already in the active plan (externalBytes).
            // Pay only for metadata now. At drain the exact pixel charge stays
            // in the ledger iff a cache reader or the cache itself still owns it.
            var active=true
            var transferred=0L
            if(input!=null) {
                require(input.pixelBytes in 1..estimate && input.reserve==null)
                input.reserve={bytes,current,evict->synchronized(lock) {
                    val metadata=bytes-input.pixelBytes
                    if(!active || transferred!=0L || metadata!=64L*1024 ||
                        current.lowMemory || capacity(current)-reserved-minimumSpareBytes<metadata)
                        throw NativeWorkUnavailable()
                    val id=++passiveSerial
                    val handle=Lease { release {
                        passive.remove(id);evicting.remove(id)
                        reserved-=metadata
                        if(active)transferred=0L else reserved-=input.pixelBytes
                        check(reserved>=0L)
                    }}
                    passive[id]=Passive(bytes,EvictionOrder.DECODED_INPUT,evict)
                    reserved+=metadata
                    transferred=input.pixelBytes
                    handle
                }}
            }
            count++;reserved+=charge;idlePreempt=onPreempt
            idleWindow=window
            idleSpare=minimumSpareBytes
            Lease {release {
                active=false
                input?.reserve=null
                idlePreempt=null;idleWindow=null;idleSpare=0
                count--;reserved-=charge-transferred;check(count>=0&&reserved>=0)
            }}
        }
        try {currentCoroutineContext().ensureActive();return work()} finally {lease.close()}
    }
    private fun foregroundWaiting(window:ImportPrewarmWindow?=null,estimate:Long=0,memory:NativeMemorySnapshot?=null) {
        val preempt=synchronized(lock) {
            // The inverse ordering: the prewarm was admitted during source
            // copy, before its decode. Any unrelated waiter still preempts.
            val paired=window!=null && idleWindow===window && count==1 && foregroundWaiters==0 &&
                memory!=null && !memory.lowMemory && evicting.isEmpty() && idleAllowed() &&
                estimate in 1..NativeWorkReservations.MAX_ESTIMATE_BYTES &&
                capacity(memory)-reserved-idleSpare>=estimate+NativeWorkReservations.SAFETY_BYTES
            foregroundWaiters++
            idlePreempt.takeUnless{paired}
        }
        runCatching{preempt?.invoke()}
    }
    private fun foregroundReady(){release {foregroundWaiters--;check(foregroundWaiters>=0)}}
    fun retain(estimate:Long,memory:NativeMemorySnapshot,onPressure:(()->Unit)?=null):AutoCloseable {
        return retainWithHeadroom(estimate,memory,0L,onPressure)
    }
    internal fun retainWithHeadroom(estimate:Long,memory:NativeMemorySnapshot,minimumSpareBytes:Long,
        onPressure:(()->Unit)?=null):AutoCloseable = retainWithHeadroom(estimate,memory,minimumSpareBytes,onPressure,disposable=false)
    internal fun retainWithHeadroom(estimate:Long,memory:NativeMemorySnapshot,minimumSpareBytes:Long,
        onPressure:(()->Unit)?,disposable:Boolean):AutoCloseable {
        val order=if(disposable)EvictionOrder.DECODED_INPUT else EvictionOrder.OTHER
        val unreserve = reserve(estimate, memory, onPressure, minimumSpareBytes,order)
        return Lease { release(unreserve) }
    }
    internal fun retainOriginalCache(estimate:Long,memory:NativeMemorySnapshot,minimumSpareBytes:Long,
        onPressure:()->Unit):AutoCloseable {
        val unreserve=reserve(estimate,memory,onPressure,minimumSpareBytes,EvictionOrder.ORIGINAL_CACHE)
        return Lease { release(unreserve) }
    }
    /** Return the locked part of release and optional passive id so a retained worker
     * can return both its slot and its bytes atomically, and avoid self-eviction. */
    private fun reserveWithId(estimate:Long,memory:NativeMemorySnapshot,onPressure:(()->Unit)?,minimumSpareBytes:Long=0L,
        order:EvictionOrder=EvictionOrder.OTHER):Pair<Long,()->Unit> = synchronized(lock) {
        require(estimate in 1..NativeWorkReservations.MAX_ESTIMATE_BYTES)
        require(minimumSpareBytes>=0L)
        val capacity=capacity(memory)
        if(memory.lowMemory || estimate>capacity || reserved>capacity-estimate ||
            minimumSpareBytes>capacity-estimate-reserved)throw NativeWorkUnavailable()
        reserved+=estimate
        val id=++passiveSerial;if(onPressure!=null)passive[id]=Passive(estimate,order,onPressure)
        id to { reserved-=estimate;passive.remove(id);evicting.remove(id);check(reserved>=0) }
    }
    private fun reserve(estimate:Long,memory:NativeMemorySnapshot,onPressure:(()->Unit)?,minimumSpareBytes:Long=0L,
        order:EvictionOrder=EvictionOrder.OTHER):()->Unit = reserveWithId(estimate,memory,onPressure,minimumSpareBytes,order).second
    /** Detail-only ownership. Normal export/codec admission and eviction stay unchanged. */
    fun retainForWork(estimate:Long,memory:NativeMemorySnapshot,onPressure:(()->Unit)?=null):RetainedNativeWork {
        val (selfId,unreserve)=reserveWithId(Math.addExact(estimate,NativeWorkReservations.SAFETY_BYTES),memory,onPressure)
        return object:RetainedNativeWork {
            private var closed=false
            private var workers=0
            override fun close() {
                release {
                    if (closed) return
                    closed = true
                    if (workers == 0) unreserve()
                }
            }
            override suspend fun <T> run(memory:()->NativeMemorySnapshot,work:suspend ()->T):T=withContext(Dispatchers.IO) {
                var acquired=false
                foregroundWaiting()
                try { while(!acquired){
                    currentCoroutineContext().ensureActive()
                    val ticket=capacityChanges.ticket()
                    val snapshot=memory()
                    var evictCallbacks:List<Pair<Long,()->Unit>> = emptyList()
                    var waitOnly=false
                    synchronized(lock){
                        if(closed)throw kotlinx.coroutines.CancellationException("Retained owner closed")
                        val capacity=capacity(snapshot)
                        // Do not add a second 16 MiB or evict our own passive owner.
                        // OS available memory is still conservative; never add RSS back.
                        if(snapshot.lowMemory)throw NativeWorkUnavailable()
                        if(reserved>capacity) {
                            val candidates=passive.filterKeys { it != selfId && it !in evicting }.entries.sortedBy { it.value.order }
                            val tier=candidates.firstOrNull()?.value?.order
                            var needed=reserved-capacity-evicting.sumOf{ passive[it]?.bytes ?: 0L }
                            val callbacks=mutableListOf<Pair<Long,()->Unit>>()
                            for((id,owner) in candidates) {
                                if(owner.order!=tier || needed<=0L)break
                                needed-=owner.bytes
                                callbacks+=id to owner.release
                                evicting+=id
                            }
                            if(callbacks.isNotEmpty()) {
                                evictCallbacks=callbacks
                            } else if(evicting.isNotEmpty()) {
                                waitOnly=true
                            } else {
                                throw NativeWorkUnavailable()
                            }
                        } else if(count>=2 || workers!=0) {
                            waitOnly=true
                        } else {
                            count++;workers++;acquired=true
                        }
                    }
                    if(evictCallbacks.isNotEmpty()) {
                        evictCallbacks.forEachIndexed { index,(_,retire) ->
                            try { retire() } catch(t:Throwable) {
                                release { for(i in index until evictCallbacks.size) evicting.remove(evictCallbacks[i].first) }
                                throw t
                            }
                        }
                    } else if(waitOnly) {
                        ticket.await(100L)
                    }
                }
                } finally {foregroundReady()}
                try {currentCoroutineContext().ensureActive();work()}
                finally {
                    release {
                        count--; workers--
                        check(count >= 0 && workers == 0)
                        if (closed) unreserve()
                    }
                }
            }
        }
    }
    private fun acquire(estimate:Long,memory:NativeMemorySnapshot,optional:Boolean=false,
                        window:ImportPrewarmWindow?=null):Attempt=synchronized(lock) {
        require(estimate in 1..NativeWorkReservations.MAX_ESTIMATE_BYTES)
        if (optional && (foregroundWaiters != 0 || idlePreempt != null || evicting.isNotEmpty())) return@synchronized Attempt.Reject
        val charge=Math.addExact(estimate,NativeWorkReservations.SAFETY_BYTES)
        val capacity=capacity(memory)
        // Slot contention is not memory pressure. Never evict a hot cache
        // solely because the two active workers have not drained.
        if(!memory.lowMemory && count>=2 && charge<=capacity && reserved<=capacity-charge)
            return@synchronized if(optional)Attempt.Reject else Attempt.Wait
        if(memory.lowMemory || count>=2 || charge>capacity || reserved>capacity-charge) {
            if (optional) return@synchronized Attempt.Reject
            // Recheck the live shortfall after each tier. A retiring reader
            // can spare another eviction, but its bytes are never spendable
            // until its actual release. Explicit low memory retires all tiers.
            val candidates=passive.filterKeys { it !in evicting }.entries.sortedBy { it.value.order }
            val tier=candidates.firstOrNull()?.value?.order
            var needed=charge+reserved-capacity-evicting.sumOf{ passive[it]?.bytes ?: 0L }
            val callbacks=mutableListOf<Pair<Long,()->Unit>>()
            for((id,owner) in candidates) {
                if(!memory.lowMemory && (owner.order!=tier || needed<=0L))break
                needed-=owner.bytes
                callbacks+=id to owner.release
                evicting+=id
            }
            if(callbacks.isNotEmpty())return@synchronized Attempt.Evict(callbacks)
            if(count==0 && evicting.isEmpty())dev.filmroom.diagnostics.ImportObservation.current()?.admission(estimate,memory,capacity,reserved,count,true)
            return@synchronized if(count>0 || evicting.isNotEmpty())Attempt.Wait else Attempt.Reject
        }
        dev.filmroom.diagnostics.ImportObservation.current()?.admission(estimate,memory,capacity,reserved,count,false)
        val ownsWindow=window!=null && decoding==null
        if(ownsWindow)decoding=window
        count++;reserved+=charge
        Attempt.Ready(Lease {release {
            if(ownsWindow)decoding=null
            count--;reserved-=charge;check(count>=0&&reserved>=0)
        }})
    }
    /** Intake holds the storage lock. Never queue or evict a cache for a history thumbnail. */
    fun <T : Any> tryRunOptional(estimate: Long, memory: NativeMemorySnapshot, work: () -> T): T? {
        val grant = acquire(estimate, memory, optional = true) as? Attempt.Ready ?: return null
        return grant.lease.use { work() }
    }
    suspend fun <T> run(estimate:Long,memory:()->NativeMemorySnapshot,work:suspend ()->T):T=withContext(Dispatchers.IO) {
        var lease:Lease?=null
        val window=currentCoroutineContext()[ImportPrewarmWindow]
        var initial=window?.let{memory()}
        foregroundWaiting(window,estimate,initial)
        try { while(lease==null) {
            currentCoroutineContext().ensureActive()
            // Subscribe before testing admission. A wake is only a hint.
            val ticket=capacityChanges.ticket()
            val sample=initial ?: memory()
            initial=null
            when(val result=acquire(estimate,sample,window=window)) {
                is Attempt.Ready->lease=result.lease
                Attempt.Wait->ticket.await(100L)
                Attempt.Reject->throw NativeWorkUnavailable()
                is Attempt.Evict->result.callbacks.forEachIndexed { index,(_,retire)->
                    try {retire()} catch(t:Throwable) {
                        // A failed native acknowledgement keeps its charge and
                        // must remain eligible for a later retirement attempt.
                        release {for(i in index until result.callbacks.size)evicting.remove(result.callbacks[i].first)}
                        throw t
                    }
                }
            }
        }
        } finally {foregroundReady()}
        try {currentCoroutineContext().ensureActive();work()} finally {lease!!.close()}
    }
}
