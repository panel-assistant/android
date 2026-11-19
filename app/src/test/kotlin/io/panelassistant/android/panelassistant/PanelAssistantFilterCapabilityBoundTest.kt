package io.panelassistant.android.panelassistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PanelAssistantFilterCapabilityBoundTest {
    @Test fun acceptsSeventeenOfferedCapabilitiesIncludingTheOptionalFilter() {
        val offered = List(16) { "cap_$it" } + "entity_filter"
        val attempt = runCatching { PanelAssistantTransportProtocol.helloOutcome(accepted(offered), 1L, offered) }
        assertNull(attempt.exceptionOrNull())
        val result = attempt.getOrThrow() as PanelAssistantHelloOutcome.Accepted
        assertEquals(offered, result.session.capabilities)
    }

    @Test fun refusesEighteenCapabilitiesEvenWhenTheyWereOffered() {
        val offered = List(17) { "cap_$it" } + "entity_filter"
        assertThrows(PanelAssistantProtocolException::class.java) {
            PanelAssistantTransportProtocol.helloOutcome(accepted(offered), 1L, offered)
        }
    }

    private fun accepted(capabilities: List<String>) = JSONObject()
        .put("id", 1)
        .put("type", "result")
        .put("success", true)
        .put("result", JSONObject()
            .put("protocol", 5)
            .put("session", "opaque")
            .put("capabilities", JSONArray(capabilities))
            .put("integration", JSONObject().put("version", "1.1.0-rc1")))
}
