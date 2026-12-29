package io.panelassistant.android.util

import io.panelassistant.android.Config
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.http.RevisionStore
import java.io.File
import java.util.LinkedHashMap

/** Durable, private config snapshot taken immediately before replacing the running APK. */
internal object ConfigUpgradeBackup {
    /** [config] is the running service's own: only it carries the panel's profile, which decides the unset values. */
    fun snapshot(config: Config, filesDir: File): Boolean = runCatching {
        val values = LinkedHashMap<String, String>()
        SettingsRegistry.settable().forEach { spec -> values[spec.key] = config.getRaw(spec) }
        SettingsRegistry.haCapable().forEach { spec ->
            values[SettingsRegistry.exposureKey(spec)] = config.haExposed(spec.key).toString()
        }
        values.putAll(config.dashboardEntityBackupState().revisionValues())
        RevisionStore(filesDir).snapshot { id ->
            ConfigBundle.fromValues(
                values,
                kind = ConfigBundle.KIND_REVISION,
                exportedAt = id.toString(),
                exportedBy = config.panelId,
            )
        } != null
    }.getOrDefault(false)
}
