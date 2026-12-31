package io.panelassistant.android.backup

import io.panelassistant.android.util.AndroidInput
import io.panelassistant.android.util.InstallPresentation
import java.io.Closeable
import java.io.File

/** Pure validation and file-backed execution boundary for a destructive HA Companion data restore. */
object CompanionRestore {
    const val DATABASE_FILE = "databases/HomeAssistantDB"
    const val MAX_DATABASE_BYTES = 32L * 1024L * 1024L
    const val MAX_PREFERENCE_BYTES = 2L * 1024L * 1024L
    const val MAX_AGGREGATE_BYTES = MAX_DATABASE_BYTES + 2L * MAX_PREFERENCE_BYTES

    val ALLOWED_FILES = listOf(
        DATABASE_FILE,
        "shared_prefs/session_0.xml",
        "shared_prefs/integration_0.xml",
    )
    data class FilePayload(val relativePath: String, val file: File, val deleteOnClose: Boolean = true) {
        val size: Long get() = file.length()
    }

    class Plan(val packageName: String, val files: List<FilePayload>) : Closeable {
        override fun close() {
            files.filter { it.deleteOnClose }.forEach { it.file.delete() }
        }
    }

    sealed class PlanResult {
        data class Valid(val plan: Plan) : PlanResult()
        data class Invalid(
            val reason: String,
            val presentation: InstallPresentation? = null,
        ) : PlanResult()
    }

    /** Validate already file-backed payloads, taking ownership only when [FilePayload.deleteOnClose] is true. */
    fun planFiles(
        packageName: String,
        files: List<FilePayload>,
        installedPackages: Set<String>,
    ): PlanResult {
        validateMetadata(packageName, files.map { it.relativePath }, installedPackages)?.let {
            files.filter { file -> file.deleteOnClose }.forEach { file -> file.file.delete() }
            return it
        }
        var total = 0L
        for (file in files) {
            val size = file.size
            val max = maxBytes(file.relativePath)
            if (!file.file.isFile || size !in 1..max || total > MAX_AGGREGATE_BYTES - size) {
                files.filter { it.deleteOnClose }.forEach { it.file.delete() }
                return invalidPayload("Companion file is empty or too large: ${file.relativePath}")
            }
            total += size
        }
        val ordered = ALLOWED_FILES.mapNotNull { rel -> files.singleOrNull { it.relativePath == rel } }
        return PlanResult.Valid(Plan(packageName, ordered))
    }

    private fun validateMetadata(
        packageName: String,
        paths: List<String>,
        installedPackages: Set<String>,
    ): PlanResult.Invalid? {
        if (!AndroidInput.isPackage(packageName) || packageName !in installedPackages) {
            return PlanResult.Invalid(
                "Companion package is not a supported installed package",
                InstallPresentation("companion-unsupported-package"),
            )
        }
        if (paths.isEmpty()) return invalidPayload("Companion restore contains no files")
        val seen = HashSet<String>()
        for (path in paths) {
            if (path !in ALLOWED_FILES) return invalidPayload("Unsupported Companion file: $path")
            if (!seen.add(path)) return invalidPayload("Duplicate Companion file: $path")
        }
        return null
    }

    private fun invalidPayload(reason: String) = PlanResult.Invalid(
        reason,
        InstallPresentation("companion-payload-invalid"),
    )

    fun maxBytes(relativePath: String): Long =
        if (relativePath == DATABASE_FILE) MAX_DATABASE_BYTES else MAX_PREFERENCE_BYTES

    /** Payloads after bounded local SQLite validation and any approved preparation mutation. */
    class Preparation(
        val files: List<FilePayload>,
        val repairedInternalUrls: Int = 0,
        private val ownedFiles: List<File> = emptyList(),
    ) : Closeable {
        override fun close() = ownedFiles.forEach { it.delete() }

        companion object {
            fun unchanged(plan: Plan) = Preparation(plan.files)
            fun withPreparedFiles(files: List<FilePayload>, repaired: Int, ownedFiles: List<File>) =
                Preparation(files, repaired, ownedFiles)
        }
    }
}
