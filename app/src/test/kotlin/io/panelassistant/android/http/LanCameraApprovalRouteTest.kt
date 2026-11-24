package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.testsupport.PanelRuntimeRig
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class LanCameraApprovalRouteTest : PanelRuntimeRig() {
    @Test fun turningRestOffRevokesAWaitingLanCameraCommand() = exerciseRevocation(reenableRest = false)

    @Test fun reenablingRestDoesNotRestoreAPreviousLanCameraCommand() = exerciseRevocation(reenableRest = true)

    @Test fun closingVisitWithdrawsAnApprovalThatHasNotReachedTheSocket() = withFullReadServer { config, fixture ->
        val peer = "192.168.52.11"
        enableManagedRest(config, peer)
        val runtime = rig(sharedConfig = config, hasCamera = true)
        val closed = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Pair<String, () -> Unit>>()
        fixture.useDoor(object : ManageDoor by runtime.commands {
            override fun submit(command: PanelAssistantCommand, origin: CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) {
                runtime.commands.submit(command, origin) { result ->
                    if (result is PanelAssistantCommandResult.ApprovalPending) {
                        held.complete(result.approvalId to { done(result) })
                    } else {
                        held.completeExceptionally(AssertionError("Expected a camera approval, got $result"))
                    }
                }
            }

            override fun closeOrigin(origin: CommandOrigin) {
                runtime.commands.closeOrigin(origin)
                closed.complete(Unit)
            }
        })
        val broker = LocalApprovalBroker.instance
        var approvalId: String? = null
        try {
            testApplication {
                application { fixture.server.mount(this) { peer } }
                val browser = createClient { install(WebSockets) }
                browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                    outgoing.send(cameraRequest("disconnect"))
                    approvalId = withTimeout(10_000) { held.await().first }
                    assertEquals(ApprovalBroker.State.PENDING, broker.state(requireNotNull(approvalId)))
                }
                withTimeout(10_000) { closed.await() }
                held.await().second()
                assertEquals(ApprovalBroker.State.ABSENT, broker.state(requireNotNull(approvalId)))
                assertFalse(config.cameraEnabled)
            }
        } finally {
            approvalId?.let(broker::deny)
            runtime.close()
        }
    }

    private fun enableManagedRest(config: Config, peer: String) {
        val key = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
        assertTrue(config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), InetAddress.getByName(peer), key,
        ))
        restSetting(config, true)
    }

    private fun cameraRequest(id: String) = Frame.Text(
        JSONObject().put("kind", "command").put("command_id", id)
            .put("channel", "camera_enabled").put("value", true).toString(),
    )

    private fun exerciseRevocation(reenableRest: Boolean) = withFullReadServer { config, fixture ->
        val peer = "192.168.52.11"
        enableManagedRest(config, peer)
        val runtime = rig(sharedConfig = config, hasCamera = true)
        fixture.useDoor(runtime.commands)
        val broker = LocalApprovalBroker.instance
        val approvalIds = mutableListOf<String>()
        try {
            testApplication {
                application { fixture.server.mount(this) { peer } }
                val browser = createClient { install(WebSockets) }
                browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                    suspend fun receive(id: String): JSONObject = withTimeout(10_000) {
                        var answer: JSONObject
                        do {
                            answer = JSONObject((incoming.receive() as Frame.Text).readText())
                        } while (answer.optString("command_id") != id)
                        answer
                    }

                    suspend fun requestCamera(id: String): String {
                        outgoing.send(cameraRequest(id))
                        val pending = receive(id)
                        assertEquals("pending_approval", pending.optString("outcome"), pending.toString())
                        assertTrue(pending.optBoolean("interim"), pending.toString())
                        return pending.getJSONObject("result").getString("approval_id").also(approvalIds::add)
                    }

                    val previous = requestCamera("before-opt-out")
                    restSetting(config, false)
                    if (reenableRest) restSetting(config, true)
                    broker.approve(previous)
                    val refused = receive("before-opt-out")
                    assertEquals("refused", refused.optString("outcome"), refused.toString())
                    assertEquals(403, refused.optInt("status"), refused.toString())
                    assertFalse(config.cameraEnabled)

                    if (!reenableRest) restSetting(config, true)
                    val fresh = requestCamera("after-opt-in")
                    assertTrue(fresh != previous)
                    assertTrue(broker.approve(fresh))
                    assertEquals("applied", receive("after-opt-in").getString("outcome"))
                    assertTrue(config.cameraEnabled)
                }
            }
        } finally {
            approvalIds.forEach { broker.deny(it) }
            runtime.close()
        }
    }

    private fun restSetting(config: Config, enabled: Boolean) =
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), enabled.toString()))
}
