package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelAssistantNotifications
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionEvent
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.panelassistant.PanelNotification
import io.panelassistant.android.panelassistant.PanelNotificationSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelNotificationTest {
    private val owner = HaAuthOwner("http://ha.local:8123", "refresh", "client", "")
    private val session = PanelAssistantSession(5, "session", listOf("notifications_v1"), "preview")

    /** The actual subscription parser feeds the session processor, rather than a second wire model. */
    private fun event(id: String = "n1", message: String = "Laundry ready", deadline: Long = 1000,
                      edit: JSONObject.() -> Unit = {}): PanelAssistantSessionEvent.Notification {
        val body = JSONObject().put("kind", "notification").put("command_id", id).put("session", "session")
            .put("deadline_ms", deadline).put("notification", JSONObject().put("id", id).put("message", message))
            .apply(edit)
        return PanelAssistantTransportProtocol.sessionEvent(
            JSONObject().put("type", "event").put("id", 1).put("event", body), 1,
        ) as PanelAssistantSessionEvent.Notification
    }

    @Test fun `applied waits for mounted renderer admission and a duplicate never displays twice`() = runTest {
        val completion = CompletableDeferred<String?>()
        var calls = 0
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { text, credential, admit ->
            calls++
            assertEquals(owner, credential)
            assertEquals("Laundry ready", text.message)
            assertTrue(admit())
            completion.await()
        }, session, owner) { testScheduler.currentTime }
        processor.onNotification(event())
        runCurrent()
        assertNull("queued evaluation is not delivery", processor.next(2))
        processor.onNotification(event())
        runCurrent()
        assertEquals(1, calls)
        completion.complete(null)
        runCurrent()
        assertEquals("applied", JSONObject(processor.next(2)!!).getString("outcome"))
        repeat(500) { processor.onNotification(event()) }
        assertEquals("applied", JSONObject(processor.next(3)!!).getString("outcome"))
        assertNull("duplicate response queue is bounded by id", processor.next(4))
        assertEquals(1, calls)
        processor.close()
    }

    @Test fun `expired queued requests wrong sessions and unsupported content never reach renderer`() = runTest {
        var now = 0L
        var calls = 0
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { _, _, _ -> calls++; null }, session, owner) { now }
        processor.onNotification(event("late", deadline = 10))
        now = 10
        runCurrent()
        assertEquals("expired", JSONObject(processor.next(2)!!).getString("code"))
        processor.onNotification(event("wrong") { put("session", "old-session") })
        runCurrent()
        assertNull(processor.next(3))
        listOf<JSONObject.() -> Unit>(
            { getJSONObject("notification").put("actions", org.json.JSONArray()) },
            { getJSONObject("notification").put("image", "https://example.org/image") },
            { getJSONObject("notification").put("message", "é".repeat(2049)) },
            { getJSONObject("notification").put("title", "é".repeat(129)) },
            { put("data", JSONObject().put("priority", "high")) },
            { put("padding", "x".repeat(16384)) },
            { put("origin", JSONObject().put("user", "u")) },
        ).forEachIndexed { index, malformed ->
            processor.onNotification(event("invalid$index", edit = malformed))
            runCurrent()
            assertEquals("invalid_value", JSONObject(processor.next(4 + index.toLong())!!).getString("code"))
        }
        assertEquals(0, calls)
        processor.close()
    }

    @Test fun `utf8 bounds preserve exact plain text including metacharacters`() = runTest {
        val message = "é".repeat(2048)
        var seen: PanelNotification? = null
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { text, _, _ -> seen = text; null }, session, owner) { testScheduler.currentTime }
        processor.onNotification(event(message = message) {
            getJSONObject("notification").put("title", "</script>\"\\\n" + "é".repeat(120))
        })
        runCurrent()
        assertEquals("applied", JSONObject(processor.next(2)!!).getString("outcome"))
        assertEquals(message, seen!!.message)
        assertEquals("</script>\"\\\n" + "é".repeat(120), seen!!.json().getString("title"))
        processor.close()
    }

    @Test fun `session closure cancels pending admission and retains no answers`() = runTest {
        val execution = PanelNotificationAdmission()
        var token: String? = null
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { _, _, admit ->
            token = execution.issue(admit)
            try { CompletableDeferred<String?>().await() } finally { execution.revoke(token!!) }
        }, session, owner) { testScheduler.currentTime }
        processor.onNotification(event())
        runCurrent()
        processor.close()
        runCurrent()
        assertFalse(execution.take(token!!))
        assertNull(processor.next(2))
    }

    @Test fun `result retention expires after five minutes and response backlog stays bounded`() = runTest {
        var now = 0L
        var calls = 0
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { _, _, _ -> calls++; null }, session, owner) { now }
        processor.onNotification(event())
        runCurrent()
        processor.next(2)
        now = 299_999
        processor.onNotification(event())
        runCurrent()
        processor.next(3)
        assertEquals(1, calls)
        now = 300_000
        processor.onNotification(event())
        runCurrent()
        processor.next(4)
        assertEquals(2, calls)
        repeat(200) { processor.onNotification(event("burst$it")) }
        runCurrent()
        var queued = 0
        while (processor.next(5 + queued.toLong()) != null) queued++
        assertTrue("bounded retained responses", queued <= 64)
        processor.close()
    }

    @Test fun `runtime refuses absent or different credentials and revokes replaced attachment`() = runTest {
        val text = PanelNotification("n", "Laundry ready", null)
        var calls = 0
        val proceed = CompletableDeferred<Unit>()
        val first = PanelNotificationRuntime.attach(owner) { _, admit ->
            calls++
            proceed.await()
            if (admit()) null else "hardware_unavailable"
        }
        var second: PanelNotificationRuntime.Attachment? = null
        try {
            assertEquals("hardware_unavailable", PanelNotificationRuntime.deliver(text, owner.copy(refreshToken = "other")) { true })
            assertEquals(0, calls)
            val pending = async { PanelNotificationRuntime.deliver(text, owner) { true } }
            runCurrent()
            second = PanelNotificationRuntime.attach(owner) { _, _ -> null }
            PanelNotificationRuntime.detach(first)
            proceed.complete(Unit)
            assertEquals("hardware_unavailable", pending.await())
            assertNull(PanelNotificationRuntime.deliver(text, owner) { true })
        } finally {
            PanelNotificationRuntime.detach(first)
            PanelNotificationRuntime.detach(second)
        }
        assertEquals("hardware_unavailable", PanelNotificationRuntime.deliver(text, owner) { true })
    }

    @Test fun `execution tokens are one use bounded and reject expired cancelled or retired requests`() {
        val execution = PanelNotificationAdmission()
        var current = true
        val applied = execution.issue { current }
        assertTrue(execution.take(applied))
        assertFalse(execution.take(applied))
        val expired = execution.issue { current }
        current = false
        assertFalse(execution.take(expired))
        val cancelled = execution.issue { true }
        execution.revoke(cancelled)
        assertFalse(execution.take(cancelled))
        val retired = execution.issue { true }
        execution.revokeAll()
        assertFalse(execution.take(retired))
        val oldest = execution.issue { true }
        repeat(8) { execution.issue { true } }
        assertFalse(execution.take(oldest))
        assertFalse(execution.take("unissued"))
    }
}
