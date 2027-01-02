package dev.filmroom.engine

/** Passive memory owner for one handle's immutable spectral fronts. The native
 * zero-budget call waits for active native work and releases the whole-pipeline
 * root plus cached fronts before returning success. A failed acknowledgement
 * keeps the ledger charge; clearing an index alone is never enough.
 *
 * No call is made from inside native work or with a limiter lock held. The owner
 * mutex may wait on native render_lock, but that render never acquires this mutex.
 */
internal class PreparedAssetsOwner(
    private val configureNative:(Long,Long)->Unit,
    private val reserve:(Long,()->Unit)->AutoCloseable,
) : AutoCloseable {
    private val lock=Any()
    private data class Owned(val handle:Long,val serial:Long,val lease:AutoCloseable,var zoomOnly:Boolean,
        var retiring:Boolean=false)
    private var current:Owned?=null
    private var serial=0L
    private var closed=false
    private var afterRetirement:(()->Unit)?=null

    fun prepare(handle:Long):Boolean=prepare(handle,zoomOnly=false)

    /** Last priority. The active frame, decoded source and full stage cache
     * have first refusal. The passive limiter never waits or evicts to admit us. */
    fun prepareZoom(handle:Long,edge:Int,pixels:Long,stageBytes:Long,allowed:Boolean):Boolean {
        if(!allowed || edge!=2048 || stageBytes<PreviewStageCacheOwner.refinedTargetBytes(pixels,edge)) {
            retireZoom()
            return false
        }
        return prepare(handle,zoomOnly=true)
    }
    fun retireZoom()=synchronized(lock) {
        if(current?.zoomOnly==true)retireLocked()
    }
    private fun prepare(handle:Long,zoomOnly:Boolean):Boolean=synchronized(lock) {
        check(!closed){"Prepared asset owner closed"}
        require(handle>0)
        current?.takeIf{it.handle==handle && !it.retiring}?.let {
            // A shared handle must keep ordinary preview/prewarm ownership.
            if(!zoomOnly)it.zoomOnly=false
            return true
        }
        retireLocked()
        val token=++serial
        val lease=try {reserve(BYTES){retire(token)}} catch(_:NativeWorkUnavailable){return false}
        current=Owned(handle,token,lease,zoomOnly)
        try {configureNative(handle,BYTES)} catch(t:Throwable) {
            try {retireLocked()} catch(retirement:Throwable) {t.addSuppressed(retirement)}
            throw t
        }
        true
    }
    private fun retire(token:Long)=synchronized(lock) {if(current?.serial==token)retireLocked()}
    private fun retireLocked() {
        current?.let { previous->
            // A failed disable can already have dropped some native assets. Keep
            // charging the lease, but require a confirmed retirement before reuse.
            previous.retiring=true
            configureNative(previous.handle,0)
            current=null
            previous.lease.close()
        }
        val finish=afterRetirement
        afterRetirement=null
        finish?.invoke()
    }
    fun retire()=synchronized(lock){retireLocked()}
    /** The handle is already detached. A later pressure callback can finish
     * a rejected close without re-entering the engine or its handle lock. */
    fun closeAfterRetirement(destroy:()->Unit)=synchronized(lock) {
        if(!closed) {
            closed=true
            afterRetirement=destroy
        }
        retireLocked()
    }
    override fun close()=closeAfterRetirement {}
    companion object {
        const val CALIBRATION_BYTES=8L*1024*1024
        const val BYTES=CALIBRATION_BYTES + 12L*1024*1024 // decoded spectral upsampling table
    }
}
