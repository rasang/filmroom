package dev.filmroom

import android.content.Context
import dev.filmroom.engine.FilmEngine
import dev.filmroom.io.PhotoRepository
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import dev.filmroom.roi.TileQuality
import dev.filmroom.roi.PixelRect
import dev.filmroom.roi.intersects
import dev.filmroom.ui.PhotoView
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.*

/** Only retain packed samples, never a bitmap owned by the display. The
 * report stores aggregate differences only. Positions include both edges
 * next to tile seams as well as interior pixels. */
internal class PreviewPixels private constructor(private val width:Int,private val height:Int) {
    private val samples=sortedMapOf<Long,Int>()
    val count get()=samples.size
    companion object {
        internal fun sampleAxis(start:Int,size:Int):IntArray {
            require(size>0)
            val count=minOf(65,size)
            return IntArray(count){start+(size-1)*it/maxOf(1,count-1)}
        }
        fun capture(view:PhotoView,source:PhotoSource,compareLayouts:Boolean=false):PreviewPixels {
            val result=PreviewPixels(source.originalWidth,source.originalHeight)
            // Cold A/B can use different lattice phases. Require identical
            // absolute coordinates and complete, disjoint visible coverage.
            // Independent export still samples every real tile seam below.
            val visible=if(compareLayouts)checkNotNull(view.viewport.visibleRect(checkNotNull(view.detailKey))) else null
            val xs=visible?.let{sampleAxis(it.left,it.width)}
            val ys=visible?.let{sampleAxis(it.top,it.height)}
            val seen=mutableListOf<PixelRect>()
            var covered=0L
            view.forEachTestTile { tile->
                check(tile.quality==TileQuality.Exact && tile.key.virtualFullWidth==result.width &&
                    tile.key.virtualFullHeight==result.height && !tile.bitmap.isRecycled)
                val r=tile.coreRect
                val s=tile.sampleRect
                check(r.left>=0 && r.top>=0 && r.right<=result.width && r.bottom<=result.height)
                fun sample(x:Int,y:Int) {
                    val color=tile.bitmap.getPixel(x-s.left,y-s.top)
                    check(color ushr 24==255)
                    result.samples[y.toLong()*result.width+x]=color
                }
                if(visible!=null) {
                    check(r.intersects(visible) && seen.none{it.intersects(r)})
                    seen+=r
                    covered+=(minOf(r.right,visible.right)-maxOf(r.left,visible.left)).toLong()*
                        (minOf(r.bottom,visible.bottom)-maxOf(r.top,visible.top))
                    for(y in checkNotNull(ys))if(y in r.top until r.bottom)
                        for(x in checkNotNull(xs))if(x in r.left until r.right)sample(x,y)
                } else {
                    for(j in 0..8)for(i in 0..8)sample(r.left+(r.width-1)*i/8,r.top+(r.height-1)*j/8)
                }
            }
            if(visible!=null) {
                check(covered==visible.width.toLong()*visible.height)
                check(result.count==checkNotNull(xs).size*checkNotNull(ys).size)
            }
            check(result.count>0)
            return result
        }
    }
    /** Coverage changes cannot silently pass as identical samples. */
    fun compare(other:PreviewPixels):Int? {
        if(width!=other.width || height!=other.height || samples.keys!=other.samples.keys || count==0)return null
        return samples.maxOf{(at,pixel)->TrialStats.delta(pixel,other.samples.getValue(at))}
    }

    suspend fun againstExport(context:Context,source:PhotoSource,parameters:EditorState,engine:FilmEngine):String =
        withContext(Dispatchers.IO) {
            val lease=source.retainDetailSource()
            val own=File(context.cacheDir,"preview-bench-"+UUID.randomUUID()+".rgb")
            var output:File?=null
            try {
                check(!parameters.autoExposure && parameters.outputColorSpace=="sRGB" && count>0)
                val input=source.linearFile ?: own.also{PhotoRepository(context).spoolOriginal(source,it)}
                ensureActive()
                // A new engine, no viewport, no checkpoint, no export history.
                val exported=engine.exportSpool(input,width,height,parameters,checkpointed=false,progressOnMain=false)
                output=exported
                check(exported.length()==width.toLong()*height*12)
                val bytes=ByteArray(12)
                val rgb=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                var max=0
                var outside=0
                var sum=0L
                RandomAccessFile(exported,"r").use { file->
                    samples.forEach { (index,pixel)->
                        ensureActive()
                        file.seek(index*12)
                        file.readFully(bytes)
                        val reference=(TrialStats.srgb(rgb.getFloat(0)) shl 16) or
                            (TrialStats.srgb(rgb.getFloat(4)) shl 8) or TrialStats.srgb(rgb.getFloat(8))
                        val d=TrialStats.delta(pixel,reference)
                        if(d>1)outside++
                        max=maxOf(max,d)
                        sum+=d
                    }
                }
                "manualAE exportSpool=linear_sRGB samples=$count maxLevel=$max meanMaxLevel=${sum.toDouble()/count} outside1=$outside"
            } finally {
                output?.delete()
                own.delete()
                lease.close()
            }
        }
}
