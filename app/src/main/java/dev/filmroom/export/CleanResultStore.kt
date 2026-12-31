package dev.filmroom.export

import android.content.Context
import android.graphics.BitmapFactory
import android.util.AtomicFile
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.CoroutineContext

/** Durable, full export-resolution processed still, without Live scene decorations.
 * App private and owned by the job directory; never scanned or included in metadata backups. */
internal object CleanResultStore {
    private const val IMAGE = "clean-result.image"
    private const val META = "clean-result.meta"
    private const val MAX_BYTES = 1024L * 1024 * 1024
    private fun binding(job: ExportJob): String = checksum(
        "${job.id}\n${job.createdAt}\n${job.outputWidth}\n${job.outputHeight}\n${job.liveEffect.orEmpty()}\n${job.parameters.json("export")}".toByteArray())

    /** The caller supplies the completed JPEG/PNG encoder output, not a preview bitmap.
     * Publication of the Live asset must not happen until this durable save succeeds. */
    fun write(dir: File, job: ExportJob, encoded: File, coroutine: CoroutineContext = kotlin.coroutines.EmptyCoroutineContext) {
        install(dir, job, encoded, coroutine, null)
    }

    /** Only an encoder invoked here owns this same-directory temporary file.
     * Compute its digest on the way out, then verify the installed bytes as
     * usual. A caller-supplied file must always stay on the copying path. */
    fun encodePng(dir: File, job: ExportJob, coroutine: CoroutineContext, encode: (OutputStream) -> Unit) {
        require(job.liveEffect != null)
        coroutine.ensureActive()
        check(dir.mkdirs() || dir.isDirectory)
        val encoded = File(dir, "clean-encode.part")
        if (Files.isSymbolicLink(encoded.toPath())) throw java.io.IOException("Invalid Live staging path")
        if (encoded.exists()) check(encoded.isFile && encoded.delete())
        check(encoded.createNewFile())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(encoded).use { raw ->
                val stream = DigestOutputStream(raw, digest).buffered(64 * 1024)
                encode(stream)
                stream.flush()
                coroutine.ensureActive()
                raw.fd.sync()
            }
            install(dir, job, encoded, coroutine, digest.digest().joinToString("") { "%02x".format(it) })
        } finally { encoded.delete() }
    }

    private fun install(dir: File, job: ExportJob, encoded: File, coroutine: CoroutineContext, ownedHash: String?) {
        require(job.liveEffect != null)
        check(encoded.isFile && encoded.length() in 1..MAX_BYTES)
        val bounds = bounds(encoded)
        check(bounds.outWidth == job.outputWidth && bounds.outHeight == job.outputHeight)
        check(bounds.outMimeType in setOf("image/png", "image/jpeg"))
        check(dir.mkdirs() || dir.isDirectory)
        coroutine.ensureActive()
        clear(dir)
        try {
            val saved = File(dir, IMAGE)
            val size = encoded.length()
            val promoted = if (ownedHash == null) false else try {
                Files.move(encoded.toPath(), saved.toPath(), StandardCopyOption.ATOMIC_MOVE)
                true
            } catch (_: AtomicMoveNotSupportedException) { false }
            val expectedHash = if (promoted) checkNotNull(ownedHash) else {
                val image = AtomicFile(File(dir, IMAGE))
                val out = image.startWrite()
                val digest = MessageDigest.getInstance("SHA-256")
                try {
                    encoded.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutine.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count); digest.update(buffer, 0, count)
                        }
                    }
                    out.fd.sync(); image.finishWrite(out)
                } catch (t: Throwable) { image.failWrite(out); throw t }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            coroutine.ensureActive()
            val beforeVerify = fileStamp(saved)
            check(saved.length() == size && checksum(saved, coroutine) == expectedHash)
            if (beforeVerify != null && fileStamp(saved) == beforeVerify) rememberVerified(saved, beforeVerify, expectedHash)
            val bytes = JSONObject().put("version", 1).put("binding", binding(job))
                .put("width", bounds.outWidth).put("height", bounds.outHeight)
                .put("mime", bounds.outMimeType).put("sha256", expectedHash).toString().toByteArray()
            val meta = AtomicFile(File(dir, META)); val stream = meta.startWrite()
            try {
                stream.write(bytes); coroutine.ensureActive(); stream.fd.sync(); meta.finishWrite(stream)
            } catch (t: Throwable) { meta.failWrite(stream); throw t }
            check(meta.openRead().use { it.readBytes() }.contentEquals(bytes))
        } catch (t: Throwable) { clear(dir); throw t }
    }

    fun resolve(context: Context, job: ExportJob): File? {
        if (job.archivedHistory || runCatching { UUID.fromString(job.id).toString() != job.id }.getOrDefault(true)) return null
        return resolveDirectory(File(File(context.filesDir, "export-jobs"), job.id), job)
    }

    private data class FileStamp(val fileKey: Any, val size: Long, val modified: java.nio.file.attribute.FileTime, val ctime: java.nio.file.attribute.FileTime)
    private data class VerifiedStamp(val stamp: FileStamp, val sha256: String)
    private val verifiedLock = Any()
    private val verifiedStamps = object : LinkedHashMap<String, VerifiedStamp>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VerifiedStamp>?): Boolean = size > 4
    }
    private fun fileStamp(file: File): FileStamp? = runCatching {
        val path = file.toPath()
        val attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        val key = attrs.fileKey()
        val ctime = Files.getAttribute(path, "unix:ctime", java.nio.file.LinkOption.NOFOLLOW_LINKS) as? java.nio.file.attribute.FileTime
        if (!attrs.isRegularFile || key == null || ctime == null) null else FileStamp(key, attrs.size(), attrs.lastModifiedTime(), ctime)
    }.getOrNull()
    private fun rememberVerified(file: File, stamp: FileStamp, sha256: String) {
        val path = runCatching { file.canonicalPath }.getOrNull() ?: return
        synchronized(verifiedLock) {
            verifiedStamps[path] = VerifiedStamp(stamp, sha256)
        }
    }
    private fun matchesVerified(file: File, stamp: FileStamp?, expectedSha: String): Boolean {
        if (stamp == null) return false
        val path = runCatching { file.canonicalPath }.getOrNull() ?: return false
        val cached = synchronized(verifiedLock) { verifiedStamps[path] } ?: return false
        return cached.sha256 == expectedSha && cached.stamp == stamp
    }

    internal fun resolveDirectory(dir: File, job: ExportJob): File? = runCatching {
        if (job.liveEffect == null) return null
        val image = File(dir, IMAGE); val meta = File(dir, META)
        if (!image.isFile || image.length() !in 1..MAX_BYTES || !meta.isFile || meta.length() !in 1..4096) return null
        if (image.canonicalFile.parentFile != dir.canonicalFile || meta.canonicalFile.parentFile != dir.canonicalFile) return null
        val info = JSONObject(meta.readText())
        val expectedSha = info.optString("sha256")
        if (info.optInt("version") != 1 || info.optString("binding") != binding(job)) return null
        val before = fileStamp(image)
        if (!matchesVerified(image, before, expectedSha)) {
            if (expectedSha != checksum(image)) return null
            if (before != null && fileStamp(image) == before) rememberVerified(image, before, expectedSha)
        }
        val b = bounds(image)
        if (b.outWidth != job.outputWidth || b.outHeight != job.outputHeight || b.outWidth != info.optInt("width") || b.outHeight != info.optInt("height")) return null
        if (b.outMimeType !in setOf("image/png", "image/jpeg") || b.outMimeType != info.optString("mime")) return null
        image
    }.getOrNull()

    private fun bounds(file: File) = BitmapFactory.Options().apply { inJustDecodeBounds = true; BitmapFactory.decodeFile(file.path, this) }
    private fun checksum(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun checksum(file: File, coroutine: CoroutineContext = kotlin.coroutines.EmptyCoroutineContext): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer = ByteArray(256 * 1024); while (true) { coroutine.ensureActive(); val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    fun retained(name: String) = name == IMAGE || name == META
    fun clear(dir: File) {
        val path = runCatching { File(dir, IMAGE).canonicalPath }.getOrNull()
        if (path != null) synchronized(verifiedLock) { verifiedStamps.remove(path) }
        AtomicFile(File(dir, IMAGE)).delete(); AtomicFile(File(dir, META)).delete()
        if (path != null) synchronized(verifiedLock) { verifiedStamps.remove(path) }
    }
}
