package io.panelassistant.android.panelassistant

import io.panelassistant.android.config.ChannelOption
import io.panelassistant.android.config.SettingSpec
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.SCREEN_OFF_TIMEOUT_MAX_S
import io.panelassistant.android.control.SCREEN_OFF_TIMEOUT_MIN_S
import io.panelassistant.android.control.ZigbeeHealthState
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.sensors.BatteryTelemetry
import io.panelassistant.android.state.SoftwareUpdates
import io.panelassistant.android.storage.StorageHealthSeverity
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** How a converger state payload becomes a typed value on the native transport (protocol section 7). */
internal enum class PanelAssistantValueKind { BOOLEAN, NUMBER, OPTION, TEXT, LIGHT, UPDATE, BUTTON, MEDIA, EVENT }

/** One channel as the `hello` describes it. Codes and facts only, never display text. */
internal data class PanelAssistantChannelDescriptor(
    val channel: String,
    val platform: String,
    val translationKey: String,
    val uniqueSuffix: String,
    val kind: PanelAssistantValueKind,
    val family: String? = null,
    val index: Int? = null,
    val entityCategory: String? = null,
    val enabledDefault: Boolean = true,
    val deviceClass: String? = null,
    val unit: String? = null,
    val stateClass: String? = null,
    val forceUpdate: Boolean = false,
    /** The closed value set: each wire code with the label the handlers and state payloads use. */
    val choices: List<ChannelOption>? = null,
    val min: Number? = null,
    val max: Number? = null,
    val step: Number? = null,
) {
    /** The option codes the wire carries. */
    val options: List<String>? get() = choices?.map { it.code }

    fun code(label: String): String? = choices?.firstOrNull { it.label == label }?.code

    fun toJson(): JSONObject = JSONObject()
        .put("channel", channel)
        .put("platform", platform)
        .put("translation_key", translationKey)
        .put("unique_suffix", uniqueSuffix)
        .put("family", family ?: JSONObject.NULL)
        .put("index", index ?: JSONObject.NULL)
        .put("entity_category", entityCategory ?: JSONObject.NULL)
        .put("enabled_default", enabledDefault)
        .put("device_class", deviceClass ?: JSONObject.NULL)
        .put("unit", unit ?: JSONObject.NULL)
        .put("state_class", stateClass ?: JSONObject.NULL)
        .put("force_update", forceUpdate)
        .put("options", options?.let(::JSONArray) ?: JSONObject.NULL)
        .put("min", min ?: JSONObject.NULL)
        .put("max", max ?: JSONObject.NULL)
        .put("step", step ?: JSONObject.NULL)
}

/**
 * The native transport's view of the converger's channels: registry-backed entities from their
 * [SettingsRegistry] channel id and typed facts, and the remaining entities from the typed descriptors
 * below. `unique_suffix` is the entity's historical unique id after `<panel>_`, so existing entities keep
 * their identity.
 */
internal object PanelAssistantChannelCatalog {
    /** The button events every panel reports; a profile adds its own ([buttonDescriptor]). */
    private val COMMON_BUTTON_EVENT_TYPES = setOf(
        "KEYCODE_POWER", "KEYCODE_MUTE", "KEYCODE_F", "KEYCODE_F1", "KEYCODE_F2", "KEYCODE_F3",
        "KEYCODE_F4", "KEYCODE_BACK", "KEYCODE_HOME", "KEYCODE_DPAD_CENTER", "KEYCODE_VOLUME_UP",
        "KEYCODE_VOLUME_DOWN",
    )

    /** Known former channels: hello states their retirement so existing native entities are removed. */
    val RETIRED_CHANNELS: Set<String> = setOf(
        "camera_snapshot", "self_update", "update_channel", "companion_auto_update", "companion_update_channel", "webview_auto_update",
        "update_companion",
    )


    private val FAMILY = Regex("^(relay|button_led|output)([1-9][0-9]*)$")

    private val registryByChannel: Map<String, SettingSpec> by lazy {
        SettingsRegistry.haCapable().associateBy { requireNotNull(it.ha).channel }
    }

    /** Built descriptors by wire channel, [UNDESCRIBED] for a channel this build does not know. */
    private val built = ConcurrentHashMap<String, Any>()
    private val UNDESCRIBED = Any()

    /**
     * The descriptor of a wire channel, or null when this build does not know it. A descriptor is fixed for
     * the build, and the session loop asks for every channel on each pass, so each is built once.
     */
    fun describe(wire: String): PanelAssistantChannelDescriptor? =
        built.getOrPut(wire) { build(wire) ?: UNDESCRIBED } as? PanelAssistantChannelDescriptor

    private fun build(wire: String): PanelAssistantChannelDescriptor? {
        FAMILY.matchEntire(wire)?.let { match ->
            val family = match.groupValues[1]
            // Relays and digital outputs are switches; a button LED is an on/off light.
            val isSwitch = family != "button_led"
            return PanelAssistantChannelDescriptor(
                channel = wire,
                platform = if (isSwitch) "switch" else "light",
                translationKey = family,
                uniqueSuffix = wire,
                kind = if (isSwitch) PanelAssistantValueKind.BOOLEAN else PanelAssistantValueKind.LIGHT,
                family = family,
                index = match.groupValues[2].toInt(),
            )
        }
        HAND_WRITTEN[wire]?.let { return it }
        return registryByChannel[wire]?.let(::describe)
    }

    /** The descriptor of a registry-backed channel, from its declared facts alone. */
    internal fun describe(spec: SettingSpec): PanelAssistantChannelDescriptor {
        val entity = requireNotNull(spec.ha)
        val facts = entity.facts
        val platform = entity.component
        val kind = when (platform) {
            "switch", "binary_sensor" -> PanelAssistantValueKind.BOOLEAN
            "number" -> PanelAssistantValueKind.NUMBER
            "select" -> PanelAssistantValueKind.OPTION
            "light" -> PanelAssistantValueKind.LIGHT
            "text" -> PanelAssistantValueKind.TEXT
            else -> when {
                facts.options != null -> PanelAssistantValueKind.OPTION
                facts.text -> PanelAssistantValueKind.TEXT
                else -> PanelAssistantValueKind.NUMBER
            }
        }
        return PanelAssistantChannelDescriptor(
            channel = entity.channel,
            platform = platform,
            translationKey = entity.channel,
            uniqueSuffix = entity.objectSuffix,
            kind = kind,
            entityCategory = facts.entityCategory,
            enabledDefault = spec.haExposedByDefault,
            deviceClass = facts.deviceClass,
            unit = facts.unit,
            stateClass = facts.stateClass,
            forceUpdate = entity.periodicRefresh,
            choices = facts.options,
            min = facts.min,
            max = facts.max,
            step = facts.step,
        )
    }

    private fun wireOnly(channel: String, platform: String, choices: List<ChannelOption>? = null) =
        PanelAssistantChannelDescriptor(
            channel = channel,
            platform = platform,
            translationKey = channel,
            // The id earlier entities were created under, so a later entity attaches to the same suffix.
            uniqueSuffix = channel,
            kind = if (choices == null) PanelAssistantValueKind.BOOLEAN else PanelAssistantValueKind.OPTION,
            entityCategory = "config",
            // Wire-only settings (protocol section 15).
            enabledDefault = false,
            choices = choices,
        )

    /**
     * The hardware button event channel, whose event types are the common set plus those this profile adds.
     * The wire carries lowercase codes (protocol codes are lowercase); each code's label is the `KEYCODE_…`
     * name the button bus emits.
     */
    fun buttonDescriptor(profileEventTypes: Set<String> = emptySet()) = PanelAssistantChannelDescriptor(
        channel = "button", platform = "event", translationKey = "button", uniqueSuffix = "button",
        kind = PanelAssistantValueKind.EVENT,
        choices = (COMMON_BUTTON_EVENT_TYPES + profileEventTypes).sorted()
            .map { ChannelOption(it.lowercase(Locale.ROOT), it) },
    )


    /** A value set whose state payloads are already the codes. */
    private fun sameAsCode(codes: List<String>) = codes.map { ChannelOption(it, it) }

    private fun batteryMeasurement(channel: String, deviceClass: String, unit: String) =
        PanelAssistantChannelDescriptor(
            channel = channel, platform = "sensor", translationKey = channel, uniqueSuffix = channel,
            kind = PanelAssistantValueKind.NUMBER, entityCategory = "diagnostic",
            deviceClass = deviceClass, unit = unit, stateClass = "measurement",
        )

    private fun batteryEnum(channel: String, codes: Collection<String>) =
        PanelAssistantChannelDescriptor(
            channel = channel, platform = "sensor", translationKey = channel, uniqueSuffix = channel,
            kind = PanelAssistantValueKind.OPTION, entityCategory = "diagnostic",
            deviceClass = "enum", choices = sameAsCode(codes.toList()),
        )

    private val HAND_WRITTEN: Map<String, PanelAssistantChannelDescriptor> = listOf(
        PanelAssistantChannelDescriptor(
            channel = "diag_usb_debugging", platform = "binary_sensor", translationKey = "usb_debugging",
            uniqueSuffix = "usb_debugging", kind = PanelAssistantValueKind.BOOLEAN, entityCategory = "diagnostic",
        ),
        PanelAssistantChannelDescriptor(
            channel = "camera_enabled", platform = "camera", translationKey = "camera",
            uniqueSuffix = "camera", kind = PanelAssistantValueKind.BOOLEAN,
        ),
        // Sound without a picture, on a panel without a camera; Panel Assistant adds it hidden.
        PanelAssistantChannelDescriptor(
            channel = "intercom", platform = "camera", translationKey = "intercom",
            uniqueSuffix = "intercom", kind = PanelAssistantValueKind.BOOLEAN,
        ),
        PanelAssistantChannelDescriptor(
            channel = "led", platform = "light", translationKey = "led", uniqueSuffix = "led",
            kind = PanelAssistantValueKind.LIGHT, choices = sameAsCode(listOf("none", "strobe", "blink", "pulse")),
        ),
        PanelAssistantChannelDescriptor(
            channel = "buttons", platform = "light", translationKey = "buttons", uniqueSuffix = "buttons",
            kind = PanelAssistantValueKind.LIGHT,
        ),
        // The media player (protocol section 18).
        PanelAssistantChannelDescriptor(
            channel = "media", platform = "media_player", translationKey = "media", uniqueSuffix = "media",
            kind = PanelAssistantValueKind.MEDIA,
        ),
        PanelAssistantChannelDescriptor(
            channel = "navigate", platform = "text", translationKey = "navigate", uniqueSuffix = "navigate",
            kind = PanelAssistantValueKind.TEXT,
        ),
        // Both show what is on the panel to anyone who can read the entity, so the owner turns them on.
        PanelAssistantChannelDescriptor(
            channel = "current_route", platform = "sensor", translationKey = "current_route",
            uniqueSuffix = "current_route", kind = PanelAssistantValueKind.TEXT, entityCategory = "diagnostic",
            enabledDefault = false,
        ),
        PanelAssistantChannelDescriptor(
            channel = "screenshot", platform = "camera", translationKey = "screenshot",
            uniqueSuffix = "screenshot", kind = PanelAssistantValueKind.BOOLEAN, entityCategory = "diagnostic",
            enabledDefault = false,
        ),
        PanelAssistantChannelDescriptor(
            channel = "home_dashboard", platform = "text", translationKey = "home_dashboard",
            uniqueSuffix = "home_dashboard", kind = PanelAssistantValueKind.TEXT, entityCategory = "config",
        ),
        PanelAssistantChannelDescriptor(
            channel = "screen_off_timeout", platform = "number", translationKey = "screen_off_timeout",
            uniqueSuffix = "screen_off_timeout", kind = PanelAssistantValueKind.NUMBER, entityCategory = "config",
            enabledDefault = false, unit = "s", min = SCREEN_OFF_TIMEOUT_MIN_S, max = SCREEN_OFF_TIMEOUT_MAX_S, step = 1,
        ),
        PanelAssistantChannelDescriptor(
            channel = "reload", platform = "button", translationKey = "reload",
            uniqueSuffix = "reload", kind = PanelAssistantValueKind.BUTTON,
        ),
        PanelAssistantChannelDescriptor(
            channel = "restart_app", platform = "button", translationKey = "restart_app",
            uniqueSuffix = "restart_app", kind = PanelAssistantValueKind.BUTTON,
            deviceClass = "restart", enabledDefault = false,
        ),
        // Shows the panel's name full screen so an owner can tell which physical panel is which.
        PanelAssistantChannelDescriptor(
            channel = "identify", platform = "button", translationKey = "identify",
            uniqueSuffix = "identify", kind = PanelAssistantValueKind.BUTTON, deviceClass = "identify",
        ),
        // Voice commands open these over the panel's own dashboard; the buttons stay off by default.
        PanelAssistantChannelDescriptor(
            channel = "android_settings", platform = "button", translationKey = "android_settings",
            uniqueSuffix = "android_settings", kind = PanelAssistantValueKind.BUTTON, enabledDefault = false,
        ),
        PanelAssistantChannelDescriptor(
            channel = "launcher", platform = "button", translationKey = "launcher",
            uniqueSuffix = "launcher", kind = PanelAssistantValueKind.BUTTON, enabledDefault = false,
        ),
        // Automations bring the dashboard forward or go Back with these, so they are on by default.
        PanelAssistantChannelDescriptor(
            channel = "dashboard", platform = "button", translationKey = "dashboard",
            uniqueSuffix = "dashboard", kind = PanelAssistantValueKind.BUTTON,
        ),
        PanelAssistantChannelDescriptor(
            channel = "back", platform = "button", translationKey = "back",
            uniqueSuffix = "back", kind = PanelAssistantValueKind.BUTTON,
        ),
        PanelAssistantChannelDescriptor(
            channel = "recents", platform = "button", translationKey = "recents",
            uniqueSuffix = "recents", kind = PanelAssistantValueKind.BUTTON, enabledDefault = false,
        ),
        PanelAssistantChannelDescriptor(
            channel = "reboot", platform = "button", translationKey = "reboot",
            uniqueSuffix = "reboot", kind = PanelAssistantValueKind.BUTTON, deviceClass = "restart",
        ),
        PanelAssistantChannelDescriptor(
            channel = "storage_health", platform = "sensor", translationKey = "storage_health",
            uniqueSuffix = "storage_health", kind = PanelAssistantValueKind.OPTION, entityCategory = "diagnostic",
            choices = sameAsCode(StorageHealthSeverity.entries.map { it.name.lowercase(Locale.ROOT) }),
        ),
        PanelAssistantChannelDescriptor(
            channel = "zigbee_gateway_health", platform = "sensor", translationKey = "zigbee_gateway_health",
            uniqueSuffix = "zigbee_gateway_health", kind = PanelAssistantValueKind.OPTION,
            entityCategory = "diagnostic", choices = sameAsCode(ZigbeeHealthState.entries.map { it.wireValue }),
        ),
        batteryMeasurement("battery_level", "battery", "%"),
        batteryMeasurement("battery_temperature", "temperature", "°C"),
        batteryEnum("battery_status", BatteryTelemetry.statusCodes.values),
        batteryEnum("battery_health", BatteryTelemetry.healthCodes.values),
        PanelAssistantChannelDescriptor(
            channel = "external_power", platform = "binary_sensor", translationKey = "external_power",
            uniqueSuffix = "external_power", kind = PanelAssistantValueKind.BOOLEAN,
            entityCategory = "diagnostic", deviceClass = "plug",
        ),
        buttonDescriptor(),
        // The configurable gestures whose action runs in Home Assistant (Central panel gesture configuration).
        PanelAssistantChannelDescriptor(
            channel = "gesture", platform = "event", translationKey = "gesture", uniqueSuffix = "gesture",
            kind = PanelAssistantValueKind.EVENT, choices = sameAsCode(PanelGestures.TRIGGERS),
        ),
        wireOnly("watchdog", "switch"),
        wireOnly("silence_boot_chime", "switch"),
        wireOnly("prevent_idle_dim", "switch"),
        wireOnly("zigbee_router", "switch"),
        PanelAssistantChannelDescriptor(
            channel = SoftwareUpdates.CHANNEL, platform = "update", translationKey = SoftwareUpdates.CHANNEL,
            uniqueSuffix = "ha_paneld_update", kind = PanelAssistantValueKind.UPDATE, entityCategory = "config",
        ),
    ).associateBy { it.channel }
}
