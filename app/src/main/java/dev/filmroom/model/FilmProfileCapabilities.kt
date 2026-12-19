package dev.filmroom.model

import dev.filmroom.border.FrameProfileCatalog

/** Scientific identity is independent of availability of presentation artwork. */
internal object FilmProfileCapabilities {
    val spektraLabFilms = setOf(
        "kodak_tri_x_400", "kodak_tmax_100", "fujifilm_neopan_acros_100_ii",
        "ilford_hp5_plus_400", "cinestill_800t",
    )
    val importedFilms = FrameProfileCatalog.importedFilms
    val monochromeFilms = setOf("kodak_doublex", "kodak_trix") +
        (spektraLabFilms - "cinestill_800t") + FrameProfileCatalog.importedMonochromeFilms
    val movieFilms = setOf("kodak_doublex", "kodak_trix", "kodak_verita_200d", "kodak_vision3_50d",
        "kodak_vision3_200t", "kodak_vision3_250d", "kodak_vision3_500t", "cinestill_800t") + FrameProfileCatalog.importedMotionFilms
    /** Silver print media remain monochrome even when the shooting film is colour. */
    val monochromePrints = setOf("kodak_2302", "ilford_multigrade_iv_rc")
    // The original candidate atlas excludes the five separately reviewed legacy imports.
    // The new profiles have no 135 or 120 artwork; never substitute another stock's edge.
    val withoutFrameArtwork = spektraLabFilms + importedFilms
}
