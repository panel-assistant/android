package io.panelassistant.android.panelassistant

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/** Shared-settings applies keep the order the session received them, whatever order their workers run in. */
class PanelAssistantSharedSettingsOrderTest {
    /** Holds every dispatched worker until the test runs them, in the order it chooses. */
    private class HeldDispatcher : CoroutineDispatcher() {
        val held = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { held.addLast(block) }
        fun runNewestFirst() { while (held.isNotEmpty()) held.removeLast().run() }
    }

    private class MemoryStore : PanelAssistantSharedSettingsStore {
        var stored: PanelAssistantSharedSettingsRevision? = null
        override fun applied() = stored
        override fun record(
            applied: PanelAssistantSharedSettingsRevision,
            gestures: Map<String, String>,
            central: Map<CentralGroup, Map<String, String>?>,
            voice: io.panelassistant.android.assist.CentralVoice?,
            admit: () -> Boolean,
            route: io.panelassistant.android.HaConnectionRoute?,
        ): Boolean { if (!admit()) return false; stored = applied; return true }
    }

    private fun apply(commandId: String, id: String, revision: Long) = PanelAssistantSessionEvent.Manage(
        commandId, "current", PanelAssistantTransportProtocol.MANAGE_SHARED_SETTINGS_APPLY, null, 10_000,
        JSONObject().put("id", id).put("revision", revision).put("settings", JSONObject()),
    )

    @Test fun anOlderApplyWhoseWorkerRunsLastIsSupersededAndChangesNothing() {
        val dispatcher = HeldDispatcher()
        val store = MemoryStore()
        val management = PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null })
        val requests = PanelAssistantManagementRequests(
            CoroutineScope(dispatcher), management,
            PanelAssistantSession(5, "current", listOf("management"), "1"), { 0L },
            sharedSettings = store,
        )
        requests.onRequest(apply("older", "rev-4", 4))
        requests.onRequest(apply("newer", "rev-5", 5))
        // The newer request's worker runs first, then the older one's.
        dispatcher.runNewestFirst()

        val answers = (1L..2L).map { JSONObject(requireNotNull(requests.next(it))) }
            .associate { it.getString("command_id") to it.getString("outcome") }
        assertEquals(mapOf("newer" to "applied", "older" to "superseded"), answers)
        assertEquals(PanelAssistantSharedSettingsRevision("rev-5", 5), store.stored)
        requests.close()
    }
}
