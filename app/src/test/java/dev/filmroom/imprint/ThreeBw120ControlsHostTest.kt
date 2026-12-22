package dev.filmroom.imprint

import android.app.Activity
import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.widget.Switch
import android.widget.TextView
import dev.filmroom.border.*
import dev.filmroom.export.ExportGeometry
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ThreeBw120ControlsHostTest {
    @Test fun everyCurrent120FormatHasARegisteredRendererLayout() {
        val settings=ImprintSettings("contax_t2",exposure=true,datePlacement="edge")
        val metadata=PhotoMetadata.fromAttributes(mapOf("DateTimeOriginal" to "2026:11:07 12:34:56",
            "PhotographicSensitivity" to "400","ExposureTime" to "1/250","FNumber" to "56/10",
            "ExposureBiasValue" to "1/2","FocalLength" to "65/1"))
        for(stock in MediumFormatStocks.profiles.keys)for(format in MediumFormat.entries)
            for(style in IndependentBorderTemplate.entries.filter { it.isMedium }) for(portrait in listOf(false,true)) {
                val frame=IndependentBorderSelection.Template(style,frame=28,mediumFormat=format,portrait=portrait)
                val editor=EditorState(filmStock=stock,imprint=settings).selectIndependentBorder(frame)
                val b=checkNotNull(ExportGeometry.freeze(editor,1280,960,4000,3000).border)
                val label="$stock/$format/$style/$portrait"
                assertEquals(label,editor.resolvedIndependentBorder,b.independentSelection)
                assertTrue(label,ImprintPlan.edgeDateSupported(b))
                assertTrue(label,ImprintPlan.exposureSupported(b))
                val p=ImprintPlan.create(settings,metadata,b.outputWidth,b.outputHeight,b)
                assertEquals(label,6,p.stamps.size)
                assertEquals(label,0,p.omittedFieldCount)
                assertTrue(label,p.stamps.all { if(b.mediumLayout!!.rotated) it.right<=b.left else it.top>=b.top+b.photoHeight })
            }
    }

    @Test fun frozenStockLinkedStripsKeepTheirHistoricalImprintSupport() {
        // These v12–v20 strips never had a reviewed relocation map for legacy jobs.
        // Today's independent templates provide their own clear interval instead.
        val withoutLegacyMap=setOf("fujifilm_velvia_50","kodak_ektachrome_e100g","kodak_vericolor_iii",
            "fujifilm_pro_160s","fujifilm_velvia_100f","kodak_ektachrome_100_plus","fujifilm_64t_type_ii",
            "kodak_portra_100t","kodak_ektachrome_400x")
        for(stock in MediumFormatStocks.profiles.keys)for(format in MediumFormat.entries) {
            val route=if(FrameProfileCatalog.kind(stock)==FrameAppearanceContext.FilmKind.REVERSAL)"direct" else "print"
            val b=BorderCatalog.snapshot(stock,1280,960,1280,960,dev.filmroom.model.CompositionTransform(),true,route,format,false)
            val supported=MediumFormatStocks.physicalStock(stock) !in withoutLegacyMap
            assertEquals("$stock/$format",supported,MediumImprintMarks.layout(b)!=null)
            assertEquals("$stock/$format",supported,ImprintPlan.exposureSupported(b))
        }
    }
    @Test fun allFiveNewFilmDialogsMatchActual135And120RendererCapabilities() {
        val host=Robolectric.buildActivity(Activity::class.java).setup()
        val metadata=PhotoMetadata.fromAttributes(mapOf("PhotographicSensitivity" to "400","DateTimeOriginal" to "2026:11:07 12:34:56"))
        try {
            for(stock in dev.filmroom.model.FilmProfileCapabilities.spektraLabFilms)
                for(format in listOf(null)+MediumFormat.entries)for(route in listOf("print","direct")) {
                    val p=EditorState(filmStock=stock,filmBorder=true,mediumFormat=format,outputRoute=route,
                        imprint=ImprintSettings("contax_t2",exposure=true,datePlacement="edge"))
                    var saved:ImprintSettings?=null
                    val dialog=ImprintDialog.show(host.get(),p,metadata){saved=it}
                    shadowOf(Looper.getMainLooper()).idle()
                    val root=dialog.window!!.decorView
                    assertTrue(root.findViewWithTag<Switch>("imprint-exposure-switch").isEnabled)
                    assertEquals(if(format==null)View.GONE else View.VISIBLE,root.findViewWithTag<Switch>("imprint-placement").visibility)
                    assertTrue(root.findViewWithTag<TextView>("imprint-exposure-preview").text.contains("400"))
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(p.imprint,saved)
                }
        } finally {host.pause().stop().destroy()}
    }
    @Test fun unsupportedFrameKeepsLatentPreferenceWithoutOfferingADeadControl() {
        val host=Robolectric.buildActivity(Activity::class.java).setup()
        try {
            for(p in listOf(EditorState(filmStock="kodak_trix",outputRoute="direct",filmBorder=true),EditorState(filmBorder=false))) {
                val old=ImprintSettings("contax_t2",exposure=true,datePlacement="edge")
                var saved:ImprintSettings?=null
                val dialog=ImprintDialog.show(host.get(),p.copy(imprint=old),PhotoMetadata.fromAttributes(mapOf("DateTimeOriginal" to "2026:11:07 12:34:56"))){saved=it}
                shadowOf(Looper.getMainLooper()).idle()
                    val root=dialog.window!!.decorView
                val toggle=root.findViewWithTag<Switch>("imprint-exposure-switch")
                assertFalse(toggle.isEnabled);assertTrue(toggle.isChecked)
                assertEquals(View.GONE,root.findViewWithTag<Switch>("imprint-placement").visibility)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    shadowOf(Looper.getMainLooper()).idle()
                assertEquals(old,saved)
            }
        } finally {host.pause().stop().destroy()}
    }
}
