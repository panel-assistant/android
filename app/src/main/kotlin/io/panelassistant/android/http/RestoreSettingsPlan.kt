package io.panelassistant.android.http

import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation

/** What an archive's settings would restore to, and why any of them cannot. */
internal data class RestoreSettingsDecision(
    val accepted: Map<String, String>,
    val errors: List<String>,
)

/** One line about a setting, under the name its owner sees. */
internal fun settingLine(key: String, text: String): String = "${SettingsRegistry.spec(key)?.label ?: key}: $text"

/**
 * Switches whose OFF handler clears persisted intent without the capability required for ON.
 * Keeping OFF dispatched lets a restore clear a choice enabled before the capability lapsed,
 * instead of silently leaving it on until privilege or hardware returns.
 */
private val OFF_NEEDS_NOTHING = setOf(
    "usb_adb_persist",
    "bluetooth_proxy",
    SettingsRegistry.ZIGBEE_SUPERVISION_KEY,
    "voice_enabled",
    "room_noise_sensor",
    "adaptive_volume",
)

/**
 * Live settings the panel cannot apply because it lacks the required capability. A renderer setting is
 * only stored for the renderer to read, so it travels with the archive even where this panel hides it
 * (Hide Android system bars on a panel with no bar), as it did before it became live.
 */
internal fun unapplicableLiveSettings(values: Map<String, String>, capabilities: Capabilities): List<String> =
    values.filter { (key, value) ->
        SettingsRegistry.spec(key)?.let {
            it.liveApply && it.renderer == io.panelassistant.android.config.RendererApply.NONE &&
                !it.canApplyValue(value, capabilities) &&
                !(value == "false" && key in OFF_NEEDS_NOTHING) &&
                // Firmware without the recorder has nothing to switch, while a panel whose su lapsed still
                // needs the handler to persist the owner's choice or fail visibly instead of leaving stop=true.
                key != SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY
        } == true
    }.keys.toList()

/**
 * Whether omitting [spec] = [desired] from live apply leaves a different durable, live, or queued choice
 * on this panel. Checks unmasked Network ADB ownership ([io.panelassistant.android.control.networkAdbOwned])
 * and pending journal intent so neither a temporary helper lease nor a queued ON can hide a differing
 * withheld OFF.
 */
internal fun withheldChoiceDiffersFromPanel(
    spec: io.panelassistant.android.config.SettingSpec,
    desired: String?,
    config: io.panelassistant.android.Config,
    live: Map<String, String> = emptyMap(),
    pending: Map<String, String> = emptyMap(),
): Boolean {
    if (desired == null) return false
    if (spec.key in pending && pending[spec.key] != desired) return true
    if (spec.key == "network_adb" &&
        io.panelassistant.android.control.networkAdbOwned(config).toString() != desired
    ) return true
    return effectiveSettingValue(config, spec, live) != desired
}

/**
 * Subset of [unapplicableLiveSettings] where omitting the archive's value would drop a real choice:
 * either the archive differs from this panel's effective default, or it differs from the value
 * currently stored, live, or queued on this panel (for example `network_adb=false` after enabling it
 * and losing root). Only these make a restore or import partial.
 */
internal fun unavailableRestoreSettings(
    values: Map<String, String>,
    capabilities: Capabilities,
    differsFromCurrent: (io.panelassistant.android.config.SettingSpec, String?) -> Boolean = { _, _ -> false },
    defaultFor: (io.panelassistant.android.config.SettingSpec) -> String = { it.defaultFor(capabilities) },
): List<String> =
    unapplicableLiveSettings(values, capabilities).filter { key ->
        // When gesture_overrides travels in the same archive, it already carries this panel's wave choice;
        // wake_on_wave also reflects household shared gestures even on a panel without a proximity sensor.
        if (key == "wake_on_wave" && io.panelassistant.android.gesture.PanelGestures.OVERRIDES_KEY in values) return@filter false
        val spec = SettingsRegistry.spec(key) ?: return@filter true
        val desired = values[key]
        desired != defaultFor(spec) || differsFromCurrent(spec, desired)
    }

internal fun RestoreConfigPlan.withAvailableLiveSettings(
    capabilities: Capabilities,
    keepAdbOff: Boolean = false,
    differsFromCurrent: (io.panelassistant.android.config.SettingSpec, String?) -> Boolean = { _, _ -> false },
    defaultFor: (io.panelassistant.android.config.SettingSpec) -> String = { it.defaultFor(capabilities) },
): RestoreConfigPlan {
    val unapplicable = unapplicableLiveSettings(values, capabilities)
    val skippedReasons = unavailableRestoreSettings(values, capabilities, differsFromCurrent, defaultFor).associateWithTo(linkedMapOf()) {
        settingLine(it, "not restored, because this panel does not have it")
    }
    // Omit conflicting backup choices before they reach the live setting journal.
    val keepAdbOffSkipped = linkedSetOf<String>()
    if (keepAdbOff) {
        if (values["network_adb"] == "true") {
            skippedReasons["network_adb"] = settingLine("network_adb", "not restored, because Keep ADB off is on")
            keepAdbOffSkipped += "network_adb"
        }
        if (values["adb_keep_off"] == "false") {
            skippedReasons["adb_keep_off"] = settingLine("adb_keep_off", "stays on; the backup's value was not used")
            keepAdbOffSkipped += "adb_keep_off"
        }
    }
    val restoringKeepOff = values["adb_keep_off"] == "true" && "adb_keep_off" !in skippedReasons
    if (values["usb_adb_persist"] == "true" && (keepAdbOff || restoringKeepOff)) {
        skippedReasons["usb_adb_persist"] = settingLine("usb_adb_persist", "not restored, because Keep ADB off is on")
        keepAdbOffSkipped += "usb_adb_persist"
    }
    val omitted = unapplicable.toSet() + skippedReasons.keys
    if (omitted.isEmpty()) return this
    return copy(
        values = values - omitted,
        warnings = warnings + skippedReasons.values,
        skipped = skipped + skippedReasons.keys,
        keepAdbOffSkipped = this.keepAdbOffSkipped + keepAdbOffSkipped,
    )
}

/** The restore plan's per-setting decision, separated from the transport so it can be asserted. */
internal fun planRestoreSettings(
    migrated: Map<String, String>,
): RestoreSettingsDecision {
    val accepted = LinkedHashMap<String, String>()
    val errors = ArrayList<String>()
    for ((key, value) in migrated) {
        val spec = SettingsRegistry.spec(key)
        when {
            // Archives cannot set owner-only choices; restore recovery controls REST separately.
            key in SettingsRegistry.neverRestoredKeys -> Unit
            SettingsRegistry.isPersistedExposure(key) -> {
                val normalized = SettingValue.parseBool(value)?.toString()
                if (normalized == null) errors += "$key: expected a boolean" else accepted[key] = normalized
            }
            spec == null -> errors += "$key: unknown setting"
            spec.readOnly || spec.transient -> errors += "$key: setting cannot be restored"
            else -> when (
                val validated = SettingValue.validate(spec, value)
            ) {
                is Validation.Ok -> accepted[key] = validated.normalized
                is Validation.Bad -> errors += "$key: ${validated.reason}"
            }
        }
    }
    return RestoreSettingsDecision(accepted, errors)
}
