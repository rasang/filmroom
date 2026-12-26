package dev.filmroom.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import dev.filmroom.EditorUiState
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IndependentBorderStyleLayoutHostTest {
    @Test fun bothGaugesFitPhonesAndKeepActionsReachableInShortWindows() {
        val app = RuntimeEnvironment.getApplication()
        try {
            for (lang in L10n.supported) {
                val locale = if (lang == "zh") "zh-rCN" else lang
                for ((w, h, font) in listOf(Triple(360, 800, 1f), Triple(320, 568, 1f),
                    Triple(320, 568, 2f), Triple(740, 320, 2f))) {
                    RuntimeEnvironment.setQualifiers("${locale}-w${w}dp-h${h}dp-mdpi")
                    RuntimeEnvironment.setFontScale(font)
                    L10n.choose(app, lang)
                    Robolectric.buildActivity(Activity::class.java).setup().use { host ->
                        val activity = host.get()
                        activity.setTheme(R.style.AppTheme)
                        activity.getSharedPreferences("independent-border-editor-ui", 0).edit().clear().commit()
                        var now = EditorUiState(startupReady = true, photo = dev.filmroom.io.PhotoSource(
                            java.io.File(activity.cacheDir, "border"), "border", "image/jpeg", 640, 480, 0))
                        val panel = IndependentBorderPanel(activity, { now }, { now = now.copy(parameters = it) }, {})
                        panel.create().findViewWithTag<View>("border-master-switch").performClick()
                        val before = now.parameters
                        panel.create().findViewWithTag<View>("border-style-preview").performClick()
                        val picker = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
                        val root = picker.window!!.decorView.findViewWithTag<ViewGroup>("film-sheet")
                        val content = root.findViewWithTag<ViewGroup>("border-style-picker")
                        val viewport = content.parent as ScrollView
                        val apply = picker.getButton(AlertDialog.BUTTON_POSITIVE)
                        val width = minOf(w, 560)
                        for (gauge in listOf(135, 120, 135)) {
                            content.findViewWithTag<View>("border-format:$gauge").performClick()
                            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.AT_MOST))
                            root.layout(0, 0, width, root.measuredHeight)
                            val context = "$lang ${w}x$h @ $font / $gauge"
                            val rows = if (gauge == 135) 3 else 2
                            // Gauge, preview, then all two-column rows. No separate trial caption.
                            assertEquals(context, rows + 2, content.childCount)
                            assertTrue(context, content.findViewWithTag<View>("border-trial").height >= 58)
                            if (font == 1f) assertTrue("$context overflow: ${content.height} > ${viewport.height}",
                                content.height <= viewport.height)
                            val button = android.graphics.Rect()
                            apply.getDrawingRect(button)
                            root.offsetDescendantRectToMyCoords(apply, button)
                            assertTrue(context, viewport.height > 0 && viewport.bottom <= button.top &&
                                button.bottom <= root.height && apply.height >= 48)
                            var selected = 0
                            for (r in 2 until content.childCount) {
                                val row = content.getChildAt(r) as ViewGroup
                                assertEquals(context, 2, row.childCount)
                                for (j in 0..1) {
                                    val tile = row.getChildAt(j) as ViewGroup
                                    if (tile.isSelected) selected++
                                    val label = tile.getChildAt(1) as TextView
                                    assertTrue(context, tile.height >= 48 && label.lineCount > 0 &&
                                        label.bottom <= tile.height && label.layout.height <= label.height)
                                    assertEquals(context, 0, label.layout.getEllipsisCount(label.lineCount - 1))
                                }
                            }
                            assertEquals(context, 1, selected)
                        }
                        picker.cancel()
                        assertEquals(before, now.parameters)
                    }
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(1f)
            L10n.choose(app, "zh")
        }
    }
}
