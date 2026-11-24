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
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.stableOwner
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LanSettingsCommitRouteTest {
    @Test
    fun restoringRestDoesNotResurrectAVisitSettingsSaveWaitingForSourceValidation() =
        withFullReadServer { config, fixture ->
            val validating = CompletableDeferred<Unit>()
            val releaseValidation = CompletableDeferred<Unit>()
            val validation = object : AutoBrightnessHttpApi by AutoBrightnessHttpApi.UNAVAILABLE {
                override suspend fun validateHaSource(entityId: String): AutoBrightnessHttpValidation {
                    val owner = config.haAuthSnapshot().stableOwner()
                    validating.complete(Unit)
                    releaseValidation.await()
                    return AutoBrightnessHttpValidation(AutoBrightnessHttpAction.ok(), owner)
                }
            }
            PaneldServer::class.java.getDeclaredField("autoBrightnessHttpApi").apply {
                isAccessible = true
                set(fixture.server, validation)
            }
            val key = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
            assertTrue(config.recordRestApiSession(
                listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), peer = null, fallbackKey = key,
            ))
            val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
            assertTrue(config.commitRaw(restApi, "true"))
            val beforeName = config.friendlyName
            val beforeSource = config.autoBrightnessHaEntity

            testApplication {
                application { fixture.server.mount(this) { "192.168.50.20" } }
                createClient { install(WebSockets) }.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                    val settings = JSONObject().put("kind", "manage").put("command_id", "configure")
                        .put("op", "settings").put("args", JSONObject()
                            .put("friendly_name", "Deferred Visit save")
                            .put("auto_brightness_ha_entity", "sensor.ambient_light"))
                    send(Frame.Text(settings.toString()))
                    try {
                        withTimeout(5_000) { validating.await() }
                        assertTrue(config.commitRaw(restApi, "false"))
                        assertTrue(config.commitRaw(restApi, "true"))
                    } finally {
                        releaseValidation.complete(Unit)
                    }

                    val refused = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                    assertEquals("configure", refused.getString("command_id"))
                    assertEquals(403, refused.optInt("status"), refused.toString())
                    assertEquals("rest_api_off", refused.getJSONObject("result").getString("error"))
                    assertEquals(beforeName, config.friendlyName)
                    assertEquals(beforeSource, config.autoBrightnessHaEntity)
                }
            }
        }
}
