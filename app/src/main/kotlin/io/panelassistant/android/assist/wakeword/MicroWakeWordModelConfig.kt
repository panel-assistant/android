package io.panelassistant.android.assist.wakeword

import org.json.JSONObject

/**
 * One bundled micro-wake-word model, described by the JSON manifest published beside each
 * `.tflite` in `esphome/micro-wake-word-models` (`models/v2/<id>.json`). Bundled copies live under
 * `assets/wakeword/`; see that directory's `LICENSE.txt` and `app/src/main/cpp/microwakeword/THIRD_PARTY.md`.
 */
data class MicroWakeWordModelConfig(
    /** Asset id: the JSON's basename, e.g. `okay_nabu`. */
    val id: String,
    /** Human-readable phrase, e.g. "Okay Nabu". */
    val wakeWord: String,
    val author: String,
    val website: String?,
    /** The `.tflite` file name inside `assets/wakeword/`. */
    val modelFile: String,
    val trainedLanguages: List<String>,
    val version: Int,
    /** Detection threshold on the sliding-window mean probability, 0..1. */
    val probabilityCutoff: Float,
    /** Feature step in milliseconds; one feature frame per step. */
    val featureStepSizeMs: Int,
    /** Number of inferences averaged before comparing against [probabilityCutoff]. */
    val slidingWindowSize: Int,
    /** Interpreter arena the trainer measured (an ESP32 figure; the native engine adds headroom). */
    val tensorArenaSize: Int,
) {
    /** Minimal identity and model file name of an already-stored manifest, for custody, backup and removal. */
    data class StoredManifestMetadata(
        val id: String,
        val wakeWord: String,
        val author: String,
        val modelFile: String,
    )

    companion object {
        const val ASSET_DIR = "wakeword"
        /** Matches `FEATURE_DURATION_MS` in `MicroFrontendWrapper.cpp`; step must not exceed the window. */
        const val MAX_FEATURE_STEP_SIZE_MS = 30
        /** Upper bound on inference averaging window; prevents OOM and sum overflow. */
        const val MAX_SLIDING_WINDOW_SIZE = 1000
        /** Maximum interpreter arena size in bytes (1 MiB). */
        const val MAX_TENSOR_ARENA_SIZE = 1048576

        /**
         * Parse only the custody metadata of an already-stored manifest without enforcing inference bounds.
         * Keeps legacy on-disk models readable for ownership checks, backup export and shared-model removal
         * while [parse] continues to reject out-of-bounds models for new imports and inference.
         */
        fun parseStoredMetadata(id: String, json: String): StoredManifestMetadata {
            val root = try {
                JSONObject(json)
            } catch (e: org.json.JSONException) {
                throw IllegalArgumentException("wake word manifest $id is not valid JSON", e)
            }
            require(root.optString("type") == "micro") { "wake word manifest $id is not a micro model" }
            val model = root.optString("model")
            require(model.isNotEmpty() && !model.contains('/')) { "wake word manifest $id has an invalid model file" }
            return StoredManifestMetadata(
                id = id,
                wakeWord = root.optString("wake_word").ifEmpty { id },
                author = root.optString("author"),
                modelFile = model,
            )
        }

        private fun requireExactInt(
            micro: JSONObject,
            key: String,
            min: Int,
            max: Int,
            id: String,
            defaultWhenMissing: Int? = null,
            suffix: String = "",
        ): Int {
            if (!micro.has(key)) {
                if (defaultWhenMissing != null) return defaultWhenMissing
                throw IllegalArgumentException("wake word manifest $id has an invalid $key$suffix")
            }
            val raw = micro.opt(key)
            // Reject floating-point values (e.g. 30.5 -> 30 under JSON.toLong), strings and booleans
            // before range-checking in 64-bit space so 32-bit truncation can never wrap into range.
            val value: Long = when (raw) {
                is Int -> raw.toLong()
                is Long -> raw
                else -> throw IllegalArgumentException("wake word manifest $id has an invalid $key$suffix")
            }
            require(value in min.toLong()..max.toLong()) {
                "wake word manifest $id has an invalid $key$suffix"
            }
            return value.toInt()
        }

        /** Parse a manifest. Throws [IllegalArgumentException] on a malformed or non-micro manifest. */
        fun parse(id: String, json: String): MicroWakeWordModelConfig {
            val root = try {
                JSONObject(json)
            } catch (e: org.json.JSONException) {
                throw IllegalArgumentException("wake word manifest $id is not valid JSON", e)
            }
            require(root.optString("type") == "micro") { "wake word manifest $id is not a micro model" }
            val micro = root.optJSONObject("micro")
                ?: throw IllegalArgumentException("wake word manifest $id has no micro section")
            val cutoff = micro.optDouble("probability_cutoff", Double.NaN)
            require(!cutoff.isNaN() && cutoff in 0.0..1.0) { "wake word manifest $id has an invalid probability_cutoff" }
            val step = requireExactInt(micro, "feature_step_size", 1, MAX_FEATURE_STEP_SIZE_MS, id)
            val window = requireExactInt(micro, "sliding_window_size", 1, MAX_SLIDING_WINDOW_SIZE, id)
            val model = root.optString("model")
            require(model.isNotEmpty() && !model.contains('/')) { "wake word manifest $id has an invalid model file" }
            val languages = root.optJSONArray("trained_languages")?.let { array ->
                List(array.length()) { array.getString(it) }
            } ?: emptyList()
            val arena = requireExactInt(
                micro,
                "tensor_arena_size",
                0,
                MAX_TENSOR_ARENA_SIZE,
                id,
                defaultWhenMissing = 0,
                suffix = " (maximum 1 MiB)",
            )
            return MicroWakeWordModelConfig(
                id = id,
                wakeWord = root.optString("wake_word").ifEmpty { id },
                author = root.optString("author"),
                website = root.optString("website").ifEmpty { null },
                modelFile = model,
                trainedLanguages = languages,
                version = root.optInt("version", 0),
                probabilityCutoff = cutoff.toFloat(),
                featureStepSizeMs = step,
                slidingWindowSize = window,
                tensorArenaSize = arena,
            )
        }
    }
}
