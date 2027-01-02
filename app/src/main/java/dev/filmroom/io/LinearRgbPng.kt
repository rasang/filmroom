package dev.filmroom.io

import dev.filmroom.codec.NativeCodecBridge
import dev.filmroom.codec.PngStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.math.pow

/** SDR transfer at the file boundary, not a film effect or approximate image filter. */
object LinearRgb {
    val srgb8ToLinear: FloatArray = FloatArray(256) { code ->
        val s = code / 255.0
        (if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)).toFloat()
    }

    /** getPixels supplies unpremultiplied sRGB. Composite over opaque
     * white before linearizing, with the same nearest-integer tie rule. */
    internal fun putOverWhite(out:ByteBuffer,argb:Int) {
        val alpha=argb ushr 24
        val red=(argb ushr 16) and 255
        val green=(argb ushr 8) and 255
        val blue=argb and 255
        if(alpha==255) {
            out.putFloat(srgb8ToLinear[red])
            out.putFloat(srgb8ToLinear[green])
            out.putFloat(srgb8ToLinear[blue])
        } else {
            val white=255*(255-alpha)+127
            out.putFloat(srgb8ToLinear[(red*alpha+white)/255])
            out.putFloat(srgb8ToLinear[(green*alpha+white)/255])
            out.putFloat(srgb8ToLinear[(blue*alpha+white)/255])
        }
    }

    fun toSrgb8(value: Float): Int {
        if (!value.isFinite()) throw IOException("Non-finite native RGB output")
        return OutputColorSpace.SRGB.encode8(value)
    }

    fun byteCount(width: Int, height: Int): Long {
        require(PhotoLimits.validSource(width, height)) { "Invalid original dimensions" }
        return width.toLong() * height * 12L
    }
}

/**
 * Standards-compliant non-interlaced RGB8 PNG: IHDR, sRGB or matching iCCP, one zlib stream split
 * over bounded IDAT chunks, IEND. Optional bounded EXIF is supplied by the export pipeline.
 * At most 1 MiB each of input and JNI exchange, two RGB blocks, a bounded
 * zlib output buffer and one 64 KiB IDAT. The stream is never materialized.
 * Input is packed RGB float32 little-endian, already oriented, in the selected linear RGB primaries.
 */
object LinearRgbPng {
    fun encode(
        input: InputStream,
        width: Int,
        height: Int,
        output: OutputStream,
        checkActive: () -> Unit = {},
        onRowEncoded: (Int) -> Unit = {},
        colorSpace: OutputColorSpace = OutputColorSpace.SRGB,
        iccProfile: ByteArray? = null,
        exifMetadata: ByteArray? = null,
        exportMillis: Long? = null,
        pixelPayload: OutputStream? = null,
    ) {
        LinearRgb.byteCount(width, height)
        checkActive()
        val target = DataOutputStream(output)
        // The optional sink sees only a complete metadata-free PNG; main output is unchanged.
        val pixels=DataOutputStream(object:OutputStream() {
            private var side=pixelPayload
            override fun write(value:Int)=write(byteArrayOf(value.toByte()),0,1)
            override fun write(bytes:ByteArray,offset:Int,length:Int) {
                target.write(bytes,offset,length)
                try {side?.write(bytes,offset,length)}
                catch(c:java.util.concurrent.CancellationException){throw c}
                catch(e:InterruptedException){throw e}
                catch(_:Exception){runCatching{side?.close()};side=null}
                catch(_:OutOfMemoryError){runCatching{side?.close()};side=null}
            }
        })
        pixels.write(SIGNATURE)
        val header = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .putInt(width).putInt(height).put(8).put(2).put(0).put(0).put(0).array()
        writeChunk(pixels, "IHDR", header, header.size)
        if(colorSpace==OutputColorSpace.SRGB) {
            // Standard PNG sRGB chunk identifies both primaries and transfer.
            require(iccProfile==null) { dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_86c64f79957e) }
            writeChunk(pixels, "sRGB", byteArrayOf(0), 1)
        } else {
            val profile=iccProfile ?: throw IOException(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7e611ddedc63))
            colorSpace.validateProfile(profile)
            if(profile.size !in 128..65536 || String(profile,36,4,Charsets.US_ASCII)!="acsp" || String(profile,16,4,Charsets.US_ASCII)!="RGB ")throw IOException(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7f988b809315))
            val packed=ByteArrayOutputStream()
            // ASCII profile keyword, NUL, compression method0, zlib profile.
            packed.write(colorSpace.id.toByteArray(Charsets.US_ASCII));packed.write(0);packed.write(0)
            DeflaterOutputStream(packed).use{it.write(profile)}
            val chunk=packed.toByteArray();writeChunk(pixels,"iCCP",chunk,chunk.size)
        }
        writeMetadata(target,exifMetadata,exportMillis)
        val chunks = IdatChunks(pixels, checkActive)
        // Large photographs are entropy-heavy. Preserve exact filter-0
        // scanlines while spending less time on the zlib match search.
        val large=width.toLong()*height>=1024*1024
        if (large && width <= 16384 && NativeCodecBridge.available &&
            streamNative(input, width, height, colorSpace, chunks, checkActive, onRowEncoded)) {
            checkActive()
            if (input.read() != -1) throw IOException("Native RGB file contains trailing bytes")
            chunks.finish()
            checkActive()
            writeChunk(pixels, "IEND", ByteArray(0), 0)
            target.flush()
            return
        }
        val deflater = Deflater(if(large)Deflater.BEST_SPEED else 6, false)
        try {
            val compressed = DeflaterOutputStream(chunks, deflater, 64 * 1024)
            var native=large && width<=16384 && dev.filmroom.codec.NativeCodecBridge.available
            val batch=if(native)minOf(32,1024*1024/(width*12)) else 1
            val floats=ByteArray(width*12*batch)
            val values=ByteBuffer.wrap(floats).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val chunk=FloatArray(minOf(1024,width*3))
            val transfer=colorSpace.transfer
            val stride=width*3+1
            val pixelsBlock=ByteArray(stride*batch)
            for(start in 0 until height step batch) {
                checkActive()
                val rows=minOf(batch,height-start)
                readFully(input,floats,width*12*rows)
                if(native)native=transfer.nativeRows(floats,width,rows,pixelsBlock)
                // A missing JNI entry or non-finite input selects the scalar
                // validator before any bytes from this block are emitted.
                if(!native) {
                    values.position(0)
                    repeat(rows) { y ->
                        checkActive()
                        var at=y*stride
                        pixelsBlock[at++]=0
                        val end=(y+1)*stride
                        while(at<end) {
                            val count=minOf(chunk.size,end-at)
                            values.get(chunk,0,count)
                            for(i in 0 until count)pixelsBlock[at++]=transfer.encode(chunk[i]).toByte()
                        }
                    }
                }
                // The native transfer has already validated the whole
                // bounded block. Feed zlib once per block while retaining
                // ordered row progress and cooperative cancellation.
                checkActive()
                compressed.write(pixelsBlock,0,rows*stride)
                repeat(rows) { y ->
                    checkActive()
                    onRowEncoded(start+y+1)
                }
            }
            checkActive()
            if (input.read() != -1) throw IOException("Native RGB file contains trailing bytes")
            compressed.finish()
            chunks.finish()
            checkActive()
            writeChunk(pixels, "IEND", ByteArray(0), 0)
            target.flush()
        } finally {
            deflater.end()
        }
    }

    private fun streamNative(
        input: InputStream, width: Int, height: Int, space: OutputColorSpace, chunks: IdatChunks,
        checkActive: () -> Unit, onRowEncoded: (Int) -> Unit,
    ): Boolean {
        var started = false
        var done = 0
        val sink = object : PngStream {
            override fun readRows(buffer: ByteArray, length: Int) {
                started = true
                checkActive()
                readFully(input, buffer, length)
            }

            override fun compressedRows(buffer: ByteArray, length: Int, completed: Int) {
                started = true
                checkActive()
                chunks.write(buffer, 0, length)
                while (done < completed) {
                    checkActive()
                    onRowEncoded(++done)
                }
            }
        }
        val spool = input as? LinearSpoolInput
        val encoded = try {
            val fd = spool?.fdAtStart ?: -1
            val ok = space.transfer.nativeStream(width, height, sink, fd)
            if (ok && fd >= 0) checkNotNull(spool).consumed(width.toLong() * height * 12)
            ok
        } catch (e: UnsatisfiedLinkError) {
            if (started) throw e
            return false
        }
        if (!encoded && !started) return false
        // Neither the source nor the destination needs to be seekable. Never
        // retry a partially consumed stream after an error or cancellation.
        if (!encoded || done != height) throw IOException("Unable to encode RGB scanlines")
        return true
    }

    private val SIGNATURE=byteArrayOf(0x89.toByte(),0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a)

    private fun writeMetadata(target:DataOutputStream,exif:ByteArray?,millis:Long?) {
        exif?.let {require(it.size in 8..60000);writeChunk(target,"eXIf",it,it.size)}
        millis?.let {
            val time=java.time.Instant.ofEpochMilli(it).atOffset(java.time.ZoneOffset.UTC)
            val bytes=ByteBuffer.allocate(7).order(ByteOrder.BIG_ENDIAN).putShort(time.year.toShort())
                .put(time.monthValue.toByte()).put(time.dayOfMonth.toByte()).put(time.hour.toByte())
                .put(time.minute.toByte()).put(time.second.toByte()).array()
            writeChunk(target,"tIME",bytes,bytes.size)
        }
    }

    /** Accept ONLY our bounded metadata-free container. No previous EXIF/GPS/time/unknown
     * ancillary chunk can pass through. IDAT bytes and their original boundaries stay identical.
     * Exact content hashing is checked by the owner before this stream reaches MediaStore. */
    fun replayPixelPayload(input:InputStream,output:OutputStream,width:Int,height:Int,
        colorSpace:OutputColorSpace=OutputColorSpace.SRGB,iccProfile:ByteArray?=null,
        exifMetadata:ByteArray?=null,exportMillis:Long?=null,checkActive:()->Unit={}) {
        val source=DataInputStream(input);val target=DataOutputStream(output)
        val signature=ByteArray(8).also{source.readFully(it)}
        if(!signature.contentEquals(SIGNATURE))throw IOException("Invalid cached PNG signature")
        target.write(signature)
        var stage=0;var idats=0;var total=8L
        while(true) {
            checkActive()
            val size=source.readInt();val type=ByteArray(4).also{source.readFully(it)}
            if(size !in 0..(128*1024) || total+size+12>32L*1024*1024)throw IOException("Invalid cached PNG chunk size")
            val bytes=ByteArray(size).also{source.readFully(it)};val expectedCrc=source.readInt()
            val crc=CRC32().apply{update(type);update(bytes)}
            if(crc.value.toInt()!=expectedCrc)throw IOException("Invalid cached PNG checksum")
            val name=type.toString(Charsets.US_ASCII)
            when {
                stage==0 && name=="IHDR" -> {
                    val expected=ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).putInt(width).putInt(height).put(8).put(2).put(0).put(0).put(0).array()
                    if(!bytes.contentEquals(expected))throw IOException("Incompatible cached PNG dimensions")
                    stage=1
                }
                stage==1 && name=="sRGB" && colorSpace==OutputColorSpace.SRGB -> {
                    if(iccProfile!=null || !bytes.contentEquals(byteArrayOf(0)))throw IOException("Incompatible cached PNG color")
                    stage=2
                }
                stage==1 && name=="iCCP" && colorSpace!=OutputColorSpace.SRGB -> {
                    val profile=iccProfile ?: throw IOException("Missing cached PNG profile")
                    colorSpace.validateProfile(profile)
                    val packed=ByteArrayOutputStream();packed.write(colorSpace.id.toByteArray(Charsets.US_ASCII));packed.write(0);packed.write(0)
                    DeflaterOutputStream(packed).use{it.write(profile)}
                    if(!bytes.contentEquals(packed.toByteArray()))throw IOException("Incompatible cached PNG profile")
                    stage=2
                }
                stage>=2 && name=="IDAT" -> {
                    if(size==0 || size>64*1024)throw IOException("Invalid cached PNG IDAT")
                    if(idats++==0)writeMetadata(target,exifMetadata,exportMillis)
                    stage=3
                }
                stage==3 && name=="IEND" && size==0 -> {
                    if(source.read()!=-1)throw IOException("Trailing cached PNG bytes")
                    writeChunk(target,name,bytes,size);target.flush();checkActive();return
                }
                else -> throw IOException("Unexpected cached PNG chunk")
            }
            writeChunk(target,name,bytes,size);total+=size+12
        }
    }

    private fun readFully(input: InputStream, destination: ByteArray, length:Int) {
        var offset = 0
        while (offset < length) {
            val count = input.read(destination, offset, length - offset)
            if (count < 0) throw EOFException("Native RGB file is incomplete")
            if (count == 0) {
                val byte = input.read()
                if (byte < 0) throw EOFException("Native RGB file is incomplete")
                destination[offset++] = byte.toByte()
            } else offset += count
        }
    }

    private fun writeChunk(output: DataOutputStream, name: String, bytes: ByteArray, length: Int) {
        val type = name.toByteArray(Charsets.US_ASCII)
        val crc = CRC32()
        crc.update(type)
        crc.update(bytes, 0, length)
        output.writeInt(length)
        output.write(type)
        output.write(bytes, 0, length)
        output.writeInt(crc.value.toInt())
    }

    private class IdatChunks(private val output: DataOutputStream, private val checkActive: () -> Unit) : OutputStream() {
        // Keep the framing in the same bounded block. One admission and
        // one optional cache write cover a complete 64 KiB IDAT chunk.
        private val capacity = 64 * 1024
        private val buffer = ByteArray(capacity + 12)
        private val frame = ByteBuffer.wrap(buffer).order(ByteOrder.BIG_ENDIAN).putInt(4,0x49444154)
        private val crc = CRC32()
        private var used = 0
        override fun write(value: Int) {
            if (used == capacity) flushChunk()
            buffer[8 + used++] = value.toByte()
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var source = offset
            var left = length
            while (left > 0) {
                if (used == capacity) flushChunk()
                val count = minOf(left, capacity - used)
                bytes.copyInto(buffer, 8 + used, source, source + count)
                used += count; source += count; left -= count
            }
        }
        fun finish() { if (used > 0) flushChunk() }
        private fun flushChunk() {
            checkActive()
            frame.putInt(0,used)
            crc.reset()
            crc.update(buffer,4,4+used)
            frame.putInt(8+used,crc.value.toInt())
            output.write(buffer,0,used+12)
            used = 0
        }
    }
}
