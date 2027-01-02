package dev.filmroom.engine

import dev.filmroom.diagnostics.DetailMemorySample
import dev.filmroom.engine.NativeMemoryPolicy.MIB

/** A preview-only contract. One in-flight output, a separate displayed grid,
 * and a fresh admission for every worker. No change to the export budget. */
internal object OriginalPatchBudget {
    const val EDGE=512
    const val BUFFER_BYTES=(EDGE+2L)*(EDGE+2L)*4L
    // 4.5 Mi pixels plus all four gutters of up to 128 disjoint 512px cores.
    const val DISPLAY_BYTES=20L*MIB
    const val CACHE_BYTES=32L*MIB
    // Round up the 514² * 24 + 128 KiB output paid outside GPU execution.
    private const val OVERHEAD_MIB=39L
    private const val MAX_MIB=512L+OVERHEAD_MIB
    // Keep a useful execution envelope for the optical halo. Native checks the
    // actual lens, bind size, field allocations and tile count independently.
    private const val MIN_MIB=336L+OVERHEAD_MIB
    // The 512 -> 478 transition costs 68 MiB of shared capacity. Leave
    // this room free in addition to the worker safety charge and editor slot.
    internal const val DRIFT_BYTES=72L*MIB
    val workerSpareBytes get()=NativeWorkReservations.quickAdmissionBytes()+NativeWorkReservations.SAFETY_BYTES+1L

    fun eligible(memory:NativeMemorySnapshot):Boolean {
        val ordinary=NativeMemoryPolicy.chooseBudgetMiB(memory.availableBytes,memory.thresholdBytes,memory.lowMemory)
            ?: return false
        if(memory.lowRamDevice)return false
        return ordinary>=512 || (ordinary>=NativeMemoryPolicy.REFINED_MIN_BUDGET_MIB &&
            memory.totalBytes>=5L*1024*MIB && memory.totalBytes>=memory.availableBytes)
    }

    /** Only retain already-charged inputs when the largest patch plan,
     * the full JPEG decode (128 MiB plus safety) and the largest optical
     * reuse slot (48 MiB) still fit. QUICK and drift are included by sample. */
    fun canKeepInputs(memory:NativeMemorySnapshot,capacity:Long,reserved:Long):Boolean {
        val extra=128L*MIB+NativeWorkReservations.SAFETY_BYTES+48L*MIB
        if(capacity<=extra || reserved !in 0..capacity-extra)return false
        return sample(memory,capacity,reserved+extra).budgetMiB.toLong()==MAX_MIB
    }

    fun sample(memory:NativeMemorySnapshot,capacity:Long,reserved:Long):DetailMemorySample {
        val spare=capacity-reserved-workerSpareBytes-DISPLAY_BYTES-DRIFT_BYTES
        val cap=if(!eligible(memory))0L else {
            val limit=if(memory.totalBytes>=5L*1024*MIB && memory.totalBytes>=memory.availableBytes)MAX_MIB else 512L
            minOf(limit,(memory.availableBytes-memory.thresholdBytes)/4/MIB,spare/MIB).takeIf{it>=MIN_MIB} ?: 0L
        }
        return DetailMemorySample((capacity/MIB).toInt(),(reserved/MIB).toInt(),cap.toInt())
    }
}
