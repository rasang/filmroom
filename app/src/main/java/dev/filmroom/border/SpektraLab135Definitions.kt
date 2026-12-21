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
        Asset("ilford_delta_100", "fixed135/ilford_delta_100-reference-A-v1.webp", "2d314b8479b960a915334202490bb102a8d58e0997c2061225f2502ea8af1610", 22066, false, 19.0),
        Asset("ilford_delta_400", "fixed135/ilford_delta_400-reference-A-v1.webp", "b4800f7b51134b5bc2832efc7c5588df343d774f19c70c1ab195a035bee8a104", 24766, false, 19.0),
        Asset("ilford_delta_3200", "fixed135/ilford_delta_3200-reference-direct-v1.webp", "2a98e2d41cf1b737fb535ceecbec8c1a62546809b516686b83dbc05d82d22e18", 16636, true, 19.0),
        Asset("ilford_pan_f_plus_50", "fixed135/ilford_pan_f_plus_50-reference-A-v1.webp", "bfba40167a6da90f0b05477137d9f0601fad3b95df16ba805b6f05366992d790", 15390, false, 19.0),
        Asset("ilford_sfx_200", "fixed135/ilford_sfx_200-reference-A-v1.webp", "a0997fb56dc40bf42877522ab3b596be509f3cc32532041b19c05c260c92bbe5", 16432, false, 19.0),
        Asset("ilford_xp2_super_400", "fixed135/ilford_xp2_super_400-reference-A-v1.webp", "d9e8ebc37db5ebb7e978290174c3ca4a203c2fdd15749b5116ab40cbe0f90c7f", 17892, false, 19.0),
        Asset("ilford_xp2_super_400", "fixed135/ilford_xp2_super_400-reference-direct-v1.webp", "56e83a921b7764bbffa25b40d652f00faba03513dcd8acb3de386e75d2e3798c", 17014, true, 19.0),
        Asset("ilford_ortho_plus_80", "fixed135/ilford_ortho_plus_80-reference-A-v1.webp", "8a8aa97949fe5396a1f620c4f4bdb4b36038a9a2847bb6d6e22974666b0a18b5", 16414, false, 19.0),
        Asset("kodak_tmax_p3200", "fixed135/kodak_tmax_p3200-kodak135-direct-v1.webp", "bc692176df26872adeb33bc0a2296357b493c229fde682417a12f2089d358e35", 98848, true, 19.0),
        Asset("kodak_tmax_p3200", "fixed135/kodak_tmax_p3200-kodak135-print-v1.webp", "95ed44e24ceb6a8caa9a3f6e57aa8148e4bb1ce0bd72be27f327b3fad6159752", 98292, false, 19.0),
        Asset("kodak_tmax_400", "fixed135/kodak_tmax_400-kodak135-direct-v1.webp", "bcc1e4b85864fc723004119fb3269c29d4e2f75ac1303c1e90534f043109d370", 99068, true, 19.0),
        Asset("kodak_plus_x_125", "fixed135/kodak_plus_x_125-kodak135-print-v1.webp", "e63b6df78c6cc67f721dadde15b60957a5d1ecde2fcbd53067a8ae38fd4464c0", 96466, false, 19.0),
        Asset("kodak_ektachrome_e100vs", "fixed135/kodak_ektachrome_e100vs-reference-v1.webp", "41e349da42d797f904184ca0f337b31e555133f2fd33c0385aa3c2b90a0ee0bf", 218814, false, 19.0),
        Asset("fujifilm_astia_100f", "fixed135/fujifilm_astia_100f-rap-f-reference-v1.webp", "c91747a1ea1d3e6e99f93ffacd9694d686265d5ac4f451bacfece26b7ca1855c", 389748, false, 19.525),
        Asset("kodak_kodachrome_200", "fixed135/kodak_kodachrome_200-kodak135-print-v1.webp", "1e3de94db985d7a6c35315c062c2056cb117580ab1c82329527670a9ca17182d", 104862, false, 19.0),

        Asset("fujifilm_400", "fixed135/fujifilm_400-emulsive-direct-v1.webp", "45d86964d72ef70d9a590ec27448d1d4e3090a0ddfcc4b81e61d5a78f3bb625c", 474506, true, 19.425),
        Asset("fujifilm_neopan_1600", "fixed135/fujifilm_neopan_1600-sprocket-reference-v1.webp", "2c97a1e08a8d4b37bfcbc4a99eb2b0a8e56872304cc16c9f0282796a63e17ce4", 441836, false, 19.0),
        Asset("fujifilm_sensia_100", "fixed135/fujifilm_sensia_100-ra-reference-v1.webp", "f6c5e962091546b9a78bd55f4d2e177bd09ebf5b85a712588491e90c445d1f41", 104926, false, 19.675),
        Asset("kodak_pro_image_100", "fixed135/kodak_pro_image_100-verified96-15-print-v1.webp", "a5a14c836898b1ef2c7d75aa1d3c7250acab151f8ab37d69391d6401a506267d", 90386, false, 19.0),
        Asset("kodak_pro_image_100", "fixed135/kodak_pro_image_100-verified96-15-direct-v1.webp", "2f42867062fdd9cc135b570d691b8bcf029900808a45da96cd5e165f630f723c", 92018, true, 19.0),
        Asset("fujifilm_200", "fixed135/fujifilm_200-ishootfilm-positive-v1.webp", "ff5f8fced2406eaa6c43519614bfbe9d837499bfad7ccdcc13eb21ddeb521e22", 476058, false, 19.225),
        Asset("fujifilm_provia_400f", "fixed135/fujifilm_provia_400f-rhpiii-reversal-v1.webp", "968ec897eff7a915441bf2da6230ff73c02a3b03df7a1a3f984ef8b757de0fc7", 105478, false, 18.7),
        Asset("kodak_elite_chrome_200", "fixed135/kodak_elite_chrome_200-ed200-physical-v1.webp", "4c3e6aa725b30df8e5002a4dd01cf467e2b2a3f595686cf341eff171686e6e78", 105586, false, 18.9),
        Asset("fujifilm_sensia_400", "fixed135/fujifilm_sensia_400-rh-reversal-v1.webp", "9aee4d76b377725ea02e7b0be7146503c04bd0f4b773983690ed297385c4fa30", 105424, false, 18.95),
        Asset("kodak_ektachrome_64", "fixed135/kodak_ektachrome_64-epr5017-reference-v1.webp", "09231feb2d86bc556f4f61beac6badea21f0f0162a2b7ef27c8a3bf3a2f4a909", 105008, false, 19.1),
        Asset("kodak_ektachrome_64t", "fixed135/kodak_ektachrome_64t-epy5018-reference-v1.webp", "d9ba8e536325cd4877f98ad385f9fb2614b0d24cf1a24beb1df4a3fbd0489e77", 105582, false, 19.65),
        Asset("fujifilm_superia_100", "fixed135/fujifilm_superia_100-cn14-reference-v1.webp", "8489ad5bd1bf5b62e516657bce21dd6ebbfaabe8d7e7adf0a2e86c361e55bb00", 472802, true, 19.425),
        Asset("fujifilm_superia_reala", "fixed135/fujifilm_superia_reala-cs7-reference-v1.webp", "04df0b0a4278ebca84add57b4a707dc11f20ab5e5ef3194eb8d2664c8621c929", 466938, false, 19.125),
        Asset("fujifilm_neopan_400", "fixed135/fujifilm_neopan_400-400pr-positive-v1.webp", "f33813ebb472345b6726e790f5fe5a978a629dea9bb241c4370493b85d14b1b6", 104332, false, 19.1),
        Asset("kodak_ektachrome_160t", "fixed135/kodak_ektachrome_160t-ept5037-reference-v1.webp", "1a763c53c7e898188cb2dda1940a3d3da332f40aa4cbdbe973eb6d78d32d9d92", 105750, false, 19.25),
        Asset("kodak_ultra_color_400uc", "fixed135/kodak_ultra_color_400uc-portra-era-positive-v1.webp", "0134ea4ccfa6f5e89d32809a1c8ecb563606066b56534b7939ddb6a7c70b09e1", 139146, false, 19.0),
        Asset("kodak_portra_160vc", "fixed135/kodak_portra_160vc-earlier-positive-v1.webp", "48ac847d5c832c489ee83e7ee3a2406d59d96ad910407b22f56c22706fc36d4e", 144514, false, 19.0),
        Asset("kodak_portra_400nc", "fixed135/kodak_portra_400nc-earlier-positive-v1.webp", "28a49a098c0d6b3d215be2e38eba16c475b5fe19c368947dc137644730cf211e", 107888, false, 19.0),
        Asset("kodak_portra_400vc", "fixed135/kodak_portra_400vc-earlier-positive-v1.webp", "6d26010b2563e3410a26923de9fa827e712baadd5a173f2f2ac76c985384ac74", 111406, false, 19.0),
        Asset("kodak_portra_160nc", "fixed135/kodak_portra_160nc-earlier-positive-v1.webp", "94643b90d9d70ebfd3c7943c6e6cd18a9d8a47cbcb79ae45ccdf8b9721f9183a", 272620, false, 19.0),
        Asset("kodak_ektapress_pj800", "fixed135/kodak_ektapress_pj800-generation2-positive-v1.webp", "ccb81071ca22463e9c56d03ea505ec1fb911fa994d70714dd7252b29f23179a4", 160274, false, 19.0),
        Asset("kodak_ektachrome_100_plus", "fixed135/kodak_ektachrome_100_plus-epp5005-positive-v1.webp", "dd56b575229c7cd10220c61a2aaa601efaac6b538327fa6e2652a6f09b5627c5", 141146, false, 19.0),
        Asset("kodak_elite_chrome_extra_color_100", "fixed135/kodak_elite_chrome_extra_color_100-ebx-reversal-v1.webp", "eec437ed04df5177f8e9c86af3ac62db31dbf9c87895e397d66c1447e1f9cdb7", 78562, false, 19.0),
        Asset("kodak_ektachrome_p1600", "fixed135/kodak_ektachrome_p1600-eph5040-reversal-v1.webp", "7cacf9976f937d7c1860c0078827438bc8eae6ffe06d8fbac3d4833870ff27a2", 150620, false, 19.0),
        Asset("kodak_elite_chrome_400", "fixed135/kodak_elite_chrome_400-el2-reversal-v1.webp", "2f7c43f5946cfff88deb00ecdef5c955e3ddeb7ff74930c96d4ccf3f96ce4081", 221702, false, 19.0),
        Asset("fujifilm_sensia_200", "fixed135/fujifilm_sensia_200-rm962-reversal-v1.webp", "3ff72a385f2210cff0209cbfb8396b2a1464f9ea7c08e4894591857da891cf83", 214160, false, 19.0),
        Asset("kodak_ektachrome_e200", "fixed135/kodak_ektachrome_e200-e200-reversal-v1.webp", "a3d5001d45226881947e1cb4d700e4b45e23ab0ccdf92d78dce0a893cc4c5873", 179780, false, 19.0),
        Asset("kodak_pro_400mc", "fixed135/kodak_pro_400mc-pmc5059-contact-print-v1.webp", "4ecf250a25bda3a9b050f7dacc3de8215c924d8579ab8028a0147c6bbc59cd77", 156040, false, 19.0),
        Asset("kodak_high_definition_400", "fixed135/kodak_high_definition_400-ordinary14-positive-v1.webp", "e9144b65044084cc2bb770ce01d90b11fd8d6fd1aec5be7ae2f4a5b5f1d24341", 268178, false, 19.0),
    )
    private val physicalAliases = mapOf(
        "kodak_ektachrome_e100_2" to "kodak_ektachrome_100",
        "kodak_double_x_5222" to "kodak_doublex",
    )
    fun physicalStock(profile: String): String = physicalAliases[profile] ?: profile
    val stocks = assets.map { it.stock }.toSet()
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
    // The registry requires one stable physical key even when only a direct
    // asset exists. This is a key, not a license to render the other material.
    val profiles = definitions.filter { it.spec.holeMatteSrgb == 0xffffff }
        .groupBy { it.spec.stock }.mapValues { (_, entries) ->
            (entries.firstOrNull { it.material == FrameAppearanceContext.Material.POSITIVE_DISPLAY } ?: entries.single()).key
        }
    fun supports(stock: String, route: String): Boolean {
        val context = runCatching { FrameAppearanceContext.forProfile(stock, route, true) }.getOrNull() ?: return false
        return definitions.any { it.spec.stock == stock && it.material == context.material }
    }
    fun defaultRoute(stock: String): String = if (supports(stock, "print")) "print" else "direct"
    fun matches(stock: String, version: String): Boolean =
        definitions.any { it.spec.stock == stock && it.spec.version == version }
    fun gap(stock: String, version: String): Double? {
        val path = definitions.firstOrNull { it.spec.stock == stock && it.spec.version == version }?.assetPath ?: return null
        return assets.first { it.path == path }.gapMm
    }
    fun selected(stock: String, context: FrameAppearanceContext): LazyBorderRegistry.Definition =
        definitions.singleOrNull { it.spec.stock == stock && it.material == context.material && it.spec.holeMatteSrgb == context.holeMatteSrgb }
            ?: throw dev.filmroom.io.PhotoException(dev.filmroom.io.PhotoException.Reason.UNSUPPORTED,
                dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_bec36dff07be))
}

/** All route-aware 1520×1400 atlases using the reviewed physical raster contract. */
internal fun matchesReviewed135Raster(stock: String, version: String): Boolean =
    Reviewed135Definitions.matches(stock, version) || SpektraLab135Definitions.matches(stock, version)
