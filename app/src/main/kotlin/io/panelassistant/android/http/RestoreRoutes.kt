package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.canonicalHaTrustOrigin
import io.panelassistant.android.planOwnerChoices
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.haUrl
import io.panelassistant.android.panelAssistantDiscoveryId
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.backup.CompanionRestore
import io.panelassistant.android.device.profile.ProfileAdmin
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.persistence.StateArchiveSection
import io.panelassistant.android.persistence.BackupIdentity
import io.panelassistant.android.persistence.ProximityCalibrationBackup
import io.panelassistant.android.persistence.StateBackupPolicy
import io.panelassistant.android.util.ByteLimitExceeded
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.Json
import io.panelassistant.android.util.isStorageFull
import io.panelassistant.android.util.nullIfInvalid
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * A restore body the route fetches itself, of exactly [size] bytes: [fetch] writes it into the route's staging file
 * once the restore holds admission and the size fits the storage left, and answers null when it arrived intact, else
 * the refusal. Panel Assistant's session restore fetches its archive this way, so a restore that is refused as busy
 * or for storage never downloads anything.
 */
internal class FetchedRestoreBody(
    val size: Long,
    val reclaimPreview: Boolean = false,
    val fetch: suspend (File) -> ControlPlaneAnswer?,
)

/** How every backup of versions up to 0.9.3 began: one JSON object instead of an archive. */
private const val OLD_JSON_BACKUP_START = """{"kind":"ha-paneld-backup""""

internal class RestoreRoutes(
    private val cacheDir: File,
    private val config: Config,
    private val reader: BackupArchiveReader,
    private val profileAdmin: ProfileAdmin?,
    private val ensureCompanionHelper: () -> Boolean,
    private val capabilities: () -> Capabilities,
    private val scope: CoroutineScope,
    private val executor: RestoreExecutor,
    private val wakeWords: io.panelassistant.android.assist.wakeword.WakeWordCatalog?,
    private val companionHelperReady: () -> Boolean = { false },
    private val configLiveValues: () -> Map<String, String> = { emptyMap() },
    private val pendingLiveSettings: () -> Map<String, String> = { emptyMap() },
) {

    /** Restore endpoint: decrypt + validate; ?dry_run=1 reports contents without writing. A real restore is
     *  DESTRUCTIVE (config rewrite + Companion force-stop/rewrite), run off-thread with InstallProgress. */
    suspend fun handle(call: OpCall, fetched: FetchedRestoreBody? = null) {
        // Over HTTP the passphrase rides a header so it never lands in a query log; a managed request carries
        // it as `args.passphrase` and the archive as its `args.blob` (protocol section 20.5).
        val pw = call.args?.optString("passphrase")?.takeIf(String::isNotEmpty)
            ?: call.request.headers["X-Backup-Passphrase"].orEmpty()
        val dryRun = call.request.queryParameters["dry_run"] == "1"
        // The managed reclaim preview holds its own single-reader slot. Its temporary files use the
        // normal restore writer names, so startup can dispose of them after a process death.
        val reclaimPreview = fetched?.reclaimPreview == true
        check(!reclaimPreview || dryRun)
        val progress = if (reclaimPreview) null else {
            InstallProgress.start(
                if (dryRun) "Restore preview" else "Restore",
                InstallPresentation(
                    "operation-working",
                    mapOf("owner" to if (dryRun) "restore-preview" else "restore"),
                ),
            ) ?: return call.respondText(
                """{"status":"busy"}""",
                ContentType.Application.Json,
                HttpStatusCode.Conflict,
            )
        }
        var transferredToJob = false
        var requestAccepted = false
        val restoreFiles = ArrayList<File>(4)
        var retainedCompanionPlan: CompanionRestore.Plan? = null
        try {
            val receivedFile = File.createTempFile("panel-restore-", ".upload", cacheDir).also(restoreFiles::add)
            val declaredBytes = fetched?.size ?: call.request.headers["Content-Length"]?.toLongOrNull()
            // Ahead of the storage check: freeing storage cannot make a file over the fixed limit fit.
            if (declaredBytes != null && declaredBytes > MAX_RESTORE_BYTES) {
                return call.respondText(
                    """{"ok":false,"error":"bundle-too-large"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.PayloadTooLarge,
                )
            }
            val stagingLimit = restoreBodyStagingLimit(cacheDir.usableSpace, sizeDeclared = declaredBytes != null)
            if (stagingLimit <= 0L || (declaredBytes != null && declaredBytes > stagingLimit)) {
                return refuseForStorage(call)
            }
            // A body the caller fetches itself arrives only now, once this restore holds admission and its size
            // fits the storage left.
            if (fetched != null) fetched.fetch(receivedFile)?.let { refusal ->
                return call.respondText(refusal.body, ContentType.Application.Json, refusal.status)
            } else try {
                withContext(Dispatchers.IO) {
                    call.receiveStream().use { input ->
                        reader.openStaging(receivedFile).use { output ->
                            DeadlineBoundedBody.copy(
                                input,
                                output,
                                stagingLimit,
                                RESTORE_BODY_RECEIPT_DEADLINE_MS,
                            )
                        }
                    }
                }
            } catch (_: ByteLimitExceeded) {
                if (stagingLimit < MAX_RESTORE_BYTES) return refuseForStorage(call)
                return call.respondText(
                    """{"ok":false,"error":"bundle-too-large"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.PayloadTooLarge,
                )
            } catch (_: BodyReceiptTimeout) {
                return call.respondText(
                    """{"ok":false,"error":"bundle-timeout"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.RequestTimeout,
                )
            }
            if (receivedFile.length() <= 0L) return refuseNotABackup(call)
            // GCM decryption writes to a private temporary file and the tag must authenticate fully before
            // any JSON is parsed or a restore plan can be applied.
            val plainFile = if (PanelBackup.isSealed(receivedFile)) {
                if (pw.isEmpty()) return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"this bundle is encrypted — enter its passphrase"}""",
                        InstallPresentation("restore-passphrase-required"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
                val decrypted = File.createTempFile("panel-restore-", ".plain", cacheDir).also(restoreFiles::add)
                val opened = try {
                    withContext(Dispatchers.IO) {
                        receivedFile.inputStream().use { input ->
                            reader.openStaging(decrypted).use { output ->
                                PanelBackup.open(input, output, pw, MAX_RESTORE_BYTES)
                            }
                        }
                    }
                } catch (_: ByteLimitExceeded) {
                    return call.respondText(
                        """{"ok":false,"error":"bundle-too-large"}""",
                        ContentType.Application.Json,
                        HttpStatusCode.PayloadTooLarge,
                    )
                }
                if (!opened) return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"wrong passphrase or corrupt bundle"}""",
                        InstallPresentation("restore-passphrase-or-bundle-invalid"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
                decrypted
            } else receivedFile
            val archiveManifest = PanelBackup.readManifest(plainFile, MAX_BACKUP_MANIFEST_BYTES)
            if (archiveManifest == null) {
                val oldJson = plainFile.inputStream().buffered().use { input ->
                    OLD_JSON_BACKUP_START.all { input.read() == it.code }
                }
                return if (oldJson) refuseConfig(call, listOf(SettingsRegistry.BEFORE_VERSION_1_REFUSAL)) else refuseNotABackup(call)
            }
            val obj = runCatching { org.json.JSONObject(archiveManifest) }.getOrNull()
            if (obj == null || obj.optString("kind") != "ha-paneld-backup") return refuseNotABackup(call)
            val cfgObj = obj.optJSONObject("config")
                ?: return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"backup contains no config object"}""",
                        InstallPresentation("restore-config-missing"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            val backupSchema = obj.optInt("schema", -1)
            if (backupSchema < 1) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"backup contains no valid schema"}""",
                    InstallPresentation("restore-schema-missing"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            val plannedConfig = planRestoreConfig(
                cfgObj, backupSchema, { config.zigbeeRouterConfigured },
            ).let { plan ->
                SettingsRegistry.automaticBrightnessBoundsError(
                    plan.values, config.autoBrightnessMinimumPercent, config.autoBrightnessMaximumPercent,
                )?.let { plan.copy(errors = plan.errors + it) } ?: plan
            }
            if (plannedConfig.errors.isNotEmpty()) return refuseConfig(call, plannedConfig.errors)
            val entityObj = obj.optJSONObject("entity_state")
            if (obj.has("entity_state") && entityObj == null) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid entity_state object"}""",
                    InstallPresentation("restore-entity-object-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            val profilesObj = obj.optJSONObject("profiles")
            if (obj.has("profiles") && profilesObj == null) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid profiles object"}""",
                    InstallPresentation("restore-profiles-object-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            val comp = obj.optJSONObject("companion")
            if (obj.has("companion") && comp == null) {
                return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"Invalid Companion restore section"}""",
                        InstallPresentation("restore-companion-section-invalid"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            }
            val stateObj = obj.optJSONObject("state")
            if (obj.has("state") && stateObj == null) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid state object"}""",
                    InstallPresentation("restore-state-object-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            // Resolve the section before anything reads it. A `state` object that declares neither a
            // payload nor a capture failure cannot be resolved to "nothing to restore" — that silence is
            // the defect this marker exists to remove.
            val stateDisposition = StateArchiveSection.restoreStateDisposition(stateObj)
                ?: return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"invalid state object"}""",
                        InstallPresentation("restore-state-object-invalid"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            val stateUnavailable = stateDisposition == StateArchiveSection.Disposition.INCOMPLETE
            val wakeWordsObj = obj.optJSONObject("wake_words")
            if (obj.has("wake_words") && wakeWordsObj == null) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid wake_words object"}""",
                    InstallPresentation("restore-archive-metadata-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            val archiveEntries = runCatching {
                declaredArchiveEntries(entityObj, profilesObj, comp, stateObj, wakeWordsObj)
            }.getOrNull() ?: return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid backup archive metadata"}""",
                    InstallPresentation("restore-archive-metadata-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            if (!PanelBackup.extractArchive(plainFile, emptyList(), archiveEntries)) {
                return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"backup archive contains missing or unexpected files"}""",
                        InstallPresentation("restore-archive-entries-invalid"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            }
            val entityState = entityObj?.let {
                nullIfInvalid { reader.planEntityArchive(it, plainFile, archiveEntries) }
            }
            if (entityObj != null && entityState == null) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid owner-scoped entity state"}""",
                    InstallPresentation("restore-entity-state-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.UnprocessableEntity,
            )
            if (entityState == null && (
                    plannedConfig.values["dashboard_entity_overrides"].orEmpty().isNotBlank() ||
                        plannedConfig.values["dashboard_entity_learning_applied"] == "true"
                    )
            ) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"entity state is missing its owner namespace"}""",
                    InstallPresentation("restore-entity-owner-missing"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.UnprocessableEntity,
            )
            val samePanel = BackupIdentity.sameRestoreDevice(obj, panelAssistantDiscoveryId(config.deviceUid))
            val archivedCalibrations = ProximityCalibrationBackup.restorable(obj, samePanel = true)
            val restorableCalibrations = archivedCalibrations.takeIf { samePanel }.orEmpty()
            var archivedState = emptyList<ConfigVault.StateRow>()
            val restorableState = if (stateDisposition == StateArchiveSection.Disposition.RESTORABLE) {
                nullIfInvalid {
                    val ref = archiveTextRef(
                        stateObj,
                        "entry",
                        "size",
                        STATE_BACKUP_ENTRY,
                        MAX_STATE_BACKUP_BYTES,
                        allowEmpty = false,
                    )
                    val decoded = ConfigVault.decode(
                        reader.readArchiveText(plainFile, ref, archiveEntries, "app-state-restore-"),
                    ) ?: throw IllegalArgumentException("corrupt app_state payload")
                    archivedState = decoded.rows
                    StateBackupPolicy.restorableRows(decoded.rows, samePanel)
                } ?: return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"invalid app_state payload"}""",
                        InstallPresentation("restore-app-state-invalid"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.UnprocessableEntity,
                )
            } else emptyList()
            val managedSignIn = try {
                archivedManagedSignIn(obj, plannedConfig.values, archivedState)
            } catch (_: IllegalArgumentException) {
                return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"invalid backup config","errors":["invalid HA sign-in metadata"]}""",
                        InstallPresentation("restore-config-invalid"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.UnprocessableEntity,
                )
            }
            val configPlan = if (managedSignIn != null && !samePanel) {
                plannedConfig.withoutArchivedManagedSignIn()
            } else {
                plannedConfig.copy(managedSignIn = managedSignIn)
            }
            val ownerProfile = obj.optJSONObject("owner_profile")
            val profileMatches = config.profile?.let { profile ->
                ownerProfile?.optString("id") == profile.id && ownerProfile?.optString("revision") == profile.revision
            } == true
            val ownerChoices = runCatching { config.planOwnerChoices(archivedState, samePanel, profileMatches) }
                .getOrNull() ?: return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"invalid owner choices"}""",
                        InstallPresentation("restore-app-state-invalid"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.UnprocessableEntity,
                )
            val archivedIssues = runCatching {
                io.panelassistant.android.persistence.DashboardIssueBackup.decode(obj)
            }.getOrNull() ?: return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid dashboard ignored findings"}""",
                    InstallPresentation("restore-state-object-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.UnprocessableEntity,
            )
            val restorableIssues = io.panelassistant.android.persistence.DashboardIssueBackup.admitted(archivedIssues, entityState)
            val otherPanelStateSkipped = archivedCalibrations.size - restorableCalibrations.size +
                ownerChoices.skipped.count { !samePanel && it != "allow_apk_upload" } +
                (StateBackupPolicy.restorableRows(archivedState, true).size -
                    StateBackupPolicy.restorableRows(archivedState, samePanel).size)
            val stateSkipped = ownerChoices.skipped.count {
                if (it == "allow_apk_upload") !config.apkUploadAllowed else samePanel
            } + (archivedIssues.size - restorableIssues.size)
            val profilePayload = profilesObj?.let { reader.readProfileArchive(it, plainFile, archiveEntries) }?.let { decoded ->
                val payload = decoded.payload
                if (samePanel || payload == null || profileAdmin == null) decoded
                else decoded.copy(payload = profileAdmin.backupFromAnotherPanel(payload))
            }
            if (profilesObj != null && profilePayload == null) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid profile archive entry"}""",
                    InstallPresentation("restore-profile-archive-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            if (profilePayload != null && profilePayload.payload == null) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"invalid profile catalog","errors":${jarr(profilePayload.issues.map(::profileIssueText))}}""",
                    InstallPresentation("restore-profile-catalog-invalid"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.UnprocessableEntity,
            )
            if (profilePayload?.payload != null && profileAdmin == null) return call.respondText(
                """{"ok":false,"error":"profile catalog restore is unavailable"}""",
                ContentType.Application.Json,
                HttpStatusCode.ServiceUnavailable,
            )
            val profilePlan = profilePayload?.payload?.let { requireNotNull(profileAdmin).planBackupRestore(it) }
            if (profilePlan != null && !profilePlan.valid) return call.respondText(
                withInstallPresentation(
                    """{"ok":false,"error":"profile catalog is not restorable","errors":${jarr(profilePlan.issues.map(::profileIssueText))}}""",
                    InstallPresentation("restore-profile-catalog-not-restorable"),
                ),
                ContentType.Application.Json,
                HttpStatusCode.UnprocessableEntity,
            )
            val plannedCompanion = comp?.let { reader.planCompanionArchive(it, plainFile, archiveEntries) }
            if (plannedCompanion is CompanionRestore.PlanResult.Invalid) {
                return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":${Json.str(plannedCompanion.reason)}}""",
                        plannedCompanion.presentation,
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            }
            val companionPlan = (plannedCompanion as? CompanionRestore.PlanResult.Valid)?.plan
            retainedCompanionPlan = companionPlan
            val compFiles = companionPlan?.files?.size ?: 0
            // Decoded here so a malformed section refuses the whole restore before anything is written;
            // whether the engine accepts each model is only known when it is imported, in the job below.
            val restoreWakeWords = wakeWordsObj?.let { section ->
                nullIfInvalid {
                    withContext(Dispatchers.IO) {
                        io.panelassistant.android.backup.WakeWordBackup.read(plainFile, section, archiveEntries, cacheDir, reader.openStaging)
                    }
                } ?: return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"invalid wake word archive entry"}""",
                        InstallPresentation("restore-archive-entries-invalid"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest,
                )
            }.orEmpty()
            val wakeWordCatalog = wakeWords
            if (restoreWakeWords.isNotEmpty() && wakeWordCatalog == null) return call.respondText(
                """{"ok":false,"error":"wake word restore is unavailable"}""",
                ContentType.Application.Json,
                HttpStatusCode.ServiceUnavailable,
            )
            if (companionPlan != null && !withContext(Dispatchers.IO) {
                    companionHelperReady() || capabilities().networkAdb
                }
            ) {
                return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"Companion restore needs the current Panel Assistant helper"}""",
                        InstallPresentation("restore-companion-helper-required"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
            }
            val archivedHaUrl = plannedConfig.values["ha_url"]
            val origin = call.origin
            if (dryRun) {
                val previewCapabilities = capabilities()
                val live = configLiveValues()
                val pending = pendingLiveSettings()
                val preview = config.synchronizedTransaction {
                    configPlan.withAvailableLiveSettings(
                        previewCapabilities,
                        config.adbKeepOff,
                        differsFromCurrent = { spec, desired ->
                            withheldChoiceDiffersFromPanel(spec, desired, config, live, pending)
                        },
                    ) {
                        config.effectiveDefault(it, previewCapabilities)
                    }
                        .admitManagedSignIn(config)
                        .admitCertificate(origin, archivedHaUrl)
                }
                requestAccepted = true
                return call.respondText(
                    """{"ok":true,"dry_run":true,"panel_id":${Json.str(obj.optString("panel_id"))},""" +
                        """"config_keys":${preview.values.size},"config_warnings":${jarr(preview.warnings)},"config_skipped":${jarr(preview.skipped)},"profile_revisions":${profilePlan?.toImport?.size ?: 0},"profile_restart_required":${profilePlan?.restartRequired ?: false},"companion_pkg":${Json.str(companionPlan?.packageName ?: "")},"companion_files":$compFiles,"wake_words":${restoreWakeWords.size},"state_unavailable":$stateUnavailable}""",
                    ContentType.Application.Json,
                )
            }
            // The caller's grant, checked once more after validation and before the first durable step: preparing
            // the Companion helper can stage it or resume a takeover.
            if (!call.origin.admitsExecution()) return call.refuseRestOptOut()
            if (companionPlan != null && !withContext(Dispatchers.IO) { ensureCompanionHelper() }) {
                return call.respondText(
                    withInstallPresentation(
                        """{"ok":false,"error":"Companion restore needs the current Panel Assistant helper"}""",
                        InstallPresentation("restore-companion-helper-required"),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
            }
            val applyTicket = requireNotNull(progress)
            val job = scope.launch {
                executor.execute(
                    configPlan, entityState, profilePayload, profilePlan, companionPlan,
                    restorableState, stateUnavailable,
                    restoreWakeWords, wakeWordCatalog,
                    applyTicket,
                    restorableCalibrations = restorableCalibrations,
                    ownerChoices = ownerChoices,
                    restorableIssues = restorableIssues,
                    stateSkipped = stateSkipped,
                    otherPanelStateSkipped = otherPanelStateSkipped,
                    finalizeConfig = { it.admitCertificate(origin, archivedHaUrl) },
                )
            }
            job.invokeOnCompletion {
                retainedCompanionPlan?.close()
                restoreFiles.forEach(File::delete)
            }
            transferredToJob = true
            requestAccepted = true
            InstallProgress.finishOnFailure(applyTicket, job)
            call.respondText("""{"status":"started"}""", ContentType.Application.Json)
        } catch (error: Exception) {
            // Only the job applies what was staged above, so a disk that fills here changed none of the settings.
            if (transferredToJob || !error.isStorageFull()) throw error
            refuseForStorage(call)
        } finally {
            if (!transferredToJob) {
                // Rejected before any restore ran, for example due to an invalid bundle or missing helper.
                retainedCompanionPlan?.close()
                restoreFiles.forEach(File::delete)
                val result = if (requestAccepted) {
                    InstallProgress.OperationResult(InstallProgress.Outcome.SUCCEEDED)
                } else {
                    InstallProgress.OperationResult(InstallProgress.Outcome.FAILED)
                }
                if (progress != null) InstallProgress.finish(
                    progress,
                    if (requestAccepted) "Restore preview complete" else "Restore request rejected",
                    result,
                    InstallPresentation(
                        if (requestAccepted) "restore-preview-complete" else "restore-request-rejected",
                    ),
                )
            }
        }
    }

    private suspend fun refuseNotABackup(call: OpCall) = call.respondText(
        withInstallPresentation(
            """{"ok":false,"error":"not a Panel Assistant backup"}""",
            InstallPresentation("restore-not-panel-backup"),
        ),
        ContentType.Application.Json,
        HttpStatusCode.BadRequest,
    )

    private suspend fun refuseConfig(call: OpCall, errors: List<String>) = call.respondText(
        withInstallPresentation(
            """{"ok":false,"error":"invalid backup config","errors":${jarr(errors)}}""",
            InstallPresentation("restore-config-invalid"),
        ),
        ContentType.Application.Json,
        HttpStatusCode.UnprocessableEntity,
    )

    private suspend fun refuseForStorage(call: OpCall) = call.respondText(
        """{"ok":false,"error":"insufficient-storage"}""",
        ContentType.Application.Json,
        HttpStatusCode.InsufficientStorage,
    )

    private fun profileIssueText(issue: io.panelassistant.android.device.profile.ProfileIssue): String =
        "${issue.path}: ${issue.message}"

    private fun jarr(items: List<String>): String =
        "[" + items.joinToString(",") { Json.str(it) } + "]"

    /** Add the optional v3 overlay after the legacy object without rewriting its existing fields. */
    private fun withInstallPresentation(
        legacyJson: String,
        presentation: InstallPresentation?,
    ): String {
        if (presentation == null) return legacyJson
        require(legacyJson.endsWith('}'))
        return legacyJson.dropLast(1) + ",\"presentation\":" + presentation.json() + "}"
    }

    /** Check the archive's certificate only once we know which HA address and sign-in will survive. */
    private fun RestoreConfigPlan.admitCertificate(origin: CommandOrigin, archivedHaUrl: String?): RestoreConfigPlan {
        val current = HaTrustedCertificatesAdmission.Current.of(config)
        val key = HaTrustedCertificatesAdmission.KEY
        val skippedAddress = archivedHaUrl != null && "ha_url" !in values &&
            canonicalHaTrustOrigin(archivedHaUrl) != canonicalHaTrustOrigin(current.haUrl)
        val requested = values[key]
        val refusal = if (skippedAddress && requested != null) {
            "not restored, because the backup's Home Assistant address was not restored"
                .takeIf { requested.trim() != current.certificates.trim() }
        } else {
            HaTrustedCertificatesAdmission.refusal(origin, values, current)
        }
        val plan = when {
            refusal != null -> copy(values = values - key, warnings = warnings + settingLine(key, refusal), skipped = skipped + key)
            skippedAddress -> copy(values = values - key)
            else -> this
        }
        return plan.copy(values = HaTrustedCertificatesAdmission.withOriginChange(plan.values, current))
    }
}
