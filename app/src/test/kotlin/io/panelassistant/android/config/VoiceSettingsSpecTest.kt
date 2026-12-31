package io.panelassistant.android.config

import io.panelassistant.android.Config
import io.panelassistant.android.fakePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray

class VoiceSettingsSpecTest {
    private val voiceEnabled = requireNotNull(SettingsRegistry.spec("voice_enabled"))
    private val wakeWords = requireNotNull(SettingsRegistry.spec("voice_wake_words"))
    private val pipelines = requireNotNull(SettingsRegistry.spec("voice_pipelines"))
    private val audioSource = requireNotNull(SettingsRegistry.spec("voice_audio_source"))
    private val sensitivity = requireNotNull(SettingsRegistry.spec("voice_sensitivity"))

    private val requireSpeech = requireNotNull(SettingsRegistry.spec("voice_require_speech"))
    private val micGain = requireNotNull(SettingsRegistry.spec("voice_mic_gain_db"))
    private val wakeChime = requireNotNull(SettingsRegistry.spec("voice_wake_chime"))
    private val stopWord = requireNotNull(SettingsRegistry.spec("voice_stop_word"))
    private val thinkingSound = requireNotNull(SettingsRegistry.spec("voice_thinking_sound"))
    private val captureRate = requireNotNull(SettingsRegistry.spec("voice_capture_rate"))
    private val captureChannels = requireNotNull(SettingsRegistry.spec("voice_capture_channels"))
    private val captureDownmix = requireNotNull(SettingsRegistry.spec("voice_capture_downmix"))
    private val microphoneMute = requireNotNull(SettingsRegistry.spec("microphone_mute"))

    private val everyMicrophoneGatedVoiceSpec =
        listOf(voiceEnabled, microphoneMute, wakeWords, pipelines, audioSource, sensitivity, requireSpeech, micGain, wakeChime, stopWord, thinkingSound, captureRate, captureChannels, captureDownmix) +
            listOf("room_noise_sensor", "adaptive_volume", "adaptive_volume_quiet_percent").map { requireNotNull(SettingsRegistry.spec(it)) }

    @Test fun `the wake sound remains on by default and is a per-panel choice`() {
        assertEquals(SettingType.BOOL, wakeChime.type)
        assertEquals("true", wakeChime.default)
        assertEquals(Scope.DEVICE, wakeChime.scope)
        assertNull(wakeChime.ha)
    }

    @Test fun `every voice setting is offered wherever a microphone is present, proven or not, and lives in the Voice group`() {
        val expected = mapOf(
            io.panelassistant.android.audio.MicrophonePresence.PROVEN to true,
            io.panelassistant.android.audio.MicrophonePresence.UNPROVEN to true,
            io.panelassistant.android.audio.MicrophonePresence.ABSENT to false,
        )
        assertEquals(io.panelassistant.android.audio.MicrophonePresence.entries.toSet(), expected.keys)
        everyMicrophoneGatedVoiceSpec.forEach { spec ->
            assertEquals(spec.key, "Voice", spec.group)
            assertFalse("${spec.key} must be unavailable with no microphone", spec.availableWhen(Capabilities()))
            expected.forEach { (presence, offered) ->
                assertEquals("${spec.key} with a $presence microphone", offered, spec.availableWhen(Capabilities(microphone = presence)))
            }
        }
    }

    @Test fun `every voice setting reaches the Configure form`() {
        everyMicrophoneGatedVoiceSpec.forEach { spec -> assertFalse("${spec.key} must not be hidden", spec.hidden) }
        assertEquals(
            everyMicrophoneGatedVoiceSpec.map { it.key }.toSet() + "voice_wake_clips_until",
            SettingsRegistry.schemaVisibleSpecs().filter { it.group == "Voice" }.map { it.key }.toSet(),
        )
    }

    @Test fun `keeping wake clips needs a microphone and Panel Assistant's grant`() {
        val clips = requireNotNull(SettingsRegistry.spec("voice_wake_clips_until"))
        val mic = io.panelassistant.android.audio.MicrophonePresence.PROVEN
        val absent = io.panelassistant.android.audio.MicrophonePresence.ABSENT
        assertEquals(true, clips.availableWhen(Capabilities(microphone = mic, wakeClips = true)))
        assertEquals(false, clips.availableWhen(Capabilities(microphone = mic, wakeClips = false)))
        assertEquals(false, clips.availableWhen(Capabilities(microphone = absent, wakeClips = true)))
        assertEquals(Scope.DEVICE, clips.scope)
    }

    /**
     * A spec that became `transient` or lost its persist path would quietly discard every write.
     */
    @Test fun `the voice settings are readable, settable and persisted`() {
        everyMicrophoneGatedVoiceSpec.forEach { spec ->
            assertFalse("${spec.key} must still persist", spec.transient)
            assertFalse("${spec.key} must not be secret-redacted", spec.secret)
        }
        // A microphone-bearing panel still resolves the settings; only their rendering is withheld.
        val caps = Capabilities(microphone = io.panelassistant.android.audio.MicrophonePresence.UNPROVEN)
        everyMicrophoneGatedVoiceSpec.forEach { spec ->
            assertTrue("${spec.key} must remain capability-available", spec.availableWhen(caps))
        }
    }

    @Test fun `voice_enabled is a basic live-apply switch, off by default and not a Home Assistant entity`() {
        assertEquals(SettingType.BOOL, voiceEnabled.type)
        assertEquals("false", voiceEnabled.default)
        assertEquals(Tier.BASIC, voiceEnabled.tier)
        assertTrue(voiceEnabled.liveApply)
        assertNull(voiceEnabled.ha)
    }

    /** The owner's mute stays on this panel, applies at once and is a Home Assistant switch enabled by default. */
    @Test fun `microphone_mute is a basic live-apply panel switch, off by default and a Home Assistant switch`() {
        assertEquals(SettingType.BOOL, microphoneMute.type)
        assertEquals("false", microphoneMute.default)
        assertEquals(Tier.BASIC, microphoneMute.tier)
        assertEquals(Scope.DEVICE, microphoneMute.scope)
        assertTrue(microphoneMute.liveApply)
        val ha = requireNotNull(microphoneMute.ha)
        assertEquals("switch", ha.component)
        assertEquals("microphone_mute", ha.objectSuffix)
        assertEquals("microphone_mute", ha.channel)
        assertNull(ha.facts.entityCategory)
        assertTrue(microphoneMute.haExposedByDefault)
    }

    @Test fun `voice_wake_words defaults to okay_nabu and validates known ids up to two entries`() {
        assertEquals(SettingType.STRING, wakeWords.type)
        assertEquals("""["okay_nabu"]""", wakeWords.default)
        assertEquals(
            "the default itself must validate",
            wakeWords.default,
            (SettingValue.validate(wakeWords, wakeWords.default) as Validation.Ok).normalized,
        )

        val ok = SettingValue.validate(wakeWords, """["hey_jarvis","alexa"]""") as Validation.Ok
        assertEquals("""["hey_jarvis","alexa"]""", ok.normalized)

        val emptyOk = SettingValue.validate(wakeWords, "[]") as Validation.Ok
        assertEquals("[]", emptyOk.normalized)
    }

    @Test fun `voice_wake_words rejects malformed JSON`() {
        assertTrue(SettingValue.validate(wakeWords, "not json") is Validation.Bad)
        assertTrue(SettingValue.validate(wakeWords, "{\"okay_nabu\":true}") is Validation.Bad)
        assertTrue(SettingValue.validate(wakeWords, "[\"okay_nabu\"") is Validation.Bad)
    }

    @Test fun `voice_wake_words accepts an imported model id`() {
        val ok = SettingValue.validate(wakeWords, """["okay_nabu","computer"]""") as Validation.Ok
        assertEquals("""["okay_nabu","computer"]""", ok.normalized)
    }

    @Test fun `voice_wake_words rejects an id that is not a wake-word id`() {
        listOf("Computer", "1computer", "hey-jarvis", "", "a" + "b".repeat(64)).forEach { id ->
            val bad = SettingValue.validate(wakeWords, """["okay_nabu","$id"]""") as Validation.Bad
            assertTrue(id, bad.reason.contains("\"$id\""))
        }
        // The longest id the shape admits is 64 characters.
        assertTrue(SettingValue.validate(wakeWords, """["a${"b".repeat(63)}"]""") is Validation.Ok)
    }

    @Test fun `voice_wake_words rejects more than thirty-two entries`() {
        val ids = (1..33).map { "wake_$it" }
        val bad = SettingValue.validate(wakeWords, JSONArray(ids).toString()) as Validation.Bad
        assertTrue(bad.reason.contains("at most"))
        assertTrue(SettingValue.validate(wakeWords, JSONArray(ids.take(32)).toString()) is Validation.Ok)
    }

    @Test fun `voice_wake_words rejects a duplicate entry`() {
        assertTrue(SettingValue.validate(wakeWords, """["okay_nabu","okay_nabu"]""") is Validation.Bad)
    }

    @Test fun `voice_wake_words rejects a non-string entry`() {
        assertTrue(SettingValue.validate(wakeWords, "[1]") is Validation.Bad)
    }

    @Test fun `voice_pipelines defaults to an empty object and validates a known-key string map`() {
        assertEquals(SettingType.STRING, pipelines.type)
        assertEquals("{}", pipelines.default)
        assertEquals(
            "{}",
            (SettingValue.validate(pipelines, pipelines.default) as Validation.Ok).normalized,
        )

        val ok = SettingValue.validate(
            pipelines,
            """{"hey_jarvis":"assist_pipeline_1","okay_nabu":""}""",
        ) as Validation.Ok
        // Keys are re-serialized sorted, so the round trip is stable regardless of request order.
        assertEquals("""{"hey_jarvis":"assist_pipeline_1","okay_nabu":""}""", ok.normalized)
    }

    @Test fun `voice_pipelines rejects malformed JSON`() {
        assertTrue(SettingValue.validate(pipelines, "not json") is Validation.Bad)
        assertTrue(SettingValue.validate(pipelines, "[\"okay_nabu\"]") is Validation.Bad)
        assertTrue(SettingValue.validate(pipelines, "{\"okay_nabu\":\"x\"") is Validation.Bad)
    }

    @Test fun `voice_pipelines accepts an imported wake word key`() {
        val ok = SettingValue.validate(pipelines, """{"computer":"assist_pipeline_1"}""") as Validation.Ok
        assertEquals("""{"computer":"assist_pipeline_1"}""", ok.normalized)
    }

    @Test fun `voice_pipelines rejects a key that is not a wake-word id`() {
        val bad = SettingValue.validate(pipelines, """{"Computer":"assist_pipeline_1"}""") as Validation.Bad
        assertTrue(bad.reason.contains("Computer"))
    }

    @Test fun `voice_pipelines rejects a non-string value`() {
        assertTrue(SettingValue.validate(pipelines, """{"okay_nabu":1}""") is Validation.Bad)
        assertTrue(SettingValue.validate(pipelines, """{"okay_nabu":null}""") is Validation.Bad)
        assertTrue(SettingValue.validate(pipelines, """{"okay_nabu":["x"]}""") is Validation.Bad)
    }

    /** Holding a wake word can lose a real one, so nothing is held until the owner picks it. */
    @Test fun `voice_require_speech holds nothing by default and stores the chosen words sorted, once each`() {
        assertEquals("[]", requireSpeech.default)
        assertEquals("[]", (SettingValue.validate(requireSpeech, "[]") as Validation.Ok).normalized)
        val ok = SettingValue.validate(requireSpeech, """["okay_nabu","hey_jarvis","hey_mycroft","okay_nabu"]""") as Validation.Ok
        assertEquals("""["hey_jarvis","hey_mycroft","okay_nabu"]""", ok.normalized)
    }

    @Test fun `voice_require_speech refuses a wake word the speech check would miss or was never measured on`() {
        listOf("""["alexa"]""", """["hey_jarvis","my_own_word"]""", "[1]", "[null]", "{}", "hey_jarvis").forEach {
            assertTrue(it, SettingValue.validate(requireSpeech, it) is Validation.Bad)
        }
    }

    /** Read each time the listener is armed, so a damaged store must leave the wake word working, never throw. */
    @Test fun `the stored require-speech words reach the listener, and a damaged value holds nothing`() {
        fun stored(raw: String?) = Config(fakePreferences(initial = listOfNotNull(raw?.let { "voice_require_speech" to it }).toMap()).instance).voiceRequireSpeech
        assertEquals(setOf("hey_jarvis", "okay_nabu"), stored("""["hey_jarvis","okay_nabu"]"""))
        assertEquals(setOf("hey_jarvis"), stored("""["alexa","hey_jarvis",3]"""))
        listOf(null, "[]", "", "{}", "not json").forEach { assertEquals("$it", emptySet<String>(), stored(it)) }
    }

    /** The settings page shows and saves back what it reads, and a save with a word it cannot show would be refused. */
    @Test fun `a damaged require-speech list reads back as only the words it can hold`() {
        fun read(raw: String) = Config(fakePreferences(initial = mapOf("voice_require_speech" to raw)).instance).getRaw(requireSpeech)
        assertEquals("""["hey_jarvis","okay_nabu"]""", read("""["okay_nabu","alexa","hey_jarvis",3]"""))
        assertEquals("[]", read("not json"))
    }

    @Test fun `voice_audio_source is an enum defaulting to voice_recognition`() {
        assertEquals(SettingType.ENUM, audioSource.type)
        assertEquals("voice_recognition", audioSource.default)
        assertEquals(listOf("voice_recognition", "mic", "voice_communication"), audioSource.options)
    }

    @Test fun `voice_sensitivity is an enum defaulting to normal`() {
        assertEquals(SettingType.ENUM, sensitivity.type)
        assertEquals("normal", sensitivity.default)
        assertEquals(listOf("low", "normal", "high"), sensitivity.options)
    }

    @Test fun `the voice phase is the satellite's state in Home Assistant, not a panel setting`() {
        assertNull(SettingsRegistry.spec("voice_state"))
    }

    @Test fun `the capture route settings follow the profile until the owner picks a value`() {
        mapOf(
            captureRate to listOf("auto", "16000", "44100", "48000"),
            captureChannels to listOf("auto", "1", "2"),
            captureDownmix to listOf("auto", "dominance", "average", "left", "right"),
        ).forEach { (spec, options) ->
            assertEquals(spec.key, SettingType.ENUM, spec.type)
            assertEquals(spec.key, "auto", spec.default)
            assertEquals(spec.key, options, spec.options)
            assertEquals(spec.key, Scope.DEVICE, spec.scope)
        }
    }
}
