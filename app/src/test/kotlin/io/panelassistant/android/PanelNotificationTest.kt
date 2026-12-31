package io.panelassistant.android

import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.http.JdbcStatePersistence
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.panelassistant.PanelAssistantNotifications
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionEvent
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.panelassistant.PanelNotification
import io.panelassistant.android.panelassistant.PanelNotificationAudioSink
import io.panelassistant.android.panelassistant.PanelNotificationCallback
import io.panelassistant.android.panelassistant.PanelNotificationSink
import java.util.concurrent.Executors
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
    private val session = PanelAssistantSession(5, "session", listOf("notifications_v2"), "preview")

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

    @Test fun `live receipt submits audio before renderer scheduling`() = runTest {
        val effects = mutableListOf<String>()
        val granted = session.copy(capabilities = session.capabilities + "notification_rich_v1", notificationAudio = true)
        val processor = PanelAssistantNotifications(
            backgroundScope,
            PanelNotificationSink { _, _, _ -> effects += "visual"; null },
            granted,
            owner,
            audioSink = PanelNotificationAudioSink { _, _, _, _, _ -> effects += "audio"; 1L },
        ) { testScheduler.currentTime }
        try {
            processor.onNotification(event { put("audio", JSONObject().put("type", "chime")) })
            assertEquals(listOf("audio"), effects)
            runCurrent()
            assertEquals(listOf("audio", "visual"), effects)
        } finally {
            processor.close()
        }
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
            { getJSONObject("notification").put("actions", actions(*Array(4) { "A$it" to "A" })) },
            { getJSONObject("notification").put("actions", actions("A" to "A", "A" to "B")) },
            { getJSONObject("notification").put("actions", actions("" to "A")) },
            { getJSONObject("notification").put("actions", actions("A" to "é".repeat(49))) },
            { getJSONObject("notification").put("actions", actions("A\n" to "A")) },
            { getJSONObject("notification").put("actions", actions("URI" to "Open")) },
            { getJSONObject("notification").put("actions", org.json.JSONArray().put(JSONObject().put("action", "URI").put("title", "U").put("uri", "https://e"))) },
            { getJSONObject("notification").put("actions", org.json.JSONArray().put(JSONObject().put("action", "A").put("title", "U").put("uri", "/x"))) },
            { getJSONObject("notification").put("actions", org.json.JSONArray().put(JSONObject().put("action", "A").put("title", "A").put("behavior", "textInput"))) },
            { getJSONObject("notification").put("actions", org.json.JSONArray().put("A")) },
            { getJSONObject("notification").put("timeout", 0) },
            { getJSONObject("notification").put("timeout", 86_401) },
            { getJSONObject("notification").put("timeout", "30") },
            { getJSONObject("notification").put("image", "https://example.org/image") },
            { getJSONObject("notification").put("image", "//example.org/image") },
            { getJSONObject("notification").put("image", "@example.org/image") },
            { getJSONObject("notification").put("image", "/a\\b") },
            { getJSONObject("notification").put("image", "/a b") },
            { getJSONObject("notification").put("image", "/") },
            { getJSONObject("notification").put("image", "/" + "a".repeat(2048)) },
            { getJSONObject("notification").put("image", org.json.JSONArray().put("/a.png")) },
            { getJSONObject("notification").put("camera", "light.porch") },
            { getJSONObject("notification").put("camera", "camera.") },
            { getJSONObject("notification").put("camera", "camera.a/../../config") },
            { getJSONObject("notification").put("camera", "camera." + "a".repeat(249)) },
            { getJSONObject("notification").put("camera", org.json.JSONArray().put("camera.porch")) },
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

    @Test fun `a same-HA image path reaches the renderer script unchanged`() = runTest {
        var seen: PanelNotification? = null
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { text, _, _ -> seen = text; null }, session, owner) { testScheduler.currentTime }
        processor.onNotification(event { getJSONObject("notification").put("image", "/api/camera_proxy/camera.porch?token=x") })
        runCurrent()
        assertEquals("applied", JSONObject(processor.next(2)!!).getString("outcome"))
        assertEquals("/api/camera_proxy/camera.porch?token=x", seen!!.image)
        assertEquals("/api/camera_proxy/camera.porch?token=x", seen!!.json().getString("image"))
        processor.close()
    }

    @Test fun `a camera reaches the renderer script unchanged`() = runTest {
        var seen: PanelNotification? = null
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { text, _, _ -> seen = text; null }, session, owner) { testScheduler.currentTime }
        processor.onNotification(event { getJSONObject("notification").put("camera", "camera.porch_2") })
        runCurrent()
        assertEquals("applied", JSONObject(processor.next(2)!!).getString("outcome"))
        assertEquals("camera.porch_2", seen!!.json().getString("camera"))
        processor.close()
    }

    @Test fun `malformed audio does not consume the visual arrival budget or reach the renderer`() = runTest {
        val seen = mutableListOf<PanelNotification>()
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { text, _, _ ->
            seen += text
            null
        }, session, owner) { testScheduler.currentTime }
        processor.onNotification(event {
            put("audio", JSONObject().put("type", "speech").put("path", "x".repeat(16_384)))
        })
        runCurrent()
        assertEquals("applied", JSONObject(processor.next(2)!!).getString("outcome"))
        assertEquals("Laundry ready", seen.single().message)
        assertFalse(seen.single().json().has("audio"))
        processor.close()
    }

    private fun actions(vararg pairs: Pair<String, String>) = org.json.JSONArray().apply {
        pairs.forEach { (action, title) -> put(JSONObject().put("action", action).put("title", title)) }
    }

    @Test fun `Companion actions and timeout reach the renderer script unchanged`() = runTest {
        var seen: PanelNotification? = null
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { text, _, _ -> seen = text; null }, session, owner) { testScheduler.currentTime }
        processor.onNotification(event {
            getJSONObject("notification").put("timeout", 30).put("actions", actions("CLOSE" to "é".repeat(48)).put(
                JSONObject().put("action", "URI").put("title", "Cameras").put("uri", "/lovelace/cameras")))
        })
        runCurrent()
        assertEquals("applied", JSONObject(processor.next(2)!!).getString("outcome"))
        assertEquals(listOf(PanelNotification.Action("CLOSE", "é".repeat(48)), PanelNotification.Action("URI", "Cameras", "/lovelace/cameras")), seen!!.actions)
        val script = seen!!.json()
        assertEquals(30, script.getInt("timeout"))
        assertEquals("/lovelace/cameras", script.getJSONArray("actions").getJSONObject(1).getString("uri"))
        assertFalse(script.getJSONArray("actions").getJSONObject(0).has("uri"))
        processor.close()
    }

    @Test fun `several URI buttons are admitted as in the Companion app`() = runTest {
        var seen: PanelNotification? = null
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { text, _, _ -> seen = text; null }, session, owner) { testScheduler.currentTime }
        processor.onNotification(event {
            getJSONObject("notification").put("actions", org.json.JSONArray()
                .put(JSONObject().put("action", "URI").put("title", "Cameras").put("uri", "/lovelace/cameras"))
                .put(JSONObject().put("action", "URI").put("title", "Map").put("uri", "/map")))
        })
        runCurrent()
        assertEquals("applied", JSONObject(processor.next(2)!!).getString("outcome"))
        assertEquals(listOf("/lovelace/cameras", "/map"), seen!!.actions.map { it.uri })
        processor.close()
    }

    @Test fun `a card tap travels as one notification_callback frame on this session until it closes`() = runTest {
        var route: ((PanelNotificationCallback) -> Boolean)? = null
        var unbound = 0
        val sink = object : PanelNotificationSink {
            override suspend fun deliver(notification: PanelNotification, credential: HaAuthOwner, admit: () -> Boolean): String? = null
            override fun bindCallbacks(credential: HaAuthOwner, send: (PanelNotificationCallback) -> Boolean): () -> Unit {
                assertEquals(owner, credential)
                route = send
                return { unbound++ }
            }
        }
        val processor = PanelAssistantNotifications(backgroundScope, sink, session, owner) { testScheduler.currentTime }
        assertTrue(route!!(PanelNotificationCallback("n1", "tap1", "CLOSE")))
        assertTrue(route!!(PanelNotificationCallback("n1", "tap2", null)))
        val tap = JSONObject(processor.next(7)!!)
        assertEquals("panel_assistant/notification_callback", tap.getString("type"))
        assertEquals(7, tap.getInt("id"))
        assertEquals("session", tap.getString("session"))
        assertEquals("n1", tap.getString("notification_id"))
        assertEquals("tap1", tap.getString("tap"))
        assertEquals("action", tap.getString("event"))
        assertEquals("CLOSE", tap.getString("action"))
        val cleared = JSONObject(processor.next(8)!!)
        assertEquals("cleared", cleared.getString("event"))
        assertFalse(cleared.has("action"))
        assertNull(processor.next(9))
        repeat(40) { route!!(PanelNotificationCallback("n1", "t$it", "CLOSE")) }
        val queued = generateSequence { processor.next(10) }.count()
        assertEquals("backlog is bounded", 16, queued)
        processor.close()
        assertEquals(1, unbound)
        assertFalse(route!!(PanelNotificationCallback("n1", "late", "CLOSE")))
        assertNull(processor.next(11))
    }

    @Test fun `the runtime routes taps only from the attached document signed in as the session account`() {
        val taps = mutableListOf<PanelNotificationCallback>()
        val unbind = PanelNotificationRuntime.bindCallbacks(owner) { taps += it; true }
        val tap = PanelNotificationCallback("n1", "t", "CLOSE")
        val attached = PanelNotificationRuntime.attach(owner) { _, _ -> null }
        try {
            assertFalse("no attachment, no route", PanelNotificationRuntime.callback(null, tap))
            assertTrue(PanelNotificationRuntime.callback(attached, tap))
            val other = PanelNotificationRuntime.attach(HaAuthOwner("http://ha.local:8123", "other", "client", "")) { _, _ -> null }
            assertFalse("a replaced document is not heard", PanelNotificationRuntime.callback(attached, tap))
            assertFalse("another account is not the session's", PanelNotificationRuntime.callback(other, tap))
            PanelNotificationRuntime.detach(other)
            val again = PanelNotificationRuntime.attach(owner) { _, _ -> null }
            unbind()
            assertFalse("no session, no route", PanelNotificationRuntime.callback(again, tap))
            PanelNotificationRuntime.detach(again)
            assertEquals(listOf(tap), taps)
        } finally {
            unbind(); PanelNotificationRuntime.detach(attached)
        }
    }

    @Test fun `switching off retires pending cards even if enabled again before the retry`() = runTest {
        val file = kotlin.io.path.createTempFile().toFile()
        val writer = Executors.newSingleThreadExecutor()
        val config = Config(SqliteStatePreferences(JdbcStatePersistence(file), writer))
        val setting = SettingsRegistry.spec(SettingsRegistry.PANEL_NOTIFICATIONS_KEY)!!
        val processor = PanelAssistantNotifications(
            backgroundScope, PanelNotificationRuntime, session, owner, notificationConfig = config,
        ) { testScheduler.currentTime }
        val shown = mutableListOf<String>()
        var connected = false
        var attempts = 0
        val attached = PanelNotificationRuntime.attach(owner) { notification, admit ->
            attempts++
            if (!connected || !admit()) "hardware_unavailable" else { shown += notification.id; null }
        }
        try {
            assertTrue(config.commitRaw(setting, "true"))
            processor.onNotification(event("waiting"))
            runCurrent()
            assertEquals(1, attempts)
            assertNull(processor.next(1))
            processor.onNotification(event("queued"))
            assertTrue(config.commitRaw(setting, "false"))
            processor.onNotification(event("disabled"))
            assertTrue(config.commitRaw(setting, "true"))
            connected = true
            processor.onNotification(event("fresh"))
            testScheduler.advanceTimeBy(600)
            runCurrent()
            assertEquals(listOf("fresh"), shown)
            assertEquals(2, attempts)
            val outcomes = (1L..4L).map { JSONObject(processor.next(it)!!).getString("outcome") }
            assertEquals(3, outcomes.count { it == "refused" })
            assertEquals(1, outcomes.count { it == "applied" })
        } finally {
            processor.close()
            PanelNotificationRuntime.detach(attached)
            writer.shutdownNow()
            file.delete()
        }
    }

    @Test fun `a call rings on a panel that shows no notifications`() = runTest {
        val file = kotlin.io.path.createTempFile().toFile()
        val writer = Executors.newSingleThreadExecutor()
        val config = Config(SqliteStatePreferences(JdbcStatePersistence(file), writer))
        val processor = PanelAssistantNotifications(
            backgroundScope, PanelNotificationRuntime, session, owner, notificationConfig = config,
        ) { testScheduler.currentTime }
        val shown = mutableListOf<String>()
        val attached = PanelNotificationRuntime.attach(owner) { notification, admit ->
            if (!admit()) "hardware_unavailable" else { shown += notification.id; null }
        }
        try {
            assertTrue(config.commitRaw(SettingsRegistry.spec(SettingsRegistry.PANEL_NOTIFICATIONS_KEY)!!, "false"))
            processor.onNotification(event("message"))
            processor.onNotification(event("ring") { getJSONObject("notification").put("call", "token") })
            runCurrent()
            assertEquals(listOf("ring"), shown)
        } finally {
            processor.close()
            PanelNotificationRuntime.detach(attached)
            writer.shutdownNow()
            file.delete()
        }
    }

    @Test fun `only an urgent message lights a dark screen, and any card shows if the screen lights in time`() = runTest {
        var wakes = 0
        PanelNotificationRuntime.wake = { wakes++ }
        val urgent = listOf("time-sensitive", "critical")
        try {
            for (level in listOf("passive", "active") + urgent) {
                wakes = 0
                val shown = mutableListOf<String>()
                val sent = async { PanelNotificationRuntime.deliver(PanelNotification("n1", "Bins", null, level), owner) { true } }
                testScheduler.advanceTimeBy(5_000)
                runCurrent()
                assertEquals(level, if (level in urgent) 1 else 0, wakes)
                assertFalse("$level waits for the screen", sent.isCompleted)
                val attached = PanelNotificationRuntime.attach(owner) { notification, _ -> shown += notification.id; null }
                runCurrent()
                assertNull(level, sent.await())
                assertEquals(level, listOf("n1"), shown)
                PanelNotificationRuntime.detach(attached)
            }
        } finally {
            PanelNotificationRuntime.wake = {}
        }
    }

    @Test fun `a card for a dark panel waits for the renderer to come back`() = runTest {
        val shown = mutableListOf<String>()
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationRuntime, session, owner) { testScheduler.currentTime }
        var attached: PanelNotificationRuntime.Attachment? = null
        try {
            processor.onNotification(event(deadline = 10_000))
            runCurrent()
            assertNull("nothing is answered while the dashboard reconnects", processor.next(2))
            testScheduler.advanceTimeBy(3_000)
            // Back, but its frontend is still reconnecting to Home Assistant: it refuses twice, then shows.
            var tries = 0
            attached = PanelNotificationRuntime.attach(owner) { notification, _ ->
                if (++tries < 3) "hardware_unavailable" else { shown += notification.id; null }
            }
            runCurrent()
            assertNull("a refusal while the frontend reconnects is not the answer", processor.next(3))
            testScheduler.advanceTimeBy(600)
            runCurrent()
            assertEquals(3, tries)
            assertEquals(listOf("n1"), shown)
            // Waking, the dashboard retires the renderer mid-delivery: it answers "expired" by its own check, and the
            // card goes to the renderer that replaces it.
            var retiring: PanelNotificationRuntime.Attachment? = null
            retiring = PanelNotificationRuntime.attach(owner) { _, admit -> PanelNotificationRuntime.detach(retiring); if (admit()) null else "expired" }
            val late = async { PanelNotificationRuntime.deliver(PanelNotification("n9", "Door", null), owner) { true } }
            runCurrent()
            attached = PanelNotificationRuntime.attach(owner) { notification, _ -> shown += notification.id; null }
            runCurrent()
            assertNull("a retired renderer's own expiry is not the caller's", late.await())
            assertEquals(listOf("n1", "n9"), shown)
            assertEquals("applied", JSONObject(processor.next(3)!!).getString("outcome"))
            processor.onNotification(event(id = "n2", deadline = 1_000))
            PanelNotificationRuntime.detach(attached)
            testScheduler.advanceTimeBy(1_001)
            runCurrent()
            assertEquals("expired", JSONObject(processor.next(4)!!).getString("code"))
        } finally {
            processor.close()
            PanelNotificationRuntime.detach(attached)
        }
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
            assertNull("the replaced renderer's refusal is tried again on the new one", pending.await())
            assertEquals(1, calls)
            assertNull(PanelNotificationRuntime.deliver(text, owner) { true })
        } finally {
            PanelNotificationRuntime.detach(first)
            PanelNotificationRuntime.detach(second)
        }
        assertNull("with no renderer it waits for one, within the caller's deadline",
            kotlinx.coroutines.withTimeoutOrNull(1_000) { PanelNotificationRuntime.deliver(text, owner) { true } })
    }

    @Test fun `native queue arrival metadata preserves each explicit prominence and defaults quiet`() = runTest {
        val seen = mutableListOf<PanelNotification>()
        val processor = PanelAssistantNotifications(backgroundScope, PanelNotificationSink { value, _, _ ->
            seen += value
            null
        }, session, owner) { testScheduler.currentTime }
        listOf("passive", "active", "time-sensitive", "critical").forEachIndexed { index, level ->
            processor.onNotification(event("rank$index") {
                getJSONObject("notification").put("prominence", level).remove("message")
            })
            runCurrent()
            assertEquals("applied", JSONObject(processor.next(20 + index.toLong())!!).getString("outcome"))
            assertEquals(level, seen.last().prominence)
            assertNull("metadata need not duplicate native HA content", seen.last().message)
            assertEquals(level, seen.last().json().getString("prominence"))
        }
        processor.onNotification(event("default"))
        runCurrent()
        assertEquals("passive", seen.last().prominence)
        assertEquals("applied", JSONObject(processor.next(25)!!).getString("outcome"))
        listOf<Any>("urgent", 3, JSONObject.NULL).forEachIndexed { index, malformed ->
            processor.onNotification(event("bad-rank$index") { getJSONObject("notification").put("prominence", malformed) })
            runCurrent()
            assertEquals("invalid_value", JSONObject(processor.next(30 + index.toLong())!!).getString("code"))
        }
        assertEquals(5, seen.size)
        processor.close()
    }

    @Test fun `deferred renderer completion remains guarded one use and bounded`() {
        val admission = PanelNotificationAdmission()
        val answers = mutableListOf<Boolean>()
        var valid = true
        val delivered = admission.issue({ valid }, answers::add)
        assertTrue(admission.take(delivered))
        assertFalse(admission.take(delivered))
        assertTrue(admission.current(delivered))
        assertTrue(answers.isEmpty())
        admission.finish(delivered, true)
        admission.finish(delivered, true)
        assertEquals(listOf(true), answers)
        assertFalse(admission.current(delivered))

        val expired = admission.issue({ valid }, answers::add)
        assertTrue(admission.take(expired))
        valid = false
        assertFalse(admission.current(expired))
        admission.finish(expired, true)
        assertEquals(listOf(true, false), answers)
        valid = true
        val cancelled = admission.issue({ true }, answers::add)
        assertTrue(admission.take(cancelled))
        admission.revoke(cancelled)
        assertFalse(admission.current(cancelled))
        admission.finish(cancelled, true)
        assertEquals(2, answers.size)
        val retired = admission.issue({ true }, answers::add)
        assertTrue(admission.take(retired))
        admission.revokeAll()
        assertEquals(listOf(true, false, false), answers)
        assertFalse(admission.current(retired))
        val evicted = admission.issue({ true }, answers::add)
        assertTrue(admission.take(evicted))
        repeat(8) { admission.issue { true } }
        assertEquals(listOf(true, false, false, false), answers)
        assertFalse(admission.current(evicted))
        val notExecuted = admission.issue({ true }, answers::add)
        admission.finish(notExecuted, true)
        assertFalse(answers.last())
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
