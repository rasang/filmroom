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
    // Three entries total. Ordinary frames survive batch navigation; zoom
    // tiers are local to the active photo. Every input pays its own lease.
    private val entries=ArrayList<Entry>(3)
    private val limit=138L*1024*1024
    private var epoch=0L
    private fun matching(photo:PhotoSource,edge:Int,revision:String)=
        entries.firstOrNull { it.photo===photo && it.maxEdge==edge && it.revision==revision }
    private fun canKeep(bytes:Long)=entries.size<3 && entries.sumOf { it.input.bytes+64L*1024 }+bytes<=limit
    private var closed=false
    fun ready(photo:PhotoSource,maxEdge:Int,revision:String):Boolean=synchronized(lock){
        !closed && matching(photo,maxEdge,revision)!=null
    }
    private fun disposeIfUnused(entry:Entry){
        if(entry.retired && entry.readers==0 && !entry.disposed){
            entry.disposed=true
            try {entry.input.dispose()} finally {entry.lease?.close();entry.lease=null}
        }
    }
    private fun borrow(entry:Entry,prefetched:Boolean=false)=Borrow(entry.input,entry.token,prefetched){synchronized(lock){entry.readers--;check(entry.readers>=0);disposeIfUnused(entry)}}
    private fun retireLocked(entry:Entry) {
        entries.remove(entry)
        entry.retired=true
        disposeIfUnused(entry)
    }
    private fun retireAllLocked() {
        epoch++
        entries.toList().forEach(::retireLocked)
    }
    /** Retire exactly one decode. Its final borrower owns the pixels through JNI. */
    fun retire(token:Long){synchronized(lock){entries.firstOrNull{it.token==token}?.let(::retireLocked)}}
    /** A speculative read can only populate an empty slot. It must not evict
     * another tier, bypass the usual source lease or trigger a platform decode. */
    suspend fun prefetchLinear(photo:PhotoSource,maxEdge:Int,revision:String)=mutex.withLock {
        require(maxEdge in 1..NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE)
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            val size=photo.outputSize(maxEdge)
            if(closed || entries.any{it.photo===photo && it.revision!=revision} ||
                matching(photo,maxEdge,revision)!=null ||
                !canKeep(size.width.toLong()*size.height*12+64L*1024)) return@withLock
        }
        if(photo.linearFile==null || photo.previewSourceRevision()!=revision)return@withLock
        decodeLocked(photo,maxEdge,revision,prefetch=true).close()
    }
    suspend fun acquire(photo:PhotoSource,maxEdge:Int=NativeMemoryPolicy.REFINED_PREVIEW_EDGE):Borrow=mutex.withLock {
        require(maxEdge in 1..NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE)
        currentCoroutineContext().ensureActive()
        val revision=photo.previewSourceRevision()
        synchronized(lock){
            check(!closed){"Refined preview source owner closed"}
            entries.filter {
                if(it.photo===photo)it.revision!=revision
                else it.maxEdge>NativeMemoryPolicy.REFINED_PREVIEW_EDGE
            }.forEach(::retireLocked)
            matching(photo,maxEdge,revision)?.let{
                entries.remove(it)
                entries.add(it)
                it.readers++
                val hit=it.prefetched
                it.prefetched=false
                return@withLock borrow(it,hit)
            }
        }
        decodeLocked(photo,maxEdge,revision,prefetch=false)
    }
    private suspend fun decodeLocked(photo:PhotoSource,maxEdge:Int,revision:String,prefetch:Boolean):Borrow {
        var input:RefinedPreviewInput?=null
        var handedOff=false
        try {
            val started=synchronized(lock){epoch}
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
                if(!prefetch && bytes<=limit) {
                    while(!canKeep(bytes)) {
                        val victim=entries.firstOrNull{it.readers==0} ?: break
                        retireLocked(victim)
                    }
                }
                val lease=if(started!=epoch || !canKeep(bytes))null
                    else try{reserve(bytes){retire(entry.token)}}catch(_:NativeWorkUnavailable){null}
                entry.lease=lease
                if(lease==null)entry.retired=true else entries.add(entry)
                handedOff=true
                return borrow(entry)
            }
        } finally {if(!handedOff)input?.dispose()}
    }
    /** Removed batch entries no longer compete for space. Cancel publication
     * from a decode already in flight, without recycling its live borrower. */
    fun forget(removed:List<PhotoSource>)=synchronized(lock) {
        epoch++
        entries.filter { entry -> removed.any { it===entry.photo } }.forEach(::retireLocked)
    }
    fun retire(){synchronized(lock){retireAllLocked()}}
    override fun close(){synchronized(lock){closed=true;retireAllLocked()}}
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
