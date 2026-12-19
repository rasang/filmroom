package dev.filmroom.border

/** Source-verified 135 reconstructions. Scope and real-strip references live in fixed135/spektralab-expansion.json.
 * Physical aliases are different sensitometric models of the same actual stock, not generic fallbacks. */
internal object SpektraLab135Definitions {
    private data class Asset(val stock: String, val path: String, val sha: String, val bytes: Int,
        val direct: Boolean, val gapMm: Double)
    private val assets = listOf(
        Asset("ilford_fp4_plus_125", "fixed135/ilford_fp4_plus_125-reviewed-A-v1.webp", "9462a3acb67ded20d51f05da1eff9898c3ba6fe7e3b519b5274e77acd1b5d740", 18714, false, 19.1875),
        Asset("ilford_fp4_plus_125", "fixed135/ilford_fp4_plus_125-reviewed-direct-model-v1.webp", "b6979158174c0fcef5a31cbf1b1768f989fb860c6dafc21664e095e9181c52ca", 13084, true, 19.1875),
        Asset("fujifilm_superia_200", "fixed135/fujifilm_superia_200-reviewed-A-v1.webp", "163a3fded93dbe9197aeac6d31ffc0d0dd76b1d84ad8dead3a110e9508202837", 20754, false, 18.9375),
        Asset("fujifilm_superia_200", "fixed135/fujifilm_superia_200-reviewed-direct-model-v1.webp", "d22426aa5dba65304944296493794987fa3a8ea93d394762288bda1bf181eefb", 11604, true, 18.9375),
        Asset("fujifilm_velvia_50", "fixed135/fujifilm_velvia_50-original-rvp-v1.webp", "1dd12dee0ecfafaed44ac73a7b462338b5e00491e5eaf2a7e1ed76fcd0bd167b", 198744, false, 19.0),
        Asset("kodak_vision_500t", "fixed135/kodak_vision_500t-manufacturing-print.webp", "2ad56ce6ef693f0e7b777dd4b769afb5896ac255129a7da4f0f2cf7392fc6b00", 198594, false, 19.0),
        Asset("kodak_vision_500t", "fixed135/kodak_vision_500t-manufacturing-direct.webp", "93a41ed72058dc5d9e2e2755f6e6e861d8689237e8393dd547afd5dd7d8d43fe", 203910, true, 19.0),
    )
    private val physicalAliases = mapOf(
        "kodak_ektachrome_e100_2" to "kodak_ektachrome_100",
        "kodak_double_x_5222" to "kodak_doublex",
    )
    fun physicalStock(profile: String): String = physicalAliases[profile] ?: profile
    val stocks = assets.map { it.stock }.toSet()
    private val gapByStock = assets.associate { it.stock to it.gapMm }
    val definitions = assets.flatMap { asset ->
        val kind = FrameProfileCatalog.kind(asset.stock)
        val matte = if (kind == FrameAppearanceContext.FilmKind.NEGATIVE) listOf(0, 0xffffff) else listOf(0xffffff)
        matte.map { hole ->
            val material = if (asset.direct) FrameAppearanceContext.Material.NEGATIVE_TRANSMISSION else FrameAppearanceContext.Material.POSITIVE_DISPLAY
            val version = "spektra135-v1-${asset.stock}-${if (asset.direct) "direct" else "positive"}-${if (hole == 0) "black" else "white"}-${asset.sha.take(12)}"
            LazyBorderRegistry.Definition(
                StraightAlphaBorderLoader.Spec(asset.stock, version, asset.sha, asset.bytes, featherTotalAt3072=0.0,
                   encoding=StraightAlphaBorderLoader.Encoding.LOSSLESS_WEBP, holeMatteSrgb=hole),
                asset.path, material)
        }
    }
    val profiles = definitions.filter {
        it.spec.holeMatteSrgb == 0xffffff && it.material == FrameAppearanceContext.Material.POSITIVE_DISPLAY
    }.associate { it.spec.stock to it.key }
    fun matches(stock: String, version: String): Boolean =
        definitions.any { it.spec.stock == stock && it.spec.version == version }
    fun gap(stock: String, version: String): Double? = if (matches(stock, version)) gapByStock[stock] else null
    fun selected(stock: String, context: FrameAppearanceContext): LazyBorderRegistry.Definition =
        definitions.single { it.spec.stock == stock && it.material == context.material && it.spec.holeMatteSrgb == context.holeMatteSrgb }
}

/** All route-aware 1520×1400 atlases using the reviewed physical raster contract. */
internal fun matchesReviewed135Raster(stock: String, version: String): Boolean =
    Reviewed135Definitions.matches(stock, version) || SpektraLab135Definitions.matches(stock, version)
