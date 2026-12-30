package dev.filmroom.engine

import java.util.concurrent.atomic.AtomicLong

/**
 * One optional, evictable allocation per private photo, never one per edit.
 * Original pixels already being rendered belong to the active session. Native
 * may park buffers only after their worker drains, and only in this generation.
 */
internal class OriginalReuseOwner : AutoCloseable {
    private class Entry(val id:Long,val bytes:Long,val api:DetailNativeApi,val charge:AutoCloseable)
    private var current:Entry?=null
    private var closed=false

    // Must be called after the session's complete peak + display admission.
    // Do not turn optional reuse into a smaller optical/worker allowance.
    @Synchronized
    fun attach(session:Long,api:DetailNativeApi,reserve:(Long,()->Unit)->AutoCloseable):Boolean {
        if(closed)return false
        if(current?.api!==api)retire()
        val entry=current ?: run {
            val id=ids.incrementAndGet()
            val fresh=tiers.firstNotNullOfOrNull { bytes ->
                try {Entry(id,bytes,api,reserve(bytes){retire(id)})}
                catch(_:NativeWorkUnavailable){null}
            } ?: return false
            current=fresh
            fresh
        }
        try {
            status(api.nativeSetOriginalReuse(session,entry.id,entry.bytes),"originalReuse")
            return true
        } catch(_:DetailUnavailable) {
            // Disabling is idempotent, including a rejected initial attach.
            retire(entry.id)
            return false
        } catch(t:Throwable) {
            try {retire(entry.id)}catch(cleanup:Throwable){t.addSuppressed(cleanup)}
            throw t
        }
    }

    @Synchronized private fun retire(id:Long){if(current?.id==id)retire()}
    @Synchronized fun retireIf(needed:(Long)->Boolean) {
        val held=current ?: return
        if(needed(held.bytes))retire()
    }
    @Synchronized fun retire() {
        val old=current ?: return
        // A failed native acknowledgement must keep the passive charge alive.
        status(old.api.nativeSetOriginalReuse(0L,old.id,0L),"originalReuse")
        current=null
        old.charge.close()
    }
    @Synchronized override fun close(){closed=true;retire()}

    companion object {
        private val ids=AtomicLong()
        // Smallest tier prioritizes the camera field alone. Spectral and
        // linear stages share the larger tiers under a single hard cap.
        private val tiers=longArrayOf(48,24,8).map{it*NativeMemoryPolicy.MIB}
    }
}
