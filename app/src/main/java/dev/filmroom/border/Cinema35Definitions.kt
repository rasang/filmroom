package dev.filmroom.border

/** Native 35 mm BH-4 frame. Size/crop is aperture geometry, never a 36x24 still-film substitution.
 * 5279 intentionally remains on its previously locked path; its old keys are not reassigned by these registrations. */
internal object Cinema35Definitions {
    private data class Atlas(val stock:String,val code:String,val sha:String,val bytes:Int,val path:String,val route:String="direct") {
        val material get()=if(route=="direct") FrameAppearanceContext.Material.NEGATIVE_TRANSMISSION
            else FrameAppearanceContext.Material.POSITIVE_DISPLAY
        fun version(matte: Int) = "cine35-bh4-${code}-${if(route=="direct") "tx" else "px"}-${if (matte == 0) "black" else "white"}-${sha.take(12)}"
    }
    private val atlases = listOf(
        Atlas("kodak_vision2_200t", "5217", "f481396155b27e75445ea901353fb4b031ae3d77dbe1feb4df812456eed23942",
            427590, "cinema35/kodak_vision2_200t-5217-ink-reference.webp"),
        Atlas("kodak_vision_250d", "5246", "635f18cb5acb3189e97a95c34f9d128fcb768808f41166a9addb7c04ac46b533", 426532, "cinema35/kodak_vision_250d-5246-ki-physical.webp"),
        Atlas("fujifilm_eterna_400", "8583", "4d0870ee240aaee55d783c9595fc76446fd91069c83dcb8592dc2f9a6140903f", 423870, "cinema35/fujifilm_eterna_400-8583-physical.webp"),
        Atlas("fujifilm_eterna_500", "8573", "af534f22905f8304e710325e89fe0650b83cf805d51ca4867e17a4fbaafd3ef6", 423808, "cinema35/fujifilm_eterna_500-8573-physical.webp"),
        Atlas("kodak_vision2_500t", "5218", "bd45e8306bb83fdee0afb0d1a3c8d0eaa70ad97e03dd099a129a822875eea8a1", 427764, "cinema35/kodak_vision2_500t-5218-physical.webp"),
        Atlas("fujifilm_f_64d", "8522", "6168cc377a1bc6f5b94a91c820025d465cbc436b66ca0ba38f929f5851a76902", 427686, "cinema35/fujifilm_f_64d-8522-positive.webp", "print"),
    )
    private val byStock = atlases.associateBy { it.stock }
    private const val WIDTH = 2098
    private const val HEIGHT = 1138
    private val geometry = BwFrameGeometry(WIDTH.toDouble(), HEIGHT.toDouble(),
        5.02 * 60, .145 * 60, 29.94 * 60, 18.815 * 60)
    fun forFrozenAsset(stock: String, version: String) = byStock[stock]?.let { atlas ->
        geometry.takeIf { version == atlas.version(0) || version == atlas.version(0xffffff) }
    }
    fun currentGeometry(stock: String) = geometry.takeIf { stock in byStock }
    fun defaultRoute(stock: String): String = requireNotNull(byStock[stock]).route
    fun supports(stock: String, route: String) = byStock[stock]?.route == route
    val definitions by lazy {
        atlases.flatMap { atlas ->
            listOf(0, 0xffffff).map { matte ->
                LazyBorderRegistry.Definition(
                    StraightAlphaBorderLoader.Spec(atlas.stock, atlas.version(matte), atlas.sha, atlas.bytes,
                        WIDTH, HEIGHT, 0.0, StraightAlphaBorderLoader.Encoding.LOSSLESS_WEBP, matte),
                    atlas.path, atlas.material
                )
            }
        }
    }
    val profiles get() = definitions.filter { it.spec.holeMatteSrgb == 0xffffff }
        .associate { it.spec.stock to it.key }
    fun selected(stock: String, context: FrameAppearanceContext): LazyBorderRegistry.Definition =
        definitions.singleOrNull {
            supports(stock, context.outputRoute) && it.spec.stock == stock && it.material == context.material &&
                it.spec.holeMatteSrgb == context.holeMatteSrgb
        } ?: throw dev.filmroom.io.PhotoException(dev.filmroom.io.PhotoException.Reason.UNSUPPORTED,
            dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_bec36dff07be))
}
