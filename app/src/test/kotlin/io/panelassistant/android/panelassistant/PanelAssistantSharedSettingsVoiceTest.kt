package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.assist.EffectiveVoice
import io.panelassistant.android.assist.wakeword.WakeWordCatalog
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneStatus
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.forgetHaRoutes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.coroutines.CoroutineContext

/**
 * Panel Assistant's central voice settings in `shared_settings.apply`, through the session's management requests as
 * it sends them, kept in the panel's own store and read back as the wake-word listener and the voice report read them.
 */
class PanelAssistantSharedSettingsVoiceTest {
    @get:Rule val folder = TemporaryFolder()

    private object Immediate : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    /** The panel's own voice settings, which a central record replaces without overwriting. */
    private val own = mapOf(
        "ha_url" to "https://ha.example",
        "voice_enabled" to true,
        "voice_wake_words" to """["alexa"]""",
        "voice_pipelines" to """{"alexa":"own-pipeline"}""",
        "voice_stop_word" to false,
    )
    private val prefs = fakePreferences(own)
    private val config = Config(prefs.instance)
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

    private fun voice(words: List<Any?>, pipelines: Any? = JSONObject(), stopWord: Any? = true) = JSONObject().put(
        "voice",
        JSONObject().put("wake_words", JSONArray(words)).apply { if (pipelines != null) put("pipelines", pipelines) }
            .apply { if (stopWord != null) put("stop_word", stopWord) },
    )

    private fun effective() = EffectiveVoice.of(config).let { Triple(it.wakeWords, it.pipelines, it.stopWord) }

    private val ownEffective = Triple("""["alexa"]""", """{"alexa":"own-pipeline"}""", false)

    private fun ownStored() = listOf("voice_wake_words", "voice_pipelines", "voice_stop_word").associateWith { prefs.values[it] }

    @Test fun aCentralRecordReplacesThePanelsOwnVoiceSettingsWithoutOverwritingThem() {
        val pipelines = JSONObject().put("nocturna", "01hpipeline").put("okay_nabu", "").put("hey_jarvis", "not-listed")
        assertEquals("applied", apply(1, voice(listOf("okay_nabu", "nocturna"), pipelines, stopWord = true)))
        // A pipeline for a word not in the list is ignored, and a blank one is the preferred pipeline.
        assertEquals(Triple("""["okay_nabu","nocturna"]""", """{"nocturna":"01hpipeline"}""", true), effective())
        assertEquals(own.filterKeys { it.startsWith("voice_") && it != "voice_enabled" }, ownStored())
        assertEquals("""{"id":"rev-1","revision":1}""", PanelAssistantSharedSettings.offer(store).toString())
    }

    @Test fun aLaterRevisionWithoutVoiceGivesThePanelItsOwnSettingsBack() {
        assertEquals("applied", apply(1, voice(listOf("okay_nabu"))))
        assertEquals("applied", apply(2, JSONObject()))
        assertEquals(ownEffective, effective())
        assertNull(EffectiveVoice.of(config).central)
        // Recorded as carrying none, so it is not offered again.
        assertEquals("""{"id":"rev-2","revision":2}""", PanelAssistantSharedSettings.offer(store).toString())
    }

    @Test fun aWrongShapeRefusesTheWholeApplyAndChangesNothing() {
        assertEquals("applied", apply(1, voice(listOf("okay_nabu"))))
        val bad = listOf(
            JSONObject().put("voice", "okay_nabu"),
            voice(emptyList()),
            voice(List(33) { "word_$it" }),
            voice(listOf("okay_nabu", "okay_nabu")),
            voice(listOf("Okay Nabu")),
            voice(listOf(7)),
            voice(listOf("okay_nabu"), pipelines = "{}"),
            voice(listOf("okay_nabu"), pipelines = JSONObject().put("okay_nabu", 7)),
            voice(listOf("okay_nabu"), pipelines = JSONObject().put("okay_nabu", "p".repeat(65))),
            voice(listOf("okay_nabu"), stopWord = "true"),
            voice(listOf("okay_nabu"), stopWord = null),
            JSONObject().put("voice", JSONObject().put("pipelines", JSONObject()).put("stop_word", true)),
        )
        bad.forEachIndexed { index, settings ->
            assertEquals("case $index", "refused/invalid_value", apply(2L + index, settings))
        }
        assertEquals(Triple("""["okay_nabu"]""", "{}", true), effective())
        assertEquals("""{"id":"rev-1","revision":1}""", PanelAssistantSharedSettings.offer(store).toString())
    }

    @Test fun pipelinesMayBeLeftOutAndAreThenAllThePreferredOne() {
        assertEquals("applied", apply(1, voice(listOf("hey_jarvis"), pipelines = null, stopWord = false)))
        assertEquals(Triple("""["hey_jarvis"]""", "{}", false), effective())
    }

    @Test fun aRevisionAnOlderBuildAppliedWithoutAVoiceRecordIsOfferedAgain() {
        prefs.values[PanelAssistantSharedSettingsStore.ID_PREF] = "rev-1"
        prefs.values[PanelAssistantSharedSettingsStore.REVISION_PREF] = 1L
        prefs.values[PanelAssistantSharedSettingsStore.GESTURES_PREF] = "{}"
        assertEquals("{}", PanelAssistantSharedSettings.offer(store).toString())
        // So the same revision, sent again, takes effect.
        assertEquals("applied", apply(1, voice(listOf("okay_nabu"))))
        assertEquals("""["okay_nabu"]""", effective().first)
        assertEquals("""{"id":"rev-1","revision":1}""", PanelAssistantSharedSettings.offer(store).toString())
    }

    @Test fun signingInToAnotherHomeAssistantForgetsTheRecord() {
        assertEquals("applied", apply(1, voice(listOf("okay_nabu"))))
        val editor = config.prefs.edit()
        config.forgetHaRoutes(editor)
        assertTrue(editor.commit())
        assertFalse(prefs.values.containsKey(PanelAssistantSharedSettingsStore.VOICE_PREF))
        assertEquals(ownEffective, effective())
    }

    @Test fun theVoiceReportCarriesTheEffectiveWordsAndTheCentralOnesStillInstalling() {
        val catalog = WakeWordCatalog(
            bundled = object : WakeWordCatalog.BundledModels {
                override fun ids() = listOf("okay_nabu", "alexa")
                override fun manifest(id: String) =
                    """{"type":"micro","wake_word":"$id","model":"$id.tflite","micro":{"probability_cutoff":0.9,"feature_step_size":10,"sliding_window_size":5}}"""
                override fun model(file: String) = byteArrayOf(1)
            },
            importDir = folder.newFolder("wakeword"),
            accepts = { _, _ -> true },
        )
        val microphone = MicrophoneStatus(MicrophonePresence.PROVEN)
        val before = requireNotNull(PanelAssistantVoiceConfiguration.of(config, microphone, catalog))
        assertEquals(listOf("alexa"), before.active)
        assertEquals(mapOf("alexa" to "own-pipeline"), before.pipelines)
        assertFalse(before.central)
        assertEquals(emptyList<String>(), before.missing)

        assertEquals("applied", apply(1, voice(listOf("okay_nabu", "nocturna"), JSONObject().put("okay_nabu", "central-pipeline"))))
        val after = requireNotNull(PanelAssistantVoiceConfiguration.of(config, microphone, catalog))
        assertEquals(listOf("okay_nabu"), after.active)
        assertEquals(mapOf("okay_nabu" to "central-pipeline"), after.pipelines)
        assertTrue(after.central)
        assertEquals(listOf("nocturna"), after.missing)
    }
}
