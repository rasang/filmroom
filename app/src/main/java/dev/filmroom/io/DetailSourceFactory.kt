package dev.filmroom.io

import dev.filmroom.diagnostics.*
import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.engine.NativeWorkUnavailable
import kotlinx.coroutines.*
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

/** An owned working grid made ONLY from original source data, never a display preview. */
class DetailSource internal constructor(
    val width:Int,val height:Int,val sourceRevision:String,val mappingRevision:String,
    val relativePath:String,internal val cacheHit:Boolean=false,private val cleanup:()->Unit
):AutoCloseable { override fun close()=cleanup() }

class DetailSourceFactory(
    private val suppliedRoot:File,private val memory:()->NativeMemorySnapshot,
    private val writeOwnershipMarker:(File)->Unit={it.writeText("filmroom-detail-v1")}
) {
    // The Context-supplied root may contain Android's trusted /data/user/0 alias.
    // Resolve ONLY this trust boundary; never canonicalize an untrusted descendant.
    private val trustedAliasRoot=suppliedRoot.absoluteFile.toPath()
    private val appRoot:File by lazy { suppliedRoot.canonicalFile }
    private val sources get()=File(appRoot,"cache/detail-preview/sources")
    /** Fault-injection seam: deletion failure must still unlock the retired grid. */
    internal var beforeGridDeleteForTest:(File)->Unit={}
    private fun noTraversal(path:java.nio.file.Path) = path.none { it.toString()=="." || it.toString()==".." }
    internal fun checkedSourceFile(file:File):File {
        val canonicalRoot=appRoot.toPath()
        val absolute=file.absoluteFile.toPath()
        require(noTraversal(trustedAliasRoot) && noTraversal(absolute)) { "Invalid detail source scope" }
        val anchor=when {
            absolute.startsWith(trustedAliasRoot)->trustedAliasRoot
            absolute.startsWith(canonicalRoot)->canonicalRoot
            else->throw IllegalArgumentException("Invalid detail source scope")
        }
        val relative=anchor.relativize(absolute)
        require(relative.nameCount>0 && relative.toString().isNotEmpty()) { "Invalid detail source scope" }
        var current=canonicalRoot
        relative.forEachIndexed { index,component ->
            current=current.resolve(component)
            val attrs=Files.readAttributes(current,BasicFileAttributes::class.java,NOFOLLOW_LINKS)
            require(!attrs.isSymbolicLink && if(index==relative.nameCount-1)attrs.isRegularFile else attrs.isDirectory) { "Invalid detail source scope" }
        }
        // A hardlink can name data outside this owned source tree without any symlink.
        val links=Files.getAttribute(current,"unix:nlink",NOFOLLOW_LINKS) as Number
        require(links.toLong()==1L) { "Invalid detail source scope" }
        return current.toFile()
    }
    /** Known private cache components are checked before creation/listing, never followed. */
    private fun ownedDirectory(relative:String,create:Boolean):File? {
        var current=appRoot.toPath()
        for(component in relative.split('/')) {
            current=current.resolve(component)
            if(!Files.exists(current,NOFOLLOW_LINKS)) {
                if(!create)return null
                Files.createDirectory(current)
            }
            val attrs=Files.readAttributes(current,BasicFileAttributes::class.java,NOFOLLOW_LINKS)
            require(attrs.isDirectory && !attrs.isSymbolicLink) { "Invalid detail cache scope" }
        }
        return current.toFile()
    }
    /** Source leases prevent cleanup of live work, including work in a different process. */
    fun cleanupOrphans() {
        val sourceDirectory=ownedDirectory("cache/detail-preview/sources",false) ?: return
        sourceDirectory.listFiles()?.filter { it.name.matches(Regex("grid-[a-f0-9-]{36}")) && it.isDirectory && it.canonicalFile==it.absoluteFile }?.forEach { dir ->
            val marker=File(dir,".owned-detail-source-v1");val lease=File(dir,".lease")
            if(marker.isFile && marker.canonicalFile==marker.absoluteFile && marker.length()==18L && marker.readText()=="filmroom-detail-v1" && lease.isFile && lease.canonicalFile==lease.absoluteFile){
                // Never open a second descriptor for our own lock. Closing it
                // could release a POSIX process lock protecting the live grid.
                if(dir in liveGrids)return@forEach
                try {
                    java.nio.channels.FileChannel.open(lease.toPath(),java.nio.file.StandardOpenOption.WRITE,NOFOLLOW_LINKS).use { channel ->
                        val lock=try{channel.tryLock()}catch(_:OverlappingFileLockException){null}
                        lock?.use { deleteOwnedTree(dir) }
                    }
                } catch(_:java.nio.file.NoSuchFileException) { /* owner already retired */ }
            }
        }
    }
    /** These stamps detect normal in-process replacement/modification, including preserved mtime.
     * They are NOT a persistent content identity. SHA strings still come from the cold path.
     * Both original and grid remain app-owned immutable files for this PhotoSource lifetime.
     */
    private data class FileStamp(val path:String,val key:String,val bytes:Long,val modified:java.nio.file.attribute.FileTime,val changed:java.nio.file.attribute.FileTime)
    private class CacheUnavailable:Exception()
    internal var originalCacheSpace:()->Long={appRoot.usableSpace}
    /** Optional cache capability only. Scope checks always execute before this callback. */
    internal var cacheMetadataReader:(java.nio.file.Path,BasicFileAttributes)->Pair<String,java.nio.file.attribute.FileTime>? = { path,attrs ->
        val key=attrs.fileKey()?.toString()
        val changed=Files.getAttribute(path,"unix:ctime",NOFOLLOW_LINKS) as? java.nio.file.attribute.FileTime
        if(key==null || changed==null)null else key to changed
    }
    private fun stamp(file:File):FileStamp {
        val safe=checkedSourceFile(file)
        val attrs=Files.readAttributes(safe.toPath(),BasicFileAttributes::class.java,NOFOLLOW_LINKS)
        val identity=try {cacheMetadataReader(safe.toPath(),attrs)}
            catch(_:UnsupportedOperationException){null}
            catch(_:IllegalArgumentException){null} ?: throw CacheUnavailable()
        return FileStamp(safe.path,identity.first,attrs.size(),attrs.lastModifiedTime(),identity.second)
    }
    private data class GridKey(val root:String,val snapshot:String,val original:FileStamp,val linear:FileStamp?,
        val mime:String,val sourceWidth:Int,val sourceHeight:Int,val width:Int,val height:Int,val mapping:String="bilinear-center-v1")

    suspend fun prepare(source:PhotoSource,maxEdge:Int=1536,timing:DetailTiming?=null):DetailSource =
        prepareCached(source,maxEdge,timing,originalGrid=false)
    private suspend fun prepareCached(source:PhotoSource,maxEdge:Int,timing:DetailTiming?,originalGrid:Boolean):DetailSource {
        var acquired:DetailGridCache.Acquisition?=null
        try {return withContext(Dispatchers.IO) {
            require(maxEdge in 1..1536)
            source.retainDetailSource().use {
                val job=currentCoroutineContext();job.ensureActive()
                val snapshot=source.previewSourceRevision()
                // Every request checks lexical scope and both input files, even a cache hit.
                val original=stamp(source.localFile)
                val linear=source.linearFile?.let(::stamp)
                val size=if(originalGrid)PhotoLimits.Dimensions(source.originalWidth,source.originalHeight) else source.outputSize(maxEdge)
                val key=GridKey(appRoot.path,snapshot,original,linear,source.mimeType,source.originalWidth,source.originalHeight,size.width,size.height)
                timing?.source(linear!=null,size.width,size.height)
                fun unchanged()=source.previewSourceRevision()==snapshot && stamp(source.localFile)==original && source.linearFile?.let(::stamp)==linear
                val cache=if(originalGrid)source.originalGridCache else source.detailGridCache
                val lease=cache.acquire(key) {
                    // Cold admission only. A valid original spool already
                    // consumed this space, and reusing it creates no new file.
                    // Leave room for subsequent edits/export on a miss.
                    if(originalGrid && originalCacheSpace()<=2L*size.width*size.height*12+256L*1024*1024)
                        throw CacheUnavailable()
                    val result=prepareUncached(source,maxEdge,timing,originalGrid)
                    try {
                        job.ensureActive();check(unchanged()){ "Source changed during detail preparation" }
                        val target=File(appRoot,"cache/detail-preview/${result.relativePath}")
                        val expected=stamp(target)
                        val marker=File(target.parentFile,".owned-detail-source-v1");val markerStamp=stamp(marker)
                        val leaseFile=File(target.parentFile,".lease");val leaseStamp=stamp(leaseFile)
                        check(expected.bytes==size.width.toLong()*size.height*12){ "Incomplete detail grid" }
                        DetailGridCache.Built(result) {
                            // Missing/truncated/replaced regular grids are rebuildable. Links are rejected.
                            try {stamp(target)==expected && stamp(marker)==markerStamp && stamp(leaseFile)==leaseStamp} catch(_:java.nio.file.NoSuchFileException){false}
                        }
                    } catch(t:Throwable){result.close();throw t}
                }.also{acquired=it}
                try{check(unchanged()){ "Source changed during detail acquisition" }}catch(t:Throwable){lease.invalidate();throw t}
                job.ensureActive()
                lease.source
            }
        }} catch(t:Throwable){
            withContext(NonCancellable+Dispatchers.IO){acquired?.abandon()}
            // Missing optional filesystem identity or cache headroom can
            // fall back. Never swallow a scope, link or read failure.
            if(t is CacheUnavailable){currentCoroutineContext().ensureActive();return prepareUncached(source,maxEdge,timing,originalGrid)}
            throw t
        }
    }

    /** Borrow the existing oriented linear source under a reader lease. Never copy
     * or hash an entire RAW/HEIC spool while the editor is waiting for detail.
     * Region-decodable encoded sources use one private, bounded striped spool. */
    internal suspend fun prepareOriginal(source:PhotoSource,timing:DetailTiming?=null):DetailSource {
        val w=source.originalWidth
        val h=source.originalHeight
        require(PhotoLimits.validSource(w,h) && maxOf(w,h)>1536)
        val linear=source.linearFile ?: run {
            val size=w.toLong()*h*12
            return if(size<=DetailGridCache.ORIGINAL_BYTES)prepareCached(source,1536,timing,originalGrid=true)
                else prepareUncached(source,1536,timing,originalGrid=true)
        }
        var owned:DetailSource?=null
        try {
            return withContext(Dispatchers.IO) {
                val reader=source.retainDetailSource()
                try {
                    val revision=source.previewSourceRevision()
                    val file=checkedSourceFile(linear)
                    require(file.parentFile==File(appRoot,"cache/photo-sources") &&
                        file.name.matches(Regex("""(?:raw|heic)-source-[a-fA-F0-9-]{36}\.rgb""")) &&
                        file.length()==w.toLong()*h*12)
                    ownedDirectory("cache/detail-preview/sources",true)
                    ownedDirectory("cache/detail-preview/sessions",true)
                    timing?.source(true,w,h)
                    check(source.previewSourceRevision()==revision)
                    val mapping="oriented-original-v1:${source.mimeType}:${w}x${h}:linear=true:snapshot=$revision:bilinear-center-v1:${w}x${h}:original-v1"
                    DetailSource(w,h,revision,mapping,"photo-sources/${file.name}",cacheHit=true) {
                        reader.close()
                    }.also{owned=it}
                } catch(t:Throwable) {reader.close();throw t}
            }
        } catch(t:Throwable) {withContext(NonCancellable+Dispatchers.IO){owned?.close()};throw t}
    }

    private suspend fun prepareUncached(source:PhotoSource,maxEdge:Int,timing:DetailTiming?,originalGrid:Boolean=false):DetailSource {
        var owned:DetailSource?=null
        try { return withContext(Dispatchers.IO) {
        require(maxEdge in 1..1536)
        source.retainDetailSource().use {
            val job=currentCoroutineContext();job.ensureActive()
            val snapshotRevision=source.previewSourceRevision()
            val originalFile=checkedSourceFile(source.localFile)
            val linearFile=source.linearFile?.let(::checkedSourceFile)
            ownedDirectory("cache/detail-preview/sources",true)
            ownedDirectory("cache/detail-preview/sessions",true)
            val dir=File(sources,"grid-${UUID.randomUUID()}");check(dir.mkdir())
            var acquiredLease:RandomAccessFile?=null
            var acquiredLock:java.nio.channels.FileLock?=null
            var transferred=false
            try {
                val lease=RandomAccessFile(File(dir,".lease"),"rw").also{acquiredLease=it}
                val lock=lease.channel.lock().also{acquiredLock=it}
                liveGrids.add(dir)
                writeOwnershipMarker(File(dir,".owned-detail-source-v1"))
                val size=if(originalGrid)PhotoLimits.Dimensions(source.originalWidth,source.originalHeight) else source.outputSize(maxEdge)
                timing?.source(source.linearFile!=null,size.width,size.height)
                val originalBytes=source.originalWidth.toLong()*source.originalHeight*12
                val gridBytes=size.width.toLong()*size.height*12
                if(dir.usableSpace<=gridBytes+(if(!originalGrid && source.linearFile==null)originalBytes else 0)+64L*1024*1024)throw dev.filmroom.engine.DetailUnavailable("STORAGE_BUDGET")
                val original=linearFile ?: File(dir,"original.f32le")
                val target=File(dir,"grid.f32le")
                timing?.mark(DetailTimingPoint.SOURCE_RESERVATION_REQUESTED)
                if(originalGrid) {
                    check(linearFile==null)
                    coroutineScope {
                        val decode=currentCoroutineContext()
                        NativeWorkReservations.tryRunIdle(128L*1024*1024,memory,{decode.cancel()},
                            minimumSpareBytes=NativeWorkReservations.quickAdmissionBytes(),busyAsFailure=true) {
                            timing?.mark(DetailTimingPoint.SOURCE_RESERVATION_ACQUIRED)
                            timing?.mark(DetailTimingPoint.DECODE_START)
                            OriginalSpool.write(originalFile,size.width,size.height,target,decode,reserved=true,sync=false)
                            timing?.mark(DetailTimingPoint.DECODE_END)
                            Unit
                        } ?: throw NativeWorkUnavailable()
                    }
                    check(target.length()==gridBytes)
                } else NativeWorkReservations.run(128L*1024*1024,memory) {
                    timing?.mark(DetailTimingPoint.SOURCE_RESERVATION_ACQUIRED)
                    if(source.linearFile==null){
                        timing?.mark(DetailTimingPoint.DECODE_START)
                        OriginalSpool.write(originalFile,source.originalWidth,source.originalHeight,original,job,reserved=true,sync=false)
                        timing?.mark(DetailTimingPoint.DECODE_END)
                    }
                    timing?.mark(DetailTimingPoint.RESIZE_START)
                    LinearSpool.resize(original,source.originalWidth,source.originalHeight,target,size,job)
                    timing?.mark(DetailTimingPoint.RESIZE_END)
                }
                timing?.mark(DetailTimingPoint.SOURCE_HASH_START)
                val revision=if(originalGrid)snapshotRevision else sha256(linearFile ?: originalFile,job)
                if(!originalGrid && source.linearFile==null)original.delete()
                val suffix=if(originalGrid)"original-v1" else "grid=${sha256(target,job)}"
                val mapping="oriented-original-v1:${source.mimeType}:${source.originalWidth}x${source.originalHeight}:linear=${source.linearFile!=null}:snapshot=$snapshotRevision:bilinear-center-v1:${size.width}x${size.height}:$suffix"
                timing?.mark(DetailTimingPoint.SOURCE_HASH_END)
                job.ensureActive()
                check(source.previewSourceRevision()==snapshotRevision){"Source changed during detail preparation"}
                val result=DetailSource(size.width,size.height,revision,mapping,"sources/${dir.name}/grid.f32le") {
                    synchronized(lease){
                        if(lease.channel.isOpen) try {
                            beforeGridDeleteForTest(dir)
                            deleteOwnedTree(dir)
                        } finally {
                            liveGrids.remove(dir)
                            try{lock.release()}finally{lease.close()}
                        }
                    }
                }
                owned=result;transferred=true;result
            } finally {
                if(!transferred)try { deleteOwnedTree(dir) } finally {
                    liveGrids.remove(dir)
                    try{acquiredLock?.release()}finally{acquiredLease?.close()}
                }
            }
        }
    } } catch(t:Throwable){withContext(NonCancellable+Dispatchers.IO){owned?.close()};throw t}
    }
    companion object {
        private val liveGrids=java.util.concurrent.ConcurrentHashMap.newKeySet<File>()
        /** Never traverse a link even inside a marked owned directory. */
        private fun deleteOwnedTree(dir:File) {
            java.nio.file.Files.walkFileTree(dir.toPath(),object:java.nio.file.SimpleFileVisitor<java.nio.file.Path>(){
                override fun visitFile(path:java.nio.file.Path,attrs:java.nio.file.attribute.BasicFileAttributes):java.nio.file.FileVisitResult {
                    // Keep ownership proof until all heavy children are removed, so failed cleanup can retry.
                    if(path.parent!=dir.toPath() || path.fileName.toString() !in setOf(".owned-detail-source-v1",".lease"))java.nio.file.Files.deleteIfExists(path)
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(path:java.nio.file.Path,error:java.io.IOException?):java.nio.file.FileVisitResult {
                    if(error!=null)throw error
                    if(path==dir.toPath()){
                        java.nio.file.Files.deleteIfExists(path.resolve(".owned-detail-source-v1"))
                        java.nio.file.Files.deleteIfExists(path.resolve(".lease"))
                    }
                    java.nio.file.Files.deleteIfExists(path);return java.nio.file.FileVisitResult.CONTINUE
                }
            })
        }

        internal fun sha256(file:File,job:kotlin.coroutines.CoroutineContext):String {
            require(file.isFile && file.canonicalFile==file.absoluteFile)
            val md=MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->val b=ByteArray(65536);while(true){job.ensureActive();val n=input.read(b);if(n<0)break;md.update(b,0,n)}}
            return md.digest().joinToString(""){"%02x".format(it)}
        }
    }
}
