package io.panelassistant.android.device.profile

import java.net.URI

/**
 * One object of the profile format, declared once: each call below names a key, the property that holds it,
 * its documentation and its own rule. Decoding, writing, validation and the documented schema all walk this
 * list, so a key cannot be read without being written, documented and checked. The declaration order is the
 * order keys are written in, which stored drafts and exported profiles depend on.
 *
 * Rules that compare several fields stay in [ProfileValidator].
 */
internal abstract class ProfileObject<O : Any>(private val blank: O) {
    private class Field<O>(
        val key: String,
        val decode: (O, Map<String, Any?>, String, MutableList<ProfileIssue>) -> O,
        val encode: (O) -> Any?,
        val validate: (O, String, MutableList<ProfileIssue>) -> Unit,
        val describe: (String) -> List<ProfileFieldDescriptor>,
    )

    private val fields = mutableListOf<Field<O>>()

    /** Reads an object that is always present in the document: an absent one holds its defaults. */
    fun decode(value: Any?, path: String, issues: MutableList<ProfileIssue>, required: Boolean = false): O =
        decodeOrNull(value, path, issues, required) ?: decodeMap(emptyMap(), path, issues)

    fun decodeOrNull(value: Any?, path: String, issues: MutableList<ProfileIssue>, required: Boolean = false): O? {
        val map = profileMap(value, path.ifEmpty { "$" }, issues, required) ?: return null
        val known = fields.mapTo(mutableSetOf()) { it.key }
        map.keys.filterNot { it in known }.forEach { issues += profileError(child(path, it), "Unknown field.", "unknown-field") }
        return decodeMap(map, path, issues)
    }

    private fun decodeMap(map: Map<String, Any?>, path: String, issues: MutableList<ProfileIssue>): O =
        fields.fold(blank) { result, field -> field.decode(result, map, child(path, field.key), issues) }

    fun encode(value: O): Map<String, Any> = linkedMapOf<String, Any>().apply {
        fields.forEach { field -> field.encode(value)?.let { put(field.key, it) } }
    }

    fun validate(value: O, path: String, issues: MutableList<ProfileIssue>) =
        fields.forEach { it.validate(value, child(path, it.key), issues) }

    fun describe(path: String): List<ProfileFieldDescriptor> = fields.flatMap { it.describe(child(path, it.key)) }

    /**
     * A single value. [required] refuses the key's block without it. [whenNull] is what a key written with
     * no value means, where that is not the same as leaving the key out.
     */
    protected fun <V : Any> value(
        key: String,
        kind: FieldKind<V>,
        get: (O) -> V?,
        set: O.(V) -> O,
        description: String,
        required: Boolean = false,
        type: String? = null,
        omitDefault: Boolean = false,
        refuseNull: Boolean = false,
        whenNull: V? = null,
        rule: FieldRule<V>? = null,
    ) {
        val default = get(blank)
        fields += Field(
            key = key,
            decode = { target, map, path, issues ->
                val raw = map[key]
                if (raw == null && (required || (refuseNull && key in map))) issues += kind.missing(path)
                val value = if (raw != null) kind.decode(raw, path, issues) else whenNull?.takeIf { key in map }
                if (value != null) target.set(value) else target
            },
            encode = { source -> get(source)?.takeUnless { omitDefault && it == default }?.let(kind.encode)?.let(::unshared) },
            validate = { source, path, issues ->
                if (rule != null) get(source)?.let { rule.check(FieldReport(path, issues), it) }
            },
            describe = { path ->
                val values = rule?.values ?: kind.values
                listOf(ProfileFieldDescriptor(path, type ?: if (values.isNotEmpty() && kind.type == "string") "enum" else kind.type, required, values, description, rule?.limits ?: ProfileFieldLimits()))
            },
        )
    }

    /** An object that is always present in the document. */
    protected fun <T : Any> group(
        key: String,
        spec: ProfileObject<T>,
        get: (O) -> T,
        set: O.(T) -> O,
        required: Boolean = false,
        refuseNull: Boolean = false,
        omitEmpty: Boolean = false,
    ) {
        fields += Field(
            key = key,
            decode = { target, map, path, issues ->
                target.set(spec.decode(map[key], path, issues, required || (refuseNull && key in map)))
            },
            encode = { source -> spec.encode(get(source)).takeUnless { omitEmpty && it.isEmpty() } },
            validate = { source, path, issues -> spec.validate(get(source), path, issues) },
            describe = spec::describe,
        )
    }

    /**
     * An object the document holds as null when absent. With [explainWrongType], a value that is not a
     * mapping is also told which keys it should have held.
     */
    protected fun <T : Any> optional(
        key: String,
        spec: ProfileObject<T>,
        get: (O) -> T?,
        set: O.(T) -> O,
        description: String? = null,
        explainWrongType: Boolean = false,
    ) {
        fields += Field(
            key = key,
            decode = { target, map, path, issues ->
                val block = if (explainWrongType && map[key] != null) spec.decode(map[key], path, issues) else spec.decodeOrNull(map[key], path, issues)
                block?.let { target.set(it) } ?: target
            },
            encode = { source -> get(source)?.let(spec::encode) },
            validate = { source, path, issues -> get(source)?.let { spec.validate(it, path, issues) } },
            describe = { path ->
                listOfNotNull(description?.let { ProfileFieldDescriptor(path, "object", false, emptyList(), it) }) + spec.describe(path)
            },
        )
    }

    protected fun <T : Any> objects(
        key: String,
        spec: ProfileObject<T>,
        get: (O) -> List<T>,
        set: O.(List<T>) -> O,
        description: String? = null,
        required: Boolean = false,
        omitDefault: Boolean = false,
        rule: FieldRule<List<T>>? = null,
    ) {
        fields += Field(
            key = key,
            decode = { target, map, path, issues ->
                target.set(profileList(map[key], path, issues, required).mapIndexed { i, item -> spec.decode(item, "$path[$i]", issues, required = true) })
            },
            encode = { source -> get(source).takeUnless { omitDefault && it.isEmpty() }?.map(spec::encode) },
            validate = { source, path, issues ->
                rule?.check?.invoke(FieldReport(path, issues), get(source))
                get(source).forEachIndexed { i, item -> spec.validate(item, "$path[$i]", issues) }
            },
            describe = { path ->
                listOfNotNull(description?.let { ProfileFieldDescriptor("$path[]", "object[]", false, emptyList(), it, limits = rule?.limits ?: ProfileFieldLimits()) }) + spec.describe("$path[]")
            },
        )
    }

    /** Keys older cores wrote. They are accepted so immutable stored revisions keep loading, and ignored. */
    protected fun retired(vararg keys: String) = keys.forEach { key -> ignored(key) { _, _, _ -> } }

    /** A retired block: still closed to keys it never had. */
    protected fun retiredBlock(key: String, known: Set<String>) = ignored(key) { value, path, issues ->
        profileMap(value, path, issues)?.keys?.filterNot { it in known }?.forEach {
            issues += profileError(child(path, it), "Unknown field.", "unknown-field")
        }
    }

    private fun ignored(key: String, inspect: (Any?, String, MutableList<ProfileIssue>) -> Unit) {
        fields += Field(key, { target, map, path, issues -> inspect(map[key], path, issues); target }, { null }, { _, _, _ -> }, { emptyList() })
    }

    /**
     * Absent collections hold one shared default. The YAML writer names an object it meets twice with an alias,
     * which the strict parser refuses, so each key writes a collection of its own.
     */
    private fun unshared(value: Any): Any = when (value) {
        is List<*> -> ArrayList(value)
        is Map<*, *> -> LinkedHashMap(value)
        else -> value
    }

    private fun child(path: String, key: String) = if (path.isEmpty()) key else "$path.$key"
}

/** How one YAML value becomes a typed one and back. [decode] returns null after reporting a wrong type. */
internal class FieldKind<V : Any>(
    val type: String,
    val missing: (String) -> ProfileIssue,
    val values: List<String> = emptyList(),
    val encode: (V) -> Any = { it },
    val decode: (Any?, String, MutableList<ProfileIssue>) -> V?,
)

internal val TEXT = FieldKind<String>("string", { profileError(it, "Required string is missing.", "required-string") }) { raw, path, issues ->
    raw as? String ?: refuse(issues, path, "This needs text. If it is a number, true or false, put quotes around it.", "expected-string")
}

internal val BOOLEAN = FieldKind<Boolean>("boolean", { profileError(it, "Required boolean is missing.", "required-boolean") }) { raw, path, issues ->
    raw as? Boolean ?: refuse(issues, path, "Use true or false, in lower case and without quotes.", "expected-boolean")
}

internal val INTEGER = FieldKind<Int>("integer", { profileError(it, "Required integer is missing.", "required-integer") }) { raw, path, issues ->
    raw.asInt() ?: refuse(issues, path, "Use a whole number, without quotes or units. Very large numbers are not accepted.", "expected-integer")
}

internal val NUMBER = FieldKind<Float>("number", { profileError(it, "Required finite number is missing.") }) { raw, path, issues ->
    raw.asFiniteFloat() ?: refuse(issues, path, "Use a plain number such as 0.5, without quotes or units.", "expected-finite-number")
}

/** A number kept at the precision the author wrote. */
internal val PRECISE_NUMBER = FieldKind<Double>("number", NUMBER.missing) { raw, path, issues ->
    NUMBER.decode(raw, path, issues)?.let { (raw as Number).toDouble() }
}

/** A mapping whose keys the author chooses. */
internal val OBJECT = FieldKind<Map<String, Any?>>("object", { profileError(it, "Required mapping is missing.", "required-mapping") }) { raw, path, issues ->
    profileMap(raw, path, issues)
}

internal val TEXTS = FieldKind<List<String>>("string[]", { profileError(it, "Required list is missing.", "required-list") }) { raw, path, issues ->
    profileList(raw, path, issues).mapIndexed { index, item -> TEXT.decode(item, "$path[$index]", issues).orEmpty() }
}

internal val INTEGERS = FieldKind<List<Int>>("integer[]", TEXTS.missing) { raw, path, issues ->
    profileList(raw, path, issues).mapIndexedNotNull { index, item -> INTEGER.decode(item, "$path[$index]", issues) }
}

/** A value the decoder itself refuses when it is not one of [entries]. */
internal fun <E : Any> oneOfEntries(entries: List<E>, yamlName: (E) -> String) =
    FieldKind("enum", TEXT.missing, entries.map(yamlName), yamlName) { raw, path, issues ->
        TEXT.decode(raw, path, issues)?.let { name ->
            entries.firstOrNull { yamlName(it) == name }
                ?: refuse(issues, path, "Unknown value '$name'.", "unknown-value", mapOf("value" to name))
        }
    }

internal fun refuse(issues: MutableList<ProfileIssue>, path: String, message: String, code: String, params: Map<String, String> = emptyMap()): Nothing? {
    issues += profileError(path, message, code, params)
    return null
}

internal fun Any?.asInt(): Int? = (this as? Number)
    ?.takeIf { it.toDouble() % 1.0 == 0.0 && it.toLong() in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

private fun Any?.asFiniteFloat(): Float? = (this as? Number)
    ?.takeIf { it.toDouble().isFinite() }?.toFloat()?.takeIf { it.isFinite() }

@Suppress("UNCHECKED_CAST")
internal fun profileMap(value: Any?, path: String, issues: MutableList<ProfileIssue>, required: Boolean = false): Map<String, Any?>? {
    if (value is Map<*, *>) return value as Map<String, Any?>
    if (value != null) issues += profileError(path, "This needs settings written as name: value, one per line, not a single value or a list.", "expected-mapping")
    else if (required) issues += OBJECT.missing(path)
    return null
}

internal fun profileList(value: Any?, path: String, issues: MutableList<ProfileIssue>, required: Boolean = false): List<Any?> {
    if (value is List<*>) return value
    if (value != null) issues += profileError(path, "This needs a list. Start each entry on a new line with a hyphen.", "expected-list")
    else if (required) issues += TEXTS.missing(path)
    return emptyList()
}

internal fun profileError(path: String, message: String, code: String? = null, params: Map<String, String> = emptyMap()) = ProfileIssue(
    ProfileIssueSeverity.ERROR,
    path,
    message,
    code?.let { runCatching { ProfilePresentation(it, params) }.getOrNull() },
)

/** Where a rule reports; [at] points inside the value, such as `[2]`. */
internal class FieldReport(private val path: String, private val issues: MutableList<ProfileIssue>) {
    fun reject(message: String, code: String? = null, params: Map<String, String> = emptyMap(), at: String = "") {
        issues += profileError(path + at, message, code, params)
    }

    fun at(suffix: String) = FieldReport(path + suffix, issues)

    /** Whether [check] reported nothing. */
    fun accepts(check: () -> Unit): Boolean = issues.size.let { before -> check(); issues.size == before }
}

/** What one value may be. [values] and [limits] are also published with the schema. */
internal class FieldRule<in V>(
    val values: List<String> = emptyList(),
    val limits: ProfileFieldLimits = ProfileFieldLimits(),
    val check: FieldReport.(V) -> Unit,
)

internal operator fun <V> FieldRule<V>.plus(other: FieldRule<V>) = FieldRule<V>(
    values + other.values,
    ProfileFieldLimits(
        limits.minimum ?: other.limits.minimum, limits.maximum ?: other.limits.maximum,
        limits.maximumItems ?: other.limits.maximumItems, limits.pattern ?: other.limits.pattern,
    ),
) { check(this, it); other.check(this, it) }

internal fun within(range: IntRange, message: String, code: String? = null) =
    FieldRule<Int>(limits = ProfileFieldLimits(range.first, range.last)) { if (it !in range) reject(message, code) }

internal fun within(range: ClosedFloatingPointRange<Float>, message: String, code: String? = null) =
    FieldRule<Float>(limits = ProfileFieldLimits(range.start, range.endInclusive)) { if (it !in range) reject(message, code) }

internal fun matching(pattern: Regex, message: String, code: String? = null) =
    FieldRule<String>(limits = ProfileFieldLimits(pattern = pattern.pattern)) { if (!pattern.matches(it)) reject(message, code) }

internal fun finite(message: String) = FieldRule<Float> { if (!it.isFinite()) reject(message) }

/** One of the core's own names. [reads] is the name's own reader, where that is more lenient than exact text. */
internal fun oneOf(names: Collection<String>, code: String? = null, reads: (String) -> Any? = { it.takeIf(names::contains) }, message: (String) -> String) = FieldRule<String>(names.toList()) {
    if (reads(it) == null) reject(message(it), code, mapOf("value" to it).filterKeys { name -> name in ProfilePresentation.expectedParams(code.orEmpty()).orEmpty() })
}

internal fun oneOf(numbers: Set<Int>, message: (Int) -> String) = FieldRule<Int> { if (it !in numbers) reject(message(it)) }

/** A path the core may act on with privilege. */
internal fun allowedPath(allowed: Set<String>) = FieldRule<String> {
    val names = allowed.sorted().joinToString()
    if (it !in allowed) reject("Unsupported privileged path; allowed values: $names.", "unsupported-privileged-path", mapOf("allowed" to names))
}

/** Optional display text: bounded, and free of control characters. */
internal fun text(max: Int = 100) = FieldRule<String> { value ->
    if (value.isBlank() || value.length > max || value.any { it.code < 0x20 || it.code == 0x7f }) {
        reject("Must contain 1-$max characters without control characters.", "bounded-text", mapOf("min" to "1", "max" to max.toString()))
    }
}

/** Required text, bounded only in length. */
internal fun requiredText(max: Int = 100) = FieldRule<String> { value ->
    if (value.isBlank() || value.length > max) {
        reject("Must contain 1-$max characters.", "bounded-text-basic", mapOf("min" to "1", "max" to max.toString()))
    }
}

internal val HTTPS_URL = FieldRule<String> { value ->
    val uri = runCatching { URI(value) }.getOrNull()
    if (value.length > 500 || uri?.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) {
        reject("Use a full https:// address of at most 500 characters, without a user name or password.", "invalid-https-url")
    }
}

internal fun <T> atMost(max: Int, message: String, code: String? = null) =
    FieldRule<List<T>>(limits = ProfileFieldLimits(maximumItems = max)) { if (it.size > max) reject(message, code) }

/** Every entry satisfies [item]. */
internal fun each(item: FieldRule<String>) = FieldRule<List<String>>(item.values, item.limits) { list ->
    list.forEachIndexed { index, value -> item.check(at("[$index]"), value) }
}

/**
 * Every entry satisfies [item] and none repeats. An entry [item] refused is not also called a duplicate
 * unless [reportBoth].
 */
internal fun eachOnce(item: FieldRule<String>, code: String? = null, reportBoth: Boolean = false, duplicate: (String) -> String) =
    FieldRule<List<String>>(item.values, item.limits) { list ->
        val seen = mutableSetOf<String>()
        list.forEachIndexed { index, value ->
            val accepted = accepts { item.check(at("[$index]"), value) }
            if (!seen.add(value) && (accepted || reportBoth)) reject(duplicate(value), code, at = "[$index]")
        }
    }
