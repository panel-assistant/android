package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.autoSleep
import io.panelassistant.android.commitPanelAssistantLights
import io.panelassistant.android.panelAssistantLightsRecord
import io.panelassistant.android.presenceLightSources
import io.panelassistant.android.roomLightsPresence
import org.json.JSONObject
import java.util.Locale

/** One light Panel Assistant counts for this panel. */
internal data class PanelAssistantLight(
    val entityId: String,
    val name: String,
    val areaName: String,
    /** The state at evaluation was `on` or `off`. */
    val available: Boolean,
)

/** Panel Assistant's result for this panel's lights request (wire contract pinned 2026-12-05). */
internal data class PanelAssistantLightsResult(
    /** Panel Assistant's digest, kept verbatim: the panel never recomputes it. */
    val digest: String,
    val areaId: String?,
    val areaName: String?,
    /** `area` or `chosen`. */
    val mode: String,
    val lights: List<PanelAssistantLight>,
    val missing: List<String>,
    val failure: String?,
) {
    val chosen: Boolean get() = mode == MODE_CHOSEN

    companion object {
        const val MODE_AREA = "area"
        const val MODE_CHOSEN = "chosen"
        private val DIGEST = Regex("^[0-9a-f]{32}$")
        private val ENTITY = Regex("^light\\.[a-z0-9_]+$")
        private const val MAX_LIGHTS = 1_024
        private const val MAX_TEXT = 256

        /**
         * A well-formed result, or null; a malformed light row is left out rather than costing the result. Panel
         * Assistant caps the rows at [MAX_LIGHTS] (§30.2); a result past the cap is refused whole, never held truncated
         * under a digest that names every row.
         */
        fun parse(json: JSONObject?): PanelAssistantLightsResult? {
            if (json == null) return null
            val digest = (json.opt("digest") as? String)?.takeIf(DIGEST::matches) ?: return null
            val mode = (json.opt("mode") as? String)?.takeIf { it == MODE_AREA || it == MODE_CHOSEN } ?: return null
            val area = when (val raw = json.opt("area")) {
                null, JSONObject.NULL -> null
                is JSONObject -> raw
                else -> return null
            }
            val areaId = area?.let { (it.opt("id") as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null }
            val areaName = area?.let { text(it.opt("name")) ?: areaId }
            val rows = json.optJSONArray("lights")?.takeIf { it.length() <= MAX_LIGHTS } ?: return null
            val lights = ArrayList<PanelAssistantLight>()
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val entityId = (row.opt("entity_id") as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf(ENTITY::matches) ?: continue
                lights += PanelAssistantLight(
                    entityId = entityId,
                    name = text(row.opt("name")) ?: entityId,
                    areaName = text(row.opt("area_name")).orEmpty(),
                    available = row.opt("available") == true,
                )
            }
            val missingRows = json.optJSONArray("missing")
            if (missingRows != null && missingRows.length() > MAX_LIGHTS) return null
            val missing = missingRows?.let { list ->
                (0 until list.length()).mapNotNull { (list.opt(it) as? String)?.takeIf(ENTITY::matches) }
            }.orEmpty()
            val failure = when (val raw = json.opt("failure")) {
                null, JSONObject.NULL -> null
                is String -> raw
                else -> return null
            }
            return PanelAssistantLightsResult(
                digest, areaId, areaName, mode, lights.distinctBy { it.entityId }, missing.distinct(), failure,
            )
        }

        private fun text(value: Any?): String? =
            (value as? String)?.trim()?.take(MAX_TEXT)?.filterNot(Char::isISOControl)?.takeIf(String::isNotEmpty)
    }
}

/**
 * The panel's lights request and the last result Panel Assistant stated for it, kept per account like presence
 * ([PanelAssistantStatedStore]), so counted lights hold the screen after a restart and while Panel Assistant is
 * unreachable. Device-local: never exported or restored.
 */
internal object PanelAssistantLightsStore {
    /** `device_local_` and unregistered in Config: never exported, never restored. */
    internal const val PREF = "device_local_pa_lights"

    private val store = PanelAssistantStatedStore(
        payloadKey = "lights",
        parse = PanelAssistantLightsResult::parse,
        chosen = PanelAssistantLightsResult::chosen,
        currentRequest = ::request,
        readRecord = Config::panelAssistantLightsRecord,
        commitRecord = Config::commitPanelAssistantLights,
    )

    fun requestStamp(): Long = store.requestStamp()

    fun addListener(listener: () -> Unit) = store.addListener(listener)

    fun removeListener(listener: () -> Unit) = store.removeListener(listener)

    /**
     * The request this panel makes now: while Auto sleep and Room lights count as presence are both on, in every
     * Presence mode; null otherwise. The Area override and chosen lights are the inputs; exclusions stay here.
     */
    fun request(config: Config): PanelAssistantPresenceStore.Request? {
        if (!config.autoSleep || !config.roomLightsPresence) return null
        return PanelAssistantPresenceStore.Request(config.haArea.trim().takeIf(String::isNotEmpty), config.presenceLightSources())
    }

    /** The hello's `lights` offer; `held` names the stored result only when it answers this same request. */
    fun offer(config: Config): JSONObject? = store.offer(config) { it.digest }

    fun stated(config: Config): PanelAssistantStated<PanelAssistantLightsResult> = store.stated(config)

    fun hello(config: Config, token: String, offered: JSONObject?, reply: JSONObject?, replied: Boolean) =
        store.hello(config, token, offered, reply, replied)

    fun restated(config: Config, token: String, offered: JSONObject?, code: String?) =
        store.restated(config, token, offered, code)

    /** A `lights.update` push, under the same rules as `presence.update`. */
    fun push(config: Config, args: JSONObject, token: String, admit: () -> Boolean): Boolean =
        store.push(config, args, token, admit)
}
