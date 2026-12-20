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
        assertEquals(20f,g.compactDistance(28f,85f),.1f)
        assertFalse(g.expand(29f,65f))
        assertTrue(g.expand(29f,57f))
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
}
