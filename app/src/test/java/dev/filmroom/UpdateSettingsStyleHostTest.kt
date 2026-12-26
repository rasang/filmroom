package dev.filmroom

import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.FilmroomPalette
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],qualifiers="w393dp-h852dp-mdpi")
class UpdateSettingsStyleHostTest {
 private fun all(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList())
 @Test fun lastCardKeepsAccentActionAndLogSharingUsesASecondaryActionInFourLanguages(){
  val app=RuntimeEnvironment.getApplication()
  try {for((lang,title) in listOf("zh" to "检测更新","en" to "Check for updates","ja" to "更新を確認","ko" to "업데이트 확인")){
   L10n.choose(app,lang)
   Robolectric.buildActivity(SettingsActivity::class.java).setup().use{host->
    val root=host.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    root.measure(View.MeasureSpec.makeMeasureSpec(393,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(852,View.MeasureSpec.EXACTLY));root.layout(0,0,393,852)
    val views=all(root);val content=views.single{it.tag=="settings-content"} as ViewGroup
    val update=views.single{it.tag=="settings-section:update"} as ViewGroup
    assertSame(update,content.getChildAt(content.childCount-1))
    assertEquals(listOf("settings-section:language","settings-section:photos","settings-section:history","settings-section:backup","settings-section:diagnostics","settings-section:update"),views.filter{(it.tag as? String)?.startsWith("settings-section:")==true}.map{it.tag})
    val check=views.single{it.tag=="check-updates"} as Button
    val diagnostics=views.single{it.tag=="settings-section:diagnostics"}
    assertTrue(all(diagnostics).single{it.tag=="settings-diagnostics-open"}.performClick())
    val popup=ShadowAlertDialog.getLatestAlertDialog()
    assertTrue(popup.isShowing)
    val sheet=requireNotNull(popup.window).decorView.findViewWithTag<View>("film-sheet")
    sheet.measure(View.MeasureSpec.makeMeasureSpec(393,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(852,View.MeasureSpec.AT_MOST))
    sheet.layout(0,0,393,sheet.measuredHeight)
    val logs=all(sheet).single{it.tag=="settings-log-share"} as Button
    assertEquals(title,check.text.toString());assertEquals(logs.textSize,check.textSize,0f)
    assertEquals(FilmroomPalette.onAccent,check.currentTextColor)
    assertEquals(FilmroomPalette.ink,logs.currentTextColor)
    val cb=check.background as GradientDrawable;val lb=logs.background as GradientDrawable
    assertEquals(FilmroomPalette.accent,cb.color!!.defaultColor)
    assertEquals(0xff343434.toInt(),lb.color!!.defaultColor)
    assertEquals(12f,cb.cornerRadius,0f);assertEquals(13f,lb.cornerRadius,0f)
    assertEquals(logs.minHeight,check.minHeight);assertTrue(check.height>=48);assertTrue(logs.height>=48)
    assertEquals(update.width-update.paddingLeft-update.paddingRight,check.width)
    assertEquals(sheet.width-sheet.paddingLeft-sheet.paddingRight,logs.width)
    val cp=check.layoutParams as LinearLayout.LayoutParams;val lp=logs.layoutParams as LinearLayout.LayoutParams
    assertEquals(lp.topMargin,cp.topMargin);assertEquals(lp.bottomMargin,cp.bottomMargin)
    assertTrue(check.width>0);assertTrue(update.top>diagnostics.bottom);assertEquals(0,check.layout.getEllipsisCount(0))
    assertEquals(0,logs.layout.getEllipsisCount(0))
   }
  }}finally{L10n.choose(app,"zh")}
 }
}
