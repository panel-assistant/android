package io.panelassistant.android.http

import android.content.Context
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityBackupState
import io.panelassistant.android.HA_SIGN_IN_KEYS
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.stableOwner
import io.panelassistant.android.managedHaRefreshFingerprint
import io.panelassistant.android.panelAssistantDiscoveryId
import io.panelassistant.android.planOwnerChoices
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.config.SettingSpec
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.readThenClose
import io.panelassistant.android.device.profile.ProfileAdmin
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.persistence.StateArchiveSection
import io.panelassistant.android.persistence.BackupIdentity
import io.panelassistant.android.persistence.CatalogProximityCalibrationCustody
import io.panelassistant.android.persistence.ProximityCalibrationBackup
import io.panelassistant.android.persistence.ProximityCalibrationCustody
import io.panelassistant.android.util.CompanionInstaller
import io.panelassistant.android.util.ByteLimitExceeded
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.Json
import io.panelassistant.android.util.withStagedFiles
import java.io.File

internal class PanelBackupBuilder(
    private val appContext: android.content.Context,
    private val config: Config,
    private val cacheDir: File,
    private val configLiveValues: () -> Map<String, String>,
    private val effectiveValue: (io.panelassistant.android.config.SettingSpec, Map<String, String>) -> String,
    private val profileAdmin: ProfileAdmin?,
    private val captureCompanion: () -> CapturedCompanion,
    private val wakeWords: io.panelassistant.android.assist.wakeword.WakeWordCatalog?,
    private val calibrations: ProximityCalibrationCustody = CatalogProximityCalibrationCustody(appContext),
    private val dashboardIssues: io.panelassistant.android.persistence.DashboardIssueCustody =
        io.panelassistant.android.persistence.CatalogDashboardIssueCustody(appContext),
    private val exportState: () -> List<ConfigVault.StateRow> = {
        readThenClose(EntityCatalogStore(appContext), { it.close() }) { it.exportAppState() }
    },
) {
    private data class BackupArchiveParts(
        val manifest: String,
        val sources: List<PanelBackup.ArchiveSource>,
        val ownedFiles: List<File>,
        val stateUnavailable: Boolean,
    )

    /** Build a file-backed v2 container. Companion bytes are raw ZIP entries, not base64 JSON. */
    fun build(request: CompanionBackupRequest, passphrase: String): PanelBackup.Artifact {
        // Resolve before reserving: the staging bound has to describe the backup this panel is going to
        // build, not the largest one the request could have meant. An omitted request on a Companion-free
        // panel would otherwise reserve room for a capture that never happens, and could be refused for
        // storage the archive never needed.
        val includeCompanion = resolveCompanionInclusion(request) {
            CompanionInstaller.installedPkg(appContext) != null
        }
        if (cacheDir.usableSpace < backupStagingRequirement(includeCompanion, passphrase.isNotEmpty())) {
            throw CompanionBackupUnavailable(
                "Insufficient storage to stage a backup safely", InstallPresentation("backup-no-space"),
            )
        }
        val capture = if (includeCompanion) captureCompanion() else null
        return withBackupCaptureAndPlaintext(
            capture,
            createPlaintext = { File.createTempFile("panel-backup-", ".zip", cacheDir) },
        ) { ownedCapture, plain ->
            var sealed: File? = null
            var parts: BackupArchiveParts? = null
            withBackupArtifactCleanup(
                plain = plain,
                sealed = { sealed },
                ownedFiles = { parts?.ownedFiles.orEmpty() },
            ) {
                parts = backupArchiveParts(ownedCapture)
                plain.outputStream().use { output ->
                    PanelBackup.writeArchive(
                        output,
                        parts.manifest,
                        parts.sources,
                        MAX_BACKUP_MANIFEST_BYTES,
                    )
                }
                val plaintextLimit = if (passphrase.isEmpty()) MAX_RESTORE_BYTES
                    else PanelBackup.maxSealablePlaintextBytes(MAX_RESTORE_BYTES)
                if (plain.length() !in 1..plaintextLimit) throw ByteLimitExceeded(plaintextLimit)
                val stateUnavailable = parts.stateUnavailable
                if (passphrase.isEmpty()) {
                    return@withBackupCaptureAndPlaintext PanelBackup.Artifact(plain, "zip", stateUnavailable)
                }
                sealed = File.createTempFile("panel-backup-", ".hpb", cacheDir)
                plain.inputStream().use { input ->
                    sealed.outputStream().use { output -> PanelBackup.seal(input, output, passphrase) }
                }
                if (sealed.length() !in 1..MAX_RESTORE_BYTES) throw ByteLimitExceeded(MAX_RESTORE_BYTES)
                encryptedBackupArtifact(plain, sealed, stateUnavailable)
            }
        }
    }

    /**
     * Everything a backup reads, read once. The staged archive, the streamed one and the fingerprint
     * ([BackupFingerprint]) are all written from one capture, so what an archive holds and what its
     * fingerprint describes cannot drift apart.
     */
    internal class Capture(
        /** The manifest settings, including portable credentials and excluding managed sign-in credentials. */
        val settings: Map<String, String>,
        /**
         * The same projection over the persisted values alone, without the live controller readings
         * ([configLiveValues]: the CPU governor read back from the kernel, possibly over su). The fingerprint
         * uses this, so a status read never reaches root and a governor the vendor moved is not a change.
         */
        val persistedSettings: Map<String, String>,
        val managedSignIn: ArchivedManagedSignIn?,
        val exposures: Map<String, String>,
        /** The owner profile's id and revision, or null when none is applied. */
        val ownerProfile: Pair<String, String>?,
        val entity: DashboardEntityBackupState,
        val profileJson: String?,
        val stateRows: List<ConfigVault.StateRow>,
        /** The values a restore of these rows to the captured panel and profile would apply. */
        val ownerChoices: Result<Map<String, Any>>,
        /** The validated `ignored_dashboard_issues` manifest member, or empty. */
        val ignoredFragment: String,
        val ignoredRows: List<io.panelassistant.android.persistence.DashboardIgnoredIssue>,
        val calibrations: List<EntityCatalogStore.ProximityModelRow>,
        /** Why app_state or the ignored findings could not be read; the archive marks itself incomplete. */
        val stateFailure: Throwable?,
        /** Why the calibrations could not be read; the archive leaves them out. */
        val calibrationFailure: Throwable?,
    )

    /**
     * Read every source but the imported wake words ([importedWakeWords]), which are files and large.
     * [withLiveValues] false skips the live controller readings, which only the archive needs.
     */
    internal fun capture(withLiveValues: Boolean = true): Capture {
        fun project(live: Map<String, String>) = projectConfigSnapshot(
            specs = SettingsRegistry.settable(),
            zigbeeRouterConfigured = config.zigbeeRouterConfigured,
            // A restore leaves these settings with the receiving owner. The raw state dump still records them.
            excludedKeys = ENTITY_STATE_CONFIG_KEYS + SettingsRegistry.ownerOnlyKeys,
            effectiveValue = { effectiveValue(it, live) },
        )
        val live = if (withLiveValues) configLiveValues() else emptyMap()
        val (persistedSettings, settings, managedSignIn) = config.synchronizedTransaction {
            val persisted = project(emptyMap())
            val effective = if (live.isEmpty()) persisted else project(live)
            val refresh = effective["ha_refresh_token"].orEmpty()
            val hash = config.managedHaRefreshFingerprint().takeIf {
                refresh.isNotEmpty() && it == HaConnectionRoutes.refreshFingerprint(refresh)
            }
            val signIn = hash?.let {
                val verified = HaConnectionRoutes.managedAccountConnection(config, config.haAuthSnapshot().stableOwner())
                ArchivedManagedSignIn(hash, verified?.instanceId, verified?.userId)
            }
            if (signIn == null) Triple(persisted, effective, null)
            else Triple(persisted - HA_SIGN_IN_KEYS, effective - HA_SIGN_IN_KEYS, signIn)
        }
        val profileJson = profileAdmin?.exportBackup()?.toJson()?.toString()
        // A database that will not read must not cost the owner the rest of the backup, which still
        // carries the validated config projection — but it must not be silent either. The failure is
        // logged and marked in the manifest, so this archive can never be mistaken for one taken
        // from a panel that simply had nothing stored.
        // Not `use { }`: SQLiteOpenHelper only implements AutoCloseable from API 29, so `use`
        // compiles against the current compileSdk yet throws ClassCastException at runtime on
        // Android 8.1. readThenClose also isolates the close, so a store that exported successfully
        // but failed to close still contributes its rows.
        val stateCapture = runCatching(exportState)
            .onFailure { Log.w(TAG, "backup could not read app_state", it) }
        val ignoredCapture = runCatching { dashboardIssues.export() }.onFailure {
            // The catalog also validates its rows: malformed or oversized decisions must refuse,
            // rather than masquerade as an operational database failure.
            if (it is IllegalArgumentException) throw it
            Log.w(TAG, "backup could not read ignored dashboard findings", it)
        }
        // Validate before degradation, even when app_state failed. Both logical payloads share
        // the existing incomplete-state marker; a partial DB read must never claim full custody.
        val ignoredRows = ignoredCapture.getOrDefault(emptyList())
        val ignoredFragment = io.panelassistant.android.persistence.DashboardIssueBackup.manifestFragment(ignoredRows)
        val stateFailure = stateCapture.exceptionOrNull() ?: ignoredCapture.exceptionOrNull()
        // Its own table, so its own read: an unreadable calibration leaves it out of this archive and
        // costs nothing else.
        val calibrationCapture = runCatching { calibrations.export() }
            .onFailure { Log.w(TAG, "backup could not read the proximity calibration", it) }
        val profile = config.profile
        val capturedRows = if (stateFailure == null) stateCapture.getOrThrow() else emptyList()
        // The state export has its own read boundary and can observe a cutover after the settings capture.
        val rawConfig = capturedRows.filter { it.namespace == "config" }.associate { it.key to it.valueText }
        val rawRefresh = rawConfig["ha_refresh_token"].orEmpty()
        val rawManaged = rawRefresh.isNotEmpty() &&
            rawConfig[HaConnectionRoutes.MANAGED_REFRESH_KEY] == HaConnectionRoutes.refreshFingerprint(rawRefresh)
        val stateRows = if (managedSignIn != null || rawManaged) {
            capturedRows.filterNot { it.namespace == "config" && it.key in HA_SIGN_IN_KEYS }
        } else capturedRows
        return Capture(
            settings = settings,
            persistedSettings = persistedSettings,
            managedSignIn = managedSignIn,
            exposures = persistedExposureValues(config),
            ownerProfile = profile?.let { it.id to it.revision },
            entity = config.dashboardEntityBackupState(),
            profileJson = profileJson,
            stateRows = stateRows,
            ownerChoices = runCatching {
                config.planOwnerChoices(stateRows, samePanel = true, profileMatches = profile != null, profile = profile).values
            },
            ignoredFragment = if (stateFailure == null) ignoredFragment else "",
            ignoredRows = if (stateFailure == null) ignoredRows else emptyList(),
            calibrations = calibrationCapture.getOrDefault(emptyList()),
            stateFailure = stateFailure,
            calibrationFailure = calibrationCapture.exceptionOrNull(),
        )
    }

    /**
     * Imported wake words are files the settings only name, and their encoded entry, or null when there is
     * none: the section exists only when there is one, so a panel without imports still writes an archive
     * older builds restore. A model that cannot be read refuses the backup rather than leaving a word the
     * settings select out of it, which a restore could never put back.
     */
    internal fun importedWakeWords(): Pair<List<io.panelassistant.android.assist.wakeword.WakeWordCatalog.ImportedFiles>, String?> {
        val imported = try {
            wakeWords?.exportImported().orEmpty()
        } catch (unreadable: java.io.IOException) {
            throw CompanionBackupUnavailable(unreadable.message ?: "An imported wake word could not be read")
        }
        val text = io.panelassistant.android.backup.WakeWordBackup.encode(imported)
        if (text != null && text.length.toLong() > io.panelassistant.android.backup.WakeWordBackup.MAX_ENTRY_BYTES) {
            throw CompanionBackupUnavailable(
                "Imported wake words exceed the backup's " +
                    "${io.panelassistant.android.backup.WakeWordBackup.MAX_ENTRY_BYTES / (1024 * 1024)} MiB limit",
            )
        }
        return imported to text
    }

    /** The bounded text entries of a capture, in archive order, each with its byte limit. */
    private fun textEntries(capture: Capture, wakeWordText: String?): List<Triple<String, String, Long>> = buildList {
        add(Triple(ENTITY_FILTER_BACKUP_ENTRY, capture.entity.filterIds, MAX_ENTITY_BACKUP_TEXT_BYTES))
        add(Triple(ENTITY_OVERRIDES_BACKUP_ENTRY, capture.entity.overrides, MAX_ENTITY_BACKUP_TEXT_BYTES))
        if (capture.entity.servedAuthority.isNotEmpty()) {
            add(Triple(ENTITY_SERVED_WANTED_BACKUP_ENTRY, capture.entity.servedWantedIds, MAX_ENTITY_BACKUP_TEXT_BYTES))
        }
        capture.profileJson?.let { add(Triple(PROFILE_BACKUP_ENTRY, it, MAX_PROFILE_BACKUP_ENTRY_BYTES)) }
        capture.stateRows.takeIf { it.isNotEmpty() }?.let { rows ->
            add(Triple(STATE_BACKUP_ENTRY, ConfigVault.encode(ConfigVault.Export(rows, emptyMap())), MAX_STATE_BACKUP_BYTES))
        }
        wakeWordText?.let {
            add(Triple(io.panelassistant.android.backup.WakeWordBackup.ENTRY, it, io.panelassistant.android.backup.WakeWordBackup.MAX_ENTRY_BYTES))
        }
    }

    /** Keep the v2 manifest small: large profile and owner-scoped entity strings are bounded ZIP entries. */
    private fun backupArchiveParts(companion: CapturedCompanion?): BackupArchiveParts {
        val capture = capture()
        val (importedWakeWords, wakeWordText) = importedWakeWords()
        return withStagedFiles { staged ->
            val owned = ArrayList<File>(3)
            val sources = textEntries(capture, wakeWordText).map { (name, text, maxBytes) ->
                // The storage sweeper recognises these prefixes as abandoned backup staging.
                val prefix = STAGING_PREFIXES[name] ?: "wake-word-backup-"
                val file = staged.stage(File.createTempFile(prefix, ".payload", cacheDir)).also(owned::add)
                file.writer(Charsets.UTF_8).use { it.write(text) }
                if (file.length() > maxBytes) throw ByteLimitExceeded(maxBytes)
                PanelBackup.ArchiveSource(name, file)
            }.toMutableList()
            val sizes = sources.associate { it.entry to it.file.length() }
            sources += companion?.files.orEmpty().mapIndexed { index, file ->
                PanelBackup.ArchiveSource("companion/$index", file.file)
            }
            val parts = BackupArchiveParts(
                manifest = backupManifest(capture, sizes, importedWakeWords.size, companion),
                sources = sources,
                ownedFiles = owned,
                stateUnavailable = capture.stateFailure != null,
            )
            staged.commit()
            parts
        }
    }

    /**
     * Panel Assistant's backup (plaintext, no Companion) held in memory, every bound already checked, ready to
     * be written straight into its upload: no staging file and no free-space reservation, since nothing
     * touches the panel's storage. [fingerprint] describes exactly this archive's content.
     */
    internal class Streamable(
        /** Null when a read the fingerprint needs failed; the archive still goes, marked as the staged one is. */
        val fingerprint: String?,
        val stateUnavailable: Boolean,
        /** Write the ZIP into its output, closing it once complete. */
        val writeTo: (java.io.OutputStream) -> Unit,
    ) : java.io.Closeable {
        override fun close() = Unit
    }

    internal fun streamable(): Streamable {
        val capture = capture()
        val (importedWakeWords, wakeWordText) = importedWakeWords()
        val entries = textEntries(capture, wakeWordText).map { (name, text, maxBytes) ->
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size > maxBytes) throw ByteLimitExceeded(maxBytes)
            name to bytes
        }
        val manifest = backupManifest(capture, entries.associate { it.first to it.second.size.toLong() }, importedWakeWords.size, null)
        if (manifest.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_MANIFEST_BYTES) throw ByteLimitExceeded(MAX_BACKUP_MANIFEST_BYTES)
        val fingerprint = runCatching { BackupFingerprint.of(capture, importedWakeWords) }.getOrNull()
        return Streamable(fingerprint, capture.stateFailure != null) { output ->
            PanelBackup.writeArchiveBytes(output, manifest, entries, MAX_BACKUP_MANIFEST_BYTES)
        }
    }

    /**
     * The fingerprint of what a backup taken now would hold, or null when it cannot be known exactly (a
     * read or validation failed). [memo] spares the imported wake-word models and the hash when nothing else changed.
     */
    internal fun fingerprint(memo: BackupFingerprint.Memo): String? = runCatching {
        val capture = capture(withLiveValues = false)
        memo.fingerprint(capture) { importedWakeWords().first }
    }.onFailure { Log.w(TAG, "backup fingerprint unavailable", it) }.getOrNull()

    /** Build bounded metadata only. A requested Companion capture is all-or-error. */
    private fun backupManifest(
        capture: Capture,
        entrySizes: Map<String, Long>,
        wakeWordCount: Int,
        companion: CapturedCompanion?,
    ): String {
        val cfg = capture.settings.entries.joinToString(",") { (key, value) -> "${Json.str(key)}:${Json.str(value)}" }
        val exposures = capture.exposures
            .entries.joinToString(",") { (key, value) ->
                "${Json.str(key)}:${Json.str(value)}"
            }
        val sb = StringBuilder("{\"kind\":\"ha-paneld-backup\",\"schema\":${SettingsRegistry.SCHEMA}")
        sb.append(",\"panel_id\":${Json.str(config.panelId)},\"created\":${Json.str(System.currentTimeMillis().toString())}")
        // Record the installed app that wrote the archive, even if the owner later changes the panel name.
        sb.append(
            BackupIdentity.manifestFragment(
                panelAssistantDiscoveryId(config.deviceUid),
                appContext.packageName,
            ),
        )
        capture.ownerProfile?.let { (id, revision) ->
            sb.append(",\"owner_profile\":{\"id\":").append(Json.str(id))
                .append(",\"revision\":").append(Json.str(revision)).append('}')
        }
        sb.append(capture.ignoredFragment)
        sb.append(",\"config\":{").append(listOf(cfg, exposures).filter { it.isNotEmpty() }.joinToString(",")).append("}")
        capture.managedSignIn?.let { signIn ->
            sb.append(",\"ha_sign_in\":{\"managed_refresh_hash\":").append(Json.str(signIn.refreshHash))
            signIn.instanceId?.let { sb.append(",\"instance_id\":").append(Json.str(it)) }
            signIn.userId?.let { sb.append(",\"user_id\":").append(Json.str(it)) }
            sb.append('}')
        }
        sb.append(",\"entity_state\":").append(
            entityBackupArchiveJson(
                capture.entity,
                entrySizes.getValue(ENTITY_FILTER_BACKUP_ENTRY),
                entrySizes.getValue(ENTITY_OVERRIDES_BACKUP_ENTRY),
                entrySizes[ENTITY_SERVED_WANTED_BACKUP_ENTRY],
            ),
        )
        entrySizes[PROFILE_BACKUP_ENTRY]?.let { profileBytes ->
            sb.append(",\"profiles\":{\"entry\":").append(Json.str(PROFILE_BACKUP_ENTRY))
                .append(",\"size\":").append(profileBytes).append('}')
        }
        StateArchiveSection.manifestFragment(
            STATE_BACKUP_ENTRY,
            entrySizes[STATE_BACKUP_ENTRY],
            capture.stateRows.size,
            capture.stateFailure != null,
        )?.let { sb.append(",\"state\":").append(it) }
        sb.append(ProximityCalibrationBackup.manifestFragment(capture.calibrations))
        entrySizes[io.panelassistant.android.backup.WakeWordBackup.ENTRY]?.let { size ->
            sb.append(",\"wake_words\":")
                .append(io.panelassistant.android.backup.WakeWordBackup.manifestFragment(size, wakeWordCount))
        }
        if (companion != null) {
            val files = companion.files.mapIndexed { index, file ->
                "{\"rel\":${Json.str(file.relativePath)},\"entry\":${Json.str("companion/$index")},\"size\":${file.file.length()}}"
            }.joinToString(",")
            sb.append(",\"companion\":{\"pkg\":${Json.str(companion.packageName)},\"files\":[")
                .append(files).append("]}")
        }
        return sb.append("}").toString()
    }
}

private const val TAG = "ha-paneld/http"

private val STAGING_PREFIXES = mapOf(
    ENTITY_FILTER_BACKUP_ENTRY to "entity-filter-backup-",
    ENTITY_OVERRIDES_BACKUP_ENTRY to "entity-overrides-backup-",
    ENTITY_SERVED_WANTED_BACKUP_ENTRY to "entity-served-backup-",
    PROFILE_BACKUP_ENTRY to "profile-backup-",
    STATE_BACKUP_ENTRY to "app-state-backup-",
)
