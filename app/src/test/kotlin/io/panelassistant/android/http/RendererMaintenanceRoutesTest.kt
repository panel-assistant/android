package io.panelassistant.android.http

import io.panelassistant.android.ManageTable
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.CompanionDb
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RendererMaintenanceRoutesTest {
    @Test fun `renderer maintenance reaches its owner on the first request with an old mode preference`() {
        var repairs = 0
        var repairAdmitted = true
        PaneldServerHttpFixture(repairCompanionUrl = { repairs++; repairAdmitted }).use { fixture ->
            assertNotNull(fixture.clearStorageGate.claim())
            fixture.values["device_local_hardened_security"] = true
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = "192.168.1.25"
                    }
                    fixture.mount(this)
                }
                val clearPath = "/api/v1/dashboard/clear-storage"
                val repairPath = "/api/v1/companion/repair-url"
                for (path in listOf(clearPath, repairPath)) {
                    val foreign = client.post(path) { header(HttpHeaders.Origin, "http://elsewhere.example") }
                    assertEquals(HttpStatusCode.Forbidden, foreign.status)
                }
                assertEquals(0, repairs)
                assertTrue(fixture.companionCache.ageMs() < Long.MAX_VALUE)

                val clear = client.post(clearPath)
                assertEquals(HttpStatusCode.Conflict, clear.status)
                assertEquals("""{"status":"busy"}""", clear.bodyAsText())

                val repaired = client.post(repairPath)
                assertEquals(HttpStatusCode.OK, repaired.status)
                assertEquals("""{"status":"started"}""", repaired.bodyAsText())
                assertEquals(1, repairs)
                assertEquals(Long.MAX_VALUE, fixture.companionCache.ageMs())

                fixture.companionCache.set(CompanionDb.ServerObservation.EMPTY)
                repairAdmitted = false
                val busy = client.post(repairPath)
                assertEquals(HttpStatusCode.OK, busy.status)
                assertEquals("""{"status":"busy"}""", busy.bodyAsText())
                assertEquals(2, repairs)
                assertTrue(fixture.companionCache.ageMs() < Long.MAX_VALUE)
            }
        }
    }

    @Test fun `Visit storage clear queued on the main thread loses authority after REST opt-out`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            activateManagedRestPolicy(config)
            val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
            assertTrue(config.commitRaw(restApi, "true"))
            val posted = java.util.concurrent.LinkedBlockingQueue<Runnable>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            var storageClears = 0
            try {
                testApplication {
                    application {
                        routing {
                            val table = ManageTable()
                            serveOperations(table)
                            route("/api/v1") {
                                rendererMaintenanceRoutes(
                                    fixture.context, config, SystemController(FakeSystemEnv(), isDeviceSecure = { false }),
                                    scope, fixture.clearStorageGate, isStopping = { false },
                                    onRepairCompanionUrl = { error("Unexpected Companion repair") },
                                    invalidateCompanionObservation = {},
                                    postStorageClear = posted::offer,
                                    clearStorage = { storageClears++ },
                                )
                            }
                            val door = tableDoor(table)
                            stubRoutes(
                                { door }, StubBlobs(), health = { "health" }, diag = { "diag" },
                                restApiOff = { config.restApiAuthorization().off },
                                directPeer = { "192.0.2.10" },
                                observeRestApi = { changed ->
                                    val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> changed() }
                                    config.registerChangeListener(listener)
                                    AutoCloseable { config.unregisterChangeListener(listener) }
                                },
                            )
                        }
                    }
                    createClient { install(WebSockets) }.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                        suspend fun scheduleClear(id: String) {
                            send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id)
                                .put("op", "dashboard.clear_storage").toString()))
                            val reply = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                            assertEquals(id, reply.getString("command_id"))
                            assertEquals(reply.toString(), "applied", reply.getString("outcome"))
                        }
                        scheduleClear("old-clear")
                        assertTrue(config.commitRaw(restApi, "false"))
                        assertTrue(config.commitRaw(restApi, "true"))
                        posted.remove().run()
                        assertEquals(0, storageClears)

                        scheduleClear("fresh-clear")
                        posted.remove().run()
                        assertEquals(1, storageClears)
                    }
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun `clear storage is unavailable when the service is stopping`() {
        PaneldServerHttpFixture(stopping = true).use { fixture ->
            fixture.clearStorageGate.close()
            testApplication {
                application { fixture.mount(this) }
                val stopped = client.post("/api/v1/dashboard/clear-storage")
                assertEquals(HttpStatusCode.ServiceUnavailable, stopped.status)
                assertEquals("""{"status":"busy"}""", stopped.bodyAsText())
            }
        }
    }
}
