package io.panelassistant.android.http

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelSignInStartTokensTest {
    private var now = 0L
    private val tokens = PanelSignInStartTokens(nowMillis = { now }, ttlMillis = 1_000L)

    @Test fun `a token is accepted once`() {
        val token = tokens.issue()
        assertTrue(tokens.consume(token))
        assertFalse(tokens.consume(token))
    }

    @Test fun `an expired, unknown, malformed or missing token is refused`() {
        val token = tokens.issue()
        now += 1_000L
        assertFalse("expired", tokens.consume(token))
        assertFalse("unknown", tokens.consume(PanelSignInStartTokens().issue()))
        assertFalse("malformed", tokens.consume("short"))
        assertFalse("missing", tokens.consume(null))
    }

    @Test fun `only the newest eight unused tokens stay valid`() {
        val issued = List(9) { tokens.issue() }
        assertFalse(tokens.consume(issued.first()))
        issued.drop(1).forEach { assertTrue(tokens.consume(it)) }
    }
}
