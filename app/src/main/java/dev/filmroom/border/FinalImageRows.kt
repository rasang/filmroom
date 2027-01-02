package dev.filmroom.border

import android.graphics.Bitmap
import dev.filmroom.codec.NativeCodecBridge
import dev.filmroom.io.LinearRgb
import dev.filmroom.io.LinearSpoolInput
import dev.filmroom.io.OutputColorSpace
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The same bounded two-row traversal feeds plain-crop and border preview/export. */
internal object FinalImageRows {
    fun walk(sourceWidth:Int,outputWidth:Int,outputHeight:Int,map:FinalImageSampling,checkActive:()->Unit,
             read:(Int,FloatArray)->Unit,compose:(Int,FloatArray,FloatArray,Double,FloatArray)->Unit,write:(Int,FloatArray)->Unit,readTile:((Int,Int,Int,Int,FloatArray)->Unit)?=null,sourceHeight:Int=map.inputHeight,onProgress:((Int,Int)->Unit)?=null) {
        require(sourceWidth==map.inputWidth && sourceHeight==map.inputHeight)
        var first=FloatArray(sourceWidth*3);var second=FloatArray(sourceWidth*3)
        var firstIndex=-1;var secondIndex=-1;val row=FloatArray(outputWidth*3)
        val tiles=if(map.rotated)FinalImageTileCache(sourceWidth,sourceHeight,readTile ?: {x,y,w,h,out->
            for(dy in 0 until h){read(y+dy,first);first.copyInto(out,dy*FinalImageTileCache.EDGE*3,x*3,(x+w)*3)}
        })else null
        onProgress?.invoke(0,outputHeight)
        for(y in 0 until outputHeight){
            checkActive();val sampling=map.row(y)
            if(tiles!=null){if(map.rowHasPhoto(y))map.prepareRotatedRow(y,tiles)}
            else if(map.rowHasPhoto(y)){
                if(firstIndex!=sampling.first){
                    if(secondIndex==sampling.first){val old=first;first=second;second=old;val index=firstIndex;firstIndex=secondIndex;secondIndex=index}
                    else {read(sampling.first,first);firstIndex=sampling.first}
                }
                if(sampling.second!=sampling.first && secondIndex!=sampling.second){read(sampling.second,second);secondIndex=sampling.second}
            }
            compose(y,first,if(sampling.second==sampling.first)first else second,sampling.fraction,row)
            write(y,row)
            onProgress?.invoke(y+1,outputHeight)
        }
    }
    private fun batch(width: Int, output: Int) =
        minOf(8, 1024 * 1024 / (width * 24), 768 * 1024 / (output * 24))

    // Two read-only source rows per worker, page alignment, one native x map,
    // and a double-precision band on both sides of JNI. The shared codec pool
    // is process-wide. Rotated and small exports keep the existing traversal.
    fun nativeWorkingBytes(width: Int, output: Int, height: Int): Long {
        if (output.toLong() * height < 1_048_576 || width !in 1..30000 || output !in 1..30000) return 0L
        return batch(width, output) * (width * 24L + output * 48L + 64L * 1024) + output * 12L
    }

    // Integer grids already use two cached source rows and, for aligned
    // crops, a direct array copy. Expanding those rows to doubles and sending
    // them back over JNI adds work without doing any interpolation.
    internal fun needsInterpolation(map: FinalImageSampling, height: Int): Boolean =
        map.fraction.any { it != 0.0 } || (0 until height).any { y ->
            map.rowHasPhoto(y) && map.row(y).fraction != 0.0
        }

    /** File adapters consume only map.sample or map.copyCropRow. Blend artwork
     * and imprints in the original Kotlin order after full precision sampling. */
    internal fun walkNative(
        fd: Int, height: Int, map: FinalImageSampling, checkActive: () -> Unit,
        compose: (Int, FloatArray, FloatArray, Double, FloatArray) -> Unit,
        write: (Int, FloatArray) -> Unit, onProgress: ((Int, Int) -> Unit)?,
    ): Boolean {
        val width = map.x0.size
        require(width in 1..30000 && map.inputWidth in 1..30000 && !map.rotated)
        val count = batch(map.inputWidth, width)
        val indices = IntArray(count)
        val amounts = DoubleArray(count)
        val samples = DoubleArray(width * 3 * count)
        val row = FloatArray(width * 3)
        val unused = FloatArray(0)
        // Match walk's two cached source rows. The aperture controls reads,
        // but a feathered atlas can still sample past its bottom edge. Keep
        // the previous pair across batches and use the current row's weight.
        var firstIndex = -1
        for (start in 0 until height step count) {
            checkActive()
            val rows = minOf(count, height - start)
            repeat(rows) { i ->
                val at = map.row(start + i)
                if (map.rowHasPhoto(start + i)) firstIndex = at.first
                indices[i] = firstIndex
                amounts[i] = at.fraction
            }
            val valid = try {
                NativeCodecBridge.nativePhotoRows(fd, map.inputWidth, map.inputHeight,
                    map.x0, map.fraction, indices, amounts, rows, samples)
            } catch (e: UnsatisfiedLinkError) {
                if (start == 0) return false
                throw e
            }
            if (!valid && start == 0) return false
            if (!valid) throw IOException("Invalid final image source rows")
            if (start == 0) onProgress?.invoke(0, height)
            repeat(rows) { i ->
                checkActive()
                val y = start + i
                map.withSampledRow(samples, i * row.size) {
                    compose(y, unused, unused, amounts[i], row)
                }
                write(y, row)
                onProgress?.invoke(y + 1, height)
            }
        }
        return true
    }

    fun file(source:File,destination:File,sourceWidth:Int,sourceHeight:Int,outputWidth:Int,outputHeight:Int,
             map:FinalImageSampling,checkActive:()->Unit,onProgress:((Int,Int)->Unit)?=null,sampleNative:Boolean=false,compose:(Int,FloatArray,FloatArray,Double,FloatArray)->Unit) {
        require(source.canonicalFile!=destination.canonicalFile)
        require(source.length()==sourceWidth.toLong()*sourceHeight*12L)
        val part=File(destination.parentFile,destination.name+".part")
        require(part.canonicalFile!=source.canonicalFile);check(!part.exists()||part.delete())
        try {
            val native = sampleNative && !map.rotated && map.inputHeight in 1..30000 &&
                nativeWorkingBytes(map.inputWidth, outputWidth, outputHeight) > 0L &&
                needsInterpolation(map, outputHeight) && NativeCodecBridge.available
            LinearSpoolInput(source, allowMapping = native, buffered = false).use{input->FileOutputStream(part).use{file->
                val out=BufferedOutputStream(file,512*1024)
                val encoded=ByteArray(outputWidth*12)
                val target=ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                fun writeRow(@Suppress("UNUSED_PARAMETER") y: Int, row: FloatArray) {
                    target.position(0)
                    target.put(row)
                    out.write(encoded)
                }
                val descriptor = input.fdAtStart
                if (descriptor < 0 || !walkNative(descriptor, outputHeight, map, checkActive, compose, ::writeRow, onProgress)) {
                    val bytes=ByteBuffer.allocateDirect(sourceWidth*12).order(ByteOrder.LITTLE_ENDIAN)
                    val samples=bytes.asFloatBuffer()
                    // One positioned read per tile slice instead of seeking
                    // and then copying through a heap array for each short row.
                    val channel=input.channel
                    fun read(offset:Long,width:Int,row:FloatArray,dst:Int) {
                        bytes.clear()
                        bytes.limit(width*12)
                        while(bytes.hasRemaining()) {
                            if(channel.read(bytes,offset+bytes.position())<=0)throw EOFException()
                        }
                        samples.position(0)
                        samples.get(row,dst,width*3)
                    }
                    walk(sourceWidth,outputWidth,outputHeight,map,checkActive,read={index,row->
                        read(index.toLong()*sourceWidth*12L,sourceWidth,row,0)
                        require(row.all{it.isFinite()}){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e47ae3f26387)}
                    },compose=compose,write=::writeRow,sourceHeight=sourceHeight,onProgress=onProgress,
                    readTile={x,y,w,h,tile->
                        for(dy in 0 until h){
                            checkActive()
                            read(((y+dy).toLong()*sourceWidth+x)*12L,w,tile,dy*FinalImageTileCache.EDGE*3)
                        }
                        require(tile.all{it.isFinite()}){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e47ae3f26387)}
                    })
                }
                out.flush()
            }}
            checkActive();check(part.length()==outputWidth.toLong()*outputHeight*12L)
            Files.move(part.toPath(),destination.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }finally{part.delete()}
    }
    fun bitmap(photo:Bitmap,outputWidth:Int,outputHeight:Int,map:FinalImageSampling,checkActive:()->Unit,
               compose:(Int,FloatArray,FloatArray,Double,FloatArray)->Unit):Bitmap {
        checkActive()
        require(photo.width==map.inputWidth && photo.height==map.inputHeight)
        require(outputWidth>0 && outputHeight>0)
        val out=Bitmap.createBitmap(outputWidth,outputHeight,Bitmap.Config.ARGB_8888)
        try {
            val ints=IntArray(photo.width);val pixels=IntArray(outputWidth)
            val tilePixels=if(map.rotated)IntArray(FinalImageTileCache.EDGE*FinalImageTileCache.EDGE)else null
            walk(photo.width,outputWidth,outputHeight,map,checkActive,read={y,row->
                photo.getPixels(ints,0,photo.width,0,y,photo.width,1)
                for(x in ints.indices){val c=ints[x];row[x*3]=LinearRgb.srgb8ToLinear[(c ushr 16)and 255];row[x*3+1]=LinearRgb.srgb8ToLinear[(c ushr 8)and 255];row[x*3+2]=LinearRgb.srgb8ToLinear[c and 255]}
            },compose=compose,write={y,row->
                for(x in pixels.indices)pixels[x]=(0xff shl 24)or(OutputColorSpace.SRGB.encode8(row[x*3])shl 16)or(OutputColorSpace.SRGB.encode8(row[x*3+1])shl 8)or OutputColorSpace.SRGB.encode8(row[x*3+2])
                out.setPixels(pixels,0,outputWidth,0,y,outputWidth,1)
            },sourceHeight=photo.height,readTile={x,y,w,h,tile->
                checkActive();photo.getPixels(tilePixels!!,0,w,x,y,w,h)
                for(dy in 0 until h){
                    for(dx in 0 until w){val c=tilePixels[dy*w+dx];val at=(dy*FinalImageTileCache.EDGE+dx)*3
                        tile[at]=LinearRgb.srgb8ToLinear[(c ushr 16)and 255];tile[at+1]=LinearRgb.srgb8ToLinear[(c ushr 8)and 255];tile[at+2]=LinearRgb.srgb8ToLinear[c and 255]
                    }
                }
            })
            return out
        }catch(t:Throwable){out.recycle();throw t}
    }
}
