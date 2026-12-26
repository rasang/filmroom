package dev.filmroom.presets

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.AbsListView
import android.widget.Checkable
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.filmroom.R
import dev.filmroom.border.Format135
import dev.filmroom.i18n.L10n
import dev.filmroom.model.CropMode
import dev.filmroom.model.EditorState
import dev.filmroom.ui.FilmStockArtwork
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.sheetSurface
import dev.filmroom.ui.haptic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Constructed off the UI thread. The original snapshot, including unsupported fields, stays intact. */
internal data class RecipeSummary(
    val stockId: String, val film: String, val paper: String, val framing: String
) {
    val subtitle get() = "$film · $paper"

    companion object {
        @Volatile private var names: Map<String, String>? = null

        private fun catalog(context: Context): Map<String, String> {
            names?.let { return it }
            val rows = JSONObject(context.assets.open("engine-data/profile_catalog.json")
                .bufferedReader().use { it.readText() }).getJSONArray("profiles")
            return buildMap<String, String> {
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    put(row.getString("id"), row.getString("name"))
                }
            }.also { names = it }
        }

        fun read(context: Context, p: EditorState): RecipeSummary {
            val names = catalog(context)
            val copy = PresetQrPoster.copy(L10n.language(context))
            val film = if (p.hasFilm) names[p.filmStock] ?: p.filmStock else copy.noFilm
            val paper = when {
                p.outputRoute == "direct" -> L10n.text(R.string.recipe_direct)
                !p.hasPaper -> copy.noPaper
                else -> names[p.paperStock] ?: p.paperStock
            }
            val border = p.activeIndependentBorder
            val frame = when {
                border?.mediumFormat != null -> "120 " + border.mediumFormat.label
                border != null -> "135 " + when (border.format135) {
                    Format135.STANDARD -> L10n.text(R.string.independent_border_standard)
                    Format135.HALF -> L10n.text(R.string.independent_border_half)
                    Format135.XPAN -> "XPan"
                }
                p.filmBorder -> p.effectiveMediumFormat?.let { "120 " + it.label } ?: "135"
                else -> when (p.crop.mode) {
                    CropMode.ORIGINAL -> L10n.text(R.string.recipe_original)
                    CropMode.FREE -> L10n.text(R.string.recipe_free)
                    CropMode.SQUARE -> "1:1"
                    else -> p.crop.mode.name.removePrefix("RATIO_").replace('_', ':')
                }
            }
            val shortFilm = FilmStockArtwork.cardLabel(p.filmStock, film).replace('\n', ' ')
                .removePrefix("Kodak ").removePrefix("Fujifilm ").removePrefix("Ilford ")
            val shortPaper = paper.removePrefix("Kodak Professional ").removePrefix("Ilford ")
            return RecipeSummary(p.filmStock, shortFilm, shortPaper, frame)
        }
    }
}

internal fun View.recipeDp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

internal fun EditText.finishRecipeTyping() {
    context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        ?.hideSoftInputFromWindow(windowToken, 0)
    clearFocus()
}

internal fun EditText.recipeField() {
    setTextColor(FilmroomPalette.ink)
    setHintTextColor(FilmroomPalette.muted)
    textSize = 16f
    background = GradientDrawable().apply {
        setColor(0xff161616.toInt())
        cornerRadius = recipeDp(12).toFloat()
        setStroke(recipeDp(1), 0xff515151.toInt())
    }
    setPadding(recipeDp(14), recipeDp(11), recipeDp(14), recipeDp(11))
    minimumHeight = recipeDp(48)
}

/** Shared cover and type hierarchy for saved entries and QR confirmation. */
internal class RecipeLead(private val activity: ComponentActivity, private val compact: Boolean = false) :
    LinearLayout(activity) {
    private val artwork = ImageView(activity).apply {
        tag = "recipe-stock-art"
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val title = TextView(activity).apply {
        textSize = if (compact) 15f else 16f
        if (!compact) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(FilmroomPalette.ink)
        tag = "recipe-title"
    }
    private val details = TextView(activity).apply {
        textSize = if (compact) 12f else 13f
        setTextColor(FilmroomPalette.muted)
        tag = "recipe-summary"
        setPadding(0, recipeDp(3), 0, 0)
    }
    private var load: Job? = null
    private var stockId: String? = null

    init {
        if (compact && resources.configuration.screenHeightDp <= 380) {
            title.textSize = 13f
            details.textSize = 11f
            details.maxLines = 1
            details.ellipsize = android.text.TextUtils.TruncateAt.END
        }
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, recipeDp(8), 0, recipeDp(if (compact) 8 else 15))
        val size = recipeDp(when { !compact -> 62; resources.configuration.screenWidthDp <= 370 -> 44; else -> 53 })
        addView(artwork, LayoutParams(size, if (compact) size else recipeDp(76)))
        addView(LinearLayout(activity).apply {
            orientation = VERTICAL
            addView(title, LayoutParams(-1, -2))
            addView(details, LayoutParams(-1, -2))
        }, LayoutParams(0, -2, 1f).apply { marginStart = recipeDp(if (compact) 9 else 14) })
    }

    fun bind(name: String?, summary: RecipeSummary?) {
        title.text = name ?: summary?.film
        details.text = when {
            summary == null -> ""
            name == null -> summary.paper + " · " + summary.framing
            else -> summary.subtitle
        }
        details.visibility = if (summary == null) GONE else VISIBLE
        val id = summary?.stockId
        if (id == stockId) return
        stockId = id
        load?.cancel()
        artwork.setImageDrawable(null)
        if (id != null) load = activity.lifecycleScope.launch {
            val art = withContext(Dispatchers.IO) { FilmStockArtwork.drawable(activity, id) }
            if (stockId == id) artwork.setImageDrawable(art)
        }
    }
}

internal fun View.recipeRowHeight() = if (resources.configuration.screenWidthDp <= 370)
    maxOf(recipeDp(60), recipeDp(44) + 2 * recipeDp(8)) else recipeDp(74)

/** Keep selection on the ListView while showing actions in the matching row only. */
internal class RecipeRow(activity: ComponentActivity) : LinearLayout(activity), Checkable {
    val lead = RecipeLead(activity, compact = true)
    private val tick = ImageView(activity).apply {
        tag = "recipe-selected"
        setImageResource(R.drawable.ic_check)
        imageTintList = ColorStateList.valueOf(FilmroomPalette.accent)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }
    val more = ImageButton(activity).apply {
        tag = "recipe-more"
        background = null
        setImageResource(R.drawable.ic_more)
        imageTintList = ColorStateList.valueOf(FilmroomPalette.muted)
        scaleType = ImageView.ScaleType.CENTER
        isFocusable = false
    }

    private val top = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = recipeRowHeight()
        addView(lead, LayoutParams(0, -2, 1f))
        addView(tick, LayoutParams(recipeDp(19), recipeDp(19)))
        addView(more, LayoutParams(recipeDp(48), recipeDp(48)))
    }
    init {
        layoutParams = AbsListView.LayoutParams(-1, -2)
        orientation = VERTICAL
        addView(top, LayoutParams(-1, -2))
    }

    fun actions(
        expanded: Boolean, confirming: Boolean, itemName: String, keyboardActions: Boolean,
        onShare: () -> Unit, onDelete: () -> Unit, onCancel: () -> Unit, onConfirm: () -> Unit
    ) {
        if (childCount > 1) removeViewAt(1)
        more.isSelected = expanded
        if (!expanded) return
        val red = 0xfffa9a8c.toInt()
        val panel = LinearLayout(context).apply {
            tag = if (confirming) "recipe-confirm" else "recipe-actions"
            orientation = VERTICAL
            background = sheetSurface(context, 0xff2e2e2e.toInt(), 10)
        }
        fun button(label: Int, color: Int, icon: Int?, act: () -> Unit) = object : Button(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // A weighted row supplies the final width here. Changing padding after
                // layout would discard the label's layout just before the first draw.
                if (icon != null && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) {
                    val available = MeasureSpec.getSize(widthMeasureSpec) - recipeDp(22)
                    val inset = ((available - paint.measureText(text.toString())) / 2).toInt()
                        .coerceAtLeast(recipeDp(8))
                    if (paddingLeft != inset) setPadding(inset, paddingTop, inset, paddingBottom)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            text = L10n.text(label)
            textSize = 13f
            isAllCaps = false
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(0x26ffffff), null, sheetSurface(context, 0xffffffff.toInt(), 10))
            minWidth = 0
            minHeight = recipeDp(48)
            setTextColor(color)
            setPadding(recipeDp(8), recipeDp(6), recipeDp(8), recipeDp(6))
            if (icon != null) {
                val image = context.getDrawable(icon)?.mutate()
                image?.setBounds(0, 0, recipeDp(16), recipeDp(16))
                image?.setTint(color)
                setCompoundDrawablesRelative(image, null, null, null)
                compoundDrawablePadding = recipeDp(6)
            }
            setOnClickListener { it.haptic(); act() }
            isFocusable = keyboardActions
        }
        val first: Button
        val second: Button
        if (confirming) {
            panel.addView(TextView(context).apply {
                text = L10n.text(R.string.recipe_confirm_delete, itemName)
                textSize = 14f
                setTextColor(FilmroomPalette.ink)
                setPadding(recipeDp(12), recipeDp(9), recipeDp(12), 0)
                accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            }, LayoutParams(-1, -2))
            first = button(R.string.saved_preset_cancel, FilmroomPalette.ink, null, onCancel).apply {
                tag = "recipe-delete-cancel"
            }
            second = button(R.string.recipe_delete, red, null, onConfirm).apply {
                tag = "recipe-delete-confirm"
            }
        } else {
            first = button(R.string.preset_qr_share, FilmroomPalette.ink, R.drawable.ic_share, onShare).apply {
                id = R.id.recipe_action_share
            }
            second = button(R.string.saved_preset_delete, red, R.drawable.ic_recipe_trash, onDelete).apply {
                id = R.id.recipe_action_delete
            }
        }
        panel.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            addView(first, LayoutParams(0, -2, if (confirming) 1f else 1.35f))
            addView(View(context).apply { setBackgroundColor(FilmroomPalette.track) }, LayoutParams(1, recipeDp(20)))
            addView(second, LayoutParams(0, -2, 1f))
        }, LayoutParams(-1, -2))
        addView(panel, LayoutParams(-1, -2).apply { bottomMargin = recipeDp(6) })
    }
    override fun isChecked() = tick.visibility == VISIBLE
    override fun toggle() = setChecked(!isChecked)
    override fun setChecked(checked: Boolean) {
        lead.title.setTextColor(if (checked) FilmroomPalette.accent else FilmroomPalette.ink)
        more.imageTintList = ColorStateList.valueOf(if (checked) FilmroomPalette.accent else FilmroomPalette.muted)
        tick.visibility = if (checked) VISIBLE else INVISIBLE
    }
}
