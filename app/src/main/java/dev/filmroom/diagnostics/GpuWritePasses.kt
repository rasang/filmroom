package dev.filmroom.diagnostics

import org.json.JSONObject
import kotlin.math.roundToLong

/** Compact wire format for the 4 KiB diagnostic journal. A pass is phase, mapped,
 * plan/writer/extra/peak bytes, stalls, then queue/upload/worker/drain microseconds.
 * Worker and queue times can overlap. No paths or arbitrary native text are kept. */
internal object GpuWritePasses {
    const val KEY="gpuWritePassesUs"
    private val phases=setOf("full","film_log","from_film_log","scattered_raw","post_halation_raw")
    private val counts=listOf("planBytes","writerBytes","extraBytes","peakBytes","stalls")
    private val times=listOf("queueWaitMs","uploadWaitMs","writeWorkerMs","drainMs")
    private fun checked(phase:String,mapped:String,values:List<Long>):String? {
        if(phase !in phases || (mapped!="0" && mapped!="1") || values.size!=9)return null
        if(values.take(4).any{it !in 0..4_294_967_296L} || values[4] !in 0..1_800_000_000L ||
            values.drop(5).any{it !in 0..604_800_000_000L})return null
        // A single oversized core drains synchronously. Its measured peak can
        // exceed the asynchronous allowance while still fitting the pass.
        if(values.subList(1,4).any{it>values[0]})return null
        return phase+","+mapped+","+values.joinToString(",")
    }
    fun read(gpu:JSONObject):String? {
        val passes=gpu.optJSONArray("writePasses") ?: return null
        if(passes.length() !in 1..4)return null
        return (0 until passes.length()).map { index ->
            val pass=passes.optJSONObject(index) ?: return null
            val phase=pass.opt("phase") as? String ?: return null
            val mapped=pass.opt("mapped") as? Boolean ?: return null
            val bytes=counts.map { key->when(val n=pass.opt(key)){
                is Int->n.toLong()
                is Long->n
                else->return null
            }}
            val us=times.map { key->
                val ms=(pass.opt(key) as? Number)?.toDouble() ?: return null
                if(ms !in 0.0..604_800_000.0)return null
                (ms*1000).roundToLong()
            }
            checked(phase,if(mapped)"1" else "0",bytes+us) ?: return null
        }.joinToString("/")
    }
    fun parse(value:String?):String? {
        if(value==null || value.length>512)return null
        val passes=value.split('/')
        if(passes.size !in 1..4)return null
        return passes.map { row->
            val cols=row.split(',')
            if(cols.size!=11)return null
            checked(cols[0],cols[1],cols.drop(2).map{it.toLongOrNull() ?: return null}) ?: return null
        }.joinToString("/")
    }
}
