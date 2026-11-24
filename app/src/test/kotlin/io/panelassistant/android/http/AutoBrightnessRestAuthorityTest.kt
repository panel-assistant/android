package io.panelassistant.android.http

import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.AutoBrightnessController
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.BrightnessPreferenceOrigin
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.ManualBrightnessAuthority
import io.panelassistant.android.control.ManualBrightnessPreferenceRecord
import io.panelassistant.android.control.ManualBrightnessPreferenceStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoBrightnessRestAuthorityTest {
    @Test fun resetRejectsARevokedRestGrant() = checkRestGrant("reset")

    @Test fun resumeRejectsARevokedRestGrant() = checkRestGrant("resume")

    private fun checkRestGrant(action: String) = withFullReadServer { config, fixture ->
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("auto_brightness")), "true"))
        activateManagedRestPolicy(config)
        val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
        assertTrue(config.commitRaw(restApi, "true"))
        val peer = AtomicReference("192.168.50.20")
        val preference = ManualBrightnessAuthority(object : ManualBrightnessPreferenceStore {
            override fun load(): ManualBrightnessPreferenceRecord? = null
            override fun save(record: ManualBrightnessPreferenceRecord) = Unit
            override fun clear() = Unit
        }, wallClockMs = System::currentTimeMillis, elapsedRealtimeMs = { 0L }, bootCount = { 1 })
        AutoBrightnessController(
            fixture.context, BrightnessController(fixture.context, FakeDaemon()), config,
            preference = preference,
        ).use { controller ->
            fun capturePreference() {
                assertTrue(controller.noteExternalBrightness(
                    240, BrightnessPreferenceOrigin.PANEL_CONTROLS, priorAppliedLevel = 100,
                ))
                assertTrue(controller.status().manualPreference.active)
            }
            capturePreference()
            val entered = CompletableDeferred<Unit>()
            val api = ServiceAutoBrightnessHttpApi(
                { config },
                {
                    entered.complete(Unit)
                    controller
                },
                { error("Unexpected sensor read") }, { error("Unexpected HA read") }, {},
            )
            PaneldServer::class.java.getDeclaredField("autoBrightnessHttpApi").apply {
                isAccessible = true
                set(fixture.server, api)
            }
            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = CompletableFuture.runAsync {
                synchronized(controller) {
                    locked.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                }
            }
            try {
                assertTrue(locked.await(10, TimeUnit.SECONDS))
                testApplication {
                    application { fixture.server.mount(this) { peer.get() } }
                    val path = "/api/v1/auto-brightness/$action"
                    coroutineScope {
                        val pending = async { client.post(path) }
                        try {
                            withTimeout(10_000) { entered.await() }
                            assertTrue(config.commitRaw(restApi, "false"))
                            assertTrue(config.commitRaw(restApi, "true"))
                        } finally {
                            release.countDown()
                        }
                        val refused = pending.await()
                        assertEquals(HttpStatusCode.Forbidden, refused.status, refused.bodyAsText())
                        assertEquals(RestApiGate.OFF_BODY, refused.bodyAsText())
                        assertTrue(controller.status().manualPreference.active)
                    }
                    val fresh = client.post(path)
                    assertEquals(HttpStatusCode.OK, fresh.status, fresh.bodyAsText())
                    assertFalse(controller.status().manualPreference.active)

                    capturePreference()
                    assertTrue(config.commitRaw(restApi, "false"))
                    peer.set("127.0.0.1")
                    val local = client.post(path)
                    assertEquals(HttpStatusCode.OK, local.status, local.bodyAsText())
                    assertFalse(controller.status().manualPreference.active)
                }
            } finally {
                release.countDown()
                holder.get(20, TimeUnit.SECONDS)
            }
        }
    }
}
