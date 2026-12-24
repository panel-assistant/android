package io.panelassistant.android.util

import android.content.Context
import android.os.Build
import android.util.Log
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.HELPER_REPLACEMENT_SETTLEMENT_POLL_MS
import io.panelassistant.android.control.Su
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * First-start migration backstop for the supported in-app self-update path.
 *
 * Provisioning remains the durable helper installer. A previously released direct-su panel can,
 * however, install a newer APK before the external provisioner runs. The new APK therefore carries
 * its exact helper and launches a root-owned `/data/local` copy when the installed daemon lacks the
 * Guard replacement protocol. Helper-only panels cannot safely replace their own old daemon and remain
 * explicitly reprovision-gated instead of accepting a generic privileged upgrade verb.
 *
 * That protection comes from OBSERVING root, not from the profile declaring it. A panel is helper-only
 * precisely when the app has no su of its own, which is exactly when [Su.available] is false, so the
 * observation already excludes the unsafe case on its own. The profile's `app_can_su` is an
 * attempt-order hint — the same thing Issue #21 established for metric routes — and it used to veto
 * this path before the probe could speak. That cost real capability rather than buying safety: a panel
 * whose owner has flashed a firmware with root still carries a profile written against the stock image,
 * so it reported `app_can_su: false` and never installed the helper it could plainly have installed.
 *
 * A direct-su panel with no helper at all (a fresh install that no provisioner touched, which is every
 * panel Panel Assistant installs) gets the same root-owned `/data/local` copy, started again on each
 * service start because nothing registers it for boot.
 */
internal object BundledHelperInstaller {
    enum class Result(val defaultReason: String? = null) {
        ALREADY_CURRENT,
        INSTALLED,
        SKIPPED,
        REPROVISION_REQUIRED,
        BLOCKED_ACTIVE,
        DEFERRED_LEGACY("incumbent_lacks_safe_hot_replacement"),
        REPLACEMENT_CAPABILITY_UNKNOWN("incumbent_safe_hot_replacement_unconfirmed"),
        FAILED,
    }

    /** Resume only an exact current-build ephemeral candidate; never stages or starts a replacement. */
    @Synchronized
    fun resumeRetainedCurrent(context: Context): Boolean = resumeRetainedCurrentOutcome(context) { identity ->
        Su.runSingleAttempt(
            bundledFreshHelperResumeCommand(context, identity),
            LEGACY_TAKEOVER_TIMEOUT_MS,
        )
    } == true

    /** Why the last [ensureCurrent] refused or failed, for the caller's log line; null when it had no reason. */
    @Volatile
    var lastReason: String? = null
        private set

    /** The last outcome, its reason and timing, and whether a run is in progress, for `/api/v1/diag`. */
    val diagnostics = BundledHelperInstallDiagnostics()

    @Synchronized
    fun ensureCurrent(context: Context): Result {
        lastReason = null
        diagnostics.began()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        Log.i(TAG, "bundled helper check started")
        val result = try {
            ensureCurrentAttempt(context, retryStalled = true)
        } catch (failure: RuntimeException) {
            lastReason = "exception:${failure.javaClass.simpleName}"
            diagnostics.finished(Result.FAILED, lastReason)
            Log.w(TAG, "bundled helper check threw", failure)
            throw failure
        }
        val reason = lastReason ?: result.defaultReason ?: result.name.lowercase()
        lastReason = reason
        diagnostics.finished(result, reason)
        Log.i(TAG, "bundled helper check -> $result ($reason) in ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
        leftoverBootService.afterCheck(result)
        return result
    }

    private fun refused(result: Result, reason: String): Result {
        lastReason = reason
        Log.w(TAG, "bundled helper $result: $reason")
        return result
    }

    /** Records why [ensureCurrentAttempt] returned here unless a deeper step already said why. */
    private fun because(result: Result, reason: String): Result {
        if (lastReason == null) lastReason = reason
        return result
    }

    private fun ensureCurrentAttempt(context: Context, retryStalled: Boolean): Result {
        when (resumeRetainedCurrentOutcome(context)) {
            true -> return because(Result.INSTALLED, "legacy_takeover_resumed")
            false -> return because(Result.FAILED, "legacy_takeover_resume_failed")
            null -> Unit
        }
        if (!GuardDbProcessAdmission.ordinaryMutationsAllowed()) {
            return because(Result.BLOCKED_ACTIVE, "guard_db_maintenance_active")
        }
        val adb = AdbController(context, Config(context))
        adb.settleReplacement(BuildConfig.HELPER_BUILD_ID) {
            HelperClient.replacementProbe(it.successor, it.incumbent)
        }
        val companionSupported = HelperClient.supportsCompanionData()
        val bundledBuildMatches = HelperClient.matchesBundledHelper()
        val guardSupported = companionSupported && bundledBuildMatches && GuardDbMaintenance.client.supported()
        val admission = bundledHelperAdmission(
            bundledBuildMatches = bundledBuildMatches,
            companionSupported = companionSupported,
            guardSupported = guardSupported,
            rootObserved = { Su.available() },
        )
        when (admission) {
            Result.REPROVISION_REQUIRED -> lastReason = "equal_build_not_canonical"
            Result.SKIPPED -> lastReason = "root_not_observed"
            Result.ALREADY_CURRENT -> lastReason = "bundled_build_serving"
            else -> Unit
        }
        bundledHelperStartGate(
            admission,
            currentLegacyCustody = {
                if (Su.available()) {
                    currentBundledLegacyTakeoverRecordResult(BuildConfig.HELPER_BUILD_ID)?.also { result ->
                        lastReason = "legacy_takeover_custody"
                        Log.w(TAG, "current helper has legacy takeover custody requiring $result")
                    }
                } else null
            },
            systemCustody = ::systemCustodyMigrationOutcome,
        )?.let { return it }
        val stagedBuildId = BuildConfig.HELPER_BUILD_ID
            .takeIf(GuardDbMaintenanceProtocol::validSha256) ?: return because(Result.FAILED, "bundled_build_id_invalid")
        val asset = helperAssetName(Build.SUPPORTED_ABIS.asIterable())
            ?: return because(Result.SKIPPED, "no_bundled_helper_for_abi")
        // A journal the deleted installers left before this APK arrived can no longer stop its helper.
        val appInstalledAt = appInstalledAtEpochSeconds(context)
        val staged = runCatching { File.createTempFile("hapaneld-helper-", ".bin", context.cacheDir) }
            .getOrElse { return because(Result.FAILED, "stage_file_unavailable") }
        return try {
            context.assets.open(asset).use { input -> staged.outputStream().use(input::copyTo) }
            val expectedSha256 = AppInstaller.sha256(staged)
            // Reacquire authority after native reconciliation. Staging still independently proves
            // the replacement namespace empty before it can touch any candidate bytes.
            val statusProbe = bundledHelperReplacementStatusAfterRecovery(staged, expectedSha256)
                ?: return because(Result.FAILED, "replacement_reconcile_refused")
            val replacementProbe = bundledHelperReplacementProbe(statusProbe) {
                probeBundledLegacyHelper(staged, expectedSha256, stagedBuildId)
            } ?: return because(Result.FAILED, "legacy_probe_refused")
            val probedMode = bundledHelperReplacementMode(replacementProbe.status)
                ?: return because(Result.BLOCKED_ACTIVE, "helper_status_owns_maintenance_or_malformed")
            val incumbentBuildId = if (probedMode == BundledHelperReplacementMode.FRESH_INSTALL) {
                null
            } else {
                (replacementProbe.incumbentBuildId ?: HelperClient.installedBuildId())
                    ?.takeIf { it != stagedBuildId } ?: return because(Result.FAILED, "incumbent_build_unknown")
            }
            val incumbentIdentity = if (probedMode == BundledHelperReplacementMode.GUARDED_RETIRE) {
                GuardDbMaintenance.client.selfIdentity()
            } else null
            // A Guard helper that cannot name itself is reprovision-gated unless it is exactly layout F.
            val replacementMode = bundledHelperCustodyMigrationMode(probedMode, incumbentIdentity) {
                probeSystemCustodyLayout().also { layout ->
                    diagnostics.recordProbe(layout.inventory)
                    layout.inventory.forEach { line -> Log.i(TAG, "system custody probe: $line") }
                    if (layout is SystemCustodyLayout.Refused) lastReason = layout.reason
                }
            }
            if (replacementMode == BundledHelperReplacementMode.GUARDED_RETIRE && incumbentIdentity != null &&
                incumbentIdentity.buildId != incumbentBuildId
            ) lastReason = "incumbent_identity_mismatch"
            val priorRecordReply = Su.runOutputLong(bundledLegacyTakeoverRecordReadCommand(), INSTALL_TIMEOUT_MS)
            val priorRecord = priorRecordReply?.let {
                parseBundledLegacyTakeoverRecord(it) ?: return because(Result.FAILED, "legacy_record_malformed")
            }
            val result = installBundledHelperReplacement(
                replacementMode, stagedBuildId, incumbentBuildId, incumbentIdentity, priorRecord,
                stage = {
                    bundledHelperStaged(Su.runWithStdinLongChecked(
                        bundledHelperStageCommand(
                            expectedSha256,
                            appInstalledAtEpochSeconds = appInstalledAt,
                            retainedRecord = priorRecord,
                        ),
                        staged,
                        INSTALL_TIMEOUT_MS,
                    ))
                },
                guardedCapability = GuardDbMaintenance.client::appRetireCapability,
                releasedLeavesAdbAsIs = {
                    releasedRetirementLeavesAdbAsIs(HelperClient.identityStatus(), adb::releasedRetirementLeavesAdbAsIs)
                        .also { if (!it) lastReason = "released_incumbent_needs_open_network_adb" }
                },
                guarded = { admission ->
                    retireBundledHelperIncumbent(
                        admission, GuardDbMaintenance.client, expectedSha256, stagedBuildId,
                        requireNotNull(incumbentBuildId),
                        probe = { HelperClient.replacementProbe(it.successor, it.incumbent) },
                        pause = { Thread.sleep(HELPER_REPLACEMENT_SETTLEMENT_POLL_MS) },
                        polls = SETTLEMENT_POLLS,
                        adb = adb,
                    )
                },
                legacy = {
                    Su.runSingleAttempt(
                        bundledLegacyHelperTakeoverCommand(
                            expectedSha256,
                            stagedBuildId,
                            requireNotNull(incumbentBuildId),
                        ),
                        LEGACY_TAKEOVER_TIMEOUT_MS,
                    )
                },
                fresh = {
                    Su.runSingleAttempt(
                        bundledFreshHelperInstallCommand(
                            expectedSha256,
                            stagedBuildId,
                            appInstalledAtEpochSeconds = appInstalledAt,
                        ),
                        LEGACY_TAKEOVER_TIMEOUT_MS,
                    )
                },
                cleanup = { cleanupAnyBundledLegacyTakeoverRecord() },
                migrate = {
                    runSystemCustodyShell(
                        bundledLegacyHelperTakeoverCommand(
                            expectedSha256,
                            stagedBuildId,
                            requireNotNull(incumbentBuildId),
                            systemCustodyMigration = true,
                        ),
                        "custody_migration_refused",
                    )
                },
            )
            if (result == Result.REPROVISION_REQUIRED && lastReason == null) lastReason = "legacy_record_other_build"
            retryBundledHelperAfterStalledReplacement(
                result, retryStalled,
                statusProbe = GuardDbMaintenance.client::statusProbe,
                reconcile = { reconcileBundledHelperReplacement(staged, expectedSha256) },
                retry = { ensureCurrentAttempt(context, retryStalled = false) },
            )
        } catch (failure: Exception) {
            Log.w(TAG, "bundled helper migration failed", failure)
            because(Result.FAILED, "exception:${failure.javaClass.simpleName}")
        } finally {
            staged.delete()
        }
    }

    /**
     * A layout F migration record exists only while its transaction is unfinished: a start that goes to root
     * and finds one drives the same takeover shell forward from wherever a kill or power cut left it (the shell
     * relaunches the bundled copy and finishes or rolls back the removal), and nothing else runs meanwhile.
     */
    private fun systemCustodyMigrationOutcome(): Result? = systemCustodyStartOutcome(
        Su.runOutputLong(systemCustodyMigrationRecordReadCommand(), INSTALL_TIMEOUT_MS),
        BuildConfig.HELPER_BUILD_ID,
        statusProbe = GuardDbMaintenance.client::statusProbe,
        selfIdentity = GuardDbMaintenance.client::selfIdentity,
        drive = { record ->
            runSystemCustodyShell(
                bundledLegacyHelperTakeoverCommand(
                    record.candidateSha256, record.stagedBuildId, record.incumbentBuildId,
                    systemCustodyMigration = true,
                ),
                "custody_migration_incomplete",
            )
        },
        refused = ::refused,
    )

    /** One bounded root attempt; its output is kept for the diag dump and names the refusal. */
    private fun runSystemCustodyShell(command: String, refusal: String): Boolean {
        val reply = Su.runSingleAttemptOutput(command, LEGACY_TAKEOVER_TIMEOUT_MS)
        reply?.second?.let(diagnostics::recordShell)
        if (reply?.first == 0) return true
        refused(Result.FAILED, "$refusal:${custodyShellReason(reply?.first, reply?.second)}")
        return false
    }

    private fun resumeRetainedCurrentOutcome(
        context: Context,
        resumeFresh: ((GuardDbMaintenanceProtocol.SelfIdentity) -> Boolean)? = null,
    ): Boolean? {
        val stagedBuildId = BuildConfig.HELPER_BUILD_ID
            .takeIf(GuardDbMaintenanceProtocol::validSha256) ?: return false
        val statusProbe = GuardDbMaintenance.client.statusProbe()
        val retainedLegacy = if (statusProbe == GuardDbMaintenanceClient.StatusProbe.Unreachable ||
            statusProbe == GuardDbMaintenanceClient.StatusProbe.Unsupported
        ) {
            Su.runOutputLong(bundledLegacyTakeoverRecordReadCommand(), INSTALL_TIMEOUT_MS)
                ?.let(::parseBundledLegacyTakeoverRecord)
        } else {
            null
        }
        return resumeBundledHelper(
            statusProbe, retainedLegacy, stagedBuildId, resumeFresh = resumeFresh,
            bundledIdentity = {
                val asset = helperAssetName(Build.SUPPORTED_ABIS.asIterable()) ?: return@resumeBundledHelper null
                runCatching {
                    val bytes = context.assets.open(asset).use { it.readBytes() }
                    GuardDbMaintenanceProtocol.SelfIdentity(
                        bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes)
                            .joinToString("") { "%02x".format(it) }, stagedBuildId,
                    )
                }.getOrNull()
            },
            rebind = ::settleBundledLegacyTakeoverRecord,
            resume = { record ->
                Su.runSingleAttempt(
                    bundledLegacyHelperResumeCommand(
                        record.candidateSha256, record.stagedBuildId, record.incumbentBuildId,
                    ),
                    LEGACY_TAKEOVER_TIMEOUT_MS,
                ) && GuardDbMaintenance.client.statusProbe() is GuardDbMaintenanceClient.StatusProbe.Valid
            },
        )
    }

    /** A different app build may not discard the record that makes the live helper reboot-recoverable. */
    private fun currentBundledLegacyTakeoverRecordResult(currentBuildId: String): Result? {
        val reply = Su.runOutputLong(bundledLegacyTakeoverRecordReadCommand(), INSTALL_TIMEOUT_MS)
            ?: return if (verifyBundledLegacyTakeoverRecordAbsent()) null else Result.FAILED
        val record = parseBundledLegacyTakeoverRecord(reply) ?: return Result.FAILED
        val identity = GuardDbMaintenance.client.selfIdentity()
            ?.takeIf { it.buildId == currentBuildId } ?: return Result.REPROVISION_REQUIRED
        return if (settleBundledLegacyTakeoverRecord(record, identity)) null else Result.FAILED
    }

    private fun cleanupAnyBundledLegacyTakeoverRecord(): Boolean {
        val reply = Su.runOutputLong(bundledLegacyTakeoverRecordReadCommand(), INSTALL_TIMEOUT_MS)
            ?: return verifyBundledLegacyTakeoverRecordAbsent()
        val record = parseBundledLegacyTakeoverRecord(reply) ?: return false
        val identity = GuardDbMaintenance.client.selfIdentity()
            ?.takeIf { it.buildId == BuildConfig.HELPER_BUILD_ID } ?: return false
        return settleBundledLegacyTakeoverRecord(record, identity)
    }

    private fun settleBundledLegacyTakeoverRecord(
        record: BundledLegacyTakeoverRecord,
        identity: GuardDbMaintenanceProtocol.SelfIdentity,
    ): Boolean =
        Su.runLong(
            bundledLegacyTakeoverRecordCleanupCommand(
                record.recordSha256, record.recordBytes,
                preserveIfOldAuthorityExact = record.copy(
                    stagedBuildId = identity.buildId,
                    candidateSha256 = identity.sha256,
                    candidateBytes = identity.bytes,
                ),
            ),
            INSTALL_TIMEOUT_MS,
        )

    private fun verifyBundledLegacyTakeoverRecordAbsent(): Boolean = Su.runLong(
        bundledLegacyTakeoverRecordCleanupCommand(NO_RECORD_SHA256, 0),
        INSTALL_TIMEOUT_MS,
    )

    private const val TAG = "ha-paneld/helper-migrate"
    private const val INSTALL_TIMEOUT_MS = 30_000L
    private const val SETTLEMENT_POLLS = 120
}

/**
 * Whether this migration may proceed, and why not when it may not.
 *
 * Deliberately takes no device-profile argument. The profile's `app_can_su` is an attempt-order hint,
 * and a hint standing in for an observation is what Issue #21 corrected elsewhere; here it used to veto
 * the migration outright, which denied the helper to any panel whose owner had flashed a rooted
 * firmware while its profile still described the stock image. Root readiness is read live only when
 * a different helper build is eligible for replacement. An equal-build daemon must also expose the
 * exact Companion and autonomous/supervised/terminal Guard surfaces; an equal but noncanonical daemon
 * is left untouched for explicit reprovisioning. `rootObserved` is a lambda so neither terminal
 * equal-build result probes root.
 *
 * Returns the terminal result, or null when the caller should continue with the install.
 */
internal fun bundledHelperAdmission(
    bundledBuildMatches: Boolean,
    companionSupported: Boolean,
    guardSupported: Boolean,
    rootObserved: () -> Boolean,
): BundledHelperInstaller.Result? = when {
    bundledHelperIsCanonical(bundledBuildMatches, companionSupported, guardSupported) ->
        BundledHelperInstaller.Result.ALREADY_CURRENT
    bundledBuildMatches -> BundledHelperInstaller.Result.REPROVISION_REQUIRED
    !rootObserved() -> BundledHelperInstaller.Result.SKIPPED
    else -> null
}

internal fun bundledHelperIsCanonical(
    bundledBuildMatches: Boolean,
    companionSupported: Boolean,
    guardSupported: Boolean,
): Boolean = bundledBuildMatches && companionSupported && guardSupported

/** The stage command's reply ends with a newline, so its marker is the last non-blank line. */
internal fun bundledHelperStaged(output: String?): Boolean =
    output?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim() == "STAGED_OK"

internal fun helperAssetName(abis: Iterable<String>): String? = when {
    abis.any { it == "arm64-v8a" } -> "hapaneld-helper-arm64"
    abis.any { it == "armeabi-v7a" } -> "hapaneld-helper-arm"
    else -> null
}

internal fun appInstalledAtEpochSeconds(context: Context): Long = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime / 1000
}.getOrDefault(0L).coerceAtLeast(0L)

internal fun bundledFreshHelperResumeCommand(
    context: Context,
    identity: GuardDbMaintenanceProtocol.SelfIdentity,
    filesystemRoot: String = "",
    polls: Int = LEGACY_TAKEOVER_POLLS,
): String = bundledFreshHelperInstallCommand(
    expectedSha256 = identity.sha256,
    stagedBuildId = identity.buildId,
    filesystemRoot = filesystemRoot,
    polls = polls,
    appInstalledAtEpochSeconds = appInstalledAtEpochSeconds(context),
    resumeOnly = true,
)

/** Guard INTENT may also outlive a fresh direct install, which has no legacy boot record. */
internal fun resumeBundledHelper(
    status: GuardDbMaintenanceClient.StatusProbe,
    record: BundledLegacyTakeoverRecord?,
    currentBuildId: String,
    bundledIdentity: () -> GuardDbMaintenanceProtocol.SelfIdentity?,
    rebind: (BundledLegacyTakeoverRecord, GuardDbMaintenanceProtocol.SelfIdentity) -> Boolean,
    resume: (BundledLegacyTakeoverRecord) -> Boolean,
    resumeFresh: ((GuardDbMaintenanceProtocol.SelfIdentity) -> Boolean)? = null,
): Boolean? {
    if (record == null && status == GuardDbMaintenanceClient.StatusProbe.Unreachable &&
        resumeFresh != null && (GuardDbProcessAdmission.current() as? GuardDbSentinelLoad.Valid)
            ?.sentinel?.state == GuardDbSentinelState.INTENT
    ) {
        val identity = bundledIdentity()?.takeIf { it.buildId == currentBuildId } ?: return false
        return resumeFresh(identity)
    }
    if (!bundledLegacyRecoveryAllowed(status, record)) return null
    var recovery = requireNotNull(record)
    if (recovery.stagedBuildId != currentBuildId) {
        val identity = bundledIdentity()?.takeIf { it.buildId == currentBuildId } ?: return false
        if (!rebind(recovery, identity)) return false
        recovery = recovery.copy(
            stagedBuildId = identity.buildId,
            candidateSha256 = identity.sha256,
            candidateBytes = identity.bytes,
        )
    }
    return resume(recovery)
}

internal enum class BundledHelperReplacementMode {
    GUARDED_RETIRE,
    RELEASED_LEGACY_TAKEOVER,
    FRESH_INSTALL,
    SYSTEM_CUSTODY_MIGRATION,
}

/** The installer's mutation boundary: admit custody, stage once, then use exactly one authority. */
internal fun installBundledHelperReplacement(
    mode: BundledHelperReplacementMode,
    stagedBuildId: String,
    incumbentBuildId: String?,
    incumbentIdentity: GuardDbMaintenanceProtocol.SelfIdentity?,
    priorRecord: BundledLegacyTakeoverRecord?,
    stage: () -> Boolean,
    guarded: (GuardedRetireAdmission) -> BundledHelperReplacementSettlement,
    legacy: () -> Boolean,
    fresh: () -> Boolean,
    cleanup: () -> Boolean,
    migrate: () -> Boolean = { false },
    guardedCapability: () -> GuardDbMaintenanceProtocol.AppRetireCapability = {
        GuardDbMaintenanceProtocol.AppRetireCapability.UNKNOWN
    },
    releasedLeavesAdbAsIs: () -> Boolean = { false },
): BundledHelperInstaller.Result {
    if (mode == BundledHelperReplacementMode.GUARDED_RETIRE &&
        (incumbentIdentity == null || incumbentIdentity.buildId != incumbentBuildId)
    ) return BundledHelperInstaller.Result.REPROVISION_REQUIRED
    if (priorRecord != null && bundledLegacyPriorRecordDisposition(
            stagedBuildId, priorRecord, incumbentIdentity,
        ) == BundledLegacyPriorRecordDisposition.REPROVISION
    ) return BundledHelperInstaller.Result.REPROVISION_REQUIRED
    if (mode != BundledHelperReplacementMode.GUARDED_RETIRE && !stage()) return BundledHelperInstaller.Result.FAILED
    val settlement = when (mode) {
        BundledHelperReplacementMode.GUARDED_RETIRE ->
            guarded(GuardedRetireAdmission(guardedCapability, releasedLeavesAdbAsIs, stage))
        BundledHelperReplacementMode.RELEASED_LEGACY_TAKEOVER -> if (legacy()) {
            BundledHelperReplacementSettlement.INSTALLED
        } else BundledHelperReplacementSettlement.HOLD
        BundledHelperReplacementMode.FRESH_INSTALL -> if (fresh()) {
            BundledHelperReplacementSettlement.INSTALLED
        } else BundledHelperReplacementSettlement.HOLD
        BundledHelperReplacementMode.SYSTEM_CUSTODY_MIGRATION -> if (migrate()) {
            BundledHelperReplacementSettlement.INSTALLED
        } else BundledHelperReplacementSettlement.HOLD
    }
    return when (settlement) {
        BundledHelperReplacementSettlement.INSTALLED ->
            if (mode != BundledHelperReplacementMode.GUARDED_RETIRE || cleanup()) {
                BundledHelperInstaller.Result.INSTALLED
            } else BundledHelperInstaller.Result.FAILED
        BundledHelperReplacementSettlement.BLOCKED_ACTIVE -> BundledHelperInstaller.Result.BLOCKED_ACTIVE
        BundledHelperReplacementSettlement.DEFERRED_LEGACY -> BundledHelperInstaller.Result.DEFERRED_LEGACY
        BundledHelperReplacementSettlement.REPLACEMENT_CAPABILITY_UNKNOWN ->
            BundledHelperInstaller.Result.REPLACEMENT_CAPABILITY_UNKNOWN
        BundledHelperReplacementSettlement.OLD_SAFE,
        BundledHelperReplacementSettlement.NOT_SUBMITTED,
        BundledHelperReplacementSettlement.HOLD -> BundledHelperInstaller.Result.FAILED
    }
}

/**
 * A bare ERR is the released pre-Guard helper's exact response to an unknown verb. It cannot create
 * the Guard replacement journal, so asking it to retire and then waiting for Guard capabilities can
 * only hold forever. A direct-su app instead lets the staged, authenticated candidate prove the Guard
 * namespace empty and perform one exact in-place takeover with an authenticated incumbent rollback.
 * Any ambiguous reply remains fail-closed.
 *
 * No socket at all is a candidate fresh install, not maintenance: a helper that owns recovery answers
 * GUARDSTATUS. The fresh-install shell proves no helper binary, boot registration or recovery journal
 * exists before it starts anything, so an installed helper that is merely not running is refused there.
 */
internal fun bundledHelperReplacementMode(
    status: GuardDbMaintenanceClient.StatusProbe,
): BundledHelperReplacementMode? = when (status) {
    GuardDbMaintenanceClient.StatusProbe.Unsupported ->
        BundledHelperReplacementMode.RELEASED_LEGACY_TAKEOVER
    is GuardDbMaintenanceClient.StatusProbe.Valid -> if (!status.status.ownsMaintenance) {
        BundledHelperReplacementMode.GUARDED_RETIRE
    } else {
        null
    }
    GuardDbMaintenanceClient.StatusProbe.Unreachable -> BundledHelperReplacementMode.FRESH_INSTALL
    GuardDbMaintenanceClient.StatusProbe.Malformed -> null
}

/**
 * Root stages one fixed candidate; replacement happens only through the selected exact authority.
 * [appInstalledAtEpochSeconds] is when this APK was installed; the default 0 retires no journal.
 */
internal fun bundledHelperStageCommand(
    expectedSha256: String,
    filesystemRoot: String = "",
    appInstalledAtEpochSeconds: Long = 0,
    retainedRecord: BundledLegacyTakeoverRecord? = null,
): String {
    require(expectedSha256.matches(Regex("[0-9a-f]{64}")))
    require(filesystemRoot.isEmpty() ||
        (filesystemRoot.startsWith("/") && !filesystemRoot.endsWith("/") &&
            SAFE_ABSOLUTE_PATH.matches(filesystemRoot) &&
            filesystemRoot.split('/').none { it == ".." }))
    val dollar = '$'
    val installerJournalsRetired = installerJournalsRetiredShell(appInstalledAtEpochSeconds)
    val guardJournals = GUARD_REPLACEMENT_JOURNALS.underRoot()
    val recordAdmission = retainedRecord?.let { record ->
        require(GuardDbMaintenanceProtocol.validSha256(record.recordSha256))
        require(record.recordBytes in 1..1024)
        """
          [ -f "${dollar}record" ] && [ ! -L "${dollar}record" ] || return 1
          record_meta=${dollar}(stat -c '%u:%g:%a:%h:%s' "${dollar}record" 2>/dev/null || toybox stat -c '%u:%g:%a:%h:%s' "${dollar}record" 2>/dev/null) || return 1
          [ "${dollar}record_meta" = "0:0:600:1:${record.recordBytes}" ] || return 1
          record_hash=${dollar}(sha256sum "${dollar}record" 2>/dev/null || toybox sha256sum "${dollar}record" 2>/dev/null) || return 1
          [ "${dollar}{record_hash%% *}" = '${record.recordSha256}' ] || return 1
        """.trimIndent()
    } ?: "[ ! -e \"${dollar}record\" ] && [ ! -L \"${dollar}record\" ] || return 1"
    return """
        root=$filesystemRoot
        data_local=${dollar}root/data/local
        lock=${dollar}root/dev/.hapaneld-helper-transaction.lock
        stage=${dollar}data_local/.hapaneld-helper.new
        record=${dollar}data_local/.hapaneld-helper.legacy-takeover
        upload=${dollar}data_local/.hapaneld-helper.app-stage-$expectedSha256
        ${helperTransactionLockAcquireShell()}
        trap 'rm -f "${dollar}upload"; release_helper_lock' 0
        trap 'exit 74' 1 2 3 15
        [ -d "${dollar}data_local" ] && [ ! -L "${dollar}data_local" ] || exit 1
        $installerJournalsRetired
        other_authority_absent() {
          for authority in \
            $guardJournals \
            "${dollar}root/data/local/.hapaneld-helper.previous" \
            "${dollar}root/data/local/.hapaneld-helper.previous.tmp" \
            "${dollar}root/data/local/.hapaneld-helper.custody-migration" \
            "${dollar}root/data/local/.hapaneld-helper.custody-migration.tmp"; do
            [ ! -e "${dollar}authority" ] && [ ! -L "${dollar}authority" ] || return 1
          done
          $recordAdmission
          installer_journals_retired
        }
        record_tmp=${dollar}data_local/.hapaneld-helper.legacy-takeover.tmp
        other_authority_absent || exit 75
        if [ -e "${dollar}record_tmp" ] || [ -L "${dollar}record_tmp" ]; then
          [ -f "${dollar}record_tmp" ] && [ ! -L "${dollar}record_tmp" ] || exit 75
          record_tmp_meta=${dollar}(stat -c '%u:%g:%a:%h:%s' "${dollar}record_tmp" 2>/dev/null || toybox stat -c '%u:%g:%a:%h:%s' "${dollar}record_tmp" 2>/dev/null) || exit 75
          case "${dollar}record_tmp_meta" in 0:0:600:1:*) ;; *) exit 75 ;; esac
          record_tmp_bytes=${dollar}{record_tmp_meta##*:}
          [ "${dollar}record_tmp_bytes" -le 1024 ] || exit 75
          rm -f "${dollar}record_tmp" || exit 75
          sync || exit 75
        fi
        authority_absent() { other_authority_absent && [ ! -e "${dollar}record_tmp" ] && [ ! -L "${dollar}record_tmp" ]; }
        authority_absent || exit 75
        if [ -e "${dollar}upload" ] || [ -L "${dollar}upload" ]; then
          [ -f "${dollar}upload" ] && [ ! -L "${dollar}upload" ] || exit 1
          upload_meta=${dollar}(stat -c '%u:%g:%h:%s' "${dollar}upload" 2>/dev/null || toybox stat -c '%u:%g:%h:%s' "${dollar}upload" 2>/dev/null) || exit 1
          case "${dollar}upload_meta" in 0:0:1:*) ;; *) exit 1 ;; esac
          rm -f "${dollar}upload" || exit 1
        fi
        umask 077
        cat > "${dollar}upload" || exit 1
        [ -f "${dollar}upload" ] && [ ! -L "${dollar}upload" ] || exit 1
        actual=${dollar}(sha256sum "${dollar}upload" 2>/dev/null || toybox sha256sum "${dollar}upload" 2>/dev/null) || exit 1
        [ "${dollar}{actual%% *}" = "$expectedSha256" ] || exit 1
        chown 0:0 "${dollar}upload" && chmod 700 "${dollar}upload" || exit 1
        meta=${dollar}(stat -c '%u:%g:%a:%h:%s' "${dollar}upload" 2>/dev/null || toybox stat -c '%u:%g:%a:%h:%s' "${dollar}upload" 2>/dev/null) || exit 1
        case "${dollar}meta" in 0:0:700:1:*) ;; *) exit 1 ;; esac
        bytes=${dollar}{meta##*:}
        [ "${dollar}bytes" -ge 1 ] && [ "${dollar}bytes" -le $MAX_STAGED_HELPER_BYTES ] || exit 1
        # Rebind the authority namespace at the last cut before replacing an unowned fixed-stage
        # orphan. Every supported writer shares this lock, and the rebind also fails closed on
        # unsupported or manually published authority.
        authority_absent || exit 75
        if [ -e "${dollar}stage" ] || [ -L "${dollar}stage" ]; then
          [ -f "${dollar}stage" ] && [ ! -L "${dollar}stage" ] || exit 1
        fi
        mv -f "${dollar}upload" "${dollar}stage" || exit 1
        sync || exit 1
        meta=${dollar}(stat -c '%u:%g:%a:%h:%s' "${dollar}stage" 2>/dev/null || toybox stat -c '%u:%g:%a:%h:%s' "${dollar}stage" 2>/dev/null) || exit 1
        [ "${dollar}meta" = "0:0:700:1:${dollar}bytes" ] || exit 1
        actual=${dollar}(sha256sum "${dollar}stage" 2>/dev/null || toybox sha256sum "${dollar}stage" 2>/dev/null) || exit 1
        [ "${dollar}{actual%% *}" = "$expectedSha256" ] || exit 1
        echo STAGED_OK
    """.trimIndent()
}

internal const val MAX_STAGED_HELPER_BYTES = 16 * 1024 * 1024
internal const val LEGACY_TAKEOVER_POLLS = 8
internal const val LEGACY_TAKEOVER_TIMEOUT_MS = 120_000L

/**
 * An empty helper transaction lock (no pid, or an empty pid file) older than this was left by a writer
 * killed between its mkdir and its pid write: no app caller lets a root transaction shell run longer.
 * The native helper uses the same bound (HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS).
 */
internal const val HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS = LEGACY_TAKEOVER_TIMEOUT_MS / 1_000L

/**
 * Takes the helper transaction lock named by the shell variable `lock`, or exits 75 while another writer
 * may own it: anything but a real lock directory holding at most a plain pid file (the helper's own shape
 * checks), a live numeric holder, a non-numeric pid, an empty lock no older than the bound above, or another
 * reclaim in progress. Ownership and link counts are not checked: only root can create entries in /dev. An abandoned empty lock is reclaimed, and
 * so is a dead numeric holder's unless [reclaimDeadHolder] is false. A reclaim reads and replaces the lock
 * under `flock` on `<lock>.reclaim`, as the native helper does, so two reclaims never both remove it; the
 * kernel drops that flock with its holder. The marker is opened for append and never through a link, so a
 * refused reclaim leaves any entry at that name unchanged. Whole seconds: only an age above the bound is certainly past it.
 */
internal fun helperTransactionLockReleaseShell(): String {
    val d = '$'
    return """
        regular_marker() {
          [ ! -L "${d}lock.reclaim" ] && { [ ! -e "${d}lock.reclaim" ] || [ -f "${d}lock.reclaim" ]; }
        }
        # The release child can outlive the recorded shell. Keep its removal under the reclaim flock.
        release_helper_lock() {
          regular_marker || return 1
          (
            flock -x 9 || exit 1
            [ "${d}(cat "${d}lock/pid" 2>/dev/null)" = "${d}${d}" ] || exit 1
            rm -f "${d}lock/pid" && rmdir "${d}lock"
          ) 9>>"${d}lock.reclaim"
        }
    """.trimIndent()
}

internal fun helperTransactionLockAcquireShell(reclaimDeadHolder: Boolean = true): String {
    val d = '$'
    val numericHolder = if (reclaimDeadHolder) "[ ! -d \"/proc/${d}holder\" ] || exit 75" else "exit 75"
    return """
        ${helperTransactionLockReleaseShell().replace("\n", "\n        ")}
        regular_marker && command -v flock >/dev/null 2>&1 && { ( : ) 9>>"${d}lock.reclaim"; } 2>/dev/null || exit 75
        if mkdir "${d}lock" 2>/dev/null; then
          echo ${d}${d} > "${d}lock/pid" || { rm -rf "${d}lock"; exit 75; }
        else
          (
            flock -n -x 9 || exit 75
            [ -d "${d}lock" ] && [ ! -L "${d}lock" ] || exit 75
            # A normal release and fresh mkdir can race a reclaim. Pin this directory until removal.
            cd "${d}lock" || exit 75
            for entry in "${d}lock"/* "${d}lock"/.[!.]* "${d}lock"/..?*; do
              [ "${d}entry" = "${d}lock/pid" ] && continue
              if [ -e "${d}entry" ] || [ -L "${d}entry" ]; then exit 75; fi
            done
            if [ -e "${d}lock/pid" ] || [ -L "${d}lock/pid" ]; then
              [ -f "${d}lock/pid" ] && [ ! -L "${d}lock/pid" ] || exit 75
            fi
            holder=${d}(cat "${d}lock/pid" 2>/dev/null || true)
            case "${d}holder" in
              *[!0-9]*) exit 75 ;;
              '')
                [ ! -s "${d}lock/pid" ] || exit 75
                made=${d}(stat -c %Y "${d}lock" 2>/dev/null || toybox stat -c %Y "${d}lock" 2>/dev/null)
                now=${d}(date +%s)
                case "${d}made:${d}now" in *[!0-9:]*|:*|*:) exit 75 ;; esac
                [ ${d}((now - made)) -gt $HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS ] || exit 75
                ;;
              *) $numericHolder ;;
            esac
            [ . -ef "${d}lock" ] || exit 75
            rm -rf "${d}lock" 2>/dev/null || exit 75
            mkdir "${d}lock" 2>/dev/null || exit 75
            echo ${d}${d} > "${d}lock/pid" || { rm -rf "${d}lock"; exit 75; }
          ) 9>>"${d}lock.reclaim" || exit 75
        fi
    """.trimIndent().replace("\n", "\n        ") // keeps the enclosing script's common indent
}

private const val NO_RECORD_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"
internal val SAFE_ABSOLUTE_PATH = Regex("/[A-Za-z0-9._/-]+")
private val BUNDLED_HELPER_REPLACEMENT_RANDOM = SecureRandom()

internal fun freshBundledHelperReplacementNonce(): String = ByteArray(32)
    .also(BUNDLED_HELPER_REPLACEMENT_RANDOM::nextBytes)
    .joinToString("") { "%02x".format(it) }

internal enum class BundledHelperReplacementSettlement {
    /** The exact successor is serving. Startup may still need to settle a pending Network ADB observation. */
    INSTALLED,
    OLD_SAFE,
    BLOCKED_ACTIVE,
    DEFERRED_LEGACY,
    REPLACEMENT_CAPABILITY_UNKNOWN,
    NOT_SUBMITTED,
    HOLD,
}

/** Submit RETIRE exactly once; after possible submission the helper alone owns every filesystem/process mutation. */
internal fun executeBundledHelperReplacement(
    retire: (GuardDbMaintenanceProtocol.AppRetireTicket?) -> GuardDbMaintenanceProtocol.AppRetireResult,
    probe: (AdbController.ReplacementBuilds) -> HelperReplacementProbe,
    pause: () -> Unit,
    polls: Int,
    adbBuilds: AdbController.ReplacementBuilds,
    adb: AdbController? = null,
    prepare: () -> BundledHelperReplacementSettlement? = { null },
    preservesAdb: Boolean = false,
    issueTicket: (() -> GuardDbMaintenanceProtocol.AppRetireTicket?)? = null,
    released: () -> Boolean = { false },
): BundledHelperReplacementSettlement {
    require(polls > 0)
    val pending = adb?.pendingReplacement()
    if (pending != null) {
        // A persisted observation may precede submission or an accepted request. Only an exact,
        // settled incumbent permits a new listener sample; retain the old evidence during handoff.
        when (observeBundledHelperReplacement({ probe(pending) }, pause, polls)) {
            BundledHelperReplacementSettlement.INSTALLED -> {
                adb.settleReplacement(pending)
                return if (pending == adbBuilds) BundledHelperReplacementSettlement.INSTALLED
                else BundledHelperReplacementSettlement.HOLD
            }
            BundledHelperReplacementSettlement.OLD_SAFE -> {
                if (!adb.settleReplacement(pending, incumbentSettled = true)) return BundledHelperReplacementSettlement.HOLD
            }
            else -> return BundledHelperReplacementSettlement.HOLD
        }
    }
    prepare()?.let { return it }
    // A released incumbent has no ticket and no preserving drain: its request records the listener it found.
    val releasedRequest = released()
    val ticket = if (releasedRequest) null
    else issueTicket?.let { it() ?: return BundledHelperReplacementSettlement.NOT_SUBMITTED }
    val attempt = adb?.beforeReplacement(adbBuilds, preservesAdb = preservesAdb && !releasedRequest, ticket = ticket)
    if (adb != null && attempt == null) {
        return BundledHelperReplacementSettlement.NOT_SUBMITTED
    }
    when (val result = retire(ticket)) {
        GuardDbMaintenanceProtocol.AppRetireResult.Requested -> if (attempt != null) {
            adb.recordRetirementAcknowledgment(adbBuilds, attempt)
        }
        GuardDbMaintenanceProtocol.AppRetireResult.Indeterminate -> Unit
        GuardDbMaintenanceProtocol.AppRetireResult.NotSubmitted -> {
            if (attempt != null) adb.cancelReplacement(adbBuilds, attempt)
            return BundledHelperReplacementSettlement.NOT_SUBMITTED
        }
        is GuardDbMaintenanceProtocol.AppRetireResult.Rejected -> {
            val disposition = when ("${result.code} ${result.token}") {
                "ARGS retire" -> BundledHelperReplacementSettlement.DEFERRED_LEGACY
                "ARMED replacement", "BUSY replacement", "HOLD startup", "HOLD topology", "STALE replacement" ->
                    BundledHelperReplacementSettlement.BLOCKED_ACTIVE
                "HOLD replacement" -> {
                    // A retained REQUESTED temporary record can still be promoted. This reply
                    // proves the command has returned so a later exact OLD can rule it out.
                    if (attempt != null) adb.recordRetirementHold(adbBuilds, attempt)
                    return BundledHelperReplacementSettlement.BLOCKED_ACTIVE
                }
                else -> return BundledHelperReplacementSettlement.HOLD
            }
            if (attempt != null) adb.cancelReplacement(adbBuilds, attempt)
            return disposition
        }
    }
    val settlement = observeBundledHelperReplacement({ probe(adbBuilds) }, pause, polls)
    when (settlement) {
        BundledHelperReplacementSettlement.INSTALLED -> adb?.settleReplacement(adbBuilds, attempt = attempt)
        BundledHelperReplacementSettlement.OLD_SAFE -> {
            if (adb?.settleReplacement(adbBuilds, incumbentSettled = true, attempt = attempt) == false) {
                return BundledHelperReplacementSettlement.HOLD
            }
        }
        else -> Unit
    }
    return settlement
}

private fun observeBundledHelperReplacement(
    probe: () -> HelperReplacementProbe,
    pause: () -> Unit,
    polls: Int,
): BundledHelperReplacementSettlement {
    var consecutiveOld = 0
    repeat(polls) { attempt ->
        when (val observed = probe()) {
            is HelperReplacementProbe.Settled -> when (observed.build) {
                HelperReplacementBuild.NEW -> return BundledHelperReplacementSettlement.INSTALLED
                HelperReplacementBuild.OLD -> {
                    consecutiveOld++
                    if (consecutiveOld == 2) return BundledHelperReplacementSettlement.OLD_SAFE
                }
            }
            HelperReplacementProbe.Hold -> consecutiveOld = 0
        }
        if (attempt + 1 < polls) pause()
    }
    return BundledHelperReplacementSettlement.HOLD
}
