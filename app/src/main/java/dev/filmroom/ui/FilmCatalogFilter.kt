package dev.filmroom.ui

import dev.filmroom.model.FilmProfileCapabilities

/** Browsing state only: filtering must never mutate the editor's chosen stock. Categories overlap. */
object FilmCatalogFilter {
    enum class Category { ALL, COLOR, BW, REVERSAL, MOVIE }
    val brands = listOf("kodak", "fujifilm", "ilford", "cinestill")
    fun brand(id: String): String? = brands.firstOrNull { id.startsWith(it + "_") }
    fun matches(id: String, kind: String, category: Category, brand: String?): Boolean {
        if (id == "none") return category == Category.ALL && brand == null
        if (kind !in setOf("negative", "reversal")) return false
        if (brand != null && brand(id) != brand) return false
        return when (category) {
            Category.ALL -> true
            Category.COLOR -> id !in FilmProfileCapabilities.monochromeFilms
            Category.BW -> id in FilmProfileCapabilities.monochromeFilms
            Category.REVERSAL -> kind == "reversal"
            Category.MOVIE -> id in FilmProfileCapabilities.movieFilms
        }
    }
    fun restoreCategory(value: String?) = Category.values().firstOrNull { it.name == value } ?: Category.ALL
    fun restoreBrand(value: String?) = value?.takeIf { it in brands }
    fun label(key: String, language: String): String {
        val labels = when (language) {
            "en" -> listOf("All", "Color", "B&W", "Slide", "Brand", "Cinema", "All brands", "No matching films")
            "ja" -> listOf("すべて", "カラー", "白黒", "リバーサル", "ブランド", "映画用", "全ブランド", "該当するフィルムはありません")
            "ko" -> listOf("전체", "컬러", "흑백", "슬라이드", "브랜드", "영화용", "모든 브랜드", "해당 필름 없음")
            else -> listOf("全部", "彩色", "黑白", "反转", "品牌", "电影", "全部品牌", "暂无符合条件的胶卷")
        }
        return when (key) {
            "ALL" -> labels[0]; "COLOR" -> labels[1]; "BW" -> labels[2]; "REVERSAL" -> labels[3]
            "brand" -> labels[4]; "MOVIE" -> labels[5]; "allBrands" -> labels[6]; "empty" -> labels[7]
            "kodak" -> if (language == "zh") "柯达" else "Kodak"
            "fujifilm" -> if (language == "zh") "富士" else "Fujifilm"
            "ilford" -> if (language == "zh") "伊尔福" else "Ilford"
            "cinestill" -> "CineStill"
            else -> key
        }
    }
}
