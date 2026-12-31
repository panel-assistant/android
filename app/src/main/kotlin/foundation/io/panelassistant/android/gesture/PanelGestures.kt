package io.panelassistant.android.gesture

import org.json.JSONObject

/**
 * The panel side of the gesture contract Panel Assistant shares with every panel: the closed set of trigger
 * ids, the action strings, the built-in defaults, and the shared map delivered in `shared_settings.apply` as
 * `settings.gestures = {"bindings": {<trigger>: <action>}}`. The effective action of a trigger is the panel's
 * own choice ([OVERRIDES_KEY]), else the shared map's entry, else the default. An unknown trigger or an action this build does not know is ignored, so that
 * trigger keeps its default.
 */
internal object PanelGestures {
    /** Not caught: the touch is the dashboard's, as on a panel with no gestures. */
    const val NONE = "none"
    /** Caught and ignored ("Nothing"): the panel takes the touch, so the dashboard never sees it, and does nothing. */
    const val IGNORE = "ignore"

    /** The panel's own choices: a registry key holding a JSON object of trigger to action. */
    const val OVERRIDES_KEY = "gesture_overrides"

    const val EDGE_TOP = "edge_top"
    const val EDGE_LEFT = "edge_left"
    const val EDGE_RIGHT = "edge_right"
    const val TWO_LEFT = "two_left"
    const val TWO_RIGHT = "two_right"
    const val TWO_UP = "two_up"
    const val TWO_DOWN = "two_down"
    const val TWO_DOUBLE_TAP = "two_double_tap"
    const val HOLD_TOP_LEFT = "hold_top_left"
    const val HOLD_TOP_RIGHT = "hold_top_right"
    const val HOLD_BOTTOM_LEFT = "hold_bottom_left"
    const val HOLD_BOTTOM_RIGHT = "hold_bottom_right"
    const val WAVE = "wave"

    /** Every trigger, in the contract's order. The `gesture` event channel's options are these. */
    val TRIGGERS: List<String> = listOf(
        EDGE_TOP, EDGE_LEFT, EDGE_RIGHT, TWO_LEFT, TWO_RIGHT, TWO_UP, TWO_DOWN, TWO_DOUBLE_TAP,
        HOLD_TOP_LEFT, HOLD_TOP_RIGHT, HOLD_BOTTOM_LEFT, HOLD_BOTTOM_RIGHT, WAVE,
    )

    const val RELOAD = "reload"
    const val WAKE = "wake"

    /**
     * Today's behaviour: the top pull reloads; nothing else does anything. A wave does nothing until it is
     * set (Wake on wave has always been opt-in); a panel that had it on keeps Wake as its own choice.
     */
    private val DEFAULTS = mapOf(EDGE_TOP to RELOAD)

    const val SEARCH = "search"
    const val GUIDE = "guide"
    const val ASSIST_STOP = "assist_stop"
    const val PLAY_PAUSE = "play_pause"

    /** Panel-side actions with no target. */
    private val PANEL_ACTIONS = setOf(
        "back", "next_view", "previous_view", "default_dashboard", RELOAD, WAKE, "screen_off",
        "brightness_up", "brightness_down", "navbar", "settings", "launcher", "lock", "assist",
        SEARCH, GUIDE, ASSIST_STOP, PLAY_PAUSE,
    )
    private val ACCEPTED_ONLY = setOf("screensaver")

    const val DASHBOARD_PREFIX = "dashboard:"
    const val CAMERA_PREFIX = "camera:"
    private const val SCRIPT_PREFIX = "script:"
    private const val AUTOMATION_PREFIX = "automation:"
    private val HOME_ASSISTANT_ACTIONS = setOf("area:lights_off", "area:lights_on", "event")

    /**
     * The fixed actions and target prefixes this panel can run or forward to Panel Assistant, which is what the
     * gesture menus offer. Search, the guide and a camera are drawn on the panel's own dashboard; media needs a
     * [speaker]. Stop Assist needs something that listens or speaks: announcements and timers play on a panel
     * with no [microphone]. [supported] never depends on this, so a saved choice is kept on a panel that has
     * lost the means to run it.
     */
    fun performedActions(
        ownDashboard: Boolean,
        speaker: Boolean,
        microphone: Boolean,
        overlayNavbar: Boolean = true,
    ): List<String> =
        (PANEL_ACTIONS + HOME_ASSISTANT_ACTIONS + listOf(DASHBOARD_PREFIX, CAMERA_PREFIX, SCRIPT_PREFIX, AUTOMATION_PREFIX))
            .filter { action ->
                when (action) {
                    SEARCH, GUIDE, CAMERA_PREFIX -> ownDashboard
                    "navbar" -> overlayNavbar
                    PLAY_PAUSE -> speaker
                    ASSIST_STOP -> speaker || microphone
                    else -> true
                }
            }

    // Home Assistant's own shapes: a Lovelace url_path, and an object id after the domain.
    private val URL_PATH = Regex("^[a-z0-9_-]+$")
    private val OBJECT_ID = Regex("^[a-z0-9_]+$")

    fun default(trigger: String): String = DEFAULTS[trigger] ?: NONE

    /** Whether [action] is one this build knows, including those it accepts and does not perform yet. */
    fun supported(action: String): Boolean = action == NONE || action == IGNORE || action in PANEL_ACTIONS ||
        action in ACCEPTED_ONLY || action in HOME_ASSISTANT_ACTIONS ||
        target(action, DASHBOARD_PREFIX, null)?.let(URL_PATH::matches) == true ||
        target(action, CAMERA_PREFIX, "camera.") != null ||
        target(action, SCRIPT_PREFIX, "script.") != null ||
        target(action, AUTOMATION_PREFIX, "automation.") != null

    /** Run by Panel Assistant: the panel only reports the trigger on the `gesture` event channel. */
    fun homeAssistantSide(action: String): Boolean = action in HOME_ASSISTANT_ACTIONS ||
        target(action, SCRIPT_PREFIX, "script.") != null || target(action, AUTOMATION_PREFIX, "automation.") != null

    /** The entity id or url_path after [prefix], when it has the shape Home Assistant gives it. */
    private fun target(action: String, prefix: String, domain: String?): String? {
        if (!action.startsWith(prefix)) return null
        val value = action.substring(prefix.length)
        if (domain == null) return value
        return value.takeIf { it.startsWith(domain) && OBJECT_ID.matches(it.substring(domain.length)) }
    }

    /**
     * The action [trigger] performs: this panel's own choice ([overrides]), else [fleet] (the applied map;
     * empty when none was applied), else the default.
     */
    fun effective(trigger: String, fleet: Map<String, String>, overrides: Map<String, String> = emptyMap()): String =
        overrides[trigger] ?: fleet[trigger] ?: default(trigger)

    /**
     * The validated bindings of a `settings.gestures` value, or null when its shape is not the contract's (a
     * refusal, like any other invalid setting). Entries for unknown triggers, and values that are not a string
     * this build supports, are dropped, so those triggers keep their defaults.
     */
    fun parse(gestures: Any?): Map<String, String>? {
        val bindings = (gestures as? JSONObject)?.opt("bindings") as? JSONObject ?: return null
        return TRIGGERS.mapNotNull { trigger ->
            (bindings.opt(trigger) as? String)?.takeIf(::supported)?.let { trigger to it }
        }.toMap()
    }

    fun toJson(bindings: Map<String, String>): String = JSONObject().apply {
        TRIGGERS.forEach { trigger -> bindings[trigger]?.let { put(trigger, it) } }
    }.toString()

    /** A stored map, read back with the same validation as it was written with. */
    fun fromJson(raw: String?): Map<String, String> {
        val json = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return emptyMap()
        return parse(JSONObject().put("bindings", json)).orEmpty()
    }
}
