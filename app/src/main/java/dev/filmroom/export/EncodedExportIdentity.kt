package dev.filmroom.export

import dev.filmroom.io.ExportFormat
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.imprint.ImprintContent

/** Pixel-payload identity, deliberately NOT a finished-file identity. Current exportMillis is
 * applied only AFTER copying the payload; freezing it here would leak the previous export time.
 * Metadata is still conservatively keyed in full, including resolved original-zone/GPS policy.
 * All glyphs, ICC and compositor code/assets are APK-owned, and the cache never survives a process.
 */
internal object EncodedExportIdentity {
    fun supported(job:ExportJob)=!job.parameters.preImagingBorder && when(job.format) {
        ExportFormat.JPEG, ExportFormat.PNG -> true
        ExportFormat.TIFF16 -> job.outputWidth.toLong() * job.outputHeight * 6L <= EncodedPayloadCache.MAX_BYTES
        else -> false
    }
    fun key(job:ExportJob,sourceDigest:String,science:String,metadata:PhotoMetadata):EncodedPayloadCache.Key =
        presentation(job, metadata).bind(sourceDigest, science)

    /** A mismatch proves a cold export before opening a large source. A match
     * never authorizes reuse: the digest and current science proof are mandatory. */
    class Presentation internal constructor(val digest: String) {
        fun bind(sourceDigest: String, science: String): EncodedPayloadCache.Key =
            EncodedPayloadCache.key("encoded-pixels-v3", digest, sourceDigest, science)
                .copy(presentation = digest)
    }

    fun presentation(job: ExportJob, metadata: PhotoMetadata): Presentation {
        require(supported(job))
        val imprint=ImprintContent.from(metadata,job.parameters.imprint)
        val identity=EncodedPayloadCache.key("png-bare-v1:metadata-before-write:oriented-source-v1:alpha-white",
            job.inputKind,job.sourceWidth.toString(),job.sourceHeight.toString(),job.maxEdge?.toString(),
            job.width.toString(),job.height.toString(),job.outputWidth.toString(),job.outputHeight.toString(),
            job.parameters.json("export",includePresentation=true),job.border?.json(),job.crop?.json(),
            job.format.name,if(job.format==ExportFormat.TIFF16)"16" else "8",job.quality.toString(),job.parameters.outputColorSpace,dev.filmroom.io.OutputColorSpace.parse(job.parameters.outputColorSpace).profileSha256,
            metadata.toJson(),EncodedPayloadCache.digestBytes(metadata.exifBytes(job.outputWidth,job.outputHeight,job.parameters.outputColorSpace,0)),
            imprint.date,imprint.fields.joinToString("|"){"${it.kind}:${it.text}:${it.meteringMode}"})
        return Presentation(identity.digest)
    }
}
