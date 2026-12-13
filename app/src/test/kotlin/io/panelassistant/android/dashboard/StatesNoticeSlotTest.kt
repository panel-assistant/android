package io.panelassistant.android.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Entities page's `/api/states` notice belongs to the scan target that committed it. */
class StatesNoticeSlotTest {
    private val failure = HaStatesHttpFailure(500, "Internal Server Error")

    @Test fun `a notice shows only for the target whose scan committed it`() {
        val slot = StatesNoticeSlot()
        slot.publish("ha-a", "/lovelace", failure)

        assertTrue(slot.textFor("ha-a", "/lovelace").orEmpty().contains("HTTP 500 Internal Server Error"))
        assertNull("another Home Assistant", slot.textFor("ha-b", "/lovelace"))
        assertNull("another dashboard", slot.textFor("ha-a", "/kiosk"))
    }

    @Test fun `a committed scan that read api states clears it, for any target`() {
        val slot = StatesNoticeSlot()
        slot.publish("ha-a", "/lovelace", failure)
        slot.publish("ha-b", "/lovelace", null)
        assertNull(slot.textFor("ha-a", "/lovelace"))

        slot.publish("ha-a", "/lovelace", failure)
        slot.publish("ha-a", "/lovelace", null)
        assertNull("recovery", slot.textFor("ha-a", "/lovelace"))
    }

    @Test fun `the notice names the status and the log line to look for`() {
        val text = statesFallbackNotice(failure)
        assertTrue(text, text.startsWith("Home Assistant answered /api/states with HTTP 500 Internal Server Error"))
        assertEquals(1, Regex("Unable to serialize to JSON").findAll(text).count())
    }
}
