package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.fakePreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The thinking sound's All panels value beside this panel's own; [SystemCentralTest] covers the shared mechanism. */
class AssistCentralTest {
    private val sound = requireNotNull(SettingsRegistry.spec("voice_thinking_sound"))
    private val microphone = Capabilities(microphone = MicrophonePresence.PROVEN)

    private fun config(microphone: Capabilities = this.microphone) =
        Config(fakePreferences(emptyMap()).instance).also { it.observedCapabilities = { microphone } }

    private fun apply(config: Config, revision: Long, assist: JSONObject?) = PanelAssistantSharedSettings.apply(
        JSONObject().put("id", "rev").put("revision", revision)
            .put("settings", JSONObject().apply { assist?.let { put("assist", it) } }),
        PanelAssistantSharedSettingsStore.of(config), false,
    ) { true }

    private fun fleet(on: Boolean) = JSONObject().put("voice_thinking_sound", on)

    @Test fun `it is on until the owner says otherwise, and follows All panels until this panel chooses its own`() {
        val config = config()
        assertTrue(config.voiceThinkingSound)
        apply(config, 1, fleet(true))
        apply(config, 2, fleet(false))
        assertEquals(mapOf("voice_thinking_sound" to "false"), AssistCentral.plan(config, microphone))

        config.setRaw(sound, "false")
        assertEquals("the All panels value is not this panel's own", emptySet<String>(), AssistCentral.own(config.prefs))
        config.setRaw(sound, "true")
        assertEquals(setOf("voice_thinking_sound"), AssistCentral.own(config.prefs))
        assertEquals(emptyMap<String, String>(), AssistCentral.plan(config, microphone))
        assertTrue(AssistCentral.clearOwn(config, "voice_thinking_sound"))
        assertEquals(mapOf("voice_thinking_sound" to "false"), AssistCentral.plan(config, microphone))
    }

    @Test fun `a panel that joins while All panels is off follows it`() {
        val config = config()
        apply(config, 1, fleet(false))
        assertEquals(emptySet<String>(), AssistCentral.own(config.prefs))
        assertEquals(mapOf("voice_thinking_sound" to "false"), AssistCentral.plan(config, microphone))
    }

    @Test fun `a panel that joins keeps what its owner had set on it, the default included`() {
        for (chosen in listOf(true, false)) {
            val config = config()
            config.setRaw(sound, chosen.toString())
            apply(config, 1, fleet(!chosen))
            assertEquals(setOf("voice_thinking_sound"), AssistCentral.own(config.prefs))
            assertEquals(emptyMap<String, String>(), AssistCentral.plan(config, microphone))
        }
    }

    @Test fun `a Panel Assistant that sends no such settings leaves the panel's own in charge`() {
        val config = config()
        config.setRaw(sound, "false")
        assertEquals("applied", apply(config, 1, null).outcome)
        assertEquals(emptyMap<String, String>(), AssistCentral.plan(config, microphone))
        assertEquals("false", config.getRaw(sound))
    }

    @Test fun `a panel with no microphone says it does not offer it and is never written`() {
        val config = config(Capabilities())
        apply(config, 1, fleet(true))
        apply(config, 2, fleet(false))
        assertEquals(emptyMap<String, String>(), AssistCentral.plan(config, Capabilities()))
        assertEquals("voice_thinking_sound", AssistCentral.statusJson(config, Capabilities()).getJSONArray("unavailable").getString(0))
    }
}
