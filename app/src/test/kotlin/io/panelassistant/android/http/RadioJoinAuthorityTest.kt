package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.routing.route
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.ManageTable
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.ZigbeeHealthSnapshot
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.HELPER_ZIGBEE_DIRECTORY
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.testsupport.PanelRuntimeRig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class RadioJoinAuthorityTest : PanelRuntimeRig() {
    @Test fun `queued Visit join loses its actuator when REST is turned off and back on`() {
        val active = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = AtomicReference<Thread>()
        val writes = AtomicInteger()
        val retries = AtomicInteger()
        val root = FakeRootShell(onRun = {
            if (writes.incrementAndGet() == 1) {
                worker.set(Thread.currentThread())
                active.countDown()
                check(release.await(15, TimeUnit.SECONDS)) { "The test did not release the radio actuator" }
            }
        })
        val daemon = object : Daemon by FakeDaemon() {
            override fun zigbeeState() = HelperZigbeeState(setOf("guard_process.sh", "run.sh", "zgateway", "mosquitto"), true, false, null)
            override fun zigbeeRole() = "Coordinator"
        }
        val table = ManageTable()
        val rig = rig(
            manageTable = table,
            onZigbeeExplicitRetry = { retries.incrementAndGet() },
            zigbeeController = ZigbeeController(fakeProfile(zigbeeGatewayDir = HELPER_ZIGBEE_DIRECTORY), root, daemon),
        )
        try {
            val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
            activateManagedRestPolicy(rig.config)
            assertTrue(rig.config.commitRaw(restApi, "true"))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "zigbee_router", "ON"))
            assertTrue("the native router action reached the actuator", active.await(5, TimeUnit.SECONDS))

            testApplication {
                application {
                    paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                        serveOperations(table)
                        stubRoutes(
                            door = { rig.commands }, blobs = StubBlobs(),
                            health = { "health\n" }, diag = { "diag\n" },
                            restApiOff = { rig.config.restApiAuthorization().off },
                            directPeer = { "192.0.2.5" },
                            observeRestApi = rig.config::observeRestApiOptOut,
                            serializeAdmission = rig.config::synchronizedTransaction,
                        )
                        route("/api/v1") {
                            radioRoutes(
                                status = { ZigbeeHealthSnapshot() },
                                configured = { rig.config.zigbeeRouterConfigured },
                                enabled = { rig.config.zigbeeRouterEnabled },
                                join = rig.commands::requestZigbeeJoin,
                            )
                        }
                    }
                }
                val socket = createClient { install(WebSockets) }
                socket.webSocket("/ui") {
                    assertEquals("started", join("before-opt-out"))
                    assertTrue(rig.config.commitRaw(restApi, "false"))
                    assertTrue(rig.config.restApiAuthorization().off)
                    assertTrue(rig.config.commitRaw(restApi, "true"))
                    assertFalse(rig.config.restApiAuthorization().off)

                    release.countDown()
                    // The fake hardware waits with a timeout. The worker only waits without one
                    // once it has finished the active operation and handled the queued join.
                    withTimeout(5_000) {
                        while (worker.get().state != Thread.State.WAITING) delay(1)
                    }
                    assertEquals("the queued Visit did not write to the radio", 1, writes.get())
                    assertEquals("the queued Visit did not reset radio health", 1, retries.get())

                    assertEquals("started", join("after-opt-in"))
                    withTimeout(5_000) {
                        while (writes.get() == 1) delay(1)
                    }
                    assertEquals(2, writes.get())
                    assertEquals(2, retries.get())
                }
            }
        } finally {
            release.countDown()
            rig.close()
        }
    }

    private suspend fun DefaultClientWebSocketSession.join(id: String): String {
        send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id).put("op", "radio.join").toString()))
        return withTimeout(5_000) {
            val reply = JSONObject((incoming.receive() as Frame.Text).readText())
            assertEquals(id, reply.getString("command_id"))
            assertEquals("applied", reply.getString("outcome"))
            reply.getJSONObject("result").getString("status")
        }
    }
}
