package dev.filmroom.export

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest

/** One process-owned, pre-metadata encoded image. No gallery paths, persisted cache hits, or aliases.
 * A borrower owns a read lease, never the mutable file. Copy/hash verification finishes BEFORE
 * MediaStore insertion. Admission can retire idle entries and staged candidates, never a borrower.
 * All failures are misses; cancellation is propagated by callers. No image-sized RAM allocation.
 */
internal class EncodedPayloadCache private constructor(root:File) {
    data class Key(val digest:String, val presentation:String?=null)
    internal data class Entry(val key:Key,val bytes:Long,val hash:String,val receipt:String,val completeIdentity:String)
    private var entry:Entry?=null
    private var pending:Entry?=null
    private var streaming:StreamCandidate?=null
    private var readers=0
    private var generation=0L
    private var directory=PayloadDirectory.open(root)
    private fun live():PayloadDirectory? {
        val current=directory ?: return null
        if(current.valid())return current
        // Detach first. Closing an old stream or ticket must not touch its
        // names in the replacement directory, even when metadata is identical.
        directory=null
        generation++
        entry=null
        pending=null
        streaming?.close()
        streaming=null
        current.close()
        return null
    }
    val enabled:Boolean @Synchronized get()=live()!=null
    @Synchronized fun trimForReserve(required:Long,available:()->Long) {
        if(required<0 || !enabled || available()>=required)return
        // available() belongs to the caller. Revalidate after it returns.
        if(!enabled)return
        if(readers==0){streaming?.close();retire();pending=null;generation++;live()?.delete(PayloadDirectory.PART)}
    }
    // A scheduling hint only. Any actual hit still requires the full key and lease checks.
    @Synchronized fun mayMatch(candidate: EncodedExportIdentity.Presentation): Boolean {
        if(!enabled)return false
        val stored = entry ?: return false
        return stored.key.presentation == null || stored.key.presentation == candidate.digest
    }
    @Synchronized fun acquire(key:Key):Lease? {
        val owner=live() ?: return null
        val found=entry?.takeIf{it.key==key} ?: return null
        if(found.completeIdentity!=EncodedPayloadCache.key("completed-encoded-payload-v1",found.key.digest,found.receipt,found.bytes.toString(),found.hash).digest || owner.size(PayloadDirectory.PAYLOAD)!=found.bytes){if(readers==0)retire();return null}
        readers++
        return Lease(found)
    }
    inner class Lease internal constructor(private val value:Entry):Closeable {
        private var closed=false
        val bytes get()=value.bytes
        val receipt get()=value.receipt
        /** create_new prevents overwriting another job's output, including symlink collisions. */
        fun copyTo(destination:File,checkActive:()->Unit)=copyTo(destination,null,checkActive)
        fun copyTo(destination:File,onProgress:((Long,Long)->Unit)?,checkActive:()->Unit) {
            synchronized(this@EncodedPayloadCache){check(!closed)}
            var owned=false
            try {
                checkActive()
                FileChannel.open(destination.toPath(),CREATE_NEW,WRITE,NOFOLLOW_LINKS).use { channel ->
                    owned=true
                    val source=synchronized(this@EncodedPayloadCache) {
                        check(!closed)
                        val owner=checkNotNull(live())
                        check(owner.size(PayloadDirectory.PAYLOAD)==value.bytes)
                        owner.readPayload()
                    }
                    val hash=source.use {copy(it,channel,value.bytes,checkActive,onProgress)}
                    check(hash==value.hash){"Encoded cache integrity mismatch"};channel.force(true)
                }
                checkActive();check(enabled)
            }catch(t:Throwable){if(owned)destination.delete();synchronized(this@EncodedPayloadCache){entry=null};throw t}
        }
        override fun close()=synchronized(this@EncodedPayloadCache){
            if(!closed) {
                closed=true
                readers--
                val owner=live()
                if(readers==0 && entry==null)owner?.delete(PayloadDirectory.PAYLOAD)
            }
            Unit
        }
    }
    /** Stage only a successful native encoder's metadata-free private image, before metadata injection.
     * Caller includes the complete remaining queue reserve; cache never consumes that reservation. */
    @Synchronized fun stage(key:Key,source:File,receipt:String,reserve:Long,available:()->Long,checkActive:()->Unit):Ticket? {
        if(!enabled || readers!=0 || reserve<0 || !regular(source))return null
        val bytes=source.length()
        if(bytes !in 1..MAX_BYTES || receipt.length !in 1..16384)return null
        streaming?.close()
        if(!retire() || live()?.delete(PayloadDirectory.PART)!=true)return null
        pending=null
        val version=++generation
        if(available()<Math.addExact(reserve,bytes))return null
        var owned=false
        try {
            checkActive()
            val owner=live() ?: return null
            if(version!=generation)return null
            val hash=owner.createPart().use { channel ->
                owned=true
                Files.newInputStream(source.toPath(),READ,NOFOLLOW_LINKS).use {input ->
                    copy(input,channel,bytes,checkActive).also {channel.force(true)}
                }
            }
            checkActive()
            if(!enabled || version!=generation)return null
            check(source.length()==bytes && regular(source))
            // Exact completed artifact identity also binds the actual numeric plan/algorithm
            // receipt. Lookup chooses this known completed plan, not a hypothetical rerender.
            pending=Entry(key,bytes,hash,receipt,EncodedPayloadCache.key("completed-encoded-payload-v1",key.digest,receipt,bytes.toString(),hash).digest)
            return Ticket(version)
        }catch(t:Throwable){if(owned && version==generation)live()?.delete(PayloadDirectory.PART);throw t}
    }
    /** Optional single-pass encoder tee. Each chunk is admitted under the queue's existing
     * storage lock using actual free space and its current full reserve. Contention, capacity,
     * disk errors or trimming abandon only this side stream; the normal export keeps running. */
    @Synchronized fun beginStream(key:Key?,receipt:String,admit:(Int,()->Unit)->Boolean):StreamCandidate? {
        if(!enabled || readers!=0 || streaming!=null || receipt.length !in 1..16384)return null
        if(!retire() || live()?.delete(PayloadDirectory.PART)!=true)return null
        pending=null;generation++
        val channel=try {live()?.createPart() ?: return null}catch(_:Exception){return null}
        return StreamCandidate(key,receipt,generation,channel,admit).also{streaming=it}
    }
    inner class StreamCandidate internal constructor(private val key:Key?,private val receipt:String,
        private val version:Long,private val channel:FileChannel,private val admit:(Int,()->Unit)->Boolean):java.io.OutputStream() {
        private val digest=MessageDigest.getInstance("SHA-256")
        private var bytes=0L
        private var stopped=false
        override fun write(value:Int)=write(byteArrayOf(value.toByte()),0,1)
        override fun write(buffer:ByteArray,offset:Int,length:Int)=synchronized(this@EncodedPayloadCache) {
            if(stopped)return@synchronized
            try {
                check(version==generation && length>=0 && bytes+length<=MAX_BYTES)
                if(!admit(length){
                    check(enabled && !stopped && version==generation)
                    val data=java.nio.ByteBuffer.wrap(buffer,offset,length)
                    while(data.hasRemaining())channel.write(data)
                    digest.update(buffer,offset,length);bytes+=length
                })close()
            }catch(c:java.util.concurrent.CancellationException){close();throw c}
            catch(e:InterruptedException){close();throw e}
            catch(_:Exception){close()}
            catch(_:OutOfMemoryError){close()}
        }
        /** Cheap rejection before hashing the source again. The authoritative
         * checks still take place in finish() under the same monitor. */
        fun canFinish():Boolean=synchronized(this@EncodedPayloadCache) {
            !stopped && version==generation && bytes in 1L..MAX_BYTES && enabled
        }
        /** Only after the complete finite PNG encode AND normal save have succeeded. */
        fun finish(checkActive:()->Unit):Ticket?=finish(key,checkActive)
        fun finish(verified:Key?,checkActive:()->Unit):Ticket?=synchronized(this@EncodedPayloadCache) {
            if(stopped || version!=generation || verified==null || (key!=null && key!=verified))return@synchronized null
            try {
                checkActive()
                val owner=live() ?: return@synchronized null
                check(bytes in 1..MAX_BYTES);channel.force(true);channel.close()
                check(owner.size(PayloadDirectory.PART)==bytes)
                checkActive()
                if(!enabled || version!=generation)return@synchronized null
                val hash=hex(digest.digest())
                pending=Entry(verified,bytes,hash,receipt,EncodedPayloadCache.key("completed-encoded-payload-v1",verified.digest,receipt,bytes.toString(),hash).digest)
                stopped=true;streaming=null;Ticket(version)
            }catch(t:Throwable){close();throw t}
        }
        override fun close()=synchronized(this@EncodedPayloadCache) {
            if(!stopped){stopped=true;runCatching{channel.close()};if(version==generation){live()?.delete(PayloadDirectory.PART);streaming=null}}
            Unit
        }
    }
    inner class Ticket internal constructor(private val version:Long):Closeable {
        private var done=false
        /** Called only after the normal MediaStore commit and the caller's cancellation check. */
        fun commit(checkActive:()->Unit)=synchronized(this@EncodedPayloadCache){
            if(done)return@synchronized
            done=true
            val value=pending?.takeIf{generation==version} ?: return@synchronized
            try {
                checkActive()
                val owner=live() ?: return@synchronized
                if(version!=generation)return@synchronized
                check(owner.size(PayloadDirectory.PART)==value.bytes)
                owner.publish()
                checkActive()
                if(enabled && version==generation)entry=value
            } finally {
                if(version==generation){
                    pending=null
                    if(entry!==value){
                        live()?.delete(PayloadDirectory.PART)
                        live()?.delete(PayloadDirectory.PAYLOAD)
                    }
                }
            }
        }
        override fun close()=synchronized(this@EncodedPayloadCache){if(!done){done=true;if(version==generation){pending=null;live()?.delete(PayloadDirectory.PART)}};Unit}
    }
    private fun retire():Boolean {check(readers==0);entry=null;return live()?.delete(PayloadDirectory.PAYLOAD)==true}
    companion object {
        const val MAX_BYTES=32L*1024*1024
        const val MAX_SOURCE_BYTES=64L*1024*1024
        private val instances=mutableMapOf<String,EncodedPayloadCache>()
        fun get(cacheDir:File):EncodedPayloadCache {
            val parent=cacheDir.canonicalFile
            while(true) {
                val old=synchronized(instances){instances[parent.path]}
                // Never hold the global map lock while checking an existing
                // instance. Its stream admission may hold the queue lock.
                if(old?.enabled==true)return old
                synchronized(instances) {
                    if(instances[parent.path]===old) {
                        val fresh=EncodedPayloadCache(File(parent,"encoded-payload-v1"))
                        if(fresh.directory!=null)instances[parent.path]=fresh else instances.remove(parent.path)
                        return fresh
                    }
                }
            }
        }
        private fun regular(file:File)=Files.isRegularFile(file.toPath(),NOFOLLOW_LINKS) && file.absoluteFile==file.canonicalFile
        fun hashFile(file:File,limit:Long,checkActive:()->Unit):String? =
            hashFile(file,limit,{true},checkActive)
        /** Cooperative optional-work budget; never returns a digest of a prefix. */
        fun hashFile(file:File,limit:Long,continueHash:()->Boolean,checkActive:()->Unit):String? {
            checkActive();if(!continueHash() || !regular(file) || file.length() !in 1..limit)return null
            val size=file.length();val stamp=Files.readAttributes(file.toPath(),java.nio.file.attribute.BasicFileAttributes::class.java,NOFOLLOW_LINKS)
            val digest=MessageDigest.getInstance("SHA-256");var total=0L
            Files.newInputStream(file.toPath(),READ,NOFOLLOW_LINKS).use{input->val bytes=ByteArray(64*1024);while(true){checkActive();if(!continueHash())return null;val n=input.read(bytes);if(n<0)break;total+=n;check(total<=size);digest.update(bytes,0,n)}}
            val after=Files.readAttributes(file.toPath(),java.nio.file.attribute.BasicFileAttributes::class.java,NOFOLLOW_LINKS)
            checkActive();check(total==size && stamp.size()==after.size() && stamp.lastModifiedTime()==after.lastModifiedTime() && stamp.fileKey()==after.fileKey())
            if(!continueHash())return null
            return hex(digest.digest())
        }
        // Hash exact EXIF bytes without per-byte decimal strings and a second UTF-8 buffer.
        fun digestBytes(bytes:ByteArray)=hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        /** Length-delimited components cannot alias through separators, nulls or JSON text. */
        fun key(vararg components:String?):Key {
            val digest=MessageDigest.getInstance("SHA-256")
            val length=java.nio.ByteBuffer.allocate(4)
            components.forEach { value ->
                val bytes=value?.toByteArray(Charsets.UTF_8)
                digest.update(length.putInt(0,bytes?.size ?: -1).array())
                bytes?.let{digest.update(it)}
            }
            return Key(hex(digest.digest()))
        }
        private fun copy(input:java.io.InputStream,target:FileChannel,size:Long,checkActive:()->Unit,onProgress:((Long,Long)->Unit)?=null):String {
            val digest=MessageDigest.getInstance("SHA-256");var total=0L
            run {
                val bytes=ByteArray(64*1024)
                val buffer=java.nio.ByteBuffer.wrap(bytes)
                while(true) {
                    checkActive()
                    val n=input.read(bytes)
                    if(n<0)break
                    total+=n
                    check(total<=size)
                    digest.update(bytes,0,n)
                    buffer.clear()
                    buffer.limit(n)
                    while(buffer.hasRemaining()){checkActive();target.write(buffer)}
                    onProgress?.invoke(total,size)
                }
            }
            check(total==size);return hex(digest.digest())
        }
        private const val HEX="0123456789abcdef"
        private fun hex(bytes:ByteArray)=buildString(bytes.size*2) {
            for(byte in bytes) {
                val value=byte.toInt() and 255
                append(HEX[value ushr 4])
                append(HEX[value and 15])
            }
        }
    }
}

/**
 * A path is not an ownership token. A system cache sweep can remove this
 * directory while an encoder still owns a descriptor on the old filesystem
 * object. Pin the directory when openat is available. Also verify the name
 * before each operation so a retired directory can never publish a hit.
 *
 * Keep the lock descriptor open for the entire ownership interval. In
 * particular, inspecting the lock must not open and close a second descriptor
 * for its inode: POSIX would drop this process's record lock.
 */
private class PayloadDirectory private constructor(
    private val root:File,
    private val identity:Any,
    private val directory:SecureDirectoryStream<Path>?
):Closeable {
    companion object {
        const val PAYLOAD="payload"
        const val PART="payload.part"
        private const val MARKER="owner-v1"
        private const val LOCK="lock"
        private val OWNER="filmroom-private-encoded-payload-v1\n".toByteArray()
        private val NAMES=setOf(MARKER,LOCK,PAYLOAD,PART)

        private fun rootKey(root:File):Any {
            check(root.absoluteFile==root.canonicalFile)
            val a=Files.readAttributes(root.toPath(),BasicFileAttributes::class.java,NOFOLLOW_LINKS)
            check(a.isDirectory)
            return checkNotNull(a.fileKey())
        }
        fun open(root:File):PayloadDirectory? {
            var holder:PayloadDirectory?=null
            return try {
                val created=root.mkdir()
                val key=rootKey(root)
                val stream=Files.newDirectoryStream(root.toPath())
                val pinned=stream as? SecureDirectoryStream<Path>
                if(pinned==null)stream.close()
                val owner=PayloadDirectory(root,key,pinned)
                holder=owner
                if(pinned!=null)check(key==pinned.getFileAttributeView(BasicFileAttributeView::class.java)
                    .readAttributes().fileKey())
                check(rootKey(root)==key)
                if(created)owner.channel(MARKER,CREATE_NEW,WRITE).use { channel ->
                    val data=ByteBuffer.wrap(OWNER)
                    while(data.hasRemaining())channel.write(data)
                    channel.force(true)
                }
                val files=checkNotNull(root.listFiles())
                check(files.all {it.name in NAMES})
                val before=files.associate {it.name to checkNotNull(owner.fileKey(it.name))}
                check(before.values.toSet().size==before.size)
                owner.markerKey=checkNotNull(before[MARKER])
                owner.markerPin=owner.channel(MARKER,READ)
                check(owner.markerValid())
                val lock=owner.channel(LOCK,CREATE,WRITE)
                owner.channel=lock
                owner.lock=checkNotNull(lock.tryLock())
                owner.lockKey=checkNotNull(owner.fileKey(LOCK))
                check(before[LOCK]==null || before[LOCK]==owner.lockKey)
                owner.payloadKey=before[PAYLOAD]
                owner.partKey=before[PART]
                if(owner.payloadKey!=null)owner.payloadPin=owner.channel(PAYLOAD,READ)
                if(owner.partKey!=null)owner.partPin=owner.channel(PART,READ)
                // Only a valid owner may discard a previous process's cold files.
                check(owner.valid() && owner.delete(PAYLOAD) && owner.delete(PART))
                owner
            } catch(_:Exception) {
                holder?.close()
                null
            }
        }
    }
    private var markerKey:Any?=null
    private var lockKey:Any?=null
    private var payloadKey:Any?=null
    private var partKey:Any?=null
    // A deleted inode can be reused by the very next create. Read pins keep
    // all three objects alive until deletion, including between encoder close,
    // MediaStore commit and the atomic rename.
    private var markerPin:FileChannel?=null
    private var payloadPin:FileChannel?=null
    private var partPin:FileChannel?=null
    private val markerBytes=ByteBuffer.allocate(OWNER.size)
    private var channel:FileChannel?=null
    private var lock:java.nio.channels.FileLock?=null
    private fun relative(name:String)=root.toPath().fileSystem.getPath(name)
    private fun attributes(name:String):BasicFileAttributes?=try {
        if(directory!=null) directory.getFileAttributeView(relative(name),BasicFileAttributeView::class.java,NOFOLLOW_LINKS).readAttributes()
        else Files.readAttributes(File(root,name).toPath(),BasicFileAttributes::class.java,NOFOLLOW_LINKS)
    } catch(_:NoSuchFileException) {null}
    private fun fileKey(name:String):Any?=attributes(name)?.let {
        check(it.isRegularFile)
        checkNotNull(it.fileKey())
    }
    private fun channel(name:String,vararg options:OpenOption):FileChannel {
        val flags=options.toMutableSet().apply{add(NOFOLLOW_LINKS)}
        val descriptor=directory?.newByteChannel(relative(name),flags)
            ?: return FileChannel.open(File(root,name).toPath(),flags)
        if(descriptor is FileChannel)return descriptor
        descriptor.close()
        error("File channels unavailable")
    }
    private fun markerValid():Boolean {
        if(fileKey(MARKER)!=markerKey || markerKey==null || markerKey==lockKey)return false
        val input=markerPin ?: return false
        if(input.size()!=OWNER.size.toLong())return false
        markerBytes.clear()
        while(markerBytes.hasRemaining())if(input.read(markerBytes,markerBytes.position().toLong())<=0)return false
        return markerBytes.array().contentEquals(OWNER)
    }
    fun valid():Boolean=try {
        lock?.isValid==true && channel?.isOpen==true &&
            rootKey(root)==identity && fileKey(LOCK)==lockKey && markerValid() &&
            (partKey==null || partPin?.isOpen==true) &&
            (payloadKey==null || payloadPin?.isOpen==true) &&
            fileKey(PART)==partKey && fileKey(PAYLOAD)==payloadKey
    }catch(_:Exception){false}

    fun delete(name:String):Boolean=try {
        if(!valid())false else {
            val owned=if(name==PART)partKey else payloadKey
            if(owned!=null) {
                if(directory!=null)directory.deleteFile(relative(name))
                else Files.delete(File(root,name).toPath())
                if(name==PART) {
                    partKey=null
                    partPin?.close()
                    partPin=null
                } else {
                    payloadKey=null
                    payloadPin?.close()
                    payloadPin=null
                }
            }
            true
        }
    } catch(_:Exception){false}

    fun createPart():FileChannel {
        check(valid() && partKey==null)
        val newPart=channel(PART,CREATE_NEW,WRITE)
        try {
            partKey=checkNotNull(fileKey(PART))
            partPin=channel(PART,READ)
            check(valid())
            return newPart
        } catch(t:Throwable) {
            // An exhausted descriptor table can admit the writer and then
            // deny its pin. Disown the directory before releasing that last
            // reference. A recycled inode must never be accepted for cleanup.
            close()
            runCatching {newPart.close()}
            throw t
        }
    }
    fun readPayload():java.io.InputStream {
        check(valid() && payloadKey!=null)
        return java.nio.channels.Channels.newInputStream(channel(PAYLOAD,READ))
    }
    fun size(name:String)=attributes(name)?.size()
    fun publish() {
        check(valid() && partKey!=null && payloadKey==null)
        if(directory!=null)directory.move(relative(PART),directory,relative(PAYLOAD))
        else Files.move(File(root,PART).toPath(),File(root,PAYLOAD).toPath(),ATOMIC_MOVE)
        payloadKey=partKey
        payloadPin=partPin
        partKey=null
        partPin=null
    }
    override fun close() {
        runCatching {payloadPin?.close()}
        runCatching {partPin?.close()}
        runCatching {markerPin?.close()}
        runCatching {lock?.release()}
        runCatching {channel?.close()}
        runCatching {directory?.close()}
    }
}
