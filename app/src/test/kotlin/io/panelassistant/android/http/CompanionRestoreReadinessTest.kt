package io.panelassistant.android.http

import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.util.Cached
import io.panelassistant.android.util.InstallProgress
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.call
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

/** Preview and apply share readiness checks. Only apply may provision the helper. */
class CompanionRestoreReadinessTest {
    private val archiveBody = backupArchive("""{"kind":"ha-paneld-backup","schema":15,"config":{"friendly_name":"Restored"},"companion":{"pkg":"io.homeassistant.companion.android.minimal","files":[{"rel":"databases/HomeAssistantDB","entry":"companion/0","size":14}]}}""", "companion/0" to "sqlite-content".toByteArray())

    @Test fun unavailableCompanionRefusesPreviewAndApplyBeforeProvisioning() {
        withRoute(directSu = false, helperReady = false) { fixture, route, helperCalls ->
            testApplication {
                application { routing { post("/api/v1/restore") { route.handle(call.op()) } } }
                for (suffix in listOf("?dry_run=1", "")) {
                    val response = client.post("/api/v1/restore$suffix") { setBody(archiveBody) }
                    val text = response.bodyAsText()
                    assertEquals(text, HttpStatusCode.ServiceUnavailable, response.status)
                    assertEquals("Companion restore needs the current Panel Assistant helper", JSONObject(text).getString("error"))
                    assertEquals("Before", fixture.config.friendlyName)
                    assertFalse(InstallProgress.running)
                }
                assertEquals(0, helperCalls.get())
            }
        }
    }

    @Test fun currentHelperWithoutRootAndRootRepairRouteBothPermitReadOnlyPreview() {
        for ((directSu, helperReady) in listOf(false to true, true to false)) {
            withRoute(directSu, helperReady) { fixture, route, helperCalls ->
                testApplication {
                    application { routing { post("/api/v1/restore") { route.handle(call.op()) } } }
                    val response = client.post("/api/v1/restore?dry_run=1") { setBody(archiveBody) }
                    val text = response.bodyAsText()
                    assertEquals(text, HttpStatusCode.OK, response.status)
                    assertTrue(JSONObject(text).getBoolean("ok"))
                    assertEquals(1, JSONObject(text).getInt("companion_files"))
                    assertEquals(0, helperCalls.get())
                    assertEquals("Before", fixture.config.friendlyName)
                    assertFalse(InstallProgress.running)
                }
            }
        }
    }

    @Test fun rootRepairReportsDynamicHelperPreparationFailure() {
        withRoute(directSu = true, helperReady = false) { fixture, route, helperCalls ->
            testApplication {
                application { routing { post("/api/v1/restore") { route.handle(call.op()) } } }
                val response = client.post("/api/v1/restore") { setBody(archiveBody) }
                assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
                assertEquals(1, helperCalls.get())
                assertEquals("Before", fixture.config.friendlyName)
                assertFalse(InstallProgress.running)
            }
        }
    }

    @Test fun aWithdrawnGrantRefusesTheRestoreBeforeTheHelperIsPrepared() {
        withRoute(directSu = true, helperReady = false) { fixture, route, helperCalls ->
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Plugins) {
                        call.attributes.put(
                            HttpCommandOrigin,
                            io.panelassistant.android.CommandOrigin.peer("192.0.2.5").withExecutionAdmission { false },
                        )
                    }
                    routing { post("/api/v1/restore") { route.handle(call.op()) } }
                }
                val response = client.post("/api/v1/restore") { setBody(archiveBody) }
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertEquals("rest_api_off", org.json.JSONObject(response.bodyAsText()).getString("error"))
                assertEquals("preparing the helper is the restore's first durable step", 0, helperCalls.get())
                assertEquals("Before", fixture.config.friendlyName)
                assertFalse(InstallProgress.running)
            }
        }
    }

    @Test fun staleCardWarnsBeforeRefreshedCapabilityAdmitsCompanionPreview() {
        var now = 0L
        val capabilityCache = Cached(ttlMs = 1, nowMs = { now }) { Capabilities(networkAdb = true) }
        capabilityCache.set(Capabilities(networkAdb = false))
        now++
        val cardCapabilities = capabilityCache.staleWhileRevalidate { _, _ -> false }
        assertFalse(cardCapabilities.networkAdb)

        val card = backupCardHtml(
            companionHelper = false, companionInstalled = true, strings = installAssetCatalogue().strings("en"),
        )
        assertTrue(card.contains("If the backup includes Home Assistant Companion data"))
        assertTrue(card.contains("force-stops the app and replaces that data"))
        assertFalse(card.contains("id=\"bk-comp\""))

        withRoute(
            directSu = false, helperReady = false, capabilities = capabilityCache::get,
        ) { fixture, route, helperCalls ->
            testApplication {
                application { routing { post("/api/v1/restore") { route.handle(call.op()) } } }
                val response = client.post("/api/v1/restore?dry_run=1") { setBody(archiveBody) }
                val text = response.bodyAsText()
                assertEquals(text, HttpStatusCode.OK, response.status)
                assertEquals(1, JSONObject(text).getInt("companion_files"))
                assertTrue(requireNotNull(capabilityCache.peek()).networkAdb)
                assertEquals(0, helperCalls.get())
                assertEquals("Before", fixture.config.friendlyName)
                assertFalse(InstallProgress.running)
            }
        }
    }

    private fun withRoute(
        directSu: Boolean,
        helperReady: Boolean,
        capabilities: () -> Capabilities = { Capabilities(networkAdb = directSu) },
        block: (PaneldServerHttpFixture, RestoreRoutes, java.util.concurrent.atomic.AtomicInteger) -> Unit,
    ) {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val helperCalls = java.util.concurrent.atomic.AtomicInteger()
            // The helper refusal must finish before the executor is reached. Allocate the unused
            // collaborator so any accidental execution fails loudly rather than simulating a restore.
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
                isAccessible = true
                get(null) as Unsafe
            }
            val route = RestoreRoutes(
                cacheDir = fixture.directory,
                config = fixture.config,
                reader = BackupArchiveReader(fixture.directory) {
                    setOf("io.homeassistant.companion.android.minimal")
                },
                profileAdmin = null,
                ensureCompanionHelper = { helperCalls.incrementAndGet(); false },
                capabilities = capabilities,
                scope = scope,
                executor = unsafe.allocateInstance(RestoreExecutor::class.java) as RestoreExecutor,
                wakeWords = null,
                companionHelperReady = { helperReady },
            )
            try { block(fixture, route, helperCalls) } finally { scope.cancel() }
        }
    }
}
