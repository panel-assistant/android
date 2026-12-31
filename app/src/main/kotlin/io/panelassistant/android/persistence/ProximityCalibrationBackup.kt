package io.panelassistant.android.persistence

import android.content.Context
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.insertProximityModelIfAbsent
import io.panelassistant.android.dashboard.readLiveCatalog
import io.panelassistant.android.dashboard.readProximityModel
import io.panelassistant.android.dashboard.readProximityModels
import io.panelassistant.android.dashboard.readThenClose
import io.panelassistant.android.sensors.ProximityCalibrationRuntime
import io.panelassistant.android.util.Json
import org.json.JSONObject

/**
 * The saved proximity calibration, carried in the backup manifest so the original installation can
 * recover a missing calibration.
 *
 * It lives in its own table, not `app_state`, so the state dump never held it. The section is inline in the
 * manifest rather than a new archive entry, because a build that predates it refuses any undeclared entry
 * but ignores an unknown manifest member. Each row keeps its store key, which hashes the sensor route and
 * firmware: on a panel whose readings differ the key never matches and the row is simply not used.
 */
/** Where a backup reads the saved calibrations and a restore writes them back. */
internal interface ProximityCalibrationCustody {
    fun export(): List<EntityCatalogStore.ProximityModelRow>

    /** Fills gaps and reports the inserted and already-present rows. Remaining rows failed. */
    fun restore(rows: List<EntityCatalogStore.ProximityModelRow>): ProximityCalibrationRestore
}

internal data class ProximityCalibrationRestore(val inserted: Int = 0, val existing: Int = 0)

internal fun restoreProximityCalibrations(
    rows: List<EntityCatalogStore.ProximityModelRow>,
    insert: (EntityCatalogStore.ProximityModelRow) -> Boolean,
    exists: (String) -> Boolean,
): ProximityCalibrationRestore {
    var inserted = 0
    var existing = 0
    for (row in rows) runCatching {
        // SQLite can ignore an insert for reasons other than a fingerprint collision.
        if (insert(row)) inserted++
        else if (exists(row.fingerprint)) existing++
    }
    return ProximityCalibrationRestore(inserted, existing)
}

/** The catalog's model table, opened per call like the backup's other reads. */
internal class CatalogProximityCalibrationCustody(private val context: Context) : ProximityCalibrationCustody {
    override fun export() = readLiveCatalog(context, ::readProximityModels)

    override fun restore(rows: List<EntityCatalogStore.ProximityModelRow>) =
        readThenClose(EntityCatalogStore(context), { it.close() }) { store ->
            restoreProximityCalibrations(rows, store::insertProximityModelIfAbsent) {
                store.readProximityModel(it) != null
            }
        }
}

internal object ProximityCalibrationBackup {
    const val SECTION_KEY = "proximity_calibration"
    private const val MAX_ROWS = 2
    private val FINGERPRINT_RE = Regex("[a-f0-9]{32,64}")

    /** The manifest member (comma-prefixed), or empty when nothing is calibrated. */
    fun manifestFragment(rows: List<EntityCatalogStore.ProximityModelRow>): String {
        val carried = carried(rows)
        if (carried.isEmpty()) return ""
        return ",\"$SECTION_KEY\":[" + carried.joinToString(",") { row ->
            "{\"fingerprint\":${Json.str(row.fingerprint)},\"algorithm_version\":${row.algorithmVersion}," +
                "\"behavior_signature\":${Json.str(row.behaviorSignature)},\"snapshot\":${Json.str(row.snapshotJson)}," +
                "\"updated_at\":${row.updatedAt}}"
        } + "]"
    }

    /** The calibrations a backup carries: ready ones only, at most [MAX_ROWS]. */
    fun carried(rows: List<EntityCatalogStore.ProximityModelRow>) = rows.filter { it.ready }.take(MAX_ROWS)

    /**
     * The rows a restore may write: none unless [samePanel], the proof every device-local value needs, and
     * only well-formed ready calibrations the runtime itself would load. A malformed row is dropped alone.
     */
    fun restorable(manifest: JSONObject, samePanel: Boolean): List<EntityCatalogStore.ProximityModelRow> {
        if (!samePanel) return emptyList()
        val rows = manifest.optJSONArray(SECTION_KEY) ?: return emptyList()
        return (0 until minOf(rows.length(), MAX_ROWS)).mapNotNull { index ->
            runCatching {
                val row = rows.getJSONObject(index)
                val version = row.getInt("algorithm_version")
                val snapshot = row.getString("snapshot")
                val calibration = requireNotNull(ProximityCalibrationRuntime.decode(snapshot))
                require(
                    version == ProximityCalibrationRuntime.STORAGE_VERSION ||
                        (version == ProximityCalibrationRuntime.LEGACY_STORAGE_VERSION && calibration.version == 1),
                )
                EntityCatalogStore.ProximityModelRow(
                    fingerprint = row.getString("fingerprint").also { require(FINGERPRINT_RE.matches(it)) },
                    algorithmVersion = version,
                    behaviorSignature = row.getString("behavior_signature").also { require(it.length <= 500) },
                    snapshotJson = snapshot,
                    ready = true,
                    updatedAt = row.getLong("updated_at"),
                )
            }.getOrNull()
        }
    }
}
