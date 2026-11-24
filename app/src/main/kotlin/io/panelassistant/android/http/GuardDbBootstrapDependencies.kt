package io.panelassistant.android.http

import android.content.Context
import android.os.SystemClock
import io.panelassistant.android.Config
import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.CdpRelay
import io.panelassistant.android.control.RemoteDebugAuthorityResult
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.guardDbMaintenanceSecurityReady
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.util.GuardDbAppStaging
import io.panelassistant.android.util.GuardDbArmCoordinator
import io.panelassistant.android.util.GuardDbMaintenance
import io.panelassistant.android.util.guardDbSettingsAuthorityStore
import io.panelassistant.android.util.guardDbBootNonce
import io.panelassistant.android.util.guardDbSentinelStore
import io.panelassistant.android.util.guardDbTerminalRetirementStore
import io.panelassistant.android.util.inspectGuardDbCandidate
import io.ktor.server.plugins.origin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private const val GUARD_DB_ARM_RESPONSE_GRACE_MS = 500L

internal fun guardDbBootstrapDependencies(
    appContext: Context,
    config: Config,
    scope: CoroutineScope,
    pendingApks: PendingUploadStore,
    guardDbStaging: GuardDbAppStaging,
    remoteDebugOff: () -> Boolean = { AdbController(appContext, config).remoteDebugOff() },
): GuardDbBootstrapRouteDependencies = GuardDbBootstrapRouteDependencies(
    pendingUploads = pendingApks,
    staging = guardDbStaging,
    inspectPending = { file -> inspectGuardDbCandidate(appContext, file) },
    inspectInstalled = {
        inspectGuardDbCandidate(appContext, File(appContext.applicationInfo.sourceDir))
    },
    settingsAuthority = { origin ->
        guardDbSettingsAuthorityStore(appContext).materializeExact { write -> origin.runIfAdmitted(write) == true }
    },
    client = GuardDbMaintenance.client,
    sentinelStore = guardDbSentinelStore(appContext),
    bootNonce = ::guardDbBootNonce,
    monotonicMs = SystemClock::elapsedRealtime,
    httpPort = { config.httpPort },
    establishSecurityEpoch = { origin ->
        RemoteDebugSecurityTransitionGate.establishDebugOffAuthority(CdpRelay::proveAbsent, remoteDebugOff) { write ->
            origin.runIfAdmitted(write) == true
        }
    },
    securityReady = { expectedEpoch -> guardDbSecurityReady(expectedEpoch, remoteDebugOff) },
    commitSentinel = { expectedEpoch, sentinel, origin ->
        when (val authority = RemoteDebugSecurityTransitionGate.withEpoch(expectedEpoch) {
            if (sentinel.securityAuthorityEpoch != expectedEpoch || !guardDbSecurityReady(expectedEpoch, remoteDebugOff)) {
                return@withEpoch GuardDbSentinelCommit.SecurityRefused
            }
            val store = guardDbSentinelStore(appContext)
            val written = origin.runIfAdmitted { store.write(sentinel) } ?: return@withEpoch GuardDbSentinelCommit.RestRefused
            val load = store.load()
            if (written && load is io.panelassistant.android.util.GuardDbSentinelLoad.Valid &&
                load.sentinel == sentinel
            ) {
                GuardDbSentinelCommit.Committed(load)
            } else {
                GuardDbSentinelCommit.Failed(load)
            }
        }) {
            RemoteDebugAuthorityResult.Changed -> GuardDbSentinelCommit.SecurityRefused
            is RemoteDebugAuthorityResult.Value -> authority.value
        }
    },
    authorize = { call, operation, payload, summary ->
        authorizeSensitiveRequest(
            call = call,
            peer = call.request.origin.remoteAddress,
            operation = operation,
            payload = payload,
            summary = summary,
            broker = LocalApprovalBroker.instance,
        )
    },
    prepare = { manifest, schedule ->
        GuardDbArmCoordinator.prepare(
            appContext,
            manifest,
            schedule,
        )
    },
    contain = {
        scope.launch {
            delay(GUARD_DB_ARM_RESPONSE_GRACE_MS)
            appContext.stopService(
                android.content.Intent(appContext, io.panelassistant.android.PaneldService::class.java),
            )
            Thread {
                Thread.sleep(1_500L)
                io.panelassistant.android.GuardDbMaintenanceService.start(appContext)
            }.start()
        }
    },
    terminalRetirement = GuardDbTerminalRetirementRouteDependencies(
        client = GuardDbMaintenance.client,
        store = guardDbTerminalRetirementStore(appContext),
        establishSecurityEpoch = { origin ->
            RemoteDebugSecurityTransitionGate.establishDebugOffAuthority(CdpRelay::proveAbsent, remoteDebugOff) { write ->
                origin.runIfAdmitted(write) == true
            }
        },
        securityReady = { expectedEpoch -> guardDbSecurityReady(expectedEpoch, remoteDebugOff) },
        authorize = { call, operation, payload, summary ->
            authorizeSensitiveRequest(
                call = call,
                peer = call.request.origin.remoteAddress,
                operation = operation,
                payload = payload,
                summary = summary,
                broker = LocalApprovalBroker.instance,
            )
        },
    ),
)

/** The caller holds the transition gate and must only verify the epoch bound to approval. */
private fun guardDbSecurityReady(expectedEpoch: Long, remoteDebugOff: () -> Boolean): Boolean =
    guardDbMaintenanceSecurityReady(
        expectedEpoch = expectedEpoch,
        durableDebugOffEpoch = RemoteDebugSecurityTransitionGate::debugOffAuthorityEpoch,
        relayAbsent = CdpRelay::proveAbsent,
        remoteDebugOff = remoteDebugOff,
    )
