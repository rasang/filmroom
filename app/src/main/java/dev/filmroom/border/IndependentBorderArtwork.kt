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
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.floor

/** Decoded, read-only display artwork. The normal BorderCompositor still owns colour
 * conversion, downsampling and floating-point output (including HDR). */
internal object IndependentBorderArtwork {
    private const val ROOT = "independent-border/v1/"
    private val namePattern=Regex("[a-zA-Z0-9%, _.\\/-]+")
    // The same material can be reused across crops. Output-sized glyphs must
    // never cross between the editor, a queued thumbnail and the full export.
    private data class Key(val selection: IndependentBorderSelection.Template, val pixelsPerMm: Double?)
    private fun key(s: BorderSnapshot): Key {
        val t = checkNotNull(s.independentSelection)
        return Key(t, if (t.usesOutputInk) s.pixelsPerMm else null)
    }
    @Volatile private var cached: Raster? = null
    fun clearCache(){ cached=null }

    fun verify(s:BorderSnapshot) {
        val selected=checkNotNull(s.independentSelection)
        check(s==BorderSnapshot.independent(selected,s.sourceWidth,s.sourceHeight,s.canonicalWidth,s.canonicalHeight,
            s.composition,s.independentMonochrome,s.independentNegativeBase))
    }

    fun load(s:BorderSnapshot, assets: AssetManager, checkActive:()->Unit): BorderRaster {
        verify(s)
        val key = key(s)
        val selected = key.selection
        val cachedArt = cached?.takeIf { it.key == key }
        if(cachedArt!=null){checkActive();return cachedArt}
        val fileStem=selected.style.assetKey
        val medium=selected.mediumFormat
        val wideCrop=medium!=null && medium!=MediumFormat.MF67
        val crop=IndependentMediumRailPlan.crop(selected)
        val ink = if (selected.usesOutputInk)
            IndependentMediumInk(checkNotNull(s.independentLayout), checkNotNull(crop)) else null
        val edits=selected.hasInkOverrides || selected.usesSquareRail || crop!=null
        // Older frozen snapshots keep their original crop and sampling rules.
        val continuous=wideCrop && !edits
        val adaptive=crop==null && wideCrop && edits
        val sourceWidth=if(continuous) IndependentMediumRailPlan.CONTINUOUS_WIDTH
            else if(medium!=null) IndependentMediumRailPlan.WINDOW_WIDTH else 1520
        val height=if(medium!=null) IndependentMediumRailPlan.HEIGHT else 1400
        val width=crop?.width ?: if(adaptive) IndependentMediumRailPlan.cropWidth(checkNotNull(medium).longitudinalMm) else sourceWidth
        val path="$fileStem-"+if(continuous)"continuous.png" else "default.png"
        checkActive()
        val art=decode(path,assets,sourceWidth,height)
        try {
            if (selected.format135 != Format135.STANDARD) {
                val rails = strip135(selected, art, assets, checkActive)
                checkActive()
                return Raster(key, selected.format135.widthPx, 2 * IndependentFull135.RAIL, rails)
                    .also { cached = it }
            }
            val a = if(crop!=null) {
                stripPixels(selected,crop,art,assets,checkActive,ink)
            } else if(!edits) pixels(art) else {
                val dst=art.copy(Bitmap.Config.ARGB_8888,true)
                try {
                    val slots=slotsFor(selected,assets)
                    drawEdits(selected,dst,slots,assets,checkActive)
                    if(adaptive) {
                        val fitted=fitMediumWindow(selected.style,dst,slots,width,checkActive)
                        try { pixels(fitted) } finally { fitted.recycle() }
                    } else pixels(dst)
                } finally { dst.recycle() }
            }
            checkActive()
            return Raster(key,width,height,a,ink).also{cached=it}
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

    /** Cut the two printed rails on whole perforation pitches. Keep the model and
     * frame number in view independently. A panorama spans two consecutive frames.
     * Only retain the rails, not the large empty centre of a 14-perforation atlas. */
    private fun strip135(
        selection: IndependentBorderSelection.Template, original: Bitmap,
        assets: AssetManager, checkActive: () -> Unit,
    ): IntArray {
        val half = selection.format135 == Format135.HALF
        val width = selection.format135.widthPx
        val rail = IndependentFull135.RAIL
        val style = selection.style
        val upper = when (style) {
            IndependentBorderTemplate.SOLID_SQUARES_135, IndependentBorderTemplate.REVERSE_PLATE_135 ->
                if (half) 760 else 380
            else -> if (half) 380 else 190
        }
        val lower = when {
            half && style == IndependentBorderTemplate.COLOR_LINES_135 -> 380
            !half && style == IndependentBorderTemplate.SOLID_SQUARES_135 -> 190
            else -> 0
        }
        val result = IntArray(2 * rail * width)
        val slots = slotsFor(selection, assets)
        val tile = original.copy(Bitmap.Config.ARGB_8888, true)
        try {
            for (i in 0 until if (half) 1 else 2) {
                checkActive()
                if (i != 0) Canvas(tile).drawBitmap(original, 0f, 0f, null)
                drawEdits(selection, tile, slots, assets, checkActive, frame = selection.displayedFrame + i)
                fun copy(start: Int, y: Int, destY: Int) {
                    val from = if (i == 0) start else 0
                    val to = if (i == 0) 0 else tile.width - start
                    tile.getPixels(result, destY * width + to, width, from, y,
                        minOf(tile.width - from, width - to), rail)
                }
                copy(upper, 0, 0)
                copy(lower, tile.height - rail, rail)
            }
        } finally { tile.recycle() }
        return result
    }

    /** Use the same continuous strip at every 120 size. Replace each complete print group
     * one-to-one, including its background, so no example glyphs show through. */
    private fun stripPixels(
        selection: IndependentBorderSelection.Template, plan: IndependentMediumRailPlan.Crop,
        original: Bitmap, assets: AssetManager, checkActive: () -> Unit,
        ink: IndependentMediumInk?,
    ): IntArray {
        val stem = selection.style.assetKey
        val height = IndependentMediumRailPlan.HEIGHT
        val half = IndependentMediumRailPlan.HALF_HEIGHT
        val width = plan.width
        val result = IntArray(width * height)
        val strip = decode("$stem-continuous.png", assets, IndependentMediumRailPlan.CONTINUOUS_WIDTH, height)
        try {
            strip.getPixels(result, 0, width, plan.left, 0, width, height)
        } finally { strip.recycle() }

        // Each repeat is taken from the first occurrence of each role. The
        // second occurrence, when present in the 6×7 window, is outside the copy.
        val slots = slotsFor(selection, assets)
        val first = JSONArray((0 until slots.length()).map { slots.getJSONObject(it) }.distinctBy { it.getString("role") })
        val base = decode("$stem-base.png", assets, original.width, height)
        try {
            val tile = original.copy(Bitmap.Config.ARGB_8888,true)
            try {
                val canvas = Canvas(tile)
                for (index in 0 until plan.repeats) {
                    checkActive()
                    if (index > 0) canvas.drawBitmap(original,0f,0f,null)
                    drawEdits(selection,tile,first,assets,checkActive,clean=base,frame=selection.displayedFrame+index,
                        outputInk=ink,repeatIndex=index)
                    fun copy(run: IndependentMediumRailPlan.Repeat, top: Int) {
                        val offset = (run.offsets.getOrNull(index) ?: return) - plan.left
                        val span = run.source
                        if (span.start + offset >= width) return
                        tile.getPixels(result, top*width+span.start+offset, width, span.start, top, span.width, half)
                    }
                    copy(plan.strip.upper,0)
                    plan.strip.lower?.let { copy(it,half) }
                }
            } finally { tile.recycle() }
        } finally { base.recycle() }
        return result
    }

    private fun rect(array:org.json.JSONArray):Rect {
        require(array.length()==4)
        return Rect(array.getInt(0),array.getInt(1),array.getInt(2),array.getInt(3))
    }

    private fun slotsFor(selection: IndependentBorderSelection.Template, assets: AssetManager): JSONArray {
        val root=assets.open(safe("manifest.json")).bufferedReader().use{JSONObject(it.readText())}
        val templates=root.getJSONArray("templates")
        return (0 until templates.length()).map{templates.getJSONObject(it)}
            .single{it.getString("key")==selection.style.assetKey}.getJSONArray("slots")
    }

    /**
     * Fit only unprinted gaps. Copy the measured slots (including ink, clean panel,
     * and slot padding) one-to-one. Never paste new glyphs over the continuous print.
     */
    private fun fitMediumWindow(
        style: IndependentBorderTemplate, edited: Bitmap, slots: JSONArray,
        width: Int, checkActive: () -> Unit,
    ): Bitmap {
        val half=IndependentMediumRailPlan.HALF_HEIGHT
        val height=IndependentMediumRailPlan.HEIGHT
        require(edited.width==IndependentMediumRailPlan.WINDOW_WIDTH && edited.height==height)
        val output=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        try {
            val canvas=Canvas(output)
            val filter=Paint(Paint.FILTER_BITMAP_FLAG)
            val source=Rect()
            val target=Rect()
            for(top in listOf(0,half)) {
                val bottom=top+half
                val spans=(0 until slots.length()).map{rect(slots.getJSONObject(it).getJSONArray("editBounds"))}
                    .filter{it.top in top until bottom}.map{
                        require(it.bottom<=bottom)
                        IndependentMediumRailPlan.Span(it.left,it.right)
                    }
                if(top==half)check(spans.sortedBy{it.start}==IndependentMediumRailPlan.lowerSlots(style))
                for(piece in IndependentMediumRailPlan.plan(width,spans)){
                    checkActive()
                    source.set(piece.source.start,top,piece.source.end,bottom)
                    target.set(piece.left,top,piece.right,bottom)
                    canvas.drawBitmap(edited,source,target,if(piece.fixed)null else filter)
                }
            }
            return output
        } catch(error: Throwable){
            output.recycle()
            throw error
        }
    }

    /** A small crop of the two source layers. Editing the frame number repeatedly
     * should neither decode a full atlas each time nor replace the export cache. */
    class Detail(private val style: IndependentBorderTemplate, private val assets: AssetManager, val bounds: Rect) {
        val width = if (style.isMedium) IndependentMediumRailPlan.WINDOW_WIDTH else IndependentFull135.WIDTH
        val height = if (style.isMedium) IndependentMediumRailPlan.HEIGHT else IndependentFull135.HEIGHT
        private fun crop(suffix: String): Bitmap {
            val atlas = decode("${style.assetKey}-$suffix.png", assets, width, height)
            return try {
                Bitmap.createBitmap(atlas, bounds.left, bounds.top, bounds.width(), bounds.height())
            } finally { if (bounds.width() != width || bounds.height() != height) atlas.recycle() }
        }
        private val original = crop("default")
        val base by lazy { crop("base") }
        fun render(selection: IndependentBorderSelection.Template): Bitmap {
            require(selection.style == style)
            val dst = original.copy(Bitmap.Config.ARGB_8888, true)
            if (selection.hasInkOverrides || selection.usesSquareRail) drawEdits(selection, dst, slotsFor(selection, assets), assets, {}, this)
            return dst
        }
    }

    /**
     * Measured, unprinted patches on the same 135 rail or 120 plate. The removal
     * layers still have outlines of the sample stock. Two templates also have
     * a second code outside the editable slot, so clear both as one inscription.
     */
    private fun modelBackground(style: IndependentBorderTemplate, edit: Rect, replaced: Rect): Rect? {
        fun band(left: Int, right: Int) = Rect(left, replaced.top, right, replaced.bottom)
        return when (style) {
            IndependentBorderTemplate.BARCODE_135 -> band(1168, 1450)
            IndependentBorderTemplate.COLOR_LINES_135 -> {
                edit.set(100, 15, 1420, 79) // CA-6 and S-200, between frame numbers
                replaced.set(edit)
                band(600, 920)
            }
            IndependentBorderTemplate.SOLID_SQUARES_135 -> band(500, 720)
            IndependentBorderTemplate.SIMPLE_135 -> {
                edit.left = 230
                edit.right = 1166
                band(992, 1380)
            }
            IndependentBorderTemplate.OUTLINE_ARROW_135 -> {
                edit.left = 260
                edit.right = 1184
                replaced.set(486, 14, 960, 78) // include the glow around the old lettering
                band(982, 1360)
            }
            IndependentBorderTemplate.REVERSE_PLATE_135 -> Rect(edit.left, 7, edit.right, 11)
            IndependentBorderTemplate.REVERSE_PLATE_120 -> {
                edit.right = edit.left + 161 // include 6033 on both plates
                replaced.set(edit)
                band(edit.left + 109, edit.left + 112)
            }
            else -> null
        }
    }

    private fun drawEdits(
        selection: IndependentBorderSelection.Template, dst: Bitmap, slots: JSONArray,
        assets: AssetManager, checkActive: () -> Unit, detail: Detail? = null,
        clean: Bitmap? = detail?.base, frame: Int? = selection.frame,
        outputInk: IndependentMediumInk? = null, repeatIndex: Int = 0,
    ) {
        val base=clean ?: decode(selection.style.assetKey+"-base.png",assets,dst.width,dst.height)
        val canvas=Canvas(dst)
        val atlas = Rect(0,0,detail?.width ?: dst.width,detail?.height ?: dst.height)
        val region = detail?.bounds ?: atlas
        if (detail != null) canvas.translate(-region.left.toFloat(), -region.top.toFloat())
        // Some removal layers retain near-black silhouettes of the sample text.
        // Restore the unprinted emulsion on flat slots only, never the textured plate.
        val blank = if (selection.usesContinuous120) Paint().apply { color = base.getPixel(0,0) } else null
        val brush=Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply{
            if (outputInk == null) xfermode=PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        }
        try {
            if (selection.usesSquareRail) {
                fun font(role: String): Typeface {
                    val slot = (0 until slots.length()).map { slots.getJSONObject(it) }.first { it.getString("role") == role }
                    return checkNotNull(Typeface.Builder(assets, safe(slot.getJSONObject("font").getString("path"))).build())
                }
                checkActive()
                IndependentSquare135.draw(canvas, base, region, selection, frame ?: selection.displayedFrame,
                    font("n"), font("model"))
                return
            }
            for(i in 0 until slots.length()){
                checkActive()
                val mark=slots.getJSONObject(i)
                val role=mark.getString("role")
                val string=when(role){
                    "model"->selection.modelMark
                    // A previous recipe may still contain a short field. Preserve
                    // it for round trips without drawing it alongside a model.
                    "short"->if (selection.usesModelOnlyArtwork && selection.modelMark != null) "" else selection.shortMark
                    "n","a"->frame?.let{
                        val n=it+mark.getInt("frameNumberOffset")
                        if(n !in 1..99)"" else n.toString()+if(role=="a")"A" else ""
                    }
                    else->error("Unsupported imprint slot")
                } ?: continue
                val replaced=rect(mark.getJSONArray("sourceBounds"))
                val edit=rect(mark.getJSONArray("editBounds"))
                val ink=rect(mark.getJSONArray("originalInkBounds"))
                val background = if (selection.usesModelOnlyArtwork && role == "model")
                    modelBackground(selection.style, edit, replaced) else null
                if (role == "model" && selection.format135 != Format135.STANDARD &&
                    selection.style != IndependentBorderTemplate.REVERSE_PLATE_135) {
                    // Keep long custom lettering fully inside both ends of the cut.
                    val inset = if (selection.format135 == Format135.HALF) 400 else 210
                    edit.left = maxOf(edit.left, inset)
                    edit.right = minOf(edit.right, atlas.width() - inset)
                }
                if (selection.usesContinuous120 && selection.style == IndependentBorderTemplate.SINGLE_RAIL_120 && role == "model")
                    edit.right += IndependentMediumRailPlan.SINGLE_RAIL_EXTRA
                require(!replaced.isEmpty && !edit.isEmpty && !ink.isEmpty &&
                    atlas.contains(replaced) && atlas.contains(edit))
                if (replaced.intersect(region)) {
                    val plate = selection.style == IndependentBorderTemplate.REVERSE_PLATE_120 && role == "model"
                    if (background != null && region.contains(background)) {
                        background.offset(-region.left, -region.top)
                        canvas.drawBitmap(base, background, replaced, null)
                    } else if (blank != null && !plate) canvas.drawRect(replaced,blank)
                    else {
                        val source = if (detail == null) replaced else Rect(replaced).apply { offset(-region.left, -region.top) }
                        canvas.drawBitmap(base,source,replaced,null)
                    }
                }
                if (!Rect.intersects(edit, region)) continue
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
                val color=mark.getJSONArray("inkSrgb8bit")
                brush.setARGB(255,color.getInt(0),color.getInt(1),color.getInt(2))
                // Use the measured default glyph bounding box. Date/EXIF doesn't use this font.
                val cap=Rect();brush.getTextBounds("H",0,1,cap)
                require(cap.height()>0)
                val flattened=font.optDouble("sameWidthVerticalScaleApprox",1.0).toFloat()
                val width = brush.measureText(string)
                val scale=minOf(ink.height()/(cap.height()*flattened),edit.width()/width.coerceAtLeast(1f))
                val left = if (background != null) edit.exactCenterX() - width * scale / 2
                    else ink.left.toFloat().coerceIn(edit.left.toFloat(), maxOf(edit.left.toFloat(),edit.right-width*scale))
                val baseline = if (background != null) ink.exactCenterY() + cap.height() * scale * flattened / 2
                    else minOf(ink.bottom, edit.bottom).toFloat()
                fun drawText(target: Canvas) {
                    target.save()
                    target.clipRect(edit)
                    target.translate(left, baseline)
                    target.scale(scale, scale * flattened)
                    target.drawText(string, 0f, 0f, brush)
                    target.restore()
                }
                if (outputInk == null) drawText(canvas)
                else outputInk.draw(repeatIndex, edit, brush.color, ::drawText)
            }
        } finally { if (clean == null) base.recycle() }
    }

    private class Raster(val key: Key, val w:Int, val h:Int, val pixels:IntArray,
                         val ink: IndependentMediumInk? = null): BorderRaster {
        override val version = BorderSnapshot.independentAssetVersion(key.selection)
        override val stock=BorderSnapshot.INDEPENDENT_STOCK
        override val railRatio=.20
        override val endRatio=.03
        override val residentBytes = pixels.size * 4L + (ink?.residentBytes ?: 0L)
        init { require(residentBytes in 1..BorderCompositor.MAX_ATLAS_BYTES) }
        override val featherTotalAt3072=0.0
        override fun validate(snapshot:BorderSnapshot) {
            verify(snapshot)
            require(snapshot.assetVersion==version && key == key(snapshot))
        }
        private fun p(s:BorderSnapshot,x:Double,y:Double):Int {
            val d=checkNotNull(s.independentLayout)
            val col = floor(x).toInt().coerceIn(0, d.outputWidth - 1)
            val row = floor(y).toInt().coerceIn(0, d.outputHeight - 1)
            val xy = d.artworkPoint(col, row)
            val format=checkNotNull(s.independentSelection).mediumFormat
            if(format==null)return when {
                d.full135 -> IndependentFull135.sample(s.independentSelection.style,xy,d.unitsPerPixel,w,::get)
                d.compact135 -> IndependentCompact135.sample(s.independentSelection.style,xy,::get)
                else -> get(floor(xy.first).toInt(),floor(xy.second).toInt())
            }
            val y0=xy.second
            if(y0>=2.5 && y0<58.5)return get(0,25)
            val x0=IndependentMediumRailPlan.sampleX(xy.first,format.longitudinalMm,w,
                s.independentSelection.style==IndependentBorderTemplate.REVERSE_PLATE_120)
            val ty=if(y0<2.5)floor(y0*10).toInt().coerceIn(0,24) else
                (25+floor((y0-58.5)*10).toInt()).coerceIn(25,49)
            val material = get(x0,ty)
            return ink?.sample(col, row, y0 >= 58.5, material) ?: material
        }
        private fun get(x:Int,y:Int):Int {
            if (h == 2 * IndependentFull135.RAIL) {
                val rail = IndependentFull135.RAIL
                val row = when {
                    y < rail -> y
                    y >= IndependentFull135.HEIGHT - rail -> y - IndependentFull135.HEIGHT + 2 * rail
                    else -> rail - 4 // unprinted material in the two end margins
                }
                return pixels[row * w + x]
            }
            return pixels[y.coerceIn(0,h-1)*w+x.coerceIn(0,w-1)]
        }
        private fun inside(s:BorderSnapshot,x:Double,y:Double)=
            x>=s.apertureLeft && x<s.apertureLeft+s.photoWidth && y>=s.apertureTop && y<s.apertureTop+s.photoHeight
        override fun photoCoverage(snapshot:BorderSnapshot,x:Double,y:Double):Double {
            if(!inside(snapshot,x,y))return 0.0
            if(checkNotNull(snapshot.independentSelection).let{it.style.isMedium || it.artworkVersion != 1})return 1.0
            return 1-(p(snapshot,x,y) ushr 24)/255.0
        }
        override fun holeCoverage(snapshot:BorderSnapshot,x:Double,y:Double):Double =
            if(checkNotNull(snapshot.independentSelection).style.isMedium || inside(snapshot,x,y))0.0 else 1-(p(snapshot,x,y) ushr 24)/255.0
        override fun sample(snapshot:BorderSnapshot,x:Double,y:Double,rgb:FloatArray) {
            // Convert the finished artwork, including output-resolution 120 ink,
            // before applying the user's matte to the perforations.
            val art=p(snapshot,x,y)
            val v=snapshot.negativeMaterial?.argb(art) ?: art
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
