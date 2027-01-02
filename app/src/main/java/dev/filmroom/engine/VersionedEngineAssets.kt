package dev.filmroom.engine

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** Versioned preparation without changing the native trust root (files/engine-data).
 * Preview/export callers share one installation gate. Each file is atomically replaced and the
 * version manifest is committed LAST, after verification. Failure never memoizes success. No old
 * trees accumulate. APK updates kill the app process; no active handle spans an application update.
 */
internal object VersionedEngineAssets {
    private val mutex=Mutex()
    @Volatile private var cached:Prepared?=null
    private data class Stamp(val path:String,val size:Long,val modified:Long)
    private data class Installation(val app:Context,val apk:File,val length:Long,val modified:Long,
        val files:File,val version:String)
    // An APK update restarts this process. Only the trusted application boundary
    // is memoized. The engine-data root and all descendants remain untrusted.
    private var installation:Installation?=null // mutex
    private fun installation(app:Context):Installation {
        val apk=File(app.applicationInfo.sourceDir ?: "")
        val length=apk.length()
        val modified=apk.lastModified()
        installation?.takeIf { it.app===app && it.apk==apk && it.length==length && it.modified==modified }?.let{return it}
        val info=app.packageManager.getPackageInfo(app.packageName,0)
        val version="assets-v2:${info.longVersionCode}:${info.lastUpdateTime}:$length:$modified"
        return Installation(app,apk,length,modified,app.filesDir.canonicalFile,version).also{installation=it}
    }
    // Also compare inode and ctime. Replacing the marker and restoring its size
    // and modification time must not authenticate a stale digest.
    private fun markerVersion(root:File)=dev.filmroom.io.SourceVersion.capture(File(root,".prepared-v2"),atomicReplacementOnly=true)
    private data class Prepared(val key:String,val root:File,val files:List<Stamp>,val application:Context,val revision:String) {
        private val marker=files.last()
        private val version=markerVersion(root)
        fun revisionValid()=version!=null && previewReady()
        private fun markerIntact()=if(version==null)valid(marker) else version==markerVersion(root)
        private val catalog=files.first { it.path=="profile_catalog.json" }
        private fun valid(stamp:Stamp):Boolean {
            val file=File(root, stamp.path)
            val attrs=try { java.nio.file.Files.readAttributes(file.toPath(),
                java.nio.file.attribute.BasicFileAttributes::class.java,java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                catch(_:java.io.IOException) { return false }
            return attrs.isRegularFile && attrs.size()==stamp.size && attrs.lastModifiedTime().toMillis()==stamp.modified
        }
        fun unchanged()=root.isDirectory && markerIntact() && files.all { it===marker || valid(it) }
        fun previewReady()=root.canonicalFile==root && markerIntact() && valid(catalog)
    }

    /** The installer alone writes this process-private tree, committing the marker last.
     * Cold installation and exports still check every bundled file. */
    suspend fun preparePreview(context:Context):File {
        currentCoroutineContext().ensureActive()
        cached?.takeIf { it.application===context.applicationContext && it.previewReady() }?.let { return it.root }
        return prepare(context)
    }
    fun verifiedRevision(marker:File):String?=cached?.takeIf {
        File(it.root,".prepared-v2")==marker && it.revisionValid()
    }?.revision
    /** Optional work never installs files, waits for the installer, or hashes
     * the APK. The current process already verified this immutable snapshot. */
    fun preparedForPrewarm(context:Context?=null):File? {
        if(!mutex.tryLock())return null
        return try {
            cached?.takeIf{(context==null || it.application===context.applicationContext) && it.previewReady()}?.root
        } finally {mutex.unlock()}
    }
    suspend fun prepare(context:Context):File=mutex.withLock {
        val job=currentCoroutineContext()
        val app=context.applicationContext
        val snapshot=installation(app)
        val version=snapshot.version
        val filesRoot=snapshot.files
        val root=File(filesRoot,"engine-data")
        require(root.canonicalFile==root.absoluteFile) { "Invalid engine asset scope" }
        val key="${root.absolutePath}:$version"
        cached?.takeIf{it.application===app && it.key==key && it.unchanged()}?.let{job.ensureActive();return@withLock it.root}
        job.ensureActive()
        val files=mutableListOf<Stamp>()
        val manifest=StringBuilder(version).append('\n')
        val buffer=ByteArray(64*1024)
        fun copy(asset:String,relative:String){
            job.ensureActive()
            val children=app.assets.list(asset) ?: emptyArray()
            if(children.isNotEmpty())children.sorted().forEach{copy("$asset/$it",if(relative.isEmpty())it else "$relative/$it")}
            else {
                val path=if(asset==PackedSpectralLut.ASSET)relative.substringBeforeLast('/')+"/"+PackedSpectralLut.ORIGINAL_NAME else relative
                val destination=File(root,path)
                check(destination.parentFile!!.isDirectory || destination.parentFile!!.mkdirs())
                require(destination.canonicalFile==destination.absoluteFile){"Invalid engine asset path"}
                val hash=if(asset==PackedSpectralLut.ASSET) {
                    app.assets.open(asset).use { PackedSpectralLut.install(it,destination,filesRoot,{job.ensureActive()}) }
                    PackedSpectralLut.SHA256 // install verified both the APK payload and on-disk bytes.
                } else {
                    // After a cold process start most files are already correct.
                    // Verify BOTH streams. Avoid writing and syncing a new file
                    // merely to compare it, and reuse the verified digest.
                    val expected=MessageDigest.getInstance("SHA-256")
                    var size=0L
                    app.assets.open(asset).use { input ->
                        while(true) {
                            job.ensureActive()
                            val n=input.read(buffer)
                            if(n<0)break
                            expected.update(buffer,0,n)
                            size+=n
                        }
                    }
                    val bytes=expected.digest()
                    if(!destination.isFile || destination.length()!=size ||
                            !hashFile(destination,buffer){job.ensureActive()}.contentEquals(bytes)) {
                        val temporary=File.createTempFile("prepare-",".tmp",destination.parentFile)
                        try {
                            app.assets.open(asset).use { input -> FileOutputStream(temporary).use { output ->
                                while(true){
                                    job.ensureActive()
                                    val n=input.read(buffer)
                                    if(n<0)break
                                    output.write(buffer,0,n)
                                }
                                output.fd.sync()
                            }}
                            check(temporary.length()==size && hashFile(temporary,buffer){job.ensureActive()}.contentEquals(bytes))
                            job.ensureActive()
                            check(temporary.renameTo(destination))
                        } finally {temporary.delete()}
                    }
                    bytes.joinToString(""){"%02x".format(it)}
                }
                job.ensureActive()
                files+=Stamp(path,destination.length(),destination.lastModified())
                manifest.append(path).append('\t').append(destination.length()).append('\t').append(hash).append('\n')
            }
        }
        cached=null
        copy("engine-data","")
        check(files.any{it.path=="profile_catalog.json"})
        val marker=File(root,".prepared-v2")
        val temporary=File.createTempFile("prepare-",".tmp",root)
        try {
            FileOutputStream(temporary).use{it.write(manifest.toString().toByteArray());it.fd.sync()}
            job.ensureActive();check(temporary.renameTo(marker))
        }finally{temporary.delete()}
        files+=Stamp(marker.name,marker.length(),marker.lastModified())
        val revision=MessageDigest.getInstance("SHA-256").digest(manifest.toString().toByteArray())
            .joinToString(""){"%02x".format(it)}
        cached=Prepared(key,root,files,app,revision)
        root
    }
    private fun hashFile(file:File,buffer:ByteArray,checkCurrent:()->Unit):ByteArray {
        val digest=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> while(true){checkCurrent();val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)} }
        return digest.digest()
    }
    internal suspend fun clearMemoryForTest()=mutex.withLock { cached=null;installation=null }
}
