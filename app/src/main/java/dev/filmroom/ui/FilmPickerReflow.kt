package dev.filmroom.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ScrollView
import androidx.core.view.children
import kotlin.math.abs

/** Animate the real cards between two layouts, in viewport coordinates even if the scroll anchor moves. */
internal class FilmPickerReflow(private val grid: ScrollView, private val deck: ViewGroup) {
    private data class Pose(val x: Float, val y: Float, val alpha: Float, val height: Int)
    private data class Move(val view: View, val dx: Float, val dy: Float, val from: Float, val to: Float)

    private var before: Map<View, Pose>? = null
    private val moves = mutableListOf<Move>()
    private val outgoing = mutableListOf<View>()
    private var animation: ValueAnimator? = null
    private val travel = 24f * grid.resources.displayMetrics.density

    private fun visible(y: Float, height: Int) = y < grid.height && y + height > 0

    fun capture() {
        val poses = deck.children.filter { visible(it.y - grid.scrollY, it.height) }
            .associateWith { Pose(it.x, it.y - grid.scrollY, it.alpha, it.height) }
        cancel()
        before = poses
    }

    fun onLayout() {
        val old = before ?: return
        before = null
        for (v in deck.children) {
            val from = old[v]?.takeIf { it.height == v.height }
            val y = (v.top - grid.scrollY).toFloat()
            // Off-screen rows can be thousands of pixels away. Fade at the viewport instead
            // of sending the entire catalog flying through it.
            if (visible(y, v.height)) {
                moves += if (from == null) Move(v, 0f, travel, 0f, 1f)
                    else Move(v, from.x - v.left, from.y - y, from.alpha, 1f)
            } else if (from != null) {
                moves += Move(v, from.x - v.left, from.y - y, from.alpha, 0f)
            }
        }
        for ((v, pose) in old) {
            if (v.parent != null) continue
            // Only section headings disappear. Keep them for the outgoing fade.
            deck.overlay.add(v)
            outgoing += v
            moves += Move(v, pose.x - v.left, pose.y + grid.scrollY - v.top, pose.alpha, 0f)
        }
        if (moves.isEmpty()) return
        val animator = ValueAnimator.ofFloat(0f, 1f)
        animation = animator
        animator.duration = 285
        animator.interpolator = PathInterpolator(.32f, .04f, .22f, 1f)
        animator.addUpdateListener { applyFrame() }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = clear()
        })
        animator.start()
    }

    fun applyFrame() {
        val p = animation?.animatedFraction ?: return
        for (m in moves) {
            val exiting = m.to == 0f
            m.view.translationX = if (exiting) m.dx else m.dx * (1f - p)
            m.view.translationY = if (exiting) m.dy - travel * p else m.dy * (1f - p)
            // Stagger the two fades so labels don't stack up. Keep the selected stock
            // readable above its neighbours even when it crosses several rows.
            val alpha = when {
                exiting -> m.from * (1f - p * 2.4f).coerceAtLeast(0f)
                m.from == 0f -> ((p - .30f) / .70f).coerceIn(0f, 1f)
                else -> {
                    val crossing = !m.view.isSelected && (abs(m.dx) > m.view.width || abs(m.dy) > m.view.height)
                    val opacity = if (crossing) 1f - 3.2f * p * (1f - p) else 1f
                    (m.from + (1f - m.from) * p) * opacity
                }
            }
            m.view.alpha = alpha
            m.view.visibility = if (alpha == 0f) View.INVISIBLE else View.VISIBLE
            if (m.view.isSelected) m.view.translationZ = 1f
        }
    }

    private fun clear() {
        animation = null
        for (v in outgoing) deck.overlay.remove(v)
        outgoing.clear()
        for (m in moves) {
            m.view.translationX = 0f
            m.view.translationY = 0f
            m.view.translationZ = 0f
            m.view.visibility = View.VISIBLE
            m.view.alpha = 1f
        }
        moves.clear()
    }

    fun cancel() {
        before = null
        animation?.cancel()
    }
}
