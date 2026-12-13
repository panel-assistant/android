package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.forgetHaRoutes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/**
 * A shared-settings apply admitted by one session never records after that session stopped being current: an
 * account cutover keeps its clearing, a successor's acknowledged revision stays, and a closed session writes
 * nothing. Driven through the session's own management requests and the panel's real settings store.
 */
class SharedSettingsAcrossSessionChangeTest {
    /** Holds every dispatched worker until the test runs it. */
    private class HeldDispatcher : CoroutineDispatcher() {
        val held = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { held.addLast(block) }
        fun runAll() { while (held.isNotEmpty()) held.removeFirst().run() }
    }

    private val config = Config(fakePreferences(mapOf("ha_url" to "https://ha.example", Config.WAVE_SWITCH_MIGRATED_PREF to true)).instance)
    private val store = PanelAssistantSharedSettingsStore.of(config)
    /** The transport's session generation; production passes `generation.get() == run`. */
    private val generation = AtomicLong(1)

    private fun session(token: String, run: Long, dispatcher: HeldDispatcher) = PanelAssistantManagementRequests(
        CoroutineScope(dispatcher), PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }),
        PanelAssistantSession(5, token, listOf("management"), "1"), { 0L },
        sharedSettings = store,
        route = HaConnectionRoutes.current(config),
        isSessionCurrent = { generation.get() == run },
    )

    private fun apply(token: String, id: String, revision: Long, binding: Pair<String, String>) = PanelAssistantSessionEvent.Manage(
        "$id-command", token, PanelAssistantTransportProtocol.MANAGE_SHARED_SETTINGS_APPLY, null, 10_000,
        JSONObject().put("id", id).put("revision", revision).put(
            "settings", JSONObject().put("gestures", JSONObject().put("bindings", JSONObject().put(binding.first, binding.second))),
        ),
    )

    private fun outcome(requests: PanelAssistantManagementRequests): String? =
        requests.next(1)?.let { JSONObject(it).getString("outcome") }

    /** What the next hello offers and the gesture record the panel acts on. */
    private fun panel(): String =
        "offer ${PanelAssistantSharedSettings.offer(store)}; gestures " +
            config.prefs.getString(PanelAssistantSharedSettingsStore.GESTURES_PREF, null)

    @Test fun anAccountCutoverKeepsItsClearingOverTheOldSessionsWaitingApply() {
        val old = HeldDispatcher()
        val incumbent = session("old", 1, old)
        incumbent.onRequest(apply("old", "rev-old", 4, "edge_left" to "back"))
        // The cutover runs in the old session and durably forgets its shared settings; the session is replaced later.
        config.durableCommit { config.forgetHaRoutes(this) }
        old.runAll()
        assertEquals("the old session's apply is not recorded", "failed", outcome(incumbent))
        assertEquals("offer {}; gestures null", panel())
        incumbent.close()
    }

    @Test fun aReconnectKeepsTheSuccessorsAcknowledgedRevision() {
        val old = HeldDispatcher()
        val incumbent = session("old", 1, old)
        incumbent.onRequest(apply("old", "rev-old", 4, "edge_left" to "back"))
        generation.set(2)
        val next = HeldDispatcher()
        val successor = session("next", 2, next)
        successor.onRequest(apply("next", "rev-new", 5, "two_double_tap" to "lock"))
        next.runAll()
        assertEquals("applied", outcome(successor))
        old.runAll()
        assertEquals("the incumbent's apply is not recorded", "failed", outcome(incumbent))
        assertEquals("""offer {"id":"rev-new","revision":5}; gestures {"two_double_tap":"lock"}""", panel())
        incumbent.close()
        successor.close()
    }

    /** Already held at the base: closing stops a request whose worker has not started. Kept as a bound. */
    @Test fun aClosedSessionsWaitingApplyWritesNothing() {
        val old = HeldDispatcher()
        val incumbent = session("old", 1, old)
        incumbent.onRequest(apply("old", "rev-old", 4, "edge_left" to "back"))
        incumbent.close()
        old.runAll()
        assertEquals("offer {}; gestures null", panel())
    }

    @Test fun controlTheCurrentSessionsApplyIsRecorded() {
        val held = HeldDispatcher()
        val current = session("current", 1, held)
        current.onRequest(apply("current", "rev-1", 1, "edge_left" to "back"))
        held.runAll()
        assertEquals("applied", outcome(current))
        assertEquals("""offer {"id":"rev-1","revision":1}; gestures {"edge_left":"back"}""", panel())
        current.close()
    }
}
