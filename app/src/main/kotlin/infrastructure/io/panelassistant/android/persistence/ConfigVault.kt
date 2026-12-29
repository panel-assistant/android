package io.panelassistant.android.persistence

import io.panelassistant.android.PreDatabaseSettings
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.replace
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

/**
 * A small, unconditional copy of the only data whose loss is a crisis.
 *
 * Configuration is roughly 0.2% of the database and effectively all of its value: losing a hundred
 * thousand rows of statistics is an annoyance, losing a hundred rows of configuration stops the panel
 * showing a dashboard and a non-technical owner cannot recover it. The existing whole-database
 * pre-migration snapshot protects it only incidentally, and **skips entirely** when the database is too
 * large or free space is short — that is, exactly under the storage pressure that makes loss likely.
 * It also cannot cover imported device profiles, which live outside the database.
 *
 * This vault inverts that: because the payload is tiny it carries no size ceiling and no free-space
 * gate, and it keeps far more generations than a whole-database copy could afford. It is deliberately a
 * flat text dump of the `app_state*` rows rather than a database copy, so it stays readable by any
 * future build and survives corruption of the database file itself.
 *
 * Pure and filesystem-only: rows are supplied by the caller so this is testable without Android.
 */
object ConfigVault {
    const val VAULT_DIRECTORY = "config-vault"
    const val DEFAULT_GENERATIONS = 50
    private const val GENERATIONS_WHEN_FULL = 3

    private const val FORMAT = "hapaneld-config-vault/1"
    private const val HASH_PREFIX = "sha256:"

    /** One `app_state` row. [valueText] is null for a stored null. */
    data class StateRow(
        val namespace: String,
        val key: String,
        val type: String,
        val valueText: String?,
        val updatedAt: Long,
    )

    data class Export(val rows: List<StateRow>, val profiles: Map<String, String>) {
        internal val beforeVersion1: Boolean
            get() = rows.firstOrNull { it.namespace == PreDatabaseSettings.NAMESPACE && it.key == SettingsRegistry.SCHEMA_KEY }
                ?.valueText?.toIntOrNull()?.let(SettingsRegistry::isBeforeVersion1) == true
    }

    /** A later start may read what this one could not. Never thrown for damage, which would keep the panel off for good. */
    class NotReadableNow(cause: Throwable) : IOException("the saved settings cannot be read now", cause)

    /**
     * Writes a new generation, which survives a power cut once this returns it. Returns null when there is genuinely
     * nothing to protect or the storage refuses, never because space was tight. An empty row set is refused so a
     * database that failed to open cannot quietly overwrite good generations with an empty one.
     */
    internal fun write(
        vaultDir: File,
        export: Export,
        atMillis: Long,
        keep: Int = DEFAULT_GENERATIONS,
        files: DurableFiles = DeviceFiles,
    ): File? {
        if (export.rows.isEmpty()) return null
        return runCatching {
            // A restore takes the newest name, and a panel's clock can start years behind.
            val newest = generations(vaultDir).firstOrNull()?.let(::stamp) ?: 0L
            val file = File(vaultDir, "config-${maxOf(atMillis, newest + 1)}.vault")
            val body = encode(export).toByteArray(Charsets.UTF_8)
            runCatching { files.replace(file, body) }.getOrElse {
                // The storage may be full, and these copies are the only space this file can give back.
                prune(vaultDir, GENERATIONS_WHEN_FULL, files)
                files.replace(file, body)
            }
            prune(vaultDir, keep, files)
            file
        }.getOrNull()
    }

    /** Generations newest first, whether or not they verify. */
    fun generations(vaultDir: File): List<File> =
        unlessPassing { Files.newDirectoryStream(vaultDir.toPath()).use { files -> files.map { it.toFile() } } }.orEmpty()
            .filter { it.isFile && it.name.startsWith("config-") && it.name.endsWith(".vault") }
            .sortedByDescending { stamp(it) }

    /** The newest generation, or null when it is damaged, whatever the older ones hold. Throws [NotReadableNow]. */
    fun newest(vaultDir: File): Export? = generations(vaultDir).firstOrNull()?.exportOrNull()

    /** The newest generation from version 1.0 or later that verifies, or null when none does. Throws [NotReadableNow]. */
    fun newestValid(vaultDir: File): Export? =
        generations(vaultDir).firstNotNullOfOrNull { file -> file.exportOrNull()?.takeUnless { it.beforeVersion1 } }

    /**
     * Parses and verifies a generation. Returns null for anything unrecognised, truncated or whose
     * digest does not match: a corrupt export must be discarded rather than restored over live config.
     */
    fun decode(body: String?): Export? {
        if (body == null) return null
        val lines = body.lineSequence().toList()
        if (lines.firstOrNull() != FORMAT) return null
        val digestLine = lines.getOrNull(1)?.takeIf { it.startsWith(HASH_PREFIX) } ?: return null
        val payload = lines.drop(2)
        if (digest(payload.joinToString("\n")) != digestLine.removePrefix(HASH_PREFIX)) return null

        val rows = mutableListOf<StateRow>()
        val profiles = mutableMapOf<String, String>()
        for (line in payload) {
            val parts = line.split('\t')
            when (parts.firstOrNull()) {
                "S" -> {
                    if (parts.size != 6) return null
                    rows += StateRow(
                        namespace = unescape(parts[1]),
                        key = unescape(parts[2]),
                        type = unescape(parts[3]),
                        valueText = parts[4].takeIf { it != "\u0000" }?.let(::unescape),
                        updatedAt = parts[5].toLongOrNull() ?: return null,
                    )
                }
                "P" -> {
                    if (parts.size != 3) return null
                    profiles[unescape(parts[1])] = unescape(parts[2])
                }
                "" -> Unit
                else -> return null
            }
        }
        return Export(rows, profiles).takeIf { it.rows.isNotEmpty() }
    }

    /**
     * The counterpart to [decode]. Public because the portable backup archive carries the same payload:
     * one codec means a vault generation and a backup entry stay readable by the same parser.
     */
    fun encode(export: Export): String {
        val payload = buildList {
            export.rows.sortedWith(compareBy({ it.namespace }, { it.key })).forEach { row ->
                add(
                    listOf(
                        "S", escape(row.namespace), escape(row.key), escape(row.type),
                        row.valueText?.let(::escape) ?: "\u0000", row.updatedAt.toString(),
                    ).joinToString("\t"),
                )
            }
            export.profiles.toSortedMap().forEach { (name, content) ->
                add(listOf("P", escape(name), escape(content)).joinToString("\t"))
            }
        }.joinToString("\n")
        return "$FORMAT\n$HASH_PREFIX${digest(payload)}\n$payload"
    }

    private fun prune(vaultDir: File, keep: Int, files: DurableFiles) {
        val generations = generations(vaultDir)
        val usable = generations.firstOrNull { it.exportOrNull() != null }
        (generations.drop(keep.coerceAtLeast(1)) - setOfNotNull(usable)).forEach { runCatching { files.delete(it) } }
        // Abandoned partial writes are never restore candidates; do not let them accumulate. Older versions of the app
        // named theirs `.partial`.
        (vaultDir.listFiles() ?: emptyArray()).filter { it.name.endsWith(".partial") || it.name.startsWith(".config-") }
            .forEach { runCatching { files.delete(it) } }
    }

    private fun stamp(file: File): Long =
        file.name.removePrefix("config-").removeSuffix(".vault").toLongOrNull() ?: 0L

    /** Not by java.nio: on Android that fails in an interrupted thread, and a good copy would look damaged. */
    private fun File.exportOrNull(): Export? = unlessPassing { decode(String(readBytes(), Charsets.UTF_8)) }

    private fun <T> unlessPassing(read: () -> T): T? =
        runCatching(read).getOrElse { if (mayPass(it)) throw NotReadableNow(it) else null }

    /** By the system's own words: java.nio reports the error only as text. */
    internal fun mayPass(failure: Throwable): Boolean = failure is OutOfMemoryError ||
        listOf("Too many open files", "File table overflow", "Out of memory", "Cannot allocate memory")
            .any { it in failure.message.orEmpty() }

    private fun digest(payload: String): String =
        MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // Tab and newline are the record separators, so they must not survive inside a field.
    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val character = value[index]
            if (character != '\\' || index == value.length - 1) {
                out.append(character); index++; continue
            }
            when (val next = value[index + 1]) {
                't' -> out.append('\t')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                '\\' -> out.append('\\')
                else -> out.append(next)
            }
            index += 2
        }
        return out.toString()
    }
}
