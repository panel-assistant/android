package io.panelassistant.android.http

import io.panelassistant.android.sameOriginDashboardRoute
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.util.DashboardPath

/** What an archive's settings would restore to, and why any of them cannot. */
internal data class RestoreSettingsDecision(
    val accepted: Map<String, String>,
    val errors: List<String>,
)

/**
 * A stored value from an older archive, in the form the current validator can read.
 *
 * `home_dashboard` had no validator before this release, so an archive can hold a whole address. The
 * path canonicalizer refuses a URL scheme, so handing it one returns null and falls back to the
 * original, which then fails validation — and because a restore is all or nothing, that single
 * historical value takes the entire archive with it, precisely when its owner needs it. This panel's
 * own origin is stripped first, exactly as the live store does on upgrade. A route naming a different
 * server is left alone and still refused, rather than silently retargeted at someone else's dashboard.
 */
internal fun restorableSettingValue(key: String, value: String, configuredOrigin: String?): String =
    when (key) {
        "home_dashboard" -> {
            val candidate = sameOriginDashboardRoute(value, configuredOrigin) ?: value
            if (DashboardPath.followsAccountDefault(candidate)) ""
            else DashboardPath.canonical(candidate, preserveRoute = true) ?: value
        }
        else -> value
    }

/** One line about a setting, under the name its owner sees. */
internal fun settingLine(key: String, text: String): String = "${SettingsRegistry.spec(key)?.label ?: key}: $text"

private val OFF_NEEDS_NOTHING = setOf("usb_adb_persist", "bluetooth_proxy", SettingsRegistry.ZIGBEE_SUPERVISION_KEY)

/**
 * Live settings the panel cannot apply because it lacks the required capability. A renderer setting is
 * only stored for the renderer to read, so it travels with the archive even where this panel hides it
 * (Hide Android system bars on a panel with no bar), as it did before it became live.
 */
internal fun unavailableRestoreSettings(values: Map<String, String>, capabilities: Capabilities): List<String> =
    values.filter { (key, value) ->
        SettingsRegistry.spec(key)?.let {
            it.liveApply && it.renderer == io.panelassistant.android.config.RendererApply.NONE &&
                !it.canApplyValue(value, capabilities) &&
                // Off is a safe no-op for a switch this panel lacks, and every panel's own backup carries it:
                // only On needs Meta Portal's USB ADB permission, a Bluetooth radio, or a verified Sonoff layout.
                !(value == "false" && key in OFF_NEEDS_NOTHING) &&
                // Firmware without the recorder has nothing to switch, so either choice is a safe no-op there.
                key != SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY
        } == true
    }.keys.toList()

internal fun RestoreConfigPlan.withAvailableLiveSettings(
    capabilities: Capabilities,
    keepAdbOff: Boolean = false,
): RestoreConfigPlan {
    val skippedReasons = unavailableRestoreSettings(values, capabilities).associateWithTo(linkedMapOf()) {
        settingLine(it, "not restored, because this panel does not have it")
    }
    // Omit conflicting backup choices before they reach the live setting journal.
    if (keepAdbOff) {
        if (values["network_adb"] == "true") {
            skippedReasons["network_adb"] = settingLine("network_adb", "not restored, because Keep ADB off is on")
        }
        if (values["adb_keep_off"] == "false") {
            skippedReasons["adb_keep_off"] = settingLine("adb_keep_off", "stays on; the backup's value was not used")
        }
    }
    val restoringKeepOff = values["adb_keep_off"] == "true" && "adb_keep_off" !in skippedReasons
    if (values["usb_adb_persist"] == "true" && (keepAdbOff || restoringKeepOff)) {
        skippedReasons["usb_adb_persist"] = settingLine("usb_adb_persist", "not restored, because Keep ADB off is on")
    }
    if (skippedReasons.isEmpty()) return this
    return copy(
        values = values - skippedReasons.keys,
        warnings = warnings + skippedReasons.values,
        skipped = skipped + skippedReasons.keys,
    )
}

/** The restore plan's per-setting decision, separated from the transport so it can be asserted. */
internal fun planRestoreSettings(
    migrated: Map<String, String>,
    configuredOrigin: String?,
): RestoreSettingsDecision {
    val accepted = LinkedHashMap<String, String>()
    val errors = ArrayList<String>()
    for ((key, value) in migrated) {
        val spec = SettingsRegistry.spec(key)
        when {
            // Archives cannot set owner-only choices; restore recovery controls REST separately.
            key in SettingsRegistry.ownerOnlyKeys -> Unit
            SettingsRegistry.isPersistedExposure(key) -> {
                val normalized = SettingValue.parseBool(value)?.toString()
                if (normalized == null) errors += "$key: expected a boolean" else accepted[key] = normalized
            }
            spec == null -> errors += "$key: unknown setting"
            spec.readOnly || spec.transient -> errors += "$key: setting cannot be restored"
            else -> when (
                val validated = SettingValue.validate(spec, restorableSettingValue(key, value, configuredOrigin))
            ) {
                is Validation.Ok -> accepted[key] = validated.normalized
                is Validation.Bad -> errors += "$key: ${validated.reason}"
            }
        }
    }
    return RestoreSettingsDecision(accepted, errors)
}
