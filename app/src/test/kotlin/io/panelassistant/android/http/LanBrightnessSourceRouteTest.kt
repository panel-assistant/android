package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.AutoBrightnessController
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.ManualBrightnessAuthority
import io.panelassistant.android.control.ManualBrightnessPreferenceRecord
import io.panelassistant.android.control.ManualBrightnessPreferenceStore
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.sensors.HaAmbientLuxSubscriber
import io.panelassistant.android.sensors.HaAmbientTransport
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.sensors.HaExactEntityStreamOwner
import io.panelassistant.android.sensors.KtorHaExactEntityStreamTransport
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.stableOwner
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LanBrightnessSourceRouteTest {
    @Test fun aVisitSourceSaveWaitingForHomeAssistantLosesAuthorityOnRestOptOut() =
        withFullReadServer { config, fixture ->
            val oldSource = "sensor.previous_light"
            val newSource = "sensor.ambient_light"
            assertTrue(config.applyBatch {
                assertTrue(config.setHaConnection("http://homeassistant.example", "fixture-token"))
                config.setAutoBrightnessHaEntity(oldSource)
            })
            activateManagedRestPolicy(config)
            val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
            assertTrue(config.commitRaw(restApi, "true"))
            val validating = CompletableDeferred<Unit>()
            val finishValidation = CompletableDeferred<Unit>()
            val transport = object : HaAmbientTransport {
                override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject {
                    assertEquals(newSource, entityId)
                    validating.complete(Unit)
                    finishValidation.await()
                    return JSONObject().put("entity_id", entityId).put("state", "42")
                        .put("attributes", JSONObject().put("device_class", "illuminance").put("unit_of_measurement", "lx"))
                }

                override suspend fun config(baseUrl: String, accessToken: String): JSONObject =
                    error("Unexpected Home Assistant config read")
            }
            val auth = HaApiSessionProvider {
                val snapshot = config.haAuthSnapshot()
                HaApiSession(snapshot.url, snapshot.accessToken, owner = snapshot.stableOwner())
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val preference = ManualBrightnessAuthority(object : ManualBrightnessPreferenceStore {
                override fun load(): ManualBrightnessPreferenceRecord? = null
                override fun save(record: ManualBrightnessPreferenceRecord) = Unit
                override fun clear() = Unit
            }, wallClockMs = System::currentTimeMillis, elapsedRealtimeMs = { 0L }, bootCount = { 1 })
            val refreshes = AtomicInteger()
            try {
                HaExactEntityStreamOwner(scope, auth, KtorHaExactEntityStreamTransport(transport)).use { stream ->
                    HaAmbientLuxSubscriber(scope, auth, transport, stream, onSample = {}).use { subscriber ->
                        AutoBrightnessController(
                            fixture.context, BrightnessController(fixture.context, FakeDaemon()), config,
                            preference = preference,
                        ).use { controller ->
                            val api = ServiceAutoBrightnessHttpApi(
                                { config }, { controller }, { error("Source saves do not read the panel sensor") },
                                { subscriber }, { refreshes.incrementAndGet() },
                            )
                            PaneldServer::class.java.getDeclaredField("autoBrightnessHttpApi").apply {
                                isAccessible = true
                                set(fixture.server, api)
                            }

                            testApplication {
                                application { fixture.server.mount(this) { "192.168.50.20" } }
                                createClient { install(WebSockets) }.webSocket("/ui", request = {
                                    header(HttpHeaders.Host, "localhost")
                                }) {
                                    suspend fun save(id: String, entity: Any) = send(Frame.Text(JSONObject()
                                        .put("kind", "manage").put("command_id", id).put("op", "auto_brightness.source")
                                        .put("args", JSONObject().put("entity_id", entity)).toString()))

                                    suspend fun reply(id: String) = withTimeout(5_000L) {
                                        JSONObject((incoming.receive() as Frame.Text).readText()).also {
                                            assertEquals(id, it.getString("command_id"))
                                        }
                                    }

                                    save("pending", newSource)
                                    try {
                                        withTimeout(5_000L) { validating.await() }
                                        assertTrue(config.commitRaw(restApi, "false"))
                                        assertTrue(config.commitRaw(restApi, "true"))
                                    } finally {
                                        finishValidation.complete(Unit)
                                    }

                                    val refused = reply("pending")
                                    assertEquals(oldSource, config.autoBrightnessHaEntity)
                                    assertEquals(0, refreshes.get())
                                    assertEquals(403, refused.optInt("status"), refused.toString())
                                    assertEquals("rest_api_off", refused.getJSONObject("result").getString("error"))

                                    save("new", newSource)
                                    assertTrue(reply("new").getJSONObject("result").getBoolean("ok"))
                                    assertEquals(newSource, config.autoBrightnessHaEntity)
                                    save("clear", JSONObject.NULL)
                                    assertTrue(reply("clear").getJSONObject("result").getBoolean("ok"))
                                    assertEquals("", config.autoBrightnessHaEntity)
                                    assertEquals(2, refreshes.get())
                                }
                            }
                        }
                    }
                }
            } finally {
                scope.cancel()
            }
        }
}
