package dev.filmroom.ui

import dev.filmroom.R

/** Reviewed default looks. These are stock IDs, independent of names, brands and catalog order. */
internal enum class FilmStyle(val label: Int, vararg val stockIds: String) {
    NATURAL(R.string.film_style_natural,
        "fujifilm_velvia_100f", "kodak_ektapress_pj100", "kodak_ektapress_pj800", "kodak_ektar_100",
        "kodak_gold_200", "kodak_high_definition_200", "kodak_high_definition_400", "kodak_portra_100t",
        "kodak_portra_160", "kodak_portra_160nc", "kodak_portra_160vc", "kodak_portra_400",
        "kodak_portra_400nc", "kodak_portra_400vc", "kodak_portra_800", "kodak_portra_800_push1",
        "kodak_portra_800_push2", "kodak_pro_100", "kodak_pro_400mc", "kodak_pro_image_100",
        "kodak_profoto_100", "kodak_royal_gold_100", "kodak_royal_gold_200", "kodak_royal_gold_400",
        "kodak_royal_supra_200", "kodak_royal_supra_400", "kodak_supra_200", "kodak_supra_400",
        "kodak_ultra_color_100uc", "kodak_ultra_color_400uc", "kodak_ultramax_400", "kodak_vericolor_iii",
    ),
    MUTED(R.string.film_style_muted,
        "fujifilm_64t_type_ii", "fujifilm_astia_100f", "fujifilm_eterna_400", "fujifilm_eterna_vivid_160",
        "fujifilm_provia_100f", "fujifilm_provia_400f", "fujifilm_sensia_100", "fujifilm_sensia_200",
        "fujifilm_sensia_400", "fujifilm_true_definition_400", "fujifilm_velvia_50", "kodak_ektachrome_100",
        "kodak_ektachrome_100_plus", "kodak_ektachrome_100d_7294", "kodak_ektachrome_160t",
        "kodak_ektachrome_320t", "kodak_ektachrome_64", "kodak_ektachrome_64t", "kodak_ektachrome_e100_2",
        "kodak_ektachrome_e100g", "kodak_ektachrome_e100vs", "kodak_ektachrome_e200", "kodak_elite_chrome_200",
        "kodak_elite_chrome_extra_color_100", "kodak_kodachrome_200", "kodak_kodachrome_25",
        "kodak_kodachrome_64", "kodak_vision2_50d", "kodak_vision_320t", "kodak_vision_500t_5263",
    ),
    BRIGHT(R.string.film_style_bright,
        "cinestill_800t", "fujifilm_200", "fujifilm_400", "fujifilm_c200", "fujifilm_npl_160",
        "fujifilm_pro_160c", "fujifilm_pro_160s", "fujifilm_pro_800z", "fujifilm_velvia_100",
        "fujifilm_xtra_400", "kodak_ektachrome_p1600",
    ),
    VIVID(R.string.film_style_vivid,
        "fujifilm_nexia_400", "fujifilm_nexia_800", "fujifilm_nexia_a200", "fujifilm_superia_100",
        "fujifilm_superia_1600", "fujifilm_superia_200", "fujifilm_superia_reala", "fujifilm_superia_xtra_800",
    ),
    DEEP(R.string.film_style_deep,
        "fujifilm_eterna_250", "fujifilm_eterna_250d", "fujifilm_eterna_500", "fujifilm_f_64d",
        "fujifilm_pro_400h", "fujifilm_reala_500d", "kodak_ektachrome_400x", "kodak_elite_chrome_400",
        "kodak_verita_200d", "kodak_vision2_100t", "kodak_vision2_200t", "kodak_vision2_250d",
        "kodak_vision2_500t", "kodak_vision2_expression_500t", "kodak_vision3_200t", "kodak_vision3_250d",
        "kodak_vision3_500t", "kodak_vision3_50d", "kodak_vision_200t", "kodak_vision_250d",
        "kodak_vision_500t", "kodak_vision_800t",
    ),
    SOFT_BW(R.string.film_style_soft_bw,
        "fujifilm_neopan_400", "fujifilm_neopan_acros_100_ii", "kodak_doublex", "kodak_plus_x_125",
        "kodak_tmax_100", "kodak_tmax_400", "kodak_tmax_p3200", "kodak_tri_x_400",
    ),
    HARD_BW(R.string.film_style_hard_bw,
        "fujifilm_neopan_1600", "ilford_delta_100", "ilford_delta_3200", "ilford_delta_400",
        "ilford_fp4_plus_125", "ilford_hp5_plus_400", "ilford_ortho_plus_80", "ilford_pan_f_plus_50",
        "ilford_sfx_200", "ilford_xp2_super_400", "kodak_double_x_5222", "kodak_trix",
    ),
    OTHER(R.string.film_style_other);

    companion object {
        private val byId = entries.flatMap { style -> style.stockIds.map { it to style } }.toMap()

        // A newly added stock must remain selectable until its look has been reviewed.
        fun of(id: String): FilmStyle? = if (id == "none") null else byId[id] ?: OTHER
    }
}
