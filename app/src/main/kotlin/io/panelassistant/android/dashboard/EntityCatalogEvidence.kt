package io.panelassistant.android.dashboard

import android.database.Cursor
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** One bounded SQLite row: a CursorWindow refill must never split the source from its STATIC set. */
internal object EntityCatalogEvidence {
    const val MAX_SOURCE_BYTES = 128 * 1024
    const val MAX_IDS = 10_000
    const val MAX_ID_BYTES = 64 * 1024
    const val MAX_RESPONSE_BYTES = 192 * 1024
    private const val MAX_SCOPE_BYTES = 4096
    private const val NATIVE_ALGORITHM = "DashboardConfigurationLint.revision/EntityLearningProtocol.canonical+SHA-256-first-8-bytes"
    private const val COHORT_ALGORITHM = "native-dashboard-evidence-v1"

    // CASE gates every variable-size output before SQLite materializes the result. No JSON1 needed.
    val SQL = """
        WITH ids AS (
            SELECT entity_id FROM dashboard_entity
            WHERE instance=? AND path=? AND referenced_by_config=1
            ORDER BY entity_id COLLATE BINARY LIMIT ${MAX_IDS + 1}
        ), bounds AS (
            SELECT count(*) AS id_count,
                   coalesce(sum(length(CAST(entity_id AS BLOB))),0) AS id_bytes,
                   coalesce(sum(CASE WHEN typeof(entity_id)='text' THEN 0 ELSE 1 END),0) AS invalid_ids FROM ids
        ), evidence AS (
            SELECT d.*, b.id_count, b.id_bytes,
                (typeof(d.config_json)='text' AND length(CAST(d.config_json AS BLOB))<=$MAX_SOURCE_BYTES
                 AND typeof(d.instance)='text' AND length(CAST(d.instance AS BLOB))<=$MAX_SCOPE_BYTES
                 AND typeof(d.path)='text' AND length(CAST(d.path AS BLOB))<=$MAX_SCOPE_BYTES
                 AND typeof(d.config_hash)='text' AND length(CAST(d.config_hash AS BLOB))=16
                 AND typeof(d.analyzer_policy_version)='integer' AND d.analyzer_policy_version>0
                 AND d.analyzer_policy_version<=2147483647
                 AND typeof(d.sync_generation)='integer' AND d.sync_generation>0
                 AND typeof(d.last_sync_at)='integer' AND d.last_sync_at>0
                 AND b.id_count<=$MAX_IDS AND b.id_bytes<=$MAX_ID_BYTES AND b.invalid_ids=0) AS within_bounds
            FROM dashboard d CROSS JOIN bounds b WHERE d.instance=? AND d.path=?
        )
        SELECT within_bounds,
            CASE WHEN within_bounds THEN instance END AS instance,
            CASE WHEN within_bounds THEN path END AS path,
            CASE WHEN within_bounds THEN config_json END AS source_json,
            CASE WHEN within_bounds THEN config_hash END AS native_hash,
            CASE WHEN within_bounds THEN analyzer_policy_version END AS policy,
            CASE WHEN within_bounds THEN sync_generation END AS generation,
            CASE WHEN within_bounds THEN last_sync_at END AS last_sync,
            id_count,id_bytes,
            CASE WHEN within_bounds THEN (
                SELECT group_concat(encoded, ',') FROM (
                    SELECT hex(entity_id) AS encoded FROM ids ORDER BY entity_id COLLATE BINARY
                )
            ) END AS ids_hex
        FROM evidence
    """.trimIndent()

    fun selectionArgs(instance: String, path: String): Array<String> = arrayOf(instance, path, instance, path)

    fun unavailable(reason: String): String = JSONObject().put("available", false).put("reason", reason).toString()

    fun consume(cursor: Cursor, instance: String, path: String): String {
        if (!cursor.moveToFirst()) return unavailable("missing_evidence")
        fun text(name: String): String? = cursor.getString(cursor.getColumnIndexOrThrow(name))
        fun number(name: String): Long = cursor.getLong(cursor.getColumnIndexOrThrow(name))
        if (number("within_bounds") != 1L) return unavailable("evidence_limits")
        return try {
            require(text("instance") == instance && text("path") == path)
            val source = requireNotNull(text("source_json"))
            val sourceBytes = utf8(source)
            require(sourceBytes.size <= MAX_SOURCE_BYTES)
            SourceSyntax(source).validate()
            val nativeHash = requireNotNull(text("native_hash"))
            require(Regex("[0-9a-f]{16}").matches(nativeHash))
            val policy = number("policy")
            val generation = number("generation")
            val lastSync = number("last_sync")
            require(policy in 1..Int.MAX_VALUE.toLong() && generation > 0 && lastSync > 0)
            val count = number("id_count")
            val byteCount = number("id_bytes")
            require(count in 0..MAX_IDS.toLong() && byteCount in 0..MAX_ID_BYTES.toLong())
            val encoded = text("ids_hex")
            val ids = if (count == 0L) {
                require(encoded == null)
                emptyList()
            } else {
                requireNotNull(encoded).split(',').map(::decodeId)
            }
            require(ids.size.toLong() == count)
            require(ids.zipWithNext().all { (a, b) -> a < b })
            require(ids.sumOf { utf8(it).size.toLong() } == byteCount)
            val receipt = JSONObject().put("available", true)
                .put("instance", instance).put("path", path)
                .put("source_json", source).put("source_utf8_sha256", sha256(sourceBytes))
                .put("native_config_hash", JSONObject().put("algorithm", NATIVE_ALGORITHM).put("value", nativeHash))
                .put("analyzer_policy_version", policy).put("sync_generation", generation).put("last_sync_at", lastSync)
                .put("static_ids", JSONArray(ids))
            // Domain-separated canonical JSON binds all fields, including the exact stored source string.
            val cohort = sha256(utf8(COHORT_ALGORITHM + "\n" + EntityLearningProtocol.canonical(receipt)))
            receipt.put("cohort", JSONObject().put("algorithm", COHORT_ALGORITHM).put("sha256", cohort))
            receipt.toString().let { if (utf8(it).size <= MAX_RESPONSE_BYTES) it else unavailable("response_limits") }
        } catch (_: Exception) {
            unavailable("invalid_evidence")
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Android's JSONTokener is lenient; validate JSON syntax without changing the stored bytes. */
    private class SourceSyntax(private val source: String) {
        private var at = 0
        private fun whitespace() { while (at < source.length && source[at] in " \t\r\n") at++ }
        private fun peek(): Char = source.getOrNull(at) ?: '\u0000'
        private fun take(char: Char): Boolean = (peek() == char).also { if (it) at++ }

        fun validate() {
            whitespace()
            require(peek() == '{')
            value(0)
            whitespace()
            require(at == source.length)
        }

        private fun value(depth: Int) {
            require(depth <= 128)
            whitespace()
            when (peek()) {
                '{' -> {
                    at++; whitespace()
                    if (!take('}')) {
                        do { whitespace(); string(); whitespace(); require(take(':')); value(depth + 1); whitespace() } while (take(','))
                        require(take('}'))
                    }
                }
                '[' -> {
                    at++; whitespace()
                    if (!take(']')) {
                        do { value(depth + 1); whitespace() } while (take(','))
                        require(take(']'))
                    }
                }
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                else -> number()
            }
        }

        private fun string() {
            require(take('"'))
            while (!take('"')) {
                require(at < source.length)
                val char = source[at++]
                require(char >= ' ')
                if (char == '\\') {
                    require(at < source.length)
                    when (source[at++]) {
                        'u' -> repeat(4) { require(at < source.length && source[at++] in "0123456789abcdefABCDEF") }
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                        else -> error("invalid JSON escape")
                    }
                }
            }
        }

        private fun literal(text: String) { require(source.startsWith(text, at)); at += text.length }

        private fun number() {
            take('-')
            if (!take('0')) { require(peek() in '1'..'9'); digits() }
            if (take('.')) { require(peek() in '0'..'9'); digits() }
            if (take('e') || take('E')) {
                if (!take('+')) take('-')
                require(peek() in '0'..'9'); digits()
            }
        }

        private fun digits() { while (peek() in '0'..'9') at++ }
    }

    private fun utf8(value: String): ByteArray {
        val bytes = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        return ByteArray(bytes.remaining()).also { bytes.get(it) }
    }

    private fun decodeId(value: String): String {
        require(value.isNotEmpty() && value.length % 2 == 0 && value.all { it in '0'..'9' || it in 'A'..'F' })
        val bytes = ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().also {
                require(EntityFilterProtocol.isEntityId(it))
            }
    }
}
