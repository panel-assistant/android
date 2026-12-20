package io.panelassistant.android.http

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingType
import io.panelassistant.android.dashboardEntityLearningEnabled

/** A setting's effective current value: controller-sourced live state where it exists, identity
 *  fields resolved (panel_id auto-derives when unset), else the persisted value. */
internal fun effectiveSettingValue(config: Config, spec: io.panelassistant.android.config.SettingSpec, live: Map<String, String>): String =
    live[spec.key] ?: when (spec.key) {
        "panel_id" -> config.panelId
        "friendly_name" -> config.friendlyName
        "dashboard_entity_learning" -> if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
            config.dashboardEntityLearningEnabled.toString()
        } else config.getRaw(spec)
        // Raw reads remain available to migration; effective snapshots share the typed runtime range.
        else -> if (spec.type == SettingType.INT) config.intPrefInRange(spec.key).toString() else config.getRaw(spec)
    }
