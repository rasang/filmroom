package dev.filmroom.io

import android.graphics.Bitmap
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import dev.filmroom.engine.NativeFilmBridge

/** Immutable, bounded linear-sRGB engine input. Display encoding must never feed RAW effects. */
class LinearPreview internal constructor(val width:Int,val height:Int,private val storage:ByteBuffer) {
    /** A fresh cursor for each native call; readers cannot mutate the source cache. */
    fun buffer():ByteBuffer=storage.asReadOnlyBuffer().order(ByteOrder.nativeOrder()).apply { rewind() }
}

/** Bounded linear-light resampling for effect previews and exports; never quantizes RAW input. */
object LinearSpool {
    fun linearPreview(file:File,width:Int,height:Int,maxEdge:Int,job:CoroutineContext):LinearPreview {
        require(maxEdge in 1..dev.filmroom.engine.NativeMemoryPolicy.DETAIL_PREVIEW_EDGE)
        return boundedLinearPreview(file,width,height,maxEdge,job)
    }
    /** The independent refinement source leaves the ordinary 768 preview cache untouched. */
    internal fun refinedPreview(file:File,width:Int,height:Int,job:CoroutineContext,maxEdge:Int=dev.filmroom.engine.NativeMemoryPolicy.REFINED_PREVIEW_EDGE):LinearPreview {
        require(maxEdge in 1..dev.filmroom.engine.NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE)
        return boundedLinearPreview(file,width,height,maxEdge,job)
    }
    private fun validateSource(file:File,width:Int,height:Int,job:CoroutineContext) {
        job.ensureActive()
        // Reject a stale or truncated spool before allocating a full zoom frame.
        require(file.length()==LinearRgb.byteCount(width,height))
    }
    private fun boundedLinearPreview(file:File,width:Int,height:Int,maxEdge:Int,job:CoroutineContext):LinearPreview {
        validateSource(file,width,height,job)
        val size=PhotoLimits.fit(width,height,maxEdge)
        val data=ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(size.width,size.height),12)).order(ByteOrder.nativeOrder())
        // Only an unavailable native entry can select the old reader. Never
        // publish, retry or cache a partial, invalid or cancelled native frame.
        // The bounded native reader can fill ordinary 256 metering and 512
        // preview grids directly. A large source benefits even for small picker grids.
        val native=if((file.length()>=4L*1024*1024 || size.width*size.height>=32*1024) && NativeFilmBridge.loadError==null) {
            try {
                NativeFilmBridge.nativeRefinedSource(file.absolutePath,width,height,size.width,size.height,data){job.isActive}
            } catch(_:UnsatisfiedLinkError) { null }
        } else null
        job.ensureActive()
        if(native==null) {
            val floats=data.asFloatBuffer()
            rows(file,width,height,size.width,size.height,job){_,row->floats.put(row)}
        } else require(native){"Invalid linear preview source"}
        job.ensureActive()
        return LinearPreview(size.width,size.height,data)
    }

    fun preview(file:File,width:Int,height:Int,maxEdge:Int,job:CoroutineContext):Bitmap {
        validateSource(file,width,height,job)
        val size=PhotoLimits.fit(width,height,maxEdge)
        val bitmap=Bitmap.createBitmap(size.width,size.height,Bitmap.Config.ARGB_8888)
        try {
            if(maxEdge<=2560 && NativeFilmBridge.loadError==null) {
                val complete=try {
                    NativeFilmBridge.nativeExportSourcePreview(file.absolutePath,width,height,bitmap,0,size.height)
                } catch (_:UnsatisfiedLinkError) { false }
                job.ensureActive()
                if(complete)return bitmap
            }
            val pixels=IntArray(size.width)
            rows(file,width,height,size.width,size.height,job){y,row->
                for(x in pixels.indices)pixels[x]=0xff000000.toInt() or (LinearRgb.toSrgb8(row[x*3]) shl 16) or (LinearRgb.toSrgb8(row[x*3+1]) shl 8) or LinearRgb.toSrgb8(row[x*3+2])
                bitmap.setPixels(pixels,0,size.width,0,y,size.width,1)
            }
            job.ensureActive();return bitmap
        } catch(t:Throwable){bitmap.recycle();throw t}
    }
    fun resize(file:File,width:Int,height:Int,target:File,size:PhotoLimits.Dimensions,job:CoroutineContext,onProgress:((Int,Int)->Unit)?=null) {
        require(PhotoLimits.validSource(size.width,size.height))
        validateSource(file,width,height,job)
        require(target.createNewFile())
        var success=false
        try {
            target.outputStream().buffered(256*1024).use {output->
                val bytes=ByteBuffer.allocate(size.width*12).order(ByteOrder.LITTLE_ENDIAN)
                val floats=bytes.asFloatBuffer()
                onProgress?.invoke(0,size.height)
                rows(file,width,height,size.width,size.height,job){y,row->floats.clear();floats.put(row);output.write(bytes.array());onProgress?.invoke(y+1,size.height)}
            }
            job.ensureActive();success=true
        } finally {if(!success)target.delete()}
    }
    fun fromBitmap(bitmap:Bitmap,target:File,job:CoroutineContext,onProgress:((Int,Int)->Unit)?=null) {
        require(target.createNewFile());var success=false
        try {
            target.outputStream().buffered(256*1024).use {out->
                val colors=IntArray(bitmap.width);val bytes=ByteBuffer.allocate(bitmap.width*12).order(ByteOrder.LITTLE_ENDIAN)
                onProgress?.invoke(0,bitmap.height)
                repeat(bitmap.height){y->job.ensureActive();bitmap.getPixels(colors,0,bitmap.width,0,y,bitmap.width,1);bytes.clear()
                    colors.forEach{c->bytes.putFloat(LinearRgb.srgb8ToLinear[(c ushr 16)and 255]);bytes.putFloat(LinearRgb.srgb8ToLinear[(c ushr 8)and 255]);bytes.putFloat(LinearRgb.srgb8ToLinear[c and 255])};out.write(bytes.array());onProgress?.invoke(y+1,bitmap.height)}
            };job.ensureActive();success=true
        }finally{if(!success)target.delete()}
    }
    private fun rows(file:File,width:Int,height:Int,outWidth:Int,outHeight:Int,job:CoroutineContext,consumer:(Int,FloatArray)->Unit){
        job.ensureActive()
        val expectedBytes=LinearRgb.byteCount(width,height)
        // Compute the same pixel centres in Double once. Keep the interpolation
        // in the original float order, including the zero-weight neighbours.
        val left=IntArray(outWidth)
        val right=IntArray(outWidth)
        val weight=FloatArray(outWidth)
        repeat(outWidth){x->
            val fx=((x+0.5)*width/outWidth-0.5).coerceIn(0.0,(width-1).toDouble())
            val x0=floor(fx).toInt()
            left[x]=x0*3
            right[x]=(x0+1).coerceAtMost(width-1)*3
            weight[x]=(fx-x0).toFloat()
        }
        RandomAccessFile(file,"r").use {input->
            require(input.length()==expectedBytes)
            // Two adjacent source rows, independent of image height. Bulk
            // conversion avoids a ByteBuffer lookup per component on Android.
            val stride=width*3
            val bytes=ByteArray(stride*8)
            val floats=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val samples=FloatArray(stride*2)
            fun read(count:Int,offset:Int){
                input.readFully(bytes,0,count*stride*4)
                floats.rewind()
                floats.get(samples,offset,count*stride)
            }
            var lastY=-1
            var bottom=0
            val row=FloatArray(outWidth*3)
            repeat(outHeight){y->
                job.ensureActive()
                val fy=((y+0.5)*height/outHeight-0.5).coerceIn(0.0,(height-1).toDouble())
                val y0=floor(fy).toInt()
                val y1=(y0+1).coerceAtMost(height-1)
                val ty=(fy-y0).toFloat()
                val top:Int
                if(y0==lastY){
                    top=bottom
                    if(y1!=y0){
                        bottom=stride-top
                        read(1,bottom)
                    }
                }else{
                    top=0
                    bottom=if(y0==y1)0 else stride
                    if(y0!=lastY+1)input.seek(y0.toLong()*width*12)
                    read(if(y0==y1)1 else 2,0)
                }
                lastY=y1
                repeat(outWidth){x->
                    val tx=weight[x]
                    val x0=left[x]
                    val x1=right[x]
                    repeat(3){c->
                        val p=samples[top+x0+c]*(1-tx)+samples[top+x1+c]*tx
                        val q=samples[bottom+x0+c]*(1-tx)+samples[bottom+x1+c]*tx
                        val v=p*(1-ty)+q*ty
                        require(v.isFinite())
                        row[x*3+c]=v
                    }
                }
                consumer(y,row)
            }
        }
    }
}
