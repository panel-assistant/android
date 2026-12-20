package io.panelassistant.android.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The identify episode: it ends after ten seconds or on a touch, a press while it shows restarts the
 * countdown, and the end puts back what the start changed, returning a screen that was dark to dark.
 */
internal class PanelIdentifySessionTest {
    private class Clock : PanelIdentifySession.Timer {
        var now = 0L
        /** A shut-down executor refuses new work, as the service's does after teardown. */
        var shut = false
        private val pending = mutableListOf<Triple<Long, () -> Unit, BooleanArray>>()

        override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
            if (shut) throw java.util.concurrent.RejectedExecutionException("shut")
            val cancelled = BooleanArray(1)
            pending += Triple(now + delayMs, action, cancelled)
            return { cancelled[0] = true }
        }

        fun advance(ms: Long) {
            val until = now + ms
            while (true) {
                val next = pending.filter { !it.third[0] && it.first <= until }.minByOrNull { it.first } ?: break
                pending.remove(next)
                now = next.first
                next.second()
            }
            now = until
        }
    }

    private class Panel(var dark: Boolean, val wakes: Boolean = true, val attaches: Boolean = true) {
        val calls = mutableListOf<String>()
        var touch: (() -> Unit)? = null

        val screen = object : PanelIdentifySession.Screen {
            override fun wakeAndHold(): Boolean? {
                if (!wakes) return null
                val was = dark
                dark = false
                calls += "wake"
                return was
            }

            override fun release(wasDark: Boolean) {
                calls += "release"
                if (wasDark) dark = true
            }
        }
        val overlay = object : PanelIdentifySession.Overlay {
            override fun show(name: String, onTouch: () -> Unit): Boolean {
                if (!attaches) return false
                calls += "show $name"
                touch = onTouch
                return true
            }

            override fun hide() { calls += "hide" }
            override fun restartCountdown() { calls += "countdown" }
        }
        val led = object : PanelIdentifySession.Led {
            override fun startBlinking() { calls += "blink" }
            override fun stopAndRestore() { calls += "led restore" }
        }
    }

    private fun session(panel: Panel, clock: Clock) =
        PanelIdentifySession(panel.screen, panel.overlay, panel.led, clock, sound = { loud -> panel.calls += if (loud) "loud" else "soft" })

    @Test fun aDarkPanelWakesShowsItsNameAndGoesDarkAgainAfterTenSeconds() {
        val panel = Panel(dark = true)
        val clock = Clock()
        val session = session(panel, clock)
        assertTrue(session.identify("North"))
        assertEquals(listOf("wake", "show North", "blink"), panel.calls)
        assertFalse(panel.dark)
        clock.advance(9_999)
        assertTrue("still showing just before ten seconds", session.active())
        clock.advance(1)
        assertFalse(session.active())
        assertEquals(listOf("wake", "show North", "blink", "hide", "led restore", "release"), panel.calls)
        assertTrue("a panel that was dark is dark again", panel.dark)
    }

    @Test fun aLitPanelStaysLitWhenItEnds() {
        val panel = Panel(dark = false)
        val clock = Clock()
        val session = session(panel, clock)
        assertTrue(session.identify("South"))
        clock.advance(10_000)
        assertFalse(session.active())
        assertFalse(panel.dark)
    }

    @Test fun aTouchEndsItAtOnce() {
        val panel = Panel(dark = true)
        val clock = Clock()
        val session = session(panel, clock)
        assertTrue(session.identify("East"))
        clock.advance(3_000)
        panel.touch!!()
        clock.advance(0)
        assertFalse(session.active())
        assertTrue(panel.dark)
        assertEquals(1, panel.calls.count { it == "hide" })
        clock.advance(20_000)
        assertEquals("the old countdown ends nothing more", 1, panel.calls.count { it == "release" })
    }

    @Test fun aPressWhileShowingRestartsTheCountdownAndKeepsTheFirstScreenState() {
        val panel = Panel(dark = true)
        val clock = Clock()
        val session = session(panel, clock)
        assertTrue(session.identify("West"))
        clock.advance(8_000)
        assertTrue(session.identify("West"))
        assertEquals("a re-press neither wakes nor shows again", 1, panel.calls.count { it == "wake" })
        assertTrue("the card's countdown starts again with it", "countdown" in panel.calls)
        clock.advance(9_999)
        assertTrue("the first countdown no longer ends it", session.active())
        clock.advance(1)
        assertFalse(session.active())
        assertTrue("the screen was dark when the episode began, so it is dark again", panel.dark)
    }

    @Test fun anOverlayThatCannotAttachReleasesTheScreenAndReportsNotShown() {
        val panel = Panel(dark = true, attaches = false)
        val clock = Clock()
        val session = session(panel, clock)
        assertFalse(session.identify("Upstairs"))
        assertFalse(session.active())
        assertEquals(listOf("wake", "release"), panel.calls)
        assertTrue(panel.dark)
    }

    @Test fun aScreenThatCannotWakeShowsNothing() {
        val panel = Panel(dark = true, wakes = false)
        val session = session(panel, Clock())
        assertFalse(session.identify("Upstairs"))
        assertEquals(emptyList<String>(), panel.calls)
    }

    @Test fun aTouchFromAnEndedEpisodesOverlayCannotEndTheNextOne() {
        val panel = Panel(dark = true)
        val clock = Clock()
        val session = session(panel, clock)
        assertTrue(session.identify("North"))
        val firstTouch = panel.touch!!
        clock.advance(10_000)
        assertFalse(session.active())
        assertTrue(session.identify("North"))
        firstTouch()
        clock.advance(0)
        assertTrue("the expiring overlay's touch belongs to the first episode only", session.active())
        assertEquals(1, panel.calls.count { it == "hide" })
    }

    @Test fun aTouchAfterAReStillEndsTheEpisodeItBelongsTo() {
        val panel = Panel(dark = true)
        val clock = Clock()
        val session = session(panel, clock)
        assertTrue(session.identify("North"))
        clock.advance(4_000)
        assertTrue(session.identify("North"))
        panel.touch!!()
        clock.advance(0)
        assertFalse(session.active())
        assertTrue(panel.dark)
    }

    @Test fun closeEndsTheRunningEpisodeOnceAndRefusesNewOnes() {
        val panel = Panel(dark = true)
        val clock = Clock()
        val session = session(panel, clock)
        assertTrue(session.identify("North"))
        val touch = panel.touch!!
        session.close()
        assertFalse(session.active())
        assertEquals(listOf("wake", "show North", "blink", "hide", "led restore", "release"), panel.calls)
        assertTrue("a panel that was dark is dark again after teardown", panel.dark)
        clock.shut = true
        touch()
        clock.advance(20_000)
        assertFalse("no episode after teardown", session.identify("North"))
        assertEquals("teardown releases exactly once", 1, panel.calls.count { it == "release" })
    }

    @Test fun theDoneCountdownRoundsUpAndStopsAtZero() {
        assertEquals("0:10", identifyCountdown(PanelIdentifySession.DURATION_MS))
        assertEquals("0:09", identifyCountdown(8_001))
        assertEquals("0:01", identifyCountdown(1))
        assertEquals("0:00", identifyCountdown(-250))
    }

    @Test fun identifyScalesByTheShortEdgeEvenOnALowDensityPanel() {
        val portal = android.util.DisplayMetrics().apply { widthPixels = 1280; heightPixels = 800; density = 1f }
        assertEquals(800f / 480f, identifyScale(portal), 0.0001f)
    }

    @Test fun repeatPressesSoundSoftlyThenLoudlyAndANewEpisodeStartsSilent() {
        val panel = Panel(dark = false)
        val clock = Clock()
        val session = session(panel, clock)
        repeat(4) { session.identify("Hall") }
        assertEquals(listOf("soft", "loud", "loud"), panel.calls.filter { it == "soft" || it == "loud" })
        clock.advance(PanelIdentifySession.DURATION_MS)
        panel.calls.clear()
        session.identify("Hall")
        session.identify("Hall")
        assertEquals("the first press of a new episode is silent and the second soft", listOf("soft"), panel.calls.filter { it == "soft" || it == "loud" })
    }
}
