package dev.filmroom

import android.widget.Button
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import dev.filmroom.i18n.L10n
import dev.filmroom.presets.RecipeRow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class,qualifiers="w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecipeShareButtonHostTest {
    private fun idle()=shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
    @Test(timeout=60000) fun inlineShareActionHasTouchTargetAndReadableLabelInAllLanguages() {
        for (width in listOf(360,280)) for(language in listOf("zh","en","ja","ko")) {
            RuntimeEnvironment.setQualifiers("w${width}dp-h780dp-mdpi")
            RuntimeEnvironment.setFontScale(if(width==280)1.3f else 1f)
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
                val activity=host.get();activity.setTheme(R.style.AppTheme);L10n.choose(activity,language)
                val row = RecipeRow(activity)
                row.lead.bind("柔光电影", null)
                var shares = 0
                row.actions(true, false, "柔光电影", false, { shares++ }, {}, {}, {})
                activity.setContentView(LinearLayout(activity).apply {
                    setPadding(20, 0, 20, 0)
                    addView(row, LinearLayout.LayoutParams(-1, -2))
                })
                idle()
                val button = row.findViewById<Button>(R.id.recipe_action_share)
                val bar = button.parent as LinearLayout
                assertTrue(button.height >= 48 && button.width >= 48)
                assertTrue(button.paddingStart >= 8 && button.paddingEnd >= 8)
                assertNotNull(button.compoundDrawablesRelative[0])
                assertEquals(L10n.text(R.string.preset_qr_share), button.text.toString())
                assertTrue(button.isShown)
                assertTrue(button.performClick())
                assertEquals(1, shares)
                assertTrue(button.width<=bar.width-bar.paddingLeft-bar.paddingRight)
                assertTrue(button.layout.lineCount>0)
                assertEquals(0,button.layout.getEllipsisCount(button.layout.lineCount-1))
                if(width==360) assertTrue("compact height ${button.height}",button.height<=52)
                val decor=activity.window.decorView
                val path=File(System.getProperty("filmroom.buttonReviewDir","build/ui-host-renders"),"share-$width-$language.png")
                path.parentFile.mkdirs();Bitmap.createBitmap(decor.width,decor.height,Bitmap.Config.ARGB_8888).let { b->
                    decor.draw(Canvas(b));path.outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle() }
            }
        }
        RuntimeEnvironment.setFontScale(1f)
    }
}
