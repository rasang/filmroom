package dev.filmroom.ui

import android.view.View
import android.widget.*
import dev.filmroom.R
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
    internal fun emptyView(filters: View, expanded: Boolean) = LinearLayout(filters.context).apply {
        tag=if(expanded)"film-stock-empty-expanded" else "film-filter-empty"
        orientation=LinearLayout.VERTICAL
        gravity=android.view.Gravity.CENTER
        val d = resources.displayMetrics.density
        if(expanded){
            setPadding(0,(12*d).toInt(),0,0)
            addView(StillLifeView(context, StillLifeView.Scene.FILTER))
        }
        addView(TextView(context).apply {
            tag="film-filter-empty-caption"
            gravity=android.view.Gravity.CENTER
            if(expanded){
                setPadding((10*d).toInt(),(8*d).toInt(),(10*d).toInt(),(16*d).toInt())
                textSize=17f
                setTypeface(null,android.graphics.Typeface.BOLD)
            }
            setTextColor(if (expanded) FilmroomPalette.ink else FilmroomPalette.muted)
        })
        val actions=LinearLayout(context).apply {
            gravity=android.view.Gravity.CENTER
            orientation=if(expanded) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        fun action(title:Int,primary:Boolean,click:()->Unit){
            actions.addView(TextView(context).apply {
                tag=title
                if(!primary)setText(title)
                setTextColor(if(primary)FilmroomPalette.onAccent else FilmroomPalette.muted)
                if(primary) background=android.graphics.drawable.GradientDrawable().apply {
                    setColor(FilmroomPalette.accent)
                    cornerRadius=12*d
                }
                if(expanded)setPadding((18*d).toInt(),0,(18*d).toInt(),0)
                textSize=13f;minimumHeight=(48*resources.displayMetrics.density).toInt()
                gravity=android.view.Gravity.CENTER;isFocusable=true
                setOnClickListener { click() }
            },if(expanded) LinearLayout.LayoutParams(-2,-2) else LinearLayout.LayoutParams(0,-2,1f))
        }
        action(R.string.ed_view_group,true) { (filters.getTag(R.id.ed_filter_action) as? Runnable)?.run() }
        action(R.string.ed_clear_all,false) { filters.findViewWithTag<View>("film-filter:ALL")?.performClick() }
        addView(actions,LinearLayout.LayoutParams(-1,-2))
        refreshEmptyView(this,filters)
    }
    internal fun refreshEmptyView(empty: View,filters: View) {
        val category=Category.values().firstOrNull { filters.findViewWithTag<View>("film-filter:"+it.name)?.isSelected==true }
        val action=empty.findViewWithTag<TextView>(R.string.ed_view_group)
        action.visibility=if(category!=null && category!=Category.ALL) View.VISIBLE else View.GONE
        val language=dev.filmroom.i18n.L10n.language(empty.context)
        val type=category?.takeUnless { it==Category.ALL }?.let { label(it.name,language) }
        if(type!=null)action.text=empty.context.getString(R.string.ed_view_group,type)
        val brand=(filters.findViewWithTag<View>("film-filter:brand") as? TextView)
            ?.takeIf { it.isSelected }?.text?.toString()?.removeSuffix(" ▾")
        empty.findViewWithTag<TextView>("film-filter-empty-caption").text=when {
            brand==null || type==null -> label("empty",language)
            language=="zh" -> "${brand}暂无${type}卷"
            language=="ja" -> "${brand}の${type}フィルムはありません"
            language=="ko" -> "${brand} ${type} 필름이 없습니다"
            else -> "No $brand $type films"
        }
    }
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
