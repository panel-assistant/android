package io.panelassistant.android.dashboard

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/**
 * Confirm the old URL namespace and previously authenticated namespace agree in one SQLite snapshot.
 * The caller owns the accepted account/session and the final compare and write.
 */
internal fun verifyLegacyAutoRows(
    db: SQLiteDatabase,
    legacy: String,
    stable: String,
    path: String,
    routeRecord: String,
    filterIds: String,
): Boolean {
    if (legacy == stable || routeRecord.isBlank() || filterIds.isBlank()) return false
    return try {
        db.rawQuery(LEGACY_AUTO_SQL, arrayOf(legacy, stable, path, routeRecord, filterIds)).use { cursor ->
            if (!cursor.moveToFirst()) return false
            val source = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(cursor.getBlob(0))).toString()
            EntityCatalogEvidence.SourceSyntax(source).validate()
            val revision = cursor.getString(1)
            revision != DashboardConfigurationLint.revision("{}") && DashboardConfigurationLint.revision(source) == revision
        }
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: IllegalStateException) {
        false
    } catch (_: CharacterCodingException) {
        false
    } catch (_: org.json.JSONException) {
        false
    } catch (_: SQLiteException) {
        false
    }
}

private val LEGACY_AUTO_SQL = """
    SELECT CAST(old.config_json AS BLOB), old.config_hash
    FROM dashboard AS old
    JOIN dashboard AS known ON known.instance=?2 AND known.path=old.path
    JOIN app_state AS route ON route.namespace='config' AND route.state_key='device_local_ha_connection_routes'
    JOIN app_state AS selected ON selected.namespace='config' AND selected.state_key='dashboard_entity_filter_ids'
    WHERE old.instance=?1 AND old.path=?3
      AND route.value_type='string' AND route.value_text=?4 AND route.updated_at>0
      AND selected.value_type='string' AND selected.value_text=?5
      AND route.updated_at<old.last_sync_at AND old.last_sync_at<=selected.updated_at
      AND known.last_sync_at>0 AND old.sync_generation>0 AND known.sync_generation>0
      AND old.status='active' AND known.status='active' AND old.error='' AND known.error=''
      AND old.analyzer_policy_version=${DashboardConfigurationLint.ANALYZER_POLICY_VERSION}
      AND known.analyzer_policy_version=old.analyzer_policy_version
      AND old.config_hash=known.config_hash AND length(old.config_hash)=16
      AND typeof(old.config_json)='text' AND typeof(known.config_json)='text'
      AND length(CAST(old.config_json AS BLOB)) BETWEEN 3 AND ${EntityCatalogEvidence.MAX_SOURCE_BYTES}
      AND length(CAST(known.config_json AS BLOB))=length(CAST(old.config_json AS BLOB))
      AND CAST(old.config_json AS BLOB)=CAST(known.config_json AS BLOB)
      AND NOT EXISTS (SELECT 1 FROM dashboard_ignored_issue WHERE instance=?1)
      AND (SELECT count(*)<=${EntityCatalogEvidence.MAX_IDS} AND coalesce(max(pinned!=0 OR excluded!=0),0)=0
           FROM (SELECT pinned,excluded FROM dashboard_entity WHERE instance=?1 LIMIT ${EntityCatalogEvidence.MAX_IDS + 1}))
""".trimIndent()
