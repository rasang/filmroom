package dev.filmroom.presets

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageButton
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.haptic
import dev.filmroom.ui.presentSheet

/** One window, even while moving between a recipe and its editor or QR code. */
internal class RecipeSheet(context: Context) : AlertDialog(context) {
    var navigateUp: (() -> Boolean)? = null

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (navigateUp?.invoke() != true) super.onBackPressed()
    }

    fun page(
        title: Int, body: View, positive: Int, negative: Int? = null,
        neutral: Int? = null, actions: View? = null, canGoBack: Boolean = false,
    ) {
        val entering = !isShowing
        fun bind(which: Int, label: Int?) {
            if (entering) {
                if (label != null) setButton(which, L10n.text(label), null as DialogInterface.OnClickListener?)
            } else {
                getButton(which).apply {
                    setOnClickListener(null)
                    isEnabled = true
                    visibility = if (label == null) View.GONE else View.VISIBLE
                    text = label?.let { L10n.text(it) }
                    contentDescription = null
                    setCompoundDrawablesRelative(null, null, null, null)
                }
            }
        }
        bind(BUTTON_POSITIVE, positive)
        bind(BUTTON_NEGATIVE, negative)
        bind(BUTTON_NEUTRAL, neutral)
        fun icon(resource: Int, label: Int, name: String, click: () -> Unit) = ImageButton(context).apply {
            setImageResource(resource)
            background = null
            tag = name
            imageTintList = ColorStateList.valueOf(FilmroomPalette.muted)
            contentDescription = L10n.text(label)
            setOnClickListener { it.haptic(); click() }
        }
        val back = if (canGoBack) icon(R.drawable.ic_back, R.string.recipe_back, "recipe-back") {
            onBackPressed()
        } else null
        val end = actions ?: icon(R.drawable.ic_close, R.string.review_close, "recipe-close") {
            if (getButton(BUTTON_NEGATIVE).let { it.visibility != View.VISIBLE || it.isEnabled }) cancel()
        }
        presentSheet(L10n.text(title), body, headerAction = end, leadingAction = back, riseFromBottom = true)
        if (!entering && ValueAnimator.areAnimatorsEnabled()) {
            body.animate().cancel()
            body.alpha = 0f
            body.translationX = body.recipeDp(if (canGoBack) 9 else -9).toFloat()
            body.animate().alpha(1f).translationX(0f).setDuration(180).setInterpolator(DecelerateInterpolator()).start()
        }
    }
}
