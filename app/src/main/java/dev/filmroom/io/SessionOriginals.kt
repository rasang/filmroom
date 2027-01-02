package dev.filmroom.io

import android.content.Context
import android.net.Uri
import dev.filmroom.BatchSessionStore
import dev.filmroom.diagnostics.SessionRecoveryInfo.Original
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/**
 * The normal input path must stay inside photo-sources for the native file sandbox.
 * Pin only the immutable, encoded original under no_backup. The two names normally
 * refer to one inode. Evicting the cache link cannot evict the protected name.
 * RGB working files are disposable and never enter this directory.
 */
internal class SessionOriginals(private val app: Context) {
    private val cache = File(app.cacheDir, "photo-sources")
    private val pins = File(app.noBackupFilesDir, DIRECTORY)

    companion object {
        const val DIRECTORY = "editor-originals-v1"
        const val COPY_BUFFER = 256 * 1024
        val temporaryName = Regex("""restore-[A-Za-z0-9]+\.part""")
        val digestPattern = Regex("[a-f0-9]{64}")
        fun digest() = MessageDigest.getInstance("SHA-256")
        fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            val alphabet = "0123456789abcdef"
            for (b in bytes) {
                append(alphabet[(b.toInt() ushr 4) and 15])
                append(alphabet[b.toInt() and 15])
            }
        }

        fun trustedDirectory(folder: File): Boolean =
            !Files.isSymbolicLink(requireNotNull(folder.parentFile).toPath()) &&
                Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS) &&
                folder.canonicalFile.parentFile == folder.parentFile?.canonicalFile

        private fun directory(folder: File) {
            require(!Files.isSymbolicLink(requireNotNull(folder.parentFile).toPath()))
            if (!folder.isDirectory) folder.mkdir()
            if (!trustedDirectory(folder)) throw IOException("Private directory unavailable")
        }

        private fun regular(file: File) = Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
            file.length() in 1..PhotoLimits.MAX_COMPRESSED_BYTES

        private fun absent(file: File) = Files.notExists(file.toPath(), NOFOLLOW_LINKS)

        fun release(file: File?) {
            if (file == null || !BatchSessionStore.validSource(file.name)) return
            val root = file.parentFile ?: return
            if (root.name == DIRECTORY && trustedDirectory(root)) file.delete()
        }

        private fun hash(file: File, job: CoroutineContext): String {
            require(regular(file))
            val before = SourceVersion.capture(file, atomicReplacementOnly = true)
            val sha = digest()
            val buffer = ByteArray(COPY_BUFFER)
            var total = 0L
            Files.newInputStream(file.toPath(), READ, NOFOLLOW_LINKS).use { input ->
                while (true) {
                    job.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(PhotoLimits.acceptsCopiedBytes(total, n))
                    sha.update(buffer, 0, n)
                    total += n
                }
            }
            require(total > 0 && file.length() == total && regular(file) &&
                before == SourceVersion.capture(file, atomicReplacementOnly = true))
            return hex(sha.digest())
        }

        // Used only to skip a read of two *current private links* with an unchanged
        // kernel version. A missing link, coarse stat, or a new inode requires SHA-256.
        fun stamp(file: File): String? = SourceVersion.capture(file)?.let {
            "${it.device}:${it.inode}:${it.bytes}:${it.modified}:${it.changed}"
        }
    }

    data class Opened(val sha: String, val original: Original, val pin: File?)
    class Unavailable(val reason: Original) : IOException("Saved original unavailable")

    /** On filesystems without links, publish only a closed, synced, verified copy.
     * Never replace an existing file, including a symlink or an unrelated cache entry. */
    private fun copy(input: InputStream, target: File, expected: String, job: CoroutineContext) {
        val parent = requireNotNull(target.parentFile)
        val tmp = File.createTempFile("restore-", ".part", parent)
        try {
            val sha = digest()
            var total = 0L
            var window = 0L
            val buffer = ByteArray(COPY_BUFFER)
            tmp.outputStream().use { output ->
                while (true) {
                    job.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    if (!PhotoLimits.acceptsCopiedBytes(total, n)) throw Unavailable(Original.IDENTITY_MISMATCH)
                    if (window < n) window = PhotoLimits.copyWindowBytes(parent.usableSpace)
                    if (window < n) throw IOException("Insufficient private storage")
                    output.write(buffer, 0, n)
                    sha.update(buffer, 0, n)
                    total += n
                    window -= n
                }
                if (total == 0L || hex(sha.digest()) != expected) throw Unavailable(Original.IDENTITY_MISMATCH)
                output.fd.sync()
            }
            job.ensureActive()
            require(trustedDirectory(parent) && absent(target))
            Files.move(tmp.toPath(), target.toPath())
        } finally {
            tmp.delete()
        }
    }

    private fun linkOrCopy(source: File, target: File, sha: String, job: CoroutineContext) {
        job.ensureActive()
        require(regular(source) && absent(target))
        try {
            Files.createLink(target.toPath(), source.toPath())
        } catch (_: Exception) {
            require(absent(target))
            Files.newInputStream(source.toPath(), READ, NOFOLLOW_LINKS).use { copy(it, target, sha, job) }
        }
    }

    /** A protection failure must not destroy a previously usable cache import. */
    fun protect(file: File, sha: String, job: CoroutineContext): File? {
        try {
            require(BatchSessionStore.validSource(file.name) && file.parentFile == cache &&
                trustedDirectory(cache) && regular(file) && digestPattern.matches(sha))
            directory(pins)
            val target = File(pins, file.name)
            if (absent(target)) linkOrCopy(file, target, sha, job)
            else require(regular(target) && (Files.isSameFile(file.toPath(), target.toPath()) || hash(target, job) == sha))
            return target
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return null }
    }

    /** An exact persisted read grant is required. Never acquire a grant from saved state. */
    private fun recoverGranted(row: BatchSessionStore.Source, target: File, expected: String, job: CoroutineContext) {
        val uri = OriginalPhotoUri.sanitize(row.uri)?.let(Uri::parse) ?: throw Unavailable(Original.MISSING)
        if (uri.authority == app.packageName || uri.authority.orEmpty().startsWith(app.packageName + ".") ||
            !runCatching { app.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri == uri } }
                .getOrDefault(false)) throw Unavailable(Original.UNAUTHORIZED)
        try {
            PhotoLocationAccess.open(app, uri)?.use { copy(it, target, expected, job) }
                ?: throw Unavailable(Original.MISSING)
        } catch (_: SecurityException) { throw Unavailable(Original.UNAUTHORIZED) }
    }

    fun open(row: BatchSessionStore.Source, job: CoroutineContext): Opened {
        job.ensureActive()
        if (!BatchSessionStore.validSource(row.id) || row.sha?.let { !digestPattern.matches(it) } == true)
            throw Unavailable(Original.INVALID_REFERENCE)
        directory(cache)
        val file = File(cache, row.id)
        val pin = File(pins, row.id)
        val expected = row.sha
        val safePin = trustedDirectory(pins) && regular(pin)
        if (regular(file)) {
            val trusted = safePin && expected != null && row.stamp != null &&
                Files.isSameFile(file.toPath(), pin.toPath()) && stamp(file) == row.stamp
            val sha = if (trusted) requireNotNull(expected) else hash(file, job)
            if (expected != null && sha != expected) throw Unavailable(Original.IDENTITY_MISMATCH)
            return Opened(sha, Original.CACHE, protect(file, sha, job))
        }
        if (!absent(file)) throw Unavailable(Original.INVALID_REFERENCE)
        if (safePin) {
            val sha = hash(pin, job)
            if (expected != null && sha != expected) throw Unavailable(Original.IDENTITY_MISMATCH)
            linkOrCopy(pin, file, sha, job)
            return Opened(sha, Original.PROTECTED, pin)
        }
        if (expected == null) throw Unavailable(Original.MISSING)
        recoverGranted(row, file, expected, job)
        return Opened(expected, Original.PERSISTED_URI, protect(file, expected, job))
    }

    /** Changing the switch while the editor is open also affects the saved batch.
     * Disabling never unlinks the last good copy or touches an export's RGB lease. */
    fun reconcile(row: BatchSessionStore.Source, enabled: Boolean, job: CoroutineContext): File? {
        if (!BatchSessionStore.validSource(row.id) || !trustedDirectory(cache)) return null
        val file = File(cache, row.id)
        val pin = File(pins, row.id)
        if (!regular(file)) return pin.takeIf { trustedDirectory(pins) && regular(pin) }
        if (enabled) {
            val sha = hash(file, job)
            return if (row.sha == null || sha == row.sha) protect(file, sha, job) else null
        }
        if (trustedDirectory(pins) && regular(pin)) {
            if (Files.isSameFile(file.toPath(), pin.toPath()) || hash(pin, job) == hash(file, job)) release(pin)
        }
        return null
    }
}
