package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.testApplication
import io.ktor.util.pipeline.PipelinePhase
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.RootShell
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RestApiSurfaceRevocationTest {
    @Test fun `a screenshot captured under an old LAN grant is not published or cached`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val captureStarted = CompletableDeferred<Unit>()
        val captureMayFinish = CountDownLatch(1)
        val root = object : RootShell by FakeRootShell(available = false, runResult = false) {
            override fun runBytesBounded(cmd: String, maxBytes: Long): ByteArray {
                captureStarted.complete(Unit)
                check(captureMayFinish.await(10, TimeUnit.SECONDS))
                return png
            }
        }
        PaneldServerHttpFixture().use { fixture ->
            activateManagedRestPolicy(fixture.config)
            fixture.setRest(true)
            fixture.useInteractive(InteractiveController(
                canSu = true,
                root = root,
                daemon = FakeDaemon(available = false),
                accessibility = object : AccessibilityActions {
                    override fun back() = false
                    override fun recents() = false
                    override fun tap(x: Int, y: Int) = false
                },
            ))
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) { context.mutableOriginConnectionPoint.remoteAddress = LAN_PEER }
                    fixture.server.mount(this) { LAN_PEER }
                }
                coroutineScope {
                    val request = async { client.get("/api/v1/screenshot.png") }
                    try {
                        withTimeout(10_000) { captureStarted.await() }
                        fixture.revokeAndRestoreRest()
                    } finally {
                        captureMayFinish.countDown()
                    }
                    val revoked = request.await()
                    assertEquals(HttpStatusCode.Forbidden, revoked.status)
                    assertEquals(RestApiGate.OFF_BODY, revoked.bodyAsText())
                    assertNull(revoked.headers["X-ha-paneld-Screenshot-Id"])
                }

                val id = MessageDigest.getInstance("SHA-256").digest(png).joinToString("") { "%02x".format(it) }
                assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/v1/screenshot.png?cached=$id").status)

                val fresh = client.get("/api/v1/screenshot.png")
                assertEquals(HttpStatusCode.OK, fresh.status)
                assertArrayEquals(png, fresh.bodyAsBytes())
                assertEquals(id, fresh.headers["X-ha-paneld-Screenshot-Id"])
            }
        }
    }

    @Test fun `queued inspect start under an old LAN grant returns the REST refusal`() {
        val admitted = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        PaneldServerHttpFixture(stopping = true).use { fixture ->
            activateManagedRestPolicy(fixture.config)
            fixture.setRest(true)
            testApplication {
                application {
                    intercept(ApplicationCallPipeline.Setup) { context.mutableOriginConnectionPoint.remoteAddress = LAN_PEER }
                    fixture.server.mount(this) { LAN_PEER }
                    val afterAdmission = PipelinePhase("AfterRestAdmission")
                    insertPhaseAfter(ApplicationCallPipeline.Plugins, afterAdmission)
                    intercept(afterAdmission) {
                        assertNotNull(context.attributes.getOrNull(HttpCommandOrigin))
                        admitted.complete(Unit)
                        proceed.await()
                    }
                }
                coroutineScope {
                    val request = async { client.post("/api/v1/inspect/start") }
                    try {
                        withTimeout(10_000) { admitted.await() }
                        fixture.revokeAndRestoreRest()
                    } finally {
                        proceed.complete(Unit)
                    }
                    val revoked = request.await()
                    assertEquals(HttpStatusCode.Forbidden, revoked.status)
                    assertEquals(RestApiGate.OFF_BODY, revoked.bodyAsText())
                }
                assertEquals(HttpStatusCode.OK, client.post("/api/v1/inspect/start").status)
            }
        }
    }

    private fun PaneldServerHttpFixture.setRest(on: Boolean) {
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), on.toString()))
        assertEquals(!on, config.restApiAuthorization().off)
    }

    private fun PaneldServerHttpFixture.revokeAndRestoreRest() {
        setRest(false)
        setRest(true)
    }

    private companion object {
        const val LAN_PEER = "192.168.50.20"
    }
}
