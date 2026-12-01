package io.panelassistant.android.util

import io.panelassistant.android.control.AdbController

/**
 * The guarded authority's admission, run once the pending observation is settled: null submits,
 * anything else is the settlement. [released] says which request a null admitted. A released
 * v1.0.x incumbent ([GuardDbMaintenanceProtocol.AppRetireCapability.RELEASED]) knows only its original
 * request, whose drain reopens network ADB unless adbd already listens on 5555; it is admitted only
 * when [releasedLeavesAdbAsIs] proves that listener, and otherwise keeps serving.
 */
internal class GuardedRetireAdmission(
    private val capability: () -> GuardDbMaintenanceProtocol.AppRetireCapability,
    private val releasedLeavesAdbAsIs: () -> Boolean,
    private val stage: () -> Boolean,
) : () -> BundledHelperReplacementSettlement? {
    var released = false
        private set

    override fun invoke(): BundledHelperReplacementSettlement? = when (capability()) {
        GuardDbMaintenanceProtocol.AppRetireCapability.SAFE ->
            if (stage()) null else BundledHelperReplacementSettlement.NOT_SUBMITTED
        GuardDbMaintenanceProtocol.AppRetireCapability.RELEASED -> when {
            !releasedLeavesAdbAsIs() -> BundledHelperReplacementSettlement.DEFERRED_LEGACY
            !stage() -> BundledHelperReplacementSettlement.NOT_SUBMITTED
            else -> { released = true; null }
        }
        GuardDbMaintenanceProtocol.AppRetireCapability.LEGACY -> BundledHelperReplacementSettlement.DEFERRED_LEGACY
        GuardDbMaintenanceProtocol.AppRetireCapability.UNKNOWN ->
            BundledHelperReplacementSettlement.REPLACEMENT_CAPABILITY_UNKNOWN
    }
}


/**
 * ensureCurrent's guarded authority: the incumbent's own retirement request, the ticketed preserving one
 * or, for a released incumbent [GuardedRetireAdmission] admitted, the original one.
 */
internal fun retireBundledHelperIncumbent(
    admission: GuardedRetireAdmission,
    client: GuardDbMaintenanceClient,
    expectedSha256: String,
    stagedBuildId: String,
    incumbentBuildId: String,
    probe: (AdbController.ReplacementBuilds) -> HelperReplacementProbe,
    pause: () -> Unit,
    polls: Int,
    adb: AdbController?,
    nonce: () -> String = ::freshBundledHelperReplacementNonce,
): BundledHelperReplacementSettlement = executeBundledHelperReplacement(
    issueTicket = { client.issueAppRetireTicket(nonce(), incumbentBuildId) },
    retire = { ticket ->
        if (admission.released) {
            // Admission was checked before staging; recheck and send under the ADB transition lock.
            adb?.holdingReleasedRetirement(
                send = { client.retireAppReleased(nonce(), expectedSha256, stagedBuildId) },
                settled = { reply ->
                    awaitReleasedDrain(
                        probe, pause, polls, AdbController.ReplacementBuilds(stagedBuildId, incumbentBuildId),
                        acknowledged = reply == GuardDbMaintenanceProtocol.AppRetireResult.Requested,
                    )
                },
            ) ?: GuardDbMaintenanceProtocol.AppRetireResult.NotSubmitted
        } else client.retireAppPreservingAdb(requireNotNull(ticket), expectedSha256, stagedBuildId)
    },
    probe = probe,
    pause = pause,
    polls = polls,
    prepare = admission,
    adb = adb,
    adbBuilds = AdbController.ReplacementBuilds(stagedBuildId, incumbentBuildId),
    released = { admission.released },
)

/**
 * The released supervisor drains when its worker exits after acknowledging the request, before either exact
 * build serves again, so the successor serving, or the incumbent serving after an acknowledgment, proves
 * the drain done. Without an acknowledgment the incumbent serving proves nothing: the request may still
 * await dispatch on its own socket (v1.0.5 main.c dispatches each socket independently), so only the
 * successor ends the wait early.
 */
private fun awaitReleasedDrain(
    probe: (AdbController.ReplacementBuilds) -> HelperReplacementProbe,
    pause: () -> Unit,
    polls: Int,
    builds: AdbController.ReplacementBuilds,
    acknowledged: Boolean,
) {
    repeat(polls) { attempt ->
        when ((probe(builds) as? HelperReplacementProbe.Settled)?.build) {
            HelperReplacementBuild.NEW -> return
            HelperReplacementBuild.OLD -> if (acknowledged) return
            null -> Unit
        }
        if (attempt + 1 < polls) pause()
    }
}

/**
 * The released helpers whose handoff was qualified are protocol minor 17 (v1.0.1 to v1.0.6, and the dev
 * builds between): recovery in-process with the open-listener drain. v1.0.0 (15) kept recovery in a
 * separate process, 16 lived one commit, and 18 onwards answer the capability query, so all keep serving.
 */
internal fun releasedRetirementLeavesAdbAsIs(
    identity: HelperIdentityStatus,
    listenerServesNetworkAdb: () -> Boolean,
): Boolean = (identity as? HelperIdentityStatus.Compatible)?.identity?.protocolMinor
    ?.let { it == RELEASED_PROTOCOL_MINOR } == true && listenerServesNetworkAdb()

private const val RELEASED_PROTOCOL_MINOR = 17
