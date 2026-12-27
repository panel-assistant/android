package io.panelassistant.android.audio

import io.panelassistant.android.audio.PageCaptureSession.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant: while a page holds or waits for the microphone the wake word has stepped aside, and every
 * way out of that state lets it listen again exactly once. Each test below is one trigger that can end
 * or refuse a page's turn, checked against that sentence.
 */
class PageCaptureSessionTest {

    private class Listening(var refuses: Boolean = false) : PageCaptureYield {
        var yields = 0
        var resumes = 0
        var paused = false
        override fun yieldToPage(): Boolean {
            if (refuses) return false
            yields += 1
            paused = true
            return true
        }
        override fun resumeAfterPage() {
            resumes += 1
            paused = false
        }
    }

    private val listening = Listening()
    private var yieldable = true
    private var idle = false
    private var recording = false
    private var now = 0L

    private val session = PageCaptureSession(
        listening = { listening },
        yieldable = { yieldable },
        idle = { idle },
        recording = { recording },
        nowMs = { now },
        idleWaitMs = 2_000,
        startGraceMs = 10_000,
        quietMs = 1_500,
    )

    private fun advance(ms: Long): Decision {
        now += ms
        return session.tick()
    }

    private fun granted(): Decision {
        assertEquals(Decision.WAIT, session.request())
        idle = true
        return advance(250)
    }

    @Test
    fun theWakeWordStepsAsideAndThePageIsGrantedOnceTheMicrophoneIsFree() {
        assertEquals("the wake word's recorder is still closing", Decision.WAIT, session.request())
        assertTrue(listening.paused)
        assertEquals(Decision.WAIT, advance(250))
        idle = true
        assertEquals(Decision.GRANT, advance(250))
        assertTrue(session.granted)
        assertEquals("nothing resumes while the page holds the microphone", 0, listening.resumes)
    }

    @Test
    fun anAlreadyFreeMicrophoneIsGrantedAtOnce() {
        idle = true
        assertEquals(Decision.GRANT, session.request())
        assertEquals(1, listening.yields)
    }

    @Test
    fun thePageStoppingRecordingResumesTheWakeWordOnceAfterTheQuietSpell() {
        assertEquals(Decision.GRANT, granted())
        recording = true
        assertEquals(Decision.KEEP, advance(250))
        recording = false
        assertEquals("the first quiet tick starts the spell", Decision.KEEP, advance(250))
        assertEquals("a short gap is a recorder restarting between turns", Decision.KEEP, advance(1_000))
        assertEquals(Decision.RELEASED, advance(500))
        assertEquals(1, listening.resumes)
        assertFalse(session.active)
        assertEquals(Decision.KEEP, advance(5_000))
        assertEquals("released once, never again", 1, listening.resumes)
    }

    @Test
    fun aRecorderThatRestartsInsideTheQuietSpellKeepsTheTurn() {
        granted()
        recording = true
        advance(250)
        recording = false
        advance(1_000)
        recording = true
        assertEquals(Decision.KEEP, advance(250))
        recording = false
        assertEquals("the quiet spell starts again", Decision.KEEP, advance(1_000))
        assertEquals(0, listening.resumes)
    }

    @Test
    fun aGrantedPageThatNeverRecordsIsDoneAfterTheGrace() {
        granted()
        assertEquals(Decision.KEEP, advance(9_000))
        assertEquals(Decision.RELEASED, advance(1_000))
        assertEquals(1, listening.resumes)
    }

    @Test
    fun aSecondRequestFromARecordingPageIsGrantedAtOnceAndRestartsTheGrace() {
        granted()
        advance(9_000)
        assertEquals(Decision.GRANT, session.request())
        assertEquals("not paused a second time", 1, listening.yields)
        assertEquals(Decision.KEEP, advance(9_000))
        assertEquals(Decision.RELEASED, advance(1_000))
        assertEquals(1, listening.resumes)
    }

    @Test
    fun aSecondRequestAfterThePageStoppedHasTheWholeGraceAgain() {
        granted()
        recording = true
        advance(250)
        recording = false
        advance(1_000)
        assertEquals(Decision.GRANT, session.request())
        assertEquals(Decision.KEEP, advance(250))
        assertEquals("its new recorder has not started yet", Decision.KEEP, advance(9_000))
        assertEquals(0, listening.resumes)
        assertEquals(Decision.RELEASED, advance(750))
    }

    @Test
    fun aMicrophoneThatNeverComesFreeIsRefusedAndTheWakeWordResumes() {
        assertEquals(Decision.WAIT, session.request())
        assertEquals(Decision.WAIT, advance(1_750))
        assertEquals(Decision.REFUSE, advance(250))
        assertEquals(1, listening.resumes)
        assertFalse(session.active)
    }

    @Test
    fun somethingThePanelMustNotInterruptRefusesWithoutPausingAnything() {
        yieldable = false
        assertEquals(Decision.REFUSE, session.request())
        assertEquals(0, listening.yields)
        assertEquals(0, listening.resumes)
        assertFalse(session.active)
    }

    @Test
    fun aVoiceTurnInProgressRefusesThePage() {
        listening.refuses = true
        assertEquals(Decision.REFUSE, session.request())
        assertEquals(0, listening.resumes)
        assertFalse(session.active)
    }

    @Test
    fun endingWhileWaitingResumesOnce() {
        session.request()
        session.end()
        session.end()
        assertEquals(1, listening.resumes)
        assertFalse(session.active)
    }

    @Test
    fun endingWhileGrantedResumesOnce() {
        granted()
        recording = true
        advance(250)
        session.end()
        assertEquals(1, listening.resumes)
        assertEquals(Decision.KEEP, advance(10_000))
        assertEquals(1, listening.resumes)
    }

    @Test
    fun endingWithNothingHeldResumesNothing() {
        session.end()
        assertEquals(0, listening.resumes)
    }

    @Test
    fun aNewTurnAfterARefusalPausesAgain() {
        session.request()
        advance(2_000)
        idle = true
        assertEquals(Decision.GRANT, session.request())
        assertEquals(2, listening.yields)
    }
}
