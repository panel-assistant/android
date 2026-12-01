package io.panelassistant.android.gesture

import io.panelassistant.android.dashboard.EntityLearningProtocol
import org.json.JSONArray
import org.json.JSONObject

/** One menu entry the Configure card offers for a target: the id after its prefix, and the name to show. */
internal data class GestureTarget(val target: String, val name: String)

/**
 * What the Configure card's menu can point a gesture at in Home Assistant, read with the panel's own account:
 * its dashboards, cameras, scripts and automations. [queried] is false when Home Assistant could not be read.
 */
internal data class GestureTargets(
    val queried: Boolean = false,
    val dashboards: List<GestureTarget> = emptyList(),
    val cameras: List<GestureTarget> = emptyList(),
    val scripts: List<GestureTarget> = emptyList(),
    val automations: List<GestureTarget> = emptyList(),
) {
    companion object {
        private val URL_PATH = Regex("^[a-z0-9_-]+$")

        /** The targets in a dashboard list and a `get_states` result, each sorted by name. */
        fun from(dashboards: List<EntityLearningProtocol.HomeDashboardChoice>, states: JSONArray): GestureTargets {
            val byDomain = mutableMapOf<String, MutableList<GestureTarget>>()
            for (i in 0 until states.length()) {
                val state = states.optJSONObject(i) ?: continue
                val entityId = state.optString("entity_id")
                val domain = entityId.substringBefore('.', "")
                if (domain !in DOMAINS) continue
                val name = state.optJSONObject("attributes")?.optString("friendly_name").orEmpty().ifBlank { entityId }
                byDomain.getOrPut(domain) { mutableListOf() } += GestureTarget(entityId, name)
            }
            fun sorted(list: List<GestureTarget>?) =
                list.orEmpty().sortedWith(compareBy({ it.name.lowercase() }, { it.target }))
            return GestureTargets(
                queried = true,
                dashboards = dashboards.mapNotNull { choice ->
                    choice.path.trim('/').takeIf(URL_PATH::matches)?.let { GestureTarget(it, choice.title) }
                },
                cameras = sorted(byDomain["camera"]),
                scripts = sorted(byDomain["script"]),
                automations = sorted(byDomain["automation"]),
            )
        }

        private val DOMAINS = setOf("camera", "script", "automation")
    }
}

/** The `config/gestures` read: the contract's triggers, the defaults, the shared map with defaults filled, and the targets. */
internal fun gestureConfigJson(
    fleet: Map<String, String>,
    proximity: Boolean,
    targets: GestureTargets,
    waveSwitch: Boolean = true,
): String {
    fun list(items: List<GestureTarget>) = JSONArray().apply {
        items.forEach { put(JSONObject().put("target", it.target).put("name", it.name)) }
    }
    return JSONObject()
        .put("triggers", JSONArray(PanelGestures.TRIGGERS))
        .put("defaults", JSONObject().apply { PanelGestures.TRIGGERS.forEach { put(it, PanelGestures.default(it)) } })
        .put("fleet", JSONObject().apply { PanelGestures.TRIGGERS.forEach { put(it, PanelGestures.effective(it, fleet)) } })
        .put("proximity", proximity)
        // Wake on wave: off, a wave this panel does not set itself does nothing.
        .put("wave_switch", waveSwitch)
        .put(
            "targets",
            JSONObject()
                .put("queried", targets.queried)
                .put("dashboards", list(targets.dashboards))
                .put("cameras", list(targets.cameras))
                .put("scripts", list(targets.scripts))
                .put("automations", list(targets.automations)),
        )
        .toString()
}
