package dev.filmroom.ui

import org.junit.Assert.*
import org.junit.Test

class FilmPickerGesturesTest {
    @Test fun compactHorizontalLockWinsEvenIfFingerDriftsUp() {
        val g=FilmPickerGestures(10f,44f)
        g.begin(50f,100f)
        assertEquals(0f,g.compactDistance(80f,95f),.1f)
        assertFalse(g.expand(92f,28f))
    }

    @Test fun compactRequiresDeliberateUpwardDistance() {
        val g=FilmPickerGestures(10f,44f)
        g.begin(25f,105f)
        assertEquals(10f,g.compactDistance(28f,85f),.1f)
        assertFalse(g.expand(29f,65f))
        assertFalse(g.expand(29f,57f))
        assertTrue(g.expand(29f,49f))
        g.begin(25f,105f)
        assertFalse(g.expand(25f,160f))
    }

    @Test fun reachingTopDoesNotDismissUntilThereIsAdditionalPull() {
        val g=FilmPickerGestures(10f,70f)
        g.begin(50f,60f,false)
        assertEquals(0f,g.expandedDistance(50f,150f,false),.1f)
        assertEquals(0f,g.expandedDistance(50f,175f,true),.1f)
        assertFalse(g.dismiss())
        assertEquals(65f,g.expandedDistance(50f,240f,true),.1f)
        assertFalse(g.dismiss())
        assertEquals(74f,g.expandedDistance(50f,249f,true),.1f)
        assertTrue(g.dismiss())
    }

    @Test fun beginningAtTopWorksAndReversingCancelsThePull() {
        val g=FilmPickerGestures(10f,70f)
        g.begin(52f,65f,true)
        assertEquals(76f,g.expandedDistance(51f,141f,true),.1f)
        assertTrue(g.dismiss())
        assertEquals(60f,g.expandedDistance(51f,125f,true),.1f)
        assertFalse(g.dismiss())
        assertEquals(0f,g.expandedDistance(51f,60f,true),.1f)
        assertFalse(g.dismiss())
    }
    @Test fun selectionCentersMiddleAndClampsToRealStripEdges() {
        val viewport=360
        val card=108
        val pitch=144
        val content=5*pitch
        assertEquals(0,FilmPickerMotion.compactSelectionScroll(viewport,content,0,card))
        val middle=FilmPickerMotion.compactSelectionScroll(viewport,content,2*pitch,card)
        assertEquals(viewport/2,2*pitch+card/2-middle)
        assertEquals(content-viewport,FilmPickerMotion.compactSelectionScroll(viewport,content,4*pitch,card))
        assertEquals(0,FilmPickerMotion.compactSelectionScroll(viewport,card,0,card))
        assertEquals(0,FilmPickerMotion.compactSelectionScroll(viewport,2*pitch,pitch,card))
        val odd=FilmPickerMotion.compactSelectionScroll(viewport,content,2*pitch,107)
        assertTrue(kotlin.math.abs(2*pitch+107/2f-odd-viewport/2f)<=.5f)
    }

    @Test fun progressAndBlurStartAtZeroFollowTheFingerAndWeakenTowardTheTop() {
        val points=(0..5).map{FilmPickerMotion.dragProgress(it*40f,200f)}
        assertEquals(listOf(0f,.2f,.4f,.6f,.8f,1f),points)
        for (medium in listOf(false,true)) {
            fun weight(p:Float,y:Float,edge:Float)=FilmPickerMotion.blurAt(p,y,edge,medium)
            assertEquals(0f,weight(1f,180f,0f),0f) // Fully covered: no exposed editor.
            assertEquals(0f,weight(.7f,0f,360f),0f) // Top genuinely stays sharp.
            for (y in listOf(72f,180f,360f)) {
                assertEquals(0f,weight(0f,y,360f),0f)
                assertEquals(0f,weight(.0001f,y,360f),.0001f)
                assertEquals(.4f*weight(1f,y,360f),weight(.4f,y,360f),.0001f)
                assertTrue(weight(.7f,y,360f)>weight(.4f,y,360f))
            }
            assertTrue(weight(.5f,72f,360f)<weight(.5f,180f,360f))
            assertTrue(weight(.5f,180f,360f)<weight(.5f,360f,360f))
            assertEquals(.5f,weight(.5f,180f,180f),.0001f) // Strongest just above the moving edge.
            assertEquals(weight(.5f,90f,180f),weight(.5f,180f,360f),.0001f)
            val reversed = listOf(.15f,.60f,.15f).map { weight(it,140f,300f) }
            assertTrue(reversed[1]>reversed[0])
            assertEquals(reversed[0],reversed[2],0f)
        }
        val g=FilmPickerGestures(10f,44f)
        g.begin(25f,200f)
        assertEquals(0f,g.compactDistance(25f,190f),0f)
        assertEquals(1f,g.compactDistance(25f,189f),0f)
        assertEquals(49f,g.compactDistance(25f,141f),0f)
        assertEquals(0f,g.compactDistance(25f,195f),0f)
    }
}
