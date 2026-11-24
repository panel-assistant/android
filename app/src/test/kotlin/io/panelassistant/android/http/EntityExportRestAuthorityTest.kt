package io.panelassistant.android.http

import android.content.ContextWrapper
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.routing.route
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.panelassistant.android.RestApiAuthorization
import io.panelassistant.android.dashboard.EntityLearningManager
import java.io.File
import java.io.IOException
import java.io.Writer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityExportRestAuthorityTest {
    @Test fun `a LAN export that waited before responding cannot use a fresh grant`() {
        mountExport(
            revokeBeforeResponse = true,
            writeExport = { writer, _ -> writer.write(EXPORT) },
        ) {
            val refused = client.get(EXPORT_PATH)
            assertEquals(HttpStatusCode.Forbidden, refused.status)
            assertEquals("rest_api_off", JSONObject(refused.bodyAsText()).getString("error"))
            assertEquals(null, refused.headers[HttpHeaders.ContentDisposition])
            assertEquals(EXPORT, client.get(EXPORT_PATH).bodyAsText())
        }
    }

    @Test fun `an in-flight LAN export stops sending rows after REST opt-out and opt-in`() {
        val attemptedRevocation = AtomicBoolean()
        mountExport(writeExport = { writer, revoke ->
            writer.write("{\"before\":\"")
            writer.write("é".repeat(10_000))
            writer.flush()
            revoke()
            attemptedRevocation.set(true)
            writer.write("\",\"after\":\"forbidden row\"}")
        }) {
            val download = runCatching { client.get(EXPORT_PATH).bodyAsText() }
            assertTrue("The exporter reached the opt-out between rows", attemptedRevocation.get())
            download.fold(
                onSuccess = { body ->
                    assertTrue(body.startsWith("{\"before\":\""))
                    assertFalse("The response contains a row produced after opt-out", body.contains("forbidden row"))
                },
                onFailure = { failure ->
                    assertTrue(failure.toString(), generateSequence(failure) { it.cause }.any { it is IOException })
                },
            )
        }
    }

    @Test fun `a recorded peer and loopback keep their export grant with REST off`() {
        for (peer in listOf("192.0.2.5", "127.0.0.1")) {
            mountExport(peer = peer, initiallyOff = true, writeExport = { writer, _ -> writer.write(EXPORT) }) {
                val response = client.get(EXPORT_PATH)
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("attachment; filename=ha-paneld-entities.json", response.headers[HttpHeaders.ContentDisposition])
                assertEquals("application/json", response.headers[HttpHeaders.ContentType])
                assertEquals(EXPORT, response.bodyAsText())
            }
        }
    }

    private fun mountExport(
        peer: String = "192.0.2.5",
        initiallyOff: Boolean = false,
        revokeBeforeResponse: Boolean = false,
        writeExport: (Writer, revoke: () -> Unit) -> Unit,
        exercise: suspend ApplicationTestBuilder.() -> Unit,
    ) {
        PaneldServerHttpFixture().use { fixture ->
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                val context = object : ContextWrapper(null) {
                    override fun getApplicationContext() = this
                    override fun getDatabasePath(name: String) = File(fixture.directory, name)
                }
                val entityLearning = EntityLearningManager(context, fixture.config, scope) {}
                val restOff = AtomicBoolean(initiallyOff)
                val revokeNext = AtomicBoolean(revokeBeforeResponse)
                lateinit var onOptOut: () -> Unit
                val revoke = {
                    restOff.set(true)
                    onOptOut()
                    restOff.set(false)
                }
                testApplication {
                    application {
                        intercept(ApplicationCallPipeline.Call) {
                            if (revokeNext.getAndSet(false)) revoke()
                        }
                        paneldRoot(
                            allowedHosts = { emptySet() },
                            setupNeedsUser = { false },
                            setupRedirectLocation = { error("Unexpected setup redirect") },
                            restApiAuthorization = { RestApiAuthorization(restOff.get(), null, 0, null, listOf(peer)) },
                            directPeer = { peer },
                            observeRestApi = { observer ->
                                onOptOut = observer
                                AutoCloseable {}
                            },
                        ) {
                            val config = fixture.config
                            route("/api/v1") {
                                EntityRoutes(config, entityLearning, { writeExport(it, revoke) }) {}.mount(this)
                            }
                        }
                    }
                    exercise()
                }
            } finally {
                scope.cancel()
            }
        }
    }

    private companion object {
        const val EXPORT_PATH = "/api/v1/dashboard/entities/export"
        const val EXPORT = """{"entities":[{"entity_id":"light.synthetic","state":"allumé"}]}"""
    }
}
