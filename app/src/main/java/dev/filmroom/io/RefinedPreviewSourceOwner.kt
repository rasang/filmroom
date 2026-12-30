package dev.filmroom.io

import android.graphics.Bitmap
import dev.filmroom.engine.NativeMemoryPolicy
import dev.filmroom.engine.NativeWorkUnavailable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One immutable, explicitly bounded source for ordinary whole-photo refinement.
 * It is independent of the 768 import image and zoom-detail source/session cache. */
internal class RefinedPreviewInput(val bitmap:Bitmap?=null,val linear:LinearPreview?=null,private val allowedEdge:Int=NativeMemoryPolicy.REFINED_PREVIEW_EDGE) {
    init { require((bitmap==null)!=(linear==null)) }
    val width:Int get()=bitmap?.width ?: checkNotNull(linear).width
    val height:Int get()=bitmap?.height ?: checkNotNull(linear).height
    val bytes:Long get()=bitmap?.allocationByteCount?.toLong() ?: checkNotNull(linear).buffer().capacity().toLong()
    init { require(allowedEdge in 1..NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE && width in 1..allowedEdge && height in 1..allowedEdge) }
    fun dispose(){bitmap?.takeUnless{it.isRecycled}?.recycle()}
}

/** Caller already owns the active refinement reservation before decoding/acquiring.
 * A passive lease accounts for cached input between frames. Pressure only retires
 * cache ownership: an in-flight native reader pins the pixels until its borrow ends. */
internal class RefinedPreviewSourceOwner(
    private val reserve:(Long,()->Unit)->AutoCloseable,
    private val load:suspend (PhotoSource,Int)->RefinedPreviewInput = ::loadRefinedPreviewSource,
):AutoCloseable {
    private val mutex=Mutex()
    private val lock=Any()
    private class Entry(val photo:PhotoSource,val revision:String,val maxEdge:Int,val input:RefinedPreviewInput,val token:Long) {
        var readers=1
        var prefetched=false
        var retired=false
        var lease:AutoCloseable?=null
        var disposed=false
    }
    // A new decode always gets a new token, including the same photo after eviction.
    class Borrow internal constructor(val input:RefinedPreviewInput,val sourceToken:Long,val prefetched:Boolean,private val release:()->Unit):AutoCloseable {
        private var closed=false
        override fun close(){synchronized(this){if(!closed){closed=true;release()}}}
    }
    private var serial=0L
    private var current:Entry?=null
    private var closed=false
    fun ready(photo:PhotoSource,maxEdge:Int,revision:String):Boolean=synchronized(lock){
        current?.let{!closed && !it.retired && it.photo===photo && it.maxEdge==maxEdge && it.revision==revision}==true
    }
    private fun disposeIfUnused(entry:Entry){
        if(entry.retired && entry.readers==0 && !entry.disposed){
            entry.disposed=true
            try {entry.input.dispose()} finally {entry.lease?.close();entry.lease=null}
        }
    }
    private fun borrow(entry:Entry,prefetched:Boolean=false)=Borrow(entry.input,entry.token,prefetched){synchronized(lock){entry.readers--;check(entry.readers>=0);disposeIfUnused(entry)}}
    private fun retireLocked(){current?.let {current=null;it.retired=true;disposeIfUnused(it)}}
    /** Retire exactly one decode. Its final borrower owns the pixels through JNI. */
    fun retire(token:Long){synchronized(lock){if(current?.token==token)retireLocked()}}
    /** A speculative read can only populate an empty slot. It must not evict
     * another tier, bypass the usual source lease or trigger a platform decode. */
    suspend fun prefetchLinear(photo:PhotoSource,maxEdge:Int,revision:String)=mutex.withLock {
        require(maxEdge in 1..NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE)
        currentCoroutineContext().ensureActive()
        synchronized(lock){if(closed || current!=null)return@withLock}
        if(photo.linearFile==null || photo.previewSourceRevision()!=revision)return@withLock
        decodeLocked(photo,maxEdge,revision,prefetch=true).close()
    }
    suspend fun acquire(photo:PhotoSource,maxEdge:Int=NativeMemoryPolicy.REFINED_PREVIEW_EDGE):Borrow=mutex.withLock {
        require(maxEdge in 1..NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE)
        currentCoroutineContext().ensureActive()
        val revision=photo.previewSourceRevision()
        synchronized(lock){
            check(!closed){"Refined preview source owner closed"}
            current?.takeIf{it.photo===photo && it.revision==revision && it.maxEdge==maxEdge}?.let{
                it.readers++
                val hit=it.prefetched
                it.prefetched=false
                return@withLock borrow(it,hit)
            }
            // A maximum-tier frame is transient and already charged by the
            // caller's active frame plan. Do not evict its smaller warm input.
            if(maxEdge<=2048 || current?.photo!==photo || current?.revision!=revision)retireLocked()
        }
        decodeLocked(photo,maxEdge,revision,prefetch=false)
    }
    private suspend fun decodeLocked(photo:PhotoSource,maxEdge:Int,revision:String,prefetch:Boolean):Borrow {
        var input:RefinedPreviewInput?=null
        var handedOff=false
        try {
            val decoded=load(photo,maxEdge)
            input=decoded
            check(maxOf(decoded.width,decoded.height)<=maxEdge){"Refined input exceeds requested edge"}
            currentCoroutineContext().ensureActive()
            check(photo.previewSourceRevision()==revision){"Source changed during refinement preparation"}
            synchronized(lock){
                check(!closed){"Refined preview source owner closed"}
                val entry=Entry(photo,revision,maxEdge,decoded,++serial)
                entry.prefetched=prefetch
                val bytes=Math.addExact(decoded.bytes,64L*1024)
                // Optional cache admission must never force a smaller frame or
                // erase the already-held active working-memory reservation.
                val lease=if(maxEdge>2048 && current!=null)null else try{reserve(bytes){retire(entry.token)}}catch(_:NativeWorkUnavailable){null}
                entry.lease=lease
                if(lease==null)entry.retired=true else current=entry
                handedOff=true
                return borrow(entry)
            }
        } finally {if(!handedOff)input?.dispose()}
    }
    fun retire(){synchronized(lock){retireLocked()}}
    override fun close(){synchronized(lock){closed=true;retireLocked()}}
}

/** Capture a decoded source across the cancellable IO-to-render dispatcher handoff. */
private suspend fun loadRefinedPreviewSource(photo:PhotoSource,maxEdge:Int):RefinedPreviewInput {
    var produced:RefinedPreviewInput?=null
    var handedOff=false
    try {
        val result=withContext(Dispatchers.IO) {
            val job=currentCoroutineContext()
            val source=photo.retainDetailSource()
            try {
                job.ensureActive()
                (photo.linearFile?.let {RefinedPreviewInput(linear=LinearSpool.refinedPreview(it,photo.originalWidth,photo.originalHeight,job,maxEdge),allowedEdge=maxEdge)}
                    ?: RefinedPreviewInput(bitmap=decodeFile(photo.localFile,maxEdge,job),allowedEdge=maxEdge)).also{produced=it}
            } finally {source.close()}
        }
        handedOff=true
        return result
    } finally {if(!handedOff)produced?.dispose()}
}
