package io.panelassistant.android.config

/**
 * Ordered schema-migration chain for config bundles. Each [Migration] upgrades a values map from
 * schema N to N+1 (rename a key, retype a value, supply a default for a newly-added setting). Pure.
 *
 * Policy (a fleet updates asynchronously, so be lenient):
 *  - older bundle (schema < current): run the chain to upgrade it to the current shape.
 *  - newer bundle (schema > current): tolerate-and-warn; apply what is recognised, never hard-fail.
 */
object Migrations {
    private const val FIRST_CHAIN_SCHEMA = 17

    fun interface Migration {
        /** Transform the values map in place from schema N to N+1. */
        fun apply(values: MutableMap<String, String>)
    }

    /**
     * CHAIN[i] migrates schema (17+i) → (18+i): 1.0.0 stored schema 17, and what 1.0 pre-releases stored as 15
     * and 16 has the same shape. When the persisted shape next changes, bump [SettingsRegistry.SCHEMA] and
     * append the transform here.
     */
    val CHAIN: List<Migration> = listOf(
        // Schema 18 replaces the auto-sleep activity source with the presence mode. Home Assistant and
        // touch carry across; the panel sensor's mode depends on the importing panel's wizard model,
        // which a values map cannot see, so it leaves the target's own presence choice in place.
        Migration { values ->
            legacyPresenceMode(values.remove(SettingsRegistry.LEGACY_AUTO_SLEEP_SOURCE_KEY))
                ?.let { values.putIfAbsent(SettingsRegistry.PRESENCE_MODE_KEY, it) }
        },
        // Schema 19 adds the voice capture route settings. An older bundle carries none of them, and an
        // omitted key leaves the target's own choice alone; their default, `auto`, is the only route an
        // older panel had.
        Migration { },
    )

    /** The presence mode an explicit legacy auto-sleep source decides by itself; null for the panel sensor. */
    internal fun legacyPresenceMode(source: String?): String? = when (source?.trim()) {
        "home_assistant" -> "home_assistant"
        "touch" -> "off"
        else -> null
    }

    /**
     * Upgrade [values] from [fromSchema] to [SettingsRegistry.SCHEMA]. Returns the migrated map plus
     * any warnings (e.g. a newer-than-current bundle). Callers refuse a schema from before 1.0
     * ([SettingsRegistry.isBeforeVersion1]) first.
     */
    fun migrate(fromSchema: Int, values: Map<String, String>): Pair<Map<String, String>, List<String>> {
        val current = SettingsRegistry.SCHEMA
        val warnings = mutableListOf<String>()
        val m = LinkedHashMap(values)
        when {
            fromSchema == current -> Unit
            fromSchema < current -> {
                CHAIN.drop((fromSchema - FIRST_CHAIN_SCHEMA).coerceAtLeast(0)).forEach { it.apply(m) }
            }
            else -> warnings.add(
                "bundle schema $fromSchema is newer than this panel (schema $current); " +
                    "unrecognised-shape values may be ignored",
            )
        }
        m.keys.removeAll { SettingsRegistry.isRetired(it) || it in SettingsRegistry.LEGACY_LOG_SINK_KEYS }
        return m to warnings
    }
}
