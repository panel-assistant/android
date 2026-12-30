package io.panelassistant.android.control

import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A finger that lands on Reload or Back by mistake can slide off before anything happens. */
class NavbarReleaseTapTest {
    private var reloads = 0
    private var lit = false
    private val tap = ReleaseTap({ lit = it }, { reloads++ })

    @Test fun aButtonActsWhenTheFingerLiftsAndKeepsItsHighlight() {
        tap.touch(MotionEvent.ACTION_DOWN, inside = true)
        assertEquals("nothing runs while the finger is down", 0, reloads)
        assertTrue(lit)
        tap.touch(MotionEvent.ACTION_UP, inside = true)
        assertEquals(1, reloads)
        assertTrue("the highlight stays for the action to clear", lit)
    }

    @Test fun slidingOffCallsTheTapOffEvenIfTheFingerComesBack() {
        tap.touch(MotionEvent.ACTION_DOWN, inside = true)
        tap.touch(MotionEvent.ACTION_MOVE, inside = false)
        assertFalse(lit)
        tap.touch(MotionEvent.ACTION_MOVE, inside = true)
        tap.touch(MotionEvent.ACTION_UP, inside = true)
        assertEquals(0, reloads)
    }

    @Test fun aTouchAndroidTakesAwayDoesNothing() {
        tap.touch(MotionEvent.ACTION_DOWN, inside = true)
        tap.touch(MotionEvent.ACTION_CANCEL, inside = true)
        assertEquals(0, reloads)
        assertFalse(lit)
    }
}
