package io.panelassistant.android.panelassistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** The shared transport vectors name every manage reply the app sends; Panel Assistant validates the same file. */
internal object ManageReplyVectors {
    private val messages: Map<String, JSONObject> by lazy {
        val text = requireNotNull(javaClass.getResourceAsStream("/panel-assistant-contract/panel_assistant_transport_v1_vectors.json"))
            .bufferedReader().use { it.readText() }
        val vectors = JSONObject(text).getJSONArray("messages")
        (0 until vectors.length()).map { vectors.getJSONObject(it) }.associateBy { it.getString("name") }
    }

    /** [reply], serialized as the session sends it, is exactly the named valid vector's message. */
    fun assertWire(name: String, reply: PanelAssistantManageReply) {
        val vector = requireNotNull(messages[name]) { "no shared vector $name" }
        assertTrue("$name is a valid vector", vector.getBoolean("valid"))
        val expected = vector.getJSONObject("message")
        val sent = JSONObject(
            PanelAssistantTransportProtocol.commandResult(
                0, expected.getString("session"), expected.getString("command_id"), reply.outcome, reply.code, reply.result,
            ),
        ).apply { remove("id") }
        assertEquals(name, canonical(expected), canonical(sent))
    }

    private fun canonical(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().toSortedSet().associateWith { canonical(value.get(it)) }
        else -> value
    }
}
