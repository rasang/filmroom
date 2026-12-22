package dev.filmroom.border

/**
 * Gauge-specific lettering. A referenceAsset points to shipped artwork only.
 * Text-only entries come from Filmroom-native-edge-lettering-135-120 (2026-12-22)
 * or the supplementary transcripts cited below.
 * Their short codes are reference data, never appended to the model in the app.
 */
internal object IndependentBorderNativeMarks {
    internal data class NativeMarks(
        val model: String,
        val short: String? = null,
        val referenceAsset: String? = null,
    ) {
        init {
            require(model.isNotBlank() && model.length <= 32 && (short?.length ?: 0) <= 12)
            require((model + short.orEmpty()).all { it in ' '..'~' || it == 'Ⅲ' })
        }
    }

    // Only physical aliases explicitly recorded by the existing catalogs, not name heuristics.
    private val commonAliases = mapOf(
        "kodak_portra_800_push1" to "kodak_portra_800",
        "kodak_portra_800_push2" to "kodak_portra_800",
    )
    private val aliases135 = mapOf(
        "kodak_ektachrome_e100_2" to "kodak_ektachrome_100",
        "kodak_double_x_5222" to "kodak_doublex",
    )

    /**
     * Unknown is null, even when the other gauge is known. Callers must use no lettering
     * rather than the template's baked sample text in that case.
     */
    fun resolve(filmStock: String, medium: Boolean): NativeMarks? {
        val stock = commonAliases[filmStock] ?: (if (medium) null else aliases135[filmStock]) ?: filmStock
        return (if (medium) marks120 else marks135)[stock]
    }

    private fun catalog(
        prefix: String, rows: String, transcripts: Map<String, NativeMarks>,
    ): Map<String, NativeMarks> = buildMap {
        putAll(transcripts)
        rows.trimIndent().lineSequence().forEach { row ->
            val parts = row.split('|')
            check(parts.size == 4)
            val (stock, model, code, asset) = parts
            check(put(stock, NativeMarks(model, code.ifEmpty { null }, prefix + asset)) == null) {
                "Duplicate stock-native imprint: $stock"
            }
        }
    }

    private val marks135 = catalog("fixed135/", """
        cinestill_800t|CINESTILL 800T||cinestill_800t-reviewed-A-v1.webp
        fujifilm_200|FUJI 200||fujifilm_200-ishootfilm-positive-v1.webp
        fujifilm_400|FUJI 400||fujifilm_400-emulsive-direct-v1.webp
        fujifilm_astia_100f|FUJI RAP F||fujifilm_astia_100f-rap-f-reference-v1.webp
        fujifilm_c200|FUJI 200|CA24|fujifilm_c200.webp
        fujifilm_neopan_400|400-PR||fujifilm_neopan_400-400pr-positive-v1.webp
        fujifilm_neopan_acros_100_ii|FUJI 100 ACROS II||fujifilm_neopan_acros_100_ii-reviewed-A-v1.webp
        fujifilm_pro_400h|PRO400H|FUJI|fujifilm_pro_400h.webp
        fujifilm_provia_100f|FUJI RDPⅢ||fujifilm_provia_100f-font-v11.webp
        fujifilm_provia_400f|FUJI RHPIII||fujifilm_provia_400f-rhpiii-reversal-v1.webp
        fujifilm_sensia_100|FUJI RA||fujifilm_sensia_100-ra-reference-v1.webp
        fujifilm_sensia_200|RM-962||fujifilm_sensia_200-rm962-reversal-v1.webp
        fujifilm_sensia_400|RH-273||fujifilm_sensia_400-rh-reversal-v1.webp
        fujifilm_superia_100|S-100|CN14|fujifilm_superia_100-cn14-reference-v1.webp
        fujifilm_superia_200|S-200|CA-6|fujifilm_superia_200-reviewed-A-v1.webp
        fujifilm_superia_reala|REALA|FUJI|fujifilm_superia_reala-cs7-reference-v1.webp
        fujifilm_velvia_100|FUJI RVP 100||fujifilm_velvia_100.webp
        fujifilm_velvia_50|FUJI RVP||fujifilm_velvia_50-original-rvp-v1.webp
        fujifilm_xtra_400|S-400|CH23|fujifilm_xtra_400.webp
        ilford_delta_100|100 DELTA PROFESSIONAL||ilford_delta_100-reference-A-v1.webp
        ilford_delta_400|DELTA 400 PROFESSIONAL||ilford_delta_400-reference-A-v1.webp
        ilford_delta_3200|DELTA 3200 PROFESSIONAL||ilford_delta_3200-reference-direct-v1.webp
        ilford_fp4_plus_125|ILFORD FP4 PLUS|2658-12|ilford_fp4_plus_125-reviewed-A-v1.webp
        ilford_hp5_plus_400|ILFORD HP5 PLUS||ilford_hp5_plus_400-reviewed-A-v1.webp
        ilford_ortho_plus_80|ILFORD ORTHO PLUS||ilford_ortho_plus_80-reference-A-v1.webp
        ilford_pan_f_plus_50|ILFORD PAN F PLUS||ilford_pan_f_plus_50-reference-A-v1.webp
        ilford_sfx_200|ILFORD SFX 200||ilford_sfx_200-reference-A-v1.webp
        ilford_xp2_super_400|ILFORD XP2 SUPER||ilford_xp2_super_400-reference-A-v1.webp
        kodak_doublex|EASTMAN 5222||bw-double_x_5222-positive-asymmetric.webp
        kodak_ektachrome_100|KODAK E100||kodak_ektachrome_100.webp
        kodak_ektachrome_100_plus|KODAK 5005 EPP||kodak_ektachrome_100_plus-epp5005-positive-v1.webp
        kodak_ektachrome_160t|KODAK EPT 5037||kodak_ektachrome_160t-ept5037-reference-v1.webp
        kodak_ektachrome_64|KODAK EPR 5017||kodak_ektachrome_64-epr5017-reference-v1.webp
        kodak_ektachrome_64t|KODAK 5018 EPY||kodak_ektachrome_64t-epy5018-reference-v1.webp
        kodak_ektachrome_e100vs|KODAK E100VS||kodak_ektachrome_e100vs-reference-v1.webp
        kodak_ektachrome_e200|KODAK E200||kodak_ektachrome_e200-e200-reversal-v1.webp
        kodak_ektachrome_p1600|KODAK 5040 EPH||kodak_ektachrome_p1600-eph5040-reversal-v1.webp
        kodak_ektapress_pj800|KODAK PJ800-2||kodak_ektapress_pj800-generation2-positive-v1.webp
        kodak_ektar_100|KODAK EKTAR 100||kodak_ektar_100.webp
        kodak_elite_chrome_200|KODAK ED 200 5076||kodak_elite_chrome_200-ed200-physical-v1.webp
        kodak_elite_chrome_400|KODAK EL-2||kodak_elite_chrome_400-el2-reversal-v1.webp
        kodak_elite_chrome_extra_color_100|KODAK EBX||kodak_elite_chrome_extra_color_100-ebx-reversal-v1.webp
        kodak_gold_200|KODAK GB 200-7||kodak_gold_200.webp
        kodak_kodachrome_200|KODAK 5002 PKL||kodak_kodachrome_200-kodak135-print-v1.webp
        kodak_kodachrome_64|KR 64||kodak_kodachrome_64.webp
        kodak_plus_x_125|KODAK 5062 PX||kodak_plus_x_125-kodak135-print-v1.webp
        kodak_portra_160|KODAK PORTRA 160||kodak_portra_160.webp
        kodak_portra_160nc|KODAK 160NC||kodak_portra_160nc-earlier-positive-v1.webp
        kodak_portra_160vc|KODAK 160VC||kodak_portra_160vc-earlier-positive-v1.webp
        kodak_portra_400|KODAK PORTRA 400||kodak_portra_400.webp
        kodak_portra_400nc|KODAK 400NC||kodak_portra_400nc-earlier-positive-v1.webp
        kodak_portra_400vc|KODAK 400VC||kodak_portra_400vc-earlier-positive-v1.webp
        kodak_portra_800|KODAK PORTRA 800-3||kodak_portra_800-font-v11.webp
        kodak_pro_400mc|KODAK 5059 PMC||kodak_pro_400mc-pmc5059-contact-print-v1.webp
        kodak_pro_image_100|KODAK PRO 100||kodak_pro_image_100-verified96-15-print-v1.webp
        kodak_tmax_100|KODAK 100TMX||kodak_tmax_100-reviewed-A-v1.webp
        kodak_tmax_400|KODAK 400-2TMY||kodak_tmax_400-kodak135-direct-v1.webp
        kodak_tmax_p3200|KODAK P3200TMZ||kodak_tmax_p3200-kodak135-print-v1.webp
        kodak_tri_x_400|KODAK 400TX||kodak_tri_x_400-reviewed-A-v1.webp
        kodak_ultra_color_400uc|KODAK PORTRA 400UC||kodak_ultra_color_400uc-portra-era-positive-v1.webp
        kodak_ultramax_400|KODAK GC-400||kodak_ultramax_400.webp
        kodak_verita_200d|5206|ET|kodak_verita_200d.webp
        kodak_vision3_50d|5203|ER|kodak_vision3_50d.webp
        kodak_vision3_200t|5213|EO|kodak_vision3_200t.webp
        kodak_vision3_250d|EASTMAN 5207|EN|kodak_vision3_250d.webp
        kodak_vision3_500t|5219|EJ|kodak_vision3_500t.webp
        kodak_vision_500t|EASTMAN 5279||kodak_vision_500t-manufacturing-print.webp
    """, mapOf(
        // Manufacturer edgeprint charts and film diagrams.
        "fujifilm_64t_type_ii" to NativeMarks("FUJI RTP II"),
        "fujifilm_pro_160c" to NativeMarks("PRO160C", "FUJI"),
        "fujifilm_pro_160s" to NativeMarks("PRO160S", "FUJI"),
        "fujifilm_pro_800z" to NativeMarks("PRO800Z", "FUJI"),
        "fujifilm_superia_1600" to NativeMarks("S-1600", "CU-4"),
        "fujifilm_true_definition_400" to NativeMarks("TD400", "CH11"),
        "fujifilm_velvia_100f" to NativeMarks("RVP100F", "FUJI"),
        "kodak_ektachrome_320t" to NativeMarks("KODAK 5042 EPJ"),
        "kodak_ektachrome_400x" to NativeMarks("KODAK 5075 EPL"),
        "kodak_ektachrome_e100g" to NativeMarks("KODAK E100G"),
        "kodak_portra_100t" to NativeMarks("KODAK 100T"),
        "kodak_ultra_color_100uc" to NativeMarks("KODAK 100UC"),
        // 135 Kodachrome 25 (KM), Olympus photomicrography guide, p.60, frame 20.
        // https://www.alanwood.net/downloads/how-to-improve-photography-through-the-microscope.pdf#page=63
        "kodak_kodachrome_25" to NativeMarks("KODAK SAFETY FILM 5073"),
        // Manufacturer model fields only.
        "fujifilm_neopan_1600" to NativeMarks("1600PR"),
        "fujifilm_superia_xtra_800" to NativeMarks("S-800"),
        // VueScan negative identification transcriptions, not original artwork.
        "kodak_ektapress_pj100" to NativeMarks("KODAK PJ100"),
        "kodak_royal_gold_100" to NativeMarks("ROYAL 100-2 RA KODAK FILM"),
        "kodak_royal_gold_200" to NativeMarks("ROYAL 200-2 RB KODAK FILM"),
        "kodak_royal_gold_400" to NativeMarks("ROYAL 400-2 RC KODAK FILM"),
        "kodak_supra_400" to NativeMarks("KODAK Supra 400"),
        "kodak_vericolor_iii" to NativeMarks("KODAK 5026 VPS"),
        // 35 mm motion picture stock, Fuji main lettering only.
        "fujifilm_eterna_250" to NativeMarks("FUJI 250"),
        "fujifilm_eterna_250d" to NativeMarks("FUJI 250D"),
        "fujifilm_eterna_400" to NativeMarks("FUJI 400"),
        "fujifilm_eterna_500" to NativeMarks("FUJI 500"),
        "fujifilm_eterna_vivid_160" to NativeMarks("FUJI 160"),
        "fujifilm_f_64d" to NativeMarks("FUJI F-64D"),
        "fujifilm_reala_500d" to NativeMarks("FUJI 500D"),
        // 35 mm motion picture stock, Kodak stock numbers only (no KEYKODE prefix).
        "kodak_vision2_100t" to NativeMarks("5212"),
        "kodak_vision2_200t" to NativeMarks("5217"),
        "kodak_vision2_250d" to NativeMarks("5205"),
        "kodak_vision2_500t" to NativeMarks("5218"),
        "kodak_vision2_50d" to NativeMarks("5201"),
        "kodak_vision2_expression_500t" to NativeMarks("5229"),
        "kodak_vision_200t" to NativeMarks("5274"),
        "kodak_vision_250d" to NativeMarks("5246"),
        "kodak_vision_320t" to NativeMarks("5277"),
        "kodak_vision_500t_5263" to NativeMarks("5263"),
        "kodak_vision_800t" to NativeMarks("5289"),
    ))

    private val marks120 = catalog("medium120/", """
        cinestill_800t|CINESTILL 800T|4819|v8/cinestill800t-rails.png
        fujifilm_64t_type_ii|FUJI RTP II|RTP II 709|v18/rtp2-709-rails.png
        fujifilm_neopan_acros_100_ii|FUJI 100 ACROS II|4586|v9/acrosii-rails.png
        fujifilm_pro_160s|PRO160S|FUJI|v15/pro160s-rails.png
        fujifilm_pro_400h|PRO400H|FUJI|pro400h-rails.png
        fujifilm_provia_100f|FUJI RDPIII|RDPIII|provia100f-rails.png
        fujifilm_velvia_50|RVP50|FUJI|v12/velvia50-rails.png
        fujifilm_velvia_100|RVP100|FUJI|velvia100-rails.png
        fujifilm_velvia_100f|RVP100F|FUJI|v16/rvp100f-rails.png
        ilford_hp5_plus_400|ILFORD HP5 PLUS|4274|v7/hp5plus-rails.png
        kodak_ektachrome_100|KODAK E100||e100-rails.png
        kodak_ektachrome_100_plus|KODAK EPP 6005|EPP|v17/epp6005-rails.png
        kodak_ektachrome_400x|KODAK EPL 6075||v20/epl6075-rails.png
        kodak_ektachrome_e100g|KODAK E100G||v13/e100g-rails.png
        kodak_ektar_100|KODAK EKTAR 100||ektar100-rails.png
        kodak_gold_200|KODAK 200||gold200-rails.png
        kodak_kodachrome_64|KODAK PKR 6033|PKR|v10/kodachrome64-rails.png
        kodak_portra_100t|KODAK 100T||v19/portra100t-rails.png
        kodak_portra_160|KODAK PORTRA 160||portra160-rails.png
        kodak_portra_400|KODAK PORTRA 400||portra400-rails.png
        kodak_portra_800|KODAK PORTRA 800-2||portra800-rails.png
        kodak_tmax_100|KODAK 100TMX||v7/tmax100-rails.png
        kodak_tri_x_400|KODAK 400TX||v7/trix400-rails.png
        kodak_vericolor_iii|KODAK VPS 6006|VPS|v14/vps6006-rails.png
    """, mapOf(
        // Manufacturer edgeprint charts and film diagrams.
        "fujifilm_astia_100f" to NativeMarks("RAP100F", "FUJI"),
        "fujifilm_neopan_400" to NativeMarks("FUJI NP400PR", "NP400PR"),
        "fujifilm_pro_160c" to NativeMarks("PRO160C", "FUJI"),
        "fujifilm_pro_800z" to NativeMarks("PRO800Z", "FUJI"),
        "fujifilm_provia_400f" to NativeMarks("FUJI RHPⅢ", "RHPⅢ"),
        "kodak_ektachrome_160t" to NativeMarks("KODAK EPT 6037"),
        "kodak_ektachrome_64" to NativeMarks("KODAK EPR 6017"),
        "kodak_ektachrome_64t" to NativeMarks("KODAK EPY 6018"),
        "kodak_ektachrome_e100vs" to NativeMarks("KODAK E100VS"),
        "kodak_ektachrome_e200" to NativeMarks("KODAK E200"),
        "kodak_plus_x_125" to NativeMarks("KODAK 125PX"),
        "kodak_portra_160nc" to NativeMarks("KODAK 160NC"),
        "kodak_portra_160vc" to NativeMarks("KODAK 160VC"),
        "kodak_portra_400nc" to NativeMarks("KODAK 400NC"),
        "kodak_portra_400vc" to NativeMarks("KODAK 400VC"),
        "kodak_tmax_400" to NativeMarks("KODAK 400TMY"),
        "kodak_ultra_color_100uc" to NativeMarks("KODAK 100UC"),
        "kodak_ultra_color_400uc" to NativeMarks("KODAK 400UC"),
        // Manufacturer model fields only.
        "fujifilm_npl_160" to NativeMarks("NPL160"),
        "fujifilm_superia_100" to NativeMarks("S-100"),
        "fujifilm_superia_reala" to NativeMarks("REALA"),
        "fujifilm_xtra_400" to NativeMarks("S-400"),
        // VueScan negative identification transcriptions, not original artwork.
        // https://www.hamrick.com/vuescan/html/vuesc25.htm lists PRN 6329 or 4329.
        // https://havecamerawilltravel.com/kodak-film-edgeprint-codes/ places 6329
        // in the 120/220 table. The 135 table lists a different number (5329).
        "kodak_pro_100" to NativeMarks("KODAK PRN 6329"),
        "kodak_pro_400mc" to NativeMarks("KODAK 6059 PMC"),
    ))
}
