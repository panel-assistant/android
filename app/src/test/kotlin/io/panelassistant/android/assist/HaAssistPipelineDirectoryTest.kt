package io.panelassistant.android.assist

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The voice settings' pipeline picker lists what Panel Assistant states; the panel opens no socket for it. */
class HaAssistPipelineDirectoryTest {
    @Test fun `the picker lists the pipelines Panel Assistant states`() = runBlocking {
        val config = Config(fakePreferences().instance)
        // Nothing listens here, so a listing read from Home Assistant could not succeed.
        config.setHaConnection("http://127.0.0.1:9", "token")
        val directory = HaAssistPipelineDirectory(config)
        val route = HaConnectionRoutes.current(config)
        HaConnectionRoutes.learn(config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry")

        assertTrue("before Panel Assistant states them", directory.list() is AssistPipelineDirectory.Result.Unavailable)

        PanelAssistantHaFactsStore.replace(config, route, JSONObject().put("pipelines", JSONObject()
            .put("preferred_pipeline", "kitchen")
            .put("pipelines", JSONArray()
                .put(JSONObject().put("id", "home").put("name", "Home").put("tts_language", "en-GB"))
                .put(JSONObject().put("id", "kitchen").put("name", "Kitchen").put("tts_language", JSONObject.NULL)))), "s1")

        assertEquals(
            AssistPipelineDirectory.Result.Available(
                listOf(AssistPipelineDirectory.Pipeline("home", "Home"), AssistPipelineDirectory.Pipeline("kitchen", "Kitchen")),
                "kitchen",
            ),
            directory.list(),
        )
    }
}
