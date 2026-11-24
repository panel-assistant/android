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
import io.panelassistant.android.ManageBlobs
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.ManageReply
import io.panelassistant.android.assist.LastCommand
import io.panelassistant.android.assist.VoiceDiagnosticsControl
import io.panelassistant.android.assist.VoiceDiagnosticsSnapshot
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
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

class LanNamedReplyRouteTest {
    @Test fun aCompletedVoiceReadCannotDiscloseAfterRestOptOut() = exerciseRevocation(reenable = false)

    @Test fun optInDoesNotPermitAnOldVoiceReply() = exerciseRevocation(reenable = true)

    private fun exerciseRevocation(reenable: Boolean) = withFullReadServer { config, fixture ->
        val lan = "192.168.50.20"
        val key = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
        assertTrue(config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), InetAddress.getByName(lan), key,
        ))
        setRest(config, true)
        val observations = fixture.server.javaClass.getDeclaredField("managementObservations").run {
            isAccessible = true
            get(fixture.server) as ManagementObservations
        }
        val prior = requireNotNull(observations.snapCache.peek())
        observations.snapCache.set(ManagementSnapshot(
            prior.facts, prior.live, prior.caps.copy(microphone = MicrophonePresence.PROVEN),
            prior.capabilityRows, prior.privilege, prior.densityCur, prior.densityBase,
            prior.fontScale, prior.wifiChronic,
        ))
        val spoken = "test voice transcript"
        val diagnostics = object : VoiceDiagnosticsControl {
            override fun diagnostics() = VoiceDiagnosticsSnapshot.EMPTY.copy(
                lastCommand = LastCommand(1L, null, null, spoken, null, "replied", null, null),
            )
            override fun diagnosticsAction(action: String, sessionId: String, admit: () -> Boolean) = error("Unexpected tuning action")
        }
        fixture.server.javaClass.getDeclaredField("voiceDiagnostics").apply {
            isAccessible = true
            set(fixture.server, diagnostics)
        }

        fixture.server.javaClass.getDeclaredField("voiceMicrophone").apply {
            isAccessible = true
            set(fixture.server, { null })
        }

        val held = CompletableDeferred<Pair<ManageReply, () -> Unit>>()
        val dispatch = fixture.door
        fixture.useDoor(object : ManageDoor by dispatch {
            override fun manage(
                commandId: String,
                op: String,
                args: JSONObject,
                origin: CommandOrigin,
                blobs: ManageBlobs?,
                done: (ManageReply) -> Unit,
            ) = dispatch.manage(commandId, op, args, origin, blobs) { reply ->
                if (commandId == "before-opt-out") held.complete(reply to { done(reply) })
                else done(reply)
            }
        })

        testApplication {
            application { fixture.server.mount(this) { lan } }
            val browser = createClient { install(WebSockets) }
            browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                suspend fun ask(id: String) {
                    outgoing.send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id)
                        .put("op", "voice.diagnostics").toString()))
                }

                suspend fun receive(id: String): JSONObject = withTimeout(10_000) {
                    JSONObject((incoming.receive() as Frame.Text).readText()).also {
                        assertEquals(id, it.optString("command_id"), it.toString())
                    }
                }

                ask("before-opt-out")
                val (reply, release) = withTimeout(10_000) { held.await() }
                assertEquals(spoken, (reply.result as? JSONObject)?.optJSONObject("last_command")?.optString("heard"), reply.toString())
                setRest(config, false)
                if (reenable) setRest(config, true)
                release()

                val denied = receive("before-opt-out")
                assertEquals(403, denied.optInt("status"), denied.toString())
                assertEquals("rest_api_off", denied.getJSONObject("result").getString("error"))
                assertFalse(denied.toString().contains(spoken))

                if (!reenable) setRest(config, true)
                ask("after-opt-in")
                assertEquals(spoken, receive("after-opt-in").getJSONObject("result")
                    .getJSONObject("last_command").getString("heard"))
            }
        }
    }

    private fun setRest(config: Config, enabled: Boolean) =
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), enabled.toString()))
}
