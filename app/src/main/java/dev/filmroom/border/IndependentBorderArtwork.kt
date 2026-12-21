package dev.filmroom.border

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import org.json.JSONObject
import kotlin.math.floor

/** Decoded, read-only display artwork. The normal BorderCompositor still owns colour
 * conversion, downsampling and floating-point output (including HDR). */
internal object IndependentBorderArtwork {
    private const val ROOT = "independent-border/v1/"
    private val namePattern=Regex("[a-zA-Z0-9%, _.\\/-]+")
    private data class Entry(val selection:IndependentBorderSelection.Template,val artwork:BorderRaster)
    @Volatile private var cached:Entry?=null
    fun clearCache(){ cached=null }

    fun verify(s:BorderSnapshot) {
        val selected=checkNotNull(s.independentSelection)
        check(s==BorderSnapshot.independent(selected,s.sourceWidth,s.sourceHeight,s.canonicalWidth,s.canonicalHeight,s.composition))
    }

    fun load(s:BorderSnapshot, assets: AssetManager, checkActive:()->Unit): BorderRaster {
        verify(s)
        val selected=checkNotNull(s.independentSelection)
        val cachedArt=cached?.takeIf{it.selection==selected}?.artwork
        if(cachedArt!=null){checkActive();return cachedArt}
        val fileStem=selected.style.assetKey
        val longStrip=selected.style.isMedium && selected.mediumFormat!=MediumFormat.MF67
        val expectedWidth=if(longStrip)8200 else if(selected.style.isMedium)720 else 1520
        val expectedHeight=if(selected.style.isMedium)50 else 1400
        val path="$fileStem-"+if(longStrip)"continuous.png" else "default.png"
        val edits=selected.frame!=null || selected.modelMark!=null || selected.shortMark!=null
        checkActive()
        val art=decode(path,assets,expectedWidth,expectedHeight)
        try {
            val a = if(!edits) pixels(art) else {
                require(!longStrip)
                val dst=art.copy(Bitmap.Config.ARGB_8888,true)
                try {
                    drawEdits(selected,dst,assets,checkActive)
                    pixels(dst)
                } finally { dst.recycle() }
            }
            checkActive()
            return Raster(s.assetVersion,expectedWidth,expectedHeight,a).also{cached=Entry(selected,it)}
        } finally { art.recycle() }
    }

    private fun safe(relative:String):String {
        require(relative.matches(namePattern) && relative.split('/').all{it.isNotEmpty() && it!="." && it!=".."})
        return ROOT+relative
    }

    private fun decode(path:String,assets:AssetManager,w:Int,h:Int):Bitmap {
        val options=BitmapFactory.Options().apply { inScaled=false; inPreferredConfig=Bitmap.Config.ARGB_8888 }
        val decoded=assets.open(safe(path)).use { requireNotNull(BitmapFactory.decodeStream(it,null,options)) }
        if(decoded.width!=w || decoded.height!=h){decoded.recycle();error("Independent border artwork dimensions differ")}
        return decoded
    }

    private fun pixels(bitmap:Bitmap):IntArray=IntArray(bitmap.width*bitmap.height).also {
        bitmap.getPixels(it,0,bitmap.width,0,0,bitmap.width,bitmap.height)
    }

    private fun rect(array:org.json.JSONArray):Rect {
        require(array.length()==4)
        return Rect(array.getInt(0),array.getInt(1),array.getInt(2),array.getInt(3))
    }

    private fun drawEdits(selection:IndependentBorderSelection.Template,dst:Bitmap,assets:AssetManager,checkActive:()->Unit) {
        val root=assets.open(safe("manifest.json")).bufferedReader().use{JSONObject(it.readText())}
        val templates=root.getJSONArray("templates")
        val t=(0 until templates.length()).map{templates.getJSONObject(it)}
            .single{it.getString("key")==selection.style.assetKey}
        val slots=t.getJSONArray("slots")
        val base=decode(selection.style.assetKey+"-base.png",assets,dst.width,dst.height)
        val canvas=Canvas(dst)
        val brush=Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply{
            xfermode=PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }
        try {
            for(i in 0 until slots.length()){
                checkActive()
                val mark=slots.getJSONObject(i)
                val role=mark.getString("role")
                val string=when(role){
                    "model"->selection.modelMark
                    "short"->selection.shortMark
                    "n","a"->selection.frame?.let{
                        val n=it+mark.getInt("frameNumberOffset")
                        if(n !in 1..99)"" else n.toString()+if(role=="a")"A" else ""
                    }
                    else->error("Unsupported imprint slot")
                } ?: continue
                val replaced=rect(mark.getJSONArray("sourceBounds"))
                val edit=rect(mark.getJSONArray("editBounds"))
                val ink=rect(mark.getJSONArray("originalInkBounds"))
                require(!replaced.isEmpty && !edit.isEmpty && !ink.isEmpty &&
                    Rect(0,0,dst.width,dst.height).contains(replaced) && Rect(0,0,dst.width,dst.height).contains(edit))
                canvas.drawBitmap(base,replaced,replaced,null)
                if(string.isEmpty())continue
                val font=mark.getJSONObject("font")
                val builder=Typeface.Builder(assets,safe(font.getString("path")))
                val variation=font.optJSONArray("axes")
                if(variation!=null) {
                    val names=font.getJSONArray("axisTags")
                    require(variation.length()==names.length())
                    builder.setFontVariationSettings((0 until names.length()).joinToString(","){j->
                        "'${names.getString(j)}' ${variation.getDouble(j)}"
                    })
                }
                brush.typeface=checkNotNull(builder.build())
                brush.textScaleX=1f
                brush.textSize=128f
                val sample=Rect();brush.getTextBounds(string,0,string.length,sample)
                val color=mark.getJSONArray("inkSrgb8bit")
                brush.setARGB(255,color.getInt(0),color.getInt(1),color.getInt(2))
                // Use the measured default glyph bounding box. Date/EXIF doesn't use this font.
                val cap=Rect();brush.getTextBounds("H",0,1,cap)
                require(cap.height()>0)
                val flattened=font.optDouble("sameWidthVerticalScaleApprox",1.0).toFloat()
                val scale=minOf(ink.height()/(cap.height()*flattened),edit.width()/brush.measureText(string).coerceAtLeast(1f))
                val left=ink.left.toFloat().coerceIn(edit.left.toFloat(),
                    maxOf(edit.left.toFloat(),edit.right-brush.measureText(string)*scale))
                val baseline=minOf(ink.bottom,edit.bottom).toFloat()
                canvas.save()
                canvas.clipRect(edit)
                canvas.translate(left,baseline)
                canvas.scale(scale,scale*flattened)
                canvas.drawText(string,0f,0f,brush)
                canvas.restore()
            }
        } finally { base.recycle() }
    }

    private class Raster(override val version:String,val w:Int,val h:Int,val pixels:IntArray): BorderRaster {
        override val stock=BorderSnapshot.INDEPENDENT_STOCK
        override val railRatio=.20
        override val endRatio=.03
        override val residentBytes=pixels.size*4L
        override val featherTotalAt3072=0.0
        override fun validate(snapshot:BorderSnapshot) {
            verify(snapshot)
            require(snapshot.assetVersion==version)
        }
        private fun p(s:BorderSnapshot,x:Double,y:Double):Int {
            val d=checkNotNull(s.independentLayout)
            val xy=d.artworkPoint(floor(x).toInt().coerceIn(0,d.outputWidth-1),floor(y).toInt().coerceIn(0,d.outputHeight-1))
            val format=checkNotNull(s.independentSelection).mediumFormat
            if(format==null)return get(floor(xy.first).toInt(),floor(xy.second).toInt())
            val span=format.longitudinalMm+6
            val y0=xy.second
            if(y0>=2.5 && y0<58.5)return get(0,25)
            val x0=if(w==720)xy.first/span*w else (410.0+(if(s.independentSelection.style==IndependentBorderTemplate.REVERSE_PLATE_120)8.9 else 0.0)-span/2+xy.first)*10
            val ty=if(y0<2.5)floor(y0*10).toInt().coerceIn(0,24) else
                (25+floor((y0-58.5)*10).toInt()).coerceIn(25,49)
            return get(floor(x0).toInt(),ty)
        }
        private fun get(x:Int,y:Int)=pixels[y.coerceIn(0,h-1)*w+x.coerceIn(0,w-1)]
        private fun inside(s:BorderSnapshot,x:Double,y:Double)=
            x>=s.apertureLeft && x<s.apertureLeft+s.photoWidth && y>=s.apertureTop && y<s.apertureTop+s.photoHeight
        override fun photoCoverage(snapshot:BorderSnapshot,x:Double,y:Double):Double {
            if(!inside(snapshot,x,y))return 0.0
            if(checkNotNull(snapshot.independentSelection).style.isMedium)return 1.0
            return 1-(p(snapshot,x,y) ushr 24)/255.0
        }
        override fun holeCoverage(snapshot:BorderSnapshot,x:Double,y:Double):Double =
            if(checkNotNull(snapshot.independentSelection).style.isMedium || inside(snapshot,x,y))0.0 else 1-(p(snapshot,x,y) ushr 24)/255.0
        override fun sample(snapshot:BorderSnapshot,x:Double,y:Double,rgb:FloatArray) {
            val v=p(snapshot,x,y)
            val a=(v ushr 24)/255f
            val matte=if(checkNotNull(snapshot.independentSelection).whiteHoles)1f else 0f
            val inPhoto=inside(snapshot,x,y)
            for(c in 0..2){
                val ink=((v ushr ((2-c)*8)) and 255)/255f
                rgb[c]=if(inPhoto)ink else ink*a+matte*(1-a)
            }
        }
    }
}
