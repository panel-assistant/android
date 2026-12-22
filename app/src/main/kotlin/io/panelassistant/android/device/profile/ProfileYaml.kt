package io.panelassistant.android.device.profile

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.LinkedHashMap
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
            first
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
        val reader = SchemaReader(issues)
        val map = reader.map(root, "$", ROOT_KEYS)
        val document = if (map == null) null else reader.document(map)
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

    private val ROOT_KEYS = setOf(
        "schema", "id", "version", "display_name", "soc_class", "soc", "metadata", "requires", "match", "platform", "hardware",
        "sensors", "identity", "input", "cpu", "display", "provisioning", "setting_defaults", "logging",
    )

    private const val MAX_EVENTS = 20_000
}

private class SchemaReader(private val issues: MutableList<ProfileIssue>) {
    fun document(root: Map<String, Any?>): ProfileDocument {
        val metadata = map(root["metadata"], "metadata", setOf(
            "author", "source", "license", "maturity", "tested_firmware", "limitations", "links",
        ), required = true).orEmpty()
        val soc = map(root["soc"], "soc", setOf("model", "introduced_year", "cpu_cores"))
        val logging = map(root["logging"], "logging", setOf("known_noise"), required = root.containsKey("logging"))
        val requires = map(root["requires"], "requires", setOf("min_core_version", "drivers"), required = true).orEmpty()
        val match = map(root["match"], "match", setOf("priority", "fallback", "any"), required = true).orEmpty()
        val provisioning = map(
            root["provisioning"],
            "provisioning",
            setOf("access", "software", "display", "packages", "recipes"),
            required = true,
        ).orEmpty()
        // The retired Shizuku recommendation: older and imported profiles still carry it, so the key is
        // accepted and ignored rather than rejected.
        map(provisioning["access"], "provisioning.access", setOf("shizuku"))
        val provisioningSoftware = map(
            provisioning["software"],
            "provisioning.software",
            setOf("webview", "companion", "renderers"),
        ).orEmpty()
        val provisioningWebView = map(
            provisioningSoftware["webview"],
            "provisioning.software.webview",
            setOf("artifact", "abis", "providers", "max_major"),
        )
        val provisioningCompanion = map(
            provisioningSoftware["companion"],
            "provisioning.software.companion",
            setOf("max_version"),
        )
        val provisioningDisplay = map(
            provisioning["display"],
            "provisioning.display",
            setOf("density", "font_scale"),
        ).orEmpty()
        val schema = integer(root, "schema", "$", required = true) ?: 0
        if (schema != ProfileMetadata.SCHEMA) {
            issues += error(
                "schema",
                "Unsupported schema $schema; expected ${ProfileMetadata.SCHEMA}.",
                "unsupported-schema",
                mapOf("actual" to schema.toString(), "expected" to ProfileMetadata.SCHEMA.toString()),
            )
        }
        return ProfileDocument(
            schema = schema,
            id = string(root, "id", "$", required = true).orEmpty(),
            version = string(root, "version", "$", required = true).orEmpty(),
            displayName = string(root, "display_name", "$", required = true).orEmpty(),
            socClass = string(root, "soc_class", "$", required = true).orEmpty(),
            logging = ProfileLogging(
                knownNoise = stringList(
                    logging?.get("known_noise"), "logging.known_noise",
                    required = logging?.containsKey("known_noise") == true,
                ),
            ),
            settingDefaults = map(
                root["setting_defaults"], "setting_defaults", emptySet(),
                required = root.containsKey("setting_defaults"), allowAnyKeys = true,
            ).orEmpty(),
            soc = soc?.let {
                ProfileSoc(
                    model = string(it, "model", "soc", required = true).orEmpty(),
                    introducedYear = integer(it, "introduced_year", "soc"),
                    cpuCores = cpuCoreClusters(it["cpu_cores"]),
                )
            },
            metadata = ProfileProvenance(
                author = string(metadata, "author", "metadata", required = true).orEmpty(),
                source = string(metadata, "source", "metadata"),
                license = string(metadata, "license", "metadata", required = true).orEmpty(),
                maturity = enum(metadata, "maturity", "metadata", ProfileMaturity.entries, null) { it.name.lowercase() }
                    ?: ProfileMaturity.DRAFT,
                testedFirmware = stringList(metadata["tested_firmware"], "metadata.tested_firmware"),
                limitations = stringList(metadata["limitations"], "metadata.limitations"),
                links = profileLinks(metadata["links"]),
            ),
            requires = ProfileRequirements(
                minCoreVersion = string(requires, "min_core_version", "requires"),
                drivers = stringList(requires["drivers"], "requires.drivers", required = true).toSet(),
            ),
            match = ProfileMatch(
                priority = integer(match, "priority", "match", required = true) ?: 0,
                fallback = boolean(match, "fallback", "match", required = true) ?: false,
                any = matchGroups(match["any"]),
            ),
            platform = ProfilePlatform.decode(root["platform"], "platform", issues, required = true),
            hardware = ProfileHardware.decode(root["hardware"], "hardware", issues, required = true),
            sensors = ProfileSensors.decode(root["sensors"], "sensors", issues),
            identity = ProfileIdentity.decode(root["identity"], "identity", issues),
            input = ProfileInput.decode(root["input"], "input", issues),
            cpu = ProfileCpu.decode(root["cpu"], "cpu", issues),
            display = ProfileDisplay.decode(root["display"], "display", issues),
            provisioning = ProfileProvisioning(
                software = ProfileProvisioningSoftware(
                    renderers = stringList(
                        provisioningSoftware["renderers"],
                        "provisioning.software.renderers",
                    ),
                    webView = provisioningWebView?.let {
                        ProfileWebViewProvisioning(
                            artifact = string(
                                it,
                                "artifact",
                                "provisioning.software.webview",
                            ),
                            abis = stringList(
                                it["abis"],
                                "provisioning.software.webview.abis",
                            ),
                            providers = stringList(
                                it["providers"],
                                "provisioning.software.webview.providers",
                            ),
                            maxMajor = integer(
                                it,
                                "max_major",
                                "provisioning.software.webview",
                            ),
                        )
                    },
                    companion = provisioningCompanion?.let {
                        ProfileCompanionProvisioning(
                            maxVersion = string(
                                it,
                                "max_version",
                                "provisioning.software.companion",
                                required = true,
                            ).orEmpty(),
                        )
                    },
                ),
                display = ProfileProvisioningDisplay(
                    density = density(provisioningDisplay["density"]),
                    fontScale = float(provisioningDisplay, "font_scale", "provisioning.display"),
                ),
                packages = packageIntents(provisioning["packages"]),
                recipes = recipeSelections(provisioning["recipes"]),
            ),
        )
    }

    private fun matchGroups(value: Any?): List<ProfileMatchGroup> = list(value, "match.any", required = true).mapIndexed { groupIndex, item ->
        val path = "match.any[$groupIndex]"
        val group = map(item, path, setOf("priority", "all"), required = true).orEmpty()
        val predicates = list(group["all"], "$path.all", required = true).mapIndexed { predicateIndex, predicateValue ->
            val predicatePath = "$path.all[$predicateIndex]"
            val predicate = map(predicateValue, predicatePath, setOf("field", "op", "values"), required = true).orEmpty()
            ProfilePredicate(
                field = enum(predicate, "field", predicatePath, ProfileFact.entries, null) { it.yamlName } ?: ProfileFact.MODEL,
                op = enum(predicate, "op", predicatePath, ProfileMatchOp.entries, null) { it.yamlName } ?: ProfileMatchOp.EQUALS,
                values = stringList(predicate["values"], "$predicatePath.values", required = true),
            )
        }
        ProfileMatchGroup(
            priority = integer(group, "priority", path, required = true) ?: 0,
            all = predicates,
        )
    }

    private fun cpuCoreClusters(value: Any?): List<ProfileCpuCoreCluster> =
        list(value, "soc.cpu_cores").mapIndexed { index, item ->
            val path = "soc.cpu_cores[$index]"
            val cluster = map(item, path, setOf("architecture", "count"), required = true).orEmpty()
            ProfileCpuCoreCluster(
                architecture = string(cluster, "architecture", path, required = true).orEmpty(),
                count = integer(cluster, "count", path, required = true) ?: 0,
            )
        }

    private fun profileLinks(value: Any?): List<ProfileLink> =
        list(value, "metadata.links").mapIndexed { index, item ->
            val path = "metadata.links[$index]"
            val link = map(item, path, setOf("label", "url"), required = true).orEmpty()
            ProfileLink(
                label = string(link, "label", path, required = true).orEmpty(),
                url = string(link, "url", path, required = true).orEmpty(),
            )
        }

    private fun packageIntents(value: Any?): List<ProfilePackageIntent> =
        list(value, "provisioning.packages").mapIndexed { index, item ->
        val path = "provisioning.packages[$index]"
        val map = map(
            item,
            path,
            setOf("package", "desired_state", "importance", "tags", "note"),
            required = true,
        ).orEmpty()
        ProfilePackageIntent(
            packageName = string(map, "package", path, required = true).orEmpty(),
            desiredState = enum(
                map,
                "desired_state",
                path,
                ProfilePackageDesiredState.entries,
                null,
                ProfilePackageDesiredState::yamlName,
            ) ?: ProfilePackageDesiredState.DISABLED,
            importance = enum(
                map,
                "importance",
                path,
                ProfileProvisioningImportance.entries,
                null,
                ProfileProvisioningImportance::yamlName,
            ) ?: ProfileProvisioningImportance.OPTIONAL,
            tags = stringList(map["tags"], "$path.tags"),
            note = string(map, "note", path) ?: "",
        )
    }

    private fun recipeSelections(value: Any?): List<ProfileRecipeSelection> =
        list(value, "provisioning.recipes").mapIndexed { index, item ->
            val path = "provisioning.recipes[$index]"
            val map = map(item, path, setOf("id"), required = true).orEmpty()
            ProfileRecipeSelection(id = string(map, "id", path, required = true).orEmpty())
        }

    private fun density(value: Any?): ProfileDensity? = when (value) {
        null -> null
        is Number -> if (value.toDouble().isFinite() && value.toDouble() % 1.0 == 0.0 && value.toLong() in Int.MIN_VALUE..Int.MAX_VALUE) {
            ProfileDensity.Fixed(value.toInt())
        } else {
            issues += error("provisioning.display.density", "Expected a 32-bit integer or named strategy.", "expected-32-bit-integer-or-strategy")
            null
        }
        is String -> ProfileDensity.Strategy(value)
        else -> {
            issues += error("provisioning.display.density", "Expected an integer or named strategy.", "expected-integer-or-strategy")
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun map(
        value: Any?,
        path: String,
        allowed: Set<String>,
        required: Boolean = false,
        allowAnyKeys: Boolean = false,
    ): Map<String, Any?>? {
        if (value == null) {
            if (required) issues += error(path, "Required mapping is missing.", "required-mapping")
            return null
        }
        if (value !is Map<*, *>) {
            issues += error(path, "Expected a mapping.", "expected-mapping")
            return null
        }
        val result = value as Map<String, Any?>
        if (!allowAnyKeys) result.keys.filterNot { it in allowed }.forEach {
            issues += error(if (path == "$") it else "$path.$it", "Unknown field.", "unknown-field")
        }
        return result
    }

    private fun list(value: Any?, path: String, required: Boolean = false): List<Any?> {
        if (value == null) {
            if (required) issues += error(path, "Required list is missing.", "required-list")
            return emptyList()
        }
        if (value !is List<*>) {
            issues += error(path, "Expected a list.", "expected-list")
            return emptyList()
        }
        return value
    }

    private fun stringList(value: Any?, path: String, required: Boolean = false): List<String> =
        list(value, path, required).mapIndexed { index, item ->
            if (item !is String) {
                issues += error("$path[$index]", "Expected a string.", "expected-string")
                ""
            } else item
        }

    private fun string(map: Map<String, Any?>, key: String, path: String, required: Boolean = false): String? {
        val fullPath = if (path == "$") key else "$path.$key"
        if (!map.containsKey(key) || map[key] == null) {
            if (required) issues += error(fullPath, "Required string is missing.", "required-string")
            return null
        }
        return (map[key] as? String) ?: run {
            issues += error(fullPath, "Expected a string.", "expected-string")
            null
        }
    }

    private fun integer(map: Map<String, Any?>, key: String, path: String, required: Boolean = false): Int? {
        val fullPath = if (path == "$") key else "$path.$key"
        if (!map.containsKey(key) || map[key] == null) {
            if (required) issues += error(fullPath, "Required integer is missing.", "required-integer")
            return null
        }
        val number = map[key] as? Number
        if (number == null || number.toDouble() % 1.0 != 0.0 || number.toLong() !in Int.MIN_VALUE..Int.MAX_VALUE) {
            issues += error(fullPath, "Expected a 32-bit integer.", "expected-integer")
            return null
        }
        return number.toInt()
    }

    private fun float(map: Map<String, Any?>, key: String, path: String, required: Boolean = false): Float? {
        val fullPath = "$path.$key"
        if (!map.containsKey(key) || map[key] == null) {
            if (required) issues += error(fullPath, "Required finite number is missing.")
            return null
        }
        val number = map[key] as? Number
        val converted = number?.toFloat()
        if (number == null || !number.toDouble().isFinite() || converted == null || !converted.isFinite()) {
            issues += error(fullPath, "Expected a finite number.", "expected-finite-number")
            return null
        }
        return converted
    }

    private fun boolean(map: Map<String, Any?>, key: String, path: String, required: Boolean = false): Boolean? {
        val fullPath = "$path.$key"
        if (!map.containsKey(key) || map[key] == null) {
            if (required) issues += error(fullPath, "Required boolean is missing.", "required-boolean")
            return null
        }
        return (map[key] as? Boolean) ?: run {
            issues += error(fullPath, "Expected a boolean.", "expected-boolean")
            null
        }
    }

    private fun <T> enum(
        map: Map<String, Any?>,
        key: String,
        path: String,
        values: Iterable<T>,
        default: String?,
        yamlName: (T) -> String,
    ): T? {
        val raw = if (map.containsKey(key)) string(map, key, path, required = true) else default
        if (raw == null) return null
        return values.firstOrNull { yamlName(it) == raw } ?: run {
            issues += error("$path.$key", "Unknown value '$raw'.", "unknown-value", mapOf("value" to raw))
            null
        }
    }
}

internal fun ProfileDocument.toYamlMap(): Map<String, Any?> = linkedMapOf(
    "schema" to schema,
    "id" to id,
    "version" to version,
    "display_name" to displayName,
    "soc_class" to socClass,
    "setting_defaults" to settingDefaults.takeIf { it.isNotEmpty() },
    "logging" to logging.knownNoise.takeIf { it.isNotEmpty() }?.let { linkedMapOf("known_noise" to it) },
    "soc" to soc?.let {
        linkedMapOf(
            "model" to it.model,
            "introduced_year" to it.introducedYear,
            "cpu_cores" to it.cpuCores.map { cluster ->
                linkedMapOf("architecture" to cluster.architecture, "count" to cluster.count)
            }.takeIf { clusters -> clusters.isNotEmpty() },
        ).withoutNullValues()
    },
    "metadata" to linkedMapOf(
        "author" to metadata.author,
        "source" to metadata.source,
        "license" to metadata.license,
        "maturity" to metadata.maturity.name.lowercase(),
        "tested_firmware" to metadata.testedFirmware,
        "limitations" to metadata.limitations,
        "links" to metadata.links.map { linkedMapOf("label" to it.label, "url" to it.url) }
            .takeIf { it.isNotEmpty() },
    ).withoutNullValues(),
    "requires" to linkedMapOf(
        "min_core_version" to requires.minCoreVersion,
        "drivers" to requires.drivers.toList().sorted(),
    ).withoutNullValues(),
    "match" to linkedMapOf(
        "priority" to match.priority,
        "fallback" to match.fallback,
        "any" to match.any.map { group ->
            linkedMapOf("priority" to group.priority, "all" to group.all.map { predicate ->
                linkedMapOf(
                    "field" to predicate.field.yamlName,
                    "op" to predicate.op.yamlName,
                    "values" to predicate.values,
                )
            })
        },
    ),
    "platform" to ProfilePlatform.encode(platform),
    "hardware" to ProfileHardware.encode(hardware),
    "sensors" to ProfileSensors.encode(sensors),
    "identity" to ProfileIdentity.encode(identity),
    "input" to ProfileInput.encode(input),
    "cpu" to ProfileCpu.encode(cpu),
    "display" to ProfileDisplay.encode(display),
    "provisioning" to linkedMapOf(
        "software" to linkedMapOf(
            "webview" to provisioning.software.webView?.let {
                linkedMapOf<String, Any?>(
                    "artifact" to it.artifact,
                    "abis" to it.abis.takeIf { list -> list.isNotEmpty() },
                    "providers" to it.providers.takeIf { list -> list.isNotEmpty() },
                    "max_major" to it.maxMajor,
                ).withoutNullValues()
            },
            "companion" to provisioning.software.companion?.let {
                linkedMapOf("max_version" to it.maxVersion)
            },
            "renderers" to provisioning.software.renderers.takeIf { it.isNotEmpty() },
        ).withoutNullValues(),
        "display" to linkedMapOf(
            "density" to when (val density = provisioning.display.density) {
                is ProfileDensity.Fixed -> density.value
                is ProfileDensity.Strategy -> density.id
                null -> null
            },
            "font_scale" to provisioning.display.fontScale,
        ).withoutNullValues(),
        "packages" to provisioning.packages.map {
            linkedMapOf(
                "package" to it.packageName,
                "desired_state" to it.desiredState.yamlName,
                "importance" to it.importance.yamlName,
                "tags" to it.tags,
                "note" to it.note,
            )
        },
        "recipes" to provisioning.recipes.map { linkedMapOf("id" to it.id) },
    ),
).withoutNullValues()

private fun <K, V> LinkedHashMap<K, V?>.withoutNullValues(): LinkedHashMap<K, V> {
    val result = LinkedHashMap<K, V>()
    forEach { (key, value) -> if (value != null) result[key] = value }
    return result
}

private fun error(
    path: String,
    message: String,
    presentationCode: String? = null,
    presentationParams: Map<String, String> = emptyMap(),
) = ProfileIssue(
    ProfileIssueSeverity.ERROR,
    path.removePrefix("$."),
    message,
    presentationCode?.let { runCatching { ProfilePresentation(it, presentationParams) }.getOrNull() },
)
