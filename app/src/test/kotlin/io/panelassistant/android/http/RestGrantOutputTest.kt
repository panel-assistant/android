package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.sensors.HaPanelAreaPrerequisite
import io.panelassistant.android.sensors.HaPanelAreaPrerequisitePhase
import io.panelassistant.android.sensors.HaPresenceSourceUpdate
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals

/**
 * A LAN read admitted under the REST grant answers only while that grant lives: turning REST off while the read
 * is suspended (and on again before it answers) refuses the answer, through the production root mount.
 */
class RestGrantOutputTest {
    private val history = """{"available":true,"hours":6,"segments":["private presence history"]}"""

    @Test fun `a suspended auto-sleep history read is refused after REST is turned off and on again`() =
        checkSuspendedRead("/api/v1/auto-sleep/history", history)

    @Test fun `a suspended auto-sleep room prerequisite read is refused after REST is turned off and on again`() =
        checkSuspendedRead("/api/v1/auto-sleep/prerequisite", "Private room")

    private fun checkSuspendedRead(path: String, secret: String) = withFullReadServer { config, fixture ->
        activateManagedRestPolicy(config)
        val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
        kotlin.test.assertTrue(config.commitRaw(restApi, "true"))
        val peer = AtomicReference("192.168.50.20")
        val entered = AtomicReference(CompletableDeferred<Unit>())
        val release = AtomicReference(CompletableDeferred<Unit>())
        suspend fun hold() {
            entered.get().complete(Unit)
            release.get().await()
        }
        val api = object : AutoSleepHttpApi {
            override fun statusJson() = """{"available":true}"""
            override suspend fun historyJson(hours: Int): String = history.also { hold() }
            override suspend fun prerequisite(): HaPanelAreaPrerequisite {
                hold()
                return HaPanelAreaPrerequisite(HaPanelAreaPrerequisitePhase.ASSIGNED, "Private room")
            }
            override fun setSourceIncluded(areaKey: String, sourceKey: String, included: Boolean, admit: () -> Boolean) =
                HaPresenceSourceUpdate.UNAVAILABLE
            override fun noteAreaChanged() = Unit
        }
        PaneldServer::class.java.getDeclaredField("autoSleepHttpApi").apply {
            isAccessible = true
            set(fixture.server, api)
        }
        testApplication {
            application { fixture.server.mount(this) { peer.get() } }
            suspend fun ApplicationTestBuilder.read(): HttpResponse = client.get(path) {
                header(HttpHeaders.Accept, "application/json")
                header("Sec-Fetch-Site", "same-origin")
            }
            coroutineScope {
                val pending = async { read() }
                withTimeout(10_000) { entered.get().await() }
                kotlin.test.assertTrue(config.commitRaw(restApi, "false"))
                kotlin.test.assertTrue(config.commitRaw(restApi, "true"))
                release.get().complete(Unit)
                val refused = pending.await()
                val body = refused.bodyAsText()
                assertEquals(HttpStatusCode.Forbidden, refused.status, body)
                assertEquals(RestApiGate.OFF_BODY, body)
            }
            // A fresh request under the new grant reads normally.
            entered.set(CompletableDeferred()); release.set(CompletableDeferred<Unit>().apply { complete(Unit) })
            val fresh = read()
            assertEquals(HttpStatusCode.OK, fresh.status, fresh.bodyAsText())
            kotlin.test.assertTrue(secret in fresh.bodyAsText())
            // The panel's own loopback reads keep their authority with REST off.
            kotlin.test.assertTrue(config.commitRaw(restApi, "false"))
            peer.set("127.0.0.1")
            val local = read()
            assertEquals(HttpStatusCode.OK, local.status, local.bodyAsText())
        }
    }
}
