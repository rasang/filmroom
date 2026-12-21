package dev.filmroom.ui

import android.app.Activity
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Switch
import dev.filmroom.EditorUiState
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.MediumFormat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
class IndependentBorderPanelHostTest {
    private fun View.all():Sequence<View> = sequence {
        yield(this@all)
        if(this@all is ViewGroup)for(i in 0 until childCount)yieldAll(getChildAt(i).all())
    }

    @Test fun masterFirstDisablesControlsAndRemembersFormatOrientationsAndWhitePreference() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host->
            val activity=host.get()
            activity.getSharedPreferences("independent-border-editor-ui",0).edit().clear().commit()
            var now=EditorUiState(startupReady=true)
            val panel=IndependentBorderPanel(activity,{now},{p,_,_->now=now.copy(parameters=p)},{})
            fun root()=panel.create()
            fun find(tag:String)=root().all().first { it.tag==tag }
            fun click(tag:String){
                val view=find(tag)
                assertTrue("$tag must be enabled before click",view.isEnabled)
                if(view is Switch){
                    val before=view.isChecked
                    view.performClick() // CompoundButton can report false with only a checked-change listener.
                    assertNotEquals(before,view.isChecked)
                }else assertTrue("$tag handled click",view.performClick())
            }
            val master=find("border-master-switch") as Switch
            assertFalse(master.isChecked)
            val native = Switch(activity)
            assertEquals(native.trackDrawable.javaClass, master.trackDrawable.javaClass)
            assertEquals(native.thumbDrawable.javaClass, master.thumbDrawable.javaClass)
            assertEquals(FilmroomPalette.track, master.trackTintList!!.defaultColor)
            assertEquals(FilmroomPalette.muted, master.thumbTintList!!.defaultColor)
            val checked = intArrayOf(android.R.attr.state_checked)
            assertEquals(FilmroomPalette.accent, master.thumbTintList!!.getColorForState(checked, 0))
            val track = find("border-format-switch") as android.widget.RadioGroup
            assertEquals(2, track.childCount)
            assertEquals(listOf("135", "120"), (0..1).map { (track.getChildAt(it) as android.widget.RadioButton).text.toString() })
            assertTrue(track.getChildAt(0).isSelected)
            assertFalse(track.getChildAt(1).isSelected)
            assertFalse(find("border-format:120").isEnabled)
            val first=root().all().filter { it.tag in setOf("border-master-switch","border-format:135","border-format:120") }.map{it.tag}.toList()
            assertEquals(listOf("border-master-switch","border-format:135","border-format:120"),first)
            // Drive state using the same callback as the screen. A busy/empty editor disables all controls.
            now=now.copy(photo=dev.filmroom.io.PhotoSource(java.io.File(activity.cacheDir,"panel"),"panel","image/jpeg",640,480,0),
                original=android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888))
            click("border-master-switch")
            assertTrue(now.parameters.activeIndependentBorder!!.whiteHoles)
            click("border-white-holes")
            assertEquals(1,root().all().count { it.tag=="border-orientation" })
            val labelBefore=(find("border-orientation") as android.widget.Button).text
            click("border-orientation")
            assertTrue(now.parameters.activeIndependentBorder!!.portrait)
            assertNotEquals(labelBefore,(find("border-orientation") as android.widget.Button).text)
            click("border-format:120")
            for(format in MediumFormat.entries){
                click("border-size:${format.name}")
                assertEquals(format,now.parameters.activeIndependentBorder!!.mediumFormat)
            }
            assertFalse(now.parameters.activeIndependentBorder!!.portrait)
            click("border-format:135")
            assertTrue(now.parameters.activeIndependentBorder!!.portrait)
            assertFalse(now.parameters.activeIndependentBorder!!.whiteHoles)
            click("border-master-switch")
            assertNull(now.parameters.activeIndependentBorder)
            assertFalse(find("border-orientation").isEnabled)
            click("border-master-switch")
            assertTrue(now.parameters.activeIndependentBorder!!.portrait)
            assertFalse(now.parameters.activeIndependentBorder!!.whiteHoles)
            assertEquals(IndependentBorderTemplate.SOLID_SQUARES_135,now.parameters.activeIndependentBorder!!.style)
            click("border-format:120")
            assertEquals(MediumFormat.MF617,now.parameters.activeIndependentBorder!!.mediumFormat)
            assertFalse(now.parameters.activeIndependentBorder!!.portrait)
            click("border-orientation")
            click("border-inline-tool:MARK")
            (find("border-mark-input") as EditText).setText("USER 617")
            click("border-inline-tool:FRAME")
            (find("border-frame-input") as EditText).setText("37")
            click("border-inline-tool:TEMPLATES")
            val beforeDisable=now.parameters.activeIndependentBorder!!
            assertTrue(beforeDisable.portrait)
            assertEquals(37,beforeDisable.frame)
            assertEquals("USER 617",beforeDisable.modelMark)
            click("border-master-switch")
            assertNull(now.parameters.activeIndependentBorder)
            assertFalse(find("border-size:MF617").isEnabled)
            assertTrue(find("border-size:MF617").isSelected)
            click("border-master-switch")
            assertEquals(beforeDisable,now.parameters.activeIndependentBorder)
        }
    }

    @Test fun mediumThumbnailsShowBothRailsButMagnifyTheInk() {
        for(style in IndependentBorderTemplate.entries.filter { it.isMedium }) {
            val region=IndependentBorderPanel.detailBounds(style,720,50)
            assertEquals(50,region.height())
            assertTrue("crop should magnify lettering by at least 3x",region.width()<=240)
            assertTrue(region.left>=0 && region.right<=720)
        }
    }

    @Test fun customMarkNumberAndDateStayInInlinePanel() {
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        Robolectric.buildActivity(Activity::class.java).setup().use { host->
            val activity=host.get()
            activity.getSharedPreferences("independent-border-editor-ui",0).edit().clear().commit()
            var now=EditorUiState(
                photo=dev.filmroom.io.PhotoSource(java.io.File(activity.cacheDir,"panel"),"panel","image/jpeg",640,480,0),
                original=android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888))
            val panel=IndependentBorderPanel(activity,{now},{p,_,_->now=now.copy(parameters=p)},{})
            fun find(tag:String)=panel.create().all().first { it.tag==tag }
            fun click(tag:String){
                val view=find(tag)
                assertTrue("$tag must be enabled before click",view.isEnabled)
                if(view is Switch){
                    val before=view.isChecked
                    view.performClick() // CompoundButton can report false with only a checked-change listener.
                    assertNotEquals(before,view.isChecked)
                }else assertTrue("$tag handled click",view.performClick())
            }
            click("border-master-switch")
            click("border-inline-tool:MARK")
            val markPanel=panel.create()
            activity.setContentView(markPanel)
            val markInput=markPanel.all().first { it.tag=="border-mark-input" } as EditText
            markInput.clearFocus()
            assertTrue(markPanel.all().first { it.tag=="border-edit-mark" }.performClick())
            assertTrue(markInput.hasFocus())
            val markError=markPanel.all().first { it.tag=="border-inline-error" }
            markInput.setText("不支持")
            markInput.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
            assertEquals(View.VISIBLE,markError.visibility)
            assertNull(markInput.error)
            assertNull(now.parameters.activeIndependentBorder?.modelMark)
            markInput.setText("USER 400")
            assertEquals(View.GONE,markError.visibility)
            assertEquals("USER 400",now.parameters.activeIndependentBorder?.modelMark)
            click("border-inline-tool:FRAME")
            (find("border-frame-input") as EditText).setText("37")
            assertEquals(37,now.parameters.activeIndependentBorder?.frame)
            click("border-inline-tool:DATE")
            assertFalse(panel.create().all().any { it.tag=="border-inline-value" })
            val datePanel=panel.create()
            activity.setContentView(datePanel)
            assertFalse(datePanel.all().any { it is EditText })
            val dateSwitch = datePanel.findViewWithTag<Switch>("imprint-date-switch")
            dateSwitch.performClick()
            assertTrue(now.parameters.imprint.dateEnabled)
            val styles = datePanel.findViewWithTag<android.widget.RadioGroup>("imprint-style")
            assertEquals(4, styles.childCount)
            repeat(4) {
                val radio = styles.getChildAt(it) as android.widget.RadioButton
                assertNotNull(radio.compoundDrawables[3])
                radio.performClick()
                assertEquals(dev.filmroom.imprint.ImprintSettings.DATE_STYLES[it + 1], now.parameters.imprint.dateStyle)
            }
            assertEquals(View.GONE, datePanel.findViewWithTag<View>("imprint-placement").visibility)
            assertTrue(datePanel.findViewWithTag<Switch>("imprint-exposure-switch").isEnabled)
            datePanel.findViewWithTag<android.widget.Button>("imprint-date-value").performClick()
            val picker = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog() as android.app.DatePickerDialog
            picker.updateDate(2026, 11, 21)
            picker.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("2026-12-21 00:00:00", now.parameters.imprint.manualDateTime)
            assertEquals("photo", now.parameters.imprint.datePlacement)
            assertTrue(datePanel.findViewWithTag<View>("imprint-restore-capture").performClick())
            assertNull(now.parameters.imprint.manualDateTime)
        }
    }
}
