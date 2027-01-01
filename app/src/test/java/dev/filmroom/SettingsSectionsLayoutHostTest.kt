package dev.filmroom

import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import dev.filmroom.i18n.L10n
import dev.filmroom.model.EditorPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File

/** Real SettingsActivity native view drawing on host; not a phone screenshot or touch-performance test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],qualifiers="w393dp-h852dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSectionsLayoutHostTest {
    private fun all(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList())
    private fun layout(root:View,w:Int,h:Int){root.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));root.layout(0,0,w,h)}
    private fun capture(root:View,w:Int,h:Int,name:String){
        val out=File(System.getenv("FILMROOM_SETTINGS_SECTIONS_QA_DIR") ?: "build/ui-host-renders/settings-sections").apply{mkdirs()}
        val bitmap=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap));File(out,"$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
    }
    @Test fun sectionsRemainReadableAlignedAndScrollableInEveryLanguageAndSize(){
        val app=RuntimeEnvironment.getApplication()
        try{for(language in L10n.supported)for(font in listOf(1f,2f))for((w,h) in listOf(320 to 740,393 to 852,800 to 393)){
            RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-${if(w>h)"land" else "port"}-mdpi")
            RuntimeEnvironment.setFontScale(font);L10n.choose(app,language)
            Robolectric.buildActivity(SettingsActivity::class.java).setup().use{c->
                val a=c.get();val root=a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                layout(root,w,h);layout(root,w,h)
                fun tagged(tag:String)=all(root).single{it.tag==tag}
                val scroll=tagged("settings-scroll") as ScrollView
                val content=tagged("settings-content") as ViewGroup
                val cards=all(root).filter{(it.tag as? String)?.startsWith("settings-section:")==true}
                assertEquals(listOf("settings-section:language","settings-section:photos","settings-section:history","settings-section:backup","settings-section:diagnostics","settings-section:update"),cards.map{it.tag})
                val languageRow=tagged("language-setting")
                val nativeName=L10n.nativeNames[L10n.supported.indexOf(language)]
                assertEquals(listOf(a.getString(R.string.review_language),nativeName),
                    all(languageRow).filterIsInstance<TextView>().map{it.text.toString()})
                assertEquals(L10n.multilingualTitle+" · "+nativeName,languageRow.contentDescription.toString())
                for((previous,nextKey) in listOf(cards[0] to "photos",cards[1] to "history",cards[2] to "backup",cards[3] to "diagnostics")){
                    val heading=tagged("settings-heading:$nextKey")
                    assertTrue(heading.isShown)
                    val next=if (heading.parent===content) heading else tagged("settings-section:$nextKey")
                    val spacing=if (heading.parent===content) 24 else 12
                    assertTrue("Groups retain visible breathing space",next.top-previous.bottom>=spacing)
                }
                val history=tagged("settings-section:history") as ViewGroup
                assertSame("Backup directly follows history without a redundant reminder",
                    tagged("settings-section:backup"),content.getChildAt(content.indexOfChild(history)+1))
                for(key in listOf("single-delete-mode","clear-history-mode")){
                    val setting=tagged("history-setting:$key")
                    val value=tagged("history-value:$key") as TextView
                    assertSame("Both independently saved choices belong to history",history,setting.parent)
                    assertTrue("History targets remain at least 48dp",setting.height>=48)
                    assertTrue("Each history preference has a visible value",value.text.isNotBlank())
                    assertTrue("History controls stay inside their card",setting.left>=0 && setting.right<=history.width)
                }
                val dividers=all(root).filter{it.tag=="settings-divider"}
                assertTrue("Fine rules separate preference rows and log detail",dividers.size>=2)
                dividers.forEach{assertEquals(1,it.height);assertTrue(it.width>0)}
                val preferenceRows=all(root).filter{it.tag=="settings-preference-row"}.map{it as ViewGroup}
                // The swipe preference is offered only in the one-pane phone layout.
                val expectedTitles = buildList {
                    add(a.getString(R.string.text_2413c386102e))
                    add(a.getString(R.string.text_7daa923cc7e5))
                    if (w < 600 && w <= h) add(a.getString(R.string.bp_swipe))
                }
                assertEquals(expectedTitles, preferenceRows.map { row ->
                    row.findViewWithTag<TextView>("settings-preference-title").text.toString()
                })
                preferenceRows.forEachIndexed{index,row->
                    val labels=row.getChildAt(0);val toggle=row.getChildAt(row.childCount-1) as Switch
                    if(index==0){
                        val info=tagged("settings-reset-info")
                        assertSame(row,info.parent)
                        assertTrue("Reset help precedes the switch",labels.right<=info.left && info.right<=toggle.left)
                        assertTrue(info.width>=48 && info.height>=48)
                    }
                    assertTrue("Descriptions cannot overlap switches",labels.right<=toggle.left)
                    assertTrue(toggle.right<=row.width);assertTrue(toggle.width>=48);assertTrue(toggle.height>=48)
                    assertEquals("Switches align at the trailing edge", row.width, toggle.right)
                }
                val prefix="$language-${w}x${h}-font$font"
                capture(root,w,h,"$prefix-top")
                assertTrue("Content remains scrollable rather than shrinking",content.height>scroll.height)
                val scrollXY=IntArray(2);scroll.getLocationInWindow(scrollXY)
                scroll.scrollTo(0,(content.height-scroll.height).coerceAtLeast(0))
                val updateButton=tagged("check-updates") as Button
                val updateXY=IntArray(2);updateButton.getLocationInWindow(updateXY)
                assertTrue("Update action fully reachable",updateXY[1]>=scrollXY[1]&&updateXY[1]+updateButton.height<=scrollXY[1]+scroll.height)
                capture(root,w,h,"$prefix-bottom")
                assertTrue(all(root).none { it.tag=="settings-log-share" || it.tag=="backup-export" })
                fun open(key:String):View {
                    val entry=tagged("settings-$key-open")
                    val bounds=android.graphics.Rect(0,0,entry.width,entry.height)
                    content.offsetDescendantRectToMyCoords(entry,bounds)
                    scroll.scrollTo(0,(bounds.bottom-scroll.height).coerceAtLeast(0))
                    val xy=IntArray(2); entry.getLocationInWindow(xy)
                    assertTrue("$key entry fully reachable",xy[1]>=scrollXY[1] && xy[1]+entry.height<=scrollXY[1]+scroll.height)
                    assertTrue(entry.height>=48 && entry.performClick())
                    val popup=ShadowAlertDialog.getLatestAlertDialog()
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(250))
                    assertTrue(popup.isShowing)
                    val panel=requireNotNull(popup.window).decorView.findViewWithTag<View>("film-sheet")
                    return panel
                }
                fun measurePanel(panel:View) {
                    val width=if(w>580)560 else w
                    panel.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.AT_MOST))
                    panel.layout(0,0,width,panel.measuredHeight)
                    assertTrue(panel.height in 1..h)
                }
                fun readable(target:View){all(target).filterIsInstance<TextView>().filter{it.isShown&&it.text.isNotEmpty()}.forEach{v->
                    val textLayout=v.layout ?: error("Text has not been laid out: ${v.text}")
                    for(line in 0 until textLayout.lineCount){
                        assertEquals("No ellipsis: $language/$font/$w ${v.text}",0,textLayout.getEllipsisCount(line))
                        if(textLayout.getLineWidth(line)>textLayout.width+1){
                            val out=File(System.getenv("FILMROOM_SETTINGS_SECTIONS_QA_DIR") ?: "build/ui-host-renders/settings-sections").apply{mkdirs()}
                            File(out,"wrap-space-evidence.txt").appendText("$prefix line=$line raw=${textLayout.getLineWidth(line)} visible=${textLayout.getLineMax(line)} width=${textLayout.width} text=[${v.text.subSequence(textLayout.getLineStart(line),textLayout.getLineEnd(line))}]\n")
                        }
                        // getLineWidth includes a trailing wrap-space; getLineMax measures visible content.
                        assertTrue("No horizontal glyph clipping: $language/$font/$w line=$line max=${textLayout.getLineMax(line)} raw=${textLayout.getLineWidth(line)} width=${textLayout.width} text=${v.text}",textLayout.getLineMax(line)<=textLayout.width+1)
                    }
                    assertTrue("No vertical clipping: $language/$font/$w ${v.text}",textLayout.getLineBottom(textLayout.lineCount-1)<=v.height-v.compoundPaddingTop-v.compoundPaddingBottom+1)
                }}
                readable(root)
                val backup=open("backup")
                measurePanel(backup);readable(backup)
                assertEquals(listOf("backup-export","backup-import"),all(backup).filter{it.tag=="backup-export" || it.tag=="backup-import"}.map{it.tag})
                capture(backup,backup.width,backup.height,"$prefix-backup")
                val scope=all(backup).filterIsInstance<TextView>().single { it.text.toString()==a.getString(R.string.backup_description) }
                val more=all(backup).single { it.contentDescription==a.getString(R.string.backup_title)+" · "+a.getString(R.string.review_more) }
                assertFalse(scope.isShown)
                more.performClick();measurePanel(backup)
                assertTrue(scope.isShown);readable(backup)
                more.performClick()
                assertFalse(scope.isShown)
                ShadowAlertDialog.getLatestAlertDialog().cancel()
                shadowOf(Looper.getMainLooper()).idle()
                val diagnostics=open("diagnostics")
                measurePanel(diagnostics)
                fun diagnostic(tag:String)=all(diagnostics).single { it.tag==tag }
                // Empty EditText.text does not expose hint glyph bounds: inspect its actual hint layout.
                val input=all(diagnostics).filterIsInstance<android.widget.EditText>().single()
                val range=all(diagnostics).filterIsInstance<RadioGroup>().single()
                val choices=all(range).filterIsInstance<RadioButton>()
                assertEquals(listOf(5,15,30).map { a.getString(R.string.review_minutes,it) } + a.getString(R.string.review_custom),
                    choices.map{it.text.toString()})
                if (font==1f) assertEquals(RadioGroup.HORIZONTAL,range.orientation)
                choices[1].performClick()
                assertEquals(View.GONE,input.visibility)
                choices.last().performClick()
                measurePanel(diagnostics)
                assertTrue(input.isShown && input.isEnabled)
                assertEquals("1–1440",input.hint.toString())
                val hintLayout=TextView::class.java.getDeclaredField("mHintLayout").apply{isAccessible=true}.get(input) as android.text.Layout
                assertEquals("Range hint stays on one line",1,hintLayout.lineCount)
                assertEquals(0,hintLayout.getEllipsisCount(0))
                assertTrue("Hint glyphs cannot clip at $language/$font/$w",hintLayout.getLineMax(0)<=input.width-input.compoundPaddingLeft-input.compoundPaddingRight+1)
                assertTrue("Hint height cannot clip",hintLayout.getLineBottom(0)<=input.height-input.compoundPaddingTop-input.compoundPaddingBottom+1)
                readable(diagnostics)
                choices.first().performClick(); measurePanel(diagnostics)
                assertFalse(input.isShown)
                assertEquals(View.GONE,diagnostic("settings-log-notes").visibility)
                assertEquals(View.VISIBLE,diagnostic("settings-log-summary").visibility)
                val share=diagnostic("settings-log-share") as Button
                fun verifyShareReachable() {
                    val viewport=all(diagnostics).filterIsInstance<ScrollView>().single()
                    viewport.scrollTo(0, (viewport.getChildAt(0).height-viewport.height).coerceAtLeast(0))
                    val bounds=android.graphics.Rect(0,0,share.width,share.height)
                    (diagnostics as ViewGroup).offsetDescendantRectToMyCoords(share,bounds)
                    assertTrue("TXT action fully reachable",bounds.top>=viewport.top && bounds.bottom<=viewport.bottom && share.height>=48)
                }
                verifyShareReachable()
                capture(diagnostics,diagnostics.width,diagnostics.height,"$prefix-logs")
                diagnostic("settings-log-notes-toggle").performClick();measurePanel(diagnostics)
                assertEquals(View.VISIBLE,diagnostic("settings-log-notes").visibility)
                readable(diagnostics);verifyShareReachable()
                capture(diagnostics,diagnostics.width,diagnostics.height,"$prefix-details")
            }
        }}finally{RuntimeEnvironment.setFontScale(1f);RuntimeEnvironment.setQualifiers("w393dp-h852dp-mdpi");L10n.choose(app,"zh")}
    }
    @Test fun preferenceClicksAndExpandedNotesSurviveRecreationWithoutChangingOtherSettings(){
        val app=RuntimeEnvironment.getApplication();L10n.choose(app,"zh")
        val prefs=EditorPreferences(app);val reset=prefs.resetOnImport;val restore=prefs.restoreLastPhoto
        val swipe = app.batchSwipeEnabled
        try{Robolectric.buildActivity(SettingsActivity::class.java).setup().use{c->
            fun root()=c.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val rows=all(root()).filter{it.tag=="settings-preference-row"}.map{it as ViewGroup}
            val resetInfo=all(rows[0]).single { it.tag=="settings-reset-info" }
            val brief=all(rows[0]).filterIsInstance<TextView>().single { it.tag=="settings-preference-description" }
            assertEquals(c.get().getString(R.string.review_reframe),brief.text.toString())
            assertTrue(all(rows[1]).none { it.tag=="settings-preference-description" })
            val rules=c.get().getString(R.string.text_712623100497)
            assertFalse(all(root()).filterIsInstance<TextView>().any { it.text.toString()==rules })
            resetInfo.performClick()
            val help=ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(help.isShowing)
            assertTrue(all(requireNotNull(help.window).decorView).filterIsInstance<TextView>().any { it.text.toString()==rules })
            assertEquals(reset,prefs.resetOnImport)
            assertEquals(restore,prefs.restoreLastPhoto)
            help.cancel()
            assertFalse(help.isShowing)
            rows[0].getChildAt(0).performClick();assertEquals(!reset,prefs.resetOnImport);assertEquals(restore,prefs.restoreLastPhoto)
            (rows[1].getChildAt(1) as Switch).performClick();assertEquals(!restore,prefs.restoreLastPhoto)
            all(root()).single{it.tag=="settings-diagnostics-open"}.performClick()
            val logDialog=ShadowAlertDialog.getLatestAlertDialog()
            all(requireNotNull(logDialog.window).decorView).single{it.tag=="settings-log-notes-toggle"}.performClick()
            c.recreate()
            shadowOf(Looper.getMainLooper()).idle()
            val restored=ShadowAlertDialog.getLatestAlertDialog()
            assertNotSame(logDialog,restored);assertTrue(restored.isShowing)
            assertEquals(View.VISIBLE,all(requireNotNull(restored.window).decorView).single{it.tag=="settings-log-notes"}.visibility)
            val switches = all(root()).filterIsInstance<Switch>()
            assertEquals(listOf(!reset, !restore, swipe), switches.map { it.isChecked })
            assertEquals(c.get().getString(R.string.bp_swipe), switches.last().contentDescription)
            assertEquals(swipe, app.batchSwipeEnabled)
        }}finally{prefs.resetOnImport=reset;prefs.restoreLastPhoto=restore}
    }

    @Test fun diagnosticsShortcutOpensTheSamePanelAndOnlySharesAfterAnExplicitTap(){
        val app=RuntimeEnvironment.getApplication()
        L10n.choose(app,"zh")
        // Robolectric can preserve the process singleton across different application
        // sandboxes. A report owned by another cache directory must never be shared.
        val diagnostic=dev.filmroom.diagnostics.Diagnostics
        val shares=diagnostic.javaClass.getDeclaredField("sharesDirectory").apply { isAccessible=true }
        if(shares.get(diagnostic)!=File(app.cacheDir,"diagnostic-shares")) {
            diagnostic.javaClass.getDeclaredField("store").apply { isAccessible=true }.set(diagnostic,null)
        }
        diagnostic.initialize(app)
        val intent=Intent(app,SettingsActivity::class.java).putExtra("showDiagnostics",true)
        Robolectric.buildActivity(SettingsActivity::class.java,intent).setup().use { c ->
            val activity=c.get()
            val panel=ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(panel.isShowing)
            val children=all(requireNotNull(panel.window).decorView)
            children.filterIsInstance<RadioButton>().single { it.text.toString()==activity.getString(R.string.review_minutes,5) }.performClick()
            assertNull(shadowOf(activity).nextStartedActivity)
            val share=children.single { it.tag=="settings-log-share" }
            share.performClick()
            val deadline=System.nanoTime()+10_000_000_000L
            while(!share.isEnabled && System.nanoTime()<deadline){
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
                Thread.sleep(5)
            }
            assertTrue(share.isEnabled)
            val chooser=requireNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(Intent.ACTION_CHOOSER,chooser.action)
            val send=requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_SEND,send.action)
            assertEquals("text/plain",send.type)
            assertEquals(activity.getString(R.string.text_22a603ffe91d,5),send.getStringExtra(Intent.EXTRA_SUBJECT))
            val uri=requireNotNull(send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM))
            assertEquals(activity.packageName+".diagnostics",uri.authority)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,send.flags)
            assertEquals(uri,send.clipData!!.getItemAt(0).uri)
        }
    }
}
