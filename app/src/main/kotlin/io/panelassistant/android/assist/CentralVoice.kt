package io.panelassistant.android.assist

import io.panelassistant.android.Config
import io.panelassistant.android.assist.wakeword.WakeWordCatalog
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import org.json.JSONArray
import org.json.JSONObject

/**
 * The voice settings Panel Assistant sets for every panel with a microphone, from `shared_settings.apply`
 * `settings.voice`: the active wake words, the pipeline each one runs and the stop word. While a record is held
 * these replace the panel's own `voice_wake_words`, `voice_pipelines` and `voice_stop_word`, which stay stored
 * untouched and take effect again when Panel Assistant stops sending a record.
 */
internal data class CentralVoice(
    val wakeWords: List<String>,
    /** Wake word id to pipeline id; a word left out runs Home Assistant's preferred pipeline. */
    val pipelines: Map<String, String>,
    val stopWord: Boolean,
) {
    fun toJson(): String = JSONObject()
        .put("wake_words", JSONArray(wakeWords))
        .put("pipelines", JSONObject(pipelines))
        .put("stop_word", stopWord)
        .toString()

    companion object {
        /** The panel's own settings a record replaces. */
        val KEYS: List<String> = listOf("voice_wake_words", "voice_pipelines", "voice_stop_word")

        /** The refusal code of a write to one of [KEYS] while a record is held. */
        const val CODE_MANAGED_CENTRALLY = "managed_centrally"
        const val MANAGED_MESSAGE =
            "Wake words, their pipelines and the stop word are chosen for every panel in Panel Assistant: " +
                "All panels, Settings, Voice assistant."

        /** The applied record as JSON, or empty when the applied revision carried none; device-local, never backed up. */
        const val PREF = "device_local_shared_settings_voice"

        private const val MAX_WAKE_WORDS = 32
        private const val MAX_PIPELINE_CHARS = 64

        /**
         * `settings.voice` as Panel Assistant sends it, or null when its shape is wrong. An id the panel does not
         * hold yet is accepted: the panel listens for the ones it holds. A pipeline for a word not in the list is
         * ignored, and a blank one is the preferred pipeline.
         */
        fun parse(raw: Any?): CentralVoice? {
            val voice = raw as? JSONObject ?: return null
            val list = voice.opt("wake_words") as? JSONArray ?: return null
            if (list.length() !in 1..MAX_WAKE_WORDS) return null
            val words = ArrayList<String>(list.length())
            for (index in 0 until list.length()) {
                val id = list.opt(index) as? String ?: return null
                if (!WakeWordCatalog.ID.matches(id) || id in words) return null
                words += id
            }
            val pipelines = LinkedHashMap<String, String>()
            if (voice.has("pipelines")) {
                val map = voice.opt("pipelines") as? JSONObject ?: return null
                for (key in map.keys()) {
                    val pipeline = map.opt(key) as? String ?: return null
                    if (pipeline.length > MAX_PIPELINE_CHARS) return null
                    if (key in words && pipeline.isNotBlank()) pipelines[key] = pipeline
                }
            }
            val stopWord = voice.opt("stop_word") as? Boolean ?: return null
            return CentralVoice(words, words.mapNotNull { id -> pipelines[id]?.let { id to it } }.toMap(), stopWord)
        }

        /** The record stored under [PREF]; null when none is held. */
        fun stored(raw: String?): CentralVoice? =
            if (raw.isNullOrEmpty()) null else runCatching { parse(JSONObject(raw)) }.getOrNull()

        fun of(config: Config): CentralVoice? = stored(config.prefs.getString(PREF, null))

        /**
         * Which of [KEYS] [posted] would change from the panel's own stored values, each compared in its
         * normalized form; a value it repeats unchanged is not a change. Empty when no record is held.
         */
        fun refusedKeys(config: Config, posted: Map<String, String>, own: (String) -> String? = { ownValue(config, it) }): List<String> {
            if (of(config) == null) return emptyList()
            return KEYS.filter { key ->
                val value = posted[key] ?: return@filter false
                val spec = SettingsRegistry.spec(key) ?: return@filter true
                val normalized = (SettingValue.validate(spec, value) as? Validation.Ok)?.normalized ?: value
                normalized != own(key)
            }
        }

        /** The panel's own stored value of one of [KEYS], as the settings store normalizes it. */
        fun ownValue(config: Config, key: String): String? = when (key) {
            "voice_wake_words" -> config.voiceWakeWords
            "voice_pipelines" -> config.voicePipelines
            "voice_stop_word" -> config.voiceStopWord.toString()
            else -> null
        }
    }
}

/** The voice settings that take effect: Panel Assistant's record while one is held, else the panel's own. */
internal data class EffectiveVoice(
    val wakeWords: String,
    val pipelines: String,
    val stopWord: Boolean,
    val central: CentralVoice?,
) {
    companion object {
        fun of(config: Config): EffectiveVoice {
            val central = CentralVoice.of(config)
            return if (central == null) {
                EffectiveVoice(config.voiceWakeWords, config.voicePipelines, config.voiceStopWord, null)
            } else {
                EffectiveVoice(
                    JSONArray(central.wakeWords).toString(), JSONObject(central.pipelines).toString(), central.stopWord, central,
                )
            }
        }
    }
}
