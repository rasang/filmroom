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
    @Test fun progressAndBlurStartAtZeroFollowTheFingerAndWeakenTowardTheTop() {
        val points=(0..5).map{FilmPickerMotion.dragProgress(it*40f,200f)}
        assertEquals(listOf(0f,.2f,.4f,.6f,.8f,1f),points)
        for(y in listOf(0f,.25f,.5f,1f)){
            assertEquals(0f,FilmPickerMotion.blurAt(0f,y),0f)
            assertEquals(.4f*FilmPickerMotion.blurAt(1f,y),FilmPickerMotion.blurAt(.4f,y),.0001f)
            assertTrue(FilmPickerMotion.blurAt(.7f,y)>FilmPickerMotion.blurAt(.4f,y))
        }
        assertTrue(FilmPickerMotion.blurAt(.5f,0f)<FilmPickerMotion.blurAt(.5f,.5f))
        assertTrue(FilmPickerMotion.blurAt(.5f,.5f)<FilmPickerMotion.blurAt(.5f,1f))
        val g=FilmPickerGestures(10f,44f)
        g.begin(25f,200f)
        assertEquals(0f,g.compactDistance(25f,190f),0f)
        assertEquals(1f,g.compactDistance(25f,189f),0f)
        assertEquals(49f,g.compactDistance(25f,141f),0f)
        assertEquals(0f,g.compactDistance(25f,195f),0f)
    }
}
