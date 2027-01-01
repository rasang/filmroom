package dev.filmroom.border

import dev.filmroom.io.OutputColorSpace
import dev.filmroom.io.PhotoException
import kotlin.math.pow

/** A bounded, authored edge atlas in unassociated sRGB. Not a photograph-sized RGBA buffer.
 * Coordinates are physical atlas pixels; the sampler must tile only neutral/perforation runs,
 * anchor text once, and never stretch text/holes to fit a new aspect. Stock and 25/25A are baked in.
 * Implementations must be immutable and thread-safe. No network or user supplied paths.
 */
interface BorderRaster {
    val stock: String
    val version: String
    val railRatio: Double
    val endRatio: Double
    val residentBytes: Long
    val featherTotalAt3072: Double
    val supportsFixed135:Boolean get()=true
    val supportsAuthoredLayout:Boolean get()=false
    /** Fully opaque border RGB in sRGB encoding, in [0,1]. Only called near/outside aperture. */
    fun validate(snapshot:BorderSnapshot) {
        require(residentBytes in 1..BorderCompositor.MAX_ATLAS_BYTES)
        val expected=if(snapshot.geometryVersion==1)BorderSnapshot.create(stock,version,snapshot.photoWidth,snapshot.photoHeight,railRatio,endRatio,featherTotalAt3072)
            else {require(if(snapshot.geometryVersion==4)supportsAuthoredLayout else supportsFixed135);BorderSnapshot.authored(stock,version,snapshot.sourceWidth,snapshot.sourceHeight,snapshot.canonicalWidth,snapshot.canonicalHeight,snapshot.composition,featherTotalAt3072)}
        require(snapshot==expected.copy(appearance=snapshot.appearance)) { dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5c82a6b4a003) }
    }
    /** null preserves historical rectangular feather math; v4 supplies reviewed image-window alpha. */
    fun photoCoverage(snapshot:BorderSnapshot,x:Double,y:Double):Double?=null
    /** No-emulsion/clear-mask coverage; never inferred from RGB or aperture alpha. */
    fun holeCoverage(snapshot:BorderSnapshot,x:Double,y:Double):Double=0.0
    fun sample(snapshot: BorderSnapshot, x: Double, y: Double, rgb: FloatArray)
}

/** Sample only the film material. The photo and aperture coverage stay untouched.
 * Use the same sRGB luma weights as the desaturated Android style thumbnails. */
internal fun BorderRaster.sampleForDisplay(s: BorderSnapshot, x: Double, y: Double, rgb: FloatArray) {
    sample(s, x, y, rgb)
    if (s.monochrome) {
        val grey = rgb[0] + .715f * (rgb[1] - rgb[0]) + .072f * (rgb[2] - rgb[0])
        rgb[0] = grey
        rgb[1] = grey
        rgb[2] = grey
    }
}

/** Snapshot metadata is cheap; physical atlases resolve lazily on a worker thread. */
interface BorderProvider {
    fun snapshot(stock:String,width:Int,height:Int):BorderSnapshot
    fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform):BorderSnapshot {
        val legacy=snapshot(stock,width,height)
        return BorderSnapshot.authored(stock,legacy.assetVersion,width,height,canonicalWidth,canonicalHeight,composition,legacy.featherTotalAt3072).also{verifySnapshot(it)}
    }
    /** Presentation preference; providers without selectable mattes retain their authored fixture. */
    fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform,negativeWhiteHoles:Boolean):BorderSnapshot =
        snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition)
    /** Route-aware capture. Legacy fixture providers deliberately retain their authored frame. */
    fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform,negativeWhiteHoles:Boolean,outputRoute:String):BorderSnapshot =
        snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,negativeWhiteHoles)
    /** Opt-in nominal 120 capture. Providers without 120 support must fail, never silently use 135. */
    fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform,negativeWhiteHoles:Boolean,outputRoute:String,mediumFormat:MediumFormat?):BorderSnapshot =
        snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,negativeWhiteHoles,outputRoute,mediumFormat,false)
    fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform,negativeWhiteHoles:Boolean,outputRoute:String,mediumFormat:MediumFormat?,mediumPortrait:Boolean):BorderSnapshot {
        require(mediumFormat==null && !mediumPortrait){"Provider does not support 120"}
        return snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,negativeWhiteHoles,outputRoute)
    }
    /** Metadata-only preflight; must never decode or retain an atlas. */
    fun verifySnapshot(snapshot:BorderSnapshot)=Unit
    fun resolve(snapshot:BorderSnapshot):BorderRaster
    fun resolve(snapshot:BorderSnapshot,checkActive:()->Unit):BorderRaster {checkActive();return resolve(snapshot).also{checkActive()}}
}

/** Enabled ONLY in this isolated integration candidate after clean runtime/visual approval.
 * Production checkout is untouched; the user's EditorState.filmBorder still defaults OFF.
 */
object BorderCatalog:BorderProvider {
    const val PROTOTYPE_ENABLED = true
    private data class Source(val assets:android.content.res.AssetManager,val memory:()->dev.filmroom.engine.NativeMemorySnapshot)
    @Volatile private var source:Source?=null
    /** Installs only a trusted stream source; no decode, hashing or disk I/O on Main. */
    fun initialize(assets:android.content.res.AssetManager,memory:()->dev.filmroom.engine.NativeMemorySnapshot={dev.filmroom.engine.NativeWorkReservations.unavailableMemory}){
        if(source?.assets!==assets)IndependentBorderArtwork.clearCache()
        source=Source(assets,memory)
    }
    private val registry by lazy {
        LazyBorderRegistry(CandidateBorderDefinitions.definitions+CandidateBorderDefinitions.legacyDefinitions+DirectBorderDefinitions.definitions+BwBorderDefinitions.definitions+BwBorderDefinitions.legacyDefinitions+Reviewed135Definitions.definitions+SpektraLab135Definitions.definitions+Cinema35Definitions.definitions+Cinema8Definitions.definitions,CandidateBorderDefinitions.profiles+BwBorderDefinitions.profiles+Reviewed135Definitions.profiles+SpektraLab135Definitions.profiles+Cinema35Definitions.profiles+Cinema8Definitions.profiles){definition,checkActive->
            check(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper()){"Border atlas decoding must run off Main"}
            val input=checkNotNull(source){"Border asset source not initialized"}
            BorderMemoryAdmission.withBudget(BorderMemoryAdmission.DECODE_ESTIMATE_BYTES,input.memory){
                checkActive()
                StraightAlphaBorderLoader.load(definition.spec,{input.assets.open(definition.assetPath)},checkActive)
            }
        }
    }
    /** New editor/export captures always show the capture film. Print media affect science only. */
    @Suppress("UNUSED_PARAMETER")
    fun frameStock(film:String,paper:String,route:String)=SpektraLab135Definitions.physicalStock(film)
    /** Strict compatibility for already-frozen Beta2/3 2302 print-medium frames only.
     * This is not a selection path for new work; old immutable queues must not be reinterpreted. */
    internal fun isFrozen2302Frame(snapshot:BorderSnapshot,film:String,paper:String,route:String)=
        route=="print" && paper=="kodak_2302" && film !in FrameProfileCatalog.importedFilms &&
            FrameProfileCatalog.kinds[film]==FrameAppearanceContext.FilmKind.NEGATIVE &&
            snapshot.stock=="kodak_2302" && snapshot.geometryVersion==4 &&
            snapshot.assetVersion=="bw-v4-print_2302-white-d84db54b27" &&
            snapshot.appearance?.filmKind==FrameAppearanceContext.FilmKind.PRINT && snapshot.appearance?.outputRoute=="print"
    fun frameAspect(stock:String,portrait:Boolean,mediumFormat:MediumFormat?=null):Double {val a=mediumFormat?.landscapeAspect ?: Cinema8Definitions.currentGeometry(stock)?.aspect ?: Cinema35Definitions.currentGeometry(stock)?.aspect ?: BwFrameGeometry.forStock(stock)?.aspect ?: 1.5;return if(portrait)1/a else a}
    fun available(stock:String,mediumFormat:MediumFormat?=null)=PROTOTYPE_ENABLED && if(mediumFormat==null)registry.available(stock)else MediumFormatStocks.available(stock)
    internal fun availableMediumForRoute(stock: String, route: String) =
        PROTOTYPE_ENABLED && MediumFormatStocks.available(stock) &&
            route in MediumStripDefinitions.registry.latest(MediumFormatStocks.physicalStock(stock)).allowedOutputRoutes
    internal fun availableForRoute(stock: String, route: String): Boolean =
        available(stock) && (stock !in SpektraLab135Definitions.stocks || SpektraLab135Definitions.supports(stock, route)) &&
            (Cinema35Definitions.currentGeometry(stock) == null || Cinema35Definitions.supports(stock, route)) &&
            (Cinema8Definitions.currentGeometry(stock) == null || Cinema8Definitions.supports(stock, route))
    internal fun requiresExplicitFrameAspect(stock: String) =
        BwFrameGeometry.forStock(stock) != null || Cinema35Definitions.currentGeometry(stock) != null ||
            Cinema8Definitions.currentGeometry(stock) != null
    fun clearCache(){registry.clearCache();MediumStripProvider.clearCache();IndependentBorderArtwork.clearCache()}
    override fun verifySnapshot(snapshot:BorderSnapshot){enabled();when(snapshot.geometryVersion){
        6->IndependentBorderArtwork.verify(snapshot)
        5->MediumStripProvider.verify(snapshot)
        else->registry.verifySnapshot(snapshot)
    }}
    private fun enabled(){if(!PROTOTYPE_ENABLED)throw PhotoException(PhotoException.Reason.UNSUPPORTED,dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_1384551c8e44))}
    override fun snapshot(stock:String,width:Int,height:Int):BorderSnapshot {
        return snapshot(stock,width,height,width,height,dev.filmroom.model.CompositionTransform())
    }
    override fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform):BorderSnapshot {
        enabled()
        if (Cinema8Definitions.currentGeometry(stock) != null) {
            return snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,true,"direct")
        }
        if (Cinema35Definitions.currentGeometry(stock) != null) {
            return snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,true,Cinema35Definitions.defaultRoute(stock))
        }
        if (stock in SpektraLab135Definitions.stocks) {
            return snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,true,SpektraLab135Definitions.defaultRoute(stock))
        }
        return registry.snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition)
    }
    override fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform,negativeWhiteHoles:Boolean):BorderSnapshot {
        enabled()
        if (Cinema8Definitions.currentGeometry(stock) != null) {
            return snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,negativeWhiteHoles,"direct")
        }
        if(Cinema35Definitions.currentGeometry(stock) != null) {
            return snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,negativeWhiteHoles,Cinema35Definitions.defaultRoute(stock))
        }
        if(stock in SpektraLab135Definitions.stocks) {
            val route=SpektraLab135Definitions.defaultRoute(stock)
            return snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,negativeWhiteHoles,route)
        }
        val spec=if(stock in Reviewed135Definitions.stocks)Reviewed135Definitions.selected(stock,FrameAppearanceContext.forProfile(stock,"print",negativeWhiteHoles)).spec else if(BwFrameGeometry.forStock(stock)!=null)BwBorderDefinitions.selected(stock,FrameAppearanceContext.forProfile(stock,if(stock=="kodak_trix")"direct" else "print",negativeWhiteHoles)).spec else CandidateBorderDefinitions.selectedDefinition(stock,negativeWhiteHoles).spec
        return BorderSnapshot.authored(stock,spec.version,width,height,canonicalWidth,canonicalHeight,composition,spec.featherTotalAt3072).also{registry.verifySnapshot(it)}
    }
    override fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform,negativeWhiteHoles:Boolean,outputRoute:String):BorderSnapshot {
        enabled()
        val context=FrameAppearanceContext.forProfile(stock,outputRoute,negativeWhiteHoles)
        val definition=if(Cinema8Definitions.currentGeometry(stock)!=null)Cinema8Definitions.selected(stock,context)
            else if(Cinema35Definitions.currentGeometry(stock)!=null)Cinema35Definitions.selected(stock,context) else if(stock in SpektraLab135Definitions.stocks)SpektraLab135Definitions.selected(stock,context) else if(stock in Reviewed135Definitions.stocks)Reviewed135Definitions.selected(stock,context) else if(BwFrameGeometry.forStock(stock)!=null)BwBorderDefinitions.selected(stock,context) else if(context.material==FrameAppearanceContext.Material.NEGATIVE_TRANSMISSION)DirectBorderDefinitions.selectedDefinition(stock,context)
            else CandidateBorderDefinitions.selectedDefinition(stock,negativeWhiteHoles)
        val spec=definition.spec
        return BorderSnapshot.authored(stock,spec.version,width,height,canonicalWidth,canonicalHeight,composition,spec.featherTotalAt3072)
            .copy(appearance=context).also{registry.verifySnapshot(it)}
    }
    override fun snapshot(stock:String,width:Int,height:Int,canonicalWidth:Int,canonicalHeight:Int,composition:dev.filmroom.model.CompositionTransform,negativeWhiteHoles:Boolean,outputRoute:String,mediumFormat:MediumFormat?,mediumPortrait:Boolean):BorderSnapshot {
        enabled()
        if(mediumFormat==null){require(!mediumPortrait);return snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,negativeWhiteHoles,outputRoute)}
        return MediumStripProvider.snapshot(stock,width,height,canonicalWidth,canonicalHeight,composition,negativeWhiteHoles,outputRoute,mediumFormat,mediumPortrait)
    }
    override fun resolve(snapshot:BorderSnapshot)=resolve(snapshot,{})
    override fun resolve(snapshot:BorderSnapshot,checkActive:()->Unit):BorderRaster {
        enabled()
        if(snapshot.geometryVersion==6){
            registry.clearCache();MediumStripProvider.clearCache()
            val input=checkNotNull(source){"Border asset source not initialized"}
            check(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper())
            return BorderMemoryAdmission.withBudget(BorderMemoryAdmission.DECODE_ESTIMATE_BYTES,input.memory){
                IndependentBorderArtwork.load(snapshot,input.assets,checkActive)
            }
        }
        IndependentBorderArtwork.clearCache()
        if(snapshot.geometryVersion==5){
            registry.clearCache() // Drop the other format cache; already-borrowed rasters remain immutable.
            val input=checkNotNull(source){"Border asset source not initialized"}
            return BorderMemoryAdmission.withBudget(BorderMemoryAdmission.DECODE_ESTIMATE_BYTES,input.memory){
                MediumStripProvider.resolve(snapshot,{input.assets.open(it)},checkActive)
            }
        }
        MediumStripProvider.clearCache()
        return registry.resolve(snapshot,checkActive)
    }
}

internal object BorderColor {
    private fun decode(v: Float): Double {
        require(v.isFinite() && v in 0f..1f)
        return if(v<=0.04045f)v/12.92 else ((v+0.055)/1.055).pow(2.4)
    }
    /** D65 linear sRGB -> D65 output primaries, normalized primary matrices (neutral white preserved).
     * Photo values already use output primaries. No chromatic adaptation is needed between D65 spaces. */
    fun convert(rgb: FloatArray, color: OutputColorSpace) {
        val r=decode(rgb[0]); val g=decode(rgb[1]); val b=decode(rgb[2])
        when(color) {
            OutputColorSpace.SRGB -> {rgb[0]=r.toFloat();rgb[1]=g.toFloat();rgb[2]=b.toFloat()}
            OutputColorSpace.DISPLAY_P3 -> {
                rgb[0]=(.8224619687*r+.1775380313*g).toFloat();rgb[1]=(.0331941989*r+.9668058011*g).toFloat()
                rgb[2]=(.0170826307*r+.0723974407*g+.9105199286*b).toFloat()
            }
            OutputColorSpace.ADOBE_RGB -> {
                rgb[0]=(.71512561*r+.28487439*g).toFloat();rgb[1]=g.toFloat();rgb[2]=(.04116195*g+.95883805*b).toFloat()
            }
        }
    }
}


/** Opt in separately from BorderRaster so a custom mask that delegates
 * sampling cannot accidentally inherit the wrapped artwork's empty rows. */
interface HoleRowIndex {
    fun mayContainHoles(snapshot:BorderSnapshot,row:Int):Boolean
}

internal fun BorderRaster.mayHaveHoles(snapshot:BorderSnapshot,row:Int)=
    (this as? HoleRowIndex)?.mayContainHoles(snapshot,row) ?: true

/** Conservative 1-D projections of the authored no-emulsion mask. Both
 * axes are needed because a portrait frame rotates the atlas. Include all
 * minification taps plus a bilinear guard, even beyond a clamped edge. */
internal class AtlasHoleRows(width:Int,height:Int,pixels:IntArray,
                            private val density:Double,isHole:(Int,Int)->Boolean):HoleRowIndex {
    private val rows=BooleanArray(height)
    private val columns=BooleanArray(width)
    init {
        for(y in 0 until height)for(x in 0 until width) {
            if(pixels[y*width+x] ushr 24!=255 && isHole(x,y)) {
                rows[y]=true
                columns[x]=true
            }
        }
    }
    override fun mayContainHoles(snapshot:BorderSnapshot,row:Int):Boolean {
        val flags=if(snapshot.portrait)columns else rows
        val center=(row+.5-snapshot.frameOriginY)/snapshot.pixelsPerMm*density
        val guard=2.0+density/snapshot.pixelsPerMm*.5
        val lo=kotlin.math.floor(center-guard).toInt().coerceIn(flags.indices)
        val hi=kotlin.math.ceil(center+guard).toInt().coerceIn(flags.indices)
        for(index in lo..hi)if(flags[index])return true
        return false
    }
}
