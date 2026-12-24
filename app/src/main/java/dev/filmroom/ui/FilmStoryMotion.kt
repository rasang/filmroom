package dev.filmroom.ui

import android.graphics.Matrix
import android.graphics.Rect
import android.view.animation.PathInterpolator
import dev.filmroom.ui.FilmPickerMotion.lerp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Opening and cancelling follow the web ticket. An explicit choice travels to its own slot. */
internal class FilmStoryMotion(private val density: Float) {
    companion object {
        const val OPEN_MS = 685L
        const val CLOSE_MS = 480L
        const val PICK_MS = 440L
    }

    private val travel = PathInterpolator(.26f, .06f, .26f, 1f)
    private val settle = PathInterpolator(.25f, 0f, .2f, 1f)
    private val flip = PathInterpolator(.5f, .04f, .32f, 1f)
    private val level = PathInterpolator(.25f, .1f, .22f, 1f)
    private val fade = PathInterpolator(0f, 0f, .58f, 1f)
    private val glint = PathInterpolator(.42f, 0f, .58f, 1f)
    private val values = FloatArray(9)
    val matrix = Matrix()
    var back = false
        private set
    var fog = 0f
        private set
    var atTile = false
        private set
    var sheen = 0f
        private set

    /** dx/dy are the tile centre relative to the resting ticket centre, in physical pixels. */
    fun sample(p: Float, bounds: Rect, dx: Float, dy: Float, tileWidth: Int, tileHeight: Int) {
        atTile = false
        val move = travel.getInterpolation(p / .74f)
        val rest = settle.getInterpolation((p - .74f) / .26f)
        val turn = flip.getInterpolation(p / .83f)
        val flat = level.getInterpolation((p - .83f) / .17f)
        val degrees = lerp(182f * turn, 180f, flat)
        back = degrees >= 90f
        fog = (fade.getInterpolation(p) / .7f).coerceAtMost(1f)
        sheen = ((glint.getInterpolation(p) - .27f) / .73f).coerceIn(0f, 1f)
        if (p >= 1f) {
            matrix.reset()
            return
        }

        val offset = lerp(1f, .038f, move) * (1f - rest)
        val tx = dx * offset
        val ty = dy * offset - 7f * density * move * (1f - rest)
        val scaleX = lerp(lerp(tileWidth.toFloat() / bounds.width(), 1.018f, move), 1f, rest)
        val scaleY = lerp(lerp(tileHeight.toFloat() / bounds.height(), 1.018f, move), 1f, rest)
        val tilt = turn * (1f - flat)
        project(bounds, tx, ty, scaleX, scaleY, degrees, tilt, dx)
    }

    // p runs from the full story (1) to the selected button (0). Move and shrink
    // throughout the turn, with zero velocity at both ends and no overshoot.
    fun land(p: Float, bounds: Rect, dx: Float, dy: Float, tileWidth: Int, tileHeight: Int) {
        fun smooth(x: Float): Float {
            val t = x.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        // Zero acceleration at the hand-off keeps the last 60 Hz step subpixel.
        val t = 1f - p
        val distance = t * t * t * (10f + t * (6f * t - 15f))
        val degrees = 180f * smooth((p - .14f) / .72f)
        back = degrees >= 90f
        // Once every edge rounds to its final pixel, stop resampling the button.
        val extent = maxOf(abs(dx) + abs(bounds.width() - tileWidth) * .5f,
            abs(dy) + abs(bounds.height() - tileHeight) * .5f)
        atTile = degrees == 0f && (1f - distance) * extent < .5f
        fog = if (atTile) 0f else smooth(p / .72f)
        sheen = 1f
        val scaleX = lerp(1f, tileWidth.toFloat() / bounds.width(), distance)
        val scaleY = lerp(1f, tileHeight.toFloat() / bounds.height(), distance)
        project(bounds, dx * distance, dy * distance, scaleX, scaleY, degrees, 0f, dx)
    }

    private fun project(bounds: Rect, tx: Float, ty: Float, scaleX: Float, scaleY: Float,
                        degrees: Float, tilt: Float, dx: Float) {
        val direction = if (dx > 0f) -1f else 1f
        val y = Math.toRadians((degrees - if (back) 180.0 else 0.0) * direction)
        val x = Math.toRadians(1.8 * tilt)
        val z = Math.toRadians(-1.7 * tilt * direction)
        val cy = cos(y).toFloat()
        val sy = sin(y).toFloat()
        val cx = cos(x).toFloat()
        val sx = sin(x).toFloat()
        val cz = cos(z).toFloat()
        val sz = sin(z).toFloat()

        // Perspective * translate * scale * Rz * Rx * Ry, restricted to the card plane.
        // One CSS pixel is one dp here. A View camera distance varies with device density.
        val perspective = 1400f * density
        values[0] = scaleX * (cz * cy - sz * sx * sy)
        values[1] = -scaleX * sz * cx
        values[2] = tx
        values[3] = scaleY * (sz * cy + cz * sx * sy)
        values[4] = scaleY * cz * cx
        values[5] = ty
        values[6] = cx * sy / perspective
        values[7] = -sx / perspective
        values[8] = 1f
        matrix.setValues(values)
        matrix.preTranslate(-bounds.exactCenterX(), -bounds.exactCenterY())
        matrix.postTranslate(bounds.exactCenterX(), bounds.exactCenterY())
    }
}
