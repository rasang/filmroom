package dev.filmroom.border

import dev.filmroom.model.CompositionTransform
import kotlin.math.floor

/** Shared final-presentation pixel-center map and bilinear float math for border/plain crop. */
internal open class FinalImageSampling(
    private val sourceWidth:Int,private val sourceHeight:Int,outputWidth:Int,
    private val crop:CompositionTransform.Rect,
    private val apertureLeft:Double,private val apertureTop:Double,
    private val apertureWidth:Int,private val apertureHeight:Int,private val featherRadius:Double=0.0,
    private val repeatX:Double=0.0,private val repeatY:Double=0.0,private val allRows:Boolean=false,
    transform:CompositionTransform?=null,canonicalWidth:Int=sourceWidth,canonicalHeight:Int=sourceHeight,
) {
    val inputHeight get()=sourceHeight
    val inputWidth get()=sourceWidth
    val rotated=transform?.straightenDegrees?.let{it!=0.0} ?: false
    private val origin=transform?.sourcePoint(0.0,0.0,canonicalWidth,canonicalHeight) ?: (crop.left to crop.top)
    private val u=transform?.sourcePoint(1.0,0.0,canonicalWidth,canonicalHeight)?.let{it.first-origin.first to it.second-origin.second} ?: (crop.width to 0.0)
    private val v=transform?.sourcePoint(0.0,1.0,canonicalWidth,canonicalHeight)?.let{it.first-origin.first to it.second-origin.second} ?: (0.0 to crop.height)
    private val rotatedRow=if(rotated)FloatArray(outputWidth*3)else null
    val x0=IntArray(outputWidth)
    val fraction=DoubleArray(outputWidth)
    private fun snap(v:Double):Double {val n=kotlin.math.round(v);return if(kotlin.math.abs(v-n)<1e-9)n else v}
    private fun repeat(v:Double,pitch:Double,extent:Int):Double=if(pitch>0)v-kotlin.math.round((v-extent/2.0)/pitch)*pitch else v
    init {
        for(x in x0.indices){
            val value=snap(((crop.left+repeat(x+.5-apertureLeft,repeatX,apertureWidth)/apertureWidth*crop.width)*sourceWidth-.5).coerceIn(0.0,sourceWidth-1.0))
            x0[x]=floor(value).toInt();fraction[x]=value-x0[x]
        }
    }
    // A pixel-aligned crop has one contiguous span on every source row.
    // Detect exact map coordinates only, after the existing snap rule.
    private val alignedStart=if(!rotated && x0.isNotEmpty() && x0.indices.all {
        fraction[it]==0.0 && x0[it]==x0[0]+it
    })x0[0]*3 else -1

    // Scoped to the synchronous compose callback. Do not retain one band
    // across rows or round to float before a partially covered edge is blended.
    private var sampled: DoubleArray? = null
    private var sampleOffset = 0
    fun withSampledRow(values: DoubleArray, offset: Int, compose: () -> Unit) {
        check(!rotated && sampled == null)
        sampled = values
        sampleOffset = offset
        try { compose() } finally { sampled = null }
    }

    fun copyCropRow(first:FloatArray,second:FloatArray,fy:Double,out:FloatArray) {
        require(out.size==x0.size*3)
        sampled?.let { values ->
            for (i in out.indices) out[i] = values[sampleOffset + i].toFloat()
            return
        }
        rotatedRow?.let {it.copyInto(out);return}
        if(alignedStart>=0) {
            if(fy==0.0)first.copyInto(out,0,alignedStart,alignedStart+out.size)
            else {
                val top=1-fy
                for(c in out.indices) {
                    val index=alignedStart+c
                    out[c]=(first[index]*top+second[index]*fy).toFloat()
                }
            }
            return
        }
        for(x in x0.indices)for(c in 0..2)out[x*3+c]=sample(first,second,fy,x,c).toFloat()
    }
    data class Row(val first:Int,val second:Int,val fraction:Double)
    fun row(y:Int):Row {
        val value=snap(((crop.top+repeat(y+.5-apertureTop,repeatY,apertureHeight)/apertureHeight*crop.height)*sourceHeight-.5).coerceIn(0.0,sourceHeight-1.0))
        val first=floor(value).toInt()
        return Row(first,minOf(first+1,sourceHeight-1),value-first)
    }
    fun rowHasPhoto(y:Int):Boolean=allRows || minOf(y+.5-apertureTop,apertureTop+apertureHeight-y-.5)>=-featherRadius
    private fun rotatedX(fx:Double,fy:Double) = origin.first + fx*u.first + fy*v.first
    private fun rotatedY(fx:Double,fy:Double) = origin.second + fx*u.second + fy*v.second

    /** The same output-to-source transform for auxiliary images sampled on their own grid. */
    fun normalizedSourcePoint(x:Double,y:Double,destination:DoubleArray) {
        val fx=repeat(x-apertureLeft,repeatX,apertureWidth)/apertureWidth
        val fy=repeat(y-apertureTop,repeatY,apertureHeight)/apertureHeight
        val sx=if(rotated)rotatedX(fx,fy) else crop.left+fx*crop.width
        val sy=if(rotated)rotatedY(fx,fy) else crop.top+fy*crop.height
        destination[0]=sx.coerceIn(.5/sourceWidth,1.0-.5/sourceWidth)
        destination[1]=sy.coerceIn(.5/sourceHeight,1.0-.5/sourceHeight)
    }
    fun prepareRotatedRow(y:Int,source:FinalImageTileCache) {
        val row=rotatedRow ?: return
        val fy=repeat(y+.5-apertureTop,repeatY,apertureHeight)/apertureHeight
        for(x in x0.indices){
            val fx=repeat(x+.5-apertureLeft,repeatX,apertureWidth)/apertureWidth
            val sx=(rotatedX(fx,fy)*sourceWidth-.5).coerceIn(0.0,sourceWidth-1.0)
            val sy=(rotatedY(fx,fy)*sourceHeight-.5).coerceIn(0.0,sourceHeight-1.0)
            source.sample(sx,sy,row,x*3)
        }
    }
    fun sample(first:FloatArray,second:FloatArray,fy:Double,x:Int,channel:Int):Double {
        sampled?.let { return it[sampleOffset + x * 3 + channel] }
        rotatedRow?.let{return it[x*3+channel].toDouble()}
        val sx=x0[x];val next=minOf(sx+1,sourceWidth-1);val fx=fraction[x]
        val upper=if(fx==0.0)first[sx*3+channel].toDouble()else first[sx*3+channel]*(1-fx)+first[next*3+channel]*fx
        if(fy==0.0)return upper
        val lower=if(fx==0.0)second[sx*3+channel].toDouble()else second[sx*3+channel]*(1-fx)+second[next*3+channel]*fx
        return upper*(1-fy)+lower*fy
    }
}
internal class BorderSampling(val s:BorderSnapshot):FinalImageSampling(s.sourceWidth,s.sourceHeight,s.outputWidth,s.sourceRect,
    s.apertureLeft,s.apertureTop,s.photoWidth,s.photoHeight,s.featherRadius,
    if(s.portrait)(s.layout?.pitch ?: 0.0)*s.pixelsPerMm else 0.0,
    if(!s.portrait)(s.layout?.pitch ?: 0.0)*s.pixelsPerMm else 0.0,s.geometryVersion==4,
    s.composition.takeIf{s.geometryVersion>=2},s.canonicalWidth,s.canonicalHeight)
