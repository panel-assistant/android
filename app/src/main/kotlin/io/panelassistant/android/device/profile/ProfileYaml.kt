package io.panelassistant.android.device.profile

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.events.CollectionEndEvent
import org.snakeyaml.engine.v2.events.CollectionStartEvent
import org.snakeyaml.engine.v2.events.DocumentStartEvent
import org.snakeyaml.engine.v2.schema.JsonSchema

internal data class ProfileParseResult(
    val document: ProfileDocument?,
    val contentSha256: String,
    val sourceBytes: Int,
    val issues: List<ProfileIssue>,
)

/** Strict YAML codec. The generic object tree is audited before any schema conversion. */
internal object ProfileYaml {
    private val loadSettings = LoadSettings.builder()
            .setLabel("panel profile")
            .setSchema(JsonSchema())
            .setAllowDuplicateKeys(false)
            .setAllowRecursiveKeys(false)
            .setMaxAliasesForCollections(0)
            .setCodePointLimit(ProfileMetadata.MAX_BYTES)
            .build()
    private val parse = Parse(loadSettings)
    private val load = Load(loadSettings)
    private val dump = Dump(
        DumpSettings.builder()
            .setSchema(JsonSchema())
            .setDefaultFlowStyle(FlowStyle.BLOCK)
            .setIndent(2)
            .setIndicatorIndent(2)
            .setIndentWithIndicator(true)
            .setSplitLines(false)
            .setWidth(120)
            .build(),
    )

    fun parse(raw: String): ProfileParseResult {
        // Encoded once and reused for the size bound, hash, and feature-cost byte count.
        val encoded = raw.toByteArray(StandardCharsets.UTF_8)
        val hash = sha256(encoded)
        if (encoded.size > ProfileMetadata.MAX_BYTES) {
            return ProfileParseResult(
                null,
                hash,
                encoded.size,
                listOf(error("$", "Profile exceeds ${ProfileMetadata.MAX_BYTES} bytes.", "profile-source-byte-limit", mapOf("max" to ProfileMetadata.MAX_BYTES.toString()))),
            )
        }
        preflight(raw)?.let { issue -> return ProfileParseResult(null, hash, encoded.size, listOf(issue)) }
        val root = try {
            val values = load.loadAllFromString(raw).iterator()
            if (!values.hasNext()) return ProfileParseResult(null, hash, encoded.size, listOf(error("$", "Profile is empty.", "profile-source-empty")))
            val first = values.next()
            if (values.hasNext()) return ProfileParseResult(null, hash, encoded.size, listOf(error("$", "Exactly one YAML document is allowed.", "yaml-single-document-required")))
            // "---" or "null" parses to one null document.
            first ?: return ProfileParseResult(null, hash, encoded.size, listOf(error("$", "Profile is empty.", "profile-source-empty")))
        } catch (failure: RuntimeException) {
            // SnakeYAML owns this bounded diagnostic text. It is deliberately compatibility-only:
            // presentation codes describe deterministic core outcomes, never parser exception prose.
            return ProfileParseResult(
                null,
                hash,
                encoded.size,
                listOf(error("$", "Invalid YAML: ${safeMessage(failure)}")),
            )
        } catch (_: StackOverflowError) {
            return ProfileParseResult(null, hash, encoded.size, listOf(error("$", "YAML nesting is too deep.", "yaml-nesting-too-deep")))
        }
        val issues = mutableListOf<ProfileIssue>()
        audit(root, "$", 0, issues)
        if (issues.any { it.severity == ProfileIssueSeverity.ERROR }) {
            return ProfileParseResult(null, hash, encoded.size, issues)
        }
        val document = ProfileDocument.decodeOrNull(root, "", issues)
            ?.also { ProfileDocument.SUPPORTED_SCHEMA.check(FieldReport("schema", issues), it.schema) }
        return ProfileParseResult(
            document = document.takeIf { issues.none { issue -> issue.severity == ProfileIssueSeverity.ERROR } },
            contentSha256 = hash,
            sourceBytes = encoded.size,
            issues = issues,
        )
    }

    fun serialize(document: ProfileDocument): String = dump.dumpToString(document.toYamlMap())

    fun sha256(raw: String): String = sha256(raw.toByteArray(StandardCharsets.UTF_8))

    internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun audit(value: Any?, path: String, depth: Int, issues: MutableList<ProfileIssue>) {
        if (depth > ProfileMetadata.MAX_DEPTH) {
            issues += error(path, "Nesting exceeds ${ProfileMetadata.MAX_DEPTH} levels.", "yaml-nesting-depth-limit", mapOf("max" to ProfileMetadata.MAX_DEPTH.toString()))
            return
        }
        when (value) {
            null, is Boolean, is Number -> Unit
            is String -> if (value.length > ProfileMetadata.MAX_STRING_LENGTH) {
                issues += error(path, "String exceeds ${ProfileMetadata.MAX_STRING_LENGTH} characters.", "yaml-string-length-limit", mapOf("max" to ProfileMetadata.MAX_STRING_LENGTH.toString()))
            }
            is Map<*, *> -> {
                if (value.size > ProfileMetadata.MAX_COLLECTION_SIZE) {
                    issues += error(path, "Map exceeds ${ProfileMetadata.MAX_COLLECTION_SIZE} entries.", "yaml-map-entry-limit", mapOf("max" to ProfileMetadata.MAX_COLLECTION_SIZE.toString()))
                }
                value.forEach { (key, child) ->
                    if (key !is String) issues += error(path, "Every mapping key must be a string.", "yaml-mapping-key-string-required")
                    audit(child, if (key is String) "$path.$key" else path, depth + 1, issues)
                }
            }
            is List<*> -> {
                if (value.size > ProfileMetadata.MAX_COLLECTION_SIZE) {
                    issues += error(path, "List exceeds ${ProfileMetadata.MAX_COLLECTION_SIZE} entries.", "yaml-list-entry-limit", mapOf("max" to ProfileMetadata.MAX_COLLECTION_SIZE.toString()))
                }
                value.forEachIndexed { index, child -> audit(child, "$path[$index]", depth + 1, issues) }
            }
            else -> issues += error(
                path,
                "Unsupported YAML value type ${value::class.simpleName}.",
                "unsupported-yaml-type",
                mapOf("type" to value::class.simpleName.orEmpty()),
            )
        }
    }

    private fun preflight(raw: String): ProfileIssue? {
        return try {
            var depth = 0
            var documents = 0
            var events = 0
            for (event in parse.parseString(raw)) {
                events++
                if (events > MAX_EVENTS) return error("$", "YAML contains too many parser events.", "yaml-parser-event-limit")
                when (event) {
                    is DocumentStartEvent -> {
                        documents++
                        if (documents > 1) return error("$", "Exactly one YAML document is allowed.", "yaml-single-document-required")
                    }
                    is CollectionStartEvent -> {
                        depth++
                        if (depth > ProfileMetadata.MAX_DEPTH) return error("$", "Nesting exceeds ${ProfileMetadata.MAX_DEPTH} levels.", "yaml-nesting-depth-limit", mapOf("max" to ProfileMetadata.MAX_DEPTH.toString()))
                    }
                    is CollectionEndEvent -> depth--
                }
            }
            null
        } catch (failure: RuntimeException) {
            // Preserve the same arbitrary SnakeYAML boundary as the full parse path above.
            error("$", "Invalid YAML: ${safeMessage(failure)}")
        } catch (_: StackOverflowError) {
            error("$", "YAML nesting is too deep.", "yaml-nesting-too-deep")
        }
    }

    private fun safeMessage(failure: Throwable): String =
        failure.message?.lineSequence()?.firstOrNull()?.take(240) ?: failure::class.simpleName.orEmpty()

    private const val MAX_EVENTS = 20_000
}

internal fun ProfileDocument.toYamlMap(): Map<String, Any> = ProfileDocument.encode(this)

private fun error(
    path: String,
    message: String,
    presentationCode: String? = null,
    presentationParams: Map<String, String> = emptyMap(),
) = profileError(path.removePrefix("$."), message, presentationCode, presentationParams)
