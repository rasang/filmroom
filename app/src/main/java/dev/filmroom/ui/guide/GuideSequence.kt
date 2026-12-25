package dev.filmroom.ui.guide

import android.content.SharedPreferences

/** Keep in a ViewModel. Only the first trigger is persistent, never views or an unfinished step. */
internal open class GuideSequence<T : Any>(
    private val preferences: SharedPreferences,
    private val key: String,
    private val steps: List<T>
) {
    var step: T? = null
        private set
    val index get() = steps.indexOf(step)
    val count get() = steps.size

    fun startOnce() {
        if (preferences.getBoolean(key, false)) {
            dismiss()
            return
        }
        markSeen()
        step = steps.firstOrNull()
    }

    protected fun markSeen() {
        if (!preferences.getBoolean(key, false)) preferences.edit().putBoolean(key, true).apply()
    }

    /** Advance on the feature's success callback, never on raw touch-up or animation start. */
    fun complete(expected: T) {
        if (step == expected) step = steps.getOrNull(index + 1)
    }

    fun dismiss() { step = null }
}
