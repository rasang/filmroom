package dev.filmroom.border

/** An exact stock-specific Super 8 overscan treatment, not an alternate 16 mm frame.
 * Frozen v4 geometry describes the witness-based display atlas, not a camera measurement. */
internal object Cinema8Definitions {
    const val STOCK = "kodak_ektachrome_100d_7294"
    private const val VERSION = "cine8-max8-7294-px-white-30a5b83340ba"
    private val geometry = BwFrameGeometry(1536.0, 920.0, 281.0, 58.0, 1451.0, 866.0, 850.0)
    fun currentGeometry(stock: String) = geometry.takeIf { stock == STOCK }
    fun forFrozenAsset(stock: String, version: String) = geometry.takeIf { stock == STOCK && version == VERSION }
    fun supports(stock: String, route: String) = stock == STOCK && route == "direct"
    private val definition by lazy {
        LazyBorderRegistry.Definition(
            StraightAlphaBorderLoader.Spec(STOCK, VERSION,
                "30a5b83340ba2cf4b91ac4c3a10e3cc16ab0e5672d14d329ab78d36b818e29f7", 38204, 1536, 920, 0.0,
                StraightAlphaBorderLoader.Encoding.LOSSLESS_WEBP, 0xffffff),
            "cinema8/kodak_ektachrome_100d_7294-max8-positive-v1.webp", FrameAppearanceContext.Material.POSITIVE_DISPLAY
        )
    }
    val definitions get() = listOf(definition)
    val profiles get() = mapOf(STOCK to definition.key)
    fun selected(stock: String, context: FrameAppearanceContext): LazyBorderRegistry.Definition {
        require(supports(stock, context.outputRoute) && context.filmKind == FrameAppearanceContext.FilmKind.REVERSAL)
        return definition
    }
}
