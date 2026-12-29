package dev.filmroom.engine

/** Passive byte ownership for one native cache. QUICK and REFINED have separate
 * owners, native setters and leases. The native clear
 * call is synchronous with borrowed readers, and disables late publication before
 * the ledger charge is released. Never owns a Bitmap or borrowed direct buffer.
 */
internal class PreviewStageCacheOwner(
    private val configureNative:(Long,Long)->Unit,
    private val reserve:(Long,()->Unit)->AutoCloseable,
) : AutoCloseable {
    private val lock=Any()
    private data class Owned(val handle:Long,val identity:String,val bytes:Long,val serial:Long,val lease:AutoCloseable,val maxEdge:Int)
    private var current:Owned?=null
    private var serial=0L
    private var closed=false
    fun prepare(handle:Long,identity:String,width:Int,height:Int):Boolean =
        prepareBytes(handle,identity,bytesFor(width,height))

    /** The actual tile overlap is known only to the native planner. Prepay a
     * bounded ceiling here. Its active allocations must also fit the frame plan. */
    fun prepareRefined(handle:Long,sourceRevision:String,width:Int,height:Int,
        maxEdge:Int=NativeMemoryPolicy.REFINED_PREVIEW_EDGE):Boolean=synchronized(lock) {
        require(maxEdge==NativeMemoryPolicy.REFINED_PREVIEW_EDGE || maxEdge==2048)
        require(width in 1..maxEdge && height in 1..maxEdge)
        val pixels=width.toLong()*height
        val full=refinedBytes(pixels)
        val ceiling=if(maxEdge==2048)ZOOM_MAX_BYTES else REFINED_MAX_BYTES
        // A smaller lease remains useful. Don't drop a warm surface just
        // because an earlier full reservation did not fit alongside exports.
        current?.takeIf{it.handle==handle && it.identity==sourceRevision &&
            it.maxEdge==maxEdge && it.bytes in full..ceiling}?.let{return@synchronized true}
        val single=if(maxEdge==2048)64L*NativeMemoryPolicy.MIB else LEGACY_MAX_BYTES
        val target=refinedTargetBytes(pixels,maxEdge)
        prepareBytes(handle,sourceRevision,target,maxEdge) ||
            (single in full until target && prepareBytes(handle,sourceRevision,single,maxEdge)) ||
            (full<target && prepareBytes(handle,sourceRevision,full,maxEdge))
    }
    fun reservedFor(handle:Long):Long=synchronized(lock) {
        current?.takeIf{it.handle==handle}?.bytes ?: 0L
    }
    fun retireUnlessSource(sourceRevision:String?)=synchronized(lock){
        if(current?.identity!=sourceRevision)retireLocked()
    }
    private fun prepareBytes(handle:Long,identity:String,bytes:Long,maxEdge:Int=0):Boolean=synchronized(lock) {
        check(!closed){"Preview cache owner closed"}
        current?.takeIf{it.handle==handle && it.identity==identity && it.bytes==bytes && it.maxEdge==maxEdge}?.let{return true}
        retireLocked()
        val token=++serial
        val lease=try {reserve(bytes){retire(token)}} catch(_:NativeWorkUnavailable){return false}
        val owned=Owned(handle,identity,bytes,token,lease,maxEdge)
        current=owned
        try {configureNative(handle,bytes)} catch(t:Throwable) {
            // Configuration failed: clear must succeed before the charge may go.
            retireLocked();throw t
        }
        true
    }
    private fun retire(token:Long)=synchronized(lock){if(current?.serial==token)retireLocked()}
    private fun retireLocked() {
        val previous=current ?: return
        // If native retirement fails, retain the ledger charge. Never announce
        // free bytes while the physical owner may still be alive.
        configureNative(previous.handle,0)
        current=null
        previous.lease.close()
    }
    fun retire()=synchronized(lock){retireLocked()}
    override fun close()=synchronized(lock){closed=true;retireLocked()}
    companion object {
        const val MAX_BYTES=64L*1024*1024
        const val LEGACY_MAX_BYTES=27L*NativeMemoryPolicy.MIB
        const val REFINED_MAX_BYTES=52L*NativeMemoryPolicy.MIB
        const val ZOOM_MAX_BYTES=104L*NativeMemoryPolicy.MIB
        const val METADATA_BYTES=64L*1024
        // One RGB f32 per stored pixel and native cache::OVERHEAD.
        fun refinedBytes(pixels:Long)=Math.addExact(Math.multiplyExact(pixels,12L),METADATA_BYTES)
        fun refinedTargetBytes(pixels:Long,maxEdge:Int):Long {
            val ceiling=if(maxEdge==2048)ZOOM_MAX_BYTES else REFINED_MAX_BYTES
            return minOf(ceiling,Math.multiplyExact(refinedBytes(pixels),3L))
        }
        fun candidateBytes(width:Int,height:Int)=Math.multiplyExact(Math.multiplyExact(width.toLong(),height.toLong()),48L)
        fun candidateFits(width:Int,height:Int,budgetMiB:Int):Boolean =
            runCatching { bytesFor(width,height) }.isSuccess && 96L*1024*1024+width.toLong()*height*512+candidateBytes(width,height)<=budgetMiB.toLong()*1024*1024
        fun bytesFor(width:Int,height:Int):Long {
            require(width>0 && height>0)
            val pixels=Math.multiplyExact(width.toLong(),height.toLong())
            val density=Math.addExact(Math.multiplyExact(pixels,60L),64L*1024)
            val combined=Math.addExact(Math.multiplyExact(pixels,48L),64L*1024)
            // Preserve the existing brightness cache at the largest preview size.
            // Native admits FilmLog only if the combined entry fits this lease.
            val bytes=if(density<=MAX_BYTES)density else if(combined<=MAX_BYTES)combined else Math.addExact(Math.multiplyExact(pixels,36L),64L*1024)
            require(bytes<=MAX_BYTES)
            return bytes
        }
    }
}
