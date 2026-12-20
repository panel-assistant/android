package io.panelassistant.android.util

import android.content.Context
import io.panelassistant.android.Config
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.http.RevisionStore
import java.io.File
import java.util.LinkedHashMap

/** Durable, private config snapshot taken immediately before replacing the running APK. */
internal object ConfigUpgradeBackup {
    fun snapshot(context: Context): Boolean = runCatching {
        snapshot(Config(context), context.filesDir)
    }.getOrDefault(false)

    fun snapshot(config: Config, filesDir: File): Boolean = runCatching {
        val values = LinkedHashMap<String, String>()
        SettingsRegistry.settable().forEach { spec -> values[spec.key] = config.getRaw(spec) }
        SettingsRegistry.persistedExposureDefaults().forEach { (key, default) ->
            values[key] = config.haExposed(key.removePrefix(SettingsRegistry.HA_EXPOSE_PREFIX), default).toString()
        }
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
