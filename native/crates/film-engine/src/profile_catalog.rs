//! Explicit stock catalog. No arbitrary filesystem profile IDs are accepted.
use serde::Deserialize;
use std::{collections::HashMap, sync::OnceLock};
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Stock {
    pub id: String,
    pub name: String,
    pub kind: String,
    pub default_paper: String,
    pub default_route: String,
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub grain_response: Option<f64>,
}
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Catalog {
    pub schema_version: u32,
    pub profiles: Vec<Stock>,
}
pub const CATALOG_JSON: &str = include_str!("../../../data/profile_catalog.json");
pub fn catalog() -> Catalog {
    serde_json::from_str(CATALOG_JSON).expect("compile-time catalog is valid")
}
/// Product defaults for the pinned 96-stock import. Older profiles keep their
/// exact mobile rendering, even where SpektraLab also has a stock factor.
pub(crate) fn imported_grain_response(id: &str) -> Option<f64> {
    static RESPONSES: OnceLock<HashMap<String, f64>> = OnceLock::new();
    RESPONSES.get_or_init(|| {
        catalog().profiles.into_iter().filter_map(|stock| {
            if stock.source.as_deref() != Some("spektralab-2.5") {
                return None;
            }
            let factor = stock.grain_response
                .filter(|value| value.is_finite() && *value > 0. && *value <= 2.)
                .expect("pinned SpektraLab stock has a valid grain response");
            Some((stock.id, factor))
        }).collect()
    }).get(id).copied()
}

pub const FILMS: &[&str] = &[
    "kodak_tri_x_400",
    "kodak_tmax_100",
    "fujifilm_neopan_acros_100_ii",
    "ilford_hp5_plus_400",
    "cinestill_800t",
    "kodak_doublex",
    "kodak_trix",
    "fujifilm_c200",
    "fujifilm_pro_400h",
    "fujifilm_provia_100f",
    "fujifilm_velvia_100",
    "fujifilm_xtra_400",
    "kodak_ektachrome_100",
    "kodak_ektar_100",
    "kodak_gold_200",
    "kodak_kodachrome_64",
    "kodak_portra_160",
    "kodak_portra_400",
    "kodak_portra_800",
    "kodak_portra_800_push1",
    "kodak_portra_800_push2",
    "kodak_ultramax_400",
    "kodak_verita_200d",
    "kodak_vision3_200t",
    "kodak_vision3_250d",
    "kodak_vision3_500t",
    "kodak_vision3_50d",
    "kodak_portra_160nc",
    "kodak_portra_160vc",
    "kodak_portra_400nc",
    "kodak_portra_400vc",
    "kodak_ultra_color_100uc",
    "kodak_ultra_color_400uc",
    "kodak_ektapress_pj100",
    "kodak_ektapress_pj800",
    "kodak_pro_100",
    "kodak_pro_400mc",
    "kodak_supra_200",
    "kodak_supra_400",
    "kodak_royal_supra_200",
    "kodak_royal_supra_400",
    "kodak_royal_gold_100",
    "kodak_royal_gold_200",
    "kodak_royal_gold_400",
    "kodak_portra_100t",
    "kodak_profoto_100",
    "kodak_vericolor_iii",
    "kodak_high_definition_200",
    "kodak_high_definition_400",
    "kodak_pro_image_100",
    "fujifilm_pro_160s",
    "fujifilm_pro_160c",
    "fujifilm_npl_160",
    "fujifilm_pro_800z",
    "fujifilm_superia_reala",
    "fujifilm_superia_100",
    "fujifilm_superia_200",
    "fujifilm_true_definition_400",
    "fujifilm_superia_xtra_800",
    "fujifilm_superia_1600",
    "fujifilm_nexia_a200",
    "fujifilm_nexia_400",
    "fujifilm_nexia_800",
    "fujifilm_200",
    "fujifilm_400",
    "kodak_ektachrome_64",
    "kodak_ektachrome_64t",
    "kodak_ektachrome_100_plus",
    "kodak_ektachrome_e100vs",
    "kodak_ektachrome_e100g",
    "kodak_ektachrome_e200",
    "kodak_ektachrome_160t",
    "kodak_ektachrome_320t",
    "kodak_ektachrome_400x",
    "kodak_ektachrome_p1600",
    "kodak_elite_chrome_extra_color_100",
    "kodak_elite_chrome_200",
    "kodak_elite_chrome_400",
    "kodak_kodachrome_25",
    "kodak_kodachrome_200",
    "kodak_ektachrome_e100_2",
    "kodak_ektachrome_100d_7294",
    "fujifilm_velvia_50",
    "fujifilm_velvia_100f",
    "fujifilm_astia_100f",
    "fujifilm_provia_400f",
    "fujifilm_64t_type_ii",
    "fujifilm_sensia_100",
    "fujifilm_sensia_200",
    "fujifilm_sensia_400",
    "kodak_vision2_50d",
    "kodak_vision2_100t",
    "kodak_vision2_200t",
    "kodak_vision2_250d",
    "kodak_vision2_500t",
    "kodak_vision2_expression_500t",
    "kodak_vision_200t",
    "kodak_vision_250d",
    "kodak_vision_320t",
    "kodak_vision_500t",
    "kodak_vision_500t_5263",
    "kodak_vision_800t",
    "fujifilm_eterna_250",
    "fujifilm_eterna_250d",
    "fujifilm_f_64d",
    "fujifilm_reala_500d",
    "fujifilm_eterna_vivid_160",
    "fujifilm_eterna_400",
    "fujifilm_eterna_500",
    "ilford_pan_f_plus_50",
    "ilford_fp4_plus_125",
    "ilford_delta_100",
    "ilford_delta_400",
    "ilford_delta_3200",
    "ilford_sfx_200",
    "ilford_xp2_super_400",
    "ilford_ortho_plus_80",
    "kodak_tmax_400",
    "kodak_tmax_p3200",
    "kodak_plus_x_125",
    "kodak_double_x_5222",
    "fujifilm_neopan_400",
    "fujifilm_neopan_1600",
];
pub const PAPERS: &[&str] = &[
    "ilford_multigrade_iv_rc",
    "kodak_2302",
    "fujifilm_crystal_archive_typeii",
    "kodak_2383",
    "kodak_2393",
    "kodak_ektacolor_edge",
    "kodak_endura_premier",
    "kodak_portra_endura",
    "kodak_supra_endura",
    "kodak_ultra_endura",
];
pub fn is_reversal(id: &str) -> bool {
    matches!(
        id,
        "kodak_trix"
            | "fujifilm_provia_100f"
            | "fujifilm_velvia_100"
            | "kodak_ektachrome_100"
            | "kodak_kodachrome_64"
            | "kodak_ektachrome_64"
            | "kodak_ektachrome_64t"
            | "kodak_ektachrome_100_plus"
            | "kodak_ektachrome_e100vs"
            | "kodak_ektachrome_e100g"
            | "kodak_ektachrome_e200"
            | "kodak_ektachrome_160t"
            | "kodak_ektachrome_320t"
            | "kodak_ektachrome_400x"
            | "kodak_ektachrome_p1600"
            | "kodak_elite_chrome_extra_color_100"
            | "kodak_elite_chrome_200"
            | "kodak_elite_chrome_400"
            | "kodak_kodachrome_25"
            | "kodak_kodachrome_200"
            | "kodak_ektachrome_e100_2"
            | "kodak_ektachrome_100d_7294"
            | "fujifilm_velvia_50"
            | "fujifilm_velvia_100f"
            | "fujifilm_astia_100f"
            | "fujifilm_provia_400f"
            | "fujifilm_64t_type_ii"
            | "fujifilm_sensia_100"
            | "fujifilm_sensia_200"
            | "fujifilm_sensia_400"
    )
}
pub fn is_monochrome(id: &str) -> bool {
    matches!(
        id,
        "kodak_doublex"
            | "kodak_trix"
            | "kodak_tri_x_400"
            | "kodak_tmax_100"
            | "fujifilm_neopan_acros_100_ii"
            | "ilford_hp5_plus_400"
            | "ilford_pan_f_plus_50"
            | "ilford_fp4_plus_125"
            | "ilford_delta_100"
            | "ilford_delta_400"
            | "ilford_delta_3200"
            | "ilford_sfx_200"
            | "ilford_xp2_super_400"
            | "ilford_ortho_plus_80"
            | "kodak_tmax_400"
            | "kodak_tmax_p3200"
            | "kodak_plus_x_125"
            | "kodak_double_x_5222"
            | "fujifilm_neopan_400"
            | "fujifilm_neopan_1600"
    )
}
pub fn valid_route(film: &str, paper: &str, route: &str) -> bool {
    (film == "none" || FILMS.contains(&film))
        && (paper == "none" || PAPERS.contains(&paper))
        && matches!(route, "print" | "direct")
        && (!is_reversal(film) || route == "direct")
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn catalog_matches_data_and_allowlists() {
        let c = catalog();
        assert_eq!(c.schema_version, 1);
        assert_eq!(c.profiles.len(), 133);
        assert_eq!(FILMS.len(), 123);
        assert_eq!(PAPERS.len(), 10);
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let mut seen = std::collections::HashSet::new();
        for s in c.profiles {
            assert!(seen.insert(s.id.clone()));
            let p = spektrafilm_core::profile::load_profile_by_name(&root, &s.id).unwrap();
            assert!(FILMS.contains(&s.id.as_str()) || PAPERS.contains(&s.id.as_str()));
            assert_eq!(is_reversal(&s.id), p.is_positive(), "{}", s.id);
            if FILMS.contains(&s.id.as_str()) {
                assert_eq!(is_monochrome(&s.id), p.is_bw(), "{}", s.id);
            }
            if FILMS.contains(&s.id.as_str()) {
                assert!(valid_route(&s.id, &s.default_paper, &s.default_route));
            }
        }
    }
    #[test]
    fn grain_response_is_an_exact_import_only_catalog_field() {
        let rows = catalog().profiles;
        assert_eq!(rows.iter().filter(|s| imported_grain_response(&s.id).is_some()).count(), 96);
        for stock in rows {
            let expected = if stock.source.as_deref() == Some("spektralab-2.5") {
                Some(stock.grain_response.unwrap())
            } else {
                assert_eq!(stock.grain_response, None, "{}", stock.id);
                None
            };
            assert_eq!(imported_grain_response(&stock.id), expected, "{}", stock.id);
        }
        for (id, factor) in [("fujifilm_superia_100", 0.32),
            ("ilford_delta_100", 0.64), ("kodak_tmax_p3200", 1.89), ("kodak_vision2_500t", 2.0)] {
            assert_eq!(imported_grain_response(id), Some(factor));
        }
        for id in ["kodak_portra_400", "kodak_tri_x_400", "cinestill_800t", "none", "unknown"] {
            assert_eq!(imported_grain_response(id), None);
        }
    }

    #[test]
    fn route_rejects_unbundled_and_positive_print() {
        assert!(!valid_route("../arbitrary", "kodak_portra_endura", "print"));
        assert!(!valid_route(
            "fujifilm_provia_100f",
            "kodak_portra_endura",
            "print"
        ));
        assert!(valid_route("kodak_gold_200", "kodak_2383", "direct"));
    }
}
