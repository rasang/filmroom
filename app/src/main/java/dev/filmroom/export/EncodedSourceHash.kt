package dev.filmroom.export

import dev.filmroom.io.PhotoLimits
import dev.filmroom.engine.NativeFilmBridge
import java.io.File

/** Full-content identity, never a sampled or metadata-only identity. Large linear sources
 * use the existing image admission limits, not an increased generic-file allowance.
 * One attempt shares one cooperative budget across lookup and publication revalidation.
 * Blocking filesystem calls cannot be preempted, but no further chunk is read after expiry.
 */
internal class EncodedSourceHash(
    private val inputKind:String,
    private val width:Int,
    private val height:Int,
    private val nanoTime:()->Long=System::nanoTime,
) {
    // Small files retain the tight legacy budget. Give admitted 50–150 MP
    // linear snapshots a size-based allowance, shared by both validation passes.
    private var remainingNanos:Long?=null

    fun hash(file:File,checkActive:()->Unit):String? {
        checkActive()
        val size=file.length()
        val limit=sourceLimit(inputKind,width,height,size) ?: return null
        val budget=remainingNanos ?: budgetNanos(size)
        if(budget<=0)return null
        val started=nanoTime()
        fun active()=nanoTime()-started < budget
        try {
            if(size>=LARGE_SOURCE_BYTES && NativeFilmBridge.loadError==null) {
                // Keep the same non-alias and replacement checks on both paths.
                if(!active() || file.absoluteFile!=file.canonicalFile)return null
                fun stamp()=java.nio.file.Files.readAttributes(file.toPath(),
                    java.nio.file.attribute.BasicFileAttributes::class.java,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                val before=stamp()
                if(!before.isRegularFile || before.size()!=size)return null
                val digest=try {
                    NativeFilmBridge.nativeEncodedSourceSha256(file.absolutePath,size) {
                        checkActive()
                        active()
                    }
                } catch(_:UnsatisfiedLinkError) {
                    // CPU-only and older host libraries have no digest ABI.
                    // Only an absent entry point can fall back. A refused or
                    // interrupted native digest must never be retried here.
                    return EncodedPayloadCache.hashFile(file,limit,::active,checkActive)
                }
                checkActive()
                val after=stamp()
                return digest?.takeIf { active() && it.length==64 &&
                    it.all { c -> c in '0'..'9' || c in 'a'..'f' } && after.isRegularFile &&
                    after.size()==size && before.fileKey()==after.fileKey() &&
                    before.lastModifiedTime()==after.lastModifiedTime() }
            }
            return EncodedPayloadCache.hashFile(file,limit,::active,checkActive)
        } finally {
            remainingNanos=(budget-(nanoTime()-started).coerceAtLeast(0)).coerceAtLeast(0)
        }
    }

    companion object {
        const val LARGE_SOURCE_BYTES=8L*1024*1024
        const val HASH_BUDGET_NANOS=1_000_000_000L
        internal fun budgetNanos(bytes:Long):Long {
            val unit=128L*1024*1024
            return HASH_BUDGET_NANOS*(1+(bytes-1)/unit).coerceIn(1L,14L)
        }
        fun sourceLimit(kind:String,width:Int,height:Int,bytes:Long):Long? {
            if(kind in setOf("LINEAR","LINEAR_SOURCE","RAW")) {
                if(!PhotoLimits.validSource(width,height))return null
                val expected=width.toLong()*height*12
                return expected.takeIf{bytes==it}
            }
            return EncodedPayloadCache.MAX_SOURCE_BYTES.takeIf{kind=="ENCODED" && bytes in 1..it}
        }
    }
}

internal typealias SourceVersion=dev.filmroom.io.SourceVersion
