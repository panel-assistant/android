package io.panelassistant.android.panelassistant

import io.panelassistant.android.security.ApprovalBroker
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.AudioPlayer
import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionFailure
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.control.ManagedNetworkAdb
import io.panelassistant.android.configOwnerRefreshPlan
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelAssistantTransportDemand
import io.panelassistant.android.serviceConfigurationListener
import io.panelassistant.android.http.PaneldServerHttpFixture
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.media.AudioPlaybackRunFactory
import io.panelassistant.android.media.NotificationAudioRoute
import io.panelassistant.android.media.PanelMediaCommand
import io.panelassistant.android.media.PanelMediaPlayer
import io.panelassistant.android.media.VoiceStreamEnd
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.sensors.HaAuthenticationException
import io.panelassistant.android.util.HaTransportEvidence
import io.panelassistant.android.util.HaTransportFault
import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleCoordinator
import io.panelassistant.android.sensors.HaLifecycleRuntime
import io.panelassistant.android.sensors.HaLifecycleNotice
import io.panelassistant.android.sensors.HaLifecyclePhase
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.HaLifecycleState
import io.panelassistant.android.util.ServiceRestartBarrier
import io.panelassistant.android.util.ServiceRuntimeOwner
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
/** Certificate recovery: when a refused Home Assistant certificate may reopen the managed ADB lease. */
class PanelAssistantCertificateRecoveryTest : PanelAssistantTransportOwnerFixtures() {
    @Test fun aCertificateRefusalReopensTheLeaseAtFiveMinutesAndAnAcceptedSessionClosesIt() = runTest {
        for (routeProofFails in listOf(true, false)) {
            val lease = RecoveryLeaseEndpoint()
            var healthy = true
            val (management, connection) = certificateRecoveryRig(lease, healthy = { healthy })
            var blocked = false
            val harness = harness(connection, management = management, repeating = {
                if (blocked) throw SSLHandshakeException("trust refused").apply {
                    initCause(CertificateException("certificate rejected"))
                }
                certificateRecoveryHello()
            })
            harness.session = {
                if (blocked && routeProofFails) {
                    failedCertificateRecoverySession(OWNER)
                } else {
                    HaApiSession(OWNER.url, "token", owner = OWNER, route = HaConnectionRoute(OWNER, OWNER.url, 0))
                }
            }
            try {
                harness.owner.replaceDemand(DEMAND)
                runCurrent()
                assertTrue(lease.state().managed)
                blocked = true
                connection.inbound.close()
                runCurrent()

                advanceTimeBy(LocalAdbRuntime.CERTIFICATE_RECOVERY_AFTER_MS - 1)
                runCurrent()
                assertEquals(PanelAssistantTransportPhase.WAITING, harness.owner.facts().phase)
                assertEquals("certificate_untrusted", harness.owner.facts().refusal)
                assertTrue("lease is still closed before the deadline", lease.state().managed)
                advanceTimeBy(1)
                runCurrent()
                assertTrue("certificate refusal opens the native recovery hold", lease.state().recoveryHold)
                assertFalse("certificate delivery leaves the owner controls available", ManagedNetworkAdb.panelAssistantHold)
                advanceTimeBy(60_000)
                runCurrent()
                assertTrue("background renewal leaves the recovery hold open", lease.state().recoveryHold)

                blocked = false
                healthy = !routeProofFails
                harness.owner.nudge()
                runCurrent()
                assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
                assertEquals(null, harness.owner.facts().refusal)
                if (!healthy) {
                    assertTrue("the hold stays open while the lease route is unhealthy", lease.state().recoveryHold)
                    healthy = true
                    advanceTimeBy(30_000)
                    runCurrent()
                }
                assertEquals(LocalAdbState(true, false), lease.state())
            } finally {
                harness.owner.close()
                runCurrent()
                clearRecoveryLeaseStatus()
            }
        }
    }

    @Test fun certificateRefusalKeepsRenewingTheOrdinaryLeaseWithoutARecoveryGrant() = runTest {
        for ((grant, key) in listOf(null to certificateFallbackKey, "true" to certificateFallbackKey, true to null)) {
            val lease = RecoveryLeaseEndpoint()
            val (management, _) = certificateRecoveryRig(lease)
            val connection = certificateRecoveryHello(grant, key)
            val harness = harness(connection, management = management)
            try {
                harness.owner.replaceDemand(DEMAND)
                runCurrent()
                assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
                assertTrue(lease.state().managed)

                harness.session = { failedCertificateRecoverySession(OWNER) }
                connection.inbound.close()
                runCurrent()
                advanceTimeBy(LocalAdbRuntime.CERTIFICATE_RECOVERY_AFTER_MS - 1)
                val beatsBeforeDeadline = lease.beats
                advanceTimeBy(60_001)
                runCurrent()

                assertEquals("certificate_untrusted", harness.owner.facts().refusal)
                assertEquals(LocalAdbState(true, false), lease.state())
                assertTrue("the ordinary lease continues renewing", lease.beats > beatsBeforeDeadline)
            } finally {
                harness.owner.close()
                runCurrent()
                clearRecoveryLeaseStatus()
            }
        }
    }

    @Test fun onlyACurrentCertificateRefusalMayReopenTheLease() = runTest {
        val controls = listOf(
            "ordinary failure", "sibling failure", "retired at submit",
            "route retired at submit", "new owner", "new server",
        )
        for (control in controls) {
            val lease = RecoveryLeaseEndpoint()
            val (management, connection) = certificateRecoveryRig(lease)
            val harness = harness(connection, management = management)
            try {
                harness.owner.replaceDemand(DEMAND)
                runCurrent()
                assertTrue(lease.state().managed)
                val replacement = when (control) {
                    "new owner" -> OWNER.copy(refreshToken = "different")
                    "new server" -> OWNER.copy(url = "https://other-ha.example")
                    else -> null
                }
                harness.session = {
                    val fault = if (control == "ordinary failure") HaTransportFault.DNS else HaTransportFault.TLS_TRUST
                    val owner = replacement ?: OWNER
                    val failedUrl = if (control == "sibling failure") "https://sibling.example" else owner.url
                    failedCertificateRecoverySession(owner, failedUrl, fault)
                }
                connection.inbound.close()
                runCurrent()
                advanceTimeBy(LocalAdbRuntime.CERTIFICATE_RECOVERY_AFTER_MS - 1)
                if (control == "retired at submit") lease.beforeRecoverySubmit = { harness.owner.replaceDemand(null) }
                if (control == "route retired at submit") lease.beforeRecoverySubmit = { harness.routeCurrent = false }
                if (replacement != null) harness.owner.replaceDemand(DEMAND.copy(credential = replacement))

                advanceTimeBy(60_001)
                runCurrent()
                assertEquals(control, LocalAdbState(true, false), lease.state())
            } finally {
                harness.owner.close()
                runCurrent()
                clearRecoveryLeaseStatus()
            }
        }
    }

    private fun failedCertificateRecoverySession(
        owner: HaAuthOwner,
        failedUrl: String = owner.url,
        fault: HaTransportFault = HaTransportFault.TLS_TRUST,
    ): HaApiSession {
        val evidence = HaTransportEvidence(fault)
        val failure = HaConnectionFailure(HaConnectionRoute(owner, owner.url, 0), failedUrl, evidence)
        return HaApiSession(owner.url, null, transientEvidence = evidence, connectionFailure = failure)
    }

    private fun TestScope.certificateRecoveryRig(
        lease: RecoveryLeaseEndpoint,
        healthy: suspend () -> Boolean = { true },
    ): Pair<PanelAssistantManagement, FakeConnection> {
        val runtime = LocalAdbRuntime(
            backgroundScope, lease, { JSONObject() }, { false },
            StandardTestDispatcher(testScheduler), { it() }, monotonicMs = { testScheduler.currentTime },
            keepOff = { true }, healthy = healthy,
        )
        val management = object : PanelAssistantManagement by FakeManagement() {
            override val localAdb: PanelAssistantLocalAdb = runtime
        }
        return management to certificateRecoveryHello()
    }

    private val certificateFallbackKey by lazy {
        java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
    }

    private fun certificateRecoveryHello(grant: Any? = true, key: String? = certificateFallbackKey) =
        FakeConnection(Ha.accepting(
            capabilities = listOf("management", "local_adb", "rest_api_optional"),
            restApiFallbackKey = key,
            entryId = "pa-entry",
            certificateRecovery = grant,
        ))

    private class RecoveryLeaseEndpoint : LocalAdbEndpoint {
        private var status = LocalAdbState(false, false)
        var beats = 0
            private set
        var beforeRecoverySubmit: () -> Unit = {}
        override fun state() = status
        override fun arm(nonce: String): Boolean {
            status = LocalAdbState(true, false)
            return true
        }
        override fun beat(nonce: String): Boolean {
            beats++
            return status.managed
        }
        override fun recover(nonce: String, submit: (() -> Unit) -> Boolean): Boolean {
            beforeRecoverySubmit()
            return submit { status = LocalAdbState(false, true) }
        }
        override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? =
            error("certificate recovery does not execute a shell command")
    }

    private fun clearRecoveryLeaseStatus() {
        ManagedNetworkAdb.managed = false
        ManagedNetworkAdb.recoveryHold = false
        ManagedNetworkAdb.panelAssistantHold = false
    }
}
