package io.panelassistant.android.http

import io.panelassistant.android.Config
import io.panelassistant.android.assist.AssistPipelineDirectory
import io.panelassistant.android.assist.CentralVoice
import io.panelassistant.android.assist.EffectiveVoice
import io.panelassistant.android.assist.VoiceTestTrigger
import io.panelassistant.android.assist.wakeword.WakeWordCatalog
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneStatus
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsRevision
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Every writer of the three voice settings Panel Assistant can set for every panel, through its production entry
 * point, with and without a central record: a write that would change one is refused `managed_centrally` while a
 * record is held, and behaves as it always has otherwise. Writers that restore the panel's own values (a settings
 * import, a revision restore) are not refused: they store the panel's own values, which the record keeps out of
 * effect. Profiles and their defaults set none of the three keys (ProfileValidator), so they have no row here.
 */
class CentralVoiceWritersTest {
    @get:Rule val folder = TemporaryFolder()

    private val central = CentralVoice(listOf("okay_nabu", "nocturna"), mapOf("nocturna" to "central-pipeline"), true)

    private fun seedOwn(config: Config) {
        assertTrue(config.applyBatch {
            config.setRaw(requireNotNull(SettingsRegistry.spec("voice_wake_words")), """["alexa"]""")
            config.setRaw(requireNotNull(SettingsRegistry.spec("voice_pipelines")), """{"alexa":"own-pipeline"}""")
            config.setRaw(requireNotNull(SettingsRegistry.spec("voice_stop_word")), "false")
        })
    }

    private fun holdCentral(config: Config) = assertTrue(
        PanelAssistantSharedSettingsStore.of(config).record(PanelAssistantSharedSettingsRevision("rev", 1), emptyMap(), voice = central),
    )

    private fun own(config: Config) = CentralVoice.KEYS.associateWith { CentralVoice.ownValue(config, it) }

    private val seeded = mapOf(
        "voice_wake_words" to """["alexa"]""", "voice_pipelines" to """{"alexa":"own-pipeline"}""", "voice_stop_word" to "false",
    )

    /** One Configure save; the status and, for a refusal, the error and the keys it names. */
    private fun configurePost(config: Config, server: PaneldServer, posted: Map<String, String>): Triple<HttpStatusCode, String?, List<String>> {
        var result: Triple<HttpStatusCode, String?, List<String>>? = null
        testApplication {
            application { routing { route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } } } }
            val response = client.submitForm("/api/v1/config", Parameters.build { posted.forEach { (k, v) -> append(k, v) } }) {
                accept(ContentType.Application.Json)
            }
            val body = runCatching { JSONObject(response.bodyAsText()) }.getOrNull()
            result = Triple(
                response.status,
                body?.optString("error")?.takeIf { it.isNotEmpty() },
                body?.optJSONArray("rejected")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(),
            )
        }
        return requireNotNull(result)
    }

    @Test fun `a Configure save that changes a central setting is refused and one that repeats them is not`() =
        withRouteConfig { config, _, server, _ ->
            seedOwn(config)
            holdCentral(config)
            val table = listOf(
                mapOf("voice_wake_words" to """["hey_jarvis"]""") to listOf("voice_wake_words"),
                mapOf("voice_pipelines" to """{"alexa":"other"}""") to listOf("voice_pipelines"),
                mapOf("voice_stop_word" to "true") to listOf("voice_stop_word"),
                mapOf("voice_wake_words" to "[]", "voice_stop_word" to "true", "friendly_name" to "Renamed") to
                    listOf("voice_wake_words", "voice_stop_word"),
            )
            for ((posted, refused) in table) {
                assertEquals(Triple(HttpStatusCode.Conflict, "managed_centrally", refused), configurePost(config, server, posted), posted.toString())
            }
            assertEquals(seeded, own(config))
            assertEquals("Contract panel", config.friendlyName)

            // The form posts every field: the panel's own values, unchanged, beside a real change, and the
            // per-panel voice settings, which stay the panel's own.
            val saved = configurePost(config, server, seeded + mapOf("friendly_name" to "Renamed", "voice_sensitivity" to "high"))
            assertEquals(HttpStatusCode.OK, saved.first)
            assertEquals("Renamed", config.friendlyName)
            assertEquals("high", config.voiceSensitivity)
            assertEquals(seeded, own(config))
            assertEquals("""["okay_nabu","nocturna"]""", EffectiveVoice.of(config).wakeWords)
        }

    @Test fun `without a central record a Configure save writes the voice settings as before`() =
        withRouteConfig { config, _, server, _ ->
            seedOwn(config)
            val posted = mapOf("voice_wake_words" to """["hey_jarvis"]""", "voice_pipelines" to """{"hey_jarvis":"p"}""", "voice_stop_word" to "true")
            assertEquals(HttpStatusCode.OK, configurePost(config, server, posted).first)
            assertEquals(posted, own(config))
            assertEquals(Triple("""["hey_jarvis"]""", """{"hey_jarvis":"p"}""", true), EffectiveVoice.of(config).let { Triple(it.wakeWords, it.pipelines, it.stopWord) })
        }

    @Test fun `Panel Assistant's settings write is refused for the wake words and not for voice on or off`() =
        withRouteConfig { config, _, server, _ ->
            seedOwn(config)
            assertNull(runBlocking { server.applyManagedSettings(mapOf("voice_wake_words" to """["hey_mycroft"]"""), { true }) })
            assertEquals("""["hey_mycroft"]""", config.voiceWakeWords)

            holdCentral(config)
            assertEquals("managed_centrally", runBlocking { server.applyManagedSettings(mapOf("voice_wake_words" to """["alexa"]"""), { true }) })
            assertEquals("""["hey_mycroft"]""", config.voiceWakeWords)
            // Repeating the stored value is not a change.
            assertNull(runBlocking { server.applyManagedSettings(mapOf("voice_wake_words" to """["hey_mycroft"]"""), { true }) })
            assertNull(runBlocking { server.applyManagedSettings(mapOf("friendly_name" to "Kitchen"), { true }) })
            assertEquals("Kitchen", config.friendlyName)
        }

    @Test fun `a settings import and a revision restore keep the central record in effect`() =
        withRouteConfig { config, _, server, _ ->
            seedOwn(config)
            holdCentral(config)
            val observations = PaneldServer::class.java.getDeclaredField("managementObservations")
                .apply { isAccessible = true }.get(server) as ManagementObservations
            val observedHardware = requireNotNull(observations.snapCache.peek())
            testApplication {
                application { paneldRoot({ emptySet() }, { false }, { "/setup" }) { route("/api/v1") { with(server) { installConfigBundleRoutes() } } } }
                val imported = client.post("/api/v1/config/import") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(mapOf("voice_wake_words" to """["hey_jarvis"]""", "voice_stop_word" to "true")).serialize())
                }
                assertEquals(HttpStatusCode.OK, imported.status, imported.bodyAsText())
                // The import restores the panel's own values; the record still decides what the panel listens for.
                assertEquals("""["hey_jarvis"]""", config.voiceWakeWords)
                assertEquals(central, EffectiveVoice.of(config).central)
                assertEquals("""["okay_nabu","nocturna"]""", EffectiveVoice.of(config).wakeWords)
                assertEquals(true, EffectiveVoice.of(config).stopWord)

                observations.snapCache.set(observedHardware)
                val revisions = org.json.JSONArray(client.get("/api/v1/config/revisions").bodyAsText())
                val restored = client.post("/api/v1/config/revisions/${revisions.getJSONObject(0).getLong("id")}/restore")
                assertTrue(restored.status.value in 200..299, restored.bodyAsText())
                assertEquals("""["alexa"]""", config.voiceWakeWords)
                assertEquals(central, EffectiveVoice.of(config).central)
            }
        }

    private fun catalog() = WakeWordCatalog(
        bundled = object : WakeWordCatalog.BundledModels {
            override fun ids() = listOf("okay_nabu")
            override fun manifest(id: String) =
                """{"type":"micro","wake_word":"Okay Nabu","model":"okay_nabu.tflite","micro":{"probability_cutoff":0.9,"feature_step_size":10,"sliding_window_size":5}}"""
            override fun model(file: String) = byteArrayOf(1)
        },
        importDir = folder.newFolder("wakeword"),
        accepts = { _, _ -> true },
    )

    @Test fun `the panel's own wake-word import and download are refused while Panel Assistant sets the words`() {
        var record: CentralVoice? = null
        var changed = 0
        val words = catalog()
        testApplication {
            application {
                paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                    route("/api/v1") {
                        voiceRoutes(
                            hasMicrophone = { true },
                            microphone = { MicrophoneStatus(MicrophonePresence.PROVEN) },
                            voiceEnabled = { true },
                            assistPipelines = object : AssistPipelineDirectory {
                                override suspend fun list() = AssistPipelineDirectory.Result.Unavailable("none")
                            },
                            voiceTest = VoiceTestTrigger { VoiceTestTrigger.Result.Accepted },
                            wakeWords = words,
                            onWakeWordsChanged = { changed++ },
                            centralVoice = { record },
                        )
                    }
                }
            }
            val manifest = """{"type":"micro","wake_word":"Hey Pickle","model":"hey_pickle.tflite","micro":{"probability_cutoff":0.9,"feature_step_size":10,"sliding_window_size":5}}"""
            val import = JSONObject().put("name", "hey_pickle.json").put("manifest", manifest)
                .put("model", java.util.Base64.getEncoder().encodeToString(byteArrayOf(7, 7, 7))).toString()
            suspend fun post(body: String) = client.post("/api/v1/voice/wake-words") {
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(body)
            }

            assertFalse(JSONObject(client.get("/api/v1/voice/wake-words").bodyAsText()).has("central"))
            record = central
            for (body in listOf(import, """{"download":"hey_pickle"}""")) {
                val refused = post(body)
                assertEquals(HttpStatusCode.Conflict, refused.status)
                assertEquals("managed_centrally", JSONObject(refused.bodyAsText()).getString("error"))
            }
            assertEquals(listOf("okay_nabu"), words.available().map { it.id })
            assertEquals(0, changed)
            // The Voice card reads the record, with the central words this panel does not hold yet.
            val listed = JSONObject(client.get("/api/v1/voice/wake-words").bodyAsText()).getJSONObject("central")
            assertEquals(listOf("okay_nabu", "nocturna"), listed.getJSONArray("wake_words").let { a -> List(a.length()) { a.getString(it) } })
            assertEquals("central-pipeline", listed.getJSONObject("pipelines").getString("nocturna"))
            assertEquals(listOf("nocturna"), listed.getJSONArray("missing").let { a -> List(a.length()) { a.getString(it) } })

            record = null
            assertEquals(HttpStatusCode.OK, post(import).status)
            assertEquals(listOf("okay_nabu", "hey_pickle"), words.available().map { it.id })
            assertEquals(1, changed)
        }
    }
}
