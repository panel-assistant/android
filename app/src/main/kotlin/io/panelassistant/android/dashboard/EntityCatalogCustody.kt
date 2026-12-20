package io.panelassistant.android.dashboard

import android.database.Cursor
import io.panelassistant.android.dashboardEntityInstanceOf
import io.panelassistant.android.dashboardEntityTargetKey
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** The committed instance-wide inventory accompanying an explicitly requested evidence receipt. */
internal object EntityCatalogCustody {
    private const val MAX_STATE_BYTES = 64 * 1024
    private const val MAX_MANUAL_ROWS = 10_000
    private const val MAX_MANUAL_BYTES = 64 * 1024
    private const val MAX_IGNORED_ROWS = 128
    private const val MAX_IGNORED_BYTES = 64 * 1024
    private const val MAX_PATH_BYTES = 4096
    private const val MAX_ID_BYTES = 255
    private const val ALGORITHM = "native-dashboard-custody-v1"

    private val stateTypes = linkedMapOf(
        "dashboard_entity_instance" to "string",
        "dashboard_entity_instance_origin" to "string",
        "dashboard_entity_instance_uuid" to "string",
        "dashboard_entity_dashboard_path" to "string",
        "dashboard_entity_filter_ids" to "string",
        "dashboard_entity_filter_enabled" to "boolean",
        "dashboard_entity_filter_instance" to "string",
        "dashboard_entity_learning_applied" to "boolean",
        "dashboard_entity_applied_instance" to "string",
        "dashboard_entity_overrides" to "string",
        "dashboard_entity_override_instance" to "string",
        "dashboard_entity_initial_activation_pending" to "boolean",
    )

    // Each raw aggregate is hex encoded. Including separators and decimal integers, the maximum
    // custody projection is under 600 KiB. Together with the original projection it is under 1 MiB.
    // CASE gates both individual values and complete aggregates before they enter a CursorWindow.
    fun sql(sourceSql: String): String = """
        WITH source_evidence AS ($sourceSql),
        custody_state AS (
            SELECT state_key,
                CASE WHEN typeof(value_type)='text' AND length(CAST(value_type AS BLOB))<=16
                     THEN value_type END AS value_type,
                CASE WHEN typeof(value_text)='text' AND length(CAST(value_text AS BLOB))<=$MAX_STATE_BYTES
                     THEN value_text END AS value_text,
                updated_at,
                length(CAST(state_key AS BLOB))+length(CAST(value_type AS BLOB))+
                    coalesce(length(CAST(value_text AS BLOB)),0) AS row_bytes,
                (typeof(value_type)='text' AND typeof(value_text)='text'
                 AND typeof(updated_at)='integer' AND updated_at>=0) AS valid
            FROM app_state WHERE namespace='config' AND state_key IN (${stateTypes.keys.joinToString(",") { "'$it'" }})
            ORDER BY state_key COLLATE BINARY LIMIT ${stateTypes.size + 1}
        ), custody_manual AS (
            SELECT CASE WHEN typeof(path)='text' AND length(CAST(path AS BLOB))<=$MAX_PATH_BYTES
                        THEN path END AS path,
                CASE WHEN typeof(entity_id)='text' AND length(CAST(entity_id AS BLOB))<=$MAX_ID_BYTES
                     THEN entity_id END AS entity_id,
                pinned,excluded,
                length(CAST(path AS BLOB))+length(CAST(entity_id AS BLOB)) AS row_bytes,
                (typeof(path)='text' AND typeof(entity_id)='text'
                 AND typeof(pinned)='integer' AND pinned IN (0,1)
                 AND typeof(excluded)='integer' AND excluded IN (0,1)) AS valid
            FROM dashboard_entity WHERE instance=? AND (pinned<>0 OR excluded<>0)
            ORDER BY path COLLATE BINARY,entity_id COLLATE BINARY LIMIT ${MAX_MANUAL_ROWS + 1}
        ), custody_ignored AS (
            SELECT CASE WHEN typeof(path)='text' AND length(CAST(path AS BLOB))<=$MAX_PATH_BYTES
                        THEN path END AS path,
                CASE WHEN typeof(fingerprint)='text' AND length(CAST(fingerprint AS BLOB))=16
                     THEN fingerprint END AS fingerprint,
                ignored_at,
                length(CAST(path AS BLOB))+length(CAST(fingerprint AS BLOB)) AS row_bytes,
                (typeof(path)='text' AND typeof(fingerprint)='text'
                 AND typeof(ignored_at)='integer' AND ignored_at>=0) AS valid
            FROM dashboard_ignored_issue WHERE instance=?
            ORDER BY path COLLATE BINARY,fingerprint COLLATE BINARY LIMIT ${MAX_IGNORED_ROWS + 1}
        ), custody_bounds AS (
            SELECT (SELECT count(*) FROM custody_state) AS custody_state_count,
                (SELECT coalesce(sum(row_bytes),0) FROM custody_state) AS custody_state_bytes,
                (SELECT count(*) FROM custody_manual) AS custody_manual_count,
                (SELECT coalesce(sum(row_bytes),0) FROM custody_manual) AS custody_manual_bytes,
                (SELECT count(*) FROM custody_ignored) AS custody_ignored_count,
                (SELECT coalesce(sum(row_bytes),0) FROM custody_ignored) AS custody_ignored_bytes,
                ((SELECT count(*) FROM custody_state WHERE valid IS NOT 1 OR value_type IS NULL OR value_text IS NULL)=0
                 AND (SELECT count(*) FROM custody_manual WHERE valid IS NOT 1 OR path IS NULL OR entity_id IS NULL)=0
                 AND (SELECT count(*) FROM custody_ignored WHERE valid IS NOT 1 OR path IS NULL OR fingerprint IS NULL)=0) AS custody_valid
        ), custody_checked AS (
            SELECT *, (custody_state_count<=${stateTypes.size} AND custody_state_bytes<=$MAX_STATE_BYTES
                AND custody_manual_count<=$MAX_MANUAL_ROWS AND custody_manual_bytes<=$MAX_MANUAL_BYTES
                AND custody_ignored_count<=$MAX_IGNORED_ROWS AND custody_ignored_bytes<=$MAX_IGNORED_BYTES) AS custody_within_bounds
            FROM custody_bounds
        )
        SELECT source_evidence.*, custody_checked.*,
            CASE WHEN custody_within_bounds AND custody_valid THEN (
                SELECT group_concat(encoded, ',') FROM (
                    SELECT hex(state_key)||':'||hex(value_type)||':'||hex(value_text)||':'||updated_at AS encoded
                    FROM custody_state ORDER BY state_key COLLATE BINARY
                )
            ) END AS custody_state_rows,
            CASE WHEN custody_within_bounds AND custody_valid THEN (
                SELECT group_concat(encoded, ',') FROM (
                    SELECT hex(path)||':'||hex(entity_id)||':'||pinned||':'||excluded AS encoded
                    FROM custody_manual ORDER BY path COLLATE BINARY,entity_id COLLATE BINARY
                )
            ) END AS custody_manual_rows,
            CASE WHEN custody_within_bounds AND custody_valid THEN (
                SELECT group_concat(encoded, ',') FROM (
                    SELECT hex(path)||':'||hex(fingerprint)||':'||ignored_at AS encoded
                    FROM custody_ignored ORDER BY path COLLATE BINARY,fingerprint COLLATE BINARY
                )
            ) END AS custody_ignored_rows
        FROM source_evidence CROSS JOIN custody_checked
    """.trimIndent()

    /** Returns a refusal reason, leaving all failed inventories out of the returned receipt. */
    fun append(cursor: Cursor, receipt: JSONObject, instance: String, path: String): String? {
        return try {
            fun number(name: String) = cursor.getLong(cursor.getColumnIndexOrThrow(name))
            if (number("custody_within_bounds") != 1L) return "custody_limits"
            if (number("custody_valid") != 1L) return "invalid_custody"
            val raw = JSONObject()
            stateTypes.keys.forEach { raw.put(it, JSONObject.NULL) }
            var stateBytes = 0L
            val seenState = mutableSetOf<String>()
            rows(cursor, "custody_state", stateTypes.size).forEach { fields ->
                require(fields.size == 4)
                val key = decode(fields[0])
                val type = decode(fields[1])
                val value = decode(fields[2])
                require(seenState.add(key) && stateTypes[key] == type)
                require(type != "boolean" || value in setOf("0", "1"))
                stateBytes += bytes(key).size + bytes(type).size + bytes(value).size
                raw.put(key, JSONObject().put("value_type", type).put("value_text", value)
                    .put("updated_at", timestamp(fields[3])))
            }
            require(stateBytes == number("custody_state_bytes") && stateBytes <= MAX_STATE_BYTES)

            var manualBytes = 0L
            val seenManual = mutableSetOf<Pair<String, String>>()
            val manual = JSONArray()
            rows(cursor, "custody_manual", MAX_MANUAL_ROWS).forEach { fields ->
                require(fields.size == 4)
                val rowPath = validatedPath(decode(fields[0]))
                val id = decode(fields[1])
                require(EntityFilterProtocol.isEntityId(id) && bytes(id).size <= MAX_ID_BYTES)
                require(seenManual.add(rowPath to id))
                val pinned = flag(fields[2])
                val excluded = flag(fields[3])
                require(pinned || excluded)
                manualBytes += bytes(rowPath).size + bytes(id).size
                manual.put(JSONObject().put("path", rowPath).put("entity_id", id)
                    .put("pinned", pinned).put("excluded", excluded))
            }
            require(manualBytes == number("custody_manual_bytes") && manualBytes <= MAX_MANUAL_BYTES)

            var ignoredBytes = 0L
            val seenIgnored = mutableSetOf<Pair<String, String>>()
            val ignored = JSONArray()
            rows(cursor, "custody_ignored", MAX_IGNORED_ROWS).forEach { fields ->
                require(fields.size == 3)
                val rowPath = validatedPath(decode(fields[0]))
                val fingerprint = decode(fields[1])
                require(Regex("[a-f0-9]{16}").matches(fingerprint))
                require(seenIgnored.add(rowPath to fingerprint))
                ignoredBytes += bytes(rowPath).size + bytes(fingerprint).size
                ignored.put(JSONObject().put("path", rowPath).put("fingerprint", fingerprint)
                    .put("ignored_at", timestamp(fields[2])))
            }
            require(ignoredBytes == number("custody_ignored_bytes") && ignoredBytes <= MAX_IGNORED_BYTES)
            fun rawString(key: String): String = raw.optJSONObject(key)?.getString("value_text").orEmpty()
            val target = dashboardEntityTargetKey(instance, path)
            val matches = JSONObject()
                .put("override_instance", instance.isNotBlank() &&
                    dashboardEntityInstanceOf(rawString("dashboard_entity_override_instance")) == instance)
                .put("filter_target", target.isNotBlank() && rawString("dashboard_entity_filter_instance") == target)
                .put("applied_target", target.isNotBlank() && rawString("dashboard_entity_applied_instance") == target)
            val custody = JSONObject().put("intent_scope", "ha_instance").put("raw_settings", raw)
                .put("encoded_owner_match", matches).put("manual", manual).put("ignored", ignored)
            val binding = JSONObject().put("cohort", receipt.getJSONObject("cohort")).put("custody", custody)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(bytes(ALGORITHM + "\n" + EntityLearningProtocol.canonical(binding)))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            receipt.put("custody", custody)
                .put("custody_cohort", JSONObject().put("algorithm", ALGORITHM).put("sha256", digest))
            null
        } catch (_: Exception) {
            "invalid_custody"
        }
    }

    private fun rows(cursor: Cursor, prefix: String, maximum: Int): List<List<String>> {
        val count = cursor.getLong(cursor.getColumnIndexOrThrow("${prefix}_count"))
        require(count in 0..maximum.toLong())
        val encoded = cursor.getString(cursor.getColumnIndexOrThrow("${prefix}_rows"))
        if (count == 0L) {
            require(encoded == null)
            return emptyList()
        }
        val rows = requireNotNull(encoded).split(',').map { it.split(':') }
        require(rows.size.toLong() == count)
        return rows
    }

    private fun timestamp(value: String): Long {
        require(Regex("0|[1-9][0-9]*").matches(value))
        return value.toLong().also { require(it >= 0) }
    }

    private fun flag(value: String): Boolean {
        require(value == "0" || value == "1")
        return value == "1"
    }

    private fun validatedPath(value: String): String {
        require(value.isNotBlank() && value.none { it < ' ' || it == '\u007f' })
        require(bytes(value).size <= MAX_PATH_BYTES)
        return value
    }

    private fun decode(hex: String): String {
        require(hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'A'..'F' })
        val encoded = ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(encoded)).toString()
    }

    private fun bytes(value: String): ByteArray {
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        return ByteArray(encoded.remaining()).also { encoded.get(it) }
    }
}
