package dev.filmroom.imprint

import dev.filmroom.border.*
import dev.filmroom.io.OutputColorSpace
import dev.filmroom.io.PhotoMetadata
import kotlin.math.*

/** One frozen final-presentation plan for preview, exported scanlines and queued thumbnails. */
class ImprintPlan private constructor(
    val width:Int,val height:Int,val stamps:List<Stamp>,
    private val standardizeMedium:Boolean=false,
    val omittedFieldCount:Int=0,
) {
    data class Stamp(val raster:ImprintRaster,val left:Int,val top:Int) {
        val right get()=left+raster.width
        val bottom get()=top+raster.height
    }
    val residentBytes get()=stamps.sumOf{it.raster.residentBytes}
    val isEmpty get()=stamps.isEmpty()
    fun frameRaster(snapshot:BorderSnapshot,raster:BorderRaster):BorderRaster =
        if(standardizeMedium)MediumImprintMarks.wrap(snapshot,raster) else raster
    fun blendRow(y:Int,row:FloatArray,color:OutputColorSpace) {
        require(row.size==width*3)
        for(s in stamps)if(y>=s.top && y<s.bottom)s.raster.blendRow(y-s.top,row,s.left,color)
    }
    companion object {
        const val MAX_WORKING_BYTES=32L*1024*1024
        // Film-edge capture data has its own appearance; the date controls never modify it.
        private const val CAPTURE_DATA_GLOW=1.0
        fun exposureSupported(border:BorderSnapshot?)=border!=null &&
            (border.geometryVersion in 2..3 || (border.geometryVersion==4 && border.stock=="kodak_doublex") ||
             (border.geometryVersion==5 && MediumImprintMarks.layout(border)!=null) ||
             (border.independentSelection?.let{!it.style.isMedium || independentLowerRail(border)!=null}==true))
        fun edgeDateSupported(border: BorderSnapshot?) = border != null &&
            (if (border.geometryVersion == 5) MediumImprintMarks.layout(border) != null else independentLowerRail(border) != null)
        private fun independentLowerRail(s:BorderSnapshot):MediumImprintMarks.Layout? {
            val x=s.independentSelection ?: return null
            val format=x.mediumFormat ?: return null
            IndependentMediumRailPlan.crop(x)?.let {
                return MediumImprintMarks.Layout(s.assetVersion,IndependentMediumRailPlan.spanMm(format.longitudinalMm),
                    it.left,it.width,10,it.clearStartMm,it.clearEndMm,emptyList(),true)
            }
            // A pre-upgrade frozen long crop still uses its historical artwork and date placement.
            if(format!=MediumFormat.MF67 && !x.hasInkOverrides)return null
            // Use a measured blank interval in each actual reviewed crop. No relocation
            // of factory marks on the independent artwork, including custom mark bounds.
            val (l,r)=when(x.style){
                IndependentBorderTemplate.SPLIT_MARKS_120->41.2 to 72.0
                IndependentBorderTemplate.SINGLE_RAIL_120->3.0 to 73.0
                IndependentBorderTemplate.DOUBLE_RAIL_120->30.6 to 60.1
                IndependentBorderTemplate.REVERSE_PLATE_120->38.6 to 73.0
                else->return null
            }
            val mappedL = IndependentMediumRailPlan.mapReviewedLowerRailMm(x, l)
            val mappedR = IndependentMediumRailPlan.mapReviewedLowerRailMm(x, r)
            if (mappedL >= mappedR) return null
            return MediumImprintMarks.Layout(s.assetVersion,format.longitudinalMm+6.0,0,720,10,mappedL,mappedR,emptyList(),true)
        }
        private fun independent135Gap(s: BorderSnapshot?):Double? = when(s?.independentSelection?.style){
            IndependentBorderTemplate.COLOR_LINES_135->757/40.0
            IndependentBorderTemplate.SIMPLE_135->745/40.0
            IndependentBorderTemplate.BARCODE_135,IndependentBorderTemplate.SOLID_SQUARES_135,
            IndependentBorderTemplate.OUTLINE_ARROW_135,IndependentBorderTemplate.REVERSE_PLATE_135->19.0
            else->null
        }
        private fun advance(text:String,style:String)=text.sumOf{ImprintGlyphs.glyph(it,style).advance}
        private fun dimensions(text:String,style:String,h:Double,
                               maxPadX:Int = Int.MAX_VALUE,maxPadY:Int = Int.MAX_VALUE):Pair<Int,Int> {
            val p=ImprintRaster.paddingFor(h)
            return (ceil(advance(text,style)*h).toInt().coerceAtLeast(1)+2*min(p,maxPadX)) to
                (ceil(h).toInt()+2*min(p,maxPadY))
        }
        private fun fit(text:String,style:String,requested:Double,maxWidth:Double,maxHeight:Double,glow:Double,tone:ImprintTone,availableBytes:Long,rotated:Boolean):ImprintRaster? {
            var h=requested.coerceIn(1.0,512.0)
            repeat(64) {
                val (w,hh)=dimensions(text,style,h)
                if(w<=maxWidth && hh<=maxHeight && w.toLong()*hh*3<=ImprintRaster.MAX_MASK_BYTES && w.toLong()*hh*3*(if(rotated)2 else 1)<=availableBytes)
                    return ImprintRaster.create(text,style,h,glow,tone)
                if(h==1.0)return null
                h=(h*.90).coerceAtLeast(1.0)
            }
            return null
        }
        fun create(settings:ImprintSettings,metadata:PhotoMetadata,width:Int,height:Int,border:BorderSnapshot?=null,
                   monochromeFilm:Boolean=border?.monochrome == true):ImprintPlan {
            require(width in 1..30000 && height in 1..30000)
            require(border==null || (width==border.outputWidth && height==border.outputHeight))
            if(!settings.enabled)return ImprintPlan(width,height,emptyList())
            val content=ImprintContent.from(metadata,settings);val stamps=mutableListOf<Stamp>();var omitted=0
            val tone=if(!monochromeFilm && border?.appearance?.material==FrameAppearanceContext.Material.NEGATIVE_TRANSMISSION)
                ImprintTone.DARK else ImprintTone.forFilm(monochromeFilm)
            // A date placed on the photograph retains its chosen appearance.
            val edgeTone = when {
                border?.independentNegativeBase == null -> tone
                monochromeFilm -> ImprintTone.DARK_MONOCHROME
                else -> ImprintTone.DARK
            }
            val legacyMedium=border?.takeIf{it.geometryVersion==5}?.let{MediumImprintMarks.layout(it)}
            val medium=legacyMedium ?: border?.let{independentLowerRail(it)}
            val frame120=border?.mediumLayout
            val format135 = border?.independentSelection?.takeIf { border.independentLayout?.full135 == true }?.format135
            val templateGap=if(format135!=null) format135.widthMm / 2
                else independent135Gap(border)
            val reviewed135=border?.let{Reviewed135ImprintGeometry.layout(it)}
            val bw=border?.takeIf{it.geometryVersion==4}?.layout
            val unit=if(bw!=null)40.0 else 1.0
            val ppm=border?.pixelsPerMm ?: 1.0
            val rotated=border?.mediumLayout?.rotated ?: border?.independentLayout?.rotated ?: (border?.portrait ?: false)
            val compact135=border?.independentLayout?.compact135==true
            val nativeWidth=when {medium!=null->medium.widthMm;frame120!=null->frame120.format.longitudinalMm+6.0;bw!=null->bw.width;border!=null->38.0;else->width.toDouble()}
            val nativeHeight=when {frame120!=null->61.0;bw!=null->bw.height;compact135->IndependentCompact135.HEIGHT_MM;border!=null->35.0;else->height.toDouble()}
            fun add(r:ImprintRaster,bodyX:Double,bodyY:Double,reviewedGapCenter:Double?=null,lowerRailRows:Int?=null):Boolean {
                val left=(bodyX*ppm-r.coreLeft).roundToInt();val top=(bodyY*ppm-r.coreTop).roundToInt()
                val stamp=if(rotated){val rr=r.rotatedClockwise();Stamp(rr,((border?.frameOriginX ?: 0.0)+nativeHeight*ppm-top-r.height).roundToInt(),((border?.frameOriginY ?: 0.0)+left).roundToInt())}
                    else Stamp(r,((border?.frameOriginX ?: 0.0)+left).roundToInt(),((border?.frameOriginY ?: 0.0)+top).roundToInt())
                // A new phase may land between output pixels. Round its absolute
                // gap-axis position once, not local then absolute. Legacy snapshots
                // retain the historical two-step arithmetic on both axes.
                val aligned=if(lowerRailRows!=null) {
                    // The aperture and the strip origin round independently. Keep even
                    // the last row of glow off the photo after that final rounding.
                    if(r.height>lowerRailRows)return false
                    if(rotated)stamp.copy(left=stamp.left.coerceIn(0,lowerRailRows-r.height))
                    else stamp.copy(top=stamp.top.coerceIn(height-lowerRailRows,height-r.height))
                } else if(reviewedGapCenter==null)stamp else {
                    val origin=if(rotated)border?.frameOriginY ?: 0.0 else border?.frameOriginX ?: 0.0
                    val coordinate=(origin+reviewedGapCenter*ppm-r.coreWidth/2.0-r.coreLeft).roundToInt()
                    if(rotated)stamp.copy(top=coordinate)else stamp.copy(left=coordinate)
                }
                if(aligned.left<0 || aligned.top<0 || aligned.right>width || aligned.bottom>height)return false
                if(stamps.sumOf{it.raster.residentBytes}+stamp.raster.residentBytes>MAX_WORKING_BYTES)return false
                stamps+=aligned;return true
            }
            if(settings.datePlacement=="photo" || medium==null)content.date?.let { text ->
                val ax=when {frame120!=null->3.0;bw!=null->bw.left;compact135->0.0;format135!=null->format135.endMm;border!=null->1.0;else->0.0}
                val ay=when {frame120!=null->2.5;bw!=null->bw.top;compact135->IndependentCompact135.RAIL_MM;border!=null->5.5;else->0.0}
                val aw=when {frame120!=null->frame120.format.longitudinalMm;bw!=null->bw.apertureWidth;format135!=null->format135.apertureMm;border!=null->36.0;else->width.toDouble()}
                val ah=when {frame120!=null->56.0;bw!=null->bw.apertureHeight;border!=null->24.0;else->height.toDouble()}
                val mx=if(border!=null)1.4*unit else min(aw,ah)*.045
                val my=if(border!=null)1.25*unit else min(aw,ah)*.045
                val desired=(if(border!=null)(if(frame120!=null).98 else .96)*unit*ppm else min(aw,ah)*.026)*settings.size
                val r=fit(text,settings.effectiveDateStyle,desired,(aw-2*mx)*ppm,(ah-2*my)*ppm,settings.glow,tone,MAX_WORKING_BYTES-stamps.sumOf{it.raster.residentBytes},rotated)
                if(r!=null){
                    // Newly reviewed layouts keep the whole padded mask on the photo,
                    // including the minimum pixel glow padding at small preview sizes.
                    // Existing reviewed layouts retain their exact placement arithmetic.
                    val guardPhotoPadding=medium?.protectPhotoDate==true || border?.independentSelection!=null
                    val leftMargin=if(guardPhotoPadding)max(mx,(r.coreLeft+1)/ppm)else mx
                    val rightMargin=if(guardPhotoPadding)max(mx,(r.width-r.coreLeft-r.coreWidth+1)/ppm)else mx
                    val topMargin=if(guardPhotoPadding)max(my,(r.coreTop+1)/ppm)else my
                    val bottomMargin=if(guardPhotoPadding)max(my,(r.height-r.coreTop-r.coreHeight+1)/ppm)else my
                    val x=if(settings.corner.endsWith("right"))ax+aw-rightMargin-r.coreWidth/ppm else ax+leftMargin
                    val y=if(settings.corner.startsWith("bottom"))ay+ah-bottomMargin-r.coreHeight/ppm else ay+topMargin
                    if(!add(r,x,y))omitted++
                }else omitted++
            }
            val fields=if(settings.exposure && exposureSupported(border))content.fields else emptyList()
            if(border!=null && frame120==null){
                // Fit the whole set at one height. Per-field shrinking made ISO/aperture
                // much smaller than the shutter and exposure compensation.
                var h=((if(border.independentSelection?.style==IndependentBorderTemplate.COLOR_LINES_135).44 else .60)*unit*ppm).coerceIn(1.0,512.0)
                // On a small XPan preview the entire gap can be only nine pixels.
                // Trim the halo at that resolution before dropping a capture field.
                val gapWidth = 2.35 * unit * ppm * (if (compact135) IndependentCompact135.ALONG_SCALE else 1.0)
                val limitPadding = format135 == Format135.XPAN || format135 == Format135.HALF
                val minCore = if (limitPadding) fields.maxOfOrNull { ceil(advance(it.text, "pentax_mzs")).toInt() } ?: 0 else 0
                val padX = if (limitPadding) ((gapWidth.toInt() - minCore) / 2).coerceAtLeast(0) else Int.MAX_VALUE
                val padY = if (limitPadding) (((1.9 * ppm).toInt() - 1) / 2).coerceAtLeast(0) else Int.MAX_VALUE
                var commonHeight:Double?=null
                repeat(64) {
                    if(commonHeight==null && fields.isNotEmpty()) {
                        val sizes=fields.map{dimensions(it.text,"pentax_mzs",h,padX,padY)}
                        val bytes=sizes.map{(w,hh)->w.toLong()*hh*3}
                        val peak=stamps.sumOf{it.raster.residentBytes}+bytes.sum()+(if(rotated)bytes.maxOrNull() ?: 0L else 0L)
                        if(sizes.all{(w,hh)->w<=gapWidth && hh<=1.9*unit*ppm} &&
                            bytes.all{it<=ImprintRaster.MAX_MASK_BYTES} && peak<=MAX_WORKING_BYTES)commonHeight=h
                        else h=(h*.90).coerceAtLeast(1.0)
                    }
                }
                val fh=commonHeight
                // Keep EV and focal length on the lower rail even if some EXIF fields
                // are missing. ImprintContent emits these two fields last.
                val upperCount = if (format135 == Format135.HALF) fields.count {
                    it.kind != ImprintFieldKind.EXPOSURE_BIAS && it.kind != ImprintFieldKind.FOCAL_LENGTH
                } else fields.size
                if(fh==null)omitted+=fields.size else fields.forEachIndexed { index,field ->
                    // Center on real inter-perforation gaps. Even counts leave the center
                    // gap empty rather than moving lettering onto a perforation.
                    val lower = index >= upperCount
                    val count = if (lower) fields.size - upperCount else upperCount
                    val slot = if (lower) index - upperCount else index
                    val half = count / 2
                    val offset = if (count % 2 == 1 || slot < half) slot - half else slot - half + 1
                    val atlasCenter=((templateGap ?: reviewed135?.centralGapMm ?: 19.0)+offset*(reviewed135?.pitchMm ?: 4.75))*unit
                    val center=if(compact135) atlasCenter*IndependentCompact135.ALONG_SCALE else atlasCenter
                    val r=ImprintRaster.create(field.text,"pentax_mzs",fh,CAPTURE_DATA_GLOW,edgeTone,
                        maxVerticalPadding = padY, maxHorizontalPadding = padX)
                    val base=if(border.independentSelection?.style==IndependentBorderTemplate.COLOR_LINES_135)30.4 else if(border.stock in setOf("fujifilm_c200","fujifilm_xtra_400","fujifilm_pro_400h"))30.48 else 31.28
                    val x=center-r.coreWidth/ppm/2
                    val baseline=if(compact135) IndependentCompact135.topRailMm(35.0-base) else nativeHeight-base*unit
                    val y = when {
                        !lower -> baseline - r.coreHeight / ppm
                        // Below the photo the unprinted strip ends at the green line
                        // (1228/40 mm). Centre the glyph between that line and 29.5 mm.
                        border.independentSelection?.style == IndependentBorderTemplate.COLOR_LINES_135 ->
                            30.1 - r.coreHeight / (2 * ppm)
                        else -> base
                    }
                    if(!add(r,x,y,if(reviewed135!=null || templateGap!=null)center else null))omitted++
                }
            }else if(medium!=null){
                data class Piece(val text:String,val style:String,val date:Boolean=false)
                val pieces=buildList {
                    if(settings.datePlacement=="edge")content.date?.let{add(Piece(it,settings.effectiveDateStyle,true))}
                    fields.forEach{add(Piece(it.text,"pentax_mzs"))}
                }
                if(pieces.isNotEmpty()){
                    val clearWidth=(medium.clearEndMm-medium.clearStartMm)*ppm
                    val advances=pieces.map{advance(it.text,it.style)}
                    val normalGaps=pieces.dropLast(1).map{if(it.date)2.0 else 1.8}
                    // At draft resolution a physical gap can be only 42 pixels wide.
                    // Keep the ordinary spacing when it fits. Otherwise divide the
                    // remaining whole pixels, leaving at least one between glyphs.
                    val minWidth=advances.sumOf{ceil(it)}+2*ImprintRaster.paddingFor(1.0)+1
                    val gaps=when {
                        legacyMedium!=null || normalGaps.isEmpty() || minWidth+normalGaps.sum()*ppm<=clearWidth -> normalGaps
                        border?.independentSelection?.usesContinuous120==true -> {
                            val gapPx=floor((clearWidth-minWidth)/normalGaps.size).coerceAtLeast(1.0)
                            normalGaps.map { min(it,gapPx/ppm) }
                        }
                        else -> normalGaps.map{min(it,max(it*.5,3.0/ppm))}
                    }
                    // Dates on the 120 edge share its fixed, fitted type size. Preserve the
                    // photo-date size preference, but never use it for film-edge lettering.
                    // A 512x341 image in a rotated 6x17 frame has only five rows on the
                    // rail. Even a one-pixel glyph used to demand seven. Limit only the
                    // cross-film halo when the normal minimum mask cannot possibly fit.
                    val railRows = border?.independentLayout?.let {
                        if (rotated) it.aperture.left else height - it.aperture.bottomExclusive
                    }
                    val railPx = min(2.5 * ppm, railRows?.toDouble() ?: Double.POSITIVE_INFINITY)
                    val maxPadY = when {
                        legacyMedium != null || railPx >= 1 + 2 * ImprintRaster.paddingFor(1.0) -> Int.MAX_VALUE
                        railPx >= 3 -> 1
                        else -> 0
                    }
                    var h=(.78*ppm).coerceIn(1.0,512.0)
                    var fittedHeight:Double?=null
                    repeat(64){
                        if(fittedHeight==null){
                            val bodyWidth=advances.sumOf{ceil(it*h)}+gaps.sum()*ppm
                            val p=ImprintRaster.paddingFor(h)
                            val bytes=pieces.map{dimensions(it.text,it.style,h).let{(w,hh)->w.toLong()*hh*3}}
                            val peak=stamps.sumOf{it.raster.residentBytes}+bytes.sum()+(if(rotated)bytes.maxOrNull() ?: 0L else 0L)
                            val fits=bodyWidth+2*p+1<=clearWidth && ceil(h)+2*min(p,maxPadY)<=railPx &&
                                bytes.all{it<=ImprintRaster.MAX_MASK_BYTES} && peak<=MAX_WORKING_BYTES
                            if(fits)fittedHeight=h else h=(h*.90).coerceAtLeast(1.0)
                        }
                    }
                    val fh=fittedHeight
                    if(fh==null)omitted+=pieces.size else {
                        val total=advances.sumOf{ceil(it*fh)}+gaps.sum()*ppm
                        var x=if(legacyMedium!=null)(nativeWidth-total/ppm)/2 else (medium.clearStartMm+medium.clearEndMm-total/ppm)/2
                        pieces.forEachIndexed { i,piece ->
                            // Create one raster at a time, so rotation cannot retain a second full set.
                            val r=ImprintRaster.create(piece.text,piece.style,fh,if(piece.date)settings.glow else CAPTURE_DATA_GLOW,edgeTone,maxPadY)
                            val y=(nativeHeight-.92-r.coreHeight/ppm).coerceIn(58.5+r.coreTop/ppm,61.0-(r.height-r.coreTop)/ppm)
                            if(!add(r,x,y,lowerRailRows=railRows))omitted++
                            x+=r.coreWidth/ppm+(gaps.getOrNull(i) ?: 0.0)
                        }
                    }
                }
            }
            return ImprintPlan(width,height,stamps,legacyMedium!=null,omitted)
        }
    }
}
