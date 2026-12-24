package dev.filmroom.ui

import android.content.Context
import android.content.res.AssetManager
import android.util.LruCache
import java.io.IOException
import android.graphics.*
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import dev.filmroom.R

/** Original packaging renders keyed by immutable engine profile IDs, never display order/name.
 * Depicted physical 135/120 products do not grant the app any frame-strip capability. */
object FilmStockArtwork {
    val physicalStockByProfile: Map<String, String> = mapOf(
        "kodak_doublex" to "kodak_doublex",
        "kodak_trix" to "kodak_trix",
        "kodak_portra_160" to "kodak_portra_160",
        "kodak_portra_400" to "kodak_portra_400",
        "kodak_portra_800" to "kodak_portra_800",
        "kodak_portra_800_push1" to "kodak_portra_800",
        "kodak_portra_800_push2" to "kodak_portra_800",
        "kodak_gold_200" to "kodak_gold_200",
        "kodak_ultramax_400" to "kodak_ultramax_400",
        "kodak_ektar_100" to "kodak_ektar_100",
        "fujifilm_c200" to "fujifilm_c200",
        "fujifilm_xtra_400" to "fujifilm_xtra_400",
        "fujifilm_pro_400h" to "fujifilm_pro_400h",
        "fujifilm_provia_100f" to "fujifilm_provia_100f",
        "fujifilm_velvia_100" to "fujifilm_velvia_100",
        "kodak_ektachrome_100" to "kodak_ektachrome_100",
        "kodak_kodachrome_64" to "kodak_kodachrome_64",
        "kodak_vision3_50d" to "kodak_vision3_50d",
        "kodak_vision3_200t" to "kodak_vision3_200t",
        "kodak_vision3_250d" to "kodak_vision3_250d",
        "kodak_vision3_500t" to "kodak_vision3_500t",
        "kodak_verita_200d" to "kodak_verita_200d",
        "kodak_tri_x_400" to "kodak_tri_x_400",
        "kodak_tmax_100" to "kodak_tmax_100",
        "fujifilm_neopan_acros_100_ii" to "fujifilm_neopan_acros_100_ii",
        "ilford_hp5_plus_400" to "ilford_hp5_plus_400",
        "cinestill_800t" to "cinestill_800t",
    )
    /** Independently reviewed film wraps and cinema cans, plus confirmed alternate profiles of existing stocks. */
    internal val expansionPhysicalStockByProfile: Map<String, String> = mapOf(
        "kodak_pro_image_100" to "kodak_pro_image_100",
        "ilford_delta_100" to "ilford_delta_100",
        "fujifilm_velvia_50" to "fujifilm_velvia_original_rvp",
        "ilford_fp4_plus_125" to "ilford_fp4_plus_125",
        "ilford_delta_400" to "ilford_delta_400",
        "kodak_portra_160nc" to "kodak_portra_160nc",
        "fujifilm_superia_200" to "fujifilm_superia_200",
        "kodak_ektachrome_e100g" to "kodak_ektachrome_e100g",
        "kodak_ektachrome_e100vs" to "kodak_ektachrome_e100vs",
        "ilford_pan_f_plus_50" to "ilford_pan_f_plus_50",
        "ilford_sfx_200" to "ilford_sfx_200",
        "ilford_xp2_super_400" to "ilford_xp2_super_400",
        "ilford_ortho_plus_80" to "ilford_ortho_plus_80",
        "ilford_delta_3200" to "ilford_delta_3200",
        "fujifilm_astia_100f" to "fujifilm_astia_100f",
        "fujifilm_superia_xtra_800" to "fujifilm_superia_xtra_800",
        "fujifilm_neopan_1600" to "fujifilm_neopan_1600",
        "kodak_portra_160vc" to "kodak_portra_160vc",
        "kodak_portra_400vc" to "kodak_portra_400vc",
        "kodak_supra_400" to "kodak_supra_400",
        "kodak_royal_supra_400" to "kodak_royal_supra_400",
        "kodak_ektapress_pj800" to "kodak_ektapress_pj800",
        "kodak_royal_gold_100" to "kodak_royal_gold_100",
        "kodak_ektachrome_160t" to "kodak_ektachrome_160t",
        "kodak_kodachrome_25" to "kodak_kodachrome_25",
        "fujifilm_superia_100" to "fujifilm_superia_100",
        "fujifilm_sensia_100" to "fujifilm_sensia_100",
        "fujifilm_velvia_100f" to "fujifilm_velvia_100f",
        "fujifilm_nexia_a200" to "fujifilm_nexia_a200",
        "fujifilm_nexia_400" to "fujifilm_nexia_400",
        "fujifilm_nexia_800" to "fujifilm_nexia_800",
        "fujifilm_sensia_200" to "fujifilm_sensia_200",
        "fujifilm_sensia_400" to "fujifilm_sensia_400",
        "fujifilm_pro_800z" to "fujifilm_pro_800z",
        "kodak_vision2_50d" to "kodak_vision2_50d",
        "fujifilm_eterna_vivid_160" to "fujifilm_eterna_vivid_160",
        "fujifilm_f_64d" to "fujifilm_f_64d",
        "fujifilm_reala_500d" to "fujifilm_reala_500d",
        "kodak_vision2_100t" to "kodak_vision2_100t",
        "kodak_vision2_200t" to "kodak_vision2_200t",
        "kodak_vision2_250d" to "kodak_vision2_250d",
        "kodak_vision2_500t" to "kodak_vision2_500t",
        "kodak_vision2_expression_500t" to "kodak_vision2_expression_500t",
        "kodak_vision_200t" to "kodak_vision_200t",
        "kodak_vision_250d" to "kodak_vision_250d",
        "kodak_vision_320t" to "kodak_vision_320t",
        "kodak_vision_500t" to "kodak_vision_500t",
        "kodak_vision_800t" to "kodak_vision_800t",
        "kodak_supra_200" to "kodak_supra_200",
        "kodak_royal_supra_200" to "kodak_royal_supra_200",
        "kodak_vision_500t_5263" to "kodak_vision_500t_5263",
        "kodak_ektachrome_100d_7294" to "kodak_ektachrome_100d_7294",
        "kodak_tmax_400" to "kodak_tmax_400",
        "kodak_tmax_p3200" to "kodak_tmax_p3200",
        "kodak_plus_x_125" to "kodak_plus_x_125",
        "fujifilm_64t_type_ii" to "fujifilm_64t_type_ii",
        "fujifilm_provia_400f" to "fujifilm_provia_400f",
        "kodak_royal_gold_200" to "kodak_royal_gold_200",
        "fujifilm_200" to "fujifilm_200",
        "fujifilm_400" to "fujifilm_400",
        "kodak_ektapress_pj100" to "kodak_ektapress_pj100",
        "fujifilm_superia_reala" to "fujifilm_superia_reala",
        "fujifilm_pro_160c" to "fujifilm_pro_160c",
        "kodak_ultra_color_400uc" to "kodak_ultra_color_400uc",
        "fujifilm_neopan_400" to "fujifilm_neopan_400",
        "fujifilm_true_definition_400" to "fujifilm_true_definition_400",
        "kodak_profoto_100" to "kodak_profoto_100",
        "kodak_portra_400nc" to "kodak_portra_400nc",
        "kodak_high_definition_200" to "kodak_high_definition_200",
        "kodak_high_definition_400" to "kodak_high_definition_400",
        "kodak_ektachrome_64" to "kodak_ektachrome_64",
        "kodak_ektachrome_64t" to "kodak_ektachrome_64t",
        "kodak_ektachrome_100_plus" to "kodak_ektachrome_100_plus",
        "kodak_ektachrome_e200" to "kodak_ektachrome_e200",
        "kodak_ektachrome_320t" to "kodak_ektachrome_320t",
        "kodak_elite_chrome_200" to "kodak_elite_chrome_200",
        "fujifilm_eterna_250" to "fujifilm_eterna_250",
        "fujifilm_eterna_250d" to "fujifilm_eterna_250d",
        "fujifilm_eterna_400" to "fujifilm_eterna_400",
        "fujifilm_eterna_500" to "fujifilm_eterna_500",
        "kodak_pro_400mc" to "kodak_pro_400mc",
        "kodak_elite_chrome_extra_color_100" to "kodak_elite_chrome_extra_color_100",
        "kodak_ektachrome_p1600" to "kodak_ektachrome_p1600",
        "fujifilm_pro_160s" to "fujifilm_pro_160s",
        "fujifilm_superia_1600" to "fujifilm_superia_1600",
        "kodak_royal_gold_400" to "kodak_royal_gold_400",
        "fujifilm_npl_160" to "fujifilm_npl_160",
        "kodak_portra_100t" to "kodak_portra_100t",
        "kodak_vericolor_iii" to "kodak_vericolor_iii",
        "kodak_ektachrome_400x" to "kodak_ektachrome_400x",
        "kodak_ultra_color_100uc" to "kodak_ultra_color_100uc",
        "kodak_pro_100" to "kodak_pro_100",
        "kodak_elite_chrome_400" to "kodak_elite_chrome_400",
        "kodak_kodachrome_200" to "kodak_kodachrome_200",
        "kodak_ektachrome_e100_2" to "kodak_ektachrome_100",
        "kodak_double_x_5222" to "kodak_doublex",
    )
    private data class Artwork(val bitmap: Bitmap, val visible: Rect)
    private val bitmaps = mutableMapOf<String, Artwork>()
    private fun physicalStock(id: String) = expansionPhysicalStockByProfile[id] ?: physicalStockByProfile[id]
    fun assetPath(profileId: String): String? = physicalStock(profileId)?.let { "film-rolls/$it.webp" }

    // Three visible/preloaded cards and a short return path. Keep these out of the picker cache.
    private val details = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    /** Worker thread only. The offline detail renders are already trimmed to the artwork. */
    internal fun detailDrawable(assets: AssetManager, profileId: String): Drawable? {
        val key = physicalStock(profileId) ?: return null
        val bitmap = details.get(key) ?: try {
            assets.open("film-rolls-hd/$key.webp").use { BitmapFactory.decodeStream(it) }
                ?.also { details.put(key, it) } ?: return null
        } catch (_: IOException) {
            return null
        } catch (_: OutOfMemoryError) {
            details.evictAll()
            return null
        }
        return CenteredFilmDrawable(Artwork(bitmap, Rect(0, 0, bitmap.width, bitmap.height)))
    }

    fun drawable(context: Context, profileId: String): Drawable {
        if (profileId == "none") return NoFilmArtwork()
        val path = assetPath(profileId)
        val bitmap = path?.let {
            synchronized(bitmaps) {
                bitmaps[it] ?: runCatching {
                    context.assets.open(it).use { input -> BitmapFactory.decodeStream(input) }
                }.getOrNull()?.let { decoded -> Artwork(decoded, visibleBounds(decoded)) }?.also { decoded -> bitmaps[it] = decoded }
            }
        }
        // An unknown or damaged asset must never silently show a different film stock.
        return if (bitmap != null) CenteredFilmDrawable(bitmap)
        else context.getDrawable(R.drawable.ic_film)!!.mutate()
    }

    private fun visibleBounds(bitmap: Bitmap): Rect {
        var left=bitmap.width;var top=bitmap.height;var right=-1;var bottom=-1
        for(y in 0 until bitmap.height) for(x in 0 until bitmap.width) if(Color.alpha(bitmap.getPixel(x,y))>8) {
            left=minOf(left,x);top=minOf(top,y);right=maxOf(right,x);bottom=maxOf(bottom,y)
        }
        return if(right>=left) Rect(left,top,right+1,bottom+1) else Rect(0,0,bitmap.width,bitmap.height)
    }
    private class CenteredFilmDrawable(private val artwork: Artwork): Drawable() {
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        override fun draw(canvas: Canvas) {
            val edge=minOf(bounds.width(),bounds.height())*.75f
            val scale=edge/maxOf(artwork.visible.width(),artwork.visible.height())
            val width=artwork.visible.width()*scale;val height=artwork.visible.height()*scale
            val cx=bounds.exactCenterX();val cy=bounds.exactCenterY()
            canvas.drawBitmap(artwork.bitmap,artwork.visible,RectF(cx-width/2,cy-height/2,cx+width/2,cy+height/2),paint)
        }
        override fun setAlpha(alpha:Int){paint.alpha=alpha;invalidateSelf()}
        override fun setColorFilter(filter:ColorFilter?){paint.colorFilter=filter;invalidateSelf()}
        @Deprecated("Deprecated in Java") override fun getOpacity()=PixelFormat.TRANSLUCENT
    }

    fun cardLabel(profileId: String, displayName: String): String = when (profileId) {
        "kodak_portra_800_push1" -> "Kodak\nPortra 800 · +1 PUSH"
        "kodak_portra_800_push2" -> "Kodak\nPortra 800 · +2 PUSH"
        "fujifilm_neopan_acros_100_ii" -> "Fujifilm Neopan\n100 Acros II"
        else -> displayName.replaceFirst(" ", "\n")
    }
}
