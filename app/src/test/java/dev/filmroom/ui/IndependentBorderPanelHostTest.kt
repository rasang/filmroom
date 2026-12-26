package dev.filmroom.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import org.robolectric.shadows.ShadowAlertDialog
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.Switch
import dev.filmroom.EditorUiState
import dev.filmroom.border.Format135
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.MediumFormat
import dev.filmroom.io.PhotoSource
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
class IndependentBorderPanelHostTest {
    private fun EditorUiState.edit(next: dev.filmroom.model.EditorState) =
        copy(parameters = next, borderDrafts = draftsFor(next))

    private fun View.all():Sequence<View> = sequence {
        yield(this@all)
        if(this@all is ViewGroup)for(i in 0 until childCount)yieldAll(getChildAt(i).all())
    }

    private fun dialog() = (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).also { assertTrue(it.isShowing) }
    private fun field(tag: String) = dialog().window!!.decorView.findViewWithTag<View>(tag)
    private fun confirm() { dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick() }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk=[35])
    fun styleTrialFollowsFinishedRenderAndRefinementWithoutReopening() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val activity = host.get()
            activity.getSharedPreferences("independent-border-editor-ui", 0).edit().clear().commit()
            for (context in listOf(activity, activity.application)) {
                shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(
                    ActivityManager.MemoryInfo().apply {
                        availMem = 4096L * 1024 * 1024
                        totalMem = 8192L * 1024 * 1024
                        threshold = 128L * 1024 * 1024
                        lowMemory = false
                    })
            }
            fun pixels(color: Int) = Bitmap.createBitmap(200, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            val old = pixels(Color.RED)
            val flow = MutableStateFlow(EditorUiState(
                photo = PhotoSource(java.io.File(activity.cacheDir, "panel"), "panel", "image/jpeg", 200, 160, 22),
                original = old))
            val panel = IndependentBorderPanel(activity, { flow.value }, { flow.value = flow.value.edit(it) }, {},
                previewStates = flow)
            fun click(tag: String) = panel.create().findViewWithTag<View>(tag).performClick()
            click("border-master-switch")
            val previous = flow.value.parameters
            val current = previous.copy(brightness = .45f)
            flow.value = flow.value.copy(updating = true, previewRefining = true, rendered = old,
                renderedParameters = previous, parameters = current, compositionSource = old)
            click("border-style-preview")
            val main = shadowOf(Looper.getMainLooper())
            val preview = field("border-trial") as ImageView
            fun center(): Int? {
                val image = (preview.drawable as? BitmapDrawable)?.bitmap ?: return null
                return image.getPixel(image.width / 2, image.height / 2)
            }
            fun expectColor(color: Int) {
                repeat(400) {
                    main.idleFor(java.time.Duration.ofMillis(10))
                    assertNotEquals(Color.RED, center())
                    if (center() == color) return
                    Thread.sleep(10)
                }
                assertEquals(color, center())
            }
            fun publish(color: Int, refining: Boolean) {
                val frame = pixels(color)
                flow.value = flow.value.copy(updating = false, previewRefining = refining,
                    rendered = frame, renderedParameters = current, compositionSource = frame)
            }
            main.idleFor(java.time.Duration.ofMillis(150))
            assertEquals(1, flow.subscriptionCount.value)
            assertNull(center()) // Only the 135 artwork strip is shown while the editor recalculates.
            publish(Color.BLUE, refining = true)
            expectColor(Color.BLUE)
            field("border-template:02-line").performClick()
            expectColor(Color.BLUE)
            publish(Color.GREEN, refining = false)
            expectColor(Color.GREEN)
            assertEquals(current, flow.value.parameters)
            dialog().dismiss()
            main.idle()
            assertEquals(0, flow.subscriptionCount.value)
        }
    }

    private fun touchCapsule(view: View, xFraction: Float, cancel: Boolean = false) {
        val density = view.resources.displayMetrics.density
        val w = (104 * density).toInt()
        val h = (48 * density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        val time = SystemClock.uptimeMillis()
        fun send(action: Int) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, w * xFraction, h / 2f, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun tappingAnywhereOnEitherCapsuleTogglesExactlyOnceAndPickerRemainsADraft() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val activity = host.get()
            activity.getSharedPreferences("independent-border-editor-ui", 0).edit().clear().commit()
            var now = EditorUiState(photo = dev.filmroom.io.PhotoSource(java.io.File(activity.cacheDir, "panel"),
                "panel", "image/jpeg", 640, 480, 0), original = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888))
            var changes = 0
            val panel = IndependentBorderPanel(activity, { now }, { changes++; now = now.edit(it) }, {})
            fun view(tag: String): View {
                val root = panel.create()
                activity.setContentView(root)
                shadowOf(Looper.getMainLooper()).idle()
                return root.findViewWithTag(tag)
            }
            val keys = listOf("border-format-switch", "border-orientation-switch")
            for (key in keys) touchCapsule(view(key), .75f)
            assertEquals(0, changes)
            view("border-master-switch").performClick()
            view("border-next-frame").performClick()
            for (key in keys) {
                fun selected() = now.parameters.activeIndependentBorder!!.let {
                    if (key == "border-format-switch") it.style.isMedium else it.portrait
                }
                val start = changes
                touchCapsule(view(key), .25f, cancel = true)
                assertEquals(start, changes)
                for (x in listOf(.25f, .75f, .75f, .25f, .03f, .97f, .50f, .50f)) {
                    val before = selected()
                    val count = changes
                    touchCapsule(view(key), x)
                    assertEquals("$key at $x", count + 1, changes)
                    assertEquals(!before, selected())
                    assertEquals(30, now.parameters.activeIndependentBorder!!.displayedFrame)
                }
            }
            val before = now.parameters
            view("border-style-preview").performClick()
            touchCapsule(field("border-format-switch"), .25f)
            assertTrue(field("border-format:120").isSelected)
            assertEquals(before, now.parameters)
            dialog().cancel()
            assertEquals(before, now.parameters)
        }
    }

    @Test fun masterDisablesControlsAndSharesOrientationButKeepsFormatAndWhitePreference() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host->
            val activity=host.get()
            activity.getSharedPreferences("independent-border-editor-ui",0).edit().clear().commit()
            var now=EditorUiState(startupReady=true)
            val panel=IndependentBorderPanel(activity,{now},{p->now=now.edit(p)},{})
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
            fun verifyRows() {
                fun rowTags(tag: String) = find(tag).all().mapNotNull { it.tag as? String }
                    .filter { it in setOf("border-master-switch", "border-exposure", "border-size",
                        "border-white-holes", "border-format-switch", "border-orientation-switch") }.toList()
                assertEquals(listOf("border-master-switch", "border-exposure"), rowTags("border-switches"))
                assertEquals(listOf("border-format-switch", "border-orientation-switch", "border-white-holes"), rowTags("border-format-orientation"))
            }
            verifyRows()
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
            assertFalse(root().all().any { it.tag?.toString().orEmpty().startsWith("border-inline-tool") })
            val orientation = find("border-orientation-switch") as android.widget.RadioGroup
            assertEquals(2,orientation.childCount)
            assertTrue(orientation.getChildAt(0).isSelected)
            click("border-orientation:1")
            assertTrue(now.parameters.activeIndependentBorder!!.portrait)
            assertTrue(find("border-orientation:1").isSelected)
            click("border-format:120")
            verifyRows()
            assertTrue(find("border-orientation:1").isSelected)
            assertEquals(29,now.parameters.activeIndependentBorder!!.frame)
            val disabledHoles = find("border-white-holes") as Switch
            assertFalse(disabledHoles.isEnabled)
            assertFalse(disabledHoles.isChecked)
            assertEquals(.38f,disabledHoles.alpha,0f)
            val medium = now.parameters
            disabledHoles.performClick()
            assertEquals(medium,now.parameters)
            // A confirmed composition is rebound the next time the panel opens.
            now=now.copy(parameters=medium.selectIndependentBorder(
                medium.activeIndependentBorder!!.copy(mediumFormat=MediumFormat.MF617)))
            click("border-format:135")
            assertTrue(now.parameters.activeIndependentBorder!!.portrait)
            assertFalse(now.parameters.activeIndependentBorder!!.whiteHoles)
            click("border-master-switch")
            assertNull(now.parameters.activeIndependentBorder)
            assertFalse(find("border-orientation-switch").isEnabled)
            click("border-master-switch")
            assertTrue(now.parameters.activeIndependentBorder!!.portrait)
            assertFalse(now.parameters.activeIndependentBorder!!.whiteHoles)
            assertEquals(IndependentBorderTemplate.SOLID_SQUARES_135,now.parameters.activeIndependentBorder!!.style)
            click("border-format:120")
            assertEquals(MediumFormat.MF617,now.parameters.activeIndependentBorder!!.mediumFormat)
            assertTrue(now.parameters.activeIndependentBorder!!.portrait)
            click("border-edit-mark")
            field("border-custom-mark").performClick()
            (field("border-mark-input") as EditText).setText("USER 617")
            confirm()
            click("border-edit-frame")
            (field("border-frame-input") as EditText).setText("37")
            confirm()
            val beforeDisable=now.parameters.activeIndependentBorder!!
            assertTrue(beforeDisable.portrait)
            assertEquals(37,beforeDisable.frame)
            assertEquals("USER 617",beforeDisable.modelMark)
            click("border-master-switch")
            assertNull(now.parameters.activeIndependentBorder)
            assertFalse(find("border-white-holes").isEnabled)
            val disabledLabel=find("border-frame-label")
            assertFalse(disabledLabel.isEnabled)
            assertEquals(.38f,disabledLabel.alpha,0f)
            for (tag in listOf("border-edit-frame","border-previous-frame","border-next-frame","border-edit-mark")) {
                assertEquals(disabledLabel.alpha,find(tag).alpha,0f)
            }
            assertTrue(root().all().none { it.tag=="border-size" })
            click("border-master-switch")
            assertEquals(1f,find("border-frame-label").alpha,0f)
            assertTrue(find("border-frame-label").isEnabled)
            assertEquals(beforeDisable,now.parameters.activeIndependentBorder)
            click("border-format:135")
            assertEquals(37,now.parameters.activeIndependentBorder!!.frame)
            click("border-next-frame")
            click("border-format:120")
            assertEquals(beforeDisable.copy(frame=38),now.parameters.activeIndependentBorder)
        }
    }

    @Test fun formatPickerUsesCurrentOrientationEvenAfterRestartWithOppositeSavedDrafts() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val activity = host.get()
            activity.getSharedPreferences("independent-border-editor-ui", 0).edit().clear().commit()
            var now = EditorUiState(photo = dev.filmroom.io.PhotoSource(java.io.File(activity.cacheDir, "panel"),
                "panel", "image/jpeg", 640, 480, 0), original = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888))
            fun panel() = IndependentBorderPanel(activity, { now }, { now = now.edit(it) }, {})
            var ui = panel()
            fun click(tag: String) { ui.create().findViewWithTag<View>(tag).performClick() }
            fun active() = checkNotNull(now.parameters.activeIndependentBorder)
            click("border-master-switch")
            click("border-white-holes")
            click("border-format:120")
            now=now.copy(parameters=now.parameters.selectIndependentBorder(active().copy(mediumFormat=MediumFormat.MF617)))
            click("border-orientation:1")
            val portrait = active()
            assertTrue(portrait.portrait)

            ui = panel()
            click("border-style-preview")
            field("border-format:135").performClick()
            dialog().cancel()
            assertEquals(portrait, active())
            click("border-style-preview")
            field("border-format:135").performClick()
            field("border-template:02-line").performClick()
            assertTrue(dialog().isShowing)
            confirm()
            assertTrue(active().portrait)
            assertFalse(active().whiteHoles)
            click("border-orientation:0")
            assertFalse(active().portrait)

            ui = panel()
            click("border-style-preview")
            field("border-format:120").performClick()
            confirm()
            assertEquals(portrait.copy(portrait = false), active())
            click("border-format:135")
            assertFalse(active().portrait)
            assertEquals(IndependentBorderTemplate.COLOR_LINES_135, active().style)
        }
    }

    @Test fun freshSessionIgnoresOldMarksAndFrameSizesButKeepsStyleAndNumber() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val activity = host.get()
            val prefs = activity.getSharedPreferences("independent-border-editor-ui",0)
            val old135 = IndependentBorderSelection.Template(IndependentBorderTemplate.COLOR_LINES_135,
                frame = 42, modelMark = "OLD MANUAL", whiteHoles = false, format135 = Format135.HALF)
            val old120 = IndependentBorderSelection.Template(IndependentBorderTemplate.SINGLE_RAIL_120,
                frame = 42, modelMark = "", mediumFormat = MediumFormat.MF617)
            for (medium in listOf(false,true)) {
                prefs.edit().clear().putString("135",old135.json().toString()).putString("120",old120.json().toString())
                    .putBoolean("last_medium",medium).commit()
                var now = EditorUiState(photo = dev.filmroom.io.PhotoSource(java.io.File(activity.cacheDir,"new"),
                    "new","image/jpeg",640,480,0), original = android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888))
                val ui = IndependentBorderPanel(activity, { now }, { now = now.edit(it) }, {})
                fun click(tag:String) { ui.create().findViewWithTag<View>(tag).performClick() }
                click("border-master-switch")
                val standard = old135.copy(modelMark = null, format135 = Format135.STANDARD)
                val sixSeven = old120.copy(modelMark = null, mediumFormat = MediumFormat.MF67)
                assertEquals(if (medium) sixSeven else standard, now.parameters.activeIndependentBorder)
                click("border-edit-mark")
                field("border-custom-mark").performClick()
                (field("border-mark-input") as EditText).setText("NEW")
                confirm()
                click(if (medium) "border-format:135" else "border-format:120")
                assertEquals((if (medium) standard else sixSeven).copy(modelMark = "NEW"),
                    now.parameters.activeIndependentBorder)
                for (key in listOf("135","120")) {
                    val saved = org.json.JSONObject(prefs.getString(key,null)!!)
                    assertFalse(saved.has("modelMark"))
                    assertFalse(saved.has("shortMark"))
                    assertFalse(saved.has("format135"))
                    if (key == "120") assertEquals("MF67", saved.getString("mediumFormat"))
                }
            }
        }
    }

    @Test fun manualAndClearedMarksTravelWithTheFrameAndResetRestoresPerGaugeDefaults() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val activity = host.get()
            activity.getSharedPreferences("independent-border-editor-ui", 0).edit().clear().commit()
            var now = EditorUiState(photo = dev.filmroom.io.PhotoSource(java.io.File(activity.cacheDir, "panel"),
                "panel", "image/jpeg", 640, 480, 0), original = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888))
            now = now.copy(parameters = now.parameters.copy(filmStock = "kodak_ektachrome_400x"))
            fun panel() = IndependentBorderPanel(activity, { now }, { now = now.edit(it) }, {})
            var ui = panel()
            fun click(tag: String) { ui.create().findViewWithTag<View>(tag).performClick() }
            fun edit(value: String?) {
                click("border-edit-mark")
                if (value == null) field("border-restore-original-mark").performClick()
                else if (value.isEmpty()) field("border-hide-mark").performClick()
                else {
                    field("border-custom-mark").performClick()
                    (field("border-mark-input") as EditText).setText(value)
                }
                confirm()
            }
            fun checkMark(raw: String?, drawn: String) {
                assertEquals(raw, now.parameters.activeIndependentBorder!!.modelMark)
                assertEquals(drawn, now.parameters.resolvedIndependentBorder!!.modelMark)
            }
            click("border-master-switch")
            checkMark(null, "KODAK 5075 EPL")
            edit("MY ROLL")
            click("border-format:120")
            checkMark("MY ROLL", "MY ROLL")
            edit("SECOND")
            click("border-style-preview")
            field("border-format:135").performClick()
            field("border-template:02-line").performClick()
            assertTrue(dialog().isShowing)
            confirm()
            checkMark("SECOND", "SECOND")
            edit("")
            click("border-master-switch")
            ui = panel()
            click("border-master-switch")
            click("border-format:120")
            checkMark("", "")
            edit(null)
            checkMark(null, "KODAK EPL 6075")
            click("border-format:135")
            checkMark(null, "KODAK 5075 EPL")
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

    @Test fun openingClearingAndRestoringUsesTheSameMainTextAsTheActiveGauge() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val activity = host.get()
            activity.getSharedPreferences("independent-border-editor-ui", 0).edit().clear().commit()
            var now = EditorUiState(photo = dev.filmroom.io.PhotoSource(java.io.File(activity.cacheDir, "panel"),
                "panel", "image/jpeg", 640, 480, 0), original = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888))
            val panel = IndependentBorderPanel(activity, { now }, { now = now.edit(it) }, {})
            fun click(tag: String) { panel.create().findViewWithTag<View>(tag).performClick() }
            fun value() = panel.create().findViewWithTag<android.widget.TextView>("border-mark-value").text.toString()
            fun input() = field("border-mark-input") as EditText
            now = now.copy(parameters = now.parameters.copy(filmStock = "fujifilm_pro_400h"))
            click("border-master-switch")
            assertEquals("PRO400H", value())
            click("border-style-preview")
            field("border-format:120").performClick()
            field("border-template:10-mplate").performClick()
            assertTrue(dialog().isShowing)
            confirm()
            assertEquals("PRO400H", value())
            click("border-edit-mark")
            assertEquals("PRO400H", input().text.toString())
            field("border-hide-mark").performClick()
            confirm()
            now = now.copy(parameters = now.parameters.copy(filmStock = "kodak_kodachrome_64"))
            assertEquals("", now.parameters.resolvedIndependentBorder!!.modelMark)
            click("border-edit-mark")
            field("border-restore-original-mark").performClick()
            assertEquals("KODAK PKR 6033", input().text.toString())
            confirm()
            assertEquals("KODAK PKR 6033", value())
            assertEquals("", now.parameters.resolvedIndependentBorder!!.shortMark)
            now = now.copy(parameters = now.parameters.copy(filmStock = "kodak_ektachrome_400x"))
            assertEquals("KODAK EPL 6075", value())
            click("border-format:135")
            assertEquals("KODAK 5075 EPL", value())
        }
    }

    @Test fun editsValidateBeforeApplyingAndCanBeCancelledOrReset() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val activity = host.get()
            activity.getSharedPreferences("independent-border-editor-ui",0).edit().clear().commit()
            var now = EditorUiState(photo=dev.filmroom.io.PhotoSource(java.io.File(activity.cacheDir,"panel"),
                "panel","image/jpeg",640,480,0), original=android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888))
            var dateCount = 0
            val panel=IndependentBorderPanel(activity,{now},{now=now.edit(it)},{dateCount++})
            fun click(tag:String) { panel.create().findViewWithTag<View>(tag).performClick() }
            click("border-date-preview")
            assertEquals(1,dateCount)
            click("border-master-switch")
            click("border-edit-mark")
            val stock = "KODAK PORTRA 400"
            assertEquals(stock,(field("border-mark-input") as EditText).text.toString())
            assertTrue(dialog().window!!.decorView.all().none { it is Switch })
            confirm()
            assertNull(now.parameters.activeIndependentBorder?.modelMark)
            click("border-edit-mark")
            field("border-custom-mark").performClick()
            val input = field("border-mark-input") as EditText
            input.setText("不支持")
            confirm()
            assertEquals(View.VISIBLE,field("border-inline-error").visibility)
            assertNull(now.parameters.activeIndependentBorder?.modelMark)
            input.setText("TEST 400")
            assertEquals(View.GONE,field("border-inline-error").visibility)
            confirm()
            assertEquals("TEST 400",now.parameters.activeIndependentBorder?.modelMark)
            click("border-edit-mark")
            field("border-restore-original-mark").performClick()
            assertEquals(stock,(field("border-mark-input") as EditText).text.toString())
            dialog().cancel()
            assertEquals("TEST 400",now.parameters.activeIndependentBorder?.modelMark)
            click("border-edit-mark")
            (field("border-mark-input") as EditText).text.clear()
            confirm()
            assertTrue(dialog().isShowing)
            assertEquals(View.VISIBLE,field("border-inline-error").visibility)
            field("border-hide-mark").performClick()
            confirm()
            assertEquals("",now.parameters.activeIndependentBorder?.modelMark)
            click("border-edit-mark")
            assertTrue((field("border-mark-input") as EditText).text.isEmpty())
            field("border-restore-original-mark").performClick()
            assertEquals(stock,(field("border-mark-input") as EditText).text.toString())
            assertEquals("",now.parameters.activeIndependentBorder?.modelMark)
            confirm()
            assertNull(now.parameters.activeIndependentBorder?.modelMark)
            click("border-edit-mark")
            field("border-hide-mark").performClick()
            confirm()
            now=now.copy(parameters=now.parameters.copy(filmStock="kodak_portra_160"))
            assertEquals("",now.parameters.resolvedIndependentBorder!!.modelMark)
            click("border-edit-mark")
            field("border-restore-original-mark").performClick()
            assertEquals("KODAK PORTRA 160",(field("border-mark-input") as EditText).text.toString())
            confirm()
            now=now.copy(parameters=now.parameters.copy(filmStock="kodak_portra_400"))
            assertEquals(stock,now.parameters.resolvedIndependentBorder!!.modelMark)
            click("border-edit-frame")
            val number = field("border-frame-input") as EditText
            number.setText("00")
            confirm()
            assertEquals(View.VISIBLE,field("border-inline-error").visibility)
            number.setText("99")
            confirm()
            click("border-next-frame")
            assertEquals(99,now.parameters.activeIndependentBorder?.frame)
            click("border-previous-frame")
            assertEquals(98,now.parameters.activeIndependentBorder?.frame)
            click("border-edit-frame")
            field("border-reset-frame").performClick()
            confirm()
            assertNull(now.parameters.activeIndependentBorder?.frame)
            click("border-previous-frame")
            click("border-style-preview")
            field("border-format:120").performClick()
            assertNull(dialog().window!!.decorView.findViewWithTag<View>("border-size:MF617"))
            dialog().cancel()
            assertFalse(now.parameters.activeIndependentBorder!!.style.isMedium)
            assertEquals(28,now.parameters.activeIndependentBorder!!.frame)
            click("border-style-preview")
            field("border-format:120").performClick()
            field("border-template:09-both").performClick()
            assertTrue(dialog().isShowing)
            confirm()
            assertEquals(MediumFormat.MF67,now.parameters.activeIndependentBorder!!.mediumFormat)
            assertEquals(28,now.parameters.activeIndependentBorder!!.frame)
            click("border-next-frame")
            click("border-style-preview")
            field("border-format:135").performClick()
            confirm()
            assertEquals(29,now.parameters.activeIndependentBorder!!.frame)
        }
    }
}
