package io.panelassistant.android.persistence

/**
 * What the running app knows of its settings, which is never older than the database. A setting that is in neither list
 * was not seen when its group was read, for example because of a damaged index, and the database may still have it.
 */
internal data class SettingsInMemory(
    val values: List<ConfigVault.StateRow>,
    /** What the app removed itself. */
    val removed: Set<Pair<String, String>> = emptySet(),
) {
    /** An [older] copy counts for all that the app has not [changed], because the app may have read a damaged database. */
    fun over(older: SettingsInMemory, changed: Set<Pair<String, String>>): SettingsInMemory {
        val known = older.values.map { it.name }.toSet() + older.removed - changed
        return SettingsInMemory(
            values.filter { it.name !in known } + older.values.filter { it.name !in changed },
            removed + (older.removed - changed),
        )
    }

    fun encode(): String = ConfigVault.encode(
        ConfigVault.Export(values + removed.map { (group, key) -> ConfigVault.StateRow(group, key, REMOVED, null, 0L) }, emptyMap()),
    )

    companion object {
        private const val REMOVED = "removed"

        /** Null for anything that is not a whole copy. */
        fun decode(text: String): SettingsInMemory? = ConfigVault.decode(text)?.rows?.partition { it.type != REMOVED }
            ?.let { (values, removed) -> SettingsInMemory(values, removed.map { it.name }.toSet()) }
    }
}

internal val ConfigVault.StateRow.name: Pair<String, String> get() = namespace to key
