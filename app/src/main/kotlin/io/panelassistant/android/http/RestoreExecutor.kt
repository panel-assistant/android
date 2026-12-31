package io.panelassistant.android.http

import android.content.Context
import android.util.Log
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityBackupState
import io.panelassistant.android.HA_SIGN_IN_KEYS
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.LOCAL_ENTITY_FILTER_WRITE_KEYS
import io.panelassistant.android.OwnerChoicesPlan
import io.panelassistant.android.applyOwnerChoices
import io.panelassistant.android.backup.CompanionRestore
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.device.profile.ProfileAdmin
import io.panelassistant.android.device.profile.ProfileBackupRestoreOutcome
import io.panelassistant.android.device.profile.ProfileBackupRestorePlan
import io.panelassistant.android.device.profile.ProfileBackupRestoreResult
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.persistence.CatalogProximityCalibrationCustody
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.persistence.ProximityCalibrationCustody
import io.panelassistant.android.persistence.ProximityCalibrationRestore
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.InstallProgress

internal fun interface RestoreConfigCommit {
    suspend fun apply(
        accepted: Map<String, String>,
        entityState: DashboardEntityBackupState?,
        expectedRevision: String,
        existingOperationTicket: InstallProgress.Ticket,
        onDurableRevision: (String, ApplyAcceptedResult.Applied, HaAuthOwner) -> Unit,
        afterCommitBeforeRenderer: (RendererConfigEffects, String) -> Unit,
        afterApply: () -> Unit,
        expectedHaAuthOwner: HaAuthOwner,
    ): ApplyAcceptedResult.Applied
}

internal class RestoreExecutor(
    private val appContext: android.content.Context,
    private val config: Config,
    private val currentValues: () -> Map<String, String>,
    private val capabilities: () -> Capabilities,
    private val revisionValues: (Map<String, String>, DashboardEntityBackupState) -> Map<String, String>,
    private val commitConfig: RestoreConfigCommit,
    private val rollbackConfig: suspend (Map<String, String>, DashboardEntityBackupState, String, InstallProgress.Ticket, HaAuthOwner) -> Boolean,
    private val restoreCompanion: (CompanionRestore.Plan) -> CompanionApplyResult,
    private val reconcileAfterCompanionRestore: (RendererConfigEffects?) -> Unit,
    private val profileAdmin: ProfileAdmin?,
    private val onProfileRestart: () -> Boolean,
    private val onProfileRestartAbort: (String) -> Boolean,
    private val onDurableStateRestored: () -> Unit,
    private val onWakeWordsChanged: () -> Unit,
    private val calibrations: ProximityCalibrationCustody = CatalogProximityCalibrationCustody(appContext),
    private val dashboardIssues: io.panelassistant.android.persistence.DashboardIssueCustody =
        io.panelassistant.android.persistence.CatalogDashboardIssueCustody(appContext),
    private val applyState: (List<ConfigVault.StateRow>) -> Int = { AppState.applyRestoredRows(appContext, it) },
    private val journal: RestoreJournal = RestoreJournal { appContext.filesDir },
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val pendingValues: () -> Map<String, String> = { emptyMap() },
) {
    suspend fun execute(
        configPlan: RestoreConfigPlan,
        entityState: DashboardEntityBackupState?,
        profilePayload: io.panelassistant.android.device.profile.ProfileBackupDecodeResult?,
        profilePlan: ProfileBackupRestorePlan?,
        companionPlan: CompanionRestore.Plan?,
        restorableState: List<ConfigVault.StateRow>,
        stateUnavailable: Boolean,
        restoreWakeWords: List<io.panelassistant.android.assist.wakeword.WakeWordCatalog.ImportedFiles>,
        wakeWordCatalog: io.panelassistant.android.assist.wakeword.WakeWordCatalog?,
        progress: InstallProgress.Ticket,
        restorableCalibrations: List<EntityCatalogStore.ProximityModelRow> = emptyList(),
        ownerChoices: OwnerChoicesPlan = OwnerChoicesPlan(emptyMap()),
        restorableIssues: List<io.panelassistant.android.persistence.DashboardIgnoredIssue> = emptyList(),
        stateSkipped: Int = 0,
        otherPanelStateSkipped: Int = 0,
        finalizeConfig: (RestoreConfigPlan) -> RestoreConfigPlan = { it },
    ) {
        val (before, pending, initialRoute) = config.synchronizedTransaction {
            Triple(currentValues(), pendingValues(), HaConnectionRoutes.current(config))
        }
        val beforeEntityState = config.dashboardEntityBackupState()
        val beforeRevisionHash = io.panelassistant.android.config.ConfigHash.of(
            revisionValues(before, beforeEntityState),
        )
        // Recheck live capabilities and the owner's current choice at execution.
        val executionCapabilities = capabilities()
        val admittedPlan = config.synchronizedTransaction {
            configPlan.withAvailableLiveSettings(
                executionCapabilities,
                before["adb_keep_off"] == "true",
                differsFromCurrent = { spec, desired ->
                    withheldChoiceDiffersFromPanel(spec, desired, config, before, pending)
                },
            ) {
                config.effectiveDefault(it, executionCapabilities)
            }
                .admitSignIn(config, nowEpochSec())
                .let(finalizeConfig)
        }
        // The archive records a server and dashboard, but cannot bind its entity selection
        // to the sign-in retained or restored here. Keep the live selection under live custody.
        val keepLiveEntityState = BuildConfig.ENTITY_FILTER_CENTRAL_ONLY && entityState != null
        val acceptedValues = if (keepLiveEntityState) admittedPlan.values - LOCAL_ENTITY_FILTER_WRITE_KEYS
            else admittedPlan.values
        // Roll back sign-in only if this restore wrote it. In particular, a settings-only
        // restore must leave a managed sign-in and its live token cache alone.
        val authKeys = HA_SIGN_IN_KEYS + "ha_url"
        val untouchedAuth = if (acceptedValues.keys.none(authKeys::contains)) authKeys else emptySet()
        // Restore never owns these choices, including when rolling back its other writes.
        val rollbackValues = before - unapplicableLiveSettings(before, executionCapabilities).toSet() - untouchedAuth - SettingsRegistry.ownerOnlyKeys
        var appliedAuthOwner: HaAuthOwner? = null
        var configCommitted = false
        var configReceipt = ApplyAcceptedResult.Applied(emptyList(), emptyList())
        fun configDetail() = buildList {
            if (configReceipt.pendingKeys.isNotEmpty()) {
                add("pending: " + configReceipt.pendingKeys.joinToString(", "))
            }
            addAll(admittedPlan.warnings)
        }.joinToString("; ")
        var restoredStateRows = 0
        var calibrationRestore = ProximityCalibrationRestore()
        val admittedStateCount = restorableState.size + ownerChoices.values.size + restorableIssues.size
        var ownerChoicesRestored = 0
        var issuesRestored = 0
        var stateRefreshFailed = false
        // A row the restore policy withheld was never admitted, so the restore is partial.
        val totalStateSkipped = stateSkipped + otherPanelStateSkipped
        val policySkipIsPartial = totalStateSkipped > 0
        fun stateComponent(): InstallProgress.ComponentResult? {
            // Existing calibration keys needed no write. Every other admitted row must land.
            val admitted = admittedStateCount + restorableCalibrations.size - calibrationRestore.existing
            if (admitted == 0 && totalStateSkipped == 0 && !stateUnavailable) return null
            val restored = restoredStateRows + ownerChoicesRestored + issuesRestored + calibrationRestore.inserted
            val failed = (admitted - restored).coerceAtLeast(0)
            return InstallProgress.ComponentResult(
                status = if (failed > 0 || stateRefreshFailed) InstallProgress.Outcome.PARTIAL
                    else if (totalStateSkipped > 0 || stateUnavailable) InstallProgress.Outcome.SKIPPED
                    else InstallProgress.Outcome.SUCCEEDED,
                items = restored,
                detail = "admitted=$admitted; skipped=$totalStateSkipped; failed=$failed" +
                    if (stateRefreshFailed) "; runtime reload failed" else "",
            )
        }
        var companionResult: CompanionApplyResult? = null
        var profileResult: ProfileBackupRestoreResult? = null
        var appliedRevisionHash: String? = null
        // Before the first durable write below: if the process ends part way, the next start reports it.
        val alreadyInterrupted = journal.begin()
        if (alreadyInterrupted == null) {
            InstallProgress.finish(
                progress,
                "Restore failed: could not save the recovery marker",
                InstallProgress.OperationResult(InstallProgress.Outcome.FAILED),
                InstallPresentation("restore-not-started"),
            )
            return
        }
        // Before the configuration, so a restored `voice_wake_words` selecting an imported id finds
        // its model when the listener rearms. Additive and never fatal: a model the engine refuses is
        // reported in the result, and a later configuration rollback leaves these imports in place,
        // exactly as a user's own import would stay.
        val wakeWordOutcome = if (restoreWakeWords.isEmpty()) null else runCatching {
            io.panelassistant.android.backup.WakeWordBackup.restore(requireNotNull(wakeWordCatalog), restoreWakeWords)
        }.getOrElse { failure ->
            io.panelassistant.android.backup.WakeWordBackup.Outcome(
                emptyList(),
                restoreWakeWords.map { it.id to (failure.message ?: "could not be saved") },
            )
        }
        if (wakeWordOutcome?.restored?.isNotEmpty() == true) runCatching { onWakeWordsChanged() }
        val wakeWordComponent = wakeWordOutcome?.let(::wakeWordRestoreComponent)
        // Also before the configuration, and taken up at once. A calibration this install already holds
        // under the same key is kept, so the archive's copy only fills a gap and writing it first can
        // replace nothing; a later rollback leaves it, as with the wake words above. After the commit it
        // could be lost: Android kills the app when an app-op changes, and on the bench X2i that landed
        // seven seconds into a restore, after the configuration and before this write. Never fatal.
        if (restorableCalibrations.isNotEmpty()) {
            calibrationRestore = runCatching { calibrations.restore(restorableCalibrations) }
                .getOrDefault(ProximityCalibrationRestore())
        }
        if (calibrationRestore.inserted > 0 && runCatching { onDurableStateRestored() }.isFailure) stateRefreshFailed = true
        val execution = runCatching {
            configReceipt = commitConfig.apply(
                acceptedValues,
                entityState.takeUnless { keepLiveEntityState },
                beforeRevisionHash,
                existingOperationTicket = progress,
                onDurableRevision = { appliedHash, receipt, authOwner ->
                    appliedAuthOwner = authOwner
                    configCommitted = true
                    appliedRevisionHash = appliedHash
                    configReceipt = receipt
                    journal.configSaved()
                },
                afterCommitBeforeRenderer = { effects, appliedHash ->
                    appliedRevisionHash = appliedHash
                    companionResult = companionPlan?.let(restoreCompanion)
                    if (companionResult?.ok == false) throw CompanionApplyFailed()
                    reconcileAfterCompanionRestore(effects)
                },
                afterApply = afterApply@{
                    // Post-commit, and before the profile early-return below so a backup without
                    // profiles still restores its state. Never fatal: the configuration the owner
                    // came for is already durable, so a failure here must not roll it back.
                    if (restorableState.isNotEmpty()) {
                        restoredStateRows = runCatching {
                            applyState(restorableState)
                        }.getOrDefault(0)
                    }
                    ownerChoicesRestored = runCatching { config.applyOwnerChoices(ownerChoices) }.getOrDefault(0)
                    issuesRestored = if (restorableIssues.isEmpty()) 0
                        else runCatching { dashboardIssues.restore(restorableIssues) }.getOrDefault(0)
                    if (restoredStateRows > 0 || ownerChoicesRestored > 0 || issuesRestored > 0) {
                        // Never fatal, exactly like the writes above: the restore is
                        // already durable, and a live re-read failing must not undo it.
                        if (runCatching { onDurableStateRestored() }.isFailure) stateRefreshFailed = true
                    }
                    val payload = profilePayload?.payload ?: return@afterApply
                    profileResult = requireNotNull(profileAdmin).restoreBackup(
                        payload,
                        requireNotNull(profilePlan).expectedCatalogRevision,
                    )
                    if (profileResult?.outcome != ProfileBackupRestoreOutcome.SUCCEEDED) {
                        throw ProfileApplyFailed()
                    }
                    if (profileResult?.restartRequired == true) {
                        rejectFailedProfileRestart(
                            restartAllowed = true,
                            requestRestart = onProfileRestart,
                            abortPendingRestart = onProfileRestartAbort,
                        )?.let { throw ProfileApplyFailed(it) }
                    }
                },
                expectedHaAuthOwner = initialRoute.owner,
            )
            RestoreOperationResult(
                // An archive that marked itself incomplete restored everything it held, and still
                // must not report the plain success of one that held the panel's state.
                message = when {
                    configReceipt.pendingKeys.isNotEmpty() ->
                        "Restore partially completed; live settings pending"
                    stateComponent()?.status == InstallProgress.Outcome.PARTIAL || policySkipIsPartial ->
                        "Restore partially completed; some panel state was not restored"
                    admittedPlan.skipped.isNotEmpty() -> "Restore partially completed; skipped settings: " +
                        admittedPlan.skipped.joinToString(", ") { requireNotNull(SettingsRegistry.spec(it)).label }
                    restoredStateRows > 0 ->
                        "Restore completed, including $restoredStateRows panel state values"
                    stateUnavailable -> "Restore completed; this backup carried no panel state"
                    else -> "Restore completed"
                } + wakeWordRestoreNote(wakeWordOutcome),
                structured = InstallProgress.OperationResult(
                    status = if (configReceipt.pendingKeys.isNotEmpty() || admittedPlan.skipped.isNotEmpty() || policySkipIsPartial ||
                        stateComponent()?.status == InstallProgress.Outcome.PARTIAL) InstallProgress.Outcome.PARTIAL
                        else restoreOverallStatus(wakeWordOutcome),
                    config = InstallProgress.ComponentResult(
                        if (admittedPlan.skipped.isEmpty() && configReceipt.pendingKeys.isEmpty()) InstallProgress.Outcome.SUCCEEDED
                        else InstallProgress.Outcome.PARTIAL,
                        configReceipt.appliedKeys.size,
                        detail = configDetail(),
                    ),
                    profiles = profileComponent(profileResult),
                    companion = companionResult?.component
                        ?: skippedComponent("not present"),
                    wakeWords = wakeWordComponent,
                    state = stateComponent(),
                ),
                presentation = when {
                    stateComponent()?.status == InstallProgress.Outcome.PARTIAL ||
                        restoreOverallStatus(wakeWordOutcome) != InstallProgress.Outcome.SUCCEEDED ->
                        InstallPresentation("restore-partial")
                    configReceipt.pendingKeys.isNotEmpty() -> InstallPresentation("restore-settings-pending")
                    admittedPlan.skipped.isNotEmpty() || policySkipIsPartial ->
                        InstallPresentation("restore-completed-with-skips")
                    restoredStateRows > 0 -> InstallPresentation(
                        "restore-completed-with-state",
                        mapOf("count" to restoredStateRows.toString()),
                    )
                    stateUnavailable -> InstallPresentation("restore-completed-state-unavailable")
                    else -> InstallPresentation("restore-completed")
                },
            )
        }
        val operation = execution.getOrElse { error ->
            Log.w(TAG, "restore failed", error)
            val profileRestartRejection = (error as? ProfileApplyFailed)?.restartRejection
            val rollback = if (configCommitted) {
                val expected = appliedRevisionHash
                val authOwner = appliedAuthOwner
                val restored = expected != null && authOwner != null && runCatching {
                    rollbackConfig(rollbackValues, beforeEntityState, expected, progress, authOwner)
                }
                    .getOrDefault(false)
                if (restored) InstallProgress.ComponentResult(InstallProgress.Outcome.ROLLED_BACK)
                else InstallProgress.ComponentResult(InstallProgress.Outcome.ROLLBACK_FAILED)
            } else null
            val partial = configReceipt.pendingKeys.isNotEmpty() || companionResult?.ok == true ||
                (wakeWordComponent?.items ?: 0) > 0 ||
                (stateComponent()?.items ?: 0) > 0 ||
                companionResult?.component?.status == InstallProgress.Outcome.PARTIAL ||
                profileResult?.outcome == ProfileBackupRestoreOutcome.SUCCEEDED ||
                profileResult?.outcome == ProfileBackupRestoreOutcome.PARTIAL ||
                rollback?.status == InstallProgress.Outcome.ROLLBACK_FAILED
            RestoreOperationResult(
                message = if (partial) "Restore partially completed" else "Restore failed",
                structured = InstallProgress.OperationResult(
                    status = if (partial) InstallProgress.Outcome.PARTIAL else InstallProgress.Outcome.FAILED,
                    config = when {
                        rollback?.status == InstallProgress.Outcome.ROLLED_BACK ->
                            InstallProgress.ComponentResult(InstallProgress.Outcome.ROLLED_BACK, configReceipt.appliedKeys.size, detail = configDetail())
                        rollback?.status == InstallProgress.Outcome.ROLLBACK_FAILED ->
                            InstallProgress.ComponentResult(InstallProgress.Outcome.ROLLBACK_FAILED, configReceipt.appliedKeys.size, detail = configDetail())
                        configCommitted -> InstallProgress.ComponentResult(InstallProgress.Outcome.PARTIAL, configReceipt.appliedKeys.size, detail = configDetail())
                        else -> InstallProgress.ComponentResult(InstallProgress.Outcome.FAILED, 0)
                    },
                    profiles = profileRestartRejection?.let {
                        profileRestartFailureComponent(it, profileResult?.imported?.size ?: 0)
                    } ?: profileComponent(profileResult, profilePlan != null),
                    companion = companionResult?.component
                        ?: if (companionPlan == null) skippedComponent("not present")
                        else InstallProgress.ComponentResult(InstallProgress.Outcome.FAILED, 0),
                    rollback = rollback,
                    wakeWords = wakeWordComponent,
                    state = stateComponent(),
                ),
                presentation = InstallPresentation(if (partial) "restore-partial" else "restore-failed"),
            )
        }
        // Policy skips can leave a partial result even after all admitted work completed.
        val completed = execution.isSuccess && configReceipt.pendingKeys.isEmpty() &&
            operation.structured.wakeWords?.status != InstallProgress.Outcome.PARTIAL &&
            operation.structured.state?.status != InstallProgress.Outcome.PARTIAL
        val expectedSkipOnly = completed &&
            admittedPlan.skipped.all { it in admittedPlan.keepAdbOffSkipped } &&
            stateSkipped == 0
        // A partial restore can activate managed REST policy before a later step fails. Keep
        // recovery reachable, including after rollback, while this ticket still excludes owner writes.
        // Expected skips (state rows belonging to another panel, or settings blocked by Keep ADB off)
        // leave rest_api as it is.
        val restApiRecovered = expectedSkipOnly ||
            runCatching { config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true") }
                .onFailure { Log.w(TAG, "restore REST recovery failed", it) }.getOrDefault(false)
        val finalOperation = if (restApiRecovered) operation else operation.copy(
            message = "REST API recovery could not be saved; " + operation.message,
            structured = operation.structured.copy(config = operation.structured.config?.let {
                it.copy(detail = listOf("REST API recovery could not be saved", it.detail)
                    .filter(String::isNotEmpty).joinToString("; "))
            }),
        )
        Log.i(TAG, "restore: ${finalOperation.message}")
        // Update custody while this restore still holds the lane. Failed or pending work on a
        // retry keeps the interruption reported alongside the retry's terminal result.
        val removed = restApiRecovered && (completed || !alreadyInterrupted) && journal.end()
        InstallProgress.finish(
            progress,
            finalOperation.message,
            finalOperation.structured,
            finalOperation.presentation,
            clearsInterruptedRestore = removed && completed,
        )
    }

    private data class RestoreOperationResult(
        val message: String,
        val structured: InstallProgress.OperationResult,
        val presentation: InstallPresentation,
    )

    private class CompanionApplyFailed : IllegalStateException("Companion restore failed")
    private class ProfileApplyFailed(
        val restartRejection: ProfileRestartRejection? = null,
    ) : IllegalStateException(restartRejection?.message ?: "Profile catalog restore failed")

    private fun skippedComponent(detail: String) = InstallProgress.ComponentResult(
        InstallProgress.Outcome.SKIPPED,
        detail = detail,
        presentation = InstallPresentation("component-not-present"),
    )

    private fun profileComponent(
        result: ProfileBackupRestoreResult?,
        present: Boolean = result != null,
    ): InstallProgress.ComponentResult = when {
        result == null && !present -> skippedComponent("not present")
        result == null -> InstallProgress.ComponentResult(InstallProgress.Outcome.FAILED, 0)
        else -> InstallProgress.ComponentResult(
            status = when (result.outcome) {
                ProfileBackupRestoreOutcome.SUCCEEDED -> InstallProgress.Outcome.SUCCEEDED
                ProfileBackupRestoreOutcome.PARTIAL -> InstallProgress.Outcome.PARTIAL
                ProfileBackupRestoreOutcome.REJECTED -> InstallProgress.Outcome.FAILED
            },
            items = result.imported.size,
            detail = result.message,
            presentation = result.presentation?.let {
                InstallPresentation.create(it.code, it.params)
            },
        )
    }

    private fun profileRestartFailureComponent(
        rejection: ProfileRestartRejection,
        imported: Int,
    ) = InstallProgress.ComponentResult(
        status = if (rejection.abortPersisted) {
            InstallProgress.Outcome.ROLLED_BACK
        } else {
            InstallProgress.Outcome.ROLLBACK_FAILED
        },
        items = imported,
        detail = rejection.message,
        presentation = InstallPresentation.create(
            rejection.presentation.code,
            rejection.presentation.params,
        ),
    )

}

private const val TAG = "ha-paneld/http"
