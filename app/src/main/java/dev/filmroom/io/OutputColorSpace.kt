package dev.filmroom.io

import java.io.IOException
import kotlin.math.pow
import kotlin.math.roundToInt

/** File-boundary encoding only. Engine output must already use these primaries. */
enum class OutputColorSpace(val id:String,val iccAsset:String,val profileSha256:String) {
    SRGB("sRGB","srgb.icc","5dc910f30a690a4858c212e701c90d0224933dec5363044aa9e6f9b3de35f1b1"),
    DISPLAY_P3("Display P3","display-p3.icc","eb86621701124eec88381738870d7562031423c11b6f1c1cbd6b8db72ca68748"),
    ADOBE_RGB("Adobe RGB (1998)","adobe-rgb-1998.icc","f390459ab91ba6544934c040cc937b02cb6ba5b7b351f98ae617eeb0919bc007");
    fun validateProfile(bytes:ByteArray) {
        val digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
        if(digest!=profileSha256)throw IOException(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9f7eee77bb73))
    }
    fun encode8(value:Float):Int = transfer.encode(value)
    internal val transfer: LinearTransfer8
        get() = if (this == ADOBE_RGB) adobeTransfer else srgbTransfer

    internal fun scalar8(value:Float):Int {
        if(!value.isFinite())throw IOException(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a5d702fd2654))
        val v=value.toDouble().coerceIn(0.0,1.0)
        val encoded=if(this==ADOBE_RGB)v.pow(256.0/563.0) else if(v<=0.0031308)12.92*v else 1.055*v.pow(1.0/2.4)-0.055
        return (encoded*255.0).roundToInt().coerceIn(0,255)
    }
    companion object {
        private val srgbTransfer by lazy { LinearTransfer8(SRGB) }
        private val adobeTransfer by lazy { LinearTransfer8(ADOBE_RGB) }
        fun parse(id:String):OutputColorSpace = entries.firstOrNull{it.id==id}
            ?: throw IOException(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7d7e6c47e8d9))
    }
}

/**
 * Exact f32 -> byte transfer. Each cut is the first representable input
 * rounded to the next output code by the scalar encoder on this runtime.
 * The inverse curve is just a starting estimate. Comparing adjacent floats
 * retains the scalar tie rule. No interpolation, LUT quantization or clipping
 * is introduced before file/display encoding.
 */
internal class LinearTransfer8(private val space: OutputColorSpace) {
    private val cuts = FloatArray(257)
    // [2^-24, 1), using the exponent and top eight mantissa bits.
    private val first = ByteArray(24 * 256)
    init {
        for (level in 1..255) {
            val encoded = (level - 0.5) / 255.0
            val estimate = when {
                space == OutputColorSpace.ADOBE_RGB -> encoded.pow(563.0 / 256.0)
                encoded <= 0.04045 -> encoded / 12.92
                else -> ((encoded + 0.055) / 1.055).pow(2.4)
            }
            var bits = estimate.toFloat().toRawBits()
            while (space.scalar8(Float.fromBits(bits)) < level) bits++
            while (space.scalar8(Float.fromBits(bits - 1)) >= level) bits--
            cuts[level] = Float.fromBits(bits)
        }
        cuts[256] = Float.POSITIVE_INFINITY
        val start = (127 - 24) * 256
        check(cuts[1] >= Float.fromBits(start shl 15))
        var code = 0
        for (index in first.indices) {
            val floor = Float.fromBits((index + start) shl 15)
            while (floor >= cuts[code + 1]) code++
            first[index] = code.toByte()
        }
    }

    // Let native use this runtime's exact scalar thresholds. No transfer
    // function or pow implementation is duplicated in the codec.
    fun nativeStream(width: Int, height: Int, io: dev.filmroom.codec.PngStream, fd: Int = -1) =
        dev.filmroom.codec.NativeCodecBridge.nativePngEncode(width, height, cuts, first, io, fd)

    fun nativeRows(input:ByteArray,width:Int,rows:Int,output:ByteArray):Boolean = try {
        dev.filmroom.codec.NativeCodecBridge.nativePngRows(input,width,rows,cuts,first,output)
    } catch(_:UnsatisfiedLinkError) { false }

    fun encode(value: Float): Int {
        if (!value.isFinite()) return space.scalar8(value)
        if (value < cuts[1]) return 0
        if (value >= cuts[255]) return 255
        val index = (value.toRawBits() ushr 15) - (127 - 24) * 256
        var code = first[index].toInt() and 255
        while (value >= cuts[code + 1]) code++
        return code
    }
}
