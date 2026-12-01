package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.gesture.PanelGestureRuntime
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * The shared gesture map in `shared_settings.apply`, through the session's management requests as Panel
 * Assistant sends it, persisted in the panel's own store and read back as the dashboard and the wave read it.
 */
class PanelAssistantSharedSettingsGesturesTest {
    private object Immediate : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    private val config = Config(fakePreferences(mapOf("ha_url" to "https://ha.example", Config.WAVE_SWITCH_MIGRATED_PREF to true)).instance)
    private val store = PanelAssistantSharedSettingsStore.of(config)
    private val requests = PanelAssistantManagementRequests(
        CoroutineScope(Immediate), PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }),
        PanelAssistantSession(5, "current", listOf("management"), "1"), { 0L },
        sharedSettings = store,
    )
    private var sent = 0L

    /** Send one apply and return its answer as `outcome` or `outcome/code`. */
    private fun apply(revision: Long, settings: JSONObject): String {
        val id = "s${++sent}"
        requests.onRequest(
            PanelAssistantSessionEvent.Manage(
                id, "current", PanelAssistantTransportProtocol.MANAGE_SHARED_SETTINGS_APPLY, null, 10_000,
                JSONObject().put("id", "rev-$revision").put("revision", revision).put("settings", settings),
            ),
        )
        val answer = JSONObject(requireNotNull(requests.next(sent)))
        assertEquals(id, answer.getString("command_id"))
        return answer.getString("outcome") + (answer.optString("code").takeIf { it.isNotEmpty() }?.let { "/$it" } ?: "")
    }

    private fun gestures(bindings: Any) = JSONObject().put("gestures", JSONObject().put("bindings", bindings))

    private fun effective() = PanelGestures.TRIGGERS.associateWith { PanelGestureRuntime.action(config, it) }

    private val defaults = PanelGestures.TRIGGERS.associateWith(PanelGestures::default)

    @Test fun aValidMapReplacesEachTriggersDefault() {
        val map = mapOf(
            "edge_top" to "none", "edge_left" to "back", "two_down" to "script:script.goodnight",
            "hold_top_right" to "dashboard:dashboard-energy", "wave" to "area:lights_on", "two_up" to "next_view",
        )
        assertEquals("applied", apply(1, gestures(JSONObject(map))))
        assertEquals(defaults + map, effective())
        assertEquals("""{"id":"rev-1","revision":1}""", PanelAssistantSharedSettings.offer(store).toString())
    }

    @Test fun anUnknownTriggerOrAnUnsupportedActionKeepsTheDefault() {
        val bindings = JSONObject()
            .put("edge_top", "launch_rockets")
            .put("edge_left", "script:light.kitchen")
            .put("edge_right", "dashboard:Not A Path")
            .put("two_left", 7)
            .put("pinch_out", "back")
            .put("hold_bottom_left", "camera:camera.door")
            .put("wave", "event")
        assertEquals("applied", apply(1, gestures(bindings)))
        assertEquals(defaults + mapOf("hold_bottom_left" to "camera:camera.door", "wave" to "event"), effective())
    }

    @Test fun aMapOfTheWrongShapeIsRefusedAndChangesNothing() {
        assertEquals("applied", apply(1, gestures(JSONObject().put("edge_left", "back"))))
        val bad = listOf(
            JSONObject().put("gestures", "edge_left=back"),
            JSONObject().put("gestures", JSONObject().put("edge_left", "lock")),
            gestures("edge_left"),
        )
        bad.forEachIndexed { index, settings ->
            assertEquals("refused/invalid_value", apply(2L + index, settings))
        }
        assertEquals(defaults + mapOf("edge_left" to "back"), effective())
        assertEquals("""{"id":"rev-1","revision":1}""", PanelAssistantSharedSettings.offer(store).toString())
    }

    @Test fun aRevisionWithoutGesturesReturnsTheDefaults() {
        assertEquals("applied", apply(1, gestures(JSONObject().put("edge_left", "back"))))
        assertEquals("applied", apply(2, JSONObject()))
        assertEquals(defaults, effective())
    }

    @Test fun aRevisionAnOlderBuildAppliedWithoutItsGesturesIsOfferedAsNoneSoItIsSentAgain() {
        // What an older build left behind: the revision only.
        config.prefs.edit().putString(PanelAssistantSharedSettingsStore.ID_PREF, "rev-4")
            .putLong(PanelAssistantSharedSettingsStore.REVISION_PREF, 4).commit()
        assertEquals("{}", PanelAssistantSharedSettings.offer(store).toString())
        // The same revision, sent again, now takes effect instead of being acknowledged as already applied.
        assertEquals("applied", apply(4, gestures(JSONObject().put("two_double_tap", "lock"))))
        assertEquals("lock", PanelGestureRuntime.action(config, "two_double_tap"))
        assertEquals("""{"id":"rev-4","revision":4}""", PanelAssistantSharedSettings.offer(store).toString())
    }

    @Test fun signingInToAnotherHomeAssistantForgetsTheMap() {
        assertEquals("applied", apply(1, gestures(JSONObject().put("edge_left", "back"))))
        assertEquals(true, config.setHaConnection("https://another.example", "token"))
        assertEquals(defaults, effective())
    }
}
