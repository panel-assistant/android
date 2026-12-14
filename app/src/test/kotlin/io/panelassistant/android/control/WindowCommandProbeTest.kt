package io.panelassistant.android.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowCommandProbeTest {
    private var now = 0L

    @Test fun aTimedOutProbeIsAskedAgainAfterTheBackoff() {
        val replies = ArrayDeque(listOf<String?>(null, "Physical density: 240"))
        var asked = 0
        val probe = WindowCommandProbe({ asked++; replies.removeFirst() }, { now }, retryMs = 60_000L)
        assertFalse(probe.answers())
        now += 10_000L
        assertFalse(probe.answers())
        assertEquals("no new command inside the backoff", 1, asked)
        now += 60_000L
        assertTrue(probe.answers())
        assertTrue(probe.answers())
        assertEquals("an answer is kept", 2, asked)
    }

    @Test fun aReplyWithoutAnAnswerIsKeptAsRefused() {
        var asked = 0
        val probe = WindowCommandProbe({ asked++; "Can't find service: window" }, { now })
        assertFalse(probe.answers())
        now += 10 * 60_000L
        assertFalse(probe.answers())
        assertEquals(1, asked)
    }
}
