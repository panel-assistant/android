package io.panelassistant.android.device.profile

import io.panelassistant.android.config.Validation
import org.json.JSONObject

/** Versioned, conservative whole-configuration equality; immutable YAML identity remains separate. */
data class ProfileEffectiveConfiguration(val version: Int, val sha256: String) {
    companion object {
        internal fun of(document: ProfileDocument, origin: ProfileOrigin): ProfileEffectiveConfiguration {
            val operational = document.toYamlMap().toMutableMap()
            // These describe the revision. They do not select runtime strategies or eligibility.
            for (key in listOf("id", "version", "display_name", "metadata", "soc", "soc_class")) operational.remove(key)
            operational["behavioral_id_role"] = when (document.id) {
                "generic", "meta-portal", "meta-portal-10-gen2", "meta-portal-go", "meta-portal-10-gen1", "meta-portal-plus-gen1" -> document.id
                else -> "ordinary"
            }
            // Supplied provenance changes privileged package recommendations; never merge that trust.
            operational["trusted_bundled_content"] = origin == ProfileOrigin.BUNDLED
            operational["setting_defaults"] = document.settingDefaults.mapValues { (key, value) ->
                (ProfileValidator.settingDefault(key, value) as Validation.Ok).normalized
            }
            return ProfileEffectiveConfiguration(1, ProfileYaml.sha256(canonical(operational)))
        }

        private fun canonical(value: Any?): String = when (value) {
            null -> "null"
            is Map<*, *> -> value.entries.sortedBy { it.key.toString() }.joinToString(",", "{", "}") {
                JSONObject.quote(it.key.toString()) + ":" + canonical(it.value)
            }
            is Iterable<*> -> value.joinToString(",", "[", "]") { canonical(it) }
            is String -> JSONObject.quote(value)
            is Boolean, is Number -> value.toString()
            else -> error("Unsupported effective profile value")
        }
    }
}
